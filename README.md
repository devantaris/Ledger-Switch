# LedgerSwitch

**Live Showcase & Interactive Sandbox:** https://ledger-switch.vercel.app (project walkthrough, failure simulator & [browser Ops Console](https://ledger-switch.vercel.app/dashboard.html))

A payment switch with a double-entry ledger. Merchants send payment requests; LedgerSwitch routes each one to the best of several payment service providers (PSPs), survives timeouts, duplicates and outages without losing or double-charging money, records every paisa in an append-only double-entry ledger, publishes events through a transactional outbox to Kafka, and reconciles the ledger against the PSPs' settlement files.

Every design choice answers one question: **how could money get lost or double-charged here, and how do we stop it?**

- **Java 21 · Spring Boot 3.5 · PostgreSQL 16 · Kafka · Redis · Resilience4j**
- **Tests:** JUnit 5, Testcontainers, jqwik (property-based), Toxiproxy (network chaos), k6 (load)
- **Ops:** Micrometer → Prometheus → Grafana, OpenTelemetry tracing → Jaeger, Docker Compose

---

## Architecture

```mermaid
flowchart LR
    M[Merchant] -->|POST /v1/payments<br/>Idempotency-Key| API

    subgraph APP[ledgerswitch-app · modular monolith]
        API[Payments API] --> IDEM[Idempotency<br/>Postgres + Redis]
        API --> SM[Payment state machine<br/>optimistic locking]
        SM --> RT[Router<br/>success rate / Thompson<br/>+ circuit breakers]
        SM --> LED[(Ledger<br/>append-only,<br/>balanced journals)]
        SM --> OB[(Outbox)]
        RES[UNKNOWN resolver] --> SM
        WH[PSP webhook inbox] --> SM
        REC[Reconciliation] --> LED
        RELAY[Outbox relay]
    end

    RT --> PSP[mock-psp<br/>PSP_A · PSP_B · PSP_C<br/>failure knobs]
    PSP -. signed webhooks .-> WH
    RES -. status API .-> PSP
    REC -. settlement CSV .-> PSP
    OB --> RELAY --> K[(Kafka)]
    K --> MW[Merchant webhooks]
    K --> AN[Analytics]
```

One deployable with clear internal modules plus a separate **mock-psp** service:

| Module | Responsibility |
|---|---|
| `ledger` | Chart of accounts, balanced journal posting (exactly once per business reference), invariant checker |
| `payments` | API, state machine, processor (routing + failover), capture, refunds, UNKNOWN resolver |
| `idempotency` | Idempotency keys: Postgres as source of truth, Redis replay cache |
| `routing` | Sliding-window success stats, success-rate and Thompson-sampling strategies, circuit breakers |
| `psp` | PSP client; classifies every outcome as *approved / declined / not sent / ambiguous* |
| `webhooks` | Signed PSP webhooks, deduplicated in an inbox in the same transaction as the state change |
| `outbox` | Transactional outbox, Kafka relay, idempotent consumers |
| `recon` | Settlement file matching, auto-resolution, settlement journals |
| `admin` | Operator API + ops console at `/dashboard.html` |

---

## Quick start

Prerequisites: Java 21+ and Docker. Maven is not needed (the wrapper downloads it).

```bash
docker compose up -d                       # Postgres, Redis, Kafka
./mvnw package -DskipTests
java -jar mock-psp/target/mock-psp-0.1.0-SNAPSHOT.jar &
java -jar ledgerswitch-app/target/ledgerswitch-app-0.1.0-SNAPSHOT.jar &
```

Or everything in containers, with Prometheus, Grafana and Jaeger:

```bash
docker compose --profile apps --profile observability up -d --build
```

| URL | What |
|---|---|
| http://localhost:8080/ | Project site: what LedgerSwitch is, the safeguards, measured figures, the stack |
| http://localhost:8080/dashboard.html | Ops console: live balance proof, PSP health and traffic shifts, live activity, stuck payments, payment drill-down with journals, trial balance, recon breaks. Press Ctrl/⌘ K for the command palette |
| http://localhost:3000/d/ledgerswitch | Grafana dashboard (traffic share per PSP, latency, breakers, outbox lag) |
| http://localhost:16686 | Jaeger traces |
| http://localhost:8081/admin/psps | Mock PSP failure knobs |

### Try it

```bash
M=00000000-0000-0000-0000-000000000042   # seeded demo merchant

# Create (auto-capture). Retrying with the same key replays the same response.
curl -s -X POST localhost:8080/v1/payments -H 'Content-Type: application/json' \
  -H "X-Merchant-Id: $M" -H 'Idempotency-Key: order-1001' \
  -d '{"amount": 100000, "currency": "INR"}'

# Refund part of it
curl -s -X POST localhost:8080/v1/payments/<id>/refunds -H 'Content-Type: application/json' \
  -H "X-Merchant-Id: $M" -H 'Idempotency-Key: refund-1001-1' -d '{"amount": 30000}'

# See the ledger entries for a payment
curl -s localhost:8080/admin/payments/<id>

# Break a PSP
curl -s -X POST localhost:8081/admin/psps/PSP_A/scenario/degraded      # or outage, flaky-timeouts, slow, healthy
curl -s -X PATCH localhost:8081/admin/psps/PSP_B -H 'Content-Type: application/json' -d '{"timeout_rate": 0.2}'
```

A ₹1,000 capture with a 2% fee, then a ₹300 refund, as recorded by the running system:

| Journal | Account | Amount (paise) |
|---|---|---|
| CAPTURE | `PSP_A_RECEIVABLE` (asset) | +100000 |
| CAPTURE | `MERCHANT_…_PAYABLE` (liability) | −98000 |
| CAPTURE | `PLATFORM_FEE_REVENUE` | −2000 |
| REFUND | `MERCHANT_…_PAYABLE` | +30000 |
| REFUND | `PSP_A_RECEIVABLE` | −30000 |

Each journal sums to zero; the database refuses to commit one that does not.

---

## Why it is built this way

**Money is `BIGINT` paise.** Floating point cannot represent 0.1 exactly, so sums drift. Integers in minor units are exact; the fee is computed with explicit half-up rounding.

**The ledger defends itself.** Balance is checked in Java for a good error message *and* by a deferred constraint trigger at `COMMIT`, so a bug or a manual `psql` session cannot create an unbalanced journal. Triggers reject `UPDATE`, `DELETE` and `TRUNCATE` on postings and journals; corrections are new reversing entries. Every journal has a unique business `reference` (`capture:<payment>`, `refund:<refund>`, `settlement:<psp>:<ref>`), and a partial unique index allows one CAPTURE per payment, so every code path that records money is safely retryable.

**The UNKNOWN state.** When a PSP times out we don't know whether the customer was charged. Failing over to another PSP could charge them twice. LedgerSwitch fails over only on definitive outcomes (a decline, or a connection that was refused so no bytes reached the PSP). On timeouts, 5xx or a dropped connection the payment parks in `UNKNOWN`; a webhook or the status poller resolves it. "Not found at the PSP" is trusted only after a grace period, because the request may still be in flight.

**PSP calls never run inside a database transaction.** The attempt row is committed *before* the network call, so a crash mid-call leaves evidence. When the request is retried (or its idempotency lock expires), an in-flight attempt is treated as UNKNOWN, never retried blindly. There is no background sweeper for abandoned in-flight attempts yet (see Known limitations).

**Optimistic locking.** Payment updates use `UPDATE … WHERE id = ? AND version = ?`. The synchronous response, the webhook, the poller and reconciliation can all race to apply the same outcome; the loser reloads, sees the new state and does nothing. Events that would move a payment backwards (a late `authorized` after `captured`) are ignored.

**Idempotency keys.** The key row (`IN_PROGRESS`) and the payment row are inserted in one transaction. A concurrent duplicate blocks on the unique index, then gets `409`. A retry after completion gets the stored response byte for byte (`Idempotent-Replayed: true`). The same key with a different body gets `422`. If the owner crashed, the lock expires and the next retry resumes the payment. Redis caches completed responses only. It is an optimisation: if Redis is down, Postgres answers.

**Transactional outbox.** The state change and its event commit together. A relay publishes with `FOR UPDATE SKIP LOCKED`, keyed by payment id, so with a single relay a payment's events stay in order (with several relays they can interleave; see Known limitations). If Kafka is down, payments keep working and events queue in the table. Delivery is at-least-once; consumers deduplicate on the event id.

**Routing.** V1 ranks PSPs by a Laplace-smoothed success rate over a 5-minute sliding window (so 1/1 does not beat 950/1000), with a Resilience4j circuit breaker per PSP that counts only PSP-side failures (timeouts, 5xx, connection errors), not card declines. V2 is Thompson sampling: each PSP's success probability is a Beta distribution; ranking by a random draw keeps sending a little traffic to uncertain PSPs, so a recovered PSP is rediscovered automatically. Greedy V1 can't do that (see the demo below). Non-retryable declines (`INSUFFICIENT_FUNDS`, …) are not failed over, because another PSP would decline too.

**Reconciliation.** Classification (which may call the PSP status API) runs outside transactions. Writes go in 500-row batches. Matched rows post a SETTLEMENT journal (bank cash up, PSP receivable down), exactly once even if the day is re-run. Amount mismatches are flagged, never auto-"fixed".

More detail in [docs/DECISIONS.md](docs/DECISIONS.md). To learn the payments concepts behind this code phase by phase, with exercises, see [docs/LEARNING_ROADMAP.md](docs/LEARNING_ROADMAP.md).

---

## Failure scenarios

| Scenario | What could go wrong | How LedgerSwitch handles it | Proven by |
|---|---|---|---|
| Client retries a request | Customer charged twice | Idempotency key; stored response replayed | `IdempotencyTest.retry_after_completion_replays_the_original_response` |
| 100 identical requests at once | Several charges | Unique key insert serialises them: 1 charge, the rest get 409 | `IdempotencyTest.hundred_concurrent_requests_with_one_key_charge_exactly_once` |
| Same key, different body | Wrong payment returned silently | 422 `idempotency_key_reused` | `IdempotencyTest.same_key_with_a_different_body_is_rejected` |
| PSP times out after charging | Failover double-charges | UNKNOWN + status poll, no failover | `PaymentFlowTest.timeout_parks_payment_in_unknown_and_never_fails_over` |
| PSP times out, never got the request | Payment stuck forever | NOT_FOUND after grace → FAILED safely | `PaymentFlowTest.timeout_where_psp_never_charged_resolves_to_failed` |
| PSP status API also down | Wrong guess either way | Stays UNKNOWN, exponential backoff, manual review after N polls | `PaymentFlowTest.unknown_stays_unknown_while_the_psp_status_api_is_down` |
| Process crashes mid PSP call | Retry on another PSP double-charges | Attempt row committed first; when the payment is processed again it is marked UNKNOWN, not retried elsewhere | `PaymentFlowTest.crash_during_psp_call_is_recovered_as_unknown_not_retried_elsewhere` (drives the recovery path directly; no restart test yet) |
| Owner of an idempotency key crashes | Key locked forever | Lock TTL; next retry resumes the payment | `IdempotencyTest.abandoned_request_is_resumed_after_its_lock_expires` |
| Definitive decline | Lost sale | Fail over to the next PSP | `PaymentFlowTest.definitive_decline_fails_over_to_the_next_psp` |
| Connection refused | Lost sale | Classified NOT_SENT, safe to fail over | `HttpPspClientTest.connection_refused_is_not_sent_and_safe_to_fail_over` |
| Latency, mid-response cut, black hole | Treated as safe to retry | All classified Ambiguous | `PspNetworkChaosTest` (Toxiproxy) |
| Duplicate webhook | Applied twice | Inbox dedup on (psp, event_id) in the same transaction | `PspWebhookTest.duplicate_webhook_is_applied_once` |
| Late / out-of-order webhook | Payment moves backwards | State rank check, stale events ignored | `PspWebhookTest.out_of_order_and_late_events_never_move_a_payment_backwards` |
| Forged webhook | Fake "captured" | HMAC-SHA256, constant-time compare | `PspWebhookTest.forged_webhook_is_rejected` |
| "Authorized" arrives, "captured" is lost | Auto-capture payment stuck, PSP holds money the ledger never saw | Resolver completes stuck auto-captures (PSP capture is idempotent) | `PspWebhookTest.auto_capture_payment_left_authorized_by_a_webhook_is_completed_by_the_resolver` (found by jqwik) |
| Refund times out | Refunded twice or never | Refund id is the PSP idempotency key; UNKNOWN + poll | `PaymentFlowTest.ambiguous_refund_is_resolved_by_polling` |
| Over-refund | Refunded more than captured | Row lock + reserved amount check + DB CHECK constraint | `PaymentFlowTest.cannot_refund_more_than_captured` (sequential; concurrent refunds rely on `SELECT … FOR UPDATE` and are not load-tested yet) |
| Kafka down | Events lost, or payments blocked | Outbox keeps them; relay retries; payments unaffected | Design only: no Kafka-outage test yet |
| Kafka redelivers | Consumer double-counts | `processed_events` dedup | `OutboxKafkaTest.consumers_ignore_redelivered_events` |
| Non-INR payment | Posted to an INR account, rolled back after the PSP charged | Account codes carry their currency (`PSP_A_RECEIVABLE_USD`) | `PaymentFlowTest.payments_in_another_currency_post_to_that_currencys_accounts` (bug found in review) |
| Lost webhook and poll gave up | Ledger missing a capture | Reconciliation finds it in the settlement file and resolves via status API | `ReconciliationTest.sorts_every_row_into_the_right_bucket_and_settles_matches` |
| Settlement file wrong / missing rows | Money silently wrong | AMOUNT_MISMATCH / MISSING_IN_PSP flagged, never auto-fixed | `ReconciliationTest` |
| Re-running reconciliation | Settled twice | Settlement journal reference is unique | `ReconciliationTest.rerunning_a_day_does_not_settle_twice` |
| Bug writes an unbalanced journal | Books corrupted | Deferred trigger rejects the COMMIT | `LedgerServiceTest.unbalanced_journal_is_rejected_by_the_database_even_if_java_is_bypassed` |
| Someone edits a posting | History rewritten | Append-only triggers | `LedgerServiceTest.postings_cannot_be_updated_or_deleted` |
| Any random interleaving of the above | Something nobody thought of | Invariants checked after every step | `PaymentInvariantsProperties` (jqwik) |

---

## Testing

```bash
./mvnw test        # 62 tests; needs Docker for Testcontainers
```

- **Invariant checker after every integration test.** Every journal balances, the trial balance is zero, no payment has two captures, each payment row agrees with its CAPTURE/REFUND journals, refund rows agree with the payment, and at most one attempt per payment succeeded. A test cannot pass while leaving the books inconsistent.
- **Property-based (jqwik).** Random sequences of creates, client retries, PSP timeouts (charged and not charged), declines, connection failures, duplicate/late/out-of-order webhooks, refunds (some ambiguous) and polls. Invariants must hold after every step, no payment may have more than one successful PSP charge, and once everything resolves, **money at the PSPs must equal money in the ledger in both directions**, for charges and refunds. This test found a real bug (row "Authorized arrives, captured is lost" above).
- **Concurrency.** 100 threads, one idempotency key → exactly 1 PSP charge.
- **Chaos (Toxiproxy).** Latency, mid-response cuts, black holes and accepted-then-dropped connections between the app and a PSP are all classified as Ambiguous.
- **End to end with real Kafka.** Payment → outbox → relay → Kafka → merchant webhook + analytics consumer, in order, deduplicated.

---

## Benchmarks

Hardware: laptop, AMD Ryzen 5 8645HS (6 cores / 12 threads), 16 GB RAM, Windows 11. Postgres, Redis and Kafka in Docker Desktop (WSL2 VM with 3 GB); the app and mock-psp run as plain JVMs on the host. The mock PSP adds simulated latency (log-normal, PSP_A p50 80 ms / p99 600 ms). k6 `constant-arrival-rate`, 60 s, 10% of requests are client retries with a reused Idempotency-Key.

| Offered load | Achieved | p50 | p95 | p99 | Errors |
|---|---|---|---|---|---|
| 100 payments/s | 98 TPS | 249 ms | 802 ms | 1.17 s | 0% |
| 150 payments/s | 147 TPS | 429 ms | 1.26 s | 1.83 s | 0% |

The ledger invariants held afterwards across ~48,000 payments.

**Where the time goes.** At first the system saturated at ~118 TPS with multi-second queueing. Profiling showed the 20-connection pool fully busy with an average acquire wait of 445 ms, and Postgres sessions mostly waiting on `WALWrite`/`WALSync` during `COMMIT`. fsync is slow on Docker Desktop's VM disk. Fixes that keep durability intact:
1. Postgres group commit (`commit_delay=200`, `commit_siblings=5`): concurrent commits share one fsync.
2. A larger pool (40), so more commits can be grouped.
3. No dedup write when a merchant has no webhook URL (there is no side effect to deduplicate).
4. `SET LOCAL synchronous_commit = off` only for the metrics-only analytics consumer. Money-moving transactions always wait for fsync.

A payment costs about 4 fsync'd commits on the request path, plus webhooks and consumers. Next steps would be batched Kafka consumers, merging the idempotency-completion write into the final state transaction, and a real SSD-backed Postgres.

Reproduce: `docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 -e RATE=100 grafana/k6:0.57.0 run - < load-tests/k6/payments.js`

---

## Demo: a PSP degrades and traffic moves

`./scripts/demo-failover.sh` runs 50 payments/s. At t = 30 s, PSP_A switches to 40% success, 10% errors, 5% timeouts and higher latency. Output from a real run (traffic share per 5 s interval):

```
t=30s  PSP_A traffic= 95.7% success= 95.1%  | PSP_B traffic=  4.3% success= 90.3%  | PSP_C traffic=  0.0%
>>> Degrading PSP_A (40% success, 10% errors, 5% timeouts, slow)
t=35s  PSP_A traffic= 69.0% success= 88.3%  | PSP_B traffic= 28.9% success= 90.6%  | PSP_C traffic=  2.0%
t=40s  PSP_A traffic= 17.0% success= 86.4%  | PSP_B traffic= 78.1% success= 87.1%  | PSP_C traffic=  4.8%
t=45s  PSP_A traffic=  6.6% success= 85.6%  | PSP_B traffic= 89.8% success= 88.8%  | PSP_C traffic=  3.6%
t=80s  PSP_A traffic=  0.8% success= 82.3%  | PSP_B traffic= 92.4% success= 89.4%  | PSP_C traffic=  6.8%
```

Traffic moved off the degraded PSP within about 10 seconds, with no operator action. During the run **96.4% of payments were captured although only 87.7% of individual PSP attempts succeeded**: definitive declines fail over, timeouts are resolved, nothing is charged twice.

This run also shows the weakness of greedy routing. PSP_A's windowed success rate stays inflated (~82%) because, once traffic leaves, it gets almost no fresh samples. A greedy router would also never notice a recovery. Thompson sampling (`PUT /admin/routing/strategy {"strategy":"THOMPSON"}` or `ROUTING_STRATEGY=THOMPSON`) keeps probing it.

The same shift appears in the Grafana panel *Traffic share by PSP*. To make the README GIF, screen-record that panel while the script runs.

## Reconciliation on a real run

5,300 payments through the mock PSPs (3% of PSP_A charges time out *after* charging; settlement files inject 2% missing rows and 1% wrong amounts):

| PSP | File rows | Matched | Missing in ledger | Missing in PSP file | Amount mismatch |
|---|---|---|---|---|---|
| PSP_A | 4,898 | 4,863 | 0 | 89 | 35 |
| PSP_B | 70 | 70 | 0 | 1 | 0 |
| PSP_C | 199 | 196 | 0 | 6 | 3 |

Every timeout-that-charged was already resolved by webhooks or polling before reconciliation (zero missing in ledger). The flagged rows match the injected error rates.

---

## Project layout

```
ledgerswitch-app/   payment switch (modular monolith)
  src/main/java/com/ledgerswitch/{ledger,payments,idempotency,routing,psp,webhooks,outbox,recon,admin}
  src/main/resources/db/migration     Flyway: V1 ledger, V2 payments, V3 reconciliation
mock-psp/           simulated PSPs with failure knobs, webhooks and settlement files
load-tests/k6/      load test
observability/      Prometheus + Grafana provisioning and dashboard
scripts/            failover demo
docs/               build plan and design decisions
```

## API reference

| Method | Path | Notes |
|---|---|---|
| POST | `/v1/payments` | `X-Merchant-Id`, `Idempotency-Key`; body `{amount, currency, capture_mode?, merchant_reference?}`. 201 final state, 202 UNKNOWN |
| GET | `/v1/payments/{id}` | Includes attempts |
| POST | `/v1/payments/{id}/capture` | For `capture_mode: MANUAL`; idempotent |
| POST | `/v1/payments/{id}/refunds` | `Idempotency-Key`; partial or full |
| GET | `/v1/payments/{id}/refunds` | |
| POST | `/webhooks/psp/{psp}` | PSP → LedgerSwitch, `X-Psp-Signature: sha256=…` |
| GET | `/admin/overview` | Everything the console's first screen needs in one call (volume, PSP health, traffic buckets, balance proof, attention queue) |
| GET | `/admin/payments?status=&q=&before=`, `/admin/payments/{id}` | Search by id, id suffix, PSP or merchant reference; detail includes ledger postings |
| GET | `/admin/ledger/balances`, `/admin/ledger/invariants` | |
| GET/PUT | `/admin/routing`, `/admin/routing/strategy` | |
| POST | `/admin/resolver/run`, `/admin/recon/runs` | Manual triggers (both also run on schedules) |

Merchant authentication is simplified to the `X-Merchant-Id` header, and `/admin` is unauthenticated. Both are out of scope here; in production they would sit behind API keys and an internal network.

## Known limitations

Found in design review and not fixed yet. Each is a good next commit, with a failing test first.

- **Idempotency lease expiry during a slow request.** If a request outlives the 30 s lock, a retry can take over while the original is still running. The original then fails with a 500, and the payment can be left UNKNOWN with no UNKNOWN attempt for the poller to find. A fencing token, or renewing the lease, fixes it.
- **No sweeper for abandoned in-flight attempts.** Recovery only runs when the same request is retried. A background job should move old PENDING attempts to UNKNOWN.
- **Several outbox relays can reorder a payment's events.** `SKIP LOCKED` splits batches across relays. The fix is a single leader (advisory lock), or consumers that ignore events older than the state they hold.
- **Merchant webhooks give up after about 30 s of retries.** There is no dead-letter queue or per-merchant delivery table yet, so a long merchant outage drops events.
- **Routing state is per instance.** Each app instance keeps its own success window and circuit breakers. Behind a load balancer they would need shared counters, for example in Redis.
- **Settlement is booked gross.** Real PSPs settle net of MDR and tax, refunds and chargebacks aren't in the recon file model, and recon matches by UTC capture day rather than open receivables. There are no merchant payouts, voids, auth expiry, partial capture or disputes yet.
- **Late success after FAILED is only logged.** It should post to a suspense account and trigger an automatic refund.

## Status against the plan

Weeks 1–10 of [the build plan](docs/BUILD_PLAN.md) are implemented: ledger, payments API, state machine, idempotency, mock PSP with failure knobs, webhooks, outbox + Kafka, UNKNOWN handling, routing V1 + V2, refunds, fees, reconciliation, property/concurrency/chaos tests, load test, dashboards and tracing. A small admin dashboard (week 11) also exists.

Still to do: cloud deployment, the failover GIF and demo video, and the final resume bullets.
