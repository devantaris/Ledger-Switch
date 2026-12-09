package com.ledgerswitch.webhooks;

import static com.ledgerswitch.support.FakePspClient.Mode.TIMEOUT_CHARGED;
import static com.ledgerswitch.support.FakePspClient.Mode.TIMEOUT_NOT_CHARGED;
import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerswitch.support.AbstractIntegrationTest;
import com.ledgerswitch.support.FakePspClient;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

class PspWebhookTest extends AbstractIntegrationTest {

    private static final String SECRET = "dev-webhook-secret";

    private ResponseEntity<String> send(String psp, Map<String, Object> event, String signatureOverride) throws Exception {
        String body = json.writeValueAsString(event);
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("X-Psp-Signature", signatureOverride != null ? signatureOverride : WebhookSignature.sign(SECRET, body));
        return http.postForEntity("/webhooks/psp/" + psp, new HttpEntity<>(body, h), String.class);
    }

    private static Map<String, Object> event(String type, FakePspClient.Charge c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("event_id", "evt_" + UUID.randomUUID());
        m.put("type", type);
        m.put("psp_reference", c.pspReference());
        m.put("merchant_reference", c.merchantReference().toString());
        m.put("amount", c.amount());
        m.put("currency", "INR");
        return m;
    }

    private String outcome(ResponseEntity<String> r) throws Exception {
        return json.readTree(r.getBody()).get("outcome").asText();
    }

    private FakePspClient.Charge onlyCharge() {
        assertThat(psp.successfulCharges()).hasSize(1);
        return psp.successfulCharges().getFirst();
    }

    @Test
    void webhook_resolves_an_unknown_payment_before_the_poller_does() throws Exception {
        psp.script("PSP_A", TIMEOUT_CHARGED);
        Response p = createPayment(4_000);
        assertThat(p.text("status")).isEqualTo("UNKNOWN");

        ResponseEntity<String> r = send("PSP_A", event("charge.captured", onlyCharge()), null);

        assertThat(r.getStatusCode().value()).isEqualTo(200);
        assertThat(outcome(r)).isEqualTo("CHANGED");
        assertThat(get("/v1/payments/" + p.id()).text("status")).isEqualTo("CAPTURED");
    }

    @Test
    void duplicate_webhook_is_applied_once() throws Exception {
        psp.script("PSP_A", TIMEOUT_CHARGED);
        Response p = createPayment(4_000);
        Map<String, Object> e = event("charge.captured", onlyCharge());

        String first = outcome(send("PSP_A", e, null));
        String second = outcome(send("PSP_A", e, null));

        assertThat(first).isEqualTo("CHANGED");
        assertThat(second).isEqualTo("DUPLICATE");
        assertThat(get("/v1/payments/" + p.id()).text("status")).isEqualTo("CAPTURED");
    }

    @Test
    void out_of_order_and_late_events_never_move_a_payment_backwards() throws Exception {
        psp.script("PSP_A", TIMEOUT_CHARGED);
        Response p = createPayment(4_000);
        FakePspClient.Charge c = onlyCharge();

        String captured = outcome(send("PSP_A", event("charge.captured", c), null));
        String lateAuthorized = outcome(send("PSP_A", event("charge.authorized", c), null));

        assertThat(captured).isEqualTo("CHANGED");
        assertThat(lateAuthorized).isEqualTo("IGNORED_STALE");
        assertThat(get("/v1/payments/" + p.id()).text("status")).isEqualTo("CAPTURED");
    }

    /** Regression found by the property test: "authorized" arrives, "captured" is lost. */
    @Test
    void auto_capture_payment_left_authorized_by_a_webhook_is_completed_by_the_resolver() throws Exception {
        psp.script("PSP_A", TIMEOUT_CHARGED);
        Response p = createPayment(4_000);

        assertThat(outcome(send("PSP_A", event("charge.authorized", onlyCharge()), null))).isEqualTo("CHANGED");
        assertThat(get("/v1/payments/" + p.id()).text("status")).isEqualTo("AUTHORIZED");

        resolver.resolveDue();

        assertThat(get("/v1/payments/" + p.id()).text("status")).isEqualTo("CAPTURED");
    }

    @org.springframework.beans.factory.annotation.Autowired
    com.ledgerswitch.payments.UnknownResolver resolver;

    @Test
    void decline_webhook_fails_an_unknown_payment() throws Exception {
        psp.script("PSP_A", TIMEOUT_NOT_CHARGED);
        Response p = createPayment(4_000);
        UUID attemptId = UUID.fromString(p.body().get("attempts").get(0).get("id").asText());
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("event_id", "evt_" + UUID.randomUUID());
        e.put("type", "charge.declined");
        e.put("psp_reference", "pspa_x");
        e.put("merchant_reference", attemptId.toString());
        e.put("decline_code", "DO_NOT_HONOR");

        assertThat(outcome(send("PSP_A", e, null))).isEqualTo("CHANGED");
        Response after = get("/v1/payments/" + p.id());
        assertThat(after.text("status")).isEqualTo("FAILED");
        assertThat(after.text("failure_code")).isEqualTo("DO_NOT_HONOR");
    }

    @Test
    void forged_webhook_is_rejected() throws Exception {
        psp.script("PSP_A", TIMEOUT_CHARGED);
        Response p = createPayment(4_000);

        ResponseEntity<String> r = send("PSP_A", event("charge.captured", onlyCharge()), "sha256=deadbeef");

        assertThat(r.getStatusCode().value()).isEqualTo(401);
        assertThat(get("/v1/payments/" + p.id()).text("status")).isEqualTo("UNKNOWN");
    }

    @Test
    void refund_webhook_completes_an_ambiguous_refund() throws Exception {
        Response p = createPayment(10_000);
        psp.scriptRefund(TIMEOUT_CHARGED);
        Response refund = post("/v1/payments/" + p.id() + "/refunds", UUID.randomUUID().toString(),
                Map.of("amount", 2_500));
        assertThat(refund.text("status")).isEqualTo("UNKNOWN");

        Map<String, Object> e = new LinkedHashMap<>();
        e.put("event_id", "evt_" + UUID.randomUUID());
        e.put("type", "refund.succeeded");
        e.put("refund_reference", refund.text("id"));
        e.put("amount", 2_500);

        assertThat(outcome(send(p.text("psp"), e, null))).isEqualTo("CHANGED");
        assertThat(get("/v1/payments/" + p.id()).body().get("refunded_amount").asLong()).isEqualTo(2_500);
    }
}
