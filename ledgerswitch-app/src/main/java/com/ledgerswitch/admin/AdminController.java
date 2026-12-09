package com.ledgerswitch.admin;

import com.ledgerswitch.common.ApiException;
import com.ledgerswitch.ledger.LedgerInvariantChecker;
import com.ledgerswitch.ledger.LedgerService;
import com.ledgerswitch.payments.AttemptRepository;
import com.ledgerswitch.payments.Payment;
import com.ledgerswitch.payments.PaymentDtos.PaymentView;
import com.ledgerswitch.payments.PaymentDtos.RefundView;
import com.ledgerswitch.payments.PaymentRepository;
import com.ledgerswitch.payments.PaymentStatus;
import com.ledgerswitch.payments.RefundRepository;
import com.ledgerswitch.payments.UnknownResolver;
import com.ledgerswitch.psp.PspProperties;
import com.ledgerswitch.recon.ReconciliationService;
import com.ledgerswitch.routing.Router;
import com.ledgerswitch.routing.RoutingProperties;
import com.ledgerswitch.routing.SlidingWindowStats;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Operator endpoints backing the admin dashboard. Not authenticated: in a real deployment these
 * would sit behind an internal network / SSO, never on the merchant-facing ingress.
 */
@RestController
@RequestMapping("/admin")
public class AdminController {

    private final PaymentRepository payments;
    private final AttemptRepository attempts;
    private final RefundRepository refunds;
    private final LedgerService ledger;
    private final LedgerInvariantChecker invariants;
    private final Router router;
    private final ReconciliationService recon;
    private final UnknownResolver resolver;
    private final PspProperties psps;
    private final OverviewService overview;

    public AdminController(PaymentRepository payments, AttemptRepository attempts, RefundRepository refunds,
                           LedgerService ledger, LedgerInvariantChecker invariants, Router router,
                           ReconciliationService recon, UnknownResolver resolver, PspProperties psps,
                           OverviewService overview) {
        this.payments = payments;
        this.attempts = attempts;
        this.refunds = refunds;
        this.ledger = ledger;
        this.invariants = invariants;
        this.router = router;
        this.recon = recon;
        this.resolver = resolver;
        this.psps = psps;
        this.overview = overview;
    }

    // ---- payments

    @GetMapping("/payments")
    public List<PaymentView> payments(@RequestParam(required = false) PaymentStatus status,
                                      @RequestParam(required = false) UUID merchantId,
                                      @RequestParam(required = false) String q,
                                      @RequestParam(required = false)
                                      @org.springframework.format.annotation.DateTimeFormat(
                                              iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE_TIME)
                                      java.time.OffsetDateTime before,
                                      @RequestParam(defaultValue = "50") int limit) {
        return payments.search(merchantId, status, q, before, Math.max(1, Math.min(limit, 500))).stream()
                .map(p -> PaymentView.of(p, null)).toList();
    }

    @GetMapping("/payments/counts")
    public java.util.Map<String, Long> paymentCounts() {
        return payments.countsByStatus();
    }

    /** Everything the console's first screen needs, in one request. */
    @GetMapping("/overview")
    public OverviewService.Overview overview(@RequestParam(defaultValue = "15") int minutes,
                                             @RequestParam(defaultValue = "15") int bucketSeconds) {
        return overview.overview(Math.max(1, Math.min(minutes, 240)), Math.max(5, Math.min(bucketSeconds, 600)));
    }

    public record PaymentDetail(PaymentView payment, List<RefundView> refunds, List<LedgerService.PostingView> ledger) {
    }

    @GetMapping("/payments/{id}")
    public PaymentDetail payment(@PathVariable UUID id) {
        Payment p = payments.find(id).orElseThrow(() -> ApiException.notFound("payment"));
        return new PaymentDetail(PaymentView.of(p, attempts.forPayment(id)),
                refunds.forPayment(id).stream().map(RefundView::of).toList(), ledger.postingsForPayment(id));
    }

    // ---- ledger

    @GetMapping("/ledger/balances")
    public List<LedgerService.AccountBalance> balances() {
        return ledger.balances();
    }

    public record InvariantReport(boolean ok, List<LedgerInvariantChecker.Violation> violations) {
    }

    @GetMapping("/ledger/invariants")
    public InvariantReport invariants() {
        List<LedgerInvariantChecker.Violation> v = invariants.check();
        return new InvariantReport(v.isEmpty(), v);
    }

    // ---- routing

    public record PspRouting(String psp, String circuitBreaker, long successes, long failures,
                             double smoothedSuccessRate, long avgLatencyMs) {
    }

    public record RoutingView(String strategy, List<PspRouting> psps) {
    }

    @GetMapping("/routing")
    public RoutingView routing() {
        Map<String, SlidingWindowStats.Snapshot> snaps = router.snapshots();
        List<PspRouting> rows = router.psps().stream().map(p -> {
            SlidingWindowStats.Snapshot s = snaps.get(p);
            return new PspRouting(p, router.breaker(p).getState().name(), s.successes(), s.failures(),
                    Math.round(s.smoothedSuccessRate() * 10_000) / 10_000.0, s.avgLatencyMs());
        }).toList();
        return new RoutingView(router.strategy().name(), rows);
    }

    public record StrategyRequest(RoutingProperties.Strategy strategy) {
    }

    @PutMapping("/routing/strategy")
    public RoutingView setStrategy(@RequestBody StrategyRequest req) {
        if (req.strategy() == null) {
            throw ApiException.badRequest("invalid_strategy", "strategy must be SUCCESS_RATE or THOMPSON");
        }
        router.setStrategy(req.strategy());
        return routing();
    }

    @PostMapping("/routing/reset")
    public RoutingView resetRouting() {
        router.reset();
        return routing();
    }

    // ---- resolver & reconciliation

    @PostMapping("/resolver/run")
    public Map<String, Integer> runResolver() {
        return Map.of("examined", resolver.resolveDue());
    }

    public record ReconRequest(String psp, LocalDate date) {
    }

    @PostMapping("/recon/runs")
    public List<ReconciliationService.RunSummary> runRecon(@RequestBody(required = false) ReconRequest req) {
        LocalDate date = req == null || req.date() == null ? LocalDate.now(ZoneOffset.UTC) : req.date();
        List<String> targets = req == null || req.psp() == null ? psps.names() : List.of(req.psp());
        return targets.stream().map(p -> recon.run(p, date)).toList();
    }

    @GetMapping("/recon/runs")
    public List<ReconciliationService.RunSummary> reconRuns(@RequestParam(defaultValue = "20") int limit) {
        return recon.recentRuns(Math.min(limit, 200));
    }

    /**
     * A run and one page of its items, filtered and counted on the server. By default only the breaks
     * (items that are not plainly matched); {@code total} is the count for the filter, not for the page.
     */
    @GetMapping("/recon/runs/{id}")
    public Map<String, Object> reconRun(@PathVariable UUID id,
                                        @RequestParam(required = false) ReconciliationService.Bucket bucket,
                                        @RequestParam(defaultValue = "false") boolean includeMatched,
                                        @RequestParam(defaultValue = "0") int offset,
                                        @RequestParam(defaultValue = "200") int limit) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("run", recon.summary(id).orElseThrow(() -> ApiException.notFound("recon run")));
        ReconciliationService.ItemsPage page = recon.itemsPage(id, bucket == null ? null : bucket.name(),
                includeMatched, Math.max(0, offset), Math.max(1, Math.min(limit, 1000)));
        m.put("items", page.items());
        m.put("total", page.total());
        m.put("offset", page.offset());
        m.put("limit", page.limit());
        return m;
    }
}
