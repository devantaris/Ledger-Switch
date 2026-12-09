# LedgerSwitch learning roadmap

Use LedgerSwitch as your way into the payments world. The code was written with a lot of AI help, so the goal is to understand it as if you had written it yourself. By the end you should be able to explain every design decision, rebuild any part from a blank file, and defend it in a Juspay, JPMorgan or Morgan Stanley interview.

Path shorthand used below:
- `main:` = `ledgerswitch-app/src/main/java/com/ledgerswitch/`
- `test:` = `ledgerswitch-app/src/test/java/com/ledgerswitch/`
- `db:` = `ledgerswitch-app/src/main/resources/db/migration/`

---

## 1. How to use this roadmap

Plan on 8 to 10 weeks at about 10 to 12 hours a week. Do the phases in order, because each one builds on the last.

| Week | Phase | Week | Phase |
|---|---|---|---|
| 1 | 1. Money and double entry | 6 | 6. Outbox and Kafka |
| 2 | 2. Lifecycle and Indian rails | 7 | 7. Routing and bandits |
| 3 | 3. Idempotency | 8 | 8. Reconciliation |
| 4 | 4. Postgres concurrency | 9 | 9. Testing, 10. Operations |
| 5 | 5. Distributed failure | 10 | Capstone, mock interviews |

Work through each phase with the same five-step loop:

1. **Read.** Start with the external sources, then the code, with `docs/DECISIONS.md` open alongside.
2. **Trace.** Run one test in the IntelliJ debugger, or with `./mvnw -pl ledgerswitch-app test -Dtest=Class#method` (Docker must be running). Draw the sequence on paper and mark every commit.
3. **Break.** Make the change on a `learn/phase-N` branch. Write down which test should fail, and why, before you run anything. A wrong prediction shows you exactly where your understanding has a gap. Undo with `git restore .`.
4. **Rebuild.** Empty the class, turn off AI completion, and rewrite it until the existing tests pass. Only compare with the original afterwards.
5. **Explain.** Give a five-minute spoken explanation, then answer the self-check questions without notes.

The "fix a real gap" tasks come from the README's *Known limitations* section and from interview reviews. For each one, write a failing test first, then fix it. These commits are your own work, and they are what you should show interviewers.

---

## 2. Phases

### Phase 1: Money as integers and double-entry accounting

**Concept.** Store money as integer paise, never as floats. A journal is a set of postings that sum to zero; here +amount is a debit and −amount is a credit. Every account has a *normal balance*: debit for assets and expenses, credit for liabilities and revenue. The chart of accounts lists every account the system uses. All of this matters because a payments company holds other people's money: if the books don't balance, you can't prove where any rupee is.

**In this repo.**
- `main:ledger/Accounts.java`: the chart of accounts. Each account code includes its currency.
- `main:ledger/LedgerService.java`: `post` and `validate`.
- `db:V1__ledger.sql`: the deferred `postings_balanced` trigger, the append-only triggers, the unique `reference`, the `journal_entries_one_capture_per_payment` index and the `account_balances` view.
- `Payment.fee()`: the fee, with half-up rounding.

**Trace it.** Put a breakpoint in `LedgerService.post` and run `PaymentFlowTest#captured_payment_is_recorded_in_the_ledger_with_fee`. While it is paused, query `postings` from `docker compose exec postgres psql -U ledgerswitch`. The new rows are not visible yet, because the transaction has not committed. Then explain why the merchant payable balance is −98,000.

**Break it.** Swap the debit and credit in `PaymentStateService.refundSucceeded`. `partial_then_full_refund` fails. Invariant 6 in `LedgerInvariantChecker` does *not* catch it, because it only sums the positive legs. Write the invariant that would catch it. Then remove `DEFERRABLE INITIALLY DEFERRED` from the balance trigger, predict the error, and run it.

**Rebuild it.** In a scratch schema, write the three ledger tables and the deferred trigger. Then rewrite `LedgerService.post` so it is idempotent per reference, including the `ON CONFLICT` race, until `LedgerServiceTest` passes.

**Fix a real gap: groundwork for net settlement.**
- Add two accounts: `pspFeeExpense` (EXPENSE) and `gstInputCredit` (ASSET).
- Write a test that posts a ₹1,000 net settlement at 1.8% MDR plus 18% GST:
  - Dr `BANK_CASH` 97,876
  - Dr MDR expense 1,800
  - Dr GST input 324
  - Cr `PSP_A_RECEIVABLE` 100,000
- Assert that the receivable ends at zero.

**Read.**
- Modern Treasury, *Accounting for Developers*, Parts I–III.
- Square Engineering, *Books: An immutable double-entry accounting database service*.
- Stripe Engineering, *Ledger: Stripe's system for tracking and validating money movement*.

| Self-check | A strong answer must include |
|---|---|
| Why BIGINT paise and not double or BigDecimal? | 0.1 can't be represented exactly, so sums drift. Rounding should be an explicit policy. BigDecimal has `equals` and scale pitfalls. Minor-unit exponents differ by currency (JPY 0, KWD 3). |
| Why check the balance in Java *and* in a deferred trigger? | Java gives a clear error message. The database is the last line of defence against psql sessions and migrations. The trigger must be deferred because the legs are inserted one at a time. |

---

### Phase 2: The payment lifecycle and India's card and UPI rails

**Concept.** Card payments involve four parties (cardholder, issuer, acquirer and merchant) plus a network: Visa, Mastercard or RuPay. A payment aggregator or gateway (PA/PG) sits in front of the acquirer. A card payment moves through these steps:

1. **Authorise:** the issuer places a hold on the funds.
2. **Capture:** the merchant claims the held amount.
3. **Clearing and settlement:** money moves between the banks, usually T+1 or T+2.
4. **Payout:** the merchant is paid.

A refund or a chargeback can come later. The merchant pays an MDR (merchant discount rate), made up of interchange, the network fee and the acquirer's markup. GST at 18% is charged on top of the MDR. UPI and RuPay debit carry zero MDR.

UPI works differently. It is a push payment routed through NPCI, usually with no separate authorise and capture. A UPI transaction can sit in a pending or "deemed" state until a status check resolves it.

The RBI's payment aggregator (PA) rules require merchant funds to be held in escrow and settled on set timelines. In this codebase, that obligation is `MERCHANT_*_PAYABLE`.

**In this repo.**
- `main:payments/PaymentStatus.java`: `next()` and `rank`.
- `AttemptStatus`, `CaptureMode`, `PaymentProcessor.capture` and `PaymentService.refund`.
- The CHECK constraints in `db:V2__payments.sql`.
- `PspSimulator` in mock-psp.

**Trace it.** Run `PaymentFlowTest#manual_capture_flow_and_capture_is_idempotent`. List each status the payment passes through and which `PaymentStateService` method writes it.

**Break it.** Add `AUTHORIZED -> REFUNDED` to `next()`. Probably no test fails. Explain why the transition is still wrong: an uncaptured hold should be *voided*, and the ledger has nothing to reverse.

**Rebuild it.** Rewrite `PaymentStatus`, plus a table-driven test that checks every from→to pair against a matrix you drew by hand.

**Fix a real gap: voids and authorisation expiry.**
- Add a `V5` migration for `VOIDED` and `EXPIRED`.
- Add `POST /v1/payments/{id}/cancel` for MANUAL payments, and a void endpoint in mock-psp.
- Add a job that expires stale AUTHORIZED payments. Make the window configurable: holds often lapse after about 7 days, but this varies by network.
- Done when: capturing either state returns 409, and neither state posts a journal.

**Read.**
- Ahmed Siddiqui, *The Anatomy of the Swipe*.
- RBI, *Guidelines on Regulation of Payment Aggregators and Payment Gateways* (17 March 2020).
- RBI, *Harmonisation of Turn Around Time (TAT) and customer compensation for failed transactions using authorised Payment Systems* (20 September 2019).
- NPCI's UPI procedural guidelines (npci.org.in).

| Self-check | A strong answer must include |
|---|---|
| Walk ₹1,000 from a card tap to the merchant's bank account. | Hold → capture → clearing → network settlement → PA escrow → payout. Who holds the money at each step, and where MDR and GST come off. |
| How does UPI differ from cards, and what does the 2019 TAT circular require? | UPI is a push payment with pending/deemed states and a status check. Failed debits must be auto-reversed within set timelines, or the customer is compensated. That maps to UNKNOWN plus polling. |

---

### Phase 3: Idempotency and exactly-once effects

**Concept.** Clients retry requests. An idempotency key means "do this at most once and always give the same answer". Exactly-once *delivery* is impossible. Exactly-once *effects* come from deduplicating at every point where money moves.

**In this repo.**
- `main:idempotency/IdempotencyService.java`:
  - `begin` returns `Started`, `Resumed` or `Replay`.
  - `complete` stores the final response.
  - `hash` computes the request hash.
- `IdempotencyCache`: Redis, which holds only COMPLETED responses.
- Deduplication further down the chain:
  - The attempt id is the PSP's `merchant_reference`.
  - The refund id is the PSP's refund key.
  - The journal `reference` is unique in the ledger.

**Trace it.** Put a thread-only breakpoint on the `INSERT … ON CONFLICT` in `begin`, then run `IdempotencyTest#hundred_concurrent_requests_with_one_key_charge_exactly_once`. Watch 99 threads block on the uncommitted unique-index entry, wake up, take the `FOR UPDATE` path and receive 409.

**Break it.** Delete the `!row.lockExpired()` branch that returns 409. Predict what both concurrency tests do, and which constraint, if any, still protects you.

**Rebuild it.** Write `IdempotencyService` without the cache until `IdempotencyTest` passes. Then add the cache, and explain why IN_PROGRESS must never be cached.

**Fix two real gaps.**

*A lease can expire while its request is still running.* Reproduce it with `lock-ttl=1s` and `FakePspClient.latency(3000)`:
1. The retry, R2, takes over the key, and `process` marks the PENDING attempt UNKNOWN.
2. The original request, R1, then gets a retryable decline, which moves the attempt UNKNOWN→DECLINED.
3. R1 tries to fail over. `startAttempt` throws because the payment is now UNKNOWN, and R1 returns 500.
4. The payment is left UNKNOWN, but no attempt is UNKNOWN, so the poller never picks it up.

Fix it with a `lease_token` (a fencing token) that `complete` and the state changes must check, or by renewing the lease during long PSP calls.

*`complete()` has no IN_PROGRESS guard.* Add `AND status = 'IN_PROGRESS' AND lease_token = :t`. Done when: a stored response never changes after it is written.

**Read.**
- Brandur Leach, *Implementing Stripe-like Idempotency Keys in Postgres* (https://brandur.org/idempotency-keys).
- Stripe, *Designing robust and predictable APIs with idempotency* (https://stripe.com/blog/idempotency).
- Airbnb Engineering, *Avoiding Double Payments in a Distributed Payments System*.
- Martin Kleppmann, *How to do distributed locking* (the section on fencing tokens).

| Self-check | A strong answer must include |
|---|---|
| 100 simultaneous requests arrive with the same key. What happens? | The key and the payment are inserted in one transaction. The other 99 block on the unique index, then see IN_PROGRESS with a live lock and get 409. Exactly one creator. |
| What does "exactly once" really mean here? | At-least-once delivery everywhere, plus deduplication at each effect: the key, the PSP reference, the journal reference, the webhook inbox and `processed_events`. |

---

### Phase 4: Concurrency in Postgres

**Concept.** Four tools:
- READ COMMITTED isolation, the Postgres default.
- Row locks taken with `FOR UPDATE`.
- Optimistic compare-and-set on a `version` column.
- `SKIP LOCKED` work queues.

These matter because the synchronous response, a webhook, the poller and recon can all write to the same payment within milliseconds of each other.

**In this repo.**
- `PaymentRepository.compareAndSet` and `PaymentStateService.mutate`.
- `findForUpdate` together with `RefundRepository.reservedAmount`.
- `AttemptRepository.leaseDueUnknown`: `SKIP LOCKED`, with `next_poll_at` acting as the lease.
- `OutboxRelay.publishBatch`.
- DECISIONS §5–6.

**Trace it.** Open two psql sessions.
1. In the first, run `BEGIN; UPDATE payments SET version = version + 1 WHERE id = X AND version = 3;`.
2. Run the same statement in the second session. It blocks.
3. Commit the first session. The second reports `UPDATE 0`, because READ COMMITTED re-checks the WHERE clause against the new row.

That is exactly the path by which `compareAndSet` returns false.

**Break it.** Remove `FOR UPDATE` from `findForUpdate`. `cannot_refund_more_than_captured` still passes, because it runs sequentially. Write a test that fires 20 concurrent ₹1 refunds at a ₹10 payment and watch it fail.

**Rebuild it.** Rewrite `compareAndSet`, `mutate` and `leaseDueUnknown`. Test them with two threads and a `CountDownLatch`.

**Fix a real gap: nothing sweeps abandoned PENDING attempts.**
- Add a scheduled job to `UnknownResolver` that leases PENDING attempts older than `read-timeout × max-attempts + margin` (using `SKIP LOCKED`) and calls `attemptAmbiguous` on each.
- Explain why the threshold must be longer than the slowest possible live request, and how that interacts with the Phase 3 fix.
- Done when: a stale PENDING attempt with no retry reaches UNKNOWN and is then resolved.

**Read.**
- PostgreSQL docs, *Transaction Isolation* (https://www.postgresql.org/docs/current/transaction-iso.html).
- PostgreSQL docs, *Explicit Locking* (https://www.postgresql.org/docs/current/explicit-locking.html), and the "Locking Clause" section of the SELECT page.
- Martin Kleppmann, *Designing Data-Intensive Applications* (DDIA), chapter 7.

| Self-check | A strong answer must include |
|---|---|
| Why compare-and-set for payments but `FOR UPDATE` for refunds? | A payment has few writers and short decisions. A refund checks a sum across rows, which is a write-skew risk, so it serialises on the payment row. |
| Why not call the PSP inside a transaction? | It would hold locks and a pooled connection for up to 2 s and starve the pool. Committing the attempt first means a crash leaves evidence. |

---

### Phase 5: Distributed failure: UNKNOWN, timeouts and webhooks

**Concept.** A timeout does not mean "no". Every PSP call has one of four outcomes:
- **Approved.**
- **Declined.**
- **Not sent**: provably never received by the PSP.
- **Ambiguous**: the PSP may or may not have acted.

The switch fails over to another PSP only when the outcome is definitive. Ambiguous payments wait in UNKNOWN until a webhook or a status poll resolves them. Webhooks can arrive late, more than once, or out of order. This is the strongest interview story in the project, because failing over on an ambiguous result is how customers get charged twice.

**In this repo.**
- `main:psp/PspResult.java`.
- `HttpPspClient.send` and `neverReachedPsp`.
- `PspGateway.authorize`: the circuit breaker treats a decline as success.
- `PaymentProcessor.process`, including crash recovery.
- `UnknownResolver`: `resolveAttempt` and `notFoundGrace`.
- `WebhookProcessor.handle`: inbox dedup in the same transaction.
- `WebhookSignature.verify`.

**Trace it.** Run `PaymentFlowTest#timeout_parks_payment_in_unknown_and_never_fails_over`, then `PspWebhookTest#out_of_order_and_late_events_never_move_a_payment_backwards`. Note the `Applied` result for each event.

**Break it.** Map `ResourceAccessException` to `NotSent`. `HttpPspClientTest` and `PspNetworkChaosTest` fail, but `PaymentFlowTest` passes because it uses `FakePspClient`. Explain which layer each test covers. Then make the processor fail over on `Ambiguous` and let jqwik hunt for a double charge.

**Rebuild it.** Rewrite `send` and `neverReachedPsp` until both PSP test classes pass.

**Fix two real gaps.**

*Every non-402 4xx is treated as a decline.* Classify them properly:
- 408: Ambiguous.
- 409 (duplicate reference): Ambiguous, then look up the existing charge.
- 429: NotSent, and count it against the breaker.
- 401/403: NotSent, and raise an alert.
- 400/422: a request error.

Today, a PSP that returns 401 to every call never trips the breaker.

*A late success after FAILED is only logged.* Change it to:
1. Post Dr PSP receivable, Cr a new `SUSPENSE` liability.
2. Issue an automatic refund keyed `auto-refund:<attemptId>`.
3. When the refund succeeds, post Dr SUSPENSE, Cr receivable.

Done when: a jqwik operation "late success after NOT_FOUND" leaves SUSPENSE at zero.

**Read.**
- DDIA, chapter 8.
- AWS Builders' Library: Marc Brooker, *Timeouts, retries, and backoff with jitter*; and *Making retries safe with idempotent APIs*.
- Pat Helland, *Idempotence Is Not a Medical Condition* (ACM Queue, 2012).

| Self-check | A strong answer must include |
|---|---|
| Connection refused vs read timeout? | Refused means no bytes reached the PSP, so it is safe to fail over. A timeout, or a reset after sending, means the PSP may have processed it. |
| Why trust "not found" only after a grace period? | The request may still be in flight. Failing early invites a late success. And the missing webhook protections: a signed timestamp (against replays) and secret rotation. |

---

### Phase 6: The transactional outbox, Kafka and at-least-once delivery

**Concept.** A *dual write* means writing to the database and then, separately, publishing to Kafka. If the process crashes in between, an event is lost, or an event goes out for a change that never committed. The outbox pattern fixes this. The event is written to an outbox table in the same transaction as the state change, a relay publishes it later, and consumers deduplicate.

**In this repo.**
- `main:outbox/OutboxWriter.java` (`Propagation.MANDATORY`).
- `OutboxRelay`: `SKIP LOCKED`, keyed by aggregate id, and rows are marked only after the broker acks.
- `ProcessedEvents`, `AnalyticsConsumer` and `MerchantWebhookDispatcher`.
- `KafkaConfig.kafkaErrorHandler`: gives up after 30 s.
- `application.yml`: `acks: all` and `enable.idempotence: true`.

**Trace it.** Run `OutboxKafkaTest#captured_payment_events_reach_kafka_and_the_merchant` with breakpoints in `append` (note which transaction is active), in `publishBatch`, and in both consumers.

**Break it.** Change `append` to `REQUIRES_NEW` and describe the crash that now produces an event for a change that never committed. Then key records with random UUIDs: the ordering assertion starts failing only sometimes. That flakiness is the lesson.

**Rebuild it.** Rewrite `OutboxWriter`, `publishBatch` and `ProcessedEvents`.

**Fix two real gaps.**

*Several relays can reorder events.*
- Take `pg_try_advisory_xact_lock(<relay-id>)` at the start of each batch, so only one relay publishes at a time.
- Add the payment `version` to `PaymentEvent`, so consumers can drop stale events.

*Merchant webhooks are dropped after about 30 s.*
- Add a `merchant_webhook_deliveries` table. The consumer only enqueues rows into it.
- A scheduled sender retries with backoff for hours, then marks the delivery DEAD and surfaces it in the console.
- Done when: an endpoint that is down for 10 minutes still receives every event.

**Read.**
- Chris Richardson, *Pattern: Transactional outbox* (https://microservices.io/patterns/data/transactional-outbox.html).
- Brandur Leach, *Transactionally Staged Job Drains in Postgres*.
- DDIA chapter 11, and the "Message Delivery Semantics" section of the Apache Kafka documentation.

| Self-check | A strong answer must include |
|---|---|
| Kafka is down for an hour. What happens? | Payments are unaffected. The outbox grows and `ledgerswitch.outbox.unpublished` rises, then drains when Kafka returns. No test covers this yet. |
| Where do duplicates come from, and what doesn't `enable.idempotence` cover? | A crash between send and mark, consumer redelivery, and the dispatcher delivering before it records the delivery. Producer idempotence does not stop a batch being re-sent or events being reordered across relays. |

---

### Phase 7: Routing, circuit breakers and the multi-armed bandit

**Concept.** Send each payment to the PSP most likely to approve it.
- V1 is greedy: it ranks PSPs by smoothed success rate.
- V2 uses Thompson sampling: it models each PSP's success rate as Beta(s+1, f+1), where s and f are recent successes and failures, takes one random draw per PSP, and ranks by the draws.
- Circuit breakers stop sending traffic to a PSP that keeps failing.

Juspay sells higher authorisation rates, and one extra percentage point is a lot of money.

**In this repo.**
- `main:routing/SlidingWindowStats.java`: 30 buckets of 10 s each, lock-free.
- `SuccessRateStrategy`, `ThompsonSamplingStrategy` and `BetaSampler` (Marsaglia–Tsang).
- `Router`: kept in memory.
- `PspGateway.authorize`: a decline counts as a failure for routing but a success for the breaker.
- `scripts/demo-failover.sh`.

**Trace it.** Run the demo with `ROUTING_STRATEGY=THOMPSON`. Watch the Grafana panel "Traffic share by PSP" and `GET /admin/routing`.

**Break it.** Remove the smoothing in `smoothedSuccessRate`. `success_rate_does_not_trust_tiny_samples` fails, because 1 success out of 1 now beats 950 out of 1000.

**Rebuild it.** Rewrite `SlidingWindowStats` with an injectable `Clock`, plus `BetaSampler` and `ThompsonSamplingStrategy`, until `RoutingStrategyTest` passes.

**Fix two real gaps.**

*Thompson sampling only rediscovers a recovered PSP once its old failures age out of the window.*
- Discount old evidence: decay each bucket's counts by a factor γ for every bucket of age.
- Done when: in a simulated-clock test, PSP_A recovers after a 5-minute outage and is back above 50% of traffic within 60 s.

*Routing state is per instance.*
- Move the counters to Redis (for example `HINCRBY rt:{psp}:{epoch}` with a TTL), and fall back to local counters if Redis is down.
- Defend whether the circuit breakers should stay local.

**Read.**
- Russo, Van Roy, Kazerouni, Osband and Wen, *A Tutorial on Thompson Sampling* (arXiv:1707.02038).
- Garivier and Moulines, *On Upper-Confidence Bound Policies for Switching Bandit Problems*.
- Martin Fowler, *CircuitBreaker* (https://martinfowler.com/bliki/CircuitBreaker.html).

| Self-check | A strong answer must include |
|---|---|
| Derive the posterior. | A uniform Beta(1,1) prior multiplied by the likelihood p^s(1−p)^f gives Beta(s+1, f+1). Its mean, (s+1)/(s+f+2), is V1's Laplace smoothing. V1 ranks by the mean; V2 ranks by a sample. |
| What is the exploitation trap, and should declines count against a PSP? | Greedy routing starves a PSP of traffic, so its estimate goes stale (the README demo shows PSP_A frozen at about 82%). A decline should not trip the breaker. For routing it is debatable: issuer declines such as INSUFFICIENT_FUNDS are noise, so segment by BIN or exclude non-retryable codes. |

---

### Phase 8: Reconciliation and settlement accounting

**Concept.** Reconciliation proves that the ledger matches the outside world. Every row lands in one of four buckets: matched, missing in the ledger, missing in the PSP file, or amount mismatch. Real PSPs settle *net*: captures minus refunds, chargebacks, MDR and GST.

**In this repo.**
- `main:recon/ReconciliationService.java`: classifies outside any transaction, then writes in batches of 500 (`autoResolve`, `settle`).
- `NightlyReconciliation`: reconciles the previous UTC day.
- `db:V3__reconciliation.sql`.
- `SettlementRow.type`, which is currently ignored.
- mock-psp's `settlementCsv`, which emits CAPTURE rows only.

**Trace it.** Create a payment, refund ₹300, run recon, then query `account_balances`. `PSP_A_RECEIVABLE_INR` comes out at **−30,000**, which means an asset account is carrying a credit balance. Explain why: settlement is booked gross, and the file contains no refund rows.

**Break it.** Add the run id to the settlement reference. `rerunning_a_day_does_not_settle_twice` fails. Explain why business references, not technical ids, are what make posting idempotent.

**Rebuild it.** Do the matching set-based, as DECISIONS §10 suggests: `COPY` the file into a staging table, then use one `FULL OUTER JOIN` on `psp_reference` to produce all four buckets.

**Fix two real gaps.**

*Refunds and chargebacks are not reconciled.*
- Have mock-psp emit REFUND and CHARGEBACK rows.
- Match them on `refunds.psp_refund_reference` and post Dr receivable, Cr bank.
- Done when: after a capture, a refund and recon, the receivable is 0.

*Matching is by UTC day, not by open items.*
- Keep one open item per capture and per refund, and close it whenever a matching row arrives, whatever the date.
- Report items by age.
- Note that Indian cut-offs follow IST, and UTC midnight is 05:30 IST.
- Done when: a capture at 23:59 UTC that is settled the next day produces no false break.

**Read.**
- Stripe Docs, *Payout reconciliation report*.
- Adyen Docs, *Settlement details report*.
- Stripe's *Ledger* post again, this time read with reconciliation in mind.

| Self-check | A strong answer must include |
|---|---|
| Why never auto-fix an amount mismatch? | Either side may be wrong. Money changes need a human and an audit trail. Automate only what the PSP's own API can prove. |
| What does a negative receivable after settlement mean? | A reduction, such as a refund, was booked but never netted in the settlement. That is a gap in the model. |

---

### Phase 9: Testing for correctness

**Concept.**
- Test invariants, not just examples.
- Property-based tests generate random operation sequences and shrink any failure down to a minimal case.
- Chaos tests inject real network faults.
- Load tests should use an *open* arrival model, where requests keep arriving at a fixed rate however slow the system gets.

**In this repo.**
- `test:support/AbstractIntegrationTest.java`: checks 8 invariants after every test.
- `test:PaymentInvariantsProperties.java`: jqwik.
- `FakePspClient.Mode`.
- `chaos/PspNetworkChaosTest.java`: Toxiproxy.
- `load-tests/k6/payments.js`: `constant-arrival-rate`.

**Trace it.** Reintroduce the bug jqwik found ("Authorized arrives, captured is lost") by deleting the `stuckAutoCapture` loop in `UnknownResolver.resolveDue`. Run the property and read the shrunk counterexample.

**Break it.** Delete `moneyInvariantsHold`, then repeat the refund swap from Phase 1. Count how many tests still notice.

**Rebuild it.** Write a jqwik property against an in-memory model of `PaymentStatus`: rank never decreases, except into FAILED. Then rebuild invariants 5 and 8 in SQL.

**Fix a real gap.** Add the three tests the README admits are missing:
1. A Kafka outage: pause the container, keep sending payments, resume it, and check that every event arrives.
2. Concurrent refunds.
3. A real crash between the attempt commit and the PSP response, followed by a restart.

Also add a lease-expiry operation to the jqwik generator. It should fail until the Phase 3 fix is in.

**Read.**
- John Hughes, *Experiences with QuickCheck: Testing the Hard Stuff and Staying Sane*.
- The jqwik User Guide (jqwik.net).
- Gil Tene, *How NOT to Measure Latency*.

| Self-check | A strong answer must include |
|---|---|
| Which invariants are enforced, and which are missing? | The 8 in `LedgerInvariantChecker`, plus at least two that are missing: per-merchant payable reconciliation, and refund leg direction. |
| Why use `constant-arrival-rate`, and what limited throughput at 118 TPS? | An open model avoids coordinated omission. The limit was fsync on commit on the Docker VM disk plus waits for pool connections. The fix was group commit and a bigger pool, with async commit used only for analytics. |

---

### Phase 10: Observability and operations

**Concept.** Learn that money is at risk before a merchant tells you. Watch the four golden signals (latency, traffic, errors, saturation) plus payment-specific signals.

**In this repo.**
- `main:admin/OverviewService.java` (books proof, PSP health, attention queue) and `AdminController`.
- `static/dashboard.html`.
- Metrics `ledgerswitch.psp.outcomes` and `ledgerswitch.outbox.unpublished`.
- `observability/` and `PRODUCT.md`.

**Trace it.**
1. Start everything with `docker compose --profile apps --profile observability up -d --build`.
2. Set PSP_B's `timeout_rate` to 0.3.
3. Follow one UNKNOWN payment from the attention queue, through its drill-down, to its Jaeger trace.

**Break it.** Run `docker compose stop kafka` while k6 is running. Watch the outbox backlog grow and then drain once Kafka is back, while payments stay healthy throughout.

**Rebuild it.** Rewrite the books query in `OverviewService` and add a Grafana panel for it.

**Fix a real gap: `NEEDS_REVIEW` is only a log line.**
- Persist review cases to a table.
- Add gauges for open reviews, for the age of the oldest UNKNOWN, and for the age of the oldest unpublished outbox row.
- Show review cases in the attention queue.
- Alert on any invariant violation, an UNKNOWN older than 15 minutes, outbox lag over 1 minute, a breaker open for more than 5 minutes, and recon breaks older than 2 days.

**Read.**
- Google SRE Book, *Monitoring Distributed Systems* (https://sre.google/sre-book/monitoring-distributed-systems/).
- Google SRE Workbook, *Alerting on SLOs* (https://sre.google/workbook/alerting-on-slos/).

| Self-check | A strong answer must include |
|---|---|
| A merchant says "the customer was charged but our order failed". How do you investigate? | Search by merchant reference, then check the attempts (any UNKNOWN?), the journals, the webhook inbox outcomes and the recon item. Decide between a refund and a suspense entry. |
| What should page someone, and what should become a ticket? | Page on invariant violations, UNKNOWN age and outbox stalls. Raise a ticket for recon breaks and for PSP degradation that routing already absorbs. |

---

## 3. Capstone (weeks 9 and 10)

Build A. Build B as well if you have time.

**A. Net settlement with MDR and GST, plus merchant payouts.** Done when:
1. Recon applies MDR per PSP and per payment method, plus 18% GST, and posts the Phase 1 journal. The receivable nets to zero across captures, refunds and fees.
2. mock-psp's settlement file has gross, fee, tax and net columns, and recon flags `FEE_MISMATCH` separately from `AMOUNT_MISMATCH`.
3. A daily payout posts Dr `MERCHANT_x_PAYABLE`, Cr `BANK_CASH`. It is idempotent by `payout:<merchant>:<date>` and never pays out more than the merchant's payable balance.
4. A new per-merchant invariant holds: payable = captures − fees − refunds − payouts.
5. jqwik passes with payouts as an operation, and the README shows the worked journal.

**B. Disputes and chargebacks.** Done when:
1. A `disputes` table tracks OPEN → EVIDENCE_SUBMITTED → WON / LOST, with a deadline for submitting evidence.
2. A chargeback posts Dr merchant payable, Cr PSP receivable, plus a fee. Winning the dispute reverses the entry. If the payable would go negative, the shortfall goes to a merchant receivable instead.
3. Amounts under dispute cannot be refunded.
4. Dispute webhooks and recon rows are deduplicated like every other event.
5. A one-page note compares UPI complaints (NPCI's UDIR) and the RBI TAT reversal rules with card chargebacks.

---

## 4. "Own it" checklist

You should be able to do every item without notes.

- [ ] Whiteboard a ₹1,000 capture (with a 2% fee) followed by a ₹300 refund: every account, sign and balance. Add gross settlement, explain why the receivable ends at −30,000, and fix it with net settlement.
- [ ] Give the normal balance of every account in `Accounts.java`, and explain why `balance()` comes out negative for liabilities.
- [ ] Explain the UNKNOWN state: the four `PspResult` types, why the switch never fails over on Ambiguous, how webhooks and polls resolve it, and why there is a NOT_FOUND grace period.
- [ ] Draw the state machine with its `rank`, and show how a stale webhook gets ignored.
- [ ] Walk 100 concurrent requests with one key down to the unique-index wait. Explain the lease-expiry bug and the fencing-token fix.
- [ ] Explain how READ COMMITTED re-evaluates a versioned UPDATE, and when you would use `FOR UPDATE` instead.
- [ ] Explain the outbox: why dual writes fail, what happens when Kafka is down, where duplicates come from, and how relays can reorder events.
- [ ] Derive Beta(s+1, f+1), connect it to Laplace smoothing, and explain the exploitation trap and discounted Thompson sampling.
- [ ] Explain the circuit breaker's states, and why a decline doesn't trip it.
- [ ] Name the four recon buckets and what gets automated. Explain the difference between open-item matching and date-based matching.
- [ ] List the 8 invariants and the bug jqwik found.
- [ ] Explain MDR, GST on MDR, zero-MDR UPI, PA escrow and the RBI TAT rules.
- [ ] Name every item in *Known limitations* and how you fixed it, or how you would.

---

## 5. Talking about it honestly in interviews

Interviewers will assume a project like this had AI help. What they want to find out is whether *you* understand it. Bluffing ends interviews. Honesty plus depth gets you through them.

- **Say it once, plainly.** For example: "I designed LedgerSwitch and built it with an AI coding assistant. I wrote the plan and the design decisions and tested everything, then spent two months making sure I could rebuild every part myself. The lease-expiry, outbox-ordering and net-settlement fixes are my own commits." Only say the last sentence once it is true.
- **Lead with judgement.** Talk about the decisions that matter:
  - Fail over only on definitive outcomes.
  - Let the database enforce the ledger.
  - Never auto-fix amount mismatches.

  Then talk about the bugs that testing found (jqwik's stuck auto-capture, and account codes that ignored currency) and the gaps you closed. An AI does not choose your invariants.
- **Expect to be tested.** You may be asked to write the idempotency insert, explain a trigger, or add partial capture. The rebuild exercises are training for exactly this. When you don't know something, say "I'd check, but I'd expect X because Y."
- **Keep the numbers honest.** Quote throughput together with its hardware and Docker caveats: 147 TPS is 147, not 150. Present the limitations as a plan, not something to hide.
- **Don't claim what isn't there.** There is no production traffic, there are no real PSPs, and there is no regulatory compliance. Say "simulated PSPs with failure knobs" and "modelled on the RBI PA rules".
