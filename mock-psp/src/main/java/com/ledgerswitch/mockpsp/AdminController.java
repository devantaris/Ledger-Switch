package com.ledgerswitch.mockpsp;

import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Failure knobs. Examples:
 * <pre>
 *   curl -X PATCH localhost:8081/admin/psps/PSP_A -H 'Content-Type: application/json' -d '{"success_rate":0.3}'
 *   curl -X POST  localhost:8081/admin/psps/PSP_A/scenario/outage
 * </pre>
 */
@RestController
@RequestMapping("/admin")
public class AdminController {

    private final PspSimulator sim;

    public AdminController(PspSimulator sim) {
        this.sim = sim;
    }

    @GetMapping("/psps")
    public Map<String, Behavior> all() {
        return sim.behaviors();
    }

    @GetMapping("/psps/{psp}")
    public Behavior get(@PathVariable String psp) {
        return sim.behavior(psp);
    }

    @PatchMapping("/psps/{psp}")
    public Behavior patch(@PathVariable String psp, @RequestBody Behavior.Patch patch) {
        return sim.update(psp, patch);
    }

    /** Named presets for demos: healthy, degraded, outage, flaky-timeouts, slow. */
    @PostMapping("/psps/{psp}/scenario/{name}")
    public Behavior scenario(@PathVariable String psp, @PathVariable String name) {
        Behavior.Patch p = switch (name) {
            case "healthy" -> new Behavior.Patch(0.95, 80, 600, 0.0, 0.0, null, false, null, null, 0.0, null, null, null);
            case "degraded" -> new Behavior.Patch(0.40, 300, 2500, 0.10, 0.05, null, false, null, null, null, null, null,
                    null);
            case "outage" -> new Behavior.Patch(null, null, null, null, null, null, true, null, null, null, null, null,
                    null);
            case "flaky-timeouts" -> new Behavior.Patch(null, null, null, null, 0.30, 5_000, false, null, null, null,
                    null, null, null);
            case "slow" -> new Behavior.Patch(null, 1_500, 4_000, null, null, null, false, null, null, null, null, null,
                    null);
            default -> throw new IllegalArgumentException("unknown scenario " + name);
        };
        return sim.update(psp, p);
    }

    /** Restores default knobs. Charges are kept (they are the PSP's books) unless {@code charges=true}. */
    @PostMapping("/reset")
    public Map<String, Behavior> reset(@org.springframework.web.bind.annotation.RequestParam(defaultValue = "false")
                                       boolean charges) {
        if (charges) {
            sim.resetAll();
        } else {
            sim.resetBehaviors();
        }
        return sim.behaviors();
    }

    @ExceptionHandler({IllegalArgumentException.class, NullPointerException.class, PspSimulator.NotFoundException.class})
    ResponseEntity<Map<String, String>> bad(RuntimeException e) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("error", String.valueOf(e.getMessage())));
    }
}
