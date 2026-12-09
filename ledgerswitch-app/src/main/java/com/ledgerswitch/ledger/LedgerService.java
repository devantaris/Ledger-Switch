package com.ledgerswitch.ledger;

import com.ledgerswitch.common.Ids;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The only writer of the ledger. Validates balance in Java (fail fast with a good message);
 * the database re-checks the same invariant at commit time, so a bug here cannot corrupt it.
 */
@Service
public class LedgerService {

    private final JdbcClient jdbc;

    public LedgerService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record PostResult(UUID journalId, boolean created) {
    }

    /**
     * Records the journal exactly once per {@code reference}. Posting a reference that already
     * exists is a no-op that returns the existing journal, which makes every caller safely retryable.
     * Joins the caller's transaction so the ledger effect commits atomically with the business change.
     */
    @Transactional(propagation = Propagation.REQUIRED)
    public PostResult post(JournalRequest request) {
        validate(request);

        Optional<UUID> existing = findJournalByReference(request.reference());
        if (existing.isPresent()) {
            return new PostResult(existing.get(), false);
        }

        UUID journalId = Ids.newId();
        int inserted = jdbc.sql("""
                INSERT INTO journal_entries (id, payment_id, kind, reference, description)
                VALUES (:id, :paymentId, :kind, :reference, :description)
                ON CONFLICT (reference) DO NOTHING
                """)
                .param("id", journalId)
                .param("paymentId", request.paymentId())
                .param("kind", request.kind().name())
                .param("reference", request.reference())
                .param("description", request.description())
                .update();
        if (inserted == 0) {
            // A concurrent transaction recorded the same effect first.
            return new PostResult(findJournalByReference(request.reference()).orElseThrow(), false);
        }

        Map<String, UUID> accountIds = new HashMap<>();
        for (JournalRequest.Line line : request.lines()) {
            UUID accountId = accountIds.computeIfAbsent(line.account().code(), c -> ensureAccount(line.account()));
            jdbc.sql("""
                    INSERT INTO postings (journal_id, account_id, amount, currency)
                    VALUES (:journalId, :accountId, :amount, :currency)
                    """)
                    .param("journalId", journalId)
                    .param("accountId", accountId)
                    .param("amount", line.amount())
                    .param("currency", line.account().currency())
                    .update();
        }
        return new PostResult(journalId, true);
    }

    static void validate(JournalRequest request) {
        if (request.lines().size() < 2) {
            throw new UnbalancedJournalException("journal " + request.reference() + " needs at least 2 postings");
        }
        Map<String, Long> sums = request.lines().stream().collect(Collectors.groupingBy(
                l -> l.account().currency(), Collectors.summingLong(JournalRequest.Line::amount)));
        sums.forEach((ccy, sum) -> {
            if (sum != 0) {
                throw new UnbalancedJournalException(
                        "journal " + request.reference() + " is unbalanced in " + ccy + " by " + sum);
            }
        });
        for (JournalRequest.Line l : request.lines()) {
            if (l.amount() == 0) {
                throw new UnbalancedJournalException("zero-amount posting in " + request.reference());
            }
        }
    }

    public Optional<UUID> findJournalByReference(String reference) {
        return jdbc.sql("SELECT id FROM journal_entries WHERE reference = :ref")
                .param("ref", reference)
                .query(UUID.class)
                .optional();
    }

    private UUID ensureAccount(Accounts.AccountRef ref) {
        // Read first: accounts almost always exist already, and a plain SELECT writes no WAL.
        Optional<UUID> existing = jdbc.sql("SELECT id FROM ledger_accounts WHERE code = :code")
                .param("code", ref.code()).query(UUID.class).optional();
        if (existing.isPresent()) {
            return existing.get();
        }
        jdbc.sql("""
                INSERT INTO ledger_accounts (id, code, type, currency)
                VALUES (:id, :code, :type, :currency)
                ON CONFLICT (code) DO NOTHING
                """)
                .param("id", Ids.newId())
                .param("code", ref.code())
                .param("type", ref.type().name())
                .param("currency", ref.currency())
                .update();
        return jdbc.sql("SELECT id FROM ledger_accounts WHERE code = :code")
                .param("code", ref.code())
                .query(UUID.class)
                .single();
    }

    /** Raw balance (debits positive). For liability/revenue accounts the "natural" balance is the negation. */
    public long balance(String accountCode) {
        return jdbc.sql("SELECT balance FROM account_balances WHERE code = :code")
                .param("code", accountCode)
                .query(Long.class)
                .optional()
                .orElse(0L);
    }

    public record AccountBalance(String code, String type, String currency, long balance) {
    }

    public List<AccountBalance> balances() {
        return jdbc.sql("SELECT code, type, currency, balance FROM account_balances ORDER BY code")
                .query(AccountBalance.class)
                .list();
    }

    public record PostingView(String reference, String kind, String account, long amount, String currency) {
    }

    public List<PostingView> postingsForPayment(UUID paymentId) {
        return jdbc.sql("""
                SELECT j.reference, j.kind, a.code AS account, p.amount, p.currency
                  FROM journal_entries j
                  JOIN postings p ON p.journal_id = j.id
                  JOIN ledger_accounts a ON a.id = p.account_id
                 WHERE j.payment_id = :pid
                 ORDER BY j.created_at, p.id
                """)
                .param("pid", paymentId)
                .query(PostingView.class)
                .list();
    }
}
