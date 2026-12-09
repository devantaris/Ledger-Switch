package com.ledgerswitch.recon;

import static com.ledgerswitch.support.FakePspClient.Mode.TIMEOUT_CHARGED;
import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerswitch.ledger.Accounts;
import com.ledgerswitch.ledger.LedgerService;
import com.ledgerswitch.psp.SettlementRow;
import com.ledgerswitch.support.AbstractIntegrationTest;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class ReconciliationTest extends AbstractIntegrationTest {

    @Autowired
    ReconciliationService recon;
    @Autowired
    LedgerService ledger;

    private static final LocalDate TODAY = LocalDate.now(ZoneOffset.UTC);

    @Test
    void sorts_every_row_into_the_right_bucket_and_settles_matches() {
        // Use PSP_C so other tests' PSP_A/B captures from today do not show up as MISSING_IN_PSP noise.
        psp.defaultMode("PSP_A", com.ledgerswitch.support.FakePspClient.Mode.DECLINE)
                .defaultMode("PSP_B", com.ledgerswitch.support.FakePspClient.Mode.DECLINE);

        Response matched = createPayment(10_000);
        Response wrongAmount = createPayment(20_000);
        Response notInFile = createPayment(30_000);
        psp.script("PSP_C", TIMEOUT_CHARGED);
        Response lostWebhook = createPayment(40_000);
        assertThat(lostWebhook.text("status")).isEqualTo("UNKNOWN");
        // The router has learned by now that A and B decline, so find the PSP_C attempt explicitly.
        String attemptId = null;
        for (var a : lostWebhook.body().get("attempts")) {
            if (a.get("psp").asText().equals("PSP_C")) {
                attemptId = a.get("id").asText();
            }
        }
        var lostCharge = psp.chargeFor(UUID.fromString(attemptId));

        List<SettlementRow> file = new ArrayList<>();
        file.add(row(matched, 10_000));
        file.add(row(wrongAmount, 20_500));
        file.add(new SettlementRow(lostCharge.pspReference(), lostCharge.merchantReference().toString(), "CAPTURE",
                40_000, "INR"));
        file.add(new SettlementRow("PSP_C_ghost_1", "not-a-uuid", "CAPTURE", 999, "INR"));
        psp.settlement(file);
        long bankBefore = ledger.balance(Accounts.bankCash("INR").code());

        ReconciliationService.RunSummary run = recon.run("PSP_C", TODAY);

        assertThat(run.status()).isEqualTo("COMPLETED");
        assertThat(run.fileRows()).isEqualTo(4);
        assertThat(run.matched()).isEqualTo(1);
        assertThat(run.amountMismatch()).isEqualTo(1);
        assertThat(run.missingInLedger()).isEqualTo(2);
        assertThat(run.autoResolved()).isEqualTo(1);
        assertThat(run.missingInPsp()).isGreaterThanOrEqualTo(1);
        assertThat(recon.items(run.id()))
                .anyMatch(i -> i.bucket().equals("MISSING_IN_PSP") && notInFile.id().equals(i.paymentId()));

        // the lost-webhook payment was fixed by asking the PSP
        assertThat(get("/v1/payments/" + lostWebhook.id()).text("status")).isEqualTo("CAPTURED");
        // only matched + auto-resolved rows move money to the bank
        assertThat(ledger.balance(Accounts.bankCash("INR").code()) - bankBefore).isEqualTo(10_000 + 40_000);
    }

    @Test
    void rerunning_a_day_does_not_settle_twice() {
        psp.defaultMode("PSP_A", com.ledgerswitch.support.FakePspClient.Mode.DECLINE)
                .defaultMode("PSP_B", com.ledgerswitch.support.FakePspClient.Mode.DECLINE);
        Response p = createPayment(15_000);
        psp.settlement(List.of(row(p, 15_000)));
        long bankBefore = ledger.balance(Accounts.bankCash("INR").code());

        recon.run("PSP_C", TODAY);
        recon.run("PSP_C", TODAY);

        assertThat(ledger.balance(Accounts.bankCash("INR").code()) - bankBefore).isEqualTo(15_000);
    }

    @Test
    void recon_endpoint_runs_all_psps() {
        Response r = post("/admin/recon/runs", null, Map.of("date", TODAY.toString()));
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.body()).hasSize(3);
    }

    private SettlementRow row(Response payment, long amount) {
        return new SettlementRow(payment.text("psp_reference"), "ref", "CAPTURE", amount, "INR");
    }
}
