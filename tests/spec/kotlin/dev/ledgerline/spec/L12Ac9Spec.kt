package dev.ledgerline.spec

import dev.ledgerline.testsupport.SourceText
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain

/**
 * Story L-12 AC9 (each scenario runs from one command and ends with `reconcile`), as a wiring guard. The scenarios
 * themselves need Docker and run in CI; this spec checks, without Docker, that
 * - `./gradlew :tests:chaosTest` selects the chaos package (AC5, AC8) and `L12CrashRecoverySpec` (AC3, AC4, AC6, AC7);
 * - every AC3 to AC8 scenario ends through `reconcileAndReport`, which prints
 *   `CHAOS scenario=<name> result=PASS|FAIL events=<n>` and fails unless `reconcile` exits 0 with drift 0.
 */
class L12Ac9Spec : FunSpec({

    fun scenarioBodies(
        source: String,
        prefix: String,
    ): Map<String, String> {
        val starts = Regex("""test\(\s*"($prefix[^"]*)"""").findAll(source).toList()
        return starts.mapIndexed { i, m ->
            m.groupValues[1] to source.substring(m.range.first, starts.getOrNull(i + 1)?.range?.first ?: source.length)
        }.toMap()
    }

    test("L-12 AC9: :tests:chaosTest selects the chaos package and the AC3/AC4/AC6/AC7 crash-recovery spec") {
        val build = SourceText.read("tests/build.gradle.kts")
        build shouldContain """registerSuite("chaosTest", "dev.ledgerline.chaos""""
        build shouldContain """includeTestsMatching("dev.ledgerline.spec.L12CrashRecoverySpec")"""
        SourceText.read("CLAUDE.md") shouldContain "./gradlew :tests:chaosTest -PincludeIntegration"
    }

    test("L-12 AC9: scenarios AC3, AC4, AC6 and AC7 end by running reconcile and reporting (name, result, events)") {
        val src =
            SourceText.withoutComments(
                SourceText.read("tests/spec/kotlin/dev/ledgerline/spec/L12CrashRecoverySpec.kt"),
            )
        // AC3 and the three AC4 kill points run through killAndRecover; the other AC4, AC6 and the two AC7 scenarios
        // call finishScenario.
        src.substringAfter("fun killAndRecover(").substringBefore("test(\"L-12 AC3") shouldContain "finishScenario("
        scenarioBodies(src, "L-12 AC(4|6|7)").also { it.size shouldBeGreaterThanOrEqual 4 }.forEach { (name, body) ->
            if (!body.contains("killAndRecover(")) {
                (name to body.contains("finishScenario(")) shouldBe (name to true)
            }
        }
        src.substringAfter("fun L05Env.finishScenario(").substringBefore("}\n") shouldContain "reconcileAndReport(name)"
        val finish = src.substringAfter("fun L05Env.finishScenario(").substringBefore("}\n")
        finish shouldContain "driftOf(posted).shouldBeEmpty()"
    }

    test("L-12 AC9: scenarios AC5 and AC8 end through reconcileAndReport") {
        val src = SourceText.withoutComments(SourceText.read("tests/chaos/kotlin/dev/ledgerline/chaos/L12GapSpec.kt"))
        val bodies = scenarioBodies(src, "L-12 AC(5|8)")
        bodies.keys.size shouldBe 2
        bodies.forEach { (name, body) -> (name to body.contains("reconcileAndReport(")) shouldBe (name to true) }
    }

    test(
        "L-12 AC9: the reporter prints scenario name, PASS or FAIL and events consumed, and fails on drift",
    ) {
        val src =
            SourceText.withoutComments(
                SourceText.read("tests/support/kotlin/dev/ledgerline/testsupport/L12Chaos.kt"),
            )
        val fn = src.substringAfter("fun L05Env.reconcileAndReport(").substringBefore("\n}\n")
        fn shouldContain "CHAOS scenario=\$name result=\${if (ok) \"PASS\" else \"FAIL\"} "
        fn shouldContain "events=\${db.inboxEventIds().size}"
        fn shouldContain "run.exit == 0 && L10.summary(run.out).drift == 0"
        fn shouldContain "check(ok)"
    }
})
