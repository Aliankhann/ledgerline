# Architecture

Draft describing what is built today. Items marked (follow-up) are not wired end to end yet.

## Data flow

```
CSV / generator -> ingest -> funnel (validate, idempotency key + payload hash)
                               | one Postgres transaction
                               v
                   ledger (append-only, double-entry) + outbox
                               | outbox drainer (at-least-once; unpublishable events parked)
                               v
                   Redpanda topic (key = taxpayer id)
                               v
                   inbox consumer (inbox row + pool state + offset in one transaction)
                               v
                   pools (calc.pool) --> book-value vs true-ACB view (API)
                               ^
          reconciler: replay all posted activities, diff against live pools; drift must be empty
```

1. **Funnel** validates an activity and checks its key and payload hash. A repeat with the same payload is a no-op; the
   same key with another payload is rejected.
2. **Ledger** posts balanced entries and lines plus an outbox row in one transaction. Rows are never updated or
   deleted; a correction is a reversal plus a new activity.
3. **Outbox** drainer publishes to Redpanda and records delivery.
4. **Inbox consumer** dedupes by event id and applies it to the pools, committing state and offset together, so a crash
   replays at most the uncommitted batch.
5. **Pools** hold ACB per taxpayer and security. Calculation order is effective date, then sequence.
6. **Reconciler** replays the posted activities and compares pools and hashes with the live state.
7. **Book-value view** compares book value to true ACB.

The consumer runs inside the app and the compose stack (the demo and the CI smoke job depend on it), and the book-value view has a UI table.

## Added since the first draft

- **FX conversion (L-25).** `ProductionFx` (in `app/`) loads the committed Bank of Canada `FXUSDCAD` files (2023-01-01 to
  2026-12-24, two files in `app/src/main/resources/fx/`) once, merged, and gives the single `FxRateCache` used by `AcbEngine`, the pool consumer,
  `reconcile`, import preview and the read routes. A USD trade converts to CAD at the rate for its trade date, or the last
  earlier published day. A date outside the file is rejected (`FX-RATE-MISSING`), never guessed. There is no live fetch.
- **Broker formats (L-19).** `BrokerFormats.detect(header)` in `ingest/` picks the canonical CSV or the synthetic "Broker B"
  layout; Broker B rows map onto the canonical field map and go through the same validation and idempotency rules.
- **Import path (L-20 and batching).** `POST /v1/imports/preview` classifies rows NEW, DUPLICATE, CONFLICT or REJECTED in a
  read-only transaction and posts nothing. `POST /v1/imports/confirm` re-reads the file and posts through the shared submit
  path under an advisory lock, in chunks of 500 rows (one transaction and one append-lock acquisition per chunk; a chunk that
  fails in the database is redone row by row).
- **Read APIs (L-11, L-16 to L-18, L-26, L-27).** The ACB-versus-book list with data-gap warnings;
  `/v1/holdings/{taxpayer}/{security}/explain` (timeline, reasons `FX-HISTORICAL`, superficial-loss add-back and
  `COMMISSION-NOT-IN-BOOK`, and a strict "fully explained" flag); `/v1/tax-year/{taxpayer}/{year}` as JSON and CSV.
- **Dashboard (L-23).** `ui/` (React, TypeScript): four tabs kept in the URL hash (Upload, Your year, Holdings, Data checks)
  and a summary bar over those routes.

## Postgres schemas

Created in `ledger` migration V1; tables arrive with their features.

| Schema | Tables | Notes |
| --- | --- | --- |
| `ledger` | `entry`, `line`, `activity`, `outbox`, `reversal`, `correction`, `outbox_delivery`, `outbox_parked` | Source of truth. Migrations V1 to V9 in `ledger/src/main/resources/db/migration/`. |
| `calc` | `inbox`, `pool`, `consumer_offset` | Derived and rebuildable. Migration in `calc/src/main/resources/db/calc/`. |
| `recon` | none yet | Schema reserved for replay scratch output; the current reconciler is in memory. |
