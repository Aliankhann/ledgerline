# 0008 USD amounts convert at the Bank of Canada trade-date rate

**Status:** Draft · **Date:** 2026-11-25 · **Drafted by:** agent (dev, story L-25)

## Context

CRA wants amounts in CAD at the rate in effect on the day of each transaction. Before L-25 the engine treated USD
cents as CAD cents (B-036), so USD sales were left out of the tax year totals. `calc/fx/FxRateCache` (L-08) already
selects a rate and rounds once; nothing used it.

## Decision (built, for the owner to confirm or rewrite)

- Rate: Bank of Canada `FXUSDCAD` on the trade date (`effectiveDate`), else the last earlier published day (L-08).
- `AcbEngine` takes an optional `FxRateCache`. A USD buy converts amount plus commission with one rounding. A USD sell
  converts proceeds and commission separately, each at the sell's own date. Return of capital converts its amount.
- A USD activity with no rate (before or after the files, or no cache) is rejected `FX-RATE-MISSING` and shown in
  Data checks. The pool is unchanged. Nothing is guessed.
- Rates are a Bank of Canada Valet file committed at `app/src/main/resources/fx/` (2023-01-01 to 2025-12-31), loaded
  once at startup. The app never fetches live. Later years need a new committed file.
- `FX-HISTORICAL` explains a book value equal to the whole USD cost at one published rate that no buy used.

## Alternatives not taken

- Convert at settlement date, or at the year-end rate: not what the owner chose on 2026-11-25.
- Fetch rates live: breaks replay determinism.

## Consequences

- Replay stays deterministic: the same files give the same pools on any machine.
- The rounding mode is still the `ROUND-MODE` placeholder (L-25 owner decisions).
- Expected values in tests are arithmetic from the fixture rate, not CRA-published amounts (L-08 AC10 stays blocked).
- With no `FxRateCache` (`fx == null`, as in some tests and the seed replay) the engine converts nothing and rejects
  nothing: a USD row is treated as CAD cents. The running app always passes the cache.
  **Superseded by the owner's decision of 2026-12-30 (see the note below): this behaviour is to be removed.**

## Note 2026-12-28 (dev)

Added a second committed file, `FXUSDCAD_2026-01-01_2026-12-31.json` (Valet, retrieved 2026-12-28, observations to
2026-12-24), merged with the 2023-2025 file by `ProductionFx`. The decision above is unchanged; 2027 onward still needs a
new file, and the 2026 file needs a refresh for the last days of December.

## Note 2026-12-30 (ba, recording an owner decision; not yet built)

Owner answer 2026-12-30: "Go with your recommendations on all of them" (blocker list, item OWNER-INPUT L-25, `fx == null`).
The recommendation was to **fail loudly**: when a USD activity needs a conversion and no FX table is provided
(`fx == null`), the engine rejects it with the existing code `FX-RATE-MISSING` instead of silently converting nothing.
This restores what the L-25 KDoc (`L25.kt`) said, and removes the "Deviation from the L25.kt KDoc" in the L-25 change
notes. CAD activities are unaffected. The Consequences bullet on `fx == null` above no longer describes the intended
behaviour; the code still behaves as described there until Dev changes `AcbEngine`. Callers that relied on it (the
`L16AttackSpec` seed-42 run, which holds USD rows and builds the engine with no cache) need QE to pass an FX table or to
expect the rejections. This ADR stays **Draft**: the owner has not approved it and has not rewritten it in their own words.
