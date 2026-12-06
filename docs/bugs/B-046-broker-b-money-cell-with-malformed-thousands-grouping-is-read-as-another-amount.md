# B-046 A Broker B money cell with a malformed thousands grouping is accepted as a different amount

**Story:** L-19 (AC2, AC3), invariant 8 (money precision) · **Severity:** major · **Status:** Fixed (CI run 47699363312 on 454b60c: F04 attack tests and the 7 Playwright tests pass)· **Round:** 1

## Reproduction

1. Exact command run (worktree `fin-wt`, branch `l-finish`):
   ```
   ./gradlew --init-script ../mirror.init.gradle.kts :tests:specTest --tests '*F04Ingestion*' --offline
   ```
   Test: `F04IngestionAttackSpec` "F04-4 money cells: thousands separators parse exactly; a malformed grouping is
   rejected, never re-read". Gross Amount written as a quoted cell.
2. Quoted `Gross Amount` values `"1,23.00"`, `"12,34.00"`, `"1,2,3.00"`, `"$,500.00"`, `"1,000,.00"`, `"1,0000.00"`.

## Expected

Each row is rejected (`INVALID_AMOUNT`-style code naming `Gross Amount`), as a row like `1.2.3` would be. Well-formed
`$1,234,567.89` (quoted or not) and `1234567.89` parse to 123456789 minor units (this part passes).

## Actual

```
cell "1,23.00"   Expected null but actual was 12300L     (123.00 posted for a typo of 1.23 or 1,230.00)
cell "12,34.00"  ... 123400L
cell "1,2,3.00"  ... 12300L
cell "$,500.00"  ... 50000L
cell "1,000,.00" ... 100000L
(6 assertions failed)
```

## Notes

- `BrokerFormats.row` strips `$` and then `replace(",", "")` on any cell, so any comma placement is accepted. The grouping
  check exists only in `rejoinThousands` (for the unquoted split case). Fix: validate `^\$?\d{1,3}(,\d{3})*(\.\d+)?$`
  (or no commas at all) before removing the commas, and reject otherwise. The same applies to `Fees`.
