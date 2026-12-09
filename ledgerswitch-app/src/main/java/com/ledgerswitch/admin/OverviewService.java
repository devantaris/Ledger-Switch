package com.ledgerswitch.admin;

import com.ledgerswitch.ledger.LedgerInvariantChecker;
import com.ledgerswitch.recon.ReconciliationService;
import com.ledgerswitch.routing.Router;
import com.ledgerswitch.routing.SlidingWindowStats;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * One read model for the ops console's first screen, so the page makes one request per refresh
 * instead of five. The whole-database invariant check is cached briefly; everything else is a
 * cheap, indexed, time-windowed query.
 */
@Service
public class OverviewService {

    private static final long INVARIANT_CACHE_MS = 30_000;

    private final JdbcClient jdbc;
    private final LedgerInvariantChecker checker;
    private final Router router;
    private final ReconciliationService recon;

    private volatile CachedInvariants cachedInvariants;

    public OverviewService(JdbcClient jdbc, LedgerInvariantChecker checker, Router router,
                           ReconciliationService recon) {
        this.jdbc = jdbc;
        this.checker = checker;
        this.router = router;
        this.recon = recon;
    }

    private record CachedInvariants(long at, List<LedgerInvariantChecker.Violation> violations) {
    }

    public record Overview(Instant generatedAt, int windowMinutes, Volume volume, List<PspHealth> psps,
                           String routingStrategy, List<TrafficBucket> traffic, int bucketSeconds,
                           Books books, Attention attention, List<ReconciliationService.RunSummary> latestRecon,
                           long outboxBacklog) {
    }

    /** Payments created inside the window, by outcome. Amounts in minor units. */
    public record Volume(long total, long captured, long failed, long unknown, long inFlight, long refunded,
                         long capturedAmount, Double captureRate) {
    }

    public record PspHealth(String psp, String breaker, long successes, long failures, double successRate,
                            long avgLatencyMs, long attemptsInWindow, double trafficShare) {
    }

    public record TrafficBucket(Instant t, Map<String, Long> attempts, Map<String, Long> approved) {
    }

    /** The signature: the books' own proof that they balance. */
    public record Books(boolean balanced, List<CurrencyTotals> totals, long journals,
                        List<LedgerInvariantChecker.Violation> violations, int checksRun, Instant checkedAt) {
    }

    public record CurrencyTotals(String currency, long debits, long credits) {
    }

    /**
     * Something an operator may need to act on: a payment or refund whose outcome is not known yet,
     * or an auto-capture that never completed. {@code paymentId} always points at the payment.
     */
    public record StuckItem(String kind, UUID paymentId, UUID refundId, String status, long amount, String currency,
                            String psp, String reason, OffsetDateTime since, int pollCount,
                            OffsetDateTime nextPollAt, boolean manualReview) {
    }

    public record Attention(List<StuckItem> items, long unknownCount, long unknownRefundCount, long reviewCount,
                            long stuckCaptureCount, long openReconBreaks) {
    }

    public Overview overview(int minutes, int bucketSeconds) {
        return new Overview(Instant.now(), minutes, volume(minutes), psps(minutes), router.strategy().name(),
                traffic(minutes, bucketSeconds), bucketSeconds, books(), attention(), latestRecon(),
                jdbc.sql("SELECT count(*) FROM outbox WHERE published_at IS NULL").query(Long.class).single());
    }

    private Volume volume(int minutes) {
        return jdbc.sql("""
                SELECT count(*) AS total,
                       count(*) FILTER (WHERE status IN ('CAPTURED','PARTIALLY_REFUNDED','REFUNDED')) AS captured,
                       count(*) FILTER (WHERE status = 'FAILED') AS failed,
                       count(*) FILTER (WHERE status = 'UNKNOWN') AS unknown,
                       count(*) FILTER (WHERE status IN ('CREATED','PROCESSING','AUTHORIZED')) AS in_flight,
                       count(*) FILTER (WHERE status IN ('PARTIALLY_REFUNDED','REFUNDED')) AS refunded,
                       COALESCE(sum(captured_amount), 0) AS captured_amount
                  FROM payments WHERE created_at > now() - make_interval(mins => :m)
                """)
                .param("m", minutes)
                .query((rs, n) -> {
                    long captured = rs.getLong("captured");
                    long failed = rs.getLong("failed");
                    long decided = captured + failed;
                    return new Volume(rs.getLong("total"), captured, failed, rs.getLong("unknown"),
                            rs.getLong("in_flight"), rs.getLong("refunded"), rs.getLong("captured_amount"),
                            decided == 0 ? null : (double) captured / decided);
                })
                .single();
    }

    private List<PspHealth> psps(int minutes) {
        Map<String, Long> attempts = new LinkedHashMap<>();
        jdbc.sql("""
                SELECT psp, count(*) AS n FROM payment_attempts
                 WHERE created_at > now() - make_interval(mins => :m) AND status <> 'NOT_SENT' GROUP BY psp
                """).param("m", minutes)
                .query((rs, n) -> attempts.put(rs.getString("psp"), rs.getLong("n"))).list();
        long total = attempts.values().stream().mapToLong(Long::longValue).sum();
        Map<String, SlidingWindowStats.Snapshot> snaps = router.snapshots();
        List<PspHealth> out = new ArrayList<>();
        for (String psp : router.psps()) {
            SlidingWindowStats.Snapshot s = snaps.get(psp);
            long n = attempts.getOrDefault(psp, 0L);
            out.add(new PspHealth(psp, router.breaker(psp).getState().name(), s.successes(), s.failures(),
                    s.total() == 0 ? 0 : (double) s.successes() / s.total(), s.avgLatencyMs(), n,
                    total == 0 ? 0 : (double) n / total));
        }
        return out;
    }

    private List<TrafficBucket> traffic(int minutes, int bucketSeconds) {
        Map<Long, TrafficBucket> buckets = new LinkedHashMap<>();
        long now = Instant.now().getEpochSecond();
        long first = (now - minutes * 60L) / bucketSeconds * bucketSeconds;
        for (long t = first; t <= now; t += bucketSeconds) {
            buckets.put(t, new TrafficBucket(Instant.ofEpochSecond(t), new LinkedHashMap<>(), new LinkedHashMap<>()));
        }
        jdbc.sql("""
                SELECT (floor(extract(epoch FROM created_at) / :b) * :b)::bigint AS t, psp,
                       count(*) AS n,
                       count(*) FILTER (WHERE status IN ('AUTHORIZED','CAPTURED')) AS ok
                  FROM payment_attempts
                 WHERE created_at > now() - make_interval(mins => :m) AND status <> 'NOT_SENT'
                 GROUP BY 1, 2
                """)
                .param("b", bucketSeconds).param("m", minutes)
                .query((rs, n) -> {
                    TrafficBucket b = buckets.get(rs.getLong("t"));
                    if (b != null) {
                        b.attempts().put(rs.getString("psp"), rs.getLong("n"));
                        b.approved().put(rs.getString("psp"), rs.getLong("ok"));
                    }
                    return null;
                }).list();
        return new ArrayList<>(buckets.values());
    }

    private Books books() {
        CachedInvariants c = cachedInvariants;
        long nowMs = System.currentTimeMillis();
        if (c == null || nowMs - c.at() > INVARIANT_CACHE_MS) {
            c = new CachedInvariants(nowMs, checker.check());
            cachedInvariants = c;
        }
        List<CurrencyTotals> totals = jdbc.sql("""
                SELECT currency, COALESCE(sum(amount) FILTER (WHERE amount > 0), 0) AS dr,
                       COALESCE(-sum(amount) FILTER (WHERE amount < 0), 0) AS cr
                  FROM postings GROUP BY currency ORDER BY currency
                """).query((rs, n) -> new CurrencyTotals(rs.getString("currency"), rs.getLong("dr"),
                rs.getLong("cr"))).list();
        long journals = jdbc.sql("SELECT count(*) FROM journal_entries").query(Long.class).single();
        boolean balanced = c.violations().isEmpty() && totals.stream().allMatch(t -> t.debits() == t.credits());
        return new Books(balanced, totals, journals, c.violations(), LedgerInvariantChecker.CHECKS,
                Instant.ofEpochMilli(c.at()));
    }

    private Attention attention() {
        List<StuckItem> items = jdbc.sql("""
                (SELECT 'payment' AS kind, p.id AS payment_id, NULL::uuid AS refund_id, p.status, p.amount,
                        p.currency, a.psp, COALESCE(a.error_code, 'UNKNOWN') AS reason, a.created_at AS since,
                        a.poll_count, a.next_poll_at, a.error_code = 'MANUAL_REVIEW' AS manual_review
                   FROM payments p JOIN payment_attempts a ON a.payment_id = p.id AND a.status = 'UNKNOWN'
                  WHERE p.status = 'UNKNOWN')
                UNION ALL
                (SELECT 'refund', r.payment_id, r.id, r.status, r.amount, p.currency, p.psp,
                        COALESCE(r.error_code, 'UNKNOWN'), r.created_at, r.poll_count, r.next_poll_at, false
                   FROM refunds r JOIN payments p ON p.id = r.payment_id
                  WHERE r.status = 'UNKNOWN')
                UNION ALL
                (SELECT 'capture', p.id, NULL::uuid, p.status, p.amount, p.currency, p.psp, 'CAPTURE_PENDING',
                        p.updated_at, 0, NULL::timestamptz, false
                   FROM payments p
                  WHERE p.status = 'AUTHORIZED' AND p.capture_mode = 'AUTOMATIC'
                    AND p.updated_at < now() - interval '30 seconds')
                ORDER BY since LIMIT 50
                """)
                .query((rs, n) -> new StuckItem(rs.getString("kind"), rs.getObject("payment_id", UUID.class),
                        rs.getObject("refund_id", UUID.class), rs.getString("status"), rs.getLong("amount"),
                        rs.getString("currency"), rs.getString("psp"), rs.getString("reason"),
                        rs.getObject("since", OffsetDateTime.class), rs.getInt("poll_count"),
                        rs.getObject("next_poll_at", OffsetDateTime.class), rs.getBoolean("manual_review")))
                .list();
        long unknown = jdbc.sql("SELECT count(*) FROM payments WHERE status = 'UNKNOWN'").query(Long.class).single();
        long unknownRefunds = jdbc.sql("SELECT count(*) FROM refunds WHERE status = 'UNKNOWN'")
                .query(Long.class).single();
        long review = jdbc.sql("""
                SELECT count(*) FROM payment_attempts WHERE status = 'UNKNOWN' AND error_code = 'MANUAL_REVIEW'
                """).query(Long.class).single();
        long stuckCapture = jdbc.sql("""
                SELECT count(*) FROM payments WHERE status = 'AUTHORIZED' AND capture_mode = 'AUTOMATIC'
                   AND updated_at < now() - interval '30 seconds'
                """).query(Long.class).single();
        long openBreaks = jdbc.sql("""
                SELECT count(*) FROM recon_items i
                  JOIN (SELECT DISTINCT ON (psp) id FROM recon_runs WHERE status = 'COMPLETED'
                         ORDER BY psp, started_at DESC) latest ON latest.id = i.run_id
                 WHERE i.resolution = 'OPEN'
                """).query(Long.class).single();
        return new Attention(items, unknown, unknownRefunds, review, stuckCapture, openBreaks);
    }

    private List<ReconciliationService.RunSummary> latestRecon() {
        return jdbc.sql("""
                SELECT DISTINCT ON (psp) id FROM recon_runs ORDER BY psp, started_at DESC
                """).query(UUID.class).list().stream()
                .map(id -> recon.summary(id).orElseThrow())
                .toList();
    }
}
