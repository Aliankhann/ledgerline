# L-21 Year carry-forward: apply net capital losses to other years

**Status:** Draft
**Day:** N · **Branch:** `L-21-year-carry-forward` · **Round:** 0 / 3

## Story

As a _self-directed investor_, I want the tax-year view to show a net capital loss from one year and how much of it is
applied against taxable capital gains in later years, so that I can see what loss remains to carry forward. As a
_reviewing engineer_, I want the carried amount to be derived from the same replay as L-18, with no stored balance that
could drift from the ledger.

## Why it matters

L-18 shows each year alone and lists carry-forward as "Not included" (`L-18-your-tax-year.md`, Out of scope). A year with
a net loss then looks like a dead end. Evidence that investors want this screen specifically is thin: the BA found no
sourced quote and does not invent one; see [`docs/problem/evidence.md`](../problem/evidence.md) for the calculation-burden
claims (E-36, E-37, as reported by the owner's LLM, not re-fetched). Rule source, fetched 2026-12-28 (through a
summarising fetch tool, so the owner or QE must still read the page itself before any AC is tested): Canada.ca page titled
"Capital losses", https://www.canada.ca/en/revenue-agency/services/tax/individuals/topics/about-your-tax-return/tax-return/completing-a-tax-return/personal-income/line-12700-capital-gains/capital-losses-deductions.html
The page (as retrieved, tax year 2025 wording) says: "You can use a net capital loss to reduce your taxable capital gain in
any of the three previous years or in any future year"; its table gives "Carry back: three years", "Carry forward:
indefinitely", and the annual deduction as "Limited to taxable capital gains in the year". **Not found in the retrieved
text, therefore unverified:** the 1/2 inclusion rate applied to the carried amount (AC1, AC2), Form T1A (AC5), and the
order in which losses are applied.

## Acceptance criteria

No published worked example with dollar figures was found. Amounts below marked **ARITHMETIC** are computed from the rule
as stated above and from the CRA XYZ fixture; they are test inputs, not tax claims, and every one needs owner
confirmation (OWNER-INPUT) before it becomes a test. Endpoint paths are proposals.

1. **AC1 Net loss year yields a carryable amount.**
   - Input: taxpayer with one sale in 2024 whose reported gain is `-100000` cents (a loss of 1,000.00) and no gains
     that year; `GET /v1/tax-year/{taxpayer}/2024`.
   - Expected: net `-100000`, taxable capital gain `0` (L-18 AC3 rule), and a new field `netCapitalLossCents` `50000`
     (the loss at the 1/2 inclusion rate). ARITHMETIC; OWNER-INPUT: whether the carryable figure is the full loss or the
     allowable (1/2) part. Source for the rule: CRA page above.
2. **AC2 Loss applied against a later gain.**
   - Input: AC1's 2024 loss plus the CRA XYZ sale in 2025 (taxable capital gain `122000` cents, fixture
     `cra-xyz-gain.properties`, CRA "taxable portion $1,220"), `GET .../2025`.
   - Expected: `lossAppliedCents` `50000`, taxable capital gain after loss `72000`, `lossRemainingCents` `0`.
     ARITHMETIC (122000 - 50000). OWNER-INPUT: confirm order and that the figure is shown separately from L-18's
     `taxableCapitalGainCents`, which must not change.
3. **AC3 Loss larger than the gain leaves a remainder.**
   - Input: a 2024 allowable loss of `50000` and a 2025 taxable gain of `20000` (any synthetic sale; no source needed for
     the gain amount, it is a chosen input).
   - Expected: applied `20000`, remaining `30000`, carried to 2026. Arithmetic only.
4. **AC4 No gain, nothing applied.** A year with net `0` or negative applies nothing and adds its own loss to the
   remaining balance; the balance after two loss years is the sum of both (inputs `50000` and `20000` give `70000`).
5. **AC5 Carry-back is not computed.** The response lists carry-back as "Not included" with the same wording style as
   L-18 and offers no figure. Source: CRA page above says a loss can be carried back three years ("Carry back: three
   years"); the Form T1A requirement is UNVERIFIED (not in the retrieved text; OWNER-INPUT). This story does not model it.
6. **AC6 Derived, not stored (invariants 3, 5, 6).** Replaying the same activities in a different arrival order, or twice,
   gives byte-identical carry figures; no new table, no `UPDATE`. A late correction to 2024 changes the 2025 applied
   figure on the next request.
7. **AC7 Years with no data.** A taxpayer whose first year is 2025 shows opening loss `0`. Unknown taxpayer: 404 as L-18.
   A year before any activity returns 200 with zeros, not an error.
8. **AC8 Money is integer cents** and no floating point appears in the response or the UI (invariant 8); odd-cent halves
   follow whatever the owner decides for L-18 AC3, no separate rule here.
9. **AC9 UI.** The "Your year" tab shows, below the totals, opening loss, applied, remaining. Verified with
   `npm run typecheck && npm run build` plus a component test (QE picks the tool).

## Out of scope

- Carry-back and Form T1A, capital gains reserve, lifetime capital gains exemption, tax payable, marginal rates.
- Adjusting an old loss for a change in the inclusion rate between years (the Finance page on the 2024 inclusion-rate
  proposal speaks of it; L-18 fixes the rate at 1/2 for every year). If the owner wants per-year rates, that is a new story.
- Allowable business investment losses, capital losses on listed personal property, losses of a corporation or trust.
- Loss carry-forward across taxpayers; any filing or export.
- Over the 14-story cap (story 21): needs explicit owner approval.

## Needs owner decision

- **Tax judgment: what is carried** (full net loss or its allowable half), and the exact application order. No published
  worked example was found; none may be invented.
- **Tax judgment: inclusion rate across years.** Same as L-18 (1/2 always) or a per-year table.
- **Tax judgment: first year.** Carry from the earliest year with data only; losses before the data are unknown and the
  UI must say so (the BA proposes a visible "opening balance not known" note).
- **Tax judgment: carry-back** stays out (confirm).
- OWNER-INPUT: field names and labels above are proposals.

## Test map (QE fills)

| AC | Test |
| --- | --- |
| AC1 | `tests/spec/.../L21Spec.kt` › "L-21 AC1: …" |

## Change notes (Dev fills)

- …
