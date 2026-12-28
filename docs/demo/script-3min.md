# Demo script (3 minutes)

Matches the real demo on this branch (`scripts/demo.sh`, the four-tab dashboard, `make reconcile`). All data is synthetic. This
replaces the Grafana lag step in `docs/build-plan.md`; there is no Grafana panel. Record at 1080p, large fonts, captions on,
no secrets visible. Synthetic data, simplified model, not tax advice.

Setup before recording: `docker compose up -d --build --wait`, `bash scripts/demo.sh` (it exits non-zero unless `SYN-DEMO` is
fully explained), `cd ui && npm ci && npm run dev`, open taxpayer `TP-0098`.

| Time | Say | Show |
| --- | --- | --- |
| 0:00 | "Your broker's book value isn't your tax cost basis. Here is a ledger that explains the difference." | Title card, one line |
| 0:15 | "I upload a synthetic CSV. Nothing is saved until I confirm." | `#upload`: pick `docs/demo/sample-trades.csv`; preview shows new rows, the rejected bad-date row, and the data gap. Confirm. |
| 0:40 | "Upload it again: every row is a duplicate and nothing changes." | Pick the file again; all rows DUPLICATE |
| 1:00 | "The flagship holding: book value $8,420.00, ACB $9,146.80, difference +$726.80." | `#holdings`, open `SYN-DEMO` timeline |
| 1:15 | "Three reasons: FX $483.82, superficial loss $214.46, commission $28.52. Together exactly $726.80, so it says fully explained." | Reasons list and the footer; click a reason to its trade |
| 1:50 | "Your tax year, with the denied loss, and a CSV." | `#your-year` (2025): the XYZ sale, proceeds $6,500, ACB $4,000, gain $2,440; download CSV |
| 2:10 | "Data checks lists what's missing and what to do." | `#data-checks` |
| 2:20 | "The proof: replay every activity and compare to the live pools." | Terminal: `make reconcile`; show drift 0 and equal hashes |
| 2:40 | "Measured on one CI runner: 396,053 events/s replay, 2,392 rows/s import, 778 activities/s with 8 writers." | `docs/benchmarks.md` table or the bench report; say "one run, 4 vCPU, seed 42" |
| 2:55 | "Repo link. Synthetic data, simplified model, provisional tax rules, not tax advice. Next: a real broker adapter." | Repo URL |

Notes for the recorder:
- The numbers in the 2:40 row must be re-checked against `docs/benchmarks.md` before recording.
- **Single-writer figure:** do not quote one on camera. Four runs gave 162 to 586 activities/s (shared-runner variance;
  `docs/benchmarks.md` runs 1 to 4); F-10 tuning was tried, missed its 1,000/s target and was reverted.
- Not in this demo (no test or screen backs a claim in the time): crash recovery and late correction. Chaos and correction tests
  exist (`L12CrashRecoverySpec`, `L09RecomputeSpec`); add a segment only if you can run it live. The 60-second social cut is
  0:00 to 0:15, 1:00 to 1:50, then 2:20 to 2:40.
