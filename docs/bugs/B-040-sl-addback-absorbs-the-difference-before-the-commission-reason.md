# B-040 An SL add-back already in the book value is attributed to the difference and hides a commission-only difference

**Story:** L-26 (AC1), L-27 (AC2, AC5) · **Severity:** major · **Status:** Fixed (QE verified, round 1) · **Round:** 1

## Reproduction

1. Exact command run (worktree `fin-wt`, branch `l-finish`, HEAD f21eed7 plus the uncommitted attack tests):
   ```
   ./gradlew --init-script ../mirror.init.gradle.kts :tests:specTest --tests '*FxExplainAttack*' --offline
   ```
   Test: `FxExplainAttackCommissionSpec` "FXA-5 L-26 AC1: a small SL add-back already in the book value must not hide a
   commission-only difference".
2. CAD holding `SYN-ATK`: BUY b1 10 sh, 100,000 cents, 2025-02-03 (entry 1); SELL s1 10 sh, 99,000 cents, 2025-03-03
   (entry 2); BUY b3 5 sh, 30,000 cents, commission 700, 2025-03-10 (entry 3). The sale is a 1,000 cent loss; 5 of 10
   shares are rebought, so 500 cents are denied and added back to ACB (`L17.cents` minus `L17.plainCents` = 500).
3. Broker book value = engine ACB minus 700 (it applies the add-back and omits only b3's commission).

## Expected

L-26 AC1: one reason `COMMISSION-NOT-IN-BOOK`, amount 700, entry ids [3], fully explained (the book value is exactly
ACB minus the commission sum).

## Actual

```
reasons [(SL-ADDBACK-TARGET, 500), (UNEXPLAINED, 200)]
expected:<[(COMMISSION-NOT-IN-BOOK, [3], 700)]> but was:<[(SL-ADDBACK-TARGET, [1, 2, 3], 500), (UNEXPLAINED, [1, 2, 2, 3], 200)]>
```

## Notes

- `HoldingExplanation.addBackReason` attributes the pool's add-back whenever its sign matches and `|addBack| <= |remainder|`,
  without checking that the SL reason is actually part of the difference (here the book value already contains it).
  Only afterwards does `commissionReason` look for a commission subset on what is left (200), which no subset equals.
- A wrong label (an SL reason of 500 for a difference that has none) plus a false UNEXPLAINED. Whether the order
  "SL first, then commission" is the story's intent is an owner question (L-27 owner decision on attribution order);
  the minimum fix is to keep the SL reason only if the rest is then explained, else try the commission on the whole remainder.

## Verification (QE, round 1)

FXA-5 passes with the real fix (the commission is tried on the whole remainder when SL-first leaves no subset match), not
a test change. The order "SL add-back first, then commission" is a provisional owner decision (`OWNER-INPUT: L-27`).
