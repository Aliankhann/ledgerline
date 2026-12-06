# B-045 Broker B key `BROKERB:<Account>:<Reference>` is ambiguous when the account or reference contains a colon

**Story:** L-19 (AC2, AC5) · **Severity:** minor · **Status:** Fixed (CI run 47699363312 on 454b60c: F04 attack tests and the 7 Playwright tests pass)· **Round:** 1

## Reproduction

1. Exact command run (worktree `fin-wt`, branch `l-finish`):
   ```
   ./gradlew --init-script ../mirror.init.gradle.kts :tests:specTest --tests '*F04Ingestion*' --offline
   ```
   Test: `F04IngestionAttackSpec` "F04-3 two accounts with one reference are two keys; a colon in an account cannot forge
   another key".
2. Broker B file with two rows: Account `A`, Reference `B:C`, Gross Amount 100.00; Account `A:B`, Reference `C`, Gross
   Amount 200.00.

## Expected

Two different accounts never share a key: either two NEW rows under different keys, or the ambiguous account/reference
rejected with a reason. (Two accounts with the same plain reference already get two keys; that part of the test passes.)

## Actual

```
rows [(NEW, BROKERB:A:B:C), (CONFLICT, BROKERB:A:B:C)]
expected:<2> but was:<1>
```

The second account's trade is reported as a conflict (or, with the same amount, silently swallowed as DUPLICATE and
never posted).

## Notes

- AC2 fixes the key scheme as `BROKERB:<Account>:<Reference>`; the owner may keep it. The minimum fix keeps the scheme and
  rejects a colon in `Account` (row error naming the column) so the key is unambiguous. Escaping would change the scheme,
  which is an owner decision. Unlikely in real exports, but a silent drop of a trade is a money-losing outcome.
