package com.ledgerswitch.chaos;

import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerswitch.psp.AuthorizeCommand;
import com.ledgerswitch.psp.HttpPspClient;
import com.ledgerswitch.psp.PspProperties;
import com.ledgerswitch.psp.PspResult;
import com.sun.net.httpserver.HttpServer;
import eu.rekawek.toxiproxy.Proxy;
import eu.rekawek.toxiproxy.ToxiproxyClient;
import eu.rekawek.toxiproxy.model.ToxicDirection;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;
import org.testcontainers.Testcontainers;
import org.testcontainers.containers.ToxiproxyContainer;

/**
 * Real network faults between LedgerSwitch and a PSP, injected with Toxiproxy. The point: every
 * fault where the PSP might have processed the request must come back as Ambiguous (never as a
 * safe-to-retry failure), and only faults that provably stop the request reaching the PSP may
 * come back as NotSent.
 */
class PspNetworkChaosTest {

    static final ToxiproxyContainer TOXIPROXY = new ToxiproxyContainer("ghcr.io/shopify/toxiproxy:2.9.0");
    static HttpServer psp;
    static final AtomicInteger chargesReceived = new AtomicInteger();
    static Proxy proxy;
    static HttpPspClient client;

    @BeforeAll
    static void setUp() throws Exception {
        psp = HttpServer.create(new InetSocketAddress(0), 0);
        psp.createContext("/", ex -> {
            chargesReceived.incrementAndGet();
            byte[] body = ("{\"psp_reference\":\"ch_" + chargesReceived.get() + "\",\"status\":\"CAPTURED\","
                    + "\"padding\":\"" + "x".repeat(2_000) + "\"}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(201, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        psp.start();
        Testcontainers.exposeHostPorts(psp.getAddress().getPort());
        TOXIPROXY.start();

        ToxiproxyClient toxi = new ToxiproxyClient(TOXIPROXY.getHost(), TOXIPROXY.getControlPort());
        proxy = toxi.createProxy("psp", "0.0.0.0:8666", "host.testcontainers.internal:" + psp.getAddress().getPort());
        String base = "http://" + TOXIPROXY.getHost() + ":" + TOXIPROXY.getMappedPort(8666) + "/psp/PSP_A";
        client = new HttpPspClient(RestClient.builder(), new PspProperties(Duration.ofMillis(500),
                Duration.ofMillis(800), "s", List.of(new PspProperties.Provider("PSP_A", base))));
    }

    @AfterAll
    static void tearDown() {
        psp.stop(0);
        TOXIPROXY.stop();
    }

    @AfterEach
    void clearToxics() throws Exception {
        proxy.enable();
        for (var t : proxy.toxics().getAll()) {
            t.remove();
        }
    }

    private PspResult charge() {
        return client.authorize("PSP_A", new AuthorizeCommand(UUID.randomUUID(), 100, "INR", true));
    }

    @Test
    void healthy_network_approves() {
        assertThat(charge()).isInstanceOf(PspResult.Approved.class);
    }

    @Test
    void slow_response_after_the_psp_charged_is_ambiguous() throws Exception {
        proxy.toxics().latency("slow-down", ToxicDirection.DOWNSTREAM, 2_000);
        int before = chargesReceived.get();

        PspResult r = charge();

        assertThat(r).isInstanceOf(PspResult.Ambiguous.class);
        Thread.sleep(2_500);
        assertThat(chargesReceived.get()).as("the PSP did process it").isEqualTo(before + 1);
    }

    @Test
    void connection_cut_mid_response_is_ambiguous() throws Exception {
        proxy.toxics().limitData("cut", ToxicDirection.DOWNSTREAM, 200);
        assertThat(charge()).isInstanceOf(PspResult.Ambiguous.class);
    }

    @Test
    void black_hole_is_ambiguous() throws Exception {
        proxy.toxics().timeout("black-hole", ToxicDirection.UPSTREAM, 0);
        assertThat(charge()).isInstanceOf(PspResult.Ambiguous.class);
    }

    /**
     * With the proxy disabled, Docker's port forwarder still ACCEPTS the TCP connection and then drops it.
     * Nothing reached the PSP, but from the client's side a connection was established, so it cannot
     * prove that. The classifier stays conservative (Ambiguous -> poll, never blind failover).
     * A genuinely refused connection is NotSent: see HttpPspClientTest.
     */
    @Test
    void connection_accepted_then_dropped_is_conservatively_ambiguous() throws Exception {
        proxy.disable();
        int before = chargesReceived.get();

        PspResult r = charge();

        assertThat(r).isInstanceOf(PspResult.Ambiguous.class);
        assertThat(chargesReceived.get()).isEqualTo(before);
    }
}
