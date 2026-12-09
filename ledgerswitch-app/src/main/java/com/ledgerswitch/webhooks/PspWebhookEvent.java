package com.ledgerswitch.webhooks;

/** Webhook body sent by PSPs (snake_case on the wire). */
public record PspWebhookEvent(String eventId, String type, String pspReference, String merchantReference, Long amount,
                              String currency, String status, String declineCode, String refundReference) {
}
