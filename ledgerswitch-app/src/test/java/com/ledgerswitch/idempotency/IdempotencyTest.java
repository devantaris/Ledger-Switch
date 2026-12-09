package com.ledgerswitch.idempotency;

import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerswitch.support.AbstractIntegrationTest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

class IdempotencyTest extends AbstractIntegrationTest {

    @Autowired
    JdbcClient jdbc;

    @Test
    void retry_after_completion_replays_the_original_response() {
        String key = "replay-" + UUID.randomUUID();
        Map<String, Object> body = Map.of("amount", 12_345, "currency", "INR");

        Response first = post("/v1/payments", key, body);
        Response second = post("/v1/payments", key, body);

        assertThat(second.status()).isEqualTo(first.status());
        assertThat(second.body()).isEqualTo(first.body());
        assertThat(second.headers().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(psp.authorizeCalls()).isEqualTo(1);
    }

    @Test
    void same_key_with_a_different_body_is_rejected() {
        String key = "mismatch-" + UUID.randomUUID();
        post("/v1/payments", key, Map.of("amount", 100, "currency", "INR"));

        Response r = post("/v1/payments", key, Map.of("amount", 101, "currency", "INR"));

        assertThat(r.status()).isEqualTo(422);
        assertThat(r.body().get("error").get("code").asText()).isEqualTo("idempotency_key_reused");
    }

    @Test
    void hundred_concurrent_requests_with_one_key_charge_exactly_once() throws Exception {
        psp.latency(300); // keep the first request in flight while the others arrive
        String key = "race-" + UUID.randomUUID();
        Map<String, Object> body = Map.of("amount", 50_000, "currency", "INR");
        int threads = 100;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<Response>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                start.await();
                return post("/v1/payments", key, body);
            }));
        }
        start.countDown();

        Set<String> paymentIds = ConcurrentHashMap.newKeySet();
        Map<Integer, Integer> statusCounts = new ConcurrentHashMap<>();
        for (Future<Response> f : futures) {
            Response r = f.get();
            statusCounts.merge(r.status(), 1, Integer::sum);
            if (r.status() == 201) {
                paymentIds.add(r.text("id"));
            }
        }
        pool.shutdown();

        assertThat(psp.authorizeCalls()).as("PSP charge calls").isEqualTo(1);
        assertThat(psp.successfulCharges()).hasSize(1);
        assertThat(paymentIds).as("distinct payments").hasSize(1);
        assertThat(statusCounts.keySet()).isSubsetOf(201, 409);
        assertThat(jdbc.sql("""
                SELECT count(*) FROM payments p JOIN idempotency_keys k ON k.resource_id = p.id WHERE k.key = :k
                """).param("k", key).query(Integer.class).single()).isEqualTo(1);
    }

    @Test
    void abandoned_request_is_resumed_after_its_lock_expires() {
        String key = "abandoned-" + UUID.randomUUID();
        Map<String, Object> body = Map.of("amount", 3_000, "currency", "INR");
        // First attempt "crashes" right after creating the payment: simulate by completing normally,
        // then rewinding the key to IN_PROGRESS with an expired lock and the payment still CREATED.
        UUID paymentId = com.ledgerswitch.common.Ids.newId();
        jdbc.sql("""
                INSERT INTO payments (id, merchant_id, amount, currency, status, fee_bps)
                VALUES (:id, :m, 3000, 'INR', 'CREATED', 200)
                """).param("id", paymentId).param("m", MERCHANT).update();
        jdbc.sql("""
                INSERT INTO idempotency_keys (merchant_id, key, request_hash, status, resource_id, locked_until)
                VALUES (:m, :k, :h, 'IN_PROGRESS', :r, now() - interval '1 minute')
                """)
                .param("m", MERCHANT).param("k", key).param("r", paymentId)
                .param("h", IdempotencyService.hash("POST /v1/payments", "3000", "INR", "AUTOMATIC", null))
                .update();

        Response r = post("/v1/payments", key, body);

        assertThat(r.status()).isEqualTo(201);
        assertThat(r.id()).isEqualTo(paymentId);
        assertThat(r.text("status")).isEqualTo("CAPTURED");
    }

    @Test
    void in_progress_request_with_live_lock_gets_409() {
        String key = "busy-" + UUID.randomUUID();
        UUID paymentId = com.ledgerswitch.common.Ids.newId();
        jdbc.sql("""
                INSERT INTO payments (id, merchant_id, amount, currency, status, fee_bps)
                VALUES (:id, :m, 3000, 'INR', 'CREATED', 200)
                """).param("id", paymentId).param("m", MERCHANT).update();
        jdbc.sql("""
                INSERT INTO idempotency_keys (merchant_id, key, request_hash, status, resource_id, locked_until)
                VALUES (:m, :k, :h, 'IN_PROGRESS', :r, now() + interval '1 minute')
                """)
                .param("m", MERCHANT).param("k", key).param("r", paymentId)
                .param("h", IdempotencyService.hash("POST /v1/payments", "3000", "INR", "AUTOMATIC", null))
                .update();

        Response r = post("/v1/payments", key, Map.of("amount", 3_000, "currency", "INR"));

        assertThat(r.status()).isEqualTo(409);
        // tidy up so the payment does not linger as an open CREATED payment
        jdbc.sql("UPDATE payments SET status = 'FAILED' WHERE id = :id").param("id", paymentId).update();
    }

    @Test
    void redis_serves_replays_even_if_the_database_row_is_gone() {
        String key = "cache-" + UUID.randomUUID();
        Map<String, Object> body = Map.of("amount", 999, "currency", "INR");
        Response first = post("/v1/payments", key, body);
        jdbc.sql("DELETE FROM idempotency_keys WHERE key = :k").param("k", key).update();

        Response second = post("/v1/payments", key, body);

        assertThat(second.body()).isEqualTo(first.body());
        assertThat(psp.authorizeCalls()).isEqualTo(1);
    }
}
