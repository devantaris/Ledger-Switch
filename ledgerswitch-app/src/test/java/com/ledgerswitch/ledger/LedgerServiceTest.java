package com.ledgerswitch.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ledgerswitch.common.Ids;
import com.ledgerswitch.support.AbstractIntegrationTest;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

class LedgerServiceTest extends AbstractIntegrationTest {

    @Autowired
    LedgerService ledger;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    TransactionTemplate tx;

    private static String ref(String prefix) {
        return prefix + ":" + UUID.randomUUID();
    }

    @Test
    void capture_with_fee_balances_to_zero() {
        UUID merchant = UUID.randomUUID();
        JournalRequest req = JournalRequest.builder(ref("capture"), JournalKind.CAPTURE)
                .debit(Accounts.pspReceivable("PSP_A", "INR"), 100_000)
                .credit(Accounts.merchantPayable(merchant, "INR"), 98_000)
                .credit(Accounts.feeRevenue("INR"), 2_000)
                .build();

        LedgerService.PostResult result = ledger.post(req);

        assertThat(result.created()).isTrue();
        assertThat(ledger.balance(Accounts.merchantPayable(merchant, "INR").code())).isEqualTo(-98_000);
    }

    @Test
    void same_reference_is_recorded_once() {
        UUID merchant = UUID.randomUUID();
        JournalRequest req = JournalRequest.builder(ref("capture"), JournalKind.CAPTURE)
                .debit(Accounts.pspReceivable("PSP_B", "INR"), 5_000)
                .credit(Accounts.merchantPayable(merchant, "INR"), 5_000)
                .build();

        LedgerService.PostResult first = ledger.post(req);
        LedgerService.PostResult second = ledger.post(req);

        assertThat(second.created()).isFalse();
        assertThat(second.journalId()).isEqualTo(first.journalId());
        assertThat(ledger.balance(Accounts.merchantPayable(merchant, "INR").code())).isEqualTo(-5_000);
    }

    @Test
    void unbalanced_journal_is_rejected_in_java() {
        JournalRequest req = JournalRequest.builder(ref("bad"), JournalKind.ADJUSTMENT)
                .debit(Accounts.bankCash("INR"), 100)
                .credit(Accounts.feeRevenue("INR"), 99)
                .build();

        assertThatThrownBy(() -> ledger.post(req)).isInstanceOf(UnbalancedJournalException.class);
    }

    @Test
    void unbalanced_journal_is_rejected_by_the_database_even_if_java_is_bypassed() {
        UUID account = ensureAccount("BYPASS_TEST_" + UUID.randomUUID());
        UUID journal = Ids.newId();

        assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
            jdbc.sql("INSERT INTO journal_entries (id, kind, reference) VALUES (:id, 'ADJUSTMENT', :ref)")
                    .param("id", journal).param("ref", ref("raw")).update();
            jdbc.sql("INSERT INTO postings (journal_id, account_id, amount, currency) VALUES (:j, :a, 100, 'INR')")
                    .param("j", journal).param("a", account).update();
            jdbc.sql("INSERT INTO postings (journal_id, account_id, amount, currency) VALUES (:j, :a, -1, 'INR')")
                    .param("j", journal).param("a", account).update();
        })).isInstanceOf(DataAccessException.class).hasStackTraceContaining("unbalanced");
    }

    @Test
    void journal_without_postings_is_rejected_by_the_database() {
        assertThatThrownBy(() -> tx.executeWithoutResult(s ->
                jdbc.sql("INSERT INTO journal_entries (id, kind, reference) VALUES (:id, 'ADJUSTMENT', :ref)")
                        .param("id", Ids.newId()).param("ref", ref("empty")).update()))
                .isInstanceOf(DataAccessException.class).hasStackTraceContaining("at least 2");
    }

    @Test
    void postings_cannot_be_updated_or_deleted() {
        String reference = ref("immutable");
        ledger.post(JournalRequest.builder(reference, JournalKind.ADJUSTMENT)
                .debit(Accounts.bankCash("INR"), 700)
                .credit(Accounts.feeRevenue("INR"), 700)
                .build());
        UUID journalId = ledger.findJournalByReference(reference).orElseThrow();

        assertThatThrownBy(() -> jdbc.sql("UPDATE postings SET amount = amount * 2 WHERE journal_id = :j")
                .param("j", journalId).update())
                .isInstanceOf(DataAccessException.class).hasStackTraceContaining("append-only");
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM postings WHERE journal_id = :j")
                .param("j", journalId).update())
                .isInstanceOf(DataAccessException.class).hasStackTraceContaining("append-only");
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM journal_entries WHERE id = :j")
                .param("j", journalId).update())
                .isInstanceOf(DataAccessException.class).hasStackTraceContaining("append-only");
    }

    @Test
    void a_payment_can_only_be_captured_once_even_with_different_references() {
        UUID payment = UUID.randomUUID();
        ledger.post(JournalRequest.builder(ref("capture"), JournalKind.CAPTURE).payment(payment)
                .debit(Accounts.pspReceivable("PSP_A", "INR"), 100)
                .credit(Accounts.feeRevenue("INR"), 100)
                .build());

        assertThatThrownBy(() -> ledger.post(JournalRequest.builder(ref("capture"), JournalKind.CAPTURE).payment(payment)
                .debit(Accounts.pspReceivable("PSP_A", "INR"), 100)
                .credit(Accounts.feeRevenue("INR"), 100)
                .build()))
                .isInstanceOf(DataAccessException.class);
    }

    private UUID ensureAccount(String code) {
        UUID id = Ids.newId();
        jdbc.sql("INSERT INTO ledger_accounts (id, code, type, currency) VALUES (:id, :code, 'ASSET', 'INR')")
                .param("id", id).param("code", code).update();
        return id;
    }
}
