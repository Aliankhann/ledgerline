# Case study: Ledgerline

Status: **Draft by the BA agent for the owner to edit.** Every number below is copied from `docs/benchmarks.md` or
`docs/status.md` ("Quality gates (measured)"). Nothing is estimated. Synthetic data, simplified model, not tax advice. No claim is made that the output is correct for any real filing.

## 1. The problem

A broker's book value for a holding is not the same as the adjusted cost base (ACB) a Canadian taxpayer reports. CRA says the
cost in box 20 of a T5008 slip "may or may not reflect your adjusted cost base"
([CRA, T5008](https://www.canada.ca/en/revenue-agency/services/tax/individuals/topics/about-your-tax-return/tax-return/completing-a-tax-return/tax-slips/understand-your-tax-slips/t5-slips/t5008-statement-securities-transactions-slip-information-individuals.html);
see `docs/problem/evidence.md`, E-36 and E-37). Other tools may already compare the two numbers (see `docs/problem/evidence.md` for what was
found), so the comparison is not the point. The aim of Ledgerline is that every number can be **traced to ledger entries and
replayed to the same hash**, and the tests inject failures to check that this still holds. Evidence for who needs this is thin: `docs/problem/evidence.md` lists sources, but the owner has not yet done the
3 to 5 conversations (status.md, "Owner decisions pending"). No user quotes or traction numbers exist.

## 2. What was built

An event-sourced double-entry ledger (Postgres, append-only) with an outbox to Redpanda, an inbox consumer that builds ACB pools,
a replay-based reconciler, FX conversion, a superficial-loss rule, and a React dashboard. See `docs/architecture.md`.

Flagship demo: the synthetic holding `SYN-DEMO` has broker book value **$8,420.00** and ACB **$9,146.80**, a difference of
**+$726.80**, fully explained by three adjustments: FX $483.82 (the broker used one 2023 rate instead of each trade-date Bank of
Canada rate), superficial-loss add-back $214.46, and acquisition commission missing from book value $28.52
(483.82 + 214.46 + 28.52 = 726.80). `scripts/demo.sh` fails unless this comes back "fully explained".

## 3. Design decisions and what was rejected

All ADRs are **drafts**; the owner has not yet rewritten them in their own words (`docs/adr/`).

| Decision | Chosen | Rejected, and why |
| --- | --- | --- |
| Idempotency (ADR 0001) | Client key plus payload hash; same key with another payload is rejected | Key only (a changed payload slips through silently); content hash as key (cannot tell a duplicate upload from two real identical trades) |
| Money (ADR 0002) | Integer minor units, fixed-point shares, one rounding rule at reporting | Doubles (rounding drift breaks hash equality); per-step rounding (compounding error, order dependence) |
| Corrections (ADR 0003) | Reversal plus a new activity | In-place edit (destroys audit history, breaks replay); soft delete (still mutates rows) |
| Tax rules (ADR 0004) | Versioned, pluggable rule set | Hard-coding in the engine (replay output silently changes meaning) |
| Correction at the consumer (ADR 0007) | A correction is one unit, linked by an append-only `ledger.correction` table | Replacement id in the event (changes event shape); entry-id adjacency (ambiguous); transaction xmin (unreliable after freeze) |
| FX (ADR 0008) | Bank of Canada rate on the trade date, last earlier day on weekends and holidays, committed 2023 to 2025 file | Settlement-date or year-end rate (owner chose otherwise on 2026-11-25); live fetch (breaks replay determinism) |
| Stream processing (build plan) | Plain consumer with a transactional inbox | Flink (heavy for a 12-day window); named as the scale-up path |
| Reconciliation (build plan) | Full replay, then diff | Spot checks (miss drift that appears only in rare sequences) |

Bugs that shaped the design: B-029 and B-030 (corrections never reached ACB pools, and a correction could stall the consumer)
led to ADR 0007.

## 4. Measured numbers

Source: `docs/benchmarks.md`. Hardware: GitHub-hosted `ubuntu-latest` runner, AMD EPYC 9V45, 4 vCPU, 15 GiB RAM; Postgres 16 and
Redpanda in Docker on the same machine; seed 42. Targets were **not set before running** (C10 and B3 are owner decisions).

| Measurement | Run 1 (`293ff0e`) | Run 2, batched import (`61029d4`) |
| --- | --- | --- |
| CSV import, 20,000 rows | 593.4 rows/s | 2,391.7 rows/s (4.0x) |
| Burst, 8 concurrent writers | 550.8 activities/s | 778.2 activities/s |
| Burst write latency p50 / p95 / p99 | 13.30 / 20.59 / 31.85 ms | 9.75 / 13.64 / 19.14 ms |
| Single writer (`POST`) | 585.8 activities/s | 349.8 activities/s |
| Single-writer latency p50 / p95 / p99 | 1.55 / 2.53 / 4.28 ms | 2.59 / 6.12 / 7.62 ms |
| Full ACB replay, 60,200 events | 376,250 events/s | 396,053 events/s |
| `reconcile` (seeded book) | 3.19 s | 2.59 s |

Caveats stated in `docs/benchmarks.md`: one run each on shared hardware; the single-writer drop in run 2 was not a code change and
is treated as unrepeated noise; the bench `reconcile` exits 1 because the bench does not run the pool consumer, so only its
duration is meaningful (correctness of reconcile is covered in CI).

**Runs 3 and 4 (single-writer tuning, F-10): target missed, change reverted.** One attempt (write an entry and its lines in
one SQL statement) was tried for a 1,000 activities/s single-writer target. It broke the crash-between-statements test
(`L03ConcurrencyEdgeSpec`) and showed no gain, so it was reverted. Repeat runs on identical write-path code ranged from 162
to 586 activities/s single-writer, so shared-runner variance is 2 to 3x and the headline numbers above carry that caveat
(`docs/benchmarks.md`, runs 3 and 4).

Other measured values (`docs/status.md`, measured 2026-12-21):

- `./gradlew build`: 767 tests, 0 failures, 196 skipped (193 need Docker and run in CI; 3 are disabled on purpose and tied to
  owner inputs B-006/C15, A2, A3). CI was 5 of 5 jobs green on a3621b1 and 454b60c.
- Compose smoke job: `reconcile: pools=10 drift=0`, replay hash equal to live hash.
- **Mutation score (Pitest, report-only): `calc/` 857/974 = 88.0% after F-08 (80.4% before); `ledger/` 118/604 = 19.5%.** The low
  `ledger/` score is mostly "no coverage" (467 mutants), because Postgres-backed code is exercised only by Docker tests that Pitest
  skips. It is not evidence that the ledger is well tested at the mutation level, and it is not evidence that it is badly tested.
  The `ledger/` figure is from the first run and was not re-measured after F-08. The old overall 42% predates F-08.
- File size: the proposed 400-line limit is met after F-09 for `LedgerRepository.kt` (544 to 349 lines; verified in CI only for
  integration tests). Several test files are still over 400 and were left (status.md).

## 5. How the agents worked, and what the owner decided

Three Sonnet agents with fixed boundaries (`docs/agent-workflow.md`, `CLAUDE.md`), enforced by `scripts/check-test-ownership.sh`
in CI through an `Agent:` commit trailer:

- **BA** wrote stories, sourced evidence and hypotheses under `docs/` only. It never approved a story.
- **QE** wrote tests first and attacked each build (for example F-03 and F-04 attack rounds produced bugs B-040 to B-046; the
  Playwright smoke test found B-047). QE never touched production code.
- **Dev** wrote production code to the tests and never edited `tests/`.
- Limit: three QE to Dev rounds per story, then stop and write both positions in `docs/status.md`.

The owner decided: the FX rate rule (2026-11-25), the license (MIT), that stories are built provisionally while still Draft with
every open choice marked `OWNER-INPUT` (2026-11-19), and the provisional reversal rule C19 (replay skips reversed pairs).
Everything else is waiting on the owner: story approvals (all of L-01 to L-27 are still "awaiting owner"), rewriting the ADRs,
the tax-rule questions (rounding order, `SL-MULTI`, `SL-ADDBACK-TIMING`, CRA's 13-cent mutual-fund rounding, C33 transfers), and
the thresholds.

## 6. Honest limits

- **Synthetic data only.** No real broker data. Broker B is invented; the Wealthsimple adapter waits on a real header line (B1/B2).
- **Quality gates are PROPOSED, not set.** Mutation 70%, file size 400, performance 10% are placeholders until the owner confirms
  (C9, C10, B3). Performance was not enforced.
- **Tax logic is provisional.** Two worked-example tests are skipped (L-07 AC2, L-08 AC10) because no published example exists
  in our sources; no value was invented. The differential check against tsiemens/acb (L-15) disagrees on some rules and is not
  on this branch. Do not claim Ledgerline is more accurate than existing calculators.
- **Not evidenced:** that anyone wants this. No interviews, no users, no traction.
- **Open items** (status.md): the browser check is automated but the owner has not reviewed the dashboard by eye; B-006 is open;
  `AcbEngine` with no FX cache converts nothing; a few story-to-test gaps (L-10 to L-14) are listed with reasons.
- **Benchmarks** are single runs on a shared runner with no pre-set targets.

## 7. What I would build next

Not committed work: the Wealthsimple adapter once a real header exists, year carry-forward (L-21), a what-if checker (L-22), running
Pitest against the Docker tests so `ledger/` is measured fairly.
