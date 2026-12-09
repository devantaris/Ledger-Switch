# Design system: LedgerSwitch ops console ("Night ledger")

A dark-first operations console for the person paged at 2 a.m., with a light theme for daytime ops. The source of truth is the `:root` block in `ledgerswitch-app/src/main/resources/static/dashboard.html`.

How it was made, layering three skills:

| Skill | What it contributed |
|---|---|
| Anthropic's **frontend-design** | A committed aesthetic, characterful self-hosted type, atmosphere, and one orchestrated entrance |
| Emil Kowalski's **design engineering** (`emilkowalski/skills`) | Motion: custom easing, press feedback, interruptible transitions, nothing animated on keyboard actions, hover gated to fine pointers |
| Vercel's **Web Interface Guidelines** | The review pass: URL state, real links, `Intl` formatting, typography, a11y, dark-mode form controls |

Earlier passes also applied impeccable's Operate-mode rules and taste-skill's system rules.

## Signature

**The live balance proof** in the shell: `Dr ₹X = Cr ₹X`, followed by "n of 8 checks pass" and "checked … ago". One thin mint line sweeps across it each time the invariants are re-proven.

| State | Looks like | When |
| --- | --- | --- |
| ok | Mint, "Books balance" | Fresh data, balanced |
| bad | Coral field, ≠ | Any invariant fails |
| stale | Neutral, clock icon, "Last proven balanced hh:mm:ss" | Data older than 3 polls, or the server is unreachable |

## Tokens (dark / light)

| Token | Dark | Light | Use |
| --- | --- | --- | --- |
| `--ground` | #0a0f0d | #f3f5f1 | Page. A 28px ledger grid at 3–5% alpha, plus one soft glow at top left |
| `--panel` / `--panel-2` / `--raised` | #101715 / #141d1a / #18231f | #fff / #f3f7f4 / #fff | Panels, headers and hover rows, overlays |
| `--line` / `--line-strong` | #1f2b26 / #2d3c35 | #dde5df / #c3d0c7 | Hairlines / control borders |
| `--ink` / `--ink-2` / `--ink-3` | #e9f0eb / #a9b8af / #8b9b92 | #0f1713 / #3f4d45 / #56655c | Text (all ≥ 4.5:1 on panel) |
| `--signal` | #5ee6ad | #0b7a51 | Balanced, primary action, selected tab, focus |
| `--good` `--warn` `--crit` `--info` | #66d995 #f3bb57 #ff8a7a #8fb8ff | #13783a #845500 #b9282e #2659a2 | Status text, each with a translucent `-bg` |
| `--s1`–`--s4` | #338ced #e76624 #00a888 #d28e05 | #257de0 #f47230 #00b894 #f2a600 | PSP identity, fixed: PSP_A = s1, PSP_B = s2, PSP_C = s3 (passed the dataviz validator) |

- **Type:** Schibsted Grotesk (variable, 400–900, self-hosted, with a latin-ext subset for ₹) carries all UI text. JetBrains Mono is used only for IDs, references and codes. Scale: 12 / 13 / 14 / 17 / 24 / 30.
  - Tabular figures apply only where numbers align (tables, facts, the proof, amounts, chart labels). Schibsted's `tnum` also widens commas and full stops, so prose never gets it.
- **Radius:** 6px boxes and controls, 4px small marks, pills for badges and chips.
- **Easing:** `--ease-out` cubic-bezier(.23, 1, .32, 1) for UI; `--ease-in-out` (.77, 0, .175, 1) for on-screen movement such as the tab indicator; `--ease-drawer` (.32, .72, 0, 1) for the sheet.

## Motion and interaction rules

- Press feedback on every pressable: `scale(.97)` over 160ms.
- Hover styles exist only under `(hover: hover) and (pointer: fine)`.
- Entrance: panels rise once on first load, staggered 0–210ms. They start visible, so content never waits on an animation. Refreshes never animate.
- Tab indicator: one element moved with `transform`, 260ms. It jumps without animating when the change came from the keyboard.
- Live activity: only new rows enter (via `@starting-style`). Rows that have already entered never animate again, and the list holds still under the pointer.
- Payment sheet: a non-modal drawer, 320ms in and 200ms out. Its URL carries `pay=<id>`. j/k step through the list, Esc closes, and focus returns to where you were. On phones the page behind it is inert.
- Command palette (Ctrl/⌘ K): opened from the keyboard, so it appears instantly. Navigation, filters, PSP focus, actions, and pasting a payment ID.
- Routing reset is **hold to confirm** (1.5s, by pointer or Space/Enter). The fill is visual; a timer decides. Release snaps back in 200ms.
- Copy buttons morph to a check with a 2px blur crossfade.
- Clicking a PSP in the chart legend focuses it: other series dim, its health row highlights, and the URL gains `focus=`.
- `prefers-reduced-motion` keeps only opacity and colour transitions.

## Content rules

- Amounts are converted from minor units with `Intl.NumberFormat('en-IN', { style: 'currency' })`.
- Times are relative, with an absolute title. Every on-screen time is a `<time>` that a 1-second ticker keeps current.
- IDs show their last 8 characters, with a copy button and the full ID on hover. They carry `translate="no"`.
- Status is shown as icon + label. Headings and buttons use Title Case. Use “curly quotes” and “…”.
- Data that may be stale says so: a banner, an "as of" time, and the proof's stale state.
