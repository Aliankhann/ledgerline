# UI and API spec: the identical-rows flag

**Status:** Draft proposal (BA, 2026-12-30). Not built, not approved. Field names are proposals for Dev and the owner.
Origin: owner decision 2026-12-28, recorded in [`stories/L-29-wealthsimple-style-csv-adapter.md`](stories/L-29-wealthsimple-style-csv-adapter.md)
(AC15 and AC16): two rows with identical content are two real fills, posted separately, flagged, and the report shows
the outcome both ways. The warning id `IDENTICAL-ROWS-TREATED-AS-SEPARATE` already exists in `app/.../ImportPreview.kt`.

No tax value is written below. Every number is arithmetic on the demo file's rows (NVDA, lines 15 and 16: 10 shares at
169.25 USD, twice). Anything in CAD, any ACB and any gain comes from the engine and is shown as "from the engine".

## 1. Preview and Data checks: a warning card

Where: the upload preview (`POST /v1/imports/preview` response `warnings`) and the Data checks tab (existing warning list).
It reuses the existing warning card; only its tone and wording are specified here.

- Style: a **warning** card (amber), not an error. The rows are accepted; nothing is blocked.
- Title: "Identical rows counted as separate fills".
- Body (proposal): "Lines 15 and 16 of NVDA are identical. They were counted as 2 separate fills (extra cost counted:
  1,692.50 USD). If they are really one fill, your cost and share count are too high."
- Detail line: the line numbers, taken from `lines` in the warning; the security from `securityId`.
- Link: "See both outcomes" opens the NVDA holding explanation (section 2). Shown only after the rows are posted; in the
  preview it is a plain note.
- Count: one card per identical group, so two groups of the same security give two cards.
- Example data (L-29 AC15): `ruleId` `IDENTICAL-ROWS-TREATED-AS-SEPARATE`, `securityId` `NVDA`, `lines` [15, 16],
  `amountMinor` 169250. 10 x 169.25 = 1,692.50 USD, so 169250 is **USD cents, not CAD cents**.

API gap: `amountMinor` on every other warning is CAD cents, so a USD figure in the same field is ambiguous. Proposal:
an optional warning field `amountCurrency` (string, for example `"USD"`); absent means CAD, so existing consumers and
tests are unchanged. The UI must not add a USD warning amount to a CAD total.

## 2. Holding explanation: a banner with two columns

Where: the holding explanation panel (`/explain`), above the steps timeline, shown only when the holding has at least
one identical-row group. One banner per holding; if there are several groups, the figures cover all of them together.

Layout, two columns, same rows in each:

| Row | Both fills counted (used) | One fill (if the rows were a duplicate) |
| --- | --- | --- |
| Shares in the holding | 35 | 25 |
| Cost of the identical fills, trade currency | 3,385.00 USD | 1,692.50 USD |
| Cost of the identical fills, CAD | from the engine | from the engine |
| ACB of the holding | from the engine | from the engine |

- The left column is what the ledger and every report use today; it is labelled "(used)". The right column is a
  what-if and is labelled "if the rows were a duplicate". Never present the right column as the answer.
- Rows: share counts 35 and 25 are L-29 AC16 / AC19 arithmetic (NVDA after every row in the file, minus the 15 shares sold
  on 2026-11-04). The two USD costs are 2 x 10 x 169.25 = 3,385.00 and 10 x 169.25 = 1,692.50. CAD cost and ACB
  use the Bank of Canada trade-date rate (ADR 0008), the superficial-loss add-back and the rounding rule, so they are
  not written here; QE checks only that the two columns differ.
- A line under the banner: "Both columns are computed from your file. Ledgerline cannot tell which is right; check your
  broker statement." (wording is a proposal; the owner approves).
- Money format: trade-currency amounts show their currency code; CAD amounts show "CAD" or the existing `$` convention of
  the panel. Never show an unlabelled USD amount.
- Steps timeline: the two identical fills stay two separate steps (they have different entry ids). Each carries a small
  tag "identical to line 15" or similar, from `lines`.

## 3. API fields (proposal, to add to `docs/api.md`, "Gaps for the frontend")

Existing JSON style: camelCase; integer fields end `Cents` (CAD) or `Minor` (the amount's own currency) or `Units`
(shares); ids are numbers; null for "not applicable"; nested objects as in `fx` and `superficialLoss`.

Add to the `/explain` 200 body one nullable field:

```
identicalRows: null | {
  groups: [{ lines: number[], entryIds: number[], count: number, tradeCurrency: string,
             extraCostMinor: number }],          // extra cost counted, in tradeCurrency minor units
  used:        { sharesUnits, costMinor, costCadCents, acbCents },
  alternative: { sharesUnits, costMinor, costCadCents, acbCents }
}
```

- `identicalRows` is `null` when the holding has no identical group (existing responses are unchanged).
- `used` is what the ledger holds. `alternative` is the same replay with the second and later rows of every group
  dropped, computed by `calc/`; the UI does no arithmetic (L-11 rule).
- `costMinor` is the cost of the identical fills in `tradeCurrency` minor units (NVDA example: used 338500, alternative
  169250, USD cents); `costCadCents` and `acbCents` are CAD cents from the engine. `sharesUnits` is the whole holding.
- `groups[].lines` are the physical line numbers of the import (as in the preview warning); `entryIds` are the posted
  ledger entries, so the UI can link to them (L-30).

Add to the preview warning object one optional field: `amountCurrency` (section 1). Optionally `groups` could also
ride on the preview warning, but the alternative outcome needs posted data and is therefore only on `/explain`.

Open points for the owner or Dev, not decided here:

1. Whether `alternative` also appears in the tax-year rows (a gain depends on it); L-29 AC16 asks for both outcomes in
   "holding explanation, data checks" only.
2. Whether the data is derived at read time (no new storage; the ledger does not mark rows as identical) or stored.
   The warning is derived from file text at import, and the file text is not kept, so a holding explanation can only know
   about identical rows if the key's occurrence index (`...:2` and above, L-29 AC14) is used. That inference is the BA's
   reading of AC14, not checked against code.
3. Wording of the card, the banner and the footnote.
