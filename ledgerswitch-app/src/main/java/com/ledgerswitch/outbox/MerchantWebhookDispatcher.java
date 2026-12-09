package com.ledgerswitch.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ledgerswitch.payments.MerchantRepository;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HexFormat;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * Delivers payment events to the merchant's webhook URL. At-least-once: the merchant may see an
 * event twice (e.g. we crash after delivering but before recording it) and must dedupe on event_id.
 */
@Component
public class MerchantWebhookDispatcher {

    static final String CONSUMER = "merchant-webhooks";
    private static final Logger log = LoggerFactory.getLogger(MerchantWebhookDispatcher.class);

    private final ObjectMapper json;
    private final MerchantRepository merchants;
    private final ProcessedEvents processed;
    private final RestClient rest;
    private final String signingSecret;

    public MerchantWebhookDispatcher(ObjectMapper json, MerchantRepository merchants, ProcessedEvents processed,
                                     RestClient.Builder builder,
                                     @Value("${ledgerswitch.merchant-webhooks.secret:merchant-webhook-secret}")
                                     String signingSecret) {
        this.json = json;
        this.merchants = merchants;
        this.processed = processed;
        JdkClientHttpRequestFactory f = new JdkClientHttpRequestFactory();
        f.setReadTimeout(Duration.ofSeconds(5));
        this.rest = builder.requestFactory(f).build();
        this.signingSecret = signingSecret;
    }

    @KafkaListener(topics = "${ledgerswitch.outbox.topic}", groupId = CONSUMER)
    public void onEvent(String value) throws Exception {
        EventEnvelope env = json.readValue(value, EventEnvelope.class);
        String merchantId = env.data().path("merchant_id").asText(null);
        String url = merchantId == null ? null
                : merchants.find(UUID.fromString(merchantId)).map(MerchantRepository.Merchant::webhookUrl).orElse(null);
        if (url == null) {
            return; // no side effect, so nothing to deduplicate (and no commit on the hot path)
        }
        if (processed.alreadyProcessed(CONSUMER, env.eventId())) {
            return;
        }
        // Throws on failure -> the error handler retries with backoff.
        rest.post().uri(url).contentType(MediaType.APPLICATION_JSON)
                .header("X-LedgerSwitch-Event-Id", Long.toString(env.eventId()))
                .header("X-LedgerSwitch-Signature", sign(value))
                .body(value).retrieve().toBodilessEntity();
        log.debug("Delivered {} #{} to merchant {}", env.eventType(), env.eventId(), merchantId);
        processed.markProcessed(CONSUMER, env.eventId());
    }

    private String sign(String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(signingSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return "sha256=" + HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
    }
}
