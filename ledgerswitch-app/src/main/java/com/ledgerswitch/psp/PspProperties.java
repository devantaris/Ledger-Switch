package com.ledgerswitch.psp;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("ledgerswitch.psp")
public record PspProperties(Duration connectTimeout, Duration readTimeout, String webhookSecret, List<Provider> providers) {

    public record Provider(String name, String baseUrl) {
    }

    public List<String> names() {
        return providers.stream().map(Provider::name).toList();
    }

    public String baseUrl(String psp) {
        return providers.stream().filter(p -> p.name().equals(psp)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("unknown PSP " + psp))
                .baseUrl();
    }
}
