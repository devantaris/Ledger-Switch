package com.ledgerswitch.psp;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

/** HTTP client for the PSP API implemented by the mock-psp service. */
@Component
public class HttpPspClient implements PspClient {

    private static final Logger log = LoggerFactory.getLogger(HttpPspClient.class);

    private final RestClient rest;
    private final PspProperties props;

    public HttpPspClient(RestClient.Builder builder, PspProperties props) {
        HttpClient http = HttpClient.newBuilder().connectTimeout(props.connectTimeout()).build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(props.readTimeout());
        this.rest = builder.requestFactory(factory).build();
        this.props = props;
    }

    record ChargeBody(@JsonProperty("merchant_reference") String merchantReference, long amount, String currency,
                      boolean capture) {
    }

    record ChargeResponse(@JsonProperty("psp_reference") String pspReference, String status, Long amount,
                          @JsonProperty("decline_code") String declineCode) {
    }

    record RefundBody(@JsonProperty("refund_reference") String refundReference, long amount) {
    }

    record RefundResponse(@JsonProperty("psp_refund_reference") String pspRefundReference, String status, Long amount,
                          @JsonProperty("decline_code") String declineCode) {
    }

    @Override
    public PspResult authorize(String psp, AuthorizeCommand cmd) {
        return send(() -> rest.post().uri(props.baseUrl(psp) + "/charges")
                .body(new ChargeBody(cmd.merchantReference().toString(), cmd.amount(), cmd.currency(), cmd.capture()))
                .retrieve().body(ChargeResponse.class), r -> chargeResult(r));
    }

    @Override
    public PspResult capture(String psp, String pspReference, long amount) {
        return send(() -> rest.post().uri(props.baseUrl(psp) + "/charges/{ref}/capture", pspReference)
                .body(Map.of("amount", amount))
                .retrieve().body(ChargeResponse.class), r -> chargeResult(r));
    }

    @Override
    public PspResult refund(String psp, String pspReference, UUID refundId, long amount) {
        return send(() -> rest.post().uri(props.baseUrl(psp) + "/charges/{ref}/refunds", pspReference)
                .body(new RefundBody(refundId.toString(), amount))
                .retrieve().body(RefundResponse.class), r -> "SUCCEEDED".equals(r.status())
                ? new PspResult.Approved(r.pspRefundReference(), PspResult.ChargeStatus.SUCCEEDED)
                : new PspResult.Declined(r.declineCode() == null ? "REFUND_FAILED" : r.declineCode(), r.pspRefundReference()));
    }

    @Override
    public PspLookup lookupCharge(String psp, UUID merchantReference) {
        return lookup(() -> {
            ChargeResponse r = rest.get().uri(props.baseUrl(psp) + "/charges?merchant_reference={m}", merchantReference)
                    .retrieve().body(ChargeResponse.class);
            return new PspLookup.Found(r.pspReference(), r.status(), r.amount() == null ? 0 : r.amount(), r.declineCode());
        });
    }

    @Override
    public PspLookup lookupRefund(String psp, UUID refundId) {
        return lookup(() -> {
            RefundResponse r = rest.get().uri(props.baseUrl(psp) + "/refunds/{id}", refundId)
                    .retrieve().body(RefundResponse.class);
            return new PspLookup.Found(r.pspRefundReference(), r.status(), r.amount() == null ? 0 : r.amount(),
                    r.declineCode());
        });
    }

    @Override
    public List<SettlementRow> settlement(String psp, LocalDate date) {
        String csv = rest.get().uri(props.baseUrl(psp) + "/settlements?date={d}", date).retrieve().body(String.class);
        List<SettlementRow> rows = new ArrayList<>();
        if (csv == null) {
            return rows;
        }
        String[] lines = csv.split("\\R");
        for (int i = 1; i < lines.length; i++) { // skip header
            if (lines[i].isBlank()) {
                continue;
            }
            String[] f = lines[i].split(",", -1);
            // psp_reference,merchant_reference,type,amount,currency,captured_at
            rows.add(new SettlementRow(f[0], f[1], f[2], Long.parseLong(f[3]), f[4]));
        }
        return rows;
    }

    private static PspResult chargeResult(ChargeResponse r) {
        return switch (r.status()) {
            case "AUTHORIZED" -> new PspResult.Approved(r.pspReference(), PspResult.ChargeStatus.AUTHORIZED);
            case "CAPTURED" -> new PspResult.Approved(r.pspReference(), PspResult.ChargeStatus.CAPTURED);
            default -> new PspResult.Declined(r.declineCode() == null ? r.status() : r.declineCode(), r.pspReference());
        };
    }

    private <T> PspResult send(java.util.function.Supplier<T> call, java.util.function.Function<T, PspResult> map) {
        try {
            return map.apply(call.get());
        } catch (HttpStatusCodeException e) {
            HttpStatusCode code = e.getStatusCode();
            if (code.value() == 402) {
                // Definitive decline; body carries the decline code.
                String body = e.getResponseBodyAsString();
                String declineCode = extract(body, "decline_code");
                return new PspResult.Declined(declineCode == null ? "DECLINED" : declineCode, extract(body, "psp_reference"));
            }
            if (code.is4xxClientError()) {
                // 4xx means the PSP rejected the request without processing it.
                return new PspResult.Declined("PSP_REJECTED_" + code.value(), null);
            }
            // 5xx: the PSP may or may not have processed it.
            return new PspResult.Ambiguous("HTTP_" + code.value());
        } catch (ResourceAccessException e) {
            if (neverReachedPsp(e)) {
                return new PspResult.NotSent("CONNECT_FAILED");
            }
            log.debug("Ambiguous PSP call: {}", e.getMessage());
            return new PspResult.Ambiguous("TIMEOUT_OR_IO");
        } catch (org.springframework.web.client.RestClientException e) {
            // e.g. connection closed mid-body: the request was sent, the outcome is unknown.
            log.debug("Ambiguous PSP call (IO): {}", e.getMessage());
            return new PspResult.Ambiguous("IO_ERROR");
        } catch (RuntimeException e) {
            log.warn("Unexpected PSP client error", e);
            return new PspResult.Ambiguous("CLIENT_ERROR");
        }
    }

    private PspLookup lookup(java.util.function.Supplier<PspLookup> call) {
        try {
            return call.get();
        } catch (HttpStatusCodeException e) {
            if (e.getStatusCode().value() == 404) {
                return new PspLookup.NotFound();
            }
            return new PspLookup.Unavailable("HTTP_" + e.getStatusCode().value());
        } catch (RuntimeException e) {
            return new PspLookup.Unavailable(e.getClass().getSimpleName());
        }
    }

    /** True only when the TCP connection could not be established, i.e. no bytes reached the PSP. */
    static boolean neverReachedPsp(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof ConnectException || t instanceof HttpConnectTimeoutException
                    || t instanceof UnknownHostException || t instanceof NoRouteToHostException) {
                return true;
            }
            if (t instanceof IOException && t.getMessage() != null && t.getMessage().contains("Connection refused")) {
                return true;
            }
        }
        return false;
    }

    private static String extract(String json, String field) {
        if (json == null) {
            return null;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"" + field + "\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
        return m.find() ? m.group(1) : null;
    }
}
