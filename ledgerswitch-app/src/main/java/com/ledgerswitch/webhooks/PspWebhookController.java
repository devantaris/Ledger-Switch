package com.ledgerswitch.webhooks;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ledgerswitch.common.ApiException;
import com.ledgerswitch.psp.PspProperties;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/webhooks/psp")
public class PspWebhookController {

    private final WebhookProcessor processor;
    private final PspProperties props;
    private final ObjectMapper json;

    public PspWebhookController(WebhookProcessor processor, PspProperties props, ObjectMapper json) {
        this.processor = processor;
        this.props = props;
        this.json = json;
    }

    @PostMapping("/{psp}")
    public Map<String, String> receive(@PathVariable String psp,
                                       @RequestHeader(value = "X-Psp-Signature", required = false) String signature,
                                       @RequestBody String body) throws Exception {
        if (!props.names().contains(psp)) {
            throw ApiException.notFound("psp");
        }
        if (!WebhookSignature.verify(props.webhookSecret(), body, signature)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "invalid_signature", "Webhook signature mismatch");
        }
        PspWebhookEvent event = json.readValue(body, PspWebhookEvent.class);
        if (event.eventId() == null || event.type() == null) {
            throw ApiException.badRequest("invalid_event", "event_id and type are required");
        }
        return Map.of("outcome", processor.handle(psp, event, body));
    }
}
