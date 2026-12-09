# Product

LedgerSwitch is a payment switch with a double-entry ledger. It routes merchant payments across PSPs, treats ambiguous PSP outcomes as UNKNOWN instead of failing over, records every paisa in an append-only ledger, and reconciles against PSP settlement files.

## Surfaces

| Surface | Mode | Who | Where |
| --- | --- | --- | --- |
| Ops console (`ledgerswitch-app/src/main/resources/static/dashboard.html`) | Operate | On-call payments engineer; payments-ops analyst | Laptop at night when paged; desk monitor by day; phone when away |
| Merchant API (`/v1/payments`) | API | Merchant integrators | Server to server |
| Grafana dashboard (`observability/grafana`) | Operate | Engineers during load tests and incidents | Desk monitor |

## Jobs the ops console must do, in priority order

1. Show whether the books are safe: debits equal credits and every invariant passes, live.
2. Show which PSP is degraded and when traffic moved off it.
3. List payments and refunds whose outcome is unknown: how long they have waited and whether the poller is on them.
4. Open one payment: its PSP attempts, its ledger journals and its refunds.
5. Work reconciliation breaks: missing from the file, missing in the ledger, amount mismatches.

## Constraints

- Plain HTML, CSS and JS served by Spring Boot. No build step, no external CDN.
- Amounts arrive in minor units and are shown in the currency's major unit (paise → rupees).
- Times are shown in the browser's zone. Settlement dates are UTC days.
- Light and dark themes (follows the system, with a manual switch). Must work at phone width.
- Destructive or traffic-changing actions are confirmed and state their consequence.

## Brand commitments

- No marketing voice in the console. Plain, specific copy: name the thing, the number and the consequence.
- Money is never shown without its currency, and a status is never shown by colour alone.
