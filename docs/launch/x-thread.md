# X thread draft (7 posts)

Draft for the owner to edit and post. Hypothesis, not a result: wording is untested. Before posting:
- Check that every number still matches `docs/benchmarks.md` (add run 3 only if F-10 is recorded).
- Verify official company handles yourself. Tags are optional; see tagging etiquette in `docs/build-plan.md`.
- Insert the video link and repo link where marked. Nothing here claims users, traction or accuracy beyond the cited numbers.

**1/7**
Your broker's book value isn't your tax cost basis. I built a ledger that shows the difference and explains it, line by line.
Independent side project, synthetic data only. 3-minute demo: [VIDEO]. Repo in the reply.

**2/7**
The problem: CRA says the cost in box 20 of a T5008 "may or may not reflect your adjusted cost base." In my synthetic demo, book value and
ACB differ (FX rates, superficial loss, commissions). Other tools may already compare the two; I wanted every number
traceable and replay-checked.

**3/7**
The architecture: CSV in, a funnel that checks an idempotency key plus payload hash, an append-only double-entry ledger in
Postgres, an outbox to Redpanda, a consumer that builds ACB pools, and a reconciler that replays everything and diffs it against
the live pools. [IMAGE: docs/architecture.md diagram]

**4/7**
The demo case: a synthetic holding with book value $8,420.00 and ACB $9,146.80. The difference, +$726.80, is explained by FX
$483.82 + superficial loss $214.46 + commission $28.52. The tool says "fully explained" only when the reasons add up to the cent.

**5/7**
The numbers (one run, GitHub runner, 4 vCPU, seed 42; details in docs/benchmarks.md):
- Full ACB replay: 396,053 events/s
- Batched CSV import: 2,392 rows/s (4.0x the unbatched run)
- 8 concurrent writers: 778 activities/s, p99 19.1 ms
No targets were set beforehand. [RUN 3 NUMBER: add only after F-10 is recorded, otherwise delete this line]

**6/7**
A decision I'd defend: corrections are a reversal plus a new activity, never an edit. I rejected in-place edits because yesterday's
replay and today's would disagree with no record why. Also rejected: floats (rounding drift breaks hash equality) and live FX
fetch (breaks replay determinism).

**7/7**
Limits: synthetic data, simplified model, provisional tax rules, quality gates still proposed, mutation score 88.0% on the calc module and 19.5% on
the ledger module (the Postgres code is only exercised by Docker tests). Not tax advice. No affiliation with any company.
Design inspired by public engineering writing, e.g. [LINK: Wealthsimple engineering post you actually read]. Repo: [REPO LINK]
