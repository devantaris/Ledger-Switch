# LedgerSwitch

A payment switch with a double-entry ledger: accepts merchant payment requests, routes each to the best of several (simulated) PSPs, handles timeouts / duplicates / failures safely, and records every paisa in an append-only double-entry ledger that is reconciled nightly against PSP settlement files.

> Work in progress — see [docs/BUILD_PLAN.md](docs/BUILD_PLAN.md) for the full plan.
