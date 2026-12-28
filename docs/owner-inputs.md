# What the agents need from the owner

Fill these in any order. Each row says where to find the information, what format to send it in, and what it unblocks.
Until an item is filled, the code uses a clearly marked **placeholder** that is easy to change in one place
(search for `OWNER-INPUT`). Tick an item when it's done.

## A. Sources only you can get (the sandbox can't reach them)

| # | What | Where to find it | Send as | Unblocks |
| --- | --- | --- | --- | --- |
| A1 | **CRA Guide T4037**, sections on identical properties (pooled ACB), superficial loss, return of capital, foreign currency | https://www.canada.ca/en/revenue-agency/services/forms-publications/publications/t4037/capital-gains.html (also the "Chapter 2" and "Chapter 6" pages linked from it) | Copy the text of each section, **including any worked example with numbers**, into `docs/problem/sources/cra-t4037.md`, or paste it in chat | Golden values for L-06 and L-07 from the CRA itself, not blogs. **Supplied 2026-11-22 (owner research), see `docs/problem/sources-2026-11-22.md`** (STU, XYZ, mutual fund redemption, ROC examples). Quotes are as reported by the owner's LLM, not re-fetched by the BA. |
| A2 | **CRA superficial loss page** | https://www.canada.ca/en/revenue-agency/services/tax/individuals/topics/about-your-tax-return/tax-return/completing-a-tax-return/personal-income/line-12700-capital-gains/capital-losses-deductions/superficial-loss.html (or search "CRA superficial loss") | Page text, same file | L-07 AC2 (purchase *before* the sale), which still has no worked example. **Supplied 2026-11-22 (owner research), see `docs/problem/sources-2026-11-22.md`.** Still missing: the page has no numeric example, and no CRA statement on a TFSA/RRSP repurchase (secondary sources only: TaxTips, advisor.ca, RBC WM). |
| A3 | **CRA Income Tax Folio S5-F4-C1** (reporting in Canadian currency) | Search "S5-F4-C1 income tax reporting currency" on canada.ca | The paragraphs on which exchange rate to use and when | L-08 AC10 (converted CAD amount) and the FX rounding rule. **Supplied 2026-11-22 (owner research), see `docs/problem/sources-2026-11-22.md`** (para 1.3 to 1.4, 1.6.1; ITA s. 261(2)(b)). Still missing: CRA is silent on trade versus settlement date, so `DATE-BASIS` (C7) stays an owner choice; tsiemens/acb uses settlement date, which supports the default. |
| A4 | **CRA T.I. 2004-0073011E5** (partial superficial loss formula) | Not free on canada.ca. Available through Taxnet Pro, CCH or Knotia if you or a friend have access; otherwise skip and we keep the TaxTips quote | The formula paragraph | Upgrades rule `SL-PARTIAL` from a second-hand source to a primary one. **Supplied 2026-11-22 (owner research), see `docs/problem/sources-2026-11-22.md`** (read on a third-party host; the TI says it may not reflect CRA's current position; it gives no prices). |
| A5 | **Wealthsimple ACB help page** (it returns 403 to us) | https://help.wealthsimple.com/hc/en-ca/articles/360058455973-Finding-your-Adjusted-Cost-Base-information | Page text into `docs/problem/sources/wealthsimple-acb.md` | Evidence for the pitch line "their own help pages say book value isn't ACB". **Supplied 2026-11-22 (owner research), see `docs/problem/sources-2026-11-22.md`.** The page's only stated caveat is transferred-in assets; the exact "never guaranteed" wording that ActiveACB attributes to it was not in the quotes supplied. Wealthsimple CSV headers are still not public: B1 and B2 need the real export. |

**Still missing after the 2026-11-22 research:** (1) a CRA statement on a TFSA/RRSP repurchase (only secondary
sources; `SL-REGISTERED` stays an owner decision); (2) trade versus settlement date (CRA silent; C7 stays an owner
choice, now supported by tsiemens/acb using settlement date); (3) Wealthsimple CSV headers (B1 and B2 still need the
owner's real export).

## B. Your own data (header lines only; never commit real rows)

| # | What | Where | Send as | Unblocks |
| --- | --- | --- | --- | --- |
| B1 | **Wealthsimple activity export header** | Wealthsimple web, Activity, Export (CSV) | The header line, plus 2–3 rows with **made-up** amounts and symbols but the real formatting (dates, signs, decimals, quoting) | The real-export adapter for L-01. Until then the parser reads the documented Ledgerline canonical CSV |
| B2 | **Wealthsimple holdings / book value export header** | Wealthsimple web, holdings or tax documents, whichever shows "book value" | Header plus 1 made-up row | L-11 (book value vs true ACB view) |
| B3 | **Your hardware** for benchmarks | The machine you'll record the demo on | CPU, cores, RAM, OS | L-13 report |

## C. Decisions (reply in chat; short answers are fine)

| # | Decision | Options / proposed default | Unblocks |
| --- | --- | --- | --- |
| C1 | **Approve stories** | Start with L-01, L-03, L-04, L-02, L-05 | Story merges to `main` |
| C2 | Split L-01 into L-01a/L-01b? Split L-12 into L-12a/L-12b? | Proposed: keep L-01 whole, split L-12 | Story count |
| C3 | **Share scale** | Proposed 10⁻⁶ share | L-01, L-03 |
| C4 | **Same-date ordering tie-breaker** (invariant 6) | Proposed: source row order, then idempotency key. **Amendment (L-04, B-009):** a reversal carries its original's date and source sequence (C17), so by key alone it could sort before the entry it cancels. A reversal therefore takes its original's `(date, source_seq, key)` and sorts immediately after it (depth 0 original, depth 1 reversal); see `CanonicalOrder` and ADR 0005 | L-03, L-04, L-10 |
| C5 | **Outbox "sent" marker** vs append-only | **Placeholder (L-05, built):** delivery state is the append-only table `ledger.outbox_delivery` (one row per broker-acknowledged event, written only after the ack; never an `UPDATE` of `ledger.outbox`). Pending = outbox minus delivery (anti-join on the primary keys). Same append-only trigger and SELECT/INSERT-only grant as the other ledger tables. Search `OWNER-INPUT: C5`. Alternative: an `UPDATE` of a `sent_at` column (breaks invariant 3 for the outbox) | L-05 |
| C6 | **Accept the tax rule set** `CA-ITA-2026.1` | Read the 17 rules marked [OD] in `docs/tax-model.md`; reply "accept", or name the rules to change | L-06, L-07, L-08 |
| C7 | **Tax date: settlement or trade date** | Proposed: settlement (rule `DATE-BASIS`) | L-06, L-07, L-08; invariant 6 wording in CLAUDE.md |
| C8 | **Golden-source policy**: are adjustedcostbase.ca and TaxTips acceptable until A1 arrives? | Proposed: yes, provisionally; replace them with CRA examples when A1 arrives | L-06, L-07 tests |
| C9 | **Quality thresholds** | Proposed: mutation 70%, max 400 lines per file, perf ≤10% slower | CI gates |
| C10 | **Benchmark targets** (set before the first run) | Ingest/s, p99 latency, burst drain time | L-13 |
| C19 | **Replaying reversed pairs (L-04, B-011)** | **Provisionally accepted by owner 2026-11-19:** replay skips a reversed entry and its reversal together (they net to zero); the ledger still stores both rows and audit/entry listings show them. Search `OWNER-INPUT: C19`. Alternative not taken: order a reversal by its own sequence (breaks C17) | L-04, L-09, L-10 |
| C20 | **Which fields are in the payload hash** (ADR 0001, L-02) | Placeholder: SHA-256 over a canonical, length-prefixed serialization of every `Activity` field EXCEPT `recorded_at`, `description` and `source_seq`. A changed description is a duplicate (the first one stays); `source_seq` is ordering metadata from row position, not payload, so including it would make identical rows (C24) and re-uploaded files into mismatches. Search `OWNER-INPUT: C20` | L-02, L-04 |
| C21 | **Does an invalid submission consume its key?** | Placeholder: no. A refused submission writes nothing, so the same key can be submitted again with a valid payload. Search `OWNER-INPUT: C21` | L-02 |
| C22 | **Response for a duplicate and for a key mismatch** | Placeholder: new = `201`; duplicate (same key, same hash) = `200` with the original ids and `alreadyExisted: true`; mismatch = `409` with code `IDEMPOTENCY_KEY_MISMATCH` (the story says `IDEMPOTENCY_KEY_REUSED`). Search `OWNER-INPUT: C22` | L-02 |
| C23 | **Partial CSV import** | Placeholder: partial. Good rows post; bad rows and key mismatches are reported by physical line. Alternative: all-or-nothing, which changes AC9 and AC10. Search `OWNER-INPUT: C23` | L-01, L-02 |
| C24 | **Repeated key inside one file** | Placeholder: same key and same payload = one post plus one duplicate; same key and a different payload = a mismatch on the later line. Search `OWNER-INPUT: C24` | L-02 |
| C25 | **Do reversals and corrections publish events?** (L-05) | Placeholder: yes. A reversal writes an `ENTRY_REVERSED` outbox row (keyed by the reversed entry's taxpayer, naming `reversesEntryId`) in its own transaction; a correction writes `ENTRY_REVERSED` then `ACTIVITY_POSTED` for the replacement. Repeats and refusals write nothing. Entries from the L-03 direct `post`/`append` APIs (no taxpayer, not used by the service) are not published, nor are their reversals. Search `OWNER-INPUT: C25` | L-05, L-12 |
| C26 | **Delivery guarantee and message shape** (L-05) | Placeholder: at-least-once to `ledgerline.activities.v1`, key = taxpayer id, header `eventId` = the outbox row id (also in the JSON value). A crash after the broker's ack and before the delivery row is written can put two byte-identical copies on the topic; the consumer (L-12) applies each `eventId` once. Producer: idempotent, `acks=all`, at most 5 requests in flight; no Kafka transactions. The relay runs inside the service process. Search `OWNER-INPUT: C26` | L-05, L-12 |
| C27 | **Unpublishable outbox events** (L-05, B-016, B-017) | Placeholder: (1) ingestion refuses an activity, reversal or correction whose published message value would exceed `OUTBOX_MAX_EVENT_BYTES` (default 921 600 bytes = 900 KiB, max allowed the same; producer `max.request.size` 1 MiB) with code `EVENT_TOO_LARGE` (HTTP 422, field `""`; CSV: a rejection on that line); nothing is written and the key is not consumed. (2) The relay parks any event it can never publish (body not decodable, value over the max, or refused as too large by the producer/broker) in the append-only `ledger.outbox_parked` with a reason code, logs it at ERROR, and never retries it; `OutboxStore.parkedEvents()` lists them. (3) A parked event stays pending and **holds back every later event of the same taxpayer** (per-key order, AC7); other taxpayers keep flowing. Nothing releases it yet. Decide: keep blocking until a manual release (needs a release record and a tool), or skip it and publish later events (the consumer then computes ACB without it), and whether the size cap should instead be a per-field limit (for example `description` at a few KB). Search `OWNER-INPUT: C27` | L-05, L-12 |
| C28 | **What the reconciliation hash and diff cover** (L-10) | Placeholder: the replay hash and the diff cover pool `shares` and `totalAcb` only (format in the `ReplayHash` KDoc; the ADR is still to be written). The story proposes also covering adjustments (and possibly pool history). Search `OWNER-INPUT: C28` | L-10 |
| C29 | **A book value with no ledger history** (L-11) | Placeholder: a book value for a security with no pool becomes a row with ACB 0 and one reason `NO-LEDGER-HISTORY` (not a rule-set ID, no entry IDs) for the whole difference. Also provisional: the reason split (return of capital first, the remainder attributed to `POOL-IDENTICAL`) and the book value CSV format (B2). Search `OWNER-INPUT: C29` | L-11 |
| C11 | **Second plugin** | Proposed: cash-balance tracker | L-14 |
| C30 | **Cash-plugin overdraft policy** (L-14 AC5) | Placeholder: refuse at validation with `INSUFFICIENT_CASH` (`CashBalancePlugin.validateAgainst`); negative balances are never allowed. Alternative: allow and flag. Also open: the plugin lives in a new `plugins/` module (depends on core only; `calc` re-exports it so `:tests` can see it) and `PluginReplay` is in `calc/` though it arguably belongs in `core/`. Search `OWNER-INPUT: C30` | L-14 |
| C31 | **Full holdings list and its placeholders** (L-11 follow-up A) | Placeholder: the acb-vs-book route lists every pool. A pool with no book value row has null book value and difference and one reason `NO_BROKER_VALUE`; a book value with no pool is a `DATA_GAP` row for the whole difference. `DATA_GAP` overlaps the existing `NO-LEDGER-HISTORY` reason (C29); the owner is to unify them. Search `OWNER-INPUT: C31` | L-11 |
| C32 | **Seed on start** (plan item 6) | Placeholder: compose sets `SEED_YEAR: ${SEED_YEAR:-42}`, so `docker compose up` loads the generator's year (seed 42, 5 taxpayers, year 2025) through normal ingestion; the app seeds only when `SEED_YEAR` is set (value = seed). You may prefer seeding off by default. Search `OWNER-INPUT: C32` | plan 6 |
| C33 | TRANSFER_IN and registered-account shares are counted by the ledger but not by the ACB pool. Decide whether TRANSFER_IN enters the pool and at what cost. Search `OWNER-INPUT: C33`. | PROPOSED: unchanged (not pooled) |
| C12 | **License** | MIT is common for portfolio projects | README |
| C13 | **ADRs 0001–0004 in your own words** | Edit the Decision section of each | Interview readiness |
| C14 | **Pitch wording** | "Inspired by" rather than "mirrors"; lead with verifiability, since ActiveACB/myCostBase already compare book value with ACB | README, posts |
| C15 | **Zero-amount cash activity** (B-006): L-01 accepts amount `0.00` for `DEPOSIT`, `WITHDRAWAL`, `FEE`, `DIVIDEND`, `RETURN_OF_CAPITAL`, but it moves nothing | Placeholder: the ledger refuses it at posting with code `ZERO_AMOUNT` (search `OWNER-INPUT: C15`). Alternatives: L-01 rejects it with `NON_POSITIVE_AMOUNT`; or the ledger stores an entry with no lines (then V3's "every entry has a line" check must change) | L-01, L-03, L-04 |
| C16 | **Reversing a reversal** (L-04 AC7): story proposes refusing it | Placeholder: refused with `REVERSAL_OF_REVERSAL` (the story text says `CANNOT_REVERSE_REVERSAL`); to undo a reversal, post the activity again under a new key. Search `OWNER-INPUT: C16`. Alternative: allow it | L-04 |
| C17 | **Effective date of a reversal** (L-04) | Placeholder: the reversal carries the original's effective date and source sequence (it cancels the activity as of when it happened); its own time is the entry sequence. Search `OWNER-INPUT: C17`. Alternative: the reversal's own date | L-04, L-09, replay |
| C18 | **Reusing an idempotency key after its activity is reversed** (L-04) | Placeholder: never; the key stays bound to its first payload forever and the replacement uses a new key. Search `OWNER-INPUT: C18`. Alternative: allow reuse after reversal | L-02, L-04 |

## D. Things only you can do

| # | What |
| --- | --- |
| D1 | Step 0.3: talk to 3–5 Canadian investors or engineers, and add notes to `docs/problem/evidence.md` (owner section) |
| D2 | GitHub: turn on branch protection for `main` if you want CI to block bad pushes (Settings → Branches) |
| D3 | Clean-VM run of the quickstart before launch (step 11) |
| D4 | Record the demo video; write the final posts (step 12) |

## E. Placeholders added in L-16 to L-27 (every `OWNER-INPUT: L-xx` tag in code)

Built provisionally; each is the default the code uses today. Reply "accept" or give the change. `scripts/check-docs-sync.sh`
(F-02) fails if a tag in code has no row here (matched by file path and story id).

| # | Story | Where | What it decides | Provisional default |
| --- | --- | --- | --- | --- |
| E1 | L-16 | `calc/src/main/kotlin/dev/ledgerline/calc/DataGapWarnings.kt` | Sub-rule ids and texts of data-gap warnings | `DATA-GAP-TRANSFER-NO-COST`, `DATA-GAP-OVERSELL`, amount 0 |
| E2 | L-18 | `app/src/main/kotlin/dev/ledgerline/app/TaxYearRoutes.kt` | CSV money format | Integer cents (for example 244000) |
| E3 | L-18 | `calc/src/main/kotlin/dev/ledgerline/calc/TaxYearReport.kt` | Capital-gains inclusion rate per year | 1/2 for every year (`docs/tax-model.md`, ITA 38); a per-year table is open |
| E4 | L-18 | `calc/src/main/kotlin/dev/ledgerline/calc/TaxYearReport.kt` | Whether `DEEMED_GAIN_ROC` lines become rows | They do not |
| E5 | L-18 | `calc/src/main/kotlin/dev/ledgerline/calc/TaxYearReport.kt` | Half of an odd-cent positive net | Truncate the half cent (round half down) |
| E6 | L-20 | `app/src/main/kotlin/dev/ledgerline/app/ImportPreview.kt` | How rows the import would refuse are classified | REJECTED, exactly as `importCsv` treats them (zero amount C15, reserved or blank account id) |
| E7 | L-20 | `app/src/main/kotlin/dev/ledgerline/app/ImportPreviewRoutes.kt` | Confirm without a stored preview | Stateless: the file hash plus an optional `previewNew` list; alternative is a server-side preview token |
| E8 | L-20 | `app/src/main/kotlin/dev/ledgerline/app/IngestionService.kt` | Atomic confirm per file, partial versus all-or-nothing, size cap | Session-level database advisory lock; per-row results (partial); 32 MB cap; in-file repeats follow C24 |
| E9 | L-23 | `ui/src/AcbVsBook.tsx` | Where the per-holding badge comes from | One `/explain` request per holding; alternative is a backend field |
| E10 | L-23 | `ui/src/AcbVsBook.tsx` | Meaning of the strict "fully explained" footer | Only holdings with a book value are compared; none is "not compared" |
| E11 | L-23 | `ui/src/App.tsx` | Default tab | A taxpayer with holdings but no tax year lands on Upload |
| E12 | L-23 | `ui/src/DataChecks.tsx` | "What to do" wording per warning | A static map keyed by rule id (transfer cost line depends on C33) |
| E13 | L-25 | `calc/src/main/kotlin/dev/ledgerline/calc/AcbEngine.kt` | `AcbEngine` with no FX cache | Converts nothing and rejects nothing; alternative is to reject USD |
| E14 | L-25 | `calc/src/main/kotlin/dev/ledgerline/calc/HoldingExplanation.kt` | Id and wording of the single-historical-rate reason | `FX-HISTORICAL` |
| E15 | L-25 | `calc/src/main/kotlin/dev/ledgerline/calc/HoldingExplanation.kt` | Which single rate the detector tries | Scans every published day, earliest first; "today's rate" is not detected |
| E16 | L-26 | `calc/src/main/kotlin/dev/ledgerline/calc/HoldingExplanation.kt` | Id of the missing-commission reason | `COMMISSION-NOT-IN-BOOK` |
| E17 | L-26 | `calc/src/main/kotlin/dev/ledgerline/calc/HoldingExplanation.kt` | Subset search limit for commissions | All subsets up to 20 buys, else the whole-holding sum only |
| E18 | L-19 | `ingest/src/main/kotlin/dev/ledgerline/ingest/BrokerFormats.kt` | Broker B idempotency key scheme | `BROKERB:<account>:<reference>` with `:` and `%` percent-escaped in both parts, so two different rows never share a key |
| E19 | L-27 | `calc/src/main/kotlin/dev/ledgerline/calc/HoldingExplanation.kt` | Order in which a difference is attributed after FX | Superficial-loss add-back first, then commission; if that leaves a remainder, commission alone is tried and used when it explains everything (B-040) |
| E20 | L-29 | `ingest/src/main/kotlin/dev/ledgerline/ingest/WealthsimpleStyle.kt` | Row key for the synthetic Wealthsimple-style export, which has no reference id column | `WS:` + 40 hex of SHA-256 over the content columns + `:` + 1-based occurrence in the file; identical rows are separate fills and are flagged (owner decision 2026-12-28). The key is not stable if identical rows are split across files |

Decisions in story text without a code tag: L-28 (Draft, not built; no code tag yet) needs the owner on what "lots used"
means under pooled ACB, how a denied loss is presented, what the replay hash covers (C28), flag wording and the FX source
label; if approved, Dev's `OWNER-INPUT: L-28` tags will each need an E row. L-19 Broker B is synthetic; L-25 rate rule decided by the owner on 2026-11-25
(trade date, ADR 0008 draft) with rounding through `ROUND-MODE`.
