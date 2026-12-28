# Ledgerline

An event-sourced double-entry ledger with a streaming Canadian adjusted-cost-base (ACB) engine, built on synthetic data.

> **Status:** stories L-01 to L-14, L-16 to L-20 and L-23 to L-27 are built; L-15 (differential check against
> [tsiemens/acb](https://github.com/tsiemens/acb)) is on branch `l-15` pending rule decisions. Tax values and some
> design choices are still provisional ([`docs/tax-model.md`](docs/tax-model.md), [`docs/status.md`](docs/status.md)).

## Quickstart

Requires Docker, JDK 21 and Node 22.

```bash
docker compose up -d --build --wait   # postgres, redpanda, app; runs Flyway migrations
curl localhost:8080/health            # health check
./gradlew build                       # compile, ktlint, spec and property tests
```

On start the app loads a seeded synthetic year (`SEED_YEAR`, default 42). `scripts/demo.sh` posts a few activities and
shows the ACB-vs-book view; `scripts/verify.sh` runs the reconcile command twice (replay vs live pools) and fails unless both
summaries match and drift is 0; `make reconcile` runs it once. `./gradlew :tests:test -PincludeIntegration` runs the Docker-backed tests, `make mutation`
the Pitest report. `make help` lists the shortcuts.

## Demo (5 minutes)

All data is synthetic. Start everything with `bash scripts/demo.sh`: it brings the stack up, posts a few activities,
then uploads [`docs/demo/sample-trades.csv`](docs/demo/sample-trades.csv) through the preview, confirms it, and previews
it again to show that a re-upload adds nothing. Then run `cd ui && npm ci && npm run dev` and use taxpayer `TP-0098`.

1. **Upload** (`#upload`): pick the sample file. The preview shows new rows, the rejected bad-date row, and the data
   gap the transfer would cause, before anything is saved. Confirm. Pick it again: every row is a duplicate.
2. **Your year** (`#your-year`, 2025): the XYZ sale shows proceeds $6,500, outlays $60, ACB $4,000, gain $2,440
   (the shape of CRA's worked example); the June loss is denied as a superficial loss because of the June 20 buy.
   Download the CSV.
3. **Holdings** (`#holdings`): book value vs ACB per holding; click a row for the timeline (running shares and ACB per
   trade). Reasons link to their trades, and "fully explained" appears only when the reasons add up to the cent.
   `SYN-DEMO` (USD) is the flagship case: broker book value $8,420.00, ACB $9,146.80, difference +$726.80, explained by
   three adjustments: historical FX correction $483.82 (broker used one 2023 rate instead of each trade-date Bank of
   Canada rate), superficial-loss add-back $214.46 and acquisition commissions missing from book value $28.52.
   `scripts/demo.sh` fails unless this holding comes back fully explained. Figures are synthetic.
4. **Data checks** (`#data-checks`): the transfer with no cost and the rejected row, each with what to do.
5. **Proof**: `make reconcile` replays every activity and diffs against the live pools (drift 0).

**Provisional:** every `OWNER-INPUT` choice is listed in `docs/status.md`. USD amounts convert at the Bank of Canada
rate for each trade date (2023–2025 rates ship with the app; ADR 0008 draft). Not tax advice.

## What it proves

Only claims backed by an existing test are listed. Tests tagged `Integration` need Docker.

| Claim | Backing test |
| --- | --- |
| Replaying history reproduces the live pools with identical hashes (invariant 5) | [`L10ReconciliationPropertyTest`](tests/property/kotlin/dev/ledgerline/property/L10ReconciliationPropertyTest.kt), [`L10ReconciliationSpec`](tests/spec/kotlin/dev/ledgerline/spec/L10ReconciliationSpec.kt) |
| Duplicate submits change nothing; a changed payload under the same key is rejected | [`L02IngestionSpec`](tests/spec/kotlin/dev/ledgerline/spec/L02IngestionSpec.kt), [`IdempotencyInvariantPropertyTest`](tests/property/kotlin/dev/ledgerline/property/IdempotencyInvariantPropertyTest.kt) |
| A consumer crash mid-stream is recovered with zero drift against a replay (Integration) | [`L12CrashRecoverySpec`](tests/spec/kotlin/dev/ledgerline/spec/L12CrashRecoverySpec.kt), [`L12InboxPropertyTest`](tests/property/kotlin/dev/ledgerline/property/L12InboxPropertyTest.kt) |
| A back-dated correction gives the same pool as a clean replay | [`L09RecomputeSpec`](tests/spec/kotlin/dev/ledgerline/spec/L09RecomputeSpec.kt), [`L09RecomputePropertyTest`](tests/property/kotlin/dev/ledgerline/property/L09RecomputePropertyTest.kt) |
| A full seeded year posted through the ledger and consumer reconciles with zero drift (Integration) | [`SeedLoaderSpec`](tests/spec/kotlin/dev/ledgerline/spec/SeedLoaderSpec.kt), [`L10ReconcileCommandSpec`](tests/spec/kotlin/dev/ledgerline/spec/L10ReconcileCommandSpec.kt) |
| ACB reproduces the figures in published CRA worked examples, as a simplified model (identical properties, gain, mutual fund, return of capital, partial superficial loss) | [`CraFixtureSpec`](tests/spec/kotlin/dev/ledgerline/spec/CraFixtureSpec.kt), fixtures in [`tests/fixtures/cra/`](tests/fixtures/cra/) |
| Every holding is listed against broker book value, with reasons for each difference and warnings for missing history | [`L11FollowUpSpec`](tests/spec/kotlin/dev/ledgerline/spec/L11FollowUpSpec.kt), [`L16MissingDataSpec`](tests/spec/kotlin/dev/ledgerline/spec/L16MissingDataSpec.kt) |
| Applying an activity then its reversal restores prior balances | [`ReversalSymmetryPropertyTest`](tests/property/kotlin/dev/ledgerline/property/ReversalSymmetryPropertyTest.kt), [`L04ReversalSpec`](tests/spec/kotlin/dev/ledgerline/spec/L04ReversalSpec.kt) |

Why compare with book value: CRA notes that the cost in box 20 of a T5008 slip "may or may not reflect your adjusted cost
base (ACB)" ([CRA, T5008](https://www.canada.ca/en/revenue-agency/services/tax/individuals/topics/about-your-tax-return/tax-return/completing-a-tax-return/tax-slips/understand-your-tax-slips/t5-slips/t5008-statement-securities-transactions-slip-information-individuals.html);
see [`docs/problem/evidence.md`](docs/problem/evidence.md) E-36, E-37).

Measured: throughput and burst latency (see Benchmark results); targets are not set yet (C10). Mutation score is
report-only (calc/ 88.0%, ledger/ 19.5%, overall 42% at the last CI run; threshold not set).

## Modules

| Module | Role |
| --- | --- |
| `core/` | Domain-neutral types: integer money, ids, plugin contract. No I/O. |
| `plugins/` | Domain plugins (a cash-balance plugin, L-14). |
| `ledger/` | Posting, idempotency, reversals, outbox; owns the Flyway migrations. |
| `calc/` | ACB pools, superficial loss, FX, inbox consumer, reconciler, book-value comparison. |
| `ingest/` | CSV parser and seeded synthetic generator. |
| `app/` | Ktor service that wires the modules. |
| `bench/` | Burst load generator and report scripts. |
| `tests/` | QE-owned spec, property and chaos tests. |
| `ui/` | React explorer. |

Data flow and schemas: [`docs/architecture.md`](docs/architecture.md).

## Benchmark results

Measured on a GitHub Actions runner (AMD EPYC 9V45, 4 vCPU, 15 GiB, Postgres 16 in Docker on the same machine), seed
42; full tables, commits and run links in [`docs/benchmarks.md`](docs/benchmarks.md). Reproduce by pushing to `l-bench*`.

| Measurement | Result |
| --- | --- |
| Full ACB replay of the ledger (60,200 events) | **396,053 events/s** |
| CSV import end to end (20,000 rows, batched) | **2,392 rows/s** (4.0x the unbatched first run) |
| 8 concurrent writers | 778 activities/s, p99 19.1 ms |
| Reconcile (replay + diff against live pools) | 2.6 s |

These are the best of four runs. Repeat runs on shared runners varied by 2 to 3x (for example 8-writer burst 328 to 778
activities/s, replay 187k to 396k events/s), so read them as order of magnitude. Runs 3 and 4 and the missed
single-writer target are in [`docs/benchmarks.md`](docs/benchmarks.md).

## Decisions

ADRs live in [`docs/adr/`](docs/adr/): idempotency key plus payload hash (0001), integer money and fixed-point shares
(0002), corrections by reversal (0003), pluggable rule set (0004), chart of accounts and append-only store (0005),
calc reads ledger activity on reversal (0006), a correction is one unit for the consumer (0007), FX at the Bank of
Canada trade-date rate (0008), browser tests in CI (0009). These ADRs are drafts awaiting the owner.

## Limits and disclaimers

- Synthetic data only; no broker APIs, scraping or real credentials.
- Simplified tax model with provisional values. This is not tax or financial advice.
- No affiliation with any company or product mentioned.

## Credits

Design inspired by public engineering writing on ledgers and event sourcing, including
[Wealthsimple engineering](https://engineering.wealthsimple.com) (inspiration only; no affiliation). Worked-example sources are cited in
[`docs/tax-model.md`](docs/tax-model.md).
