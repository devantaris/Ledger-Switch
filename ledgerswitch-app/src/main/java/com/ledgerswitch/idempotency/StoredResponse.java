package com.ledgerswitch.idempotency;

public record StoredResponse(String requestHash, int status, String body) {
}
