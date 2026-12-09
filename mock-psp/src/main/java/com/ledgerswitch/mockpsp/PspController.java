package com.ledgerswitch.mockpsp;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.time.LocalDate;
import java.util.Map;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The PSP-facing API, one instance per provider under /psp/{psp}. */
@RestController
@RequestMapping("/psp/{psp}")
public class PspController {

    private final PspSimulator sim;

    public PspController(PspSimulator sim) {
        this.sim = sim;
    }

    public record ChargeRequest(@NotBlank String merchantReference, @NotNull @Positive Long amount,
                                @NotBlank String currency, boolean capture) {
    }

    public record CaptureRequest(Long amount) {
    }

    public record RefundRequest(@NotBlank String refundReference, @NotNull @Positive Long amount) {
    }

    @PostMapping("/charges")
    public ResponseEntity<Charge.View> charge(@PathVariable String psp, @Valid @RequestBody ChargeRequest req) {
        PspSimulator.ChargeOutcome o = sim.charge(psp, req.merchantReference(), req.amount(), req.currency(),
                req.capture());
        return ResponseEntity.status(o.declined() ? HttpStatus.PAYMENT_REQUIRED : HttpStatus.CREATED).body(o.charge());
    }

    @PostMapping("/charges/{ref}/capture")
    public Charge.View capture(@PathVariable String psp, @PathVariable String ref,
                               @RequestBody(required = false) CaptureRequest req) {
        return sim.capture(psp, ref, req == null || req.amount() == null ? 0 : req.amount());
    }

    @GetMapping("/charges")
    public ResponseEntity<Charge.View> findByMerchantReference(@PathVariable String psp,
                                                               @RequestParam("merchant_reference") String ref) {
        return ResponseEntity.of(sim.findByMerchantReference(psp, ref));
    }

    @GetMapping("/charges/{ref}")
    public Charge.View get(@PathVariable String psp, @PathVariable String ref) {
        return sim.get(psp, ref);
    }

    @PostMapping("/charges/{ref}/refunds")
    public ResponseEntity<Map<String, Object>> refund(@PathVariable String psp, @PathVariable String ref,
                                                      @Valid @RequestBody RefundRequest req) {
        PspSimulator.RefundOutcome o = sim.refund(psp, ref, req.refundReference(), req.amount());
        return ResponseEntity.status(o.failed() ? HttpStatus.PAYMENT_REQUIRED : HttpStatus.CREATED).body(view(o.refund()));
    }

    @GetMapping("/refunds/{refundReference}")
    public ResponseEntity<Map<String, Object>> getRefund(@PathVariable String psp, @PathVariable String refundReference) {
        return ResponseEntity.of(sim.findRefund(psp, refundReference).map(PspController::view));
    }

    @GetMapping(value = "/settlements", produces = "text/csv")
    public String settlement(@PathVariable String psp,
                             @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return sim.settlementCsv(psp, date);
    }

    private static Map<String, Object> view(Charge.RefundRecord r) {
        var m = new java.util.LinkedHashMap<String, Object>();
        m.put("refund_reference", r.refundReference());
        m.put("psp_refund_reference", r.pspRefundReference());
        m.put("amount", r.amount());
        m.put("status", r.status());
        if (r.declineCode() != null) {
            m.put("decline_code", r.declineCode());
        }
        return m;
    }

    @ExceptionHandler(PspSimulator.PspDownException.class)
    ResponseEntity<Map<String, String>> down() {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("error", "psp_unavailable"));
    }

    @ExceptionHandler(PspSimulator.PspErrorException.class)
    ResponseEntity<Map<String, String>> error() {
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("error", "internal_error"));
    }

    @ExceptionHandler(PspSimulator.NotFoundException.class)
    ResponseEntity<Map<String, String>> notFound() {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("error", "not_found"));
    }

    @ExceptionHandler(IllegalStateException.class)
    ResponseEntity<Map<String, String>> conflict(IllegalStateException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("error", e.getMessage()));
    }
}
