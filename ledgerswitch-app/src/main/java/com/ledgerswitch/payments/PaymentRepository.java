package com.ledgerswitch.payments;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class PaymentRepository {

    private final JdbcClient jdbc;

    public PaymentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(UUID id, UUID merchantId, String merchantReference, long amount, String currency,
                       CaptureMode captureMode, int feeBps) {
        jdbc.sql("""
                INSERT INTO payments (id, merchant_id, merchant_reference, amount, currency, status, capture_mode, fee_bps)
                VALUES (:id, :merchant, :ref, :amount, :currency, 'CREATED', :mode, :fee)
                """)
                .param("id", id).param("merchant", merchantId).param("ref", merchantReference)
                .param("amount", amount).param("currency", currency).param("mode", captureMode.name())
                .param("fee", feeBps)
                .update();
    }

    public Optional<Payment> find(UUID id) {
        return jdbc.sql("SELECT * FROM payments WHERE id = :id").param("id", id).query(PaymentRepository::map).optional();
    }

    public Payment get(UUID id) {
        return find(id).orElseThrow(() -> new IllegalStateException("payment " + id + " not found"));
    }

    public Optional<Payment> findForUpdate(UUID id) {
        return jdbc.sql("SELECT * FROM payments WHERE id = :id FOR UPDATE").param("id", id)
                .query(PaymentRepository::map).optional();
    }

    /**
     * Optimistic-locking state change: succeeds only if nobody else changed the row since we read
     * {@code expected}. Returns false on a lost race; the caller reloads and re-decides.
     */
    public boolean compareAndSet(Payment expected, PaymentStatus newStatus, String psp, String pspReference,
                                 String failureCode, long capturedAmount, long refundedAmount) {
        if (expected.status() != newStatus && !expected.status().canTransitionTo(newStatus)) {
            throw new IllegalStateException("illegal transition " + expected.status() + " -> " + newStatus
                    + " for payment " + expected.id());
        }
        return jdbc.sql("""
                UPDATE payments
                   SET status = :status, psp = :psp, psp_reference = :pspRef, failure_code = :failure,
                       captured_amount = :captured, refunded_amount = :refunded,
                       captured_at = CASE WHEN :captured > 0 AND captured_at IS NULL THEN now() ELSE captured_at END,
                       version = version + 1, updated_at = now()
                 WHERE id = :id AND version = :version
                """)
                .param("status", newStatus.name()).param("psp", psp).param("pspRef", pspReference)
                .param("failure", failureCode).param("captured", capturedAmount).param("refunded", refundedAmount)
                .param("id", expected.id()).param("version", expected.version())
                .update() == 1;
    }

    public List<Payment> list(UUID merchantId, PaymentStatus status, int limit) {
        return search(merchantId, status, null, null, limit);
    }

    /**
     * Operator search, newest first. {@code query} matches a payment id (full, or its last characters),
     * a PSP reference or a merchant reference. {@code before} pages backwards through older rows.
     */
    public List<Payment> search(UUID merchantId, PaymentStatus status, String query, OffsetDateTime before,
                                int limit) {
        StringBuilder sql = new StringBuilder("SELECT * FROM payments WHERE 1=1");
        if (merchantId != null) {
            sql.append(" AND merchant_id = :merchant");
        }
        if (status != null) {
            sql.append(" AND status = :status");
        }
        if (query != null && !query.isBlank()) {
            sql.append(" AND (id::text = :q OR id::text LIKE :suffix OR psp_reference = :q OR merchant_reference = :q)");
        }
        if (before != null) {
            sql.append(" AND created_at < :before");
        }
        sql.append(" ORDER BY created_at DESC LIMIT :limit");
        JdbcClient.StatementSpec spec = jdbc.sql(sql.toString()).param("limit", limit);
        if (merchantId != null) {
            spec = spec.param("merchant", merchantId);
        }
        if (status != null) {
            spec = spec.param("status", status.name());
        }
        if (query != null && !query.isBlank()) {
            String q = query.trim().toLowerCase();
            spec = spec.param("q", q).param("suffix", "%" + q.replace("%", "").replace("_", "\\_"));
        }
        if (before != null) {
            spec = spec.param("before", before);
        }
        return spec.query(PaymentRepository::map).list();
    }

    /** Payment counts by status, for the console's filter chips. */
    public java.util.Map<String, Long> countsByStatus() {
        java.util.Map<String, Long> m = new java.util.LinkedHashMap<>();
        jdbc.sql("SELECT status, count(*) AS n FROM payments GROUP BY status")
                .query((rs, n) -> m.put(rs.getString("status"), rs.getLong("n"))).list();
        return m;
    }

    /**
     * Auto-capture payments that were authorized but never captured (e.g. the capture call timed out,
     * or only the "authorized" webhook arrived). The resolver finishes them.
     */
    public List<UUID> stuckAutoCapture(java.time.Duration olderThan, int limit) {
        return jdbc.sql("""
                SELECT id FROM payments
                 WHERE status = 'AUTHORIZED' AND capture_mode = 'AUTOMATIC'
                   AND updated_at <= now() - make_interval(secs => :secs)
                 ORDER BY updated_at LIMIT :limit
                """)
                .param("secs", olderThan.toMillis() / 1000.0).param("limit", limit)
                .query(UUID.class).list();
    }

    /** Payments captured through a PSP within [from, to), for reconciliation. */
    public List<Payment> capturedBetween(String psp, OffsetDateTime from, OffsetDateTime to) {
        return jdbc.sql("""
                SELECT * FROM payments
                 WHERE psp = :psp AND captured_at >= :from AND captured_at < :to
                """)
                .param("psp", psp).param("from", from).param("to", to)
                .query(PaymentRepository::map).list();
    }

    static Payment map(ResultSet rs, int row) throws SQLException {
        return new Payment(
                rs.getObject("id", UUID.class),
                rs.getObject("merchant_id", UUID.class),
                rs.getString("merchant_reference"),
                rs.getLong("amount"),
                rs.getString("currency"),
                PaymentStatus.valueOf(rs.getString("status")),
                CaptureMode.valueOf(rs.getString("capture_mode")),
                rs.getInt("fee_bps"),
                rs.getLong("captured_amount"),
                rs.getLong("refunded_amount"),
                rs.getString("psp"),
                rs.getString("psp_reference"),
                rs.getString("failure_code"),
                rs.getInt("version"),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("updated_at", OffsetDateTime.class),
                rs.getObject("captured_at", OffsetDateTime.class));
    }
}
