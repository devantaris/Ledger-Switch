package com.ledgerswitch.psp;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

/** The ambiguous-vs-definitive classification is what prevents double charges, so test it on real sockets. */
class HttpPspClientTest {

    HttpServer server;
    HttpPspClient client;
    volatile int status;
    volatile String body;
    volatile long delayMs;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/psp/PSP_A";
        client = clientFor(base);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private static HttpPspClient clientFor(String base) {
        return new HttpPspClient(RestClient.builder(), new PspProperties(Duration.ofMillis(300), Duration.ofMillis(400),
                "s", List.of(new PspProperties.Provider("PSP_A", base))));
    }

    private PspResult authorize(HttpPspClient c) {
        return c.authorize("PSP_A", new AuthorizeCommand(UUID.randomUUID(), 100, "INR", true));
    }

    @Test
    void approved() {
        status = 201;
        body = "{\"psp_reference\":\"ch_1\",\"status\":\"CAPTURED\"}";
        assertThat(authorize(client)).isEqualTo(new PspResult.Approved("ch_1", PspResult.ChargeStatus.CAPTURED));
    }

    @Test
    void http_402_is_a_definitive_decline() {
        status = 402;
        body = "{\"psp_reference\":\"ch_2\",\"status\":\"DECLINED\",\"decline_code\":\"DO_NOT_HONOR\"}";
        assertThat(authorize(client)).isEqualTo(new PspResult.Declined("DO_NOT_HONOR", "ch_2"));
    }

    @Test
    void http_500_is_ambiguous() {
        status = 500;
        body = "{}";
        assertThat(authorize(client)).isInstanceOf(PspResult.Ambiguous.class);
    }

    @Test
    void read_timeout_is_ambiguous_because_the_psp_may_have_charged() {
        status = 201;
        body = "{\"psp_reference\":\"ch_3\",\"status\":\"CAPTURED\"}";
        delayMs = 1_500;
        assertThat(authorize(client)).isInstanceOf(PspResult.Ambiguous.class);
    }

    @Test
    void connection_refused_is_not_sent_and_safe_to_fail_over() throws IOException {
        int closedPort;
        try (ServerSocket s = new ServerSocket(0)) {
            closedPort = s.getLocalPort();
        }
        HttpPspClient c = clientFor("http://127.0.0.1:" + closedPort + "/psp/PSP_A");
        assertThat(authorize(c)).isInstanceOf(PspResult.NotSent.class);
    }

    @Test
    void lookup_404_means_not_found() {
        status = 404;
        body = "{\"error\":\"not_found\"}";
        assertThat(client.lookupCharge("PSP_A", UUID.randomUUID())).isInstanceOf(PspLookup.NotFound.class);
    }
}
