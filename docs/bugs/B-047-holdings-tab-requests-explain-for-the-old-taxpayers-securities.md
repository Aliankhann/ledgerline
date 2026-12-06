# B-047 Holdings tab asks /explain for the previous taxpayer's securities after the taxpayer changes

**Story:** L-23 (found by F-05) · **Severity:** minor · **Status:** Fixed (CI run 47699363312 on 454b60c: F04 attack tests and the 7 Playwright tests pass)· **Round:** 1

## Reproduction

1. Real compose stack after `scripts/demo.sh` (CI smoke job, run 47696627505, commit 272ed68):
   ```
   cd tests/e2e && UI_URL=http://localhost:5173 npx playwright test
   ```
   Test `dashboard.spec.ts:121` "Holdings: SYN-DEMO row opens the timeline with three reasons and the explained footer".
2. The dashboard opens on the default taxpayer (TP-0001, holdings SYN-AAA, SYN-BBB, SYN-CCC); the test types TP-0098.

## Expected

No console error and no failed `/api` request. Each `/explain` request names a security that belongs to the taxpayer in the URL.

## Actual

```
http 404: GET http://localhost:5173/api/v1/holdings/TP-0098/SYN-CCC/explain
http 404: GET http://localhost:5173/api/v1/holdings/TP-0098/SYN-BBB/explain
console: Failed to load resource: the server responded with a status of 404 (Not Found)  (twice)
```

Tests 5 to 7 of the file did not run (serial mode stops after the failure).

## Notes

- Cause (reading `ui/src/AcbVsBook.tsx` and `useTaxpayerData.ts`): the explain effect depends on `[taxpayer, view]` and builds the URL from the
  `taxpayer` prop. When the taxpayer changes there is one render with the new `taxpayer` and the old `view`; the hook clears `book` only inside its
  own effect. So the old holdings are explained under the new taxpayer.
- Effect on users: spurious 404s and, if the responses arrive late, a holding badge for the wrong taxpayer.
- Fix direction (Dev): use `view.taxpayerId` for the URL and skip the effect while `view.taxpayerId !== taxpayer`; ignore responses after cleanup.
