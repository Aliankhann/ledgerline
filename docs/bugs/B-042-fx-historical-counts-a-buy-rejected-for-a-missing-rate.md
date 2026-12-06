# B-042 FX-HISTORICAL "fully explains" a difference that is a buy rejected FX-RATE-MISSING

**Story:** L-25 (AC4, AC6), L-27 (AC1, AC5) · **Severity:** major · **Status:** Fixed (QE verified, round 1) · **Round:** 1

## Reproduction

1. Exact command run (worktree `fin-wt`, branch `l-finish`, HEAD f21eed7 plus the uncommitted attack tests):
   ```
   ./gradlew --init-script ../mirror.init.gradle.kts :tests:specTest --tests '*FxExplainAttack*' --offline
   ```
   Test: `FxExplainAttackSpec` "FXA-7 a buy rejected FX-RATE-MISSING is not part of an FX-HISTORICAL explanation".
2. L-08 fixture cache (rates 2025-03-03 .. 2026-01-05). USD BUY 10 sh, 100,000 cents, 2025-03-04 (entry 1). USD BUY
   5 sh, 50,000 cents, 2026-01-06 (entry 2): after the last rate, so the engine rejects it `FX-RATE-MISSING` and the pool
   holds only entry 1.
3. Broker book value = 150,000 USD cents converted at the 2025-03-14 rate (one single rate, not a trade-date rate).

## Expected

The rejected buy is not in the pool, so the book value holds a cost the pool does not: the difference is not an FX
effect. No `FX-HISTORICAL` reason that closes the whole difference; `fullyExplained` false (the `FX-RATE-MISSING`
warning is shown).

## Actual

```
reasons [(FX-HISTORICAL, -70930), (FX-RATE-MISSING, 0)]
expected:<false> but was:<true>      (fullyExplained)
```

## Notes

- `HoldingExplanation.historicalFx` finds the single rate by replaying `own` with `AcbEngine(rules, fx, fixedRate)`.
  `rateFor` returns `fixedRate` before it looks at the trade date, so the "single rate" replay accepts the activity the
  real engine rejected, and the match on the book value includes its cost. `part` is then taken against the real
  engine's ACB (which excludes it), so the whole missing buy is reported as a rate difference.
- Fix idea: in the single-rate replay, still reject an activity whose own trade date has no rate (call `fx.rateFor(date)`
  first, use `fixedRate` only for the value), or drop activities rejected in the real replay from `own`.
- Same idea for `INSUFFICIENT_SHARES`: not tested here.
