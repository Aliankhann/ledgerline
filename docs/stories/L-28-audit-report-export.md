# L-28 Audit report: a downloadable tax-year file a reader can recompute by hand

**Status:** Draft
**Day:** N · **Branch:** `L-28-audit-report-export` · **Round:** 0 / 3

## Story

As a _self-directed investor_, I want to download one file per tax year that shows, for every sale, what I bought, what
it cost, which rate converted it and why a loss was denied, so that I (or an accountant I hand it to) can recompute
each gain with a calculator. As a _reviewing engineer_, I want the file to carry the rule-set id and a replay hash that
is identical on every rebuild, so that I can check the file came from the ledger and was not edited.

## Why it matters

Existing tools tell users to check the output themselves (E-11 in [`docs/problem/evidence.md`](../problem/evidence.md):
"Please double check results (enough information should be provided to do so)"). The tax-year table (L-18) shows the
result and the holding timeline (L-17) shows the steps, but nothing puts both in one portable, checkable document.
Evidence that users ask for an audit file is thin: the BA found no sourced quote and does not invent one.

## Format choice (simplest that works)

- **JSON is the report.** It nests (a sale has trades, FX, reasons), it is easy to hash and diff, and `TaxYearRoutes.kt`
  already builds JSON with `buildJsonObject` (`jsonOf`).
- **CSV is the spreadsheet companion**, one row per disposition, because `csvOf`, `quote` and the formula-injection guard
  `safe()` already exist in `TaxYearRoutes.kt`. It carries the flat numbers only, not the nested reasons.
- **Printable HTML is not chosen.** It needs a template, escaping of every field (a new injection surface) and layout
  work, for no extra data. A browser can print the JSON view later if the owner wants it (out of scope here).

## What exists today and what is missing (read from code)

Present: per sale `TaxYearRow` has proceeds, outlays (sale commission), `acbSoldCents`, gain, denied loss, the buys that
triggered it (`substituteEntryIds`), `ruleIds`, and an FX **note string**; `ExplainStep` (L-17) has running shares and ACB
per entry, a structured `FxStep` (`rateScaled`, `rateDate`, `cadCents`) and `SuperficialLossStep` (`targetEntryIds`,
`lossCents`, `deniedCents`, `addBackCents`); the rule-set id `CA-ITA-2026.1` and `SlReplay`/`Replay` output hashes exist.

Missing (this story must add or the owner must decide):

1. ACB and shares **before and after** each sale (only `acbSoldCents` is on the row; running ACB lives in `ExplainStep`, per holding).
2. **Lots.** Canadian ACB is one pool per security (identical properties), so there is no lot selection. "Lots used" is
   therefore the list of pool entries (buys, add-backs) that built the ACB at the sale date. The BA reads this as the
   honest answer; the owner confirms (see Needs owner decision).
3. A **structured FX block on a sale row** (today the rate and its date are inside a note string). `FxRate` holds only
   `date` and `rateScaled`; the code has series name `FXUSDCAD` but no source or version field on the rate.
4. A **buy's commission as its own field** (today `FxStep.originalMinor` is amount plus commission, merged).
5. A **taxpayer-level replay hash.** `ReplayHash.of` covers pool shares and total ACB only (owner decision C28);
   `SlReplay` has its own hash over the superficial replay. Neither is exposed over HTTP. No route lists the owner-input flags.
6. **Generation inputs**: activity count, FX coverage used, rule-set id. None is returned by any route today.
7. The route itself (proposed, see `docs/api.md` Gaps).

## Acceptance criteria

Values reuse existing fixtures and the CI-checked `SYN-DEMO` demo (`scripts/demo.sh`, `docs/demo/sample-trades.csv`,
`demo/book-values.csv`). No new tax rule and no new tax value; rows marked ARITHMETIC are sums or differences of those.
Endpoint paths and field names are proposals. All money is integer CAD cents; shares are fixed-point units (invariant 8).

1. **AC1 JSON header.** `GET /v1/audit-report/TP-0001/2025` returns 200 `application/json` whose `header` has
   `taxpayerId`, `taxYear`, `ruleSetId`, `replayHash`, `inputs` and `flags`.
   - Input: the CRA XYZ ledger (fixture `cra-xyz-gain.properties`, taxpayer and year as in L-18 AC1).
   - Expected: `taxpayerId` as requested, `taxYear` `2025`, `ruleSetId` `"CA-ITA-2026.1"`, `replayHash` 64 lower-case hex
     characters, `inputs.activityCount` equal to the number of activities for that taxpayer in the ledger.
   - Source: rule-set id from `TaxRuleSet.kt`; CRA "XYZ" worked example for the ledger (as cited in L-18).
2. **AC2 Hash is stable on rebuild (invariant 5).** The same ledger gives byte-identical bodies and the same `replayHash`.
   - Input: AC1 requested twice, then the service restarted (replay from the ledger) and requested again; then the same
     activities posted in a different arrival order (invariant 6).
   - Expected: all four bodies are byte-identical. A generation time is **not** in the hashed body (if wanted, it goes in
     an HTTP header only).
   - Source: invariants 5 and 6, `CLAUDE.md`.
3. **AC3 Hash changes when a figure changes.** Input: AC1 ledger plus one more sale posted in 2025. Expected: a different
   `replayHash`, and AC1's hash again after that sale is reversed (invariant 4) only if the owner chooses a hash that covers
   reversed pairs as skipped (C19); otherwise only "different" is asserted.
4. **AC4 Sale with outlays, hand-recomputable.** The row for the CRA "XYZ" sale shows every input of the recomputation.
   - Input: the AC1 ledger.
   - Expected: one disposition, `taxDate` `2025-03-13`, `proceedsCents` `650000`, `outlaysCents` `6000`, `acbSoldCents`
     `400000`, `gainCents` `244000`, `superficialLossDeniedCents` `0`; `acbBefore` `{"sharesUnits":400000000,"acbCents":400000}`
     and `acbAfter` `{"sharesUnits":0,"acbCents":0}` (ARITHMETIC: all 400 shares sold); a `recompute` list whose last line reads
     `6500.00 - 60.00 - 4000.00 = 2440.00`.
   - Source: fixture `t2.expected.gain.cents=244000` (CRA "XYZ": 6,500 - 60 - 4,000 = 2,440).
5. **AC5 Trades and pool entries used.** Each disposition lists `entries`: the sale entry id, and the entry id, taxDate, shares
   and cost of every pool entry in force on that date (pooled ACB, no lot selection), each with `idempotencyKey`.
   - Input: AC1 ledger. Expected: the buy entry (400 shares, ACB 4,000.00 = `400000` cents) and the sale entry, ids matching `/v1/holdings/{taxpayer}/{security}/explain` steps for the same security.
6. **AC6 FX block with its source date.** A USD sale carries a structured `fx`: `currency`, `originalMinor`, `rateScaled`,
   `rateDate`, `cadCents`, `series` (`FXUSDCAD`, Bank of Canada).
   - Input: a USD sale from the demo ledger (`SYN-DEMO` sale `DEMO-S-0010`, 20 shares, USD 850.00, taxDate `2025-03-11`).
   - Expected: `originalMinor` `85000`; `rateScaled` and `rateDate` equal the values the L-25 engine used for that date
     (the test reads them from the same `FxRateCache`, it does not hard-code a rate); `cadCents` equals
     `cadCents(85000, rate)` as in `AcbEngine`. `rateDate` may be earlier than `taxDate` when no rate exists that day.
   - Source: Bank of Canada rate per L-25 (owner decision 2026-11-25, ADR 0008 draft); BA wrote no rate value.
7. **AC7 Superficial loss and its matching purchase.** The `SYN-DEMO` sale of 2025-03-10 shows `superficialLoss` with
   `deniedCents`, `addBackCents`, and `targetEntryIds` naming the repurchase `DEMO-S-0011` (2025-03-24, 20 shares).
   - Input: the demo ledger. Expected: the add-back lands on the `DEMO-S-0011` pool entry (its `ruleIds` include
     `SL-ADDBACK-TARGET`), and the report's sum of `addBackCents` for `SYN-DEMO` equals the reason amount `21446` ($214.46)
     from `/explain`. A tie-out, not a new value.
   - Source: demo figures in `docs/status.md` (SL $214.46); rule `SL-PARTIAL` is provisional, see Needs owner decision.
8. **AC8 Commission handling is explicit.** Each buy entry shows `commissionCents` apart from `costCents`, with
   `commissionTreatment` `"ADDED_TO_ACB"` (rule `COST-BUY-COMMISSION`); each sale shows `outlaysCents` as the selling cost
   `"DEDUCTED_FROM_PROCEEDS"`.
   - Input: the demo buy `DEMO-S-0012` (USD 1349.81 amount, USD 9.95 commission). Expected: `commissionCents` equals
     `cadCents(995, rate)` at that buy's own rate and `costCents + commissionCents` equals the step's `costDeltaCents`
     (ARITHMETIC; no new rounding rule). Input 2: the AC4 sale: `outlaysCents` `6000`.
9. **AC9 HoldingExplanation reasons are in the file.** For each holding the report includes the L-17 `reasons` (ruleId,
   text, entryIds, amountMinor) so the reader can follow how book value relates to ACB.
   - Input: the demo ledger, `SYN-DEMO` with book value 842000 cents. Expected: `bookValueCents` `842000`, `acbCents`
     `914680`, `differenceCents` `72680`, `status` `EXPLAINED`, `fullyExplained` true, three reasons with `amountMinor`
     `48382` (FX-HISTORICAL), `21446` (SL-ADDBACK-TARGET), `2852` (COMMISSION-NOT-IN-BOOK) summing to `72680`.
   - Source: demo figures in `docs/status.md` and `docs/demo/script-3min.md`, checked in CI by `scripts/demo.sh`.
   - A holding with no book value is listed with `bookValueCents` null and no reasons; the report never invents one.
10. **AC10 Owner-input and provisional flags.** `header.flags` lists each owner decision or provisional rule that touched a
    figure in this file, as `{id, text, status}`, where `id` is the `docs/owner-inputs.md` row (for example `E3`, `E5`).
    - Input: the AC1 ledger. Expected: flags include `E3` (inclusion rate 1/2 for every year) and `E5` (half-cent
      truncation) because a taxable portion is shown, and `C7` (settlement date) because dates are tax dates. The
      `SYN-DEMO` ledger adds `E14` and `E19`, and `SL-PARTIAL` as provisional. A holding with none of these shows `flags: []`.
    - The mapping from rule or field to flag id is a static table in code; QE asserts it against `docs/owner-inputs.md`
      (every id in the report exists there).
11. **AC11 Totals tie to the tax-year route.** The report's `totals` equal `GET /v1/tax-year/{taxpayer}/{year}` totals
    field for field (L-18). Expected: for AC1, `gainsCents` `244000`, `netCents` `244000`, `taxableCapitalGainCents` `122000`.
    Source: L-18 AC2 (CRA taxable portion $1,220).
12. **AC12 CSV companion.** `GET /v1/audit-report/{taxpayer}/{year}.csv` returns `text/csv`, one row per disposition plus a
    header row and a `TOTAL` row, money in integer cents (E2), with the same `replayHash` and `ruleSetId` repeated in a
    leading comment-free column pair. Input: AC1 ledger. Expected: header row, one data row with `244000` in the gain column,
    one `TOTAL` row; a security id starting with `=` is written with a leading apostrophe (existing `safe()` guard).
13. **AC13 Download, errors and no writes.** `Content-Disposition: attachment; filename="ledgerline-audit-TP-0001-2025.json"`
    (and `.csv`). Unknown taxpayer: 404; year not 1 to 9999: 400; an amount beyond the integer range: 422
    `AMOUNT_OUT_OF_RANGE` (same shapes as the tax-year routes). A year with no sales returns 200 with `dispositions: []`,
    totals zero, and the header. Calling the route writes nothing (ledger counts and the output hash are unchanged).
14. **AC14 UI.** A "Download audit report" link on the Your year tab for the selected year (JSON and CSV). Verified with
    `npm run typecheck && npm run build` and a source guard; no new tax figures are computed in the browser.

## Out of scope

- PDF output, printable HTML, e-filing or any CRA form (T1, Schedule 3, T1135), and any accountant or CRA sign-off.
- Signing the file cryptographically (the replay hash shows consistency with the ledger, not authorship).
- Tax payable, rates, carry-forward (L-21), what-if figures (L-22).
- Registered accounts, transfers in (C33), dividends and return-of-capital rows (E4 still decides if ROC becomes a row).
- Real broker data; the file is built from synthetic or the owner's own CSV only.
- Beyond the 14-story cap (story 28): needs explicit owner approval.

## Needs owner decision

- **Tax judgment: what "lots used" means.** Pooled ACB has no lots; the BA proposes listing the pool entries (AC5). An
  accountant may expect a per-lot view; Canada does not require one for identical properties (T4037 on identical
  properties is the source to cite when the owner confirms; the BA did not re-fetch it). OWNER-INPUT.
- **Tax judgment: how the report presents a denied loss.** AC7 shows the denied amount and where it was added back, using
  the provisional `SL-PARTIAL` rule (TI 2004-0073011E5, third-party host, see A4). The report must not read as CRA-approved.
  OWNER-INPUT.
- **What the replay hash covers.** Today `ReplayHash` covers pool shares and ACB only (C28). Options: (a) hash the
  canonical JSON body of this report (simplest, covers every figure shown, changes whenever any shown field changes);
  (b) reuse `SlReplay` hash (covers superficial-loss detail, not totals). BA proposes (a). OWNER-INPUT, also whether the
  reversed-pair rule C19 is stated in the file.
- **Flag wording and the static mapping** (AC10), and whether "provisional" means "any rule the owner has not accepted"
  (C6 is not yet accepted for `CA-ITA-2026.1`).
- **Disclaimer text** shown in the header ("not tax advice, not filed with CRA"). Proposed in the report; wording is the owner's.
- **FX source label.** The code names series `FXUSDCAD` but carries no source or version on a rate; the BA proposes the
  label "Bank of Canada Valet FXUSDCAD" from L-25 and ADR 0008 (draft). Owner confirms or asks for a data version stamp.
- Route names (`/v1/audit-report/...`) and the 14-story-cap approval.

## Test map (QE fills)

| AC | Test |
| --- | --- |
| AC1 | `tests/spec/.../L28Spec.kt` › "L-28 AC1: …" |

## Change notes (Dev fills)

- …
