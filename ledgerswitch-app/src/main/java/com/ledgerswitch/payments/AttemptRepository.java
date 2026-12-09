package com.ledgerswitch.payments;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class AttemptRepository {

    private final JdbcClient jdbc;
    private final ResolverProperties resolver;

    public AttemptRepository(JdbcClient jdbc, ResolverProperties resolver) {
        this.jdbc = jdbc;
        this.resolver = resolver;
    }

    public void insert(UUID id, UUID paymentId, int attemptNo, String psp) {
        jdbc.sql("""
                INSERT INTO payment_attempts (id, payment_id, attempt_no, psp, status)
                VALUES (:id, :payment, :no, :psp, 'PENDING')
                """)
                .param("id", id).param("payment", paymentId).param("no", attemptNo).param("psp", psp)
                .update();
    }

    public Optional<PaymentAttempt> find(UUID id) {
        return jdbc.sql("SELECT * FROM payment_attempts WHERE id = :id").param("id", id)
                .query(AttemptRepository::map).optional();
    }

    public Optional<PaymentAttempt> findByPspReference(String pspReference) {
        return jdbc.sql("SELECT * FROM payment_attempts WHERE psp_reference = :ref").param("ref", pspReference)
                .query(AttemptRepository::map).optional();
    }

    public List<PaymentAttempt> forPayment(UUID paymentId) {
        return jdbc.sql("SELECT * FROM payment_attempts WHERE payment_id = :p ORDER BY attempt_no")
                .param("p", paymentId).query(AttemptRepository::map).list();
    }

    /** Moves an attempt to {@code to} only from one of the allowed states. Returns rows changed. */
    public int transition(UUID id, List<AttemptStatus> from, AttemptStatus to, String pspReference,
                          String errorCode, Integer latencyMs) {
        return jdbc.sql("""
                UPDATE payment_attempts
                   SET status = :to,
                       psp_reference = COALESCE(:ref, psp_reference),
                       error_code = COALESCE(:err, error_code),
                       latency_ms = COALESCE(:lat, latency_ms),
                       next_poll_at = CASE WHEN :to = 'UNKNOWN' THEN now() + make_interval(secs => :firstPoll) ELSE NULL END,
                       updated_at = now()
                 WHERE id = :id AND status IN (:from)
                """)
                .param("firstPoll", resolver.firstPollDelay().toMillis() / 1000.0)
                .param("to", to.name()).param("ref", pspReference).param("err", errorCode).param("lat", latencyMs)
                .param("id", id).param("from", from.stream().map(Enum::name).toList())
                .update();
    }

    /**
     * Leases a batch of UNKNOWN attempts that are due for a status poll. SKIP LOCKED lets several
     * app instances poll in parallel without double work; pushing next_poll_at forward is the lease.
     */
    public List<PaymentAttempt> leaseDueUnknown(int limit, Duration lease) {
        return jdbc.sql("""
                UPDATE payment_attempts SET next_poll_at = now() + make_interval(secs => :lease),
                                            poll_count = poll_count + 1
                 WHERE id IN (SELECT id FROM payment_attempts
                               WHERE status = 'UNKNOWN' AND next_poll_at <= now()
                               ORDER BY next_poll_at LIMIT :limit FOR UPDATE SKIP LOCKED)
                RETURNING *
                """)
                .param("lease", lease.toSeconds()).param("limit", limit)
                .query(AttemptRepository::map).list();
    }

    public void scheduleNextPoll(UUID id, Duration delay, String errorCode) {
        jdbc.sql("""
                UPDATE payment_attempts SET next_poll_at = now() + make_interval(secs => :secs),
                                            error_code = COALESCE(:err, error_code), updated_at = now()
                 WHERE id = :id AND status = 'UNKNOWN'
                """)
                .param("secs", Math.max(1, delay.toSeconds())).param("err", errorCode).param("id", id).update();
    }

    static PaymentAttempt map(ResultSet rs, int row) throws SQLException {
        int latency = rs.getInt("latency_ms");
        Integer latencyMs = rs.wasNull() ? null : latency;
        return new PaymentAttempt(
                rs.getObject("id", UUID.class),
                rs.getObject("payment_id", UUID.class),
                rs.getInt("attempt_no"),
                rs.getString("psp"),
                rs.getString("psp_reference"),
                AttemptStatus.valueOf(rs.getString("status")),
                latencyMs,
                rs.getString("error_code"),
                rs.getInt("poll_count"),
                rs.getObject("next_poll_at", OffsetDateTime.class),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("updated_at", OffsetDateTime.class));
    }
}
