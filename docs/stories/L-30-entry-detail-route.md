# L-30 Entry detail route: GET /v1/entries/{id}

**Status:** Draft  <!-- Draft → Approved → Tests written → In dev → In QE → Done. Only the owner sets Approved. -->
**Day:** N · **Branch:** `L-30-entry-detail-route` · **Round:** 0 / 3

## Story

As a reviewing engineer (and as a self-directed investor following a reason in the Holdings tab), I want to open one
ledger entry by its id and see its lines, activity key, dates and reversal links, so that I can check any figure back to
the double-entry rows behind it.

## Why it matters

The holding explanation cites ledger entries by id (`entryIds` in `/explain` and `/acb-vs-book`), but nothing can open
one: `docs/api.md` lists no entry route, and L-11 AC3 and AC6 ("every reason resolves via `GET /v1/entries/{entryId}`")
have no test for that reason (`docs/status.md`, log 2026-12-28). Verifiability is the differentiator, see
[`docs/problem/evidence.md`](../problem/evidence.md) (E-21 to E-33: vendors already compare book value with ACB, so the
check-it-yourself trail is what is left to offer; the BA has not re-read those entries for this draft).

## What exists today (read from code, 2026-12-30; nothing was run)

- `ledger.entry`: `entry_id` (bigint, the id used everywhere as "entry id"), `idempotency_key`, `effective_date`,
  `source_seq`. `ledger.line`: `line_no`, `account`, `unit` (`CAD`, `USD` or `SEC:<securityId>`), `side` (`DEBIT` or
  `CREDIT`), `amount` (positive bigint; cash minor units, or share units at the 10^-6 scale placeholder C3).
- `ledger.activity` (activity id, activity type, taxpayer, account, settlement date, security) exists only for entries
  made by `submit`; a reversal entry has no activity row. `ledger.reversal` links a reversal entry to its original.
- `PostedEntry` and `LedgerRepository.statusOf(entry)` (`POSTED` or `REVERSED`, plus the reversal's id) already exist in
  `ledger/`. No Ktor route reads them. Ids in JSON elsewhere are numbers (`entryIds: number[]`).
- Error style is mixed (`docs/api.md`). This story follows the ingestion routes: JSON `{"code": "..."}`.

## Proposed response (Dev may refine names; the owner approves the shape)

```json
{"entryId": 1, "idempotencyKey": "TP-0001-2025-0002", "effectiveDate": "2025-01-07", "sourceSeq": 0,
 "state": "POSTED", "reversesEntryId": null, "reversedByEntryId": null,
 "activity": {"activityId": "...", "activityType": "BUY", "taxpayerId": "TP-0001", "accountId": "TP-0001-NR1",
              "settlementDate": "2025-01-08", "securityId": "SYN-AAA"},
 "lines": [{"lineNo": 1, "account": "SYS:MARKET", "unit": "CAD", "side": "DEBIT", "amount": 301250}]}
```

Values in that sketch are illustrative; the ACs below fix what is asserted. `activity` is `null` for an entry with no
activity row. Amounts are integers in the line's own unit (`amount`, not cents, because share lines are not cents).

## Acceptance criteria

All inputs are existing fixtures: the L-03 AC1 buy (`docs/stories/L-03-balanced-immutable-ledger.md`) and the canonical
fixture row it comes from (`tests/fixtures/l01/ac1_valid.csv` line 3, as quoted in `docs/api.md`). Entry ids are assigned
by the database, so tests read them from the post response, never hard-code them. No tax values appear.

1. **AC1 A posted buy is returned with its header and activity.**
   - Input: post `TP-0001-2025-0002` (`BUY`, taxpayer `TP-0001`, account `TP-0001-NR1`, `NON_REGISTERED`,
     `effectiveDate=2025-01-07`, `settlementDate=2025-01-08`, `SYN-AAA`, quantity `100000000` units, `CAD`,
     `amountMinor=301250`, commission `495`) via `POST /v1/activities`; then `GET /v1/entries/{entryId}` with the
     `entryId` from the 201 body.
   - Expected: 200, JSON with `entryId` equal to the posted id, `idempotencyKey` `TP-0001-2025-0002`, `effectiveDate`
     `2025-01-07`, `state` `POSTED`, `reversesEntryId` null, `reversedByEntryId` null, and `activity` with `activityType`
     `BUY`, `taxpayerId` `TP-0001`, `accountId` `TP-0001-NR1`, `settlementDate` `2025-01-08`, `securityId` `SYN-AAA`.
2. **AC2 The lines are the stored lines and balance per unit.**
   - Input: the entry from AC1.
   - Expected: `lines` has the same rows, in `lineNo` order, as the ledger's `ledger.line` rows for that entry. For unit
     `CAD`, the sum of `DEBIT` amounts equals the sum of `CREDIT` amounts, `301745` (301250 + 495); for unit
     `SEC:SYN-AAA` both sums are `100000000`. Account `TP-0001-NR1` has one `CAD` `CREDIT` line of `301745` and one
     `SEC:SYN-AAA` `DEBIT` line of `100000000` (L-03 AC1; the exact set of system-account lines follows `Posting.linesFor`,
     and QE compares the set, not an order the code does not promise).
3. **AC3 A reversed entry shows its reversal.**
   - Input: the entry from AC1, then reverse it through the ledger API (`LedgerRepository.reverse`, key
     `TP-0001-2025-0002-REV`, reason `test`; there is no HTTP reversal route today); `GET` the original.
   - Expected: 200, `state` `REVERSED`, `reversedByEntryId` equal to the reversal's entry id, `reversesEntryId` null. The
     `lines` are unchanged from AC2 (the original is never updated, invariant 3).
4. **AC4 A reversal entry points to its original and mirrors it.**
   - Input: `GET /v1/entries/{reversalEntryId}` from AC3.
   - Expected: 200, `reversesEntryId` equal to the original's id, `idempotencyKey` `TP-0001-2025-0002-REV`,
     `effectiveDate` `2025-01-07` and `sourceSeq` equal to the original's (owner decision C17), `state` `POSTED`,
     `activity` null (a reversal has no activity row). Every line has the same account, unit and amount as the matching
     original line with the opposite `side` (invariant 4).
5. **AC5 An unknown id is a 404 with a code.**
   - Input: `GET /v1/entries/{n}` where `n` is the highest `entryId` in the ledger plus 1 (on an empty ledger, `1`).
   - Expected: 404, body `{"code":"ENTRY_NOT_FOUND"}`; nothing is written.
6. **AC6 A malformed id is also `ENTRY_NOT_FOUND`, without a database call.**
   - Input: `GET /v1/entries/abc`, `/v1/entries/0`, `/v1/entries/-1` and `/v1/entries/9223372036854775808` (one more
     than `Long.MAX_VALUE`).
   - Expected: each answers 404 `{"code":"ENTRY_NOT_FOUND"}`, the same as an unknown id (as `GET /v1/activities/{key}` does
     for a malformed key). **OWNER-INPUT:** 404 versus 400 for a malformed id.
7. **AC7 Every entry id a holding explanation cites can be opened.**
   - Input: seed `42` loaded (`SEED_YEAR=42`); for taxpayer `TP-0001`, collect every id in `entryIds` of every reason in
     `GET /v1/holdings/TP-0001/acb-vs-book` and of every `steps[].entryId` in each holding's `/explain`.
   - Expected: each id answers 200 and the body's `entryId` equals the id asked for. This closes L-11 AC6's last
     clause. If a cited id is not an entry id (for example an activity id), QE reports it as a bug; the BA has not
     checked that all `entryIds` are ledger entry ids.
8. **AC8 The route only reads.**
   - Input: row counts of `ledger.entry`, `ledger.line`, `ledger.activity` and `ledger.outbox`, then `GET` the AC1 entry
     twice, then the counts again.
   - Expected: both responses are byte-identical; the counts are unchanged. The route works with the least-privilege
     login `ledgerline_app` (SELECT only).

## Out of scope

- Listing or searching entries, pagination, a route for a taxpayer's entries (`docs/api.md` Gaps for the frontend).
- A reversal or correction route over HTTP.
- The UI that opens an entry (L-11 AC3 stays a UI follow-up; this story is the API it needs).
- Authentication and per-taxpayer access control (none exists anywhere; the entry id is enough to read it).
- Showing the original activity payload hash or the outbox state.

## Needs owner decision

- Approval beyond the 14-story cap.
- Response field names and the `activity` object (AC1), including `amount` for share lines.
- 404 versus 400 for a malformed id (AC6).
- Whether an entry route may expose another taxpayer's entry by id (there is no auth; the service is a local demo
  on synthetic data).
- No tax judgment is involved.

## Test map (QE fills)

| AC | Test |
| --- | --- |
| AC1 | `tests/spec/.../L30EntryRouteSpec.kt` › "L-30 AC1: ..." |

## Change notes (Dev fills)

- 2026-12-30 · ba · Drafted. Depends on nothing unbuilt except this route; L-11 AC3 and AC6 depend on it.
