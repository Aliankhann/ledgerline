# B-041 Omitting every commission after a partial sale is not recognised: per-buy shares are rounded one by one

**Story:** L-26 (AC1, AC4) · **Severity:** minor · **Status:** Fixed (QE verified, round 1) · **Round:** 1

## Reproduction

1. Exact command run (worktree `fin-wt`, branch `l-finish`, HEAD f21eed7 plus the uncommitted attack tests):
   ```
   ./gradlew --init-script ../mirror.init.gradle.kts :tests:specTest --tests '*FxExplainAttack*' --offline
   ```
   Test: `FxExplainAttackCommissionSpec` "FXA-6 L-26 AC1/AC4: omitting every commission after a partial sale is
   explained, whatever the cent rounding".
2. CAD: BUY 3 sh, 28,045 cents, commission 132 (entry 1); BUY 7 sh, 62,874 cents, commission 686 (entry 2); SELL 3 sh,
   500,000 cents (entry 3). ACB 64,216 cents. Book value = the same history with every commission set to 0 = 63,643.
   (Found by a seeded search of 3,000 random books; 5 of the first 5 hits were this shape.)

## Expected

One `COMMISSION-NOT-IN-BOOK` reason, amount 573 (= ACB minus the ACB replayed without the commissions, the engine's
own rounding, as L-26 AC4 says), entry ids [1, 2], fully explained.

## Actual

```
reasons [(UNEXPLAINED, 573)]
expected:<"COMMISSION-NOT-IN-BOOK"> but was:<"UNEXPLAINED">
```

## Notes

- `commissionReason` computes each buy's share as `acb - acbWithout({buy})`, each rounded to cents after the pro-rated
  sale, then requires `sum of the shares == remainder` as well as `acb - acbWithout(subset) == remainder`. After a
  partial sale the shares do not add up exactly (two roundings versus one), so the true whole-holding subset fails the
  first test by one cent. The honest outcome (UNEXPLAINED) is safe, but L-26 AC1 and AC4 promise the reason.
- Fix idea: test the subset by the combined replay alone (`acb - acbWithout(subset) == remainder`) and use the per-buy
  shares only to order or prune the search.
