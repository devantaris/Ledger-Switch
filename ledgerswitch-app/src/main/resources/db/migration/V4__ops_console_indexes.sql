-- Indexes for the ops console's time-window queries and payment search.
CREATE INDEX payments_created_idx ON payments (created_at DESC);
CREATE INDEX payment_attempts_created_idx ON payment_attempts (created_at);
CREATE INDEX payments_psp_reference_idx ON payments (psp_reference);
CREATE INDEX payments_merchant_reference_idx ON payments (merchant_reference);
