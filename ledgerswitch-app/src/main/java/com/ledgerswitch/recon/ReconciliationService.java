package com.ledgerswitch.recon;

import com.ledgerswitch.common.Ids;
import com.ledgerswitch.ledger.Accounts;
import com.ledgerswitch.ledger.JournalKind;
import com.ledgerswitch.ledger.JournalRequest;
import com.ledgerswitch.ledger.LedgerService;
import com.ledgerswitch.payments.AttemptRepository;
import com.ledgerswitch.payments.AttemptStatus;
import com.ledgerswitch.payments.Payment;
import com.ledgerswitch.payments.PaymentAttempt;
import com.ledgerswitch.payments.PaymentRepository;
import com.ledgerswitch.payments.UnknownResolver;
import com.ledgerswitch.psp.PspGateway;
import com.ledgerswitch.psp.SettlementRow;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Matches a PSP's daily settlement file against our captured payments, row by row on psp_reference:
 * <ul>
 *   <li>MATCHED — post a SETTLEMENT journal (bank cash up, PSP receivable down), exactly once.</li>
 *   <li>MISSING_IN_LEDGER — usually a lost webhook; auto-fix by asking the PSP's status API.</li>
 *   <li>MISSING_IN_PSP — we think it was captured, the PSP file disagrees: flag for review.</li>
 *   <li>AMOUNT_MISMATCH — flag as an exception; never "fix" money automatically.</li>
 * </ul>
 * Re-running a day is safe: settlement journals are keyed by reference.
 */
@Service
public class ReconciliationService {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationService.class);

    public enum Bucket {
        MATCHED, MISSING_IN_LEDGER, MISSING_IN_PSP, AMOUNT_MISMATCH
    }

    public enum Resolution {
        NONE_NEEDED, AUTO_RESOLVED, OPEN
    }

    public record RunSummary(UUID id, String psp, LocalDate settlementDate, String status, int fileRows, int matched,
                             int missingInLedger, int missingInPsp, int amountMismatch, int autoResolved,
                             String error, OffsetDateTime startedAt, OffsetDateTime finishedAt) {
    }

    public record Item(String bucket, String resolution, String pspReference, String merchantReference,
                       UUID paymentId, Long ledgerAmount, Long pspAmount, String details) {
    }

    private final PspGateway gateway;
    private final PaymentRepository payments;
    private final AttemptRepository attempts;
    private final UnknownResolver resolver;
    private final LedgerService ledger;
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;

    public ReconciliationService(PspGateway gateway, PaymentRepository payments, AttemptRepository attempts,
                                 UnknownResolver resolver, LedgerService ledger, JdbcClient jdbc,
                                 TransactionTemplate tx) {
        this.gateway = gateway;
        this.payments = payments;
        this.attempts = attempts;
        this.resolver = resolver;
        this.ledger = ledger;
        this.jdbc = jdbc;
        this.tx = tx;
    }

    public RunSummary run(String psp, LocalDate date) {
        UUID runId = Ids.newId();
        jdbc.sql("INSERT INTO recon_runs (id, psp, settlement_date, status) VALUES (:id, :psp, :d, 'RUNNING')")
                .param("id", runId).param("psp", psp).param("d", date).update();
        try {
            reconcile(runId, psp, date);
        } catch (RuntimeException e) {
            log.error("Reconciliation {} for {} {} failed", runId, psp, date, e);
            jdbc.sql("UPDATE recon_runs SET status = 'FAILED', error = :e, finished_at = now() WHERE id = :id")
                    .param("e", String.valueOf(e.getMessage())).param("id", runId).update();
        }
        return summary(runId).orElseThrow();
    }

    private void reconcile(UUID runId, String psp, LocalDate date) {
        List<SettlementRow> rows = gateway.settlement(psp, date);
        OffsetDateTime from = date.atStartOfDay().atOffset(ZoneOffset.UTC);
        Map<String, Payment> ours = payments.capturedBetween(psp, from, from.plusDays(1)).stream()
                .filter(p -> p.pspReference() != null)
                .collect(Collectors.toMap(Payment::pspReference, Function.identity(), (a, b) -> a));

        Map<Bucket, Integer> counts = new HashMap<>();
        int autoResolved = 0;
        Set<String> seen = new HashSet<>();

        for (SettlementRow row : rows) {
            seen.add(row.pspReference());
            Payment p = ours.get(row.pspReference());
            Bucket bucket;
            Resolution resolution;
            String details = null;

            if (p == null) {
                bucket = Bucket.MISSING_IN_LEDGER;
                Optional<Payment> fixed = autoResolve(psp, row);
                if (fixed.isPresent() && fixed.get().amount() == row.amount()) {
                    p = fixed.get();
                    settle(p, row);
                    resolution = Resolution.AUTO_RESOLVED;
                    details = "resolved via PSP status API";
                    autoResolved++;
                } else {
                    resolution = Resolution.OPEN;
                    details = fixed.isPresent() ? "resolved but amount differs" : "no matching capture in ledger";
                }
            } else if (p.amount() != row.amount()) {
                bucket = Bucket.AMOUNT_MISMATCH;
                resolution = Resolution.OPEN;
                details = "ledger " + p.amount() + " vs psp " + row.amount();
            } else {
                bucket = Bucket.MATCHED;
                resolution = Resolution.NONE_NEEDED;
                settle(p, row);
            }
            counts.merge(bucket, 1, Integer::sum);
            insertItem(runId, bucket, resolution, row.pspReference(), row.merchantReference(),
                    p == null ? null : p.id(), p == null ? null : p.amount(), row.amount(), details);
        }

        for (Payment p : ours.values()) {
            if (!seen.contains(p.pspReference())) {
                counts.merge(Bucket.MISSING_IN_PSP, 1, Integer::sum);
                insertItem(runId, Bucket.MISSING_IN_PSP, Resolution.OPEN, p.pspReference(), null, p.id(), p.amount(),
                        null, "captured in ledger but absent from settlement file");
            }
        }

        jdbc.sql("""
                UPDATE recon_runs SET status = 'COMPLETED', file_rows = :rows, matched = :m, missing_in_ledger = :ml,
                       missing_in_psp = :mp, amount_mismatch = :am, auto_resolved = :ar, finished_at = now()
                 WHERE id = :id
                """)
                .param("rows", rows.size())
                .param("m", counts.getOrDefault(Bucket.MATCHED, 0))
                .param("ml", counts.getOrDefault(Bucket.MISSING_IN_LEDGER, 0))
                .param("mp", counts.getOrDefault(Bucket.MISSING_IN_PSP, 0))
                .param("am", counts.getOrDefault(Bucket.AMOUNT_MISMATCH, 0))
                .param("ar", autoResolved)
                .param("id", runId).update();
        log.info("Recon {} {}: {} rows, {}", psp, date, rows.size(), counts);
    }

    /** A capture we have no record of: typically an UNKNOWN attempt whose webhook was lost. */
    private Optional<Payment> autoResolve(String psp, SettlementRow row) {
        Optional<PaymentAttempt> attempt = parse(row.merchantReference()).flatMap(attempts::find)
                .filter(a -> a.psp().equals(psp));
        if (attempt.isEmpty()) {
            return Optional.empty();
        }
        PaymentAttempt a = attempt.get();
        if (a.status() == AttemptStatus.UNKNOWN || a.status() == AttemptStatus.PENDING) {
            resolver.resolveAttempt(a);
        }
        resolver.completeAutoCapture(a.paymentId());
        return payments.find(a.paymentId())
                .filter(p -> p.status().isCaptured() && row.pspReference().equals(p.pspReference()));
    }

    private void settle(Payment p, SettlementRow row) {
        tx.executeWithoutResult(s -> ledger.post(
                JournalRequest.builder("settlement:" + p.psp() + ":" + row.pspReference(), JournalKind.SETTLEMENT)
                        .payment(p.id())
                        .description("Settlement of " + row.pspReference())
                        .debit(Accounts.bankCash(p.currency()), row.amount())
                        .credit(Accounts.pspReceivable(p.psp(), p.currency()), row.amount())
                        .build()));
    }

    private void insertItem(UUID runId, Bucket bucket, Resolution resolution, String pspRef, String merchantRef,
                            UUID paymentId, Long ledgerAmount, Long pspAmount, String details) {
        jdbc.sql("""
                INSERT INTO recon_items (run_id, bucket, resolution, psp_reference, merchant_reference, payment_id,
                                         ledger_amount, psp_amount, details)
                VALUES (:run, :b, :r, :psp, :mref, :pid, :la, :pa, :d)
                """)
                .param("run", runId).param("b", bucket.name()).param("r", resolution.name()).param("psp", pspRef)
                .param("mref", merchantRef).param("pid", paymentId).param("la", ledgerAmount).param("pa", pspAmount)
                .param("d", details).update();
    }

    public Optional<RunSummary> summary(UUID runId) {
        return jdbc.sql("SELECT * FROM recon_runs WHERE id = :id").param("id", runId)
                .query((rs, n) -> new RunSummary(rs.getObject("id", UUID.class), rs.getString("psp"),
                        rs.getObject("settlement_date", LocalDate.class), rs.getString("status"), rs.getInt("file_rows"),
                        rs.getInt("matched"), rs.getInt("missing_in_ledger"), rs.getInt("missing_in_psp"),
                        rs.getInt("amount_mismatch"), rs.getInt("auto_resolved"), rs.getString("error"),
                        rs.getObject("started_at", OffsetDateTime.class),
                        rs.getObject("finished_at", OffsetDateTime.class)))
                .optional();
    }

    public List<RunSummary> recentRuns(int limit) {
        return jdbc.sql("SELECT id FROM recon_runs ORDER BY started_at DESC LIMIT :n").param("n", limit)
                .query(UUID.class).list().stream().map(id -> summary(id).orElseThrow()).toList();
    }

    public List<Item> items(UUID runId) {
        return jdbc.sql("""
                SELECT bucket, resolution, psp_reference, merchant_reference, payment_id, ledger_amount, psp_amount,
                       details FROM recon_items WHERE run_id = :id ORDER BY id
                """).param("id", runId)
                .query((rs, n) -> new Item(rs.getString("bucket"), rs.getString("resolution"),
                        rs.getString("psp_reference"), rs.getString("merchant_reference"),
                        rs.getObject("payment_id", UUID.class), (Long) rs.getObject("ledger_amount"),
                        (Long) rs.getObject("psp_amount"), rs.getString("details")))
                .list();
    }

    private static Optional<UUID> parse(String s) {
        try {
            return Optional.of(UUID.fromString(s));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }
}
