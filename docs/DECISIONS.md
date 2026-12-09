# Design decisions

Short decision records: the context, the decision, and what it costs.

## 1. Modular monolith + separate mock PSP

**Context.** Payments, ledger, routing and reconciliation share transactions: a capture must update the payment, post the journal and write the outbox event atomically.
**Decision.** One deployable with package-level modules, plus a separate mock-psp service so that network faults are real.
**Trade-off.** No independent scaling per module. In return there are no distributed transactions and no sagas for the core money path. Modules talk through services, not tables, so they can be split out later.

## 2. Money as BIGINT minor units

**Decision.** All amounts are `long`/`BIGINT` paise. Fees use integer arithmetic with explicit half-up rounding.
**Why.** IEEE-754 doubles cannot represent most decimal fractions, so sums drift. `BigDecimal` would work but is slower and easy to misuse (`equals` vs `compareTo`, scale).

## 3. Double-entry ledger enforced by the database

**Decision.** Journals plus postings (`+debit`, `−credit`). Deferred constraint triggers check at COMMIT that each journal sums to zero per currency, has at least 2 legs, and that each posting's currency matches its account's. Triggers block UPDATE, DELETE and TRUNCATE. Every journal has a unique business `reference`; a partial unique index allows one CAPTURE per payment.
**Why.** Application checks can be bypassed by a bug, a migration or a human with `psql`. The database is the last line of defence. Unique references make every ledger write idempotent, which is what lets webhooks, pollers and reconciliation all safely "record the capture".
**Trade-off.** Trigger cost on every posting (small; indexed by journal). Hot accounts (one big merchant) would contend on reads of balances, not writes. Balances are computed, not stored. At very high volume you would shard a hot merchant into sub-accounts and aggregate.

## 4. Fail over only on definitive outcomes; UNKNOWN otherwise

**Decision.** Every PSP call is classified as Approved, Declined, NotSent (connection refused, circuit open: provably not received) or Ambiguous (timeout, 5xx, connection reset after sending). Failover happens on Declined and NotSent only. Ambiguous parks the payment in UNKNOWN, resolved by webhook or status poll. "Not found" is trusted only after a grace period.
**Why.** Ambiguous means the customer may already have been charged. Trying another PSP risks a double charge, which is far worse than a slower answer.
**Trade-off.** Some payments return `202 UNKNOWN` and settle seconds later. Merchants must handle an asynchronous final state, via webhooks or GET.

## 5. No network I/O inside database transactions

**Decision.** The processor is not transactional. Each step commits through `PaymentStateService` before the next network call. The attempt row is committed before calling the PSP.
**Why.** Holding a transaction (and row locks and a pool connection) across a 2-second PSP timeout destroys throughput and can deadlock under load. Committing the attempt first means a crash mid-call leaves a durable record that recovery turns into UNKNOWN.

## 6. Optimistic locking for payment state

**Decision.** `UPDATE payments … WHERE id = ? AND version = ?` inside a read-decide-write loop. Transitions are validated against the state machine; a "rank" orders states so stale events are ignored.
**Why.** Contention per payment is low (a handful of writers: sync path, webhook, poller, recon), so optimistic locking avoids lock waits while still never deciding on stale data.

## 7. Idempotency keys in Postgres, cached in Redis

**Decision.** `(merchant_id, key)` primary key; the key row is inserted IN_PROGRESS in the same transaction as the resource. Request bodies are hashed: same key with a different body returns 422. Completed responses are stored and replayed verbatim. Abandoned keys can be taken over after a lock TTL. Redis caches only completed responses.
**Why.** Correctness must not depend on a cache. Redis takes replay reads off Postgres, and losing it costs only latency.
**Trade-off.** Replays return the original response, not the latest state (same as Stripe). Clients call GET for the current status.

## 8. Transactional outbox, at-least-once

**Decision.** Events are written to an `outbox` table in the business transaction. A relay publishes with `FOR UPDATE SKIP LOCKED`, keyed by aggregate id, and marks rows published after the broker acknowledges. Consumers deduplicate on the outbox id.
**Why.** Dual writes (DB then Kafka) lose or invent events on crashes. With the outbox, Kafka downtime degrades only event latency, not payments.
**Guarantee.** Exactly-once *effects*: at-least-once delivery plus idempotent consumers. Not exactly-once delivery.

## 9. Routing: smoothed success rate, then Thompson sampling

**Decision.** Per-PSP sliding window (30 × 10 s buckets). V1 ranks by Laplace-smoothed success rate. V2 samples Beta(s+1, f+1) per PSP and ranks by the draw. A Resilience4j circuit breaker per PSP counts only PSP-health failures (timeouts, 5xx, connection errors), not card declines. Non-retryable decline codes are never failed over.
**Why.** Greedy routing falls into an exploitation trap: once a PSP loses traffic it gets no fresh samples and is never rediscovered. Thompson sampling balances exploiting the best PSP against exploring the others without a tuning knob.

## 10. Reconciliation: classify outside transactions, write in batches

**Decision.** Rows are matched on `psp_reference` into four buckets. Auto-resolution for missing-in-ledger rows calls the PSP status API outside any transaction. Writes (settlement journals + items) go in 500-row transactions. Amount mismatches are flagged, never corrected automatically.
**Why.** Per-row transactions made a 5k-row file take minutes (fsync per row). Money discrepancies need a human. Automation only fixes what the PSP's own API can prove.
**Next step at scale.** `COPY` the file into a staging table and match with one set-based SQL join.
