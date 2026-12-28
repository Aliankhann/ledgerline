# B-006 A zero-amount cash activity that L-01 accepts cannot be posted (IllegalArgumentException)

**Story:** L-03 (AC4), with L-01 · **Severity:** minor · **Status:** Decided: keep refusal; test aligned (QE, 2026-12-30; awaiting owner acceptance of the story) · **Round:** 1

## Reproduction

1. Exact command(s) run:
   ```
   ./gradlew --init-script <mirror.init.gradle.kts> :tests:test -PincludeIntegration
   ```
2. Test: `L03ArithmeticOrderingEdgeSpec` › "L-03 edge (B-006): every zero-amount cash activity that L-01 accepts can
   be posted to the ledger". `CanonicalCsv.parse` on rows with `amount=0.00` and types `DEPOSIT`, `WITHDRAWAL`, `FEE`,
   `DIVIDEND`, `RETURN_OF_CAPITAL` (L-01 accepts all five: amount is "non-negative"), then `LedgerRepository.post`.

## Expected

One validated funnel (story "Why it matters"): every activity L-01 accepts either posts, or is refused with a named
reason at validation. Which one is an owner decision; today the two stories disagree.

## Actual

```
L-03 edge zero amounts: L-01 accepted [DEPOSIT, WITHDRAWAL, FEE, DIVIDEND, RETURN_OF_CAPITAL] of [DEPOSIT, WITHDRAWAL, FEE, DIVIDEND, RETURN_OF_CAPITAL]
java.lang.AssertionError: DEPOSIT amount 0 accepted by L-01
No exception expected, but a IllegalArgumentException was thrown.
```

`Posting.linesFor` drops zero movements, so the activity has no lines and `requireBalanced` throws
`IllegalArgumentException("an entry needs at least one line")`. The activity cannot be recorded, so its idempotency
key is never stored and a correction (L-04) has nothing to reverse.

## Notes

Options for the owner: L-01 rejects zero amounts for cash-only types (`NON_POSITIVE_AMOUNT` exists), or the ledger
records an entry with no lines (affects B-004's note), or a named ledger rejection code. FX with amount 0 and a
positive counter amount posts (USD lines only) and is not covered here.

## Fix note

Round 2: placeholder implemented (`// OWNER-INPUT: C15`, `docs/owner-inputs.md` C15): a zero-amount `DEPOSIT`,
`WITHDRAWAL`, `FEE`, `DIVIDEND` or `RETURN_OF_CAPITAL` is refused at posting with `ZeroAmountException`, code
`ZERO_AMOUNT`. Left Open because the test "every zero-amount cash activity that L-01 accepts can be posted to the
ledger" encodes a different option (posting succeeds), so it still fails ("No exception expected, but a
ZeroAmountException was thrown"). The placeholder was not changed to make it pass: posting would need an entry with
no lines, which B-004's fix (V3: every entry has at least one line) refuses. Owner picks C15; then QE aligns the test
or Dev changes the code.

## Owner decision (recorded by BA, 2026-12-30)

C15 decided (owner: "Go with your recommendations on all of them"): keep the placeholder. The ledger refuses a
zero-amount `DEPOSIT`, `WITHDRAWAL`, `FEE`, `DIVIDEND` or `RETURN_OF_CAPITAL` at posting with code `ZERO_AMOUNT`; no code
change is needed. Correction: an earlier chat description called this "free share grants"; that was inaccurate, C15 is
about zero-amount cash activities. **Decision recorded, QE to enable or adjust the test**: the disabled
`L03ArithmeticOrderingEdgeSpec` edge test (`enabled = false`) asserts the option not taken (posting succeeds), so QE
should rewrite it to expect `ZERO_AMOUNT` (the next test already asserts that) and then enable or remove it. The status
below stays Open until QE has done that and the owner has accepted the story. BA does not edit bug status or tests.

## QE alignment (2026-12-30)

The disabled test "every zero-amount cash activity that L-01 accepts can be posted to the ledger" (option not taken)
is removed. In `L03ArithmeticOrderingEdgeSpec`:

- New, no Docker, runs in every build: "L-03 edge (B-006, C15 decided): every zero-amount cash activity L-01 accepts is
  refused ZERO_AMOUNT". The five types L-01 accepts are each refused with `ZeroAmountException` (code `ZERO_AMOUNT`) by
  `LedgerRepository.post`, `LedgerRepository.submit` and `Posting.linesFor`, and a JDBC double records zero statements,
  so nothing is written and no key is consumed. Observed: passes against the current code
  (`./gradlew :tests:specTest`, 2026-12-30).
- Kept and renamed (Integration, Docker, not run here): "L-03 edge (B-006, C15 decided): a zero-amount cash activity is
  refused with ZERO_AMOUNT and not stored" (checks the real table is empty).

No production change is needed. Close this bug when the owner accepts L-03.
