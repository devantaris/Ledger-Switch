-- =====================================================================
-- Double-entry ledger.
-- Money is ALWAYS BIGINT in minor units (paise). Never float/double.
-- Sign convention: +amount = debit, -amount = credit.
-- =====================================================================

CREATE TABLE ledger_accounts (
    id         UUID PRIMARY KEY,
    code       TEXT        NOT NULL UNIQUE,      -- e.g. 'PSP_A_RECEIVABLE', 'MERCHANT_<uuid>_PAYABLE'
    type       TEXT        NOT NULL CHECK (type IN ('ASSET', 'LIABILITY', 'REVENUE', 'EXPENSE')),
    currency   CHAR(3)     NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE journal_entries (
    id          UUID PRIMARY KEY,
    payment_id  UUID,
    kind        TEXT        NOT NULL CHECK (kind IN ('CAPTURE', 'REFUND', 'SETTLEMENT', 'FEE', 'ADJUSTMENT')),
    -- Business idempotency key of the ledger effect, e.g. 'capture:<paymentId>'.
    -- Posting the same effect twice is impossible: the second insert hits this constraint.
    reference   TEXT        NOT NULL UNIQUE,
    description TEXT,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- A payment can be captured at most once, no matter how many code paths race to do it.
CREATE UNIQUE INDEX journal_entries_one_capture_per_payment
    ON journal_entries (payment_id) WHERE kind = 'CAPTURE';
CREATE INDEX journal_entries_payment_idx ON journal_entries (payment_id);

CREATE TABLE postings (
    id         BIGSERIAL PRIMARY KEY,
    journal_id UUID    NOT NULL REFERENCES journal_entries (id),
    account_id UUID    NOT NULL REFERENCES ledger_accounts (id),
    amount     BIGINT  NOT NULL CHECK (amount <> 0),
    currency   CHAR(3) NOT NULL
);
CREATE INDEX postings_journal_idx ON postings (journal_id);
CREATE INDEX postings_account_idx ON postings (account_id);

-- ---------------------------------------------------------------------
-- Invariant 1: every journal balances (per currency) and has >= 2 legs.
-- Checked by DEFERRED constraint triggers, i.e. at COMMIT time, so all
-- legs of a journal can be inserted one by one inside the transaction.
-- ---------------------------------------------------------------------
CREATE FUNCTION ledger_check_journal(p_journal_id UUID) RETURNS void AS $$
DECLARE
    v_legs     INT;
    v_bad_ccy  TEXT;
    v_mismatch INT;
BEGIN
    SELECT count(*) INTO v_legs FROM postings WHERE journal_id = p_journal_id;
    IF v_legs < 2 THEN
        RAISE EXCEPTION 'journal % has % posting(s); at least 2 are required', p_journal_id, v_legs
            USING ERRCODE = '23514';
    END IF;

    SELECT currency INTO v_bad_ccy
      FROM postings WHERE journal_id = p_journal_id
     GROUP BY currency HAVING sum(amount) <> 0
     LIMIT 1;
    IF v_bad_ccy IS NOT NULL THEN
        RAISE EXCEPTION 'journal % is unbalanced in %', p_journal_id, v_bad_ccy
            USING ERRCODE = '23514';
    END IF;

    SELECT count(*) INTO v_mismatch
      FROM postings p JOIN ledger_accounts a ON a.id = p.account_id
     WHERE p.journal_id = p_journal_id AND p.currency <> a.currency;
    IF v_mismatch > 0 THEN
        RAISE EXCEPTION 'journal % posts to an account in a different currency', p_journal_id
            USING ERRCODE = '23514';
    END IF;
END;
$$ LANGUAGE plpgsql;

CREATE FUNCTION ledger_postings_balanced_trg() RETURNS trigger AS $$
BEGIN
    PERFORM ledger_check_journal(NEW.journal_id);
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE FUNCTION ledger_journal_has_postings_trg() RETURNS trigger AS $$
BEGIN
    PERFORM ledger_check_journal(NEW.id);
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE CONSTRAINT TRIGGER postings_balanced
    AFTER INSERT ON postings
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION ledger_postings_balanced_trg();

CREATE CONSTRAINT TRIGGER journal_entries_have_postings
    AFTER INSERT ON journal_entries
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION ledger_journal_has_postings_trg();

-- ---------------------------------------------------------------------
-- Invariant 2: the ledger is append-only. Corrections are new reversing
-- journals, never UPDATE/DELETE. (In production also REVOKE UPDATE,
-- DELETE, TRUNCATE from the application role; the trigger protects even
-- against the table owner.)
-- ---------------------------------------------------------------------
CREATE FUNCTION ledger_forbid_mutation_trg() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'ledger is append-only: % on % is not allowed', TG_OP, TG_TABLE_NAME
        USING ERRCODE = '42501';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER postings_append_only
    BEFORE UPDATE OR DELETE ON postings
    FOR EACH ROW EXECUTE FUNCTION ledger_forbid_mutation_trg();
CREATE TRIGGER postings_no_truncate
    BEFORE TRUNCATE ON postings
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_forbid_mutation_trg();
CREATE TRIGGER journal_entries_append_only
    BEFORE UPDATE OR DELETE ON journal_entries
    FOR EACH ROW EXECUTE FUNCTION ledger_forbid_mutation_trg();
CREATE TRIGGER journal_entries_no_truncate
    BEFORE TRUNCATE ON journal_entries
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_forbid_mutation_trg();

CREATE VIEW account_balances AS
SELECT a.id, a.code, a.type, a.currency, COALESCE(sum(p.amount), 0)::BIGINT AS balance
  FROM ledger_accounts a
  LEFT JOIN postings p ON p.account_id = a.id
 GROUP BY a.id, a.code, a.type, a.currency;
