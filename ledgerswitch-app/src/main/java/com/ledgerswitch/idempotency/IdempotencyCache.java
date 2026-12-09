package com.ledgerswitch.idempotency;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Read-through cache of COMPLETED idempotent responses. Purely an optimisation: Postgres is
 * the source of truth, so if Redis is down or evicts a key we fall back to the database and
 * correctness is unaffected. IN_PROGRESS state is never cached (it must be authoritative).
 */
@Component
public class IdempotencyCache {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyCache.class);

    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final IdempotencyProperties props;

    public IdempotencyCache(StringRedisTemplate redis, ObjectMapper json, IdempotencyProperties props) {
        this.redis = redis;
        this.json = json;
        this.props = props;
    }

    public Optional<StoredResponse> get(UUID merchantId, String key) {
        if (!props.cache().enabled()) {
            return Optional.empty();
        }
        try {
            String v = redis.opsForValue().get(redisKey(merchantId, key));
            return v == null ? Optional.empty() : Optional.of(json.readValue(v, StoredResponse.class));
        } catch (Exception e) {
            log.warn("Idempotency cache read failed, falling back to DB: {}", e.getMessage());
            return Optional.empty();
        }
    }

    public void put(UUID merchantId, String key, StoredResponse response) {
        if (!props.cache().enabled()) {
            return;
        }
        try {
            redis.opsForValue().set(redisKey(merchantId, key), json.writeValueAsString(response), props.cache().ttl());
        } catch (Exception e) {
            log.warn("Idempotency cache write failed (ignored): {}", e.getMessage());
        }
    }

    private static String redisKey(UUID merchantId, String key) {
        return "idem:" + merchantId + ":" + key;
    }
}
