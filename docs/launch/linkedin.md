# LinkedIn post draft (about 200 words)

Draft for the owner to edit and post. Numbers must match `docs/benchmarks.md` at posting time. No claims of users, traction or
accuracy. Replace the bracketed items.

---

Your broker's book value isn't your tax cost basis. I built a ledger that shows the difference and itemises it, in a synthetic demo.

In my synthetic demo, a holding shows book value $8,420.00 against an ACB of $9,146.80. The +$726.80 gap is explained by FX
($483.82), a superficial-loss add-back ($214.46) and missing commission ($28.52).

What I built: an append-only double-entry ledger, an outbox into Redpanda, a streaming ACB engine, and a reconciler that replays
all history and checks it against the live numbers. Measured on one GitHub runner (4 vCPU, seed 42): 396,053 events/s full replay,
2,392 rows/s batched import, 778 activities/s with 8 writers (p99 19.1 ms).

What I learned: AI agents with strict roles (analyst, test engineer, developer) found real bugs, but the owner still has to decide
the tax rules. Corrections are a reversal plus a new entry, never an edit; I rejected floats and live FX fetches because both
break replay determinism.

Limits: synthetic data, simplified model, provisional tax rules, quality thresholds still proposed, mutation score 88.0% (calc) and 19.5% (ledger,
mostly Docker-only code). Not tax advice. Independent project, no affiliation with any company.

Repo and 3-minute demo: [LINKS]. Design inspired by [LINK: public engineering post you actually read].
