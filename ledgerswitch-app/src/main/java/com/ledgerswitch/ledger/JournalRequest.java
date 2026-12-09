package com.ledgerswitch.ledger;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * A balanced set of postings to record atomically.
 *
 * @param reference business idempotency key of this ledger effect (e.g. {@code capture:<paymentId>})
 */
public record JournalRequest(String reference, JournalKind kind, UUID paymentId, String description, List<Line> lines) {

    public JournalRequest {
        Objects.requireNonNull(reference, "reference");
        Objects.requireNonNull(kind, "kind");
        lines = List.copyOf(lines);
    }

    /** One leg. {@code amount > 0} is a debit, {@code amount < 0} a credit, in minor units. */
    public record Line(Accounts.AccountRef account, long amount) {
    }

    public static Builder builder(String reference, JournalKind kind) {
        return new Builder(reference, kind);
    }

    public static final class Builder {
        private final String reference;
        private final JournalKind kind;
        private UUID paymentId;
        private String description;
        private final List<Line> lines = new ArrayList<>();

        private Builder(String reference, JournalKind kind) {
            this.reference = reference;
            this.kind = kind;
        }

        public Builder payment(UUID paymentId) {
            this.paymentId = paymentId;
            return this;
        }

        public Builder description(String description) {
            this.description = description;
            return this;
        }

        public Builder debit(Accounts.AccountRef account, long amount) {
            if (amount != 0) {
                lines.add(new Line(account, Math.abs(amount)));
            }
            return this;
        }

        public Builder credit(Accounts.AccountRef account, long amount) {
            if (amount != 0) {
                lines.add(new Line(account, -Math.abs(amount)));
            }
            return this;
        }

        public JournalRequest build() {
            return new JournalRequest(reference, kind, paymentId, description, lines);
        }
    }
}
