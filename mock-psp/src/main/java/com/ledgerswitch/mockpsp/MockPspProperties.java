package com.ledgerswitch.mockpsp;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("mockpsp")
public record MockPspProperties(List<String> psps, Webhook webhook) {

    /** @param urlTemplate target URL; {psp} is replaced with the PSP name */
    public record Webhook(String urlTemplate, String secret, boolean enabled) {
    }
}
