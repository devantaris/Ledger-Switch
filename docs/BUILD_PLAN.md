# LedgerSwitch — Payment Switch with a Double-Entry Ledger

**Target companies:** Juspay, JPMorgan Chase, Morgan Stanley
**Timeline:** ~12 weeks, part-time (mid-December → early/mid-March)

---

## 1. What you're building

LedgerSwitch is a backend that accepts payment requests from merchants and routes each one to the best of several simulated payment providers (PSPs). It handles failures, timeouts and duplicate requests safely, and records every rupee in a double-entry ledger. A nightly job then checks that ledger against the providers' settlement files.

> **The idea to keep in mind the whole time:** every design choice answers *"how could money get lost or double-charged here, and how do I stop it?"* That is exactly what Juspay and JPMC interviewers will probe.

---

## 2. Architecture

```
Merchant ──► Payment API (Spring Boot)
                 │  idempotency check (Postgres + Redis)
                 ▼
          Payment state machine ──► Router ──► Mock PSP A / B / C
                 │                    ▲         (separate service with
                 │                    │          failure knobs)
                 │              success-rate + circuit breaker
                 ▼
         Ledger module (Postgres, append-only)
                 │
          Outbox table ──► Outbox relay ──► Kafka ──► Webhooks to merchant
                                                      Recon worker
                                                      Analytics
```

Build it as a **modular monolith** (one deployable with clear internal modules: `payments`, `ledger`, `routing`, `recon`) plus a separate **Mock PSP** service. Don't start with 6 microservices. Correctness matters more than service count, and you can split modules out later.

### Stack

| Layer | Choice |
|---|---|
| Language / framework | Java 21, Spring Boot 3 |
| Database | PostgreSQL 16 |
| Messaging | Kafka |
| Cache / locks | Redis |
| Resilience | Resilience4j |
| Testing | JUnit 5, Testcontainers, jqwik (property-based), Toxiproxy (network faults) |
| Load testing | k6 |
| Observability | Micrometer, Prometheus, Grafana, OpenTelemetry |
| Local infra | Docker Compose |

---

## 3. Database design (the heart of the project)

```sql
-- Money is ALWAYS BIGINT in minor units (paise). Never float/double.
CREATE TABLE ledger_accounts (
  id UUID PRIMARY KEY,
  code TEXT UNIQUE NOT NULL,            -- e.g. 'PSP_A_RECEIVABLE', 'MERCHANT_42_PAYABLE'
  type TEXT NOT NULL CHECK (type IN ('ASSET','LIABILITY','REVENUE','EXPENSE')),
  currency CHAR(3) NOT NULL
);

CREATE TABLE journal_entries (
  id UUID PRIMARY KEY,
  payment_id UUID,
  kind TEXT NOT NULL,                   -- CAPTURE, REFUND, SETTLEMENT, FEE
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE postings (
  id BIGSERIAL PRIMARY KEY,
  journal_id UUID NOT NULL REFERENCES journal_entries(id),
  account_id UUID NOT NULL REFERENCES ledger_accounts(id),
  amount BIGINT NOT NULL CHECK (amount <> 0)   -- +debit, -credit
);
-- Deferred constraint trigger: SUM(amount) per journal_id must = 0.
-- Revoke UPDATE/DELETE on postings: corrections are new reversing entries.

CREATE TABLE payments (
  id UUID PRIMARY KEY,
  merchant_id UUID NOT NULL,
  amount BIGINT NOT NULL,
  currency CHAR(3) NOT NULL,
  status TEXT NOT NULL,
  version INT NOT NULL DEFAULT 0,       -- optimistic locking
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE payment_attempts (
  id UUID PRIMARY KEY,
  payment_id UUID NOT NULL REFERENCES payments(id),
  psp TEXT NOT NULL,
  psp_reference TEXT UNIQUE,
  status TEXT NOT NULL,
  latency_ms INT,
  error_code TEXT
);

CREATE TABLE idempotency_keys (
  merchant_id UUID,
  key TEXT,
  request_hash TEXT NOT NULL,           -- same key + different body → 422
  status TEXT NOT NULL,                 -- IN_PROGRESS / COMPLETED
  response JSONB,
  locked_until TIMESTAMPTZ,
  PRIMARY KEY (merchant_id, key)
);

CREATE TABLE outbox (
  id BIGSERIAL PRIMARY KEY,
  aggregate_id UUID NOT NULL,
  event_type TEXT NOT NULL,
  payload JSONB NOT NULL,
  published_at TIMESTAMPTZ              -- NULL = not yet sent
);
```

### Example ledger entry

When a ₹1,000 payment is captured with a 2% fee:

| Account | Amount (paise) |
|---|---|
| PSP_A_RECEIVABLE (asset) | +100000 |
| MERCHANT_42_PAYABLE (liability) | −98000 |
| PLATFORM_FEE_REVENUE | −2000 |
| **Sum** | **0** ✅ |

---

## 4. Payment state machine

```
CREATED → PROCESSING → AUTHORIZED → CAPTURED → REFUNDED / PARTIALLY_REFUNDED
               │
               ├──► FAILED
               └──► UNKNOWN (PSP timed out) ──status poll──► AUTHORIZED or FAILED
```

The **UNKNOWN** state is your best interview story. If a PSP times out, you don't know whether the customer was charged. Retrying on another PSP right away could charge them twice. So you only fail over when the PSP *definitively* declined. On a timeout, you poll the PSP's status API until the result is known.

---

## 5. The Mock PSP (what makes it realistic)

A separate small service whose behaviour you can configure through an admin endpoint:

- [ ] Success rate and latency distribution per PSP (e.g. PSP A: 95% success, p99 800 ms)
- [ ] Timeouts where the charge actually succeeded
- [ ] Duplicate webhooks, out-of-order webhooks, late webhooks
- [ ] Downloadable daily settlement CSV, with deliberately injected mistakes (missing rows, wrong amounts)

---

## 6. Routing

1. **Version 1:** success rate per PSP over a sliding window (say the last 5 minutes), plus a Resilience4j circuit breaker that stops traffic to a PSP that keeps failing.
2. **Version 2:** Thompson sampling, a technique from the "multi-armed bandit" family that balances using the best PSP with trying the others. It's a nice link to your ML background, and Juspay does ML-based routing in production.
3. Show a Grafana chart where PSP A degrades mid-test and traffic automatically shifts to B.

---

## 7. Concurrency and correctness rules

- **Idempotency:** insert the key with status `IN_PROGRESS` inside the same transaction as the payment row. A concurrent request with the same key gets `409`. A retry after completion gets the stored response back.
- **Updating payment status:** use `UPDATE ... WHERE id = ? AND version = ?`. If 0 rows change, someone else updated it first, so reload and re-check.
- **Webhooks:** deduplicate on `psp_reference` plus event ID. Ignore events that would move the payment backwards (e.g. a late AUTHORIZED arriving after CAPTURED).
- **Outbox:** the payment update and the outbox insert happen in **one DB transaction**. A separate relay process publishes rows to Kafka. Kafka delivers at-least-once, so consumers must handle duplicates safely.

---

## 8. Reconciliation

A nightly job loads each PSP's settlement file and matches rows to your ledger by `psp_reference`. Each row ends up in one of four buckets:

| Bucket | Action |
|---|---|
| Matched | Nothing to do |
| Missing in ledger | Usually a lost webhook. Auto-fix by querying the PSP's status API |
| Missing in PSP file | Flag for review |
| Amount mismatch | Flag as an exception case |

Matched settlements post a `SETTLEMENT` journal entry (debit bank cash, credit PSP receivable).

---

## 9. Testing (this is what makes the project stand out)

- [ ] **Invariant checker:** after every test, every journal sums to 0 and no payment has two captures.
- [ ] **Property-based tests (jqwik):** generate random sequences of create/retry/webhook/refund operations and assert that the invariants still hold.
- [ ] **Concurrency tests:** fire 100 threads with the same idempotency key and expect exactly 1 charge.
- [ ] **Chaos tests (Toxiproxy + Testcontainers):** add latency to a PSP, cut the network mid-transaction, restart the app between debit and outbox publish.
- [ ] **Load test (k6):** measure TPS and p50/p99 latency, and publish the numbers in your README.

---

## 10. Week-by-week plan

| Week | Goal | Done |
|---|---|---|
| 1 | Repo setup, Docker Compose, design doc, ledger schema + posting service, invariant tests | [ ] |
| 2 | Payments API, state machine, idempotency keys | [ ] |
| 3 | Mock PSP service with failure settings; basic authorize/capture flow | [ ] |
| 4 | Webhooks, outbox pattern, Kafka; duplicate/out-of-order handling | [ ] |
| 5 | UNKNOWN state, status polling, timeout + retry rules | [ ] |
| 6 | Routing V1 (success rate + circuit breaker) | [ ] |
| 7 | Refunds, partial refunds, fees; Routing V2 (bandit) | [ ] |
| 8 | Reconciliation engine + recon reports | [ ] |
| 9 | Property-based, concurrency and chaos tests | [ ] |
| 10 | Load testing, performance tuning, Prometheus/Grafana dashboards, tracing | [ ] |
| 11 | Deploy (Railway or a cloud VM), small admin dashboard to view payments/ledger | [ ] |
| 12 | README, design doc, decision records, 3-minute demo video, resume bullets | [ ] |

Starting mid-December puts you at early-to-mid March, which leaves room for exams and plenty of buffer before internship season.

---

## 11. README must-haves

- [ ] Architecture diagram plus a "why I made each design choice" section
- [ ] A **failure scenarios table**: scenario → what could go wrong → how LedgerSwitch handles it → test that proves it
- [ ] Benchmark results with the hardware they ran on
- [ ] A GIF of PSP A failing and traffic shifting to PSP B

---

## 12. Resume bullets to aim for (fill in your real numbers)

- Built a payment orchestration engine in Java/Spring Boot with a double-entry ledger, idempotent APIs and an outbox-based event pipeline, sustaining **X TPS at p99 < Y ms** with **zero ledger imbalance across N injected failure scenarios**.
- Designed adaptive multi-PSP routing (sliding-window success rate + Thompson sampling + circuit breakers), lifting overall auth success from **A% to B%** during simulated PSP outages; automated reconciliation resolved **C%** of settlement breaks.

---

## 13. Interview questions this project prepares you for

- Why store money as BIGINT and not double?
- How do you prevent double charges when a client retries or a PSP times out?
- What happens if Kafka is down when a payment completes?
- Exactly-once vs at-least-once: what does your system actually guarantee?
- How would you scale one very busy merchant account? *(Hint: split it into sub-accounts and aggregate them.)*

---

## Stretch goals

- Rewrite the router in Rust (strong signal for Juspay)
- Contribute a small fix or connector to Juspay's open-source Hyperswitch
- Add UPI-style collect/intent flows and mandate (recurring payment) support
