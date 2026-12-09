package com.ledgerswitch.payments;

import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class MerchantRepository {

    public record Merchant(UUID id, String name, int feeBps, String webhookUrl) {
    }

    private final JdbcClient jdbc;

    public MerchantRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Merchant> find(UUID id) {
        return jdbc.sql("SELECT id, name, fee_bps, webhook_url FROM merchants WHERE id = :id")
                .param("id", id)
                .query((rs, n) -> new Merchant(rs.getObject("id", UUID.class), rs.getString("name"),
                        rs.getInt("fee_bps"), rs.getString("webhook_url")))
                .optional();
    }

    public void insert(UUID id, String name, int feeBps, String webhookUrl) {
        jdbc.sql("INSERT INTO merchants (id, name, fee_bps, webhook_url) VALUES (:id, :name, :fee, :url)")
                .param("id", id).param("name", name).param("fee", feeBps).param("url", webhookUrl).update();
    }
}
