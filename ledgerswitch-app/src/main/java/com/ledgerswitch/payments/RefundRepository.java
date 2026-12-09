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
public class RefundRepository {

    private final JdbcClient jdbc;
    private final ResolverProperties resolver;

    public RefundRepository(JdbcClient jdbc, ResolverProperties resolver) {
        this.jdbc = jdbc;
        this.resolver = resolver;
    }

    public void insert(UUID id, UUID paymentId, long amount, String reason) {
        jdbc.sql("""
                INSERT INTO refunds (id, payment_id, amount, status, reason)
                VALUES (:id, :payment, :amount, 'PENDING', :reason)
                """)
                .param("id", id).param("payment", paymentId).param("amount", amount).param("reason", reason)
                .update();
    }

    public Optional<Refund> find(UUID id) {
        return jdbc.sql("SELECT * FROM refunds WHERE id = :id").param("id", id).query(RefundRepository::map).optional();
    }

    public List<Refund> forPayment(UUID paymentId) {
        return jdbc.sql("SELECT * FROM refunds WHERE payment_id = :p ORDER BY created_at")
                .param("p", paymentId).query(RefundRepository::map).list();
    }

    /** Amount reserved by refunds that succeeded or might still succeed. */
    public long reservedAmount(UUID paymentId) {
        return jdbc.sql("""
                SELECT COALESCE(sum(amount), 0) FROM refunds
                 WHERE payment_id = :p AND status IN ('PENDING', 'SUCCEEDED', 'UNKNOWN')
                """).param("p", paymentId).query(Long.class).single();
    }

    public int transition(UUID id, List<Refund.RefundStatus> from, Refund.RefundStatus to, String pspRefundReference,
                          String errorCode) {
        return jdbc.sql("""
                UPDATE refunds
                   SET status = :to,
                       psp_refund_reference = COALESCE(:ref, psp_refund_reference),
                       error_code = COALESCE(:err, error_code),
                       next_poll_at = CASE WHEN :to = 'UNKNOWN' THEN now() + make_interval(secs => :firstPoll) ELSE NULL END,
                       updated_at = now()
                 WHERE id = :id AND status IN (:from)
                """)
                .param("firstPoll", resolver.firstPollDelay().toMillis() / 1000.0)
                .param("to", to.name()).param("ref", pspRefundReference).param("err", errorCode).param("id", id)
                .param("from", from.stream().map(Enum::name).toList())
                .update();
    }

    public List<Refund> leaseDueUnknown(int limit, Duration lease) {
        return jdbc.sql("""
                UPDATE refunds SET next_poll_at = now() + make_interval(secs => :lease), poll_count = poll_count + 1
                 WHERE id IN (SELECT id FROM refunds WHERE status = 'UNKNOWN' AND next_poll_at <= now()
                               ORDER BY next_poll_at LIMIT :limit FOR UPDATE SKIP LOCKED)
                RETURNING *
                """)
                .param("lease", lease.toSeconds()).param("limit", limit)
                .query(RefundRepository::map).list();
    }

    static Refund map(ResultSet rs, int row) throws SQLException {
        return new Refund(
                rs.getObject("id", UUID.class),
                rs.getObject("payment_id", UUID.class),
                rs.getLong("amount"),
                Refund.RefundStatus.valueOf(rs.getString("status")),
                rs.getString("reason"),
                rs.getString("psp_refund_reference"),
                rs.getString("error_code"),
                rs.getInt("poll_count"),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("updated_at", OffsetDateTime.class));
    }
}
