package dev.ledgerline.spec

import dev.ledgerline.calc.AcbEngine
import dev.ledgerline.calc.CaIta2026v1
import dev.ledgerline.calc.Correction
import dev.ledgerline.calc.ExplainStatus
import dev.ledgerline.calc.ExplanationFooter
import dev.ledgerline.calc.PluginReplay
import dev.ledgerline.calc.PoolKey
import dev.ledgerline.calc.PoolRecomputer
import dev.ledgerline.calc.Reason
import dev.ledgerline.calc.TaxYearReport
import dev.ledgerline.core.AccountType
import dev.ledgerline.core.ActivityType
import dev.ledgerline.testsupport.Activities
import dev.ledgerline.testsupport.L06Activities
import dev.ledgerline.testsupport.L18
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import java.time.LocalDate

/**
 * F-08 mutation-kill tests for the smaller calc classes (`PoolRecomputer`, `PluginReplay`, `ExplanationFooter`), for
 * the L-16 warning order in the tax year report, and for two superficial-loss paths the main L-07 specs leave open
 * (a registered buy outside the window, and a replacement bought shared by three sales). SHA-256 vectors are the
 * FIPS 180-2 / RFC 6234 test vectors for "abc" and the empty string.
 */
class F08MutationKillSpecMisc : FunSpec({
    val rules = CaIta2026v1
    val unit = rules.acbUnitsPerCent
    val engine = AcbEngine(rules)
    val tp = Activities.TAXPAYER
    val share = Activities.SHARE
    val sec = "SYN-F08"

    fun d(s: String) = LocalDate.parse(s)

    val first = d("2025-01-02")

    test("F-08 ExplanationFooter: matches, explained, discrepancy, and zero-amount reasons that do not count") {
        fun r(
            id: String,
            cents: Long,
        ) = Reason(id, "t", emptyList(), cents)

        val matches = ExplanationFooter.of(0, emptyList())
        matches shouldBe ExplanationFooter.Footer(ExplainStatus.MATCHES, true, 0, 0)

        val explained = ExplanationFooter.of(500, listOf(r("A", 500)))
        explained shouldBe ExplanationFooter.Footer(ExplainStatus.EXPLAINED, true, 1, 0)

        val withZero = ExplanationFooter.of(300, listOf(r("A", 300), r("W", 0), r("UNEXPLAINED", 0)))
        withZero shouldBe ExplanationFooter.Footer(ExplainStatus.EXPLAINED, true, 1, 0)

        val flagged = ExplanationFooter.of(500, listOf(r("A", 300), r("UNEXPLAINED", 200)))
        flagged shouldBe ExplanationFooter.Footer(ExplainStatus.DISCREPANCY, false, 2, 200)

        val short = ExplanationFooter.of(500, listOf(r("A", 200)))
        short shouldBe ExplanationFooter.Footer(ExplainStatus.DISCREPANCY, false, 1, 300)

        val over = ExplanationFooter.of(100, listOf(r("A", 300)))
        over shouldBe ExplanationFooter.Footer(ExplainStatus.DISCREPANCY, false, 1, -200)

        // Negative differences work the same way.
        ExplanationFooter.of(-500, listOf(r("A", -500))) shouldBe
            ExplanationFooter.Footer(ExplainStatus.EXPLAINED, true, 1, 0)
    }

    test("F-08 TaxYearReport.build: warnings are ordered by security, then by rule id") {
        val acts =
            listOf(
                L18.buy("b", "SYN-C", first, share, 100, 1),
                L18.transferIn("t-b", "SYN-B", d("2025-02-01"), 3 * share, 10),
                L18.transferIn("t-a", "SYN-A", d("2025-02-01"), 3 * share, 20),
                L18.sell("o-a", "SYN-A", d("2025-02-02"), 5 * share, 500, 21),
            )
        val warnings = TaxYearReport.build(acts, tp, 2025).warnings
        warnings.map { it.ruleId to it.entryIds } shouldBe
            listOf(
                "DATA-GAP-OVERSELL" to listOf(21L),
                "DATA-GAP-TRANSFER-NO-COST" to listOf(20L),
                "DATA-GAP-TRANSFER-NO-COST" to listOf(10L),
            )
    }

    test("F-08 PoolRecomputer: a correction on the same tax date as kept history re-applies that date once") {
        val a = L18.buy("a", sec, first, 10 * share, 100_000, 1)
        val late = L18.buy("late", sec, first, 5 * share, 50_000, 2)
        val key = PoolKey(tp, sec)
        val pools = engine.replay(listOf(a)).pools
        val result = PoolRecomputer(engine).recomputeFrom(pools, listOf(a), Correction(emptySet(), listOf(late)))
        result.fromDate shouldBe first
        val changed = result.changedPools.getValue(key)
        changed.shares shouldBe 15 * share
        changed.totalAcb shouldBe 150_000L * unit
        changed.history.size shouldBe 2
        result.unchangedPools shouldBe emptyMap()
        result.outputHash shouldBe engine.replay(listOf(a, late)).outputHash
    }

    test("F-08 PoolRecomputer: only touched pools change; an untouched pool missing from the live map is rebuilt") {
        val a = L18.buy("a", sec, first, 10 * share, 100_000, 1)
        val b = L18.buy("b", "SYN-B", first, 4 * share, 40_000, 2)
        val reg =
            L06Activities.trade(
                "reg", ActivityType.BUY, d("2024-01-01"), sec, share, 10, 0, 3,
                accountId = L06Activities.TFSA, accountType = AccountType.TFSA,
            )
        val live = engine.replay(listOf(a, b)).pools.filterKeys { it.securityId == sec }
        val late = L18.buy("late", sec, d("2025-02-01"), 5 * share, 50_000, 4)
        val result = PoolRecomputer(engine).recomputeFrom(live, listOf(a, b), Correction(emptySet(), listOf(late, reg)))
        // The registered activity is touched but not in a pool: it must not pull the start date back to 2024.
        result.fromDate shouldBe d("2025-02-01")
        result.changedPools.keys shouldBe setOf(PoolKey(tp, sec))
        result.unchangedPools.keys shouldBe setOf(PoolKey(tp, "SYN-B"))
        result.unchangedPools.getValue(PoolKey(tp, "SYN-B")).shares shouldBe 4 * share
        result.unchangedPools.getValue(PoolKey(tp, "SYN-B")).totalAcb shouldBe 40_000L * unit
        // The kept history is exactly the changes before the start date.
        result.changedPools.getValue(PoolKey(tp, sec)).history.map { it.entryId } shouldBe listOf(1L, 4L)
    }

    test("F-08 PoolRecomputer: a reversal removes the activity; a redelivered correction changes nothing") {
        val a = L18.buy("a", sec, first, 10 * share, 100_000, 1)
        val b = L18.buy("b", sec, d("2025-02-01"), 5 * share, 50_000, 2)
        val live = engine.replay(listOf(a, b)).pools
        val recomputer = PoolRecomputer(engine)
        val reversed = recomputer.recomputeFrom(live, listOf(a, b), Correction(setOf(b.activityId), emptyList()))
        reversed.fromDate shouldBe d("2025-02-01")
        reversed.changedPools.getValue(PoolKey(tp, sec)).shares shouldBe 10 * share
        reversed.unchangedPools shouldBe emptyMap()
        // The reversal already applied (the reversed activity is gone from history, the replacement is present).
        val already = recomputer.recomputeFrom(live, listOf(a), Correction(setOf(b.activityId), emptyList()))
        already.changedPools shouldBe emptyMap()
        already.unchangedPools shouldBe live
        already.fromDate shouldBe null
        already.rejections.shouldBeEmpty()
        already.outputHash shouldBe engine.replay(listOf(a)).outputHash
        // An added activity not yet in history is not a redelivery, even though nothing is reversed.
        val fresh =
            recomputer.recomputeFrom(
                live,
                listOf(a, b),
                Correction(emptySet(), listOf(L18.buy("c", sec, d("2025-03-01"), share, 10, 3))),
            )
        fresh.changedPools.keys shouldBe setOf(PoolKey(tp, sec))
    }

    test("F-08 PluginReplay.canonicalOrder: effective date, then source sequence, then idempotency key") {
        fun act(
            key: String,
            date: String,
            seq: Long,
        ) = Activities.activity(key, ActivityType.DEPOSIT, d(date), 100, sourceSeq = seq)
        // Date decides over sequence and key.
        PluginReplay.canonicalOrder(listOf(act("a", "2025-02-02", 1), act("z", "2025-02-01", 9)))
            .map { it.idempotencyKey } shouldBe listOf("z", "a")
        // Same date: sequence decides over key.
        PluginReplay.canonicalOrder(listOf(act("a", "2025-02-01", 9), act("z", "2025-02-01", 1)))
            .map { it.idempotencyKey } shouldBe listOf("z", "a")
        // Same date and sequence: key decides, whatever the arrival order.
        PluginReplay.canonicalOrder(listOf(act("b", "2025-02-01", 1), act("a", "2025-02-01", 1)))
            .map { it.idempotencyKey } shouldBe listOf("a", "b")
        PluginReplay.canonicalOrder(listOf(act("a", "2025-02-01", 1), act("b", "2025-02-01", 1)))
            .map { it.idempotencyKey } shouldBe listOf("a", "b")
    }

    test("F-08 PluginReplay.sha256Hex: published test vectors, lower-case hex, UTF-8") {
        PluginReplay.sha256Hex("abc") shouldBe "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        PluginReplay.sha256Hex("") shouldBe "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
    }

    // ---- superficial-loss paths ----

    val sale = d("2025-08-15")

    test("F-08 SL-HELD-END: a registered buy outside the window does not count as held at its end") {
        val tfsaOutside =
            L06Activities.trade(
                "tfsa-old", ActivityType.BUY, d("2025-02-01"), sec, 10 * share, 60_000, 0, 2,
                accountId = L06Activities.TFSA, accountType = AccountType.TFSA,
            )
        val acts =
            listOf(
                L18.buy("b0", sec, first, 10 * share, 100_000, 1),
                tfsaOutside,
                L18.sell("s", sec, sale, 10 * share, 50_000, 3),
                L18.buy("r", sec, sale.plusDays(5), 10 * share, 60_000, 4),
                L18.sell("s2", sec, sale.plusDays(10), 10 * share, 60_000, 5),
            )
        // Everything bought in the window is gone by its end, and the old TFSA shares were not bought in it: B = 0.
        val r = engine.replaySuperficial(acts).sales.first { it.activityId == "act-s" }
        r.denied shouldBe 0
        r.triggers.shouldBeEmpty()
    }

    test("F-08 SL: a replacement buy used by one sale is reduced for the next, three sales deep") {
        val acts =
            listOf(
                L18.buy("b0", sec, first, 20 * share, 200_000, 1),
                L18.sell("s1", sec, sale, 3 * share, 10_000, 2),
                L18.sell("s2", sec, sale.plusDays(1), 3 * share, 10_000, 3),
                L18.sell("s3", sec, sale.plusDays(2), 5 * share, 20_000, 4),
                L18.buy("r", sec, sale.plusDays(3), 10 * share, 60_000, 5),
            )
        val sales = engine.replaySuperficial(acts).sales.associateBy { it.activityId }
        sales.getValue("act-s1").triggers.single().shares shouldBe 3 * share
        sales.getValue("act-s2").triggers.single().shares shouldBe 3 * share
        // 10 bought, 6 already matched: 4 left for a sale of 5, so four fifths of its 300.00 loss is denied.
        val s3 = sales.getValue("act-s3")
        s3.triggers.single().shares shouldBe 4 * share
        s3.denied shouldBe 30_000L * unit * 4 / 5
        s3.reportedGain shouldBe -30_000L * unit + s3.denied
    }
})
