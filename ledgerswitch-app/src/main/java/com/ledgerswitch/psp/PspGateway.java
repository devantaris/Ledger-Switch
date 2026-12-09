package com.ledgerswitch.psp;

import com.ledgerswitch.routing.Router;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

/**
 * Everything the payment engine uses to talk to PSPs. Adds the circuit breaker
 * (authorize only), feeds routing statistics and records per-PSP metrics.
 */
@Component
public class PspGateway {

    private final PspClient client;
    private final Router router;
    private final MeterRegistry meters;

    public PspGateway(PspClient client, Router router, MeterRegistry meters) {
        this.client = client;
        this.router = router;
        this.meters = meters;
    }

    public PspResult authorize(String psp, AuthorizeCommand command) {
        CircuitBreaker breaker = router.breaker(psp);
        if (!breaker.tryAcquirePermission()) {
            return outcome(psp, "authorize", new PspResult.NotSent("CIRCUIT_OPEN"), 0);
        }
        long start = System.nanoTime();
        PspResult result = client.authorize(psp, command);
        long nanos = System.nanoTime() - start;
        long ms = TimeUnit.NANOSECONDS.toMillis(nanos);

        switch (result) {
            // A decline means the PSP is healthy and answered; only transport/PSP errors trip the breaker.
            case PspResult.Approved a -> breaker.onSuccess(nanos, TimeUnit.NANOSECONDS);
            case PspResult.Declined d -> breaker.onSuccess(nanos, TimeUnit.NANOSECONDS);
            case PspResult.NotSent n -> breaker.onError(nanos, TimeUnit.NANOSECONDS, new PspFailure(n.reason()));
            case PspResult.Ambiguous a -> breaker.onError(nanos, TimeUnit.NANOSECONDS, new PspFailure(a.reason()));
        }
        router.recordOutcome(psp, result instanceof PspResult.Approved, ms);
        Timer.builder("ledgerswitch.psp.latency").tag("psp", psp).tag("op", "authorize")
                .register(meters).record(nanos, TimeUnit.NANOSECONDS);
        return outcome(psp, "authorize", result, ms);
    }

    public PspResult capture(String psp, String pspReference, long amount) {
        return outcome(psp, "capture", client.capture(psp, pspReference, amount), 0);
    }

    public PspResult refund(String psp, String pspReference, UUID refundId, long amount) {
        return outcome(psp, "refund", client.refund(psp, pspReference, refundId, amount), 0);
    }

    public PspLookup lookupCharge(String psp, UUID merchantReference) {
        return client.lookupCharge(psp, merchantReference);
    }

    public PspLookup lookupRefund(String psp, UUID refundId) {
        return client.lookupRefund(psp, refundId);
    }

    public List<SettlementRow> settlement(String psp, LocalDate date) {
        return client.settlement(psp, date);
    }

    private PspResult outcome(String psp, String op, PspResult result, long ms) {
        String kind = switch (result) {
            case PspResult.Approved a -> "approved";
            case PspResult.Declined d -> "declined";
            case PspResult.NotSent n -> "not_sent";
            case PspResult.Ambiguous a -> "ambiguous";
        };
        meters.counter("ledgerswitch.psp.outcomes", "psp", psp, "op", op, "outcome", kind).increment();
        return result;
    }

    static final class PspFailure extends RuntimeException {
        PspFailure(String reason) {
            super(reason, null, false, false);
        }
    }
}
