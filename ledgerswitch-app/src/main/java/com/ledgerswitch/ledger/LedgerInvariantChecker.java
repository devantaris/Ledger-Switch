package com.ledgerswitch.ledger;

import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Checks the money invariants across the whole database. Run after every test, exposed at
 * {@code GET /admin/ledger/invariants}, and cheap enough to run on a schedule in production.
 */
@Component
public class LedgerInvariantChecker {

    private final JdbcClient jdbc;

    public LedgerInvariantChecker(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record Violation(String invariant, String detail) {
    }

    /** Number of distinct invariants {@link #check()} verifies. */
    public static final int CHECKS = 8;

    @Transactional(readOnly = true)
    public List<Violation> check() {
        List<Violation> v = new ArrayList<>();

        // 1. Every journal sums to zero per currency.
        jdbc.sql("""
                SELECT j.reference || ' ' || p.currency || ' sum=' || sum(p.amount)
                  FROM journal_entries j JOIN postings p ON p.journal_id = j.id
                 GROUP BY j.reference, p.currency HAVING sum(p.amount) <> 0
                """).query(String.class).list()
                .forEach(d -> v.add(new Violation("journal_balanced", d)));

        // 2. Every journal has at least two legs.
        jdbc.sql("""
                SELECT j.reference FROM journal_entries j LEFT JOIN postings p ON p.journal_id = j.id
                 GROUP BY j.reference HAVING count(p.id) < 2
                """).query(String.class).list()
                .forEach(d -> v.add(new Violation("journal_has_two_legs", d)));

        // 3. The whole ledger (trial balance) is zero per currency.
        jdbc.sql("SELECT currency || ' sum=' || sum(amount) FROM postings GROUP BY currency HAVING sum(amount) <> 0")
                .query(String.class).list()
                .forEach(d -> v.add(new Violation("trial_balance_zero", d)));

        // 4. No payment has two captures (also enforced by a unique index).
        jdbc.sql("""
                SELECT payment_id::text FROM journal_entries WHERE kind = 'CAPTURE' AND payment_id IS NOT NULL
                 GROUP BY payment_id HAVING count(*) > 1
                """).query(String.class).list()
                .forEach(d -> v.add(new Violation("single_capture", d)));

        // 5. A payment has a CAPTURE journal if and only if it is in a captured state,
        //    and that journal debits exactly the captured amount.
        jdbc.sql("""
                SELECT p.id::text || ' status=' || p.status || ' captured=' || p.captured_amount
                       || ' ledger=' || COALESCE(c.debited, 0)
                  FROM payments p
                  LEFT JOIN (SELECT j.payment_id, sum(po.amount) FILTER (WHERE po.amount > 0) AS debited
                               FROM journal_entries j JOIN postings po ON po.journal_id = j.id
                              WHERE j.kind = 'CAPTURE' GROUP BY j.payment_id) c ON c.payment_id = p.id
                 WHERE (p.status IN ('CAPTURED', 'PARTIALLY_REFUNDED', 'REFUNDED')) <> (c.payment_id IS NOT NULL)
                    OR COALESCE(c.debited, 0) <> p.captured_amount
                """).query(String.class).list()
                .forEach(d -> v.add(new Violation("capture_matches_ledger", d)));

        // 6. Refund journals add up to the payment's refunded_amount.
        jdbc.sql("""
                SELECT p.id::text || ' refunded=' || p.refunded_amount || ' ledger=' || COALESCE(r.debited, 0)
                  FROM payments p
                  LEFT JOIN (SELECT j.payment_id, sum(po.amount) FILTER (WHERE po.amount > 0) AS debited
                               FROM journal_entries j JOIN postings po ON po.journal_id = j.id
                              WHERE j.kind = 'REFUND' GROUP BY j.payment_id) r ON r.payment_id = p.id
                 WHERE COALESCE(r.debited, 0) <> p.refunded_amount
                """).query(String.class).list()
                .forEach(d -> v.add(new Violation("refunds_match_ledger", d)));

        // 7. Successful refunds add up to refunded_amount.
        jdbc.sql("""
                SELECT p.id::text FROM payments p
                  LEFT JOIN (SELECT payment_id, sum(amount) AS s FROM refunds WHERE status = 'SUCCEEDED'
                              GROUP BY payment_id) r ON r.payment_id = p.id
                 WHERE COALESCE(r.s, 0) <> p.refunded_amount
                """).query(String.class).list()
                .forEach(d -> v.add(new Violation("refund_rows_match_payment", d)));

        // 8. At most one attempt per payment was ever charged.
        jdbc.sql("""
                SELECT payment_id::text FROM payment_attempts WHERE status IN ('AUTHORIZED', 'CAPTURED')
                 GROUP BY payment_id HAVING count(*) > 1
                """).query(String.class).list()
                .forEach(d -> v.add(new Violation("single_successful_attempt", d)));

        return v;
    }
}
