package com.ledgerswitch.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ledgerswitch.ledger.LedgerInvariantChecker;
import com.ledgerswitch.routing.Router;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;

/**
 * Base for tests against a real Postgres (and Redis). After every test the global money
 * invariants are checked: every journal balances, no payment is captured twice, payment rows
 * agree with the ledger. A test cannot pass while leaving the books inconsistent.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestcontainersConfiguration.class, FakePspConfiguration.class})
@ActiveProfiles("test")
public abstract class AbstractIntegrationTest {

    public static final UUID MERCHANT = UUID.fromString("00000000-0000-0000-0000-000000000042");

    @Autowired
    protected LedgerInvariantChecker invariantChecker;
    @Autowired
    protected FakePspClient psp;
    @Autowired
    protected Router router;
    @Autowired
    protected TestRestTemplate http;
    @Autowired
    protected ObjectMapper json;

    @BeforeEach
    void resetFakes() {
        psp.reset();
        router.reset();
    }

    @AfterEach
    void moneyInvariantsHold() {
        assertThat(invariantChecker.check()).as("ledger invariants").isEmpty();
    }

    protected record Response(int status, JsonNode body, HttpHeaders headers) {
        public String text(String field) {
            JsonNode n = body.get(field);
            return n == null || n.isNull() ? null : n.asText();
        }

        public UUID id() {
            return UUID.fromString(text("id"));
        }
    }

    protected Response post(String path, String idempotencyKey, Map<String, ?> body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("X-Merchant-Id", MERCHANT.toString());
        if (idempotencyKey != null) {
            h.set("Idempotency-Key", idempotencyKey);
        }
        return exchange(path, HttpMethod.POST, new HttpEntity<>(body, h));
    }

    protected Response get(String path) {
        HttpHeaders h = new HttpHeaders();
        h.set("X-Merchant-Id", MERCHANT.toString());
        return exchange(path, HttpMethod.GET, new HttpEntity<>(h));
    }

    protected Response createPayment(long amount) {
        return post("/v1/payments", UUID.randomUUID().toString(), Map.of("amount", amount, "currency", "INR"));
    }

    private Response exchange(String path, HttpMethod method, HttpEntity<?> entity) {
        ResponseEntity<String> r = http.exchange(path, method, entity, String.class);
        try {
            JsonNode node = r.getBody() == null ? json.createObjectNode() : json.readTree(r.getBody());
            return new Response(r.getStatusCode().value(), node, r.getHeaders());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
