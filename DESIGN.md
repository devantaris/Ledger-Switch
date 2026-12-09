# Design system: LedgerSwitch ops console

The console borrows from the accountant's green columnar ledger pad. It takes four things from it: type, palette, density and one signature move. Layout, navigation and controls stay standard web patterns. The source of truth is the `:root` block in `ledgerswitch-app/src/main/resources/static/dashboard.html`.

Direction: Operate mode, code-led. It was built with impeccable's guidance and taste-skill's system rules. impeccable's concept roll did not run (its launcher was not executed), so the direction is unrolled and hand-chosen.

## Signature move

The **live balance proof** in the shell: `Debits ₹X = Credits ₹X`, then "n of 8 checks pass", the journal count, and "checked … ago".

| State | Looks like | When |
| --- | --- | --- |
| ok | Mint check icon, "Books balance" | Fresh data, balanced |
| bad | Red field, ≠, "Books do not balance" | Any invariant fails |
| stale | Neutral, clock icon, "Last proven balanced hh:mm:ss" | Data older than 3 polls, or the server is unreachable |

The proof must never claim more than the data supports.

## Tokens

| Token | Light | Dark | Use |
| --- | --- | --- | --- |
| `--ground` | #edf2ee | #0d1411 | Page |
| `--panel` | #ffffff | #141c18 | Panels, sheet |
| `--panel-2` | #eef4f0 | #17231d | Table headers, group rows, hover |
| `--line` / `--line-strong` | #d9e3dc / #bfcdc4 | #24302a / #33433b | Hairlines / control borders |
| `--ink` / `--ink-2` / `--ink-3` | #14201a / #43534b / #56665e | #e4ebe7 / #aebcb4 / #95a49b | Text, secondary, tertiary (all at least 4.5:1 on panel) |
| `--shell` | #123d30 | #0b241b | Header field (bottle green) |
| `--accent` | #1a6b50 | #4cc59a | Primary action, selected tab, focus |
| `--good` `--warn` `--crit` `--info` | #17803a #855600 #bd2a30 #285ca3 | #62d18c #f1b74e #ff8080 #8cb6f8 | Status text, each with a `-bg` tint |
| `--s1` `--s2` `--s3` `--s4` | #257de0 #f47230 #00b894 #f2a600 | #338ced #e76624 #00a888 #d28e05 | PSP identity, fixed: PSP_A=s1, PSP_B=s2, PSP_C=s3 |

The series palette passed the dataviz validator: adjacent CVD ΔE 12.6 light and 12.8 dark, normal-vision ΔE above 27. Light-mode orange and aqua sit under 3:1 against white, so every chart carries direct labels and a table view.

- **Type:** the system UI sans throughout, with tabular numerals. Mono is only for IDs, references and error codes. Scale: `--t-s` 12, `--t-m` 14 (body), `--t-l` 16 (panel titles, key facts), `--t-xl` 22 (the amount in the payment sheet). Nothing else.
- **Radius:** `--r` 4px on every box, control, chip, badge and dialog. Status dots are circles.
- **Elevation:** flat hairline panels. Shadow only on overlays (sheet, dialog, toast, tooltip).
- **Motion:** 120–200 ms ease-out on state changes only (hover, press, sheet entry, toast). No load choreography. `prefers-reduced-motion` removes all of it.

## Components

- **Shell:** wordmark, env badge, balance proof, live status ("Live · updated n s ago", "Stale", "Not reachable · retrying"), Pause, Theme. Sticky on desktop. On phones only the tabs stick.
- **Tabs:** Overview, Payments, Ledger and Reconciliation (shortened to "Recon" on phones), each with a count where something needs attention.
- **Window strip:** a single row of plain facts (label above value). No hero-metric tiles.
- **Tables:** 32px rows, numbers right-aligned. The ID cell is a link that opens the payment sheet. Below 720px every list table becomes two-line rows: the identity line first, then labelled facts. On screens 1100px and wider, long lists pin their header under the tabs.
- **Money in the ledger:** separate Debit and Credit columns with a hairline between them. Totals get a single rule above and a double rule below.
- **Status:** always icon plus label in a tinted badge (Captured, Outcome unknown, Failed, Closed/Half-open/Open, and so on).
- **Payment sheet:** a non-modal side sheet over the current view. The URL carries `pay=<id>`. Prev/next (j/k) steps through the current list, and Esc or Close returns to the list and to the row. The sheet refetches live.
- **Confirmations:** a modal dialog only for actions that change routing or wipe state, and its copy states the consequence.
- **Chart:** stacked bars of attempts per PSP per bucket, 2px gaps between segments, a rounded top end, an onset marker where the leading PSP changed, direct labels for the last bucket, a legend with the window share, a hover tooltip and a table view.

## Rules

- Amounts: minor units divided by the currency's exponent and formatted with `Intl.NumberFormat('en-IN', { style: 'currency' })`.
- Times: relative with an absolute title in the browser's zone. Every time on screen is a `<time>` the 1-second ticker keeps current.
- IDs: last 8 characters (UUIDv7 prefixes are timestamps and look identical), with the full ID on hover and a copy button.
- Data that may be stale must say so: banner, "as of" time, and the proof's stale state. Never dim content to signal staleness.
- Do not use eyebrow labels, gradient text, glass, one-sided accent bars, emoji or Unicode glyphs as icons, or violet.
