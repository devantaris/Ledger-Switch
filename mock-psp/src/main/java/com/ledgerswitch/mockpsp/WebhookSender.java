package com.ledgerswitch.mockpsp;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * Sends signed webhooks with realistic misbehaviour: late, duplicated, reordered or dropped,
 * and retried with backoff when the receiver fails.
 */
@Component
public class WebhookSender {

    private static final Logger log = LoggerFactory.getLogger(WebhookSender.class);
    private static final int MAX_DELIVERY_ATTEMPTS = 5;

    public record Event(String eventId, String type, String pspReference, String merchantReference, long amount,
                        String currency, String status, String declineCode, String refundReference) {
    }

    private final MockPspProperties props;
    private final ObjectMapper json;
    private final RestClient rest;
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(4);

    public WebhookSender(MockPspProperties props, ObjectMapper json, RestClient.Builder builder) {
        this.props = props;
        this.json = json;
        JdkClientHttpRequestFactory f = new JdkClientHttpRequestFactory();
        f.setReadTimeout(Duration.ofSeconds(5));
        this.rest = builder.requestFactory(f).build();
    }

    public static Event event(String type, Charge c, String refundReference, long amount, String status,
                              String declineCode) {
        return new Event("evt_" + UUID.randomUUID().toString().replace("-", ""), type, c.pspReference,
                c.merchantReference, amount, c.currency, status, declineCode, refundReference);
    }

    /** Delivers the events of one business action, applying the PSP's webhook knobs. */
    public void send(String psp, Behavior b, List<Event> events) {
        if (!props.webhook().enabled() || events.isEmpty()) {
            return;
        }
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        boolean reorder = events.size() > 1 && rnd.nextDouble() < b.webhookReorderRate();
        for (int i = 0; i < events.size(); i++) {
            Event e = events.get(i);
            if (rnd.nextDouble() < b.webhookDropRate()) {
                log.info("[{}] dropping webhook {} {}", psp, e.type(), e.eventId());
                continue;
            }
            int position = reorder ? events.size() - 1 - i : i;
            long delay = b.webhookDelayMs() + position * 150L + rnd.nextLong(50);
            schedule(psp, e, delay, 1);
            if (rnd.nextDouble() < b.webhookDuplicateRate()) {
                schedule(psp, e, delay + 300 + rnd.nextLong(500), 1);
            }
        }
    }

    private void schedule(String psp, Event e, long delayMs, int attempt) {
        scheduler.schedule(() -> deliver(psp, e, attempt), delayMs, TimeUnit.MILLISECONDS);
    }

    private void deliver(String psp, Event e, int attempt) {
        String url = props.webhook().urlTemplate().replace("{psp}", psp);
        try {
            String body = json.writeValueAsString(e);
            rest.post().uri(url)
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("X-Psp-Event-Id", e.eventId())
                    .header("X-Psp-Signature", "sha256=" + sign(body))
                    .body(body)
                    .retrieve()
                    .toBodilessEntity();
        } catch (Exception ex) {
            if (attempt < MAX_DELIVERY_ATTEMPTS) {
                long backoff = (long) (500 * Math.pow(2, attempt));
                log.debug("[{}] webhook {} attempt {} failed ({}); retrying in {}ms", psp, e.eventId(), attempt,
                        ex.getMessage(), backoff);
                schedule(psp, e, backoff, attempt + 1);
            } else {
                log.warn("[{}] giving up on webhook {} after {} attempts", psp, e.eventId(), attempt);
            }
        }
    }

    String sign(String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(props.webhook().secret().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return java.util.HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
    }
}
