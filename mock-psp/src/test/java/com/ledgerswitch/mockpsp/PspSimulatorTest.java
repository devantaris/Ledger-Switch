package com.ledgerswitch.mockpsp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

class PspSimulatorTest {

    PspSimulator sim;

    @BeforeEach
    void setUp() {
        MockPspProperties props = new MockPspProperties(List.of("PSP_A", "PSP_B"),
                new MockPspProperties.Webhook("http://localhost/{psp}", "s", false));
        sim = new PspSimulator(props, Mockito.mock(WebhookSender.class));
        sim.update("PSP_A", new Behavior.Patch(1.0, 0, 0, 0.0, 0.0, null, false, null, null, null, null, 0.0, 0.0));
    }

    @Test
    void charges_are_idempotent_on_merchant_reference() {
        var first = sim.charge("PSP_A", "ref-1", 1000, "INR", true);
        var second = sim.charge("PSP_A", "ref-1", 1000, "INR", true);

        assertThat(second.charge().pspReference()).isEqualTo(first.charge().pspReference());
        assertThat(first.charge().status()).isEqualTo("CAPTURED");
    }

    @Test
    void refunds_are_idempotent_and_bounded_by_captured_amount() {
        var c = sim.charge("PSP_A", "ref-2", 1000, "INR", true).charge();

        var r1 = sim.refund("PSP_A", c.pspReference(), "rf-1", 600);
        var r1Again = sim.refund("PSP_A", c.pspReference(), "rf-1", 600);
        var r2 = sim.refund("PSP_A", c.pspReference(), "rf-2", 600);

        assertThat(r1.failed()).isFalse();
        assertThat(r1Again.refund().pspRefundReference()).isEqualTo(r1.refund().pspRefundReference());
        assertThat(r2.failed()).isTrue();
        assertThat(sim.get("PSP_A", c.pspReference()).refundedAmount()).isEqualTo(600);
    }

    @Test
    void down_psp_rejects_requests() {
        sim.update("PSP_B", new Behavior.Patch(null, null, null, null, null, null, true, null, null, null, null, null,
                null));
        assertThatThrownBy(() -> sim.charge("PSP_B", "x", 1, "INR", true))
                .isInstanceOf(PspSimulator.PspDownException.class);
    }

    @Test
    void settlement_file_is_stable_across_downloads_and_injects_errors() {
        sim.update("PSP_A", new Behavior.Patch(null, null, null, null, null, null, null, null, null, null, null, 0.3,
                0.3));
        for (int i = 0; i < 50; i++) {
            sim.charge("PSP_A", "s-" + i, 1000 + i, "INR", true);
        }
        LocalDate today = LocalDate.now(ZoneOffset.UTC);

        String first = sim.settlementCsv("PSP_A", today);
        String second = sim.settlementCsv("PSP_A", today);

        assertThat(first).isEqualTo(second);
        long rows = first.lines().count() - 1;
        assertThat(rows).isLessThan(50).isGreaterThan(10);
    }
}
