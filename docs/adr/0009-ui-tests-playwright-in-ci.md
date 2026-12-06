# 0009 UI is tested by Playwright in the compose smoke job

**Status:** Draft · **Date:** 2026-12-06 · **Drafted by:** agent (owner to rewrite)

## Context

Until F-05 the UI was checked only by `tsc`, source-text guard specs under `tests/spec/` and by eye. None of these
catches a runtime failure: a broken tab switch, a console error, a failed `/api` call, or a summary bar that does not
refresh after an import. The compose smoke job already runs the real stack and seeds taxpayer TP-0098 with
`scripts/demo.sh`, so a browser test can run against real data at little extra setup.

## Options considered

1. **Source guards only** (status quo): fast, no browser, but blind to runtime behaviour.
2. **Cypress**: mature, but a second runner and a heavier install; no advantage for four tabs.
3. **Manual checks**: free, but not repeatable and easy to skip.
4. **Playwright in the compose smoke job**: real Chromium against `vite preview` proxied to the running app.

## Decision

_Owner, in your own words._ Draft proposal: option 4. QE owns `tests/e2e/`; CI builds the UI, serves it with
`vite preview --port 5173`, runs `npx playwright test`, and uploads screenshots as the `ui-screenshots` artifact.

## Rejected alternatives and why

Source guards alone cannot see runtime errors; Cypress adds nothing Playwright lacks here; manual checks do not
gate a merge.

## Consequences

- Easier: regressions in navigation, data loading and post-import refresh fail CI; screenshots are reviewable.
- Harder: more CI time, a Chromium download on each run (`playwright install --with-deps`), a second `package.json`.
- Risk: flaky waits, because the pool consumer is asynchronous (the UI re-polls up to about 30 s after an import and the
  test allows the same). Watch for retries or timeouts in the job; that would mean this decision needs revisiting.
