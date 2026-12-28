# L-22 What-if checker: preview a sale without posting it

**Status:** Draft
**Day:** N · **Branch:** `L-22-what-if-checker` · **Round:** 0 / 3

## Story

As a _self-directed investor_, I want to type a hypothetical sale (security, shares, price, date) and see the gain or
loss, whether the superficial-loss rule would deny any of it, and the effect on the year's totals, so that I can decide
before I trade. As a _reviewing engineer_, I want the answer to come from the same replay as the real figures, with
nothing written to the ledger.

## Why it matters

Every view so far looks backward. A what-if reuses the engine to answer a planning question and shows that the replay is
a pure function of the activities (invariant 5). Evidence that investors want this specific feature is thin; the BA found
no sourced quote and does not invent one. See [`docs/problem/evidence.md`](../problem/evidence.md) for the
calculation-burden claims (E-36, E-37, as reported by the owner's LLM, not re-fetched).

## Acceptance criteria

All expected values reuse existing fixtures or are arithmetic on chosen inputs. No new tax rule. Endpoint
`POST /v1/what-if/{taxpayer}` is a proposal (it is a POST only because it carries a body; it writes nothing).

1. **AC1 A hypothetical sale reproduces the CRA XYZ gain.**
   - Input: the CRA XYZ buy (fixture `cra-xyz-gain.properties`, 400 shares, ACB 4,000.00) is in the ledger; body
     `{"securityId":"SYN-CRA-XYZ","quantity":"400","amount":"6500.00","commission":"60.00","effectiveDate":"2025-03-13"}`.
   - Expected: gainCents `244000`, acbSoldCents `400000`, proceedsCents `650000`, outlaysCents `6000`,
     superficialLossDeniedCents `0`.
   - Source: fixture `t2.expected.gain.cents=244000` (CRA "XYZ" worked example, 6,500 - 60 - 4,000 = 2,440).
2. **AC2 Nothing is written.** After any number of calls, ledger entry count, activity count, outbox rows and the replay
   output hash equal their values before (invariants 3 and 5). No idempotency key is consumed. Input: AC1 sent three
   times; expected: identical bodies and an unchanged hash.
3. **AC3 Over-sell is refused with a reason, never clipped (invariant 7).**
   - Input: AC1 data, body quantity `401`.
   - Expected: HTTP 422, `{"code":"NEGATIVE_SHARES"|"OVERSELL"...}` naming the shares held (`400`) at that date. The exact
     code is OWNER-INPUT: Dev picks one the pool already uses (`Rejection`), and QE asserts it.
4. **AC4 Superficial-loss warning.**
   - Input: the fixture `cra-ti-2004-0073011e5-partial-sl.properties` history (S=50, P=20, B=20) and a hypothetical sale
     at a loss that falls in the same 61-day window with the same repurchase.
   - Expected: `superficialLossDeniedCents > 0`, a note naming `SL-PARTIAL`, and `denied x 50 = lossBeforeRule x 20`.
     Only the ratio is asserted, as in L-18 AC4; the fixture's dollar amounts are test assumptions.
   - Source: TI 2004-0073011E5 as cited in the fixture (third-party host; the caveat in the fixture applies).
5. **AC5 Effect on the year.** Response includes the year's totals before and after, and their difference. Input: the
   AC1 data with no other 2025 sales. Expected: before `net 0`, after `net 244000`, taxable after `122000` (the CRA "taxable
   portion $1,220" in the fixture header, same as L-18 AC2).
6. **AC6 Future-dated and pre-history sales.** A date before the first buy gives 422 (no shares held that day); a date after
   the last activity is allowed. A later real activity does not change an earlier what-if response already given.
7. **AC7 Multiple what-ifs do not stack.** Two requests in sequence each see only the real ledger, not each other.
   Input: two sales of 300 shares each on the AC1 ledger; expected: both succeed with the same per-share ACB, and neither
   response mentions the other. (A basket of sales is out of scope.)
8. **AC8 Bad input.** Missing field, negative or non-numeric quantity or amount, bad date: 422 with the same
   `{code, field}` shape as `POST /v1/activities` (L-01 codes). Unknown taxpayer: 404. Money and shares are decimal
   strings, never floats (invariant 8).
9. **AC9 USD sales** are converted at the Bank of Canada trade-date rate as L-25; a date outside the shipped rate range is
   refused, not guessed.
10. **AC10 UI.** A "What if" form on the Holdings or Your year tab with the fields above and a result card; nothing is
    stored; a visible label "This is not posted". Verified with `npm run typecheck && npm run build` plus a component test.

## Out of scope

- Posting the hypothetical sale (the user would import the real activity afterwards).
- Tax payable, marginal rates, optimal-lot suggestions, tax-loss-harvesting advice, any recommendation to trade.
- Baskets of several hypothetical trades, hypothetical buys, hypothetical dividends or ROC.
- Registered accounts; carry-forward effects (that is L-21).
- Using live prices or any market data feed.
- Over the 14-story cap (story 22): needs explicit owner approval.

## Source check (2026-12-28)

CRA, Canada.ca page "Capital losses" (URL in L-21), retrieved through a summarising fetch tool, says only that a superficial
loss cannot be deducted in the year and can usually be added to the cost base of the replacement property. It does **not**,
in the retrieved text, state the 30-day before/after window or the partial-loss ratio. Those details in AC4 and below rest on
the fixture's cited technical interpretation (TI 2004-0073011E5, third-party host) and on `docs/tax-model.md`; treat them as
UNVERIFIED against the CRA page until the owner confirms. Output of this story is a preview under a simplified model, not tax advice.

## Needs owner decision

- **Tax judgment: superficial-loss look-ahead.** A what-if sale at a loss is denied only if a repurchase already exists in
  the window. A repurchase that the user has not made yet cannot be known; the UI should say the sale may be denied
  if the user buys identical property within 30 days after. The BA found no CRA worked example for this planning case;
  the wording is a proposal for the owner.
- **Tax judgment: tax date.** The what-if uses `effectiveDate` plus an optional `settlementDate` and the repo's tax-date
  rule (settlement, else effective); the owner has not confirmed the settlement-date convention (see L-18).
- Error code for an over-sell (AC3) and the route name are proposals.
- Whether this exposes a write-adjacent POST endpoint at all, or is built as a GET with query parameters.

## Test map (QE fills)

| AC | Test |
| --- | --- |
| AC1 | `tests/spec/.../L22Spec.kt` › "L-22 AC1: …" |

## Change notes (Dev fills)

- …
