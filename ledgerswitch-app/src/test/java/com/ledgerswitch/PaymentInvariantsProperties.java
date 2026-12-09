package com.ledgerswitch;

import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerswitch.common.ApiException;
import com.ledgerswitch.ledger.LedgerInvariantChecker;
import com.ledgerswitch.payments.AttemptRepository;
import com.ledgerswitch.payments.PaymentAttempt;
import com.ledgerswitch.payments.PaymentDtos.CreatePaymentRequest;
import com.ledgerswitch.payments.PaymentDtos.RefundRequest;
import com.ledgerswitch.payments.PaymentRepository;
import com.ledgerswitch.payments.PaymentService;
import com.ledgerswitch.payments.UnknownResolver;
import com.ledgerswitch.routing.Router;
import com.ledgerswitch.support.FakePspClient;
import com.ledgerswitch.support.FakePspClient.Mode;
import com.ledgerswitch.support.FakePspConfiguration;
import com.ledgerswitch.support.TestcontainersConfiguration;
import com.ledgerswitch.webhooks.PspWebhookEvent;
import com.ledgerswitch.webhooks.WebhookProcessor;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.lifecycle.AfterContainer;
import net.jqwik.api.lifecycle.BeforeTry;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Property-based test: random interleavings of creates, client retries, PSP timeouts, declines,
 * duplicate / late / out-of-order webhooks, refunds and status polls. Whatever the sequence:
 * <ol>
 *   <li>all ledger invariants hold (balanced journals, single capture, rows agree with the ledger);</li>
 *   <li>no payment ever has more than one successful charge at the PSPs;</li>
 *   <li>once everything is resolved, money at the PSPs equals money in our ledger, in both directions.</li>
 * </ol>
 */
class PaymentInvariantsProperties {

    private static final UUID MERCHANT = UUID.fromString("00000000-0000-0000-0000-000000000042");
    private static final String[] PSPS = {"PSP_A", "PSP_B", "PSP_C"};
    private static ConfigurableApplicationContext ctx;

    sealed interface Op permits Create, Retry, Refund, Capture, Resolve, CaptureWebhook, StaleWebhook {
    }

    record Create(long amount, Mode a, Mode b, Mode c) implements Op {
    }

    record Retry() implements Op {
    }

    record Refund(int payment, int percent, Mode mode) implements Op {
    }

    record Capture(int payment) implements Op {
    }

    record Resolve() implements Op {
    }

    record CaptureWebhook(int payment, boolean duplicate) implements Op {
    }

    record StaleWebhook(int payment) implements Op {
    }

    static synchronized ConfigurableApplicationContext ctx() {
        if (ctx == null) {
            ctx = new SpringApplicationBuilder(LedgerSwitchApplication.class, TestcontainersConfiguration.class,
                    FakePspConfiguration.class)
                    .profiles("test")
                    // command-line args outrank application.yml (builder .properties() are only defaults)
                    .run("--server.port=0");
        }
        return ctx;
    }

    @AfterContainer
    static void close() {
        if (ctx != null) {
            ctx.close();
            ctx = null;
        }
    }

    private <T> T bean(Class<T> type) {
        return ctx().getBean(type);
    }

    @BeforeTry
    void resetRouting() {
        bean(Router.class).reset();
        bean(FakePspClient.class).clearScripts();
    }

    @Provide
    Arbitrary<List<Op>> operations() {
        Arbitrary<Mode> mode = Arbitraries.of(Mode.class);
        Arbitrary<Mode> refundMode = Arbitraries.of(Mode.APPROVE, Mode.APPROVE, Mode.TIMEOUT_CHARGED,
                Mode.TIMEOUT_NOT_CHARGED, Mode.DECLINE, Mode.CONNECT_FAIL);
        Arbitrary<Integer> idx = Arbitraries.integers().between(0, 5);
        Arbitrary<Op> create = Combinators.combine(Arbitraries.longs().between(100, 1_000_000), mode, mode, mode)
                .as(Create::new);
        Arbitrary<Op> refund = Combinators.combine(idx, Arbitraries.integers().between(1, 100), refundMode)
                .as(Refund::new);
        Arbitrary<Op> op = Arbitraries.frequencyOf(
                net.jqwik.api.Tuple.of(5, create),
                net.jqwik.api.Tuple.of(2, Arbitraries.just(new Retry())),
                net.jqwik.api.Tuple.of(3, refund),
                net.jqwik.api.Tuple.of(1, idx.map(Capture::new)),
                net.jqwik.api.Tuple.of(2, Arbitraries.just(new Resolve())),
                net.jqwik.api.Tuple.of(2, Combinators.combine(idx, Arbitraries.of(true, false)).as(CaptureWebhook::new)),
                net.jqwik.api.Tuple.of(1, idx.map(StaleWebhook::new)));
        return op.list().ofMinSize(1).ofMaxSize(25);
    }

    @Property(tries = 60)
    void money_is_never_lost_or_double_charged(@ForAll("operations") List<Op> ops) {
        PaymentService service = bean(PaymentService.class);
        FakePspClient psp = bean(FakePspClient.class);
        UnknownResolver resolver = bean(UnknownResolver.class);
        WebhookProcessor webhooks = bean(WebhookProcessor.class);
        AttemptRepository attempts = bean(AttemptRepository.class);
        PaymentRepository payments = bean(PaymentRepository.class);

        List<UUID> created = new ArrayList<>();
        String lastKey = null;
        CreatePaymentRequest lastRequest = null;

        for (Op op : ops) {
            try {
                switch (op) {
                    case Create c -> {
                        psp.clearScripts();
                        psp.script("PSP_A", c.a()).script("PSP_B", c.b()).script("PSP_C", c.c());
                        lastKey = UUID.randomUUID().toString();
                        lastRequest = new CreatePaymentRequest(c.amount(), "INR", null, null);
                        created.add(id(service.create(MERCHANT, lastKey, lastRequest)));
                    }
                    case Retry r -> {
                        if (lastKey != null) {
                            psp.clearScripts();
                            service.create(MERCHANT, lastKey, lastRequest);
                        }
                    }
                    case Refund r -> {
                        UUID pid = pick(created, r.payment());
                        if (pid != null) {
                            var p = payments.get(pid);
                            long amount = Math.max(1, p.capturedAmount() * r.percent() / 100);
                            psp.clearScripts();
                            psp.scriptRefund(r.mode());
                            service.refund(MERCHANT, pid, UUID.randomUUID().toString(),
                                    new RefundRequest(amount, "property"));
                        }
                    }
                    case Capture c -> {
                        UUID pid = pick(created, c.payment());
                        if (pid != null) {
                            service.capture(MERCHANT, pid);
                        }
                    }
                    case Resolve r -> resolver.resolveDue();
                    case CaptureWebhook w -> {
                        UUID pid = pick(created, w.payment());
                        if (pid != null) {
                            for (PaymentAttempt a : attempts.forPayment(pid)) {
                                var charge = psp.chargeFor(a.id());
                                if (charge != null && !"DECLINED".equals(charge.status())) {
                                    PspWebhookEvent e = new PspWebhookEvent("evt_" + UUID.randomUUID(),
                                            "charge.captured", charge.pspReference(), a.id().toString(),
                                            charge.amount(), "INR", "CAPTURED", null, null);
                                    webhooks.handle(a.psp(), e, "{}");
                                    if (w.duplicate()) {
                                        webhooks.handle(a.psp(), e, "{}");
                                    }
                                }
                            }
                        }
                    }
                    case StaleWebhook w -> {
                        UUID pid = pick(created, w.payment());
                        if (pid != null) {
                            for (PaymentAttempt a : attempts.forPayment(pid)) {
                                var charge = psp.chargeFor(a.id());
                                if (charge != null && !"DECLINED".equals(charge.status())) {
                                    webhooks.handle(a.psp(), new PspWebhookEvent("evt_" + UUID.randomUUID(),
                                            "charge.authorized", charge.pspReference(), a.id().toString(),
                                            charge.amount(), "INR", "AUTHORIZED", null, null), "{}");
                                }
                            }
                        }
                    }
                }
            } catch (ApiException expectedBusinessRejection) {
                // e.g. refund of a failed payment, over-refund, 409 in-progress: correct behaviour, not a bug
            }
            assertThat(bean(LedgerInvariantChecker.class).check()).as("invariants after " + op).isEmpty();
        }

        // Drain everything that is still UNKNOWN, then compare both sides of the books.
        psp.clearScripts();
        for (int i = 0; i < 3; i++) {
            resolver.resolveDue();
        }
        assertThat(bean(LedgerInvariantChecker.class).check()).isEmpty();

        JdbcClient jdbc = bean(JdbcClient.class);
        for (UUID pid : created) {
            List<PaymentAttempt> as = attempts.forPayment(pid);
            long chargedAtPsp = as.stream().map(a -> psp.chargeFor(a.id()))
                    .filter(c -> c != null && !"DECLINED".equals(c.status())).count();
            var p = payments.get(pid);
            assertThat(chargedAtPsp).as("successful PSP charges for " + pid).isLessThanOrEqualTo(1);
            assertThat(p.status().isCaptured()).as("payment %s is %s but PSP charges=%d", pid, p.status(), chargedAtPsp)
                    .isEqualTo(chargedAtPsp == 1);
        }

        Set<UUID> succeededRefunds = new HashSet<>(jdbc.sql("""
                SELECT r.id FROM refunds r JOIN payments p ON p.id = r.payment_id
                 WHERE r.status = 'SUCCEEDED' AND p.id IN (:ids)
                """).param("ids", created.isEmpty() ? List.of(UUID.randomUUID()) : created).query(UUID.class).list());
        Set<UUID> pspRefunds = new HashSet<>();
        Set<UUID> ourRefunds = new HashSet<>(jdbc.sql("SELECT id FROM refunds WHERE payment_id IN (:ids)")
                .param("ids", created.isEmpty() ? List.of(UUID.randomUUID()) : created).query(UUID.class).list());
        psp.allRefunds().stream().map(FakePspClient.RefundRec::refundId).filter(ourRefunds::contains)
                .forEach(pspRefunds::add);
        assertThat(succeededRefunds).as("refunds that moved money at the PSP").isEqualTo(pspRefunds);
    }

    private static UUID pick(List<UUID> ids, int i) {
        return ids.isEmpty() ? null : ids.get(i % ids.size());
    }

    private UUID id(PaymentService.ApiResponse r) {
        try {
            return UUID.fromString(bean(com.fasterxml.jackson.databind.ObjectMapper.class).readTree(r.body()).get("id")
                    .asText());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
