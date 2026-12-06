# B-043 Reason entry ids are over-broad (SL add-back cites a buy months later) and repeat an id (UNEXPLAINED)

**Story:** L-27 (AC2), L-17 (reasons point at real pool steps) · **Severity:** minor · **Status:** Open · **Round:** 1

## Reproduction

1. Exact command run (worktree `fin-wt`, branch `l-finish`, HEAD f21eed7 plus the uncommitted attack tests):
   ```
   ./gradlew --init-script ../mirror.init.gradle.kts :tests:specTest --tests '*FxExplainAttack*' --offline
   ```
   Test: `FxExplainAttackCommissionSpec` "FXA-11 an SL add-back reason cites each entry once and only buys inside the
   30-day window".
2. The B-040 history plus BUY b9 1 sh, 10,000 cents, 2025-08-01 (entry 9), five months after the 2025-03-03 sale.
   Book value = engine ACB minus 700.

## Expected

The `SL-ADDBACK-TARGET` reason cites the sale and the buys of its window (entries 1, 2, 3), not entry 9; no reason
lists an entry id twice.

## Actual

```
SL reason cites [1, 2, 3, 9]
expected:<false> but was:<true>
```
and, in the B-040 history, `UNEXPLAINED` cites `[1, 2, 2, 3]` (entry 2 twice: the sale step and its add-back step).

## Notes

- `addBackReason` adds every buy with `taxDate > saleDate` (`later`), whatever its distance; the code comment says the
  add-back sits in the averaged pool, so this is a design choice, but the UI turns each id into a highlight button and a
  trader would read entry 9 as a cause. `commissionReason` builds `allIds` from `pool.history.map { it.entryId }` with no
  `distinct()`.
- Minor: amounts are right; only the citations are noisy. Not part of the 3-round count.
