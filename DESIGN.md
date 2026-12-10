# Design system: LedgerSwitch site and ops console

Two surfaces, one look:

- **The project site** at `/` (`static/index.html`). It was built with **taste-skill 2.5** (Leonxlnx), on the kit in `static/assets/`.
- **The ops console** at `/dashboard.html`. It takes the site's palette, type and corners. Its layout and interactions are unchanged from the previous pass (see "Console" below).

## How the site was made

taste-skill does not let you pick the look by taste: its dealers choose it, and a checker and a finish gate then hold the page to its rules. For this page the dealers chose:

| Part | Dealt |
|---|---|
| Kind | software (fintech) |
| Hero | `split`: words left, the console overview in a window right, on the page's one effect |
| Palette | `warm-black-gold`: ground `#0c0a08`, surface `#181512`, ink `#ffffff`, muted `#8f8a84`, accent and action `#c9a45a` |
| Type | `plex`: IBM Plex Sans (display weight 500, tracking −2.5% to −3.5%) + IBM Plex Mono |
| Radius | `sharp` (4 / 6 / 8) |
| Nav, close, footer | `nav-centre`, `close-type`, `footer-dark` |
| Rhythm | `dark-band`: one inverse (white) section, `#stack` |
| Buttons, mark | `pill`, `initial` ("L") |
| Effect | `grain-gradient`, live in the hero frame, with a pause button |
| Card grounds | `painterly-landscape`, held still, one seed per panel |
| Moments | `counter-rolls` on the measured figures (`#proof`), `marquee-row` on the tools (`#stack`) |

The page has nine screens at 1440×900, and every section is exactly one or two screens tall:

| Section | Screens | What it shows |
|---|---|---|
| Hero | 1 | The console overview window |
| Console | 1 | The app frame: the payment list beside one open payment, its attempts and its journals |
| Safety | 2 | Four cards, each with live UI: the router's ranking, failover notices, the test run, the eight invariants |
| Proof | 1 | Rolling figures and the failure scenarios with the tests that prove them |
| Recon | 1 | The reconciliation run |
| Stack | 1 | A hub diagram with the tools' real icons, and the marquee |
| FAQ | 1 | Questions, with a quick-start panel |
| Close and footer | 1 | The close and the footer |

**Copy rules.**
- Every figure comes from the README: 62 tests, 147 payments/s at 0% errors, ~48,000 payments with balanced books, 100 identical requests → 1 charge, and the failover and recon runs.
- Headings name the product or a part of it.
- Buttons are a verb plus an object. "Open the ops console" is the one main action, worded the same in the nav, the hero, the close and the phone bar.

**Checks.** The pages are checked with the skill's scripts:
- `copy-lint`: 0 FAIL. One WARN is kept on purpose, the figures strip, because every figure comes from the README.
- `consistency` at 1440 and 390, and the walk at 320.
- The layout check at 1440, 1024, 820, 768 and 390.
- `perf`.
- `gate.mjs`, which returned **GATE: PASS** with four waivers, each for a part the kit itself draws. They are recorded with reasons in `.taste-skill/waivers.json`:
  - the app frame's bottom fade over its tenth row;
  - the marquee moment's moving track, its track running off the right edge, and that track's clone (three waivers).

**Project rule kept.** There is no CDN at runtime. IBM Plex is self-hosted (`static/fonts/plex.css`, with latin and latin-ext subsets, so ₹ renders), and the icons are local SVGs in `static/assets/icons`.

**Rerunning the kit.** Its scripts need a copy of the skill outside `~/.claude`, because `~/.claude/package.json` declares CommonJS and breaks the kit's ES modules.

## Console

The console keeps its "Night ledger" structure and every interaction:
- the live balance proof and its sweep on re-verification;
- the Ctrl/⌘ K palette, the live activity feed and the sliding tab indicator;
- PSP focus from the chart legend, and hold-to-confirm reset;
- the payment sheet with its j/k stepping, and URL state;
- the phone layout.

What changed is the skin:

| Token | Dark | Light |
| --- | --- | --- |
| `--ground` / `--panel` / `--panel-2` / `--raised` | #0c0a08 / #12100d / #181512 / #1e1a16 | #f6f4ef / #fff / #f5f2eb / #fff |
| `--line` / `--line-strong` | #29241e / #3b342c | #e5dfd4 / #cfc6b6 |
| `--ink` / `--ink-2` / `--ink-3` | #f5f2ec / #bdb5aa / #958e85 | #0c0a08 / #4a443c / #625b52 |
| `--signal` (brand, primary action, selected tab, focus) | #c9a45a | #8a6a1f |
| `--good` `--warn` `--crit` `--info` | unchanged | unchanged |
| `--s1`–`--s4` (PSP identity) | unchanged | unchanged |

- **Type:** IBM Plex Sans for the UI and IBM Plex Mono for IDs. Tabular figures only where numbers align.
- **Radius:** 4px for boxes and controls, 3px for small marks.
- **Status colour:** "Books balance" now reads in the status green (`--good`). Gold is the brand and the action, never a status, so it cannot be mistaken for amber "unknown".
- **Motion:** unchanged. Custom ease-out, press at .97, nothing animated on keyboard actions, and hover only for fine pointers.
