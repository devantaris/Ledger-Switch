package com.ledgerswitch.payments;

import static com.ledgerswitch.support.FakePspClient.Mode.CONNECT_FAIL;
import static com.ledgerswitch.support.FakePspClient.Mode.DECLINE;
import static com.ledgerswitch.support.FakePspClient.Mode.DECLINE_NON_RETRYABLE;
import static com.ledgerswitch.support.FakePspClient.Mode.TIMEOUT_CHARGED;
import static com.ledgerswitch.support.FakePspClient.Mode.TIMEOUT_NOT_CHARGED;
import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerswitch.common.Ids;
import com.ledgerswitch.ledger.Accounts;
import com.ledgerswitch.ledger.LedgerService;
import com.ledgerswitch.support.AbstractIntegrationTest;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class PaymentFlowTest extends AbstractIntegrationTest {

    @Autowired
    LedgerService ledger;
    @Autowired
    UnknownResolver resolver;
    @Autowired
    PaymentStateService state;
    @Autowired
    PaymentProcessor processor;
    @Autowired
    AttemptRepository attempts;

    @Test
    void captured_payment_is_recorded_in_the_ledger_with_fee() {
        long merchantBefore = ledger.balance(Accounts.merchantPayable(MERCHANT, "INR").code());
        long feesBefore = ledger.balance(Accounts.feeRevenue("INR").code());

        Response r = createPayment(100_000);

        assertThat(r.status()).isEqualTo(201);
        assertThat(r.text("status")).isEqualTo("CAPTURED");
        assertThat(r.text("psp")).isEqualTo("PSP_A");
        assertThat(r.body().get("fee_amount").asLong()).isEqualTo(2_000);
        assertThat(ledger.balance(Accounts.merchantPayable(MERCHANT, "INR").code()) - merchantBefore).isEqualTo(-98_000);
        assertThat(ledger.balance(Accounts.feeRevenue("INR").code()) - feesBefore).isEqualTo(-2_000);
        assertThat(ledger.postingsForPayment(r.id())).hasSize(3);
    }

    /** Regression: account codes once ignored currency, so a non-INR capture hit the INR account and rolled back. */
    @Test
    void payments_in_another_currency_post_to_that_currencys_accounts() {
        Response r = post("/v1/payments", UUID.randomUUID().toString(), Map.of("amount", 5_000, "currency", "USD"));

        assertThat(r.text("status")).isEqualTo("CAPTURED");
        assertThat(ledger.postingsForPayment(r.id())).allSatisfy(l -> {
            assertThat(l.currency()).isEqualTo("USD");
            assertThat(l.account()).endsWith("_USD");
        });
    }

    @Test
    void definitive_decline_fails_over_to_the_next_psp() {
        psp.script("PSP_A", DECLINE);

        Response r = createPayment(5_000);

        assertThat(r.text("status")).isEqualTo("CAPTURED");
        assertThat(r.text("psp")).isEqualTo("PSP_B");
        assertThat(r.body().get("attempts")).hasSize(2);
        assertThat(psp.successfulCharges()).hasSize(1);
    }

    @Test
    void connection_refused_is_safe_to_fail_over() {
        psp.script("PSP_A", CONNECT_FAIL);

        Response r = createPayment(5_000);

        assertThat(r.text("status")).isEqualTo("CAPTURED");
        assertThat(r.body().get("attempts").get(0).get("status").asText()).isEqualTo("NOT_SENT");
    }

    @Test
    void non_retryable_decline_does_not_fail_over() {
        psp.script("PSP_A", DECLINE_NON_RETRYABLE);

        Response r = createPayment(5_000);

        assertThat(r.text("status")).isEqualTo("FAILED");
        assertThat(r.text("failure_code")).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(r.body().get("attempts")).hasSize(1);
    }

    @Test
    void all_psps_declining_fails_the_payment() {
        psp.script("PSP_A", DECLINE).script("PSP_B", DECLINE).script("PSP_C", DECLINE);

        Response r = createPayment(5_000);

        assertThat(r.text("status")).isEqualTo("FAILED");
        assertThat(r.body().get("attempts")).hasSize(3);
        assertThat(psp.successfulCharges()).isEmpty();
    }

    @Test
    void timeout_parks_payment_in_unknown_and_never_fails_over() {
        psp.script("PSP_A", TIMEOUT_CHARGED);

        Response r = createPayment(7_000);

        assertThat(r.status()).isEqualTo(202);
        assertThat(r.text("status")).isEqualTo("UNKNOWN");
        assertThat(r.body().get("attempts")).hasSize(1);
        assertThat(psp.authorizeCalls()).isEqualTo(1);
        assertThat(ledger.postingsForPayment(r.id())).isEmpty();

        resolver.resolveDue();

        Response after = get("/v1/payments/" + r.id());
        assertThat(after.text("status")).isEqualTo("CAPTURED");
        assertThat(after.text("psp")).isEqualTo("PSP_A");
        assertThat(psp.successfulCharges()).hasSize(1);
        assertThat(ledger.postingsForPayment(r.id())).hasSize(3);
    }

    @Test
    void timeout_where_psp_never_charged_resolves_to_failed() {
        psp.script("PSP_A", TIMEOUT_NOT_CHARGED);
        Response r = createPayment(7_000);
        assertThat(r.text("status")).isEqualTo("UNKNOWN");

        resolver.resolveDue();

        Response after = get("/v1/payments/" + r.id());
        assertThat(after.text("status")).isEqualTo("FAILED");
        assertThat(after.text("failure_code")).isEqualTo("NOT_RECEIVED_BY_PSP");
    }

    @Test
    void unknown_stays_unknown_while_the_psp_status_api_is_down() {
        psp.script("PSP_A", TIMEOUT_CHARGED);
        Response r = createPayment(7_000);
        psp.lookupsUnavailable(true);

        resolver.resolveDue();

        assertThat(get("/v1/payments/" + r.id()).text("status")).isEqualTo("UNKNOWN");
    }

    @Test
    void manual_capture_flow_and_capture_is_idempotent() {
        Response r = post("/v1/payments", UUID.randomUUID().toString(),
                Map.of("amount", 20_000, "currency", "INR", "capture_mode", "MANUAL"));
        assertThat(r.text("status")).isEqualTo("AUTHORIZED");
        assertThat(ledger.postingsForPayment(r.id())).isEmpty();

        Response captured = post("/v1/payments/" + r.id() + "/capture", null, Map.of());
        Response again = post("/v1/payments/" + r.id() + "/capture", null, Map.of());

        assertThat(captured.text("status")).isEqualTo("CAPTURED");
        assertThat(again.text("status")).isEqualTo("CAPTURED");
        assertThat(ledger.postingsForPayment(r.id())).hasSize(3);
    }

    @Test
    void partial_then_full_refund() {
        Response p = createPayment(10_000);
        long merchantBefore = ledger.balance(Accounts.merchantPayable(MERCHANT, "INR").code());

        Response r1 = post("/v1/payments/" + p.id() + "/refunds", UUID.randomUUID().toString(), Map.of("amount", 4_000));
        assertThat(r1.status()).isEqualTo(201);
        assertThat(r1.text("status")).isEqualTo("SUCCEEDED");
        assertThat(get("/v1/payments/" + p.id()).text("status")).isEqualTo("PARTIALLY_REFUNDED");

        Response r2 = post("/v1/payments/" + p.id() + "/refunds", UUID.randomUUID().toString(), Map.of("amount", 6_000));
        assertThat(r2.text("status")).isEqualTo("SUCCEEDED");
        Response after = get("/v1/payments/" + p.id());
        assertThat(after.text("status")).isEqualTo("REFUNDED");
        assertThat(after.body().get("refunded_amount").asLong()).isEqualTo(10_000);
        assertThat(ledger.balance(Accounts.merchantPayable(MERCHANT, "INR").code()) - merchantBefore).isEqualTo(10_000);
    }

    @Test
    void cannot_refund_more_than_captured() {
        Response p = createPayment(10_000);
        post("/v1/payments/" + p.id() + "/refunds", UUID.randomUUID().toString(), Map.of("amount", 9_000));

        Response tooMuch = post("/v1/payments/" + p.id() + "/refunds", UUID.randomUUID().toString(),
                Map.of("amount", 1_001));

        assertThat(tooMuch.status()).isEqualTo(422);
        assertThat(tooMuch.body().get("error").get("code").asText()).isEqualTo("refund_exceeds_available");
    }

    @Test
    void ambiguous_refund_is_resolved_by_polling() {
        Response p = createPayment(10_000);
        psp.scriptRefund(TIMEOUT_CHARGED);

        Response r = post("/v1/payments/" + p.id() + "/refunds", UUID.randomUUID().toString(), Map.of("amount", 3_000));
        assertThat(r.status()).isEqualTo(202);
        assertThat(r.text("status")).isEqualTo("UNKNOWN");
        assertThat(get("/v1/payments/" + p.id()).body().get("refunded_amount").asLong()).isZero();

        resolver.resolveDue();

        assertThat(get("/v1/payments/" + p.id()).body().get("refunded_amount").asLong()).isEqualTo(3_000);
    }

    @Test
    void crash_during_psp_call_is_recovered_as_unknown_not_retried_elsewhere() {
        UUID paymentId = Ids.newId();
        state.createPayment(paymentId, MERCHANT, null, 1_000, "INR", CaptureMode.AUTOMATIC, 200);
        // Simulate: attempt row committed, then the process died before the PSP answered.
        state.startAttempt(paymentId, Ids.newId(), 1, "PSP_A");

        processor.process(paymentId);

        assertThat(get("/v1/payments/" + paymentId).text("status")).isEqualTo("UNKNOWN");
        assertThat(psp.authorizeCalls()).isZero();
    }

    @Test
    void rejects_invalid_requests() {
        Response noKey = post("/v1/payments", null, Map.of("amount", 100, "currency", "INR"));
        Response negative = post("/v1/payments", "k-" + UUID.randomUUID(), Map.of("amount", -5, "currency", "INR"));
        Response badCcy = post("/v1/payments", "k-" + UUID.randomUUID(), Map.of("amount", 5, "currency", "inr"));

        assertThat(noKey.status()).isEqualTo(400);
        assertThat(negative.status()).isEqualTo(400);
        assertThat(badCcy.status()).isEqualTo(400);
    }
}
