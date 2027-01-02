# HTTP API contract (for the frontend)

Read from the Ktor routes in `app/src/main/kotlin/dev/ledgerline/app/` at `l-finish` 3c65eef, and from `ui/src/`. Labels:
**[read]** taken from code or a fixture; **[inferred]** worked out from code but not checked by a test or a running service.
No route was called against a running stack for this document. The only module routes are in `app/`; `ledger/`, `calc/`
and `ingest/` define no routes (grep for `get(`, `post(`, `route(` found none there).

## Conventions

- **Auth and headers [read]:** none. There is no authentication, no API key, no `Idempotency-Key` header (the key is a
  body field). No custom headers are required or returned.
- **Base URL [read]:** service on `localhost:8080`. The UI calls `/api/...`; the Vite proxy strips `/api` (see Gaps).
- **Content types [read]:** JSON responses are `application/json` (written with `respondText`, so no charset
  negotiation beyond Ktor's default). Request bodies are read as raw text; no `Content-Type` check was found
  **[inferred]**: a client may send `application/json` for activities and `text/csv` for imports.
- **Money [read]:** integers only. Fields ending `Cents` are CAD cents; `Units` are fixed-point share units (10^-6
  **[inferred]** from `400000000` units for 400 shares in the L-18 fixture, so check `core/Scale` before relying on it).
  `amountMinor` on reasons is cents.
- **Two error shapes [read]:** most routes answer `{"code": "...", ...}` (ingestion, imports). The tax-year routes answer
  `{"error": "...", "message": "..."}` on 422, and **plain text** on 400 and 404. The explain route answers plain text on
  404 and 400. A client must branch on route. `ui/src/api.ts` already types the 422 case as `ApiRefusal`.
- **Validation order [read]:** body size is checked first (413), then JSON shape (400), then field rules (422).

## Route index

| Method | Path | Story | UI caller |
| --- | --- | --- | --- |
| GET | `/health` | scaffold | `App.tsx:42` |
| POST | `/v1/activities` | L-02 | none |
| GET | `/v1/activities/{idempotencyKey}` | L-02 | none |
| GET | `/v1/entries/{entryId}` | L-30 | none |
| POST | `/v1/imports` | L-02 | none (UI uses preview/confirm) |
| POST | `/v1/imports/preview` | L-20 | `Upload.tsx:106` |
| POST | `/v1/imports/confirm` | L-20 | `Upload.tsx:162` |
| GET | `/v1/holdings/{taxpayer}/acb-vs-book` | L-11 | `useTaxpayerData.ts:43` |
| GET | `/v1/holdings/{taxpayer}/{security}/explain` | L-17 | `ExplainPanel.tsx:86`, `AcbVsBook.tsx:34` |
| GET | `/v1/taxpayers/{taxpayer}/identical-rows` | L-29 | `identical.ts` (`useIdenticalRows`) |
| GET | `/v1/tax-year/{taxpayer}` | L-18 | `useTaxpayerData.ts:50` |
| GET | `/v1/tax-year/{taxpayer}/{year}` | L-18 | `api.ts:53` (`fetchYear`) |
| GET | `/v1/tax-year/{taxpayer}/{year}.csv` | L-18 | `YourYear.tsx:49` (link) |

All are wired in `Main.kt:113-126` **[read]**; `module()` (`Main.kt:148`) installs JSON content negotiation and `/health`.

## GET /health [read]

- 200 `{"status":"ok","modules":["core","ledger","calc","ingest"]}`. Module names are from each module's `Module.NAME`
  **[inferred]**: the exact strings were not read. The UI only checks that the call succeeds.

## POST /v1/activities (post one activity) [read]

Body: JSON object, camelCase keys; each maps to a canonical CSV column (`taxpayerId` -> `taxpayer_id`). Columns
(`CanonicalCsv.COLUMNS`): `idempotencyKey`, `taxpayerId`, `accountId`, `accountType`, `activityType`, `effectiveDate`,
`settlementDate`, `securityId`, `quantity`, `currency`, `amount`, `commission`, `counterCurrency`, `counterAmount`,
`description`. Unknown keys are ignored; `null` is treated as empty.

- **Send amounts and quantities as JSON strings** (`"3012.50"`). A JSON number is accepted but is parsed from its raw
  text, never as a double; objects and arrays fail with 422.
- Key rule: `idempotencyKey` matches `^[A-Za-z0-9._:-]{1,64}$`. Dates `YYYY-MM-DD`. `accountType` e.g. `NON_REGISTERED`
  (the enum list is `core.AccountType`; not all values read). `activityType` values seen in fixtures: `DEPOSIT`, `BUY`,
  `FX_CONVERSION`; others live in `core.ActivityType` **[not read]**.
- Max body 4 MiB.

Example (fields from `tests/fixtures/l01/ac1_valid.csv` line 3; the JSON form is **[inferred]** from `parseBody`):

```json
{"idempotencyKey":"TP-0001-2025-0002","taxpayerId":"TP-0001","accountId":"TP-0001-NR1","accountType":"NON_REGISTERED",
 "activityType":"BUY","effectiveDate":"2025-01-07","settlementDate":"2025-01-08","securityId":"SYN-AAA",
 "quantity":"100","currency":"CAD","amount":"3012.50","commission":"4.95"}
```

Responses:

| Status | Body | When |
| --- | --- | --- |
| 201 | `{"activityId":..,"entryId":..,"alreadyExisted":false}` | new activity posted |
| 200 | same, `"alreadyExisted":true` | same key, same payload (idempotent replay, nothing changes) |
| 409 | `{"code":"IDEMPOTENCY_KEY_MISMATCH","idempotencyKey":"..."}` | same key, different payload |
| 400 | `{"code":"MALFORMED_JSON","field":""}` | not a JSON object, bad JSON, or nesting deeper than 32 |
| 413 | `{"code":"PAYLOAD_TOO_LARGE","field":""}` | body over 4 MiB |
| 422 | `{"code":"...","field":"..."}` | a field rule or a ledger refusal |

422 codes seen in `ingest` (**[read]**, from `CanonicalCsv`): `MISSING_FIELD`, `INVALID_IDEMPOTENCY_KEY`,
`INVALID_CHARACTER`, `UNKNOWN_ACCOUNT_TYPE`, `UNKNOWN_ACTIVITY_TYPE`, `INVALID_COUNTER_CURRENCY`, `INVALID_DATE`,
`INVALID_NUMBER`, `NEGATIVE_AMOUNT`. Ledger refusals seen in `ledger/Entries.kt`: `ZERO_AMOUNT`, `UNBALANCED`,
`NEGATIVE_SHARES`, `UNKNOWN_ENTRY`, `ALREADY_REVERSED`, `REVERSAL_OF_REVERSAL`; `EVENT_TOO_LARGE` is named in the status
log. Which of these reach this route was **not** traced **[inferred]**; treat the list as open.

**Idempotency [read]:** the key plus a payload hash decide. Re-posting is safe: 200 with `alreadyExisted:true`. A key
reused with a different payload is never overwritten (409). A client may retry any timeout without checking first.

## GET /v1/activities/{idempotencyKey} [read]

- 200 `{"idempotencyKey","activityId","entryId","amount":"3012.50","recordedAt":"<ISO instant>"}`. `amount` is a string
  with money decimals; only that field of the activity is returned (no type, date or security).
- 404 `{"code":"NOT_FOUND"}` for an unknown key and for a key that breaks the key pattern (no database call).

## GET /v1/entries/{entryId} [read]

- 200 `{"entryId","idempotencyKey","effectiveDate","sourceSeq","state":"POSTED"|"REVERSED","reversesEntryId",
  "reversedByEntryId","activity","lines"}`. `activity` is null for a reversal entry, else `{activityId, activityType,
  taxpayerId, accountId, settlementDate, securityId}`. `lines` are `{lineNo, account, unit, side, amount}` in line order;
  `amount` is an integer in the unit's own scale (cents, or share units for `SEC:` units). Read only (SELECTs).
- 404 `{"code":"ENTRY_NOT_FOUND"}` for an unknown id and for an id that is not a positive `Long` in ASCII digits (no
  database call). OWNER-INPUT: 404 versus 400 is the owner's call (L-30 AC6).

## POST /v1/imports (post a canonical CSV in one call) [read]

Body: canonical CSV text (header + rows, see `tests/fixtures/l01/ac1_valid.csv`). Max 32 MiB (413 `PAYLOAD_TOO_LARGE`).
Always 200 for a readable body, even when rows fail:

```json
{"posted":2,"duplicates":0,
 "rejected":[{"line":4,"code":"INVALID_DATE","field":"effective_date","message":"..."}],
 "fileErrors":[{"code":"...","message":"...","column":"..."}]}
```

(shape **[read]**; the values are illustrative **[inferred]**). `line` is the 1-based physical line. Rows are posted one by
one; a rejected row does not stop the others. Re-posting the same file posts 0 and counts the rows as `duplicates`
**[inferred]** from the L-02 story. The UI does not call this route.

## POST /v1/imports/preview (dry run, writes nothing) [read]

Query (optional, for Broker B files that carry no taxpayer): `taxpayer`, `accountType` (a value of `AccountType`).
`accountType` set but invalid -> 400 `{"code":"INVALID_ACCOUNT_TYPE"}`. `taxpayer` with no `accountType` is also 400, except for a WS-style file (L-29), which takes `taxpayer` alone.
Body: raw CSV text, max 32 MiB. The format is detected from the header (`format`: canonical or Broker B; enum names in
`ingest/BrokerFormats.kt` **[not read]**).

200 body:

```
fileSha256: string        // hash of the exact text; send it back to confirm
format: string | null
rowsRead, new, duplicates, conflicts, rejected: number
rows: [{line, key, type, date, status: NEW|DUPLICATE|CONFLICT|REJECTED, code, field, message}]  // code/field/message nullable
warnings: [{ruleId, securityId, text, lines: number[], amountMinor}]
fileErrors: [{code, message, column}]
```

Status meanings **[inferred]**: NEW would be posted; DUPLICATE is already in the ledger with the same payload; CONFLICT
is the same key with a different payload; REJECTED fails a field rule.

## POST /v1/imports/confirm [read]

Query: `fileSha256` (required, else 400 `MISSING_FILE_SHA256`); `previewNew` optional comma list of line numbers the
client saw as NEW (non-integers -> 400 `INVALID_PREVIEW_NEW`); `taxpayer`, `accountType` as for preview.
Body: the **same file text again**. The server keeps no preview (stateless, OWNER-INPUT L-20).

- 409 `{"code":"PREVIEW_MISMATCH"}` when the hash of the body differs from `fileSha256`.
- 200: all preview fields (`fileSha256`, `rows`, ... re-evaluated against the current ledger) plus
  `posted` (rows newly posted), `changedSincePreview` (bool, true only when `previewNew` was sent and differs), and
  `changedRows: [{line, previewStatus:"NEW", status}]` (lines the client expected NEW that are no longer NEW).
- 413 as above.

**Idempotency [read]:** confirm re-evaluates, so confirming twice posts the second time 0 new rows (they are now
duplicates) **[inferred]**. Per-row, not all-or-nothing.

## GET /v1/holdings/{taxpayer}/acb-vs-book [read]

No query. Taxpayers with no pools return 200 with `holdings: []` (not 404). Only securities that appear in the book-value
file (`BOOK_VALUE_CSV`, header `security_id,book_value`) or have a warning are listed **[inferred]** from
`BookValueComparison.compareAll`; the status log says pools without a book value are hidden (open owner question).

```
{ taxpayerId, currency:"CAD",
  holdings:[{ securityId, bookValueCents: number|null, acbCents, differenceCents: number|null,
              reasons:[{ruleId, text, entryIds:number[], amountMinor}] }] }
```

(`ui/src/api.ts` types match: `BookView`, `Holding`, `Reason`.) A null book value means no book value was given.

**Reasons (B-048):** when served from stored activities (the live service), the `reasons` of a row that has a book value are
exactly those of `GET .../{security}/explain` for the same holding: same `ruleId`, `amountMinor` and order (for example
`FX-HISTORICAL`, `SL-ADDBACK-TARGET`, `COMMISSION-NOT-IN-BOOK` for `SYN-DEMO`, summing to +72680). Rows without a book value
keep the plain `compareAll` reasons (data-gap warnings). The pool-only `acbVsBookModule` overloads have no activities and
keep the unrefined reasons (`COST-BUY-COMMISSION`, `UNEXPLAINED`).

## GET /v1/taxpayers/{taxpayer}/identical-rows [read]

- Always 200 (an unknown taxpayer gives an empty list), so the UI can call it on page load without a 404. SELECT-only.
- Body: `{items: [{securityId, identicalRows}]}`; `identicalRows` has the same shape as on `/explain`. Only securities
  with an identical-rows group are listed.

## GET /v1/holdings/{taxpayer}/{security}/explain [read]

- 404 text/plain `No holding {security} for taxpayer {taxpayer}`.
- 400 text/plain `Bad book value file: ...` (server configuration error, not the client's).
- 200:

```
{ taxpayerId, securityId, currency:"CAD", bookValueCents: number|null, acbCents, differenceCents: number|null,
  status: string, fullyExplained: bool, adjustmentCount, unexplainedCents,
  steps:[{ entryId, activityId, idempotencyKey, taxDate:"YYYY-MM-DD", type, ruleIds:string[],
           sharesDeltaUnits, costDeltaCents, runningSharesUnits, runningAcbCents,
           fx: null | {currency, originalMinor, rateScaled, rateDate, cadCents},
           superficialLoss: null | {saleEntryId, targetEntryIds:number[], lossCents, deniedCents, addBackCents} }],
  reasons:[{ruleId, text, entryIds, amountMinor}] }
```

`status` values are `e.status.name` **[enum not read]**. Demo values for `SYN-DEMO` (book $8,420.00, +$726.80, three
adjustments) are in `docs/status.md`.

## GET /v1/tax-year/{taxpayer} [read]

200 `{"taxpayerId":"TP-0001","years":[2025]}` (years with at least one row; order **[not read]**, the UI sorts for
display). 404 text/plain `Unknown taxpayer: {taxpayer}` when the taxpayer has no activities. 422 `AMOUNT_OUT_OF_RANGE`.

## GET /v1/tax-year/{taxpayer}/{year} and /{year}.csv [read]

- `year` is 1 to 4 digits, not `0`; else 400 text/plain `year must be a number from 1 to 9999: '<raw>'`.
- 404 unknown taxpayer (text/plain). 422 `{"error":"AMOUNT_OUT_OF_RANGE","message":"..."}` for an amount beyond the
  integer range; the UI shows this as a refusal, not a crash.
- 200 JSON:

```
{ taxpayerId, year, currency:"CAD",
  rows:[{ activityId, currency, taxDate, securityId, kind, sequence, sharesUnits, proceedsCents, outlaysCents,
          acbSoldCents, gainCents, superficialLossDeniedCents, notes:string[], ruleIds:string[],
          entryIds:number[], substituteEntryIds:number[] }],
  totals:{ gainsCents, lossesCents, netCents, taxableCapitalGainCents, superficialLossesDeniedCents },
  warnings:[{ruleId, text, entryIds, amountMinor}] }
```

- 200 CSV (`text/csv`): same rows; money in cents (OWNER-INPUT L-18); column list in `csvOf` **[not read]**.
- Example from the CRA "XYZ" fixture (`tests/fixtures/cra/cra-xyz-gain.properties`, as cited in
  `docs/stories/L-18-your-tax-year.md` AC1): one row, taxDate `2025-03-13`, securityId `SYN-CRA-XYZ`, sharesUnits
  `400000000`, proceedsCents `650000`, outlaysCents `6000`, acbSoldCents `400000`, gainCents `244000`,
  superficialLossDeniedCents `0`; totals gainsCents `244000`, lossesCents `0`, netCents `244000`,
  taxableCapitalGainCents `122000` (AC2 expectation; the code truncates odd cents, OWNER-INPUT).
- Non-CAD rows: with FX wired (L-25, it is in `Main.kt:126`) USD sales are converted at the Bank of Canada trade-date
  rate **[inferred]**; the `currency` field on a row is still present. `ui/src/api.ts` marks `currency` optional.
- Read-only. Safe to retry.

## Gaps for the frontend

**Missing endpoints (nothing exists for these):**

- No list of taxpayers (the UI must be told the id; `useTaxpayerData` takes it from a field) and no list of holdings
  independent of the book-value file (pools with no book value are hidden).
- No GET for the stored activities of a taxpayer (only one by key, with only the amount), so the UI cannot show the
  ledger or a trade list apart from `/explain` steps.
- No reversal or correction route (L-04 exists in `ledger/` but is not exposed over HTTP).
- No what-if route and no carry-forward route (L-21, L-22 are drafts).
- **Proposed, not built (L-28 draft):** `GET /v1/audit-report/{taxpayer}/{year}` (JSON) and `.../{year}.csv`, sent as an
  attachment. JSON `header` carries `taxpayerId`, `taxYear`, `ruleSetId` (`CA-ITA-2026.1`), `replayHash`, `inputs`, `flags`;
  then `dispositions` (entries used, `acbBefore`/`acbAfter`, structured `fx`, `superficialLoss`, commission fields,
  `recompute` lines), `holdings` (L-17 reasons) and `totals`. Missing today: ACB before/after on a sale row, a structured
  FX block (only a note string), a separate buy commission, a taxpayer-level replay hash and a flags list. Same error
  shapes as the tax-year routes. Names are proposals; owner approval needed.
- **Proposed, not built (L-30 draft):** `GET /v1/entries/{id}` returns one ledger entry (`entryId`, `idempotencyKey`,
  `effectiveDate`, `sourceSeq`, `state`, `reversesEntryId`, `reversedByEntryId`, `activity` or null, `lines`), and 404
  `{"code":"ENTRY_NOT_FOUND"}`. Needed so a reason's `entryIds` can be opened (L-11 AC3, AC6).
- **Built (identical rows, L-29 AC15/AC16; spec `docs/ui-identical-rows.md`):** on `/explain`, a nullable `identicalRows:
  {groups:[{lines, entryIds, count, tradeCurrency, extraCostMinor}], used:{sharesUnits, costMinor, costCadCents,
  acbCents}, alternative:{...same}}` (`null` when the holding has no identical group). `used` is the engine's real pool;
  `alternative` is the replay with every row from occurrence 2 on dropped. `costMinor` is the identical fills' amount in
  `tradeCurrency` minor units, `costCadCents` the same converted by the engine; shares and ACB cover the whole holding.
  Groups are found from the key scheme `WS:<hash>:<occurrence>`. **`lines` are 1-based occurrence indices inside the
  group, not physical file lines** (the ledger stores none); the preview warning's `lines` are the physical lines.
  On the preview warning, an optional `amountCurrency` (`"USD"`; absent means CAD), because the
  `IDENTICAL-ROWS-TREATED-AS-SEPARATE` `amountMinor` (169250 for the NVDA demo rows) is USD cents.
- No reconcile endpoint (reconcile is a CLI: `ReconcileCommand.kt`).
- No OpenAPI file; this document is the only contract.

**CORS, proxy [read]:** no CORS plugin was found in `app/` (grep for `CORS`, `cors` returned nothing). The UI works only
because `ui/vite.config.ts` proxies `/api` to `http://localhost:8080` and strips the `/api` prefix, for both
`vite dev` and `vite preview` (port 5173). A browser app served from another origin gets no CORS headers; a production
build needs a same-origin reverse proxy or a CORS plugin (a Dev change, not BA). Keep every URL as `/api/v1/...`.

**Pagination:** none anywhere. `rows` (tax year, preview), `holdings`, `steps` are returned whole. Fine for the synthetic
seed (seed 42); a 32 MiB import could return a very large preview body **[inferred]**. No `limit`, `cursor` or total count.

**Inconsistent errors:** JSON `{code}` on ingestion, JSON `{error,message}` on tax-year 422, plain text on tax-year and
explain 400/404. The UI treats non-OK as `HTTP <status>` except tax-year 422 (`api.ts`). One shape would be simpler
(owner/Dev decision).

**Other:**

- `/explain` returns 404 for a security with no pool, and `acb-vs-book` returns 200 with an empty list for an unknown
  taxpayer; the two disagree on unknown input.
- Amount strings: ingestion wants decimal strings, reading routes return integers in cents. The UI needs both formats.
- The summary bar does not refresh after an import (status log, L-23); no event or version endpoint to poll.
- Book values come from a server-side file (`BOOK_VALUE_CSV`), not from the API; there is no route to set one.
- Share-unit scale for `sharesUnits` should be confirmed in `core/Scale` before the UI divides it (C3 placeholder).
