package dev.ledgerline.spec

import dev.ledgerline.app.IngestionService
import dev.ledgerline.app.SubmitResult
import dev.ledgerline.bench.BenchConfig
import dev.ledgerline.bench.BenchHarness
import dev.ledgerline.ingest.CanonicalCsv
import dev.ledgerline.ingest.SyntheticGenerator
import dev.ledgerline.ledger.LedgerRepository
import dev.ledgerline.testsupport.Integration
import dev.ledgerline.testsupport.PostgresLedger
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain

/**
 * Story L-13 AC7, the part that exists today: a run in which the funnel rejects any activity does not return numbers.
 *
 * NOT COVERED (not built; listed for the owner, no production change made): the `INVALID` report status with the
 * reason at the top, the non-zero exit code of a command, and "no row appended to `docs/benchmarks.md`". There is no
 * `make bench` and no report writer with a status; `BenchHarness.run` throws, so no `BenchResults` exist to render.
 * The other half of AC7 (reconcile drift after the run) is `ReplayBench.reconcileExit`, tested in L-10.
 */
class L13Ac7Spec : FunSpec({

    test(
        "L-13 AC7 (rejection part): a rejected activity makes the run throw, so there is nothing to report",
    )
        .config(tags = setOf(Integration)) {
            PostgresLedger().use { pg ->
                val ds = pg.freshDatabase().app
                // The harness's first generated activity (seed 42), re-posted under the same key with a different
                // amount.
                val first = CanonicalCsv.parse(SyntheticGenerator.generate(42L, 1, 2024)).activities.first()
                val poisoned = first.copy(amountMinor = first.amountMinor + 1)
                val posted = IngestionService(LedgerRepository(ds)).submit(poisoned)
                (posted as SubmitResult.Accepted).alreadyExisted shouldBe false
                val failure =
                    shouldThrow<IllegalStateException> { BenchHarness.run(BenchConfig(seed = 42, activities = 10), ds) }
                failure.message shouldContain "rejected"
                failure.message shouldContain "KeyMismatch"
            }
        }
})
