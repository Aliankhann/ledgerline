# B-048 Holdings table lists different reasons than /explain for SYN-DEMO, with an UNEXPLAINED amount under an "Explained" badge

**Story:** L-11 (with L-26 and L-27, which refined the reasons only on `/explain`) · **Severity:** major · **Status:** Open · **Round:** 1

Found on screen in the demo (TP-0098, SYN-DEMO). The reasons shown by the Holdings table and the badge shown beside them come
from two different routes that no longer agree.

## Reproduction

1. Docker-free, in-process, both routes wired as `Main.kt` wires them (same activities, book value file and FX cache):
   ```
   ./gradlew :tests:specTest --offline --tests 'dev.ledgerline.spec.B048SynDemoHoldingsMatchExplainSpec'
   ```
   Inputs are the demo's own files: `docs/demo/sample-trades.csv` (TP-0098 rows; SYN-DEMO is USD, the file's one invalid row is
   rejected by the parser and left out) and `demo/book-values.csv` (`SYN-DEMO,8420.00`), with `ProductionFx`.
2. Same thing on the live stack: `scripts/demo.sh`, then
   `curl localhost:8080/v1/holdings/TP-0098/acb-vs-book` and `curl localhost:8080/v1/holdings/TP-0098/SYN-DEMO/explain`.
   (Not run by QE for this bug; the live figures are from the demo screen as reported.)

## Expected

For a holding with a book value, the reasons in `GET /v1/holdings/{tp}/acb-vs-book` are the reasons of
`GET /v1/holdings/{tp}/{security}/explain`: same `ruleId`, same `amountMinor`, same order. They sum to `differenceCents`
(+72680 cents for SYN-DEMO, book value 842000; `docs/status.md`, `docs/api.md`). A row whose `/explain` status is
`EXPLAINED` lists no `UNEXPLAINED` reason with a non-zero amount.

## Actual

`/explain` (refined by `HoldingExplanation.historicalFx` and `commissionReason`, L-25 to L-27): `FX-HISTORICAL`, `SL-ADDBACK-TARGET`,
`COMMISSION-NOT-IN-BOOK`, status `EXPLAINED`, fully explained (as reported on screen: 483.82 + 214.46 + 28.52 = 726.80).

`acb-vs-book` (unrefined `BookValueComparison.compareAll` only): USD commission converted and rounded per step, then the rest as `UNEXPLAINED`.
Real test output:

```
B-048: the SYN-DEMO row of acb-vs-book lists the same reasons (ruleIds and amountMinor) as /explain FAILED
    1) Element differ at index: [0, 2]
    expected:<["FX-HISTORICAL", "SL-ADDBACK-TARGET", "COMMISSION-NOT-IN-BOOK"]> but was:<["COST-BUY-COMMISSION", "SL-ADDBACK-TARGET", "UNEXPLAINED"]>
    2) Element differ at index: [0, 2]
    expected:<[48382L, 21446L, 2852L]> but was:<[2853L, 21446L, 48381L]>

B-048: a row is Explained only if its acb-vs-book reasons list no non-zero UNEXPLAINED amount FAILED
    SYN-DEMO: explain status=EXPLAINED, row reasons=[COST-BUY-COMMISSION, SL-ADDBACK-TARGET, UNEXPLAINED]
    expected:<false> but was:<true>

3 tests completed, 2 failed
```

The third test, "the SYN-DEMO reasons sum to the difference, which is +72680 cents against the 842000 book value", passes: both routes
sum exactly to +72680, so this is a labelling and attribution defect, not an arithmetic one.

## Notes

- Cause (read in `app/AcbVsBookRoutes.kt`, `calc/HoldingExplanation.kt`): `acbVsBookRoute` calls `BookValueComparison.compareAll`
  only. `/explain` calls the same `compareAll` and then refines the row (`historicalFx`, `commissionReason`). The UI shows the badge from
  `/explain` and the reasons from `acb-vs-book`, so the screen contradicts itself. Test 1 above is the symptom of the two rows diverging, 2 is the contradiction.
- Contract for Dev (the test asserts only this): with activities available (`acbVsBookFromActivities`), the reasons of a row that has a book
  value equal those of `HoldingExplanation.explain(...)` for the same key and FX cache. The pool-only overloads (`acbVsBookModule(pools, csv)`
  and the pool-source one) have no activities and keep today's behaviour.
- Existing tests: none that go through `acbVsBookFromActivities` or the pool-only routes asserts `COST-BUY-COMMISSION`. The unrefined
  amount is asserted only by `L11AttackSpec` "a buy commission that the book value omits is explained by COST-BUY-COMMISSION", which calls
  `BookValueComparison.compare` directly on a CAD holding; that stays valid as long as `compare` is unchanged. No test was edited or removed.
