# L-29 Wealthsimple-style CSV adapter (synthetic demo export)

**Status:** Draft  <!-- Draft → Approved → Tests written → In dev → In QE → Done. Only the owner sets Approved. -->
**Day:** N · **Branch:** `L-29-wealthsimple-style-csv-adapter` · **Round:** 0 / 3

## Story

As a self-directed investor, I want to upload an export in the 16-column layout of the owner's demo file
(`transaction_date,transaction_time,settlement_date,account_id,account_type,activity_type,activity_sub_type,description,direction,symbol,name,currency,quantity,unit_price,commission,net_cash_amount`)
and have it become the same canonical activities as any other format, so that one ledger, one ACB pool per security and
one tax year cover it, and so that anything the importer had to guess is flagged and shown with both outcomes.

## Why it matters

L-19 left the Wealthsimple adapter waiting for the owner's export header (`docs/owner-inputs.md` B1/B2). The owner has
now supplied a **synthetic** demo export (46 data rows, account `DEMO-NR-001`) in a Wealthsimple-style layout. It also
exercises cases the other formats do not: settlement later than trade, fractional shares, a file in reverse-chronological
order, USD trades and rows with no reference id. Problem context: `docs/problem/evidence.md` (transferred and multiple
accounts, and brokers' book value, are a main source of wrong cost bases). **Evidence is thin on the real export:** this
format is defined by the demo file only. It is **not** verified against a real Wealthsimple export, and no claim is made
that a real export looks like it (B1/B2 stay open).

## Conventions reused (from `ingest/BrokerFormats.kt`, L-19, `docs/api.md`)

- Format detection by exact header row, in `BrokerFormats.detectFile`; an unknown header is `HEADER_INVALID` and the
  message names every expected header. The enum name for this format is Dev's choice (this story says "WS-style").
- Row errors keep the physical line number, never stop the rest of the file, and name the **source column**
  (`columnOf`-style). Existing codes reused: `UNKNOWN_ACTIVITY_TYPE`, `UNKNOWN_ACCOUNT_TYPE`, `INVALID_DATE`,
  `INVALID_AMOUNT`, `WRONG_COLUMN_COUNT`, `SELL_QUANTITY_NOT_NEGATIVE`, `IMPORT_DEFAULTS_REQUIRED`.
- The file has no taxpayer column: the upload names the taxpayer (`?taxpayer=`), as for Broker B. The account type
  comes from the file's `account_type` column.
- Canonical amounts are non-negative; `commission` is separate; quantity is `abs(quantity)`; the idempotency key matches
  `^[A-Za-z0-9._:-]{1,64}$` (so a key cannot hold the whole row text).
- Tax date: `DATE-BASIS`, settlement date (owner input C7, proposed default; CRA is silent, see `docs/tax-model.md`).
- Ledger activity types available: BUY, SELL, DIVIDEND, RETURN_OF_CAPITAL, FEE, DEPOSIT, WITHDRAWAL, TRANSFER_IN,
  FX_CONVERSION (`core/Activity.kt`).

## Acceptance criteria

All inputs are rows of the owner's demo file. Physical line numbers count the header as line 1. Cash arithmetic in these
ACs is plain arithmetic on the file's own numbers, not tax logic. Tax-logic expected values are given only by reference to
the existing CRA-cited fixtures; where none exists the value is marked **ARITHMETIC** or **OWNER-INPUT**.

1. **AC1 Header detection.** Given an upload whose first line is exactly the 16-column header above, when it is
   previewed with `?taxpayer=TP-0001`, then the report has the WS-style format (not canonical, not Broker B) and 46 rows
   read.
   - Input: the demo file, header line 1.
   - Expected: `format` = WS-style; `rowsRead` = 46 (row count of the file, 46 data rows).
2. **AC2 Unknown header.** Given a first line that is not an exact match of any known header, when the file is
   uploaded, then it is a file error `HEADER_INVALID` and no row is read; the message names the canonical, Broker B and
   WS-style headers.
   - Input: the demo header with `net_cash_amount` renamed to `net_cash` (all else equal), then the demo rows.
   - Expected: `fileErrors` has one `HEADER_INVALID`; `rows` is empty; message contains all three expected header
     strings. The importer never guesses a column by position or similar name.
3. **AC3 Taxpayer needed.** Given a WS-style file and no `taxpayer` query value, then `IMPORT_DEFAULTS_REQUIRED` and no
   row is read (as L-19 Broker B). Input: the demo file, no query. Expected: one file error.
4. **AC4 BUY mapping.** Given a Trade BUY row, then one canonical BUY with ISO dates, `abs(quantity)`, commission from
   `commission`, `amount` = gross = `abs(net_cash_amount)` minus `commission`, currency kept, security = `symbol`,
   description kept, account type NON_REGISTERED (`Non-registered`).
   - Input (line 6): `2026-11-18,13:33:50,2026-11-19,DEMO-NR-001,Non-registered,Trade,BUY,...,LONG,MSFT,...,USD,3.5000,468.2000,0.00,-1638.70`.
   - Expected: BUY, MSFT, effective 2026-11-18, settlement 2026-11-19, quantity 3.5, amount 1638.70 USD, commission 0.00.
5. **AC5 SELL mapping with commission.** Given a Trade SELL row with a negative quantity and a commission, then one
   canonical SELL with `amount` = `net_cash_amount` plus `commission` (gross proceeds) and the commission kept.
   - Input (line 5): `2026-12-03,14:40:01,2026-12-04,DEMO-NR-001,Non-registered,Trade,SELL,...,AAPL,...,USD,-5.0000,283.2000,0.02,1415.98`.
   - Expected: SELL, AAPL, quantity 5, commission 0.02 USD, amount 1416.00 USD (5 x 283.20 = 1416.00; net_cash 1415.98 =
     1416.00 - 0.02). Net cash is therefore `qty x price` minus the commission on a sell and plus it on a buy.
6. **AC6 Net-cash consistency check.** Given a trade row where `quantity x unit_price` differs from the gross implied by
   `net_cash_amount` and `commission` by more than half a cent, then the row is rejected with a new code
   (proposal `NET_CASH_MISMATCH`, named column `net_cash_amount`); within half a cent it is accepted.
   - Input A (line 27, fractional): XEQT BUY `12.3750 x 35.6200 = 440.7975`, `net_cash_amount` -440.80, commission 0.00.
     Expected: accepted (difference 0.0025), amount 440.80 CAD.
   - Input B: line 5 with `net_cash_amount` changed to 1415.00. Expected: rejected on that line only, 45 other rows
     unaffected.
   - Input C: line 3 `VFV SELL 8 x 177.75 = 1422.00`, commission 0.00, net 1422.00. Expected: accepted, amount 1422.00 CAD.
7. **AC7 Sign rules.** A SELL with a non-negative quantity is `SELL_QUANTITY_NOT_NEGATIVE` (column `quantity`); a BUY
   with a negative quantity is rejected with a proposed `BUY_QUANTITY_NOT_POSITIVE`.
   - Input A: line 3 with `quantity` changed to `8.0000`. Expected: rejected, column `quantity`.
   - Input B: line 6 with `quantity` changed to `-3.5000`. Expected: rejected, column `quantity`.
8. **AC8 Fractional shares.** Input (line 27): XEQT BUY `12.3750`. Expected: canonical quantity exactly 12.375 and,
   in share units at the L-01 scale (10^-6, placeholder C3), `12375000`; no floating point. A quantity with more than
   the scale's decimals is rejected as in L-01. A later pool holding of XEQT after lines 27, 12, 42 (75 + 12.375 + 25) is
   112.375 shares before the 10-share sale on line 4, so 102.375 after it (ARITHMETIC on file rows).
9. **AC9 Tax date is the settlement date.** Given a trade whose settlement date is later than its trade date, then the
   activity carries both and ACB, superficial-loss window and tax year use the settlement date (`DATE-BASIS`, C7).
   - Input (line 5): AAPL SELL trade 2026-12-03, settlement 2026-12-04.
   - Expected: effective date 2026-12-03, settlement date 2026-12-04, tax date 2026-12-04.
   - Input B (line 14, weekend): AAPL SELL trade Friday 2026-08-21, settlement Monday 2026-08-24. Expected: tax date
     2026-08-24. Both dates are in 2026, so the tax year is unchanged; a boundary case (trade 2025-12-30,
     settlement 2026-01-02) is **not in the file**; QE may build one, marked synthetic.
   - Source: C7 is an owner decision; `docs/tax-model.md` states CRA is silent. **OWNER-INPUT** (already tracked as C7).
10. **AC10 Dividend rows.** `Dividend` rows map to DIVIDEND with security = `symbol`, `amount` = `net_cash_amount`
    (positive), no quantity, no commission, currency kept, `description` kept.
    - Input A (line 2): XEQT, CAD, 30.71. Expected: DIVIDEND XEQT 30.71 CAD, dates 2026-12-22 and 2026-12-22.
    - Input B (line 23): AAPL, USD, `"Cash dividend, net of withholding"`, 4.13. Expected: DIVIDEND AAPL 4.13 USD; the
      quoted comma in the description does not split the row (the file has 16 fields); the description is kept.
    - Not mapped, flagged to the owner: (a) the withholding tax withheld is not in the file, so gross dividend and
      foreign tax credit cannot be reconstructed; only the net is recorded. **OWNER-INPUT.** (b) A dividend does not
      change the pool ACB (no rule in `docs/tax-model.md` makes it do so); no tax value is asserted.
11. **AC11 Deposits and withdrawals.** `Deposit` maps to DEPOSIT and `Withdrawal` to WITHDRAWAL; `amount` =
    `abs(net_cash_amount)`; no security; currency kept.
    - Input A (line 47): `2025-12-01,08:01:21,...,Deposit,CONTRIBUTION,...,CAD,,,,30000.00`. Expected: DEPOSIT 30000.00 CAD.
    - Input B (line 46): `2025-12-01,08:02:21,...,Deposit,CONTRIBUTION,...,USD,,,,25000.00`. Expected: DEPOSIT 25000.00 USD.
    - Input C (line 17): `2026-08-04,...,Withdrawal,WITHDRAWAL,...,CAD,,,,-1200.00`. Expected: WITHDRAWAL 1200.00 CAD
      (negative sign in the file, non-negative canonical amount).
    - Flagged, not decided: the sub-type `CONTRIBUTION` is kept only in the description; no contribution-room logic
      (the account is non-registered). There is no FX_CONVERSION row in the file: the USD deposit is USD cash, not a
      conversion from CAD. **OWNER-INPUT:** confirm.
12. **AC12 Unmapped values are rejected, never guessed.** An `activity_type` other than Trade, Dividend, Deposit,
    Withdrawal is `UNKNOWN_ACTIVITY_TYPE` (column `activity_type`); a Trade `activity_sub_type` other than BUY or SELL is
    `UNKNOWN_ACTIVITY_TYPE` (column `activity_sub_type`); `account_type` other than `Non-registered` is
    `UNKNOWN_ACCOUNT_TYPE` (registered accounts out of scope); `direction` other than `LONG` (blank for cash rows) is
    rejected. The file contains none of these.
    - Input A: line 3 with `activity_type` changed to `Transfer`. Expected: that line rejected, others posted.
    - Input B: line 3 with `account_type` changed to `TFSA`. Expected: that line rejected, column `account_type`.
13. **AC13 Reverse-chronological order (order independence, invariant 6).** The demo file lists newest first. Given the
    same 46 rows in file order and in oldest-first order, then final pools, tax-year rows and replay hash are equal.
    - Input: the demo file as given (line 2 is 2026-12-22, line 47 is 2025-12-01) and the same rows with lines 2-47
      reversed.
    - Expected: equal pools (for example NVDA and XEQT: see AC8 and AC17), equal output hash (invariant 5). No sale
      is rejected as an over-sell in either order (every SELL has an earlier BUY of the same security in the file).
    - Same-day tie-break (proposal, needs the owner): activities on one date are sequenced by `transaction_time`
      ascending, not by row position, otherwise a newest-first file reverses same-day order (C4 uses row order).
      Input: lines 46 and 47, same date 2025-12-01, times 08:02:21 (USD) and 08:01:21 (CAD). Expected: CAD deposit
      sequenced before the USD one. **OWNER-INPUT (amends C4).**
14. **AC14 Idempotency key (no reference id in the file).** The file has no id column. The key is deterministic from
    the row's content plus an occurrence index.
    - Proposal: `WS:` + first 40 hex characters of SHA-256 over these fields joined by a separator that cannot occur in
      them after escaping (`:` and `%` percent-escaped as in L-19): `transaction_date`, `transaction_time`,
      `settlement_date`, `account_id`, `account_type`, `activity_type`, `activity_sub_type`, `symbol`, `currency`,
      `quantity`, `unit_price`, `commission`, `net_cash_amount`; then `:` + a 1-based occurrence index of that
      identical-content group within the file. `description`, `name` and `direction` are not in the hash (cosmetic).
      Length is 3 + 40 + 1 + digits, well inside the 64-character key limit. A readable `account|date|time|symbol|side|qty|price`
      key cannot fit 64 characters. **OWNER-INPUT:** key scheme (like L-19 E18).
    - Expected (testable without the hash value): re-uploading the same file is 46 DUPLICATE; changing line 5's
      `unit_price` changes its key (NEW, not CONFLICT) because price is in the content; the key of any row does not
      depend on its position in the file except through the occurrence index; all 46 keys are distinct; each matches
      `^[A-Za-z0-9._:-]{1,64}$`.
    - Known limit, stated plainly: a re-export that overlaps an earlier one dedupes only if the shared rows get the same
      occurrence index. Two identical rows split across two different files both get index 1 and the second is
      treated as a DUPLICATE of the first. **OWNER-INPUT:** accept.
15. **AC15 Identical rows are separate fills, and flagged (owner decision 2026-12-28).** A real export never contains
    a duplicate row, so two rows with identical content are two real fills, posted with distinct keys. The importer also
    flags them.
    - Input: lines 15 and 16, byte-identical: `2026-08-12,12:44:33,2026-08-13,DEMO-NR-001,Non-registered,Trade,BUY,...,NVDA,...,USD,10.0000,169.2500,0.00,-1692.50`.
    - Expected: both rows are NEW with keys equal except for the occurrence index (`...:1` and `...:2`); both are
      posted; re-uploading gives both DUPLICATE. The preview and the data checks show a warning with proposed rule id
      `IDENTICAL-ROWS-TREATED-AS-SEPARATE`, `securityId` NVDA, `lines` [15, 16], text naming the count and stating that
      the rows were counted as separate fills; its `amountMinor` is the extra cost counted, 169250 (cents of USD,
      10 x 169.25 = 1,692.50 USD; a currency-labelled figure, not CAD). The warning shape is the existing `warnings`
      array (`{ruleId, securityId, text, lines, amountMinor}`); the id and text are placeholders.
      **OWNER-INPUT (naming only; the decision itself is made).**
16. **AC16 Both outcomes reported for an affected holding.** For a holding with identical-row groups the report (holding
    explanation, data checks) gives the primary figures with every fill counted and the alternative figures as if each
    identical group were one fill.
    - Input: the demo file, NVDA (lines 7, 15, 16, 28, 29, 41), trade-date order.
    - Expected, arithmetic only on file rows, in USD before any FX, superficial-loss add-back or rounding rule:
      | | Primary (both fills) | Alternative (one fill) |
      | --- | --- | --- |
      | Cost of the two 2026-08-12 buys | 2 x 10 x 169.25 = 3,385.00 USD | 10 x 169.25 = 1,692.50 USD |
      | NVDA shares before the 2026-11-04 sale | 30 + 10 + 10 = 50 | 30 + 10 = 40 |
      | NVDA shares after selling 15 on 2026-11-04 | 35 | 25 |
      | Pool cost before that sale, excluding any superficial-loss add-back | 4,674.00 + 3,385.00 = 8,059.00 USD | 4,674.00 + 1,692.50 = 6,366.50 USD |
      | Average cost per share at that point (same exclusions) | 8,059.00 / 50 = 161.18 USD | 6,366.50 / 40 = 159.1625 USD (exact; reporting rounds only at the boundary) |
      The 4,674.00 is the 2026-04-20 repurchase (30 x 155.80) after the 2026-04-08 sale emptied the pool (AC17).
      The two columns are given for display; **the gain and ACB in CAD for the 2026-11-04 sale are not written here**:
      they depend on Bank of Canada rates (AC18), the superficial-loss add-back (AC17) and the rounding rule. QE derives
      them from the engine run and checks that primary and alternative differ, not their value, until the owner supplies
      a sourced figure. **ARITHMETIC / OWNER-INPUT** for any CAD value.
    - The alternative is shown as "if these rows were one fill" next to the primary; the primary is what is posted.
17. **AC17 Superficial-loss candidate (NVDA).** The file holds one sale at a loss, and a repurchase inside the window.
    - Input: line 41 BUY 30 @ 176.40 (2025-12-15, settle 2025-12-16); line 29 SELL 30 @ 150.25 (2026-04-08, settle
      2026-04-09, commission 0.05); line 28 BUY 30 @ 155.80 (2026-04-20, settle 2026-04-21). Later NVDA sale is line 7
      (2026-11-04), more than 30 days after the repurchase.
    - Expected, arithmetic from file rows: cost 30 x 176.40 = 5,292.00 USD; net proceeds 4,507.45 USD (line 29); loss
      before the rule 5,292.00 - 4,507.45 = 784.55 USD (**ARITHMETIC**, before FX). The repurchase is 12 days after the sale
      by trade date and 12 days by settlement date; 30 shares are held at the end of the 30-day period (no NVDA sale
      until 2026-11-04). So S = 30, P = 30, B = 30 and the rule shape is identical to L-07 AC1 (ACB-SLR Example #1,
      fixture `acb-slr-example1`: full repurchase denies the whole loss and the denied amount is added to the pool's ACB).
      By the L-07 AC6 formula (TAXTIPS quoting T.I. 2004-0073011E5), (least of S, P, B)/S x L = 30/30 x L, the whole loss.
      The pool after the 2026-04-20 buy has 30 shares; its ACB includes the add-back. The **CAD amounts** (loss, denied
      loss, add-back) are not asserted here: they need L-25 FX (AC18) and the owner-decided rounding order and add-back
      timing (`ROUND-BOUNDARY`, `SL-ADDBACK-TIMING`). **ARITHMETIC / OWNER-INPUT.**
    - Also expected: the tax-year report for 2026 has the 2026-04-09 sale with `superficialLossDeniedCents` > 0 and the
      allowed loss 0 (relational check, no figure). The window uses the tax date per AC9; both date bases give the same
      answer here.
    - Source: `docs/stories/L-07-superficial-loss.md` (AC1, AC6), `docs/tax-model.md`. No published example uses
      these numbers; none is invented. The other loss-making sale candidates in the file do not exist: every other SELL
      in the file is above its buy price (checked by arithmetic against the file; QE to confirm).
18. **AC18 USD trades need 2026 Bank of Canada rates.** The file's USD rows (AAPL, MSFT, NVDA, the two USD cash
    rows) fall between 2025-12-01 and 2026-12-17. Given the FX data covers those dates, then each USD trade converts at the
    trade-date rate (last earlier published day on a weekend or holiday; owner decision 2026-11-25, L-25).
    - Dependency: the shipped FX cache covers 2023-01-01 to 2025-12-31 (L-25 change notes). A parallel Dev task extends
      it to 2026-12-31. **This story's USD acceptance (AC16 in CAD, AC17 in CAD, 2026 tax-year USD rows) cannot pass
      until that task is merged.** Without it, USD rows after 2025-12-31 are refused with the existing missing-rate
      behaviour (no silent zero).
    - Input: line 5 (AAPL SELL, trade 2026-12-03, a Thursday) and line 14 (AAPL SELL 2026-08-21, Friday).
    - Expected: the explain step for each shows `rateDate` = the trade date (a published business day). The rate itself
      is read from the Bank of Canada data in the cache, not written here (the BA has not fetched 2026 rates).
19. **AC19 Whole file.** Given the demo file previewed, then: 46 rows read, 0 rejected, 46 NEW, plus the one AC15
    warning; confirmed, 46 activities posted; re-uploaded, 46 DUPLICATE and 0 posted. After confirmation the holdings
    after all rows are the positions below (both NVDA fills counted).
    - Positions (ARITHMETIC; buys minus sells by file rows): AAPL 20 + 8 - 10 - 8 - 5 = 5; MSFT 10 - 4 + 3.5 = 9.5;
      NVDA 30 - 30 + 30 + 10 + 10 - 15 = 35; SHOP 30 + 15 + 10 - 20 - 15 = 20; TD 25 + 15 - 15 = 25; RY 20 + 10 - 12 = 18;
      VFV 30 - 12 + 10 - 8 = 20; XEQT 75 + 12.375 + 25 - 10 = 102.375.

## Out of scope

- Real Wealthsimple exports and any claim about real layouts (B1/B2 stay open); this format is the owner's synthetic demo.
- Registered accounts (TFSA, RRSP, others): rejected, AC12.
- Options, corporate actions, stock splits, transfers (TRANSFER_IN and C33), interest, fees, FX conversion rows.
- Foreign withholding tax and foreign tax credit (AC10).
- Contribution-room tracking, cash-balance checks.
- Any CAD tax value not taken from a published example (AC16, AC17).

## Needs owner decision

- **Decided 2026-12-28 (recorded, no longer open):** identical rows are separate fills via the occurrence-index key,
  are flagged (AC15) and the report gives both outcomes (AC16).
- Idempotency key scheme and its cross-file limit (AC14).
- Tie-break of same-date rows by `transaction_time` instead of row order (AC13; amends C4).
- Warning rule id `IDENTICAL-ROWS-TREATED-AS-SEPARATE` and wording (AC15); new codes `NET_CASH_MISMATCH` and
  `BUY_QUANTITY_NOT_POSITIVE` (AC6, AC7).
- Dividend net of withholding recorded as net only; `CONTRIBUTION` ignored beyond the description (AC10, AC11).
- Tax-judgment items, each already an owner decision: trade versus settlement date (C7, AC9), superficial-loss rounding
  order and add-back timing (`ROUND-BOUNDARY`, `SL-ADDBACK-TIMING`, AC17), `SL-MULTI` (not triggered here: one
  sale, one repurchase).
- Approval beyond the 14-story cap.

## Test map (QE fills)

| AC | Test |
| --- | --- |
| AC1 | `tests/spec/.../L29WsStyleSpec.kt` › "L-29 AC1: ..." |

## Change notes (Dev fills)

- Dependency: the FX data extension to 2026-12-31 (parallel Dev task) must land before the USD parts of AC16 to AC18.
