# B-044 A canonical file with a quoted header or leading blank lines crashes preview and confirm (NoSuchElementException)

**Story:** L-19 (AC1), L-20 (AC3), L-01 · **Severity:** major · **Status:** Fixed (CI run 47699363312 on 454b60c: F04 attack tests and the 7 Playwright tests pass)· **Round:** 1

## Reproduction

1. Exact command run (worktree `fin-wt`, branch `l-finish`):
   ```
   ./gradlew --init-script ../mirror.init.gradle.kts :tests:specTest --tests '*F04Ingestion*' --offline
   ```
   Test: `F04IngestionAttackSpec` "F04-2 near-miss first lines never crash the parser, and a canonical file that parsed
   before still parses".
2. Input A: the canonical header with every column quoted (`"idempotency_key","taxpayer_id",...`) and one valid row.
   Input B: the same file with one or two blank lines (`\n\n` or `\r\n`) before the header. `CanonicalCsv.parse` accepts
   both (its tokenizer unquotes and skips empty records). `BrokerFormats.parse(text, defaults)` is what preview and
   confirm call.

## Expected

The file parses as before L-19 (CANONICAL, one activity), or at worst a `HEADER_INVALID` file error. No exception.

## Actual

```
canonical quoted header: L-01 parser errors []; multi-format parse threw java.util.NoSuchElementException: List is empty.
canonical leading blank lines: ... threw java.util.NoSuchElementException: List is empty.
(9 assertion failures: three inputs, three assertions each)
```

## Notes

- `BrokerFormats.detectFile` reads the raw first line (`lineSequence().first()`), splits it on commas and compares text, so
  a quoted header or a blank first line detects as `null`. `unknownHeader` then calls
  `CanonicalCsv.parse(text).fileErrors.single()`, but the canonical parser found no error, so `single()` throws. Over HTTP
  that is a 500 on `/v1/imports/preview` and `/confirm` for a file that `POST /v1/imports` still imports. Spreadsheet
  exports commonly quote headers.
- Fix idea: detect from the tokenised first record (the same records the parsers use), or make `unknownHeader` fall back
  to a generic `HEADER_INVALID` when the canonical parser reports none.
