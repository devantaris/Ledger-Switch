package com.ledgerswitch.recon;

import com.ledgerswitch.psp.PspProperties;
import java.time.LocalDate;
import java.time.ZoneOffset;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Reconciles yesterday (UTC) for every PSP, every night. */
@Component
public class NightlyReconciliation {

    private final ReconciliationService recon;
    private final PspProperties psps;
    private final boolean enabled;

    public NightlyReconciliation(ReconciliationService recon, PspProperties psps,
                                 @Value("${ledgerswitch.recon.enabled:true}") boolean enabled) {
        this.recon = recon;
        this.psps = psps;
        this.enabled = enabled;
    }

    @Scheduled(cron = "${ledgerswitch.recon.cron:0 0 2 * * *}", zone = "UTC")
    public void run() {
        if (!enabled) {
            return;
        }
        LocalDate yesterday = LocalDate.now(ZoneOffset.UTC).minusDays(1);
        psps.names().forEach(psp -> recon.run(psp, yesterday));
    }
}
