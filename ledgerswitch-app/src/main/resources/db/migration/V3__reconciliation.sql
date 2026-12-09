-- =====================================================================
-- Reconciliation of PSP settlement files against the ledger.
-- =====================================================================

CREATE TABLE recon_runs (
    id                UUID PRIMARY KEY,
    psp               TEXT        NOT NULL,
    settlement_date   DATE        NOT NULL,
    status            TEXT        NOT NULL CHECK (status IN ('RUNNING', 'COMPLETED', 'FAILED')),
    file_rows         INT         NOT NULL DEFAULT 0,
    matched           INT         NOT NULL DEFAULT 0,
    missing_in_ledger INT         NOT NULL DEFAULT 0,
    missing_in_psp    INT         NOT NULL DEFAULT 0,
    amount_mismatch   INT         NOT NULL DEFAULT 0,
    auto_resolved     INT         NOT NULL DEFAULT 0,
    error             TEXT,
    started_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    finished_at       TIMESTAMPTZ
);
CREATE INDEX recon_runs_psp_date_idx ON recon_runs (psp, settlement_date DESC);

CREATE TABLE recon_items (
    id                 BIGSERIAL PRIMARY KEY,
    run_id             UUID    NOT NULL REFERENCES recon_runs (id),
    bucket             TEXT    NOT NULL CHECK (bucket IN ('MATCHED', 'MISSING_IN_LEDGER', 'MISSING_IN_PSP',
                                                          'AMOUNT_MISMATCH')),
    resolution         TEXT    NOT NULL CHECK (resolution IN ('NONE_NEEDED', 'AUTO_RESOLVED', 'OPEN')),
    psp_reference      TEXT,
    merchant_reference TEXT,
    payment_id         UUID,
    ledger_amount      BIGINT,
    psp_amount         BIGINT,
    details            TEXT
);
CREATE INDEX recon_items_run_idx ON recon_items (run_id, bucket);
