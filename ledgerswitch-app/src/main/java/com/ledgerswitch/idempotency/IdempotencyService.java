package com.ledgerswitch.idempotency;

import com.ledgerswitch.common.ApiException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Idempotency keys, Stripe-style.
 * <ul>
 *   <li>First request: key row (IN_PROGRESS) and the new resource are inserted in ONE transaction.</li>
 *   <li>Concurrent duplicate: blocks on the key's unique index, then sees IN_PROGRESS → 409.</li>
 *   <li>Retry after completion: the stored response is replayed byte-for-byte.</li>
 *   <li>Same key, different body: 422 — almost always a client bug worth surfacing loudly.</li>
 *   <li>Owner crashed (lock expired): the next retry takes over and resumes the resource.</li>
 * </ul>
 */
@Service
public class IdempotencyService {

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final IdempotencyCache cache;
    private final IdempotencyProperties props;

    public IdempotencyService(JdbcClient jdbc, TransactionTemplate tx, IdempotencyCache cache,
                              IdempotencyProperties props) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.cache = cache;
        this.props = props;
    }

    public sealed interface Begin {
        /** We own the key and just created the resource. */
        record Started(UUID resourceId) implements Begin {
        }

        /** We took over an abandoned key; the resource exists and must be resumed. */
        record Resumed(UUID resourceId) implements Begin {
        }

        record Replay(int status, String body) implements Begin {
        }
    }

    private record KeyRow(String requestHash, String status, UUID resourceId, Integer responseStatus, String response,
                          boolean lockExpired) {
    }

    /**
     * @param creator runs inside the key's transaction and returns the id of the created resource
     */
    public Begin begin(UUID merchantId, String key, String requestHash, Supplier<UUID> creator) {
        validateKey(key);
        var cached = cache.get(merchantId, key);
        if (cached.isPresent()) {
            if (!cached.get().requestHash().equals(requestHash)) {
                throw mismatch();
            }
            return new Begin.Replay(cached.get().status(), cached.get().body());
        }

        return tx.execute(status -> {
            int inserted = jdbc.sql("""
                    INSERT INTO idempotency_keys (merchant_id, key, request_hash, status, locked_until)
                    VALUES (:m, :k, :h, 'IN_PROGRESS', now() + make_interval(secs => :ttl))
                    ON CONFLICT (merchant_id, key) DO NOTHING
                    """)
                    .param("m", merchantId).param("k", key).param("h", requestHash)
                    .param("ttl", props.lockTtl().toSeconds())
                    .update();
            if (inserted == 1) {
                UUID resourceId = creator.get();
                jdbc.sql("UPDATE idempotency_keys SET resource_id = :r WHERE merchant_id = :m AND key = :k")
                        .param("r", resourceId).param("m", merchantId).param("k", key).update();
                return new Begin.Started(resourceId);
            }

            KeyRow row = jdbc.sql("""
                    SELECT request_hash, status, resource_id, response_status, response::text AS response,
                           (locked_until IS NULL OR locked_until < now()) AS lock_expired
                      FROM idempotency_keys WHERE merchant_id = :m AND key = :k FOR UPDATE
                    """)
                    .param("m", merchantId).param("k", key)
                    .query((rs, n) -> new KeyRow(rs.getString("request_hash"), rs.getString("status"),
                            rs.getObject("resource_id", UUID.class), (Integer) rs.getObject("response_status"),
                            rs.getString("response"), rs.getBoolean("lock_expired")))
                    .single();

            if (!row.requestHash().equals(requestHash)) {
                throw mismatch();
            }
            if ("COMPLETED".equals(row.status())) {
                return new Begin.Replay(row.responseStatus(), row.response());
            }
            if (!row.lockExpired()) {
                throw ApiException.conflict("request_in_progress",
                        "A request with this Idempotency-Key is still being processed; retry later");
            }
            jdbc.sql("""
                    UPDATE idempotency_keys SET locked_until = now() + make_interval(secs => :ttl)
                     WHERE merchant_id = :m AND key = :k
                    """)
                    .param("ttl", props.lockTtl().toSeconds()).param("m", merchantId).param("k", key).update();
            return new Begin.Resumed(row.resourceId());
        });
    }

    public void complete(UUID merchantId, String key, String requestHash, int status, String body) {
        jdbc.sql("""
                UPDATE idempotency_keys
                   SET status = 'COMPLETED', response_status = :s, response = CAST(:b AS jsonb),
                       completed_at = now(), locked_until = NULL
                 WHERE merchant_id = :m AND key = :k
                """)
                .param("s", status).param("b", body).param("m", merchantId).param("k", key).update();
        cache.put(merchantId, key, new StoredResponse(requestHash, status, body));
    }

    public static String hash(String... parts) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (String p : parts) {
                md.update((p == null ? "\u0000" : p).getBytes(StandardCharsets.UTF_8));
                md.update((byte) 0x1f);
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void validateKey(String key) {
        if (key == null || key.isBlank() || key.length() > 255) {
            throw ApiException.badRequest("invalid_idempotency_key", "Idempotency-Key must be 1-255 characters");
        }
    }

    private static ApiException mismatch() {
        return ApiException.unprocessable("idempotency_key_reused",
                "This Idempotency-Key was already used with a different request body");
    }
}
