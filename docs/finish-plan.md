# Finish plan: Ledgerline v1 release candidate (the overall task)

**Overall task ID:** L-FINISH · **Branch:** `l-finish` (from `origin/main`) · **Opened:** 2026-12-06 (state reviewed against
`main` 9840775 on 2026-12-05) · **Owner rule (2026-12-05):** the work items below land on `l-finish` one at a time and
`l-finish` is merged to `main` **once**, at F-12, after the owner says OK. This file wins over the older rule "push to
`main` after each change" for as long as this task is open. Every agent reads this file at the start of every turn
(CLAUDE.md points here).

## 1. How agents use this file

1. `git fetch origin`, work in a worktree on `l-finish`, and read this file and `docs/status.md`. The live copy of this
   file is the one on `l-finish`; the copy on `main` is only the seed.
2. Take the **first item whose Status is Todo and whose dependencies are Done**. One item at a time. Set it to In progress
   in the table below. Skip items in sections 5 and 6 (owner or blocked) and never do them for the owner.
3. Follow `docs/agent-workflow.md` and `docs/agent-routing.md` (2026-11-25 usage rules): Sonnet for every role; QE writes
   tests first; Dev never edits `tests/`; QE never edits production code; BA only writes `docs/`; at most three rounds per
   item (opus only in round 3 of tax logic). One pass per item, reports of at most 10 lines, no CI polling: look at CI once,
   before marking an item Done.
4. Small commits, each with an `Agent: ba|dev|qe|owner` trailer in the same block as the co-author lines. Run
   `scripts/check-test-ownership.sh origin/main HEAD` before every push. Push to `l-finish` only (the CI triggers on `l-*`).
5. An item is **Done** only when its "Done when" line is met and the evidence (commit, CI run id, test counts) is written in
   the table. Then add one line to `docs/status.md`.
6. If an item needs a decision that is not in this file, write the question under "Blocked questions" (section 7), set the
   item to Blocked and move to the next one. Do not guess.
7. Never: approve stories or ADRs, change a tax rule to make a test pass, report a result you did not observe, invent a
   benchmark number (numbers come only from the bench workflow artifact), commit real broker data, or push to `main`
   (only F-12, after the owner approves).

## 2. Definition of done for the overall task

- F-01 to F-08 and F-12 are Done; each SHOULD item (F-09 to F-11) is Done or deferred in writing in section 7.
- CI is green on the `l-finish` head (all five jobs) and the bench workflow has run on it.
- Every gate in the CLAUDE.md table has a **measured** value in the "Quality gates" table in `docs/status.md`.
- Docs are in sync: `scripts/check-docs-sync.sh` (F-02) passes; the owner review package in `docs/status.md` is current.
- The owner has reviewed and said OK; then `l-finish` is fast-forwarded to `main`.

## 3. State snapshot (2026-12-05, `main` 9840775)

- **Built and on `main`:** L-01 to L-14, L-16 to L-20, L-23, L-25 to L-27 (FX at the Bank of Canada trade-date rate, commission
  reason, split of a difference across FX, superficial loss and commission, multi-broker import with a synthetic Broker B,
  upload preview, four-tab dashboard, tax-year report). `SYN-DEMO` reproduces the owner's mockup: book $8,420.00, ACB
  $9,146.80, difference +$726.80, "fully explained by 3 adjustments". 650+ tests; 39 bug files, 38 fixed (B-006 open, owner C15).
- **Measured (4 vCPU GitHub runner, `docs/benchmarks.md`):** full ACB replay 396,053 events/s; batched CSV import 2,392 rows/s
  (4.0 times run 1); 8 writers 778 activities/s, p99 19.1 ms; single-writer ingest 350 to 586 activities/s, p99 4.3 to 7.6 ms.
- **CI on `main`:** five of six jobs green. Role check is red only because the owner's commit "Add MIT license" (9840775) has no
  `Agent:` trailer. A branch from `origin/main` does not re-check it. The owner may amend it or leave it.
- **Stale docs:** `docs/status.md` has no rows for L-19, L-25, L-26, L-27, still has a duplicate Draft L-17 row, says FX is
  unwired (B-036) and lists ADRs 0001 to 0007 (0008 exists). `docs/owner-inputs.md` has no entry for L-16 to L-27 although the
  code has 17 `OWNER-INPUT: L-xx` tags (L-16: 1, L-18: 4, L-20: 3, L-23: 4, L-25: 3, L-26: 2). `docs/architecture.md` and
  `docs/glossary.md` do not mention FX, adapters, batching or the dashboard.
- **No QE attack or verify round yet:** L-19, L-23 (no browser review), L-25, L-26, L-27.
- **Gates:** mutation score 42% (report-only; 70% proposed); `ledger/.../LedgerRepository.kt` is 522 lines (400 proposed);
  three skipped tests (`L03ArithmeticOrderingEdgeSpec` edge case, `L07SuperficialLossSpec` AC2, `L08FxSpec` AC10); the
  build-plan demo uses a Grafana lag panel that does not exist.
- **Known small items:** L-20 `pg_advisory_unlock` result is not checked; CSV neutralisation misses a leading tab or CR; the
  summary bar does not refresh after an import; `AcbEngine` with `fx == null` converts nothing and rejects nothing (L-25
  open question); preview does not predict `EVENT_TOO_LARGE`; L-02's story text names `IDEMPOTENCY_KEY_REUSED`, the code
  uses `IDEMPOTENCY_KEY_MISMATCH`.

## 4. Work items (table to update; details in 4.1)

| ID | Tier | Item | Depends on | Status | Evidence |
| --- | --- | --- | --- | --- | --- |
| F-01 | MUST | Docs sync | none | Done | a7d7996; CI green on f21eed7; owner-inputs section E (E1 to E19), status rows, architecture, glossary, indexes |
| F-02 | MUST | Docs-sync check script and CI step | F-01 | Done | f21eed7; failed on 2 seeded mismatches, green on the real tree; caught E18/E19 on its first CI use |
| F-03 | MUST | QE attack on tax logic (L-25, L-26, L-27) | none | Done | 11 attack tests; B-040 to B-043 fixed and QE-verified (B-040 order is a provisional owner decision); CI 5/5 on 454b60c (run 47699363312) |
| F-04 | MUST | QE attack on ingestion (L-19, L-20, batched import) | none | Done | 10 tests (3 Docker tests pass in CI: chunks equal row-by-row, concurrent confirms, lock release); B-044 to B-046 fixed; CI 5/5 on 454b60c (run 47699363312) |
| F-05 | MUST | Browser smoke test in CI, screenshots, summary-bar refresh | none | Done | 7/7 Playwright tests pass on the real stack; found and fixed B-047; ui-screenshots artifact uploaded (the sandbox cannot download it: host blocked; see section 7); CI 5/5 on 454b60c (run 47699363312); ADR 0009 draft |
| F-06 | MUST | Hardening bundle | F-03, F-04 | Done | (a) unlock failure aborts the connection, (b) CSV tab/CR, (c) preview EVENT_TOO_LARGE, (d) fx==null documented, (e) L-02 wording; 12 tests; CI 5/5 on 454b60c (run 47699363312) |
| F-07 | MUST | Quality-gate sweep | F-03 to F-06 | Done | `docs/status.md` "Quality gates (measured)": `./gradlew build` green (767 tests, 196 skipped, 0 failed), `npm run typecheck` 0, role check and docs-sync pass, CI 5/5 on a3621b1; story-to-test map checked, gaps listed (L-10 AC8, L-11 AC1 to AC5, L-12 AC9, L-13 AC4/5/7/8/9, L-14 AC7, L-15 on branch `l-15`); 3 skips tied to B-006/C15, A2, A3. Open: 9 `.kt` files over 400 lines (F-09 for `LedgerRepository.kt`), `ledger/` mutation 19.5%, performance not re-measured (F-10) |
| F-08 | MUST | Mutation-score lift on `calc/` | F-03 | Done (calc) | Pitest on `calc.*`: 783/974 (80.4%) -> 857/974 (88.0%); 77 new tests in `F08MutationKillSpec*.kt`; ~22 survivors equivalent; `PoolConsumer` (81 uncovered) needs Docker in Pitest or a pure-logic extraction (owner decision). `ledger/` side not done; gate stays report-only (C9). |
| F-09 | SHOULD | Split `LedgerRepository.kt` under 400 lines | F-04 | Done | 544 -> 349 lines (new `EntryStore.kt` 215), commit 68b7034; build + spec + property pass locally; Integration tests verified by CI. |
| F-10 | SHOULD | Single-writer throughput tuning, bench run 3 | F-09 | Done (target missed) | One change (single-statement entry+lines insert) tried: failed `L03ConcurrencyEdgeSpec` in CI (2b8c7f3), no measurable gain, reverted (f2dbc58, CI 5/5). Runs 3 and 4 recorded in `docs/benchmarks.md`; 4 runs span 162 to 586 single-writer/s (runner variance). Further tuning (group commit, relaxed fsync) would weaken durability: owner decision. |
| F-11 | SHOULD | Case study, launch drafts, README screenshots, demo script | F-05, F-10 | Done (screenshots deferred) | `docs/case-study.md`, `docs/launch/x-thread.md`, `docs/launch/linkedin.md`, `docs/demo/script-3min.md`; numbers from `docs/benchmarks.md`/`docs/status.md`. README screenshots deferred: the `ui-screenshots` artifact cannot be downloaded here (section 7). |
| F-12 | MUST | Release gate and the one merge to `main` | all MUST | Ready, awaiting owner OK | Local gates pass (build, UI typecheck/build, docs-sync, role check); `main` (d40984b) is an ancestor of `l-finish`; CI on head ee98204: 5/5 green (build, role check, UI, compose smoke, integration and chaos). `main` is untouched until the owner says OK. |

### 4.1 Details

**F-01 Docs sync** (BA or orchestrator, inline; Sonnet low). Files: `docs/status.md`, `docs/owner-inputs.md`, `docs/README.md`,
`docs/stories/README.md`, `docs/architecture.md`, `docs/glossary.md`, each story's status line.
Do: add story rows for L-19, L-25, L-26, L-27 and fix L-23; delete the duplicate Draft L-17 row; replace the "FX unwired
(B-036)" text with what L-25 did; say ADRs 0001 to 0008 and mark the license done (MIT, commit 9840775); add a section
"L-16 to L-27" to `owner-inputs.md` with one entry per `OWNER-INPUT` tag in code (tag, file, what it decides, proposed default);
add architecture paragraphs for FX (`ProductionFx`, Bank of Canada file 2023 to 2025), broker adapters (`BrokerFormats`),
batched import and the dashboard; add glossary terms (superficial loss, FX-HISTORICAL, replay hash, book value, idempotency key)
where missing. Done when: every file in `docs/stories/` has exactly one row, every code tag is in `owner-inputs.md`, and F-02
passes.

**F-02 Docs-sync check** (Dev, Sonnet low). Files: `scripts/check-docs-sync.sh`, `.github/workflows/ci.yml` (add to the role-check
job). Check 1: every `OWNER-INPUT: <id>` found in `*.kt` and `*.tsx` appears in `docs/owner-inputs.md`. Check 2: every
`docs/stories/L-*.md` has a row in the `docs/status.md` story table. Exit 1 and name the missing item. Done when: green on
`l-finish`, and the item row says how a deliberate mismatch was shown to fail once.

**F-03 QE attack, tax logic** (QE Sonnet high; Dev fixes Sonnet medium; at most three rounds, opus only in round 3). Scope: L-25
(FX), L-26 (commission reason), L-27 (split). Attack: rates on weekends and holidays and at the file edges (2023-01-01 and
2025-12-31); partial sells with USD; the commission subset search at 0, 1, 20 and 21 buys; a commission on a buy that feeds a
superficial-loss sale (the known limit in L-27); FX plus superficial loss with a correction or reversal; replay and reconcile
drift 0 with USD activities; order independence. Tax values only from cited fixtures; otherwise structural assertions. Bugs go
to `docs/bugs/B-040...`. Done when: attack tests pass, bugs are QE-verified, CI is 5/5.

**F-04 QE attack, ingestion** (QE Sonnet medium; Dev fixes). Scope: L-19 Broker B, L-20 preview and confirm, batched import.
Attack: a duplicate, a conflict and an oversized event in the middle of a 500-row chunk (per-row results must equal the
row-by-row path); two concurrent confirms; Broker B edge cases (CRLF, BOM, `$` and thousands separators, negative sell
quantity, unknown action, reference collisions across accounts); format detection on near-miss headers; the import lock is always
released. Done when: as F-03.

**F-05 Browser smoke test** (QE writes the tests under `tests/e2e/`; Dev wires the CI job; draft ADR 0009 "UI is tested with
Playwright in CI"). In the compose smoke job: run `scripts/demo.sh`, open the dashboard, upload the sample, confirm, click
each tab, open `#holdings` directly, open the `SYN-DEMO` timeline and check the three reasons and the footer, check for console
errors, and save a screenshot of each tab as a workflow artifact (`ui-screenshots`). Also fix: the summary bar refreshes after a
confirmed import (guard added to `L23DashboardGuardSpec`). Copy final screenshots to `docs/demo/screens/` (small PNGs). Done
when: the job is green in CI and the artifact exists.

**F-06 Hardening bundle** (QE phase A tests, then Dev; Sonnet medium). (a) Abort the connection when the L-20 unlock fails or
returns false. (b) Neutralise a leading tab or CR in CSV cells (L-18). (c) Predict `EVENT_TOO_LARGE` in preview, or state the
limit in the preview response and the story. (d) Document the `fx == null` behaviour in ADR 0008 and in code. (e) BA fixes the
L-02 story text to `IDEMPOTENCY_KEY_MISMATCH`. Done when: each has a test or a doc diff, and CI is green.

**F-07 Quality-gate sweep** (QE review, Sonnet medium). Record in `docs/status.md` a "Quality gates (measured)" table with the
actual value of every gate in the CLAUDE.md table. Check each story's test map (every acceptance criterion maps to a named test;
list the gaps and close or justify them). Tie each skipped test to a bug file or an owner-input item (create `docs/bugs/` entries
where missing). Done when: the table is complete and every gap is either closed or listed with a reason.

**F-08 Mutation-score lift** (QE Sonnet high, one pass). Read the latest Pitest report (`.github/workflows/mutation.yml`;
dispatch it or add an `l-finish*` trigger), kill surviving mutants in `calc/` and the non-Docker part of `ledger/` with new
tests, and report before and after (42% now). The gate stays report-only until the owner confirms C9. Done when: the new score
is in the item row and `docs/status.md`, even if it is below 70%.

**F-09 Split `LedgerRepository.kt`** (Dev Sonnet medium; pure extraction, no behaviour change, no test edits). Done when: the file
is 400 lines or fewer, `./gradlew build` and the CI integration job are green.

**F-10 Single-writer throughput** (Dev Sonnet medium, one pass). Profile the single-activity POST (350 to 586 activities/s now):
fewer round trips and prepared statements, no weakening of durability or the append lock. Set the target before the run
(proposed: at least 1,000 activities/s on the same runner) and report the actual even if it is missed. Run the bench workflow
on `l-finish` and add run 3 to `docs/benchmarks.md` next to runs 1 and 2. Done when: run 3 is recorded from the artifact.

**F-11 Portfolio assets** (BA writes in `docs/`; Dev edits the README, which is outside `docs/`). `docs/case-study.md` (problem,
design decisions with rejected alternatives, measured numbers, what the agents did and what the owner decided, honestly);
`docs/launch/` drafts for X and LinkedIn per `docs/build-plan.md` (the owner posts them); README screenshots from F-05; a
3-minute demo script that matches the real demo (replace the Grafana lag step with the bench report and `make reconcile`).
Numbers must match `docs/benchmarks.md`. Done when: files exist and the numbers are checked against the artifact.

**F-12 Release gate** (orchestrator). `git fetch`, rebase `l-finish` on `origin/main`, role check, `./gradlew build`, `cd ui && npm
ci && npm run typecheck && npm run build`, CI 5/5 on the head, one bench run, `docs/status.md` says "ready to merge" with the
owner review package up to date. **Ask the owner.** Only after the owner says OK: fast-forward `main` to `l-finish`. Done when:
`main` equals the verified head and CI on `main` is green.

## 5. Blocked on the owner's input (agents do not start these)

| Item | Needs |
| --- | --- |
| Wealthsimple adapter (L-19 follow-up) | The header line of your Wealthsimple activity export (B1) and holdings export (B2); header only, never rows |
| L-15 differential check (`l-15`, 101 commits behind `main`) | Tax decisions: rounding order, SL-MULTI, SL-ADDBACK-TIMING, mutual-fund 13-cent rounding (C6, C7); then Dev rebases and QE reruns |
| Un-skip L-07 AC2 and L-08 AC10 | Published worked examples (A1 to A4) |
| B-006 zero-amount cash activity | Decision C15 |
| TRANSFER_IN and registered accounts | Decision C33 |
| L-21 year carry-forward, L-22 what-if checker | Only if you ask for them; each needs semantics decisions first |

## 6. Owner-only checklist (not agent work)

Approve or reject stories L-01 to L-27 · confirm every `OWNER-INPUT` default in `docs/owner-inputs.md` · rewrite ADRs 0001 to 0008 in
your own words · set the thresholds (C9 mutation score, file size, C10 performance, B3 benchmark hardware) · check the dashboard
by eye until F-05 lands · turn on branch protection · decide whether to amend 9840775 (add an `Agent: owner` trailer) · delete stale
branches (see below) · talk to 3 to 5 people for `docs/problem/evidence.md` · pitch wording (C14) · post the launch drafts.

Stale branches after the merge (keep `backup/pre-author-rewrite` and `l-15` until you decide; leave `claude/*`): `ac-gaps`,
`l-ac-gaps`, `l-02`, `l-04` to `l-14`, `l-06-fix`, `l-10-cli`, `l-16` to `l-20`, `l-23` to `l-27`, `l-bench`, `l-docs`, `l-live`,
`l-seed`, `l-wire`, and `l-finish`.

## 7. Blocked questions and deferrals (append only; newest last)

- 2026-12-06 · F-05 screenshots: the `ui-screenshots` artifact (run 47699363312, artifact 16008334419) cannot be downloaded from the
  sandbox because `productionresultssa31.blob.core.windows.net` is not allowed by the network policy. Owner: download it from the Actions
  page, or allow that host for the environment; F-11 needs the images for the README (or generates them another way).

