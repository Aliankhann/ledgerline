package dev.ledgerline.spec

import dev.ledgerline.calc.AcbEngine
import dev.ledgerline.calc.AcbPool
import dev.ledgerline.calc.CaIta2026v1
import dev.ledgerline.calc.GainKind
import dev.ledgerline.calc.PoolStep
import dev.ledgerline.calc.PostedActivity
import dev.ledgerline.calc.RejectionCode
import dev.ledgerline.core.AccountType
import dev.ledgerline.core.ActivityType
import dev.ledgerline.testsupport.Activities
import dev.ledgerline.testsupport.L06Activities
import dev.ledgerline.testsupport.L18
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import java.time.LocalDate

/**
 * F-08 mutation-kill tests for the pure engine (`AcbEngine`, `CaIta2026v1`). Not a story: each test pins one boundary,
 * sign or rounding step that Pitest showed no existing test noticed. Expected values are structural identities of the
 * pooled-average definition (`ACB-SOLD = total ACB x sold / shares held`, ROC absorbed up to the ACB, gain = net proceeds
 * minus ACB sold) and of the rule set's own documented rounding (`ROUND-MODE`, half up away from zero); no tax figure
 * is invented here. See `tests/fixtures/l06/` and `tests/fixtures/cra/` for the cited worked examples.
 */
class F08MutationKillSpecEngine : FunSpec({
    val rules = CaIta2026v1
    val engine = AcbEngine(rules)
    val sec = "SYN-F08"
    val share = Activities.SHARE
    val unit = rules.acbUnitsPerCent
    val day = LocalDate.parse("2025-05-05")

    fun buy(
        key: String,
        shares: Long,
        cents: Long,
        entry: Long,
        commission: Long = 0,
        date: LocalDate = day,
    ) = L18.buy(key, sec, date, shares, cents, entry, commission = commission)

    fun sell(
        key: String,
        shares: Long,
        cents: Long,
        entry: Long,
        commission: Long = 0,
        date: LocalDate = day.plusDays(1),
        settlement: LocalDate? = null,
    ) = L18.sell(key, sec, date, shares, cents, entry, commission = commission, settlement = settlement)

    fun apply(
        pool: AcbPool,
        p: PostedActivity,
    ): PoolStep.Applied = engine.apply(pool, p).shouldBeInstanceOf<PoolStep.Applied>()

    fun poolOf(vararg ps: PostedActivity): AcbPool =
        ps.fold(AcbPool.empty(Activities.TAXPAYER, sec)) { pool, p -> apply(pool, p).pool }

    test(
        "F-08 check: a sell of exactly the shares held is accepted, one unit more is rejected with held and requested",
    ) {
        val pool = poolOf(buy("b", 10 * share, 100_000, 1))
        engine.check(pool, sell("s-eq", 10 * share, 1, 2).activity) shouldBe null
        val over = sell("s-over", 10 * share + 1, 1, 3)
        val rejection = engine.check(pool, over.activity)!!
        rejection.code shouldBe RejectionCode.INSUFFICIENT_SHARES
        rejection.held shouldBe 10 * share
        rejection.requested shouldBe 10 * share + 1
        rejection.idempotencyKey shouldBe "s-over"
        rejection.taxpayerId shouldBe Activities.TAXPAYER
        rejection.securityId shouldBe sec
        rejection.message shouldContain "10000000 shares held, 10000001 requested"
        rejection.message shouldContain "10^-6"
        val step = engine.apply(pool, over).shouldBeInstanceOf<PoolStep.Rejected>()
        step.pool shouldBe pool
    }

    test(
        "F-08 check: no quantity counts as zero; non-sells and registered sells are never rejected",
    ) {
        val empty = AcbPool.empty(Activities.TAXPAYER, sec)
        val noQty = sell("s0", 0, 0, 1).activity.copy(quantity = null)
        engine.check(empty, noQty) shouldBe null
        engine.check(empty, buy("b-big", 5 * share, 100, 2).activity) shouldBe null
        val tfsaSell =
            L06Activities.trade(
                "tfsa-s", ActivityType.SELL, day, sec, 5 * share, 100, 0, 3,
                accountId = L06Activities.TFSA, accountType = AccountType.TFSA,
            )
        engine.check(empty, tfsaSell.activity) shouldBe null
        val step = apply(empty, tfsaSell)
        step.pool shouldBe empty
        step.gains.shouldBeEmpty()
        step.explanation.ruleIds shouldBe setOf("POOL-REGISTERED-EXCL")
        step.explanation.text shouldBe "Registered account: not in the pool"
        step.explanation.ruleSetId shouldBe "CA-ITA-2026.1"
    }

    test("F-08 apply: an activity type that does not touch the pool leaves it unchanged with DATE-BASIS") {
        val pool = poolOf(buy("b", 4 * share, 4_000, 1))
        val dividend =
            L06Activities.trade("div", ActivityType.DIVIDEND, day, sec, 0, 500, 0, 2)
        val step = apply(pool, dividend)
        step.pool shouldBe pool
        step.gains.shouldBeEmpty()
        step.explanation.ruleIds shouldBe setOf("DATE-BASIS")
        step.explanation.text shouldBe "Activity type does not affect the pool"
    }

    test(
        "F-08 buy: cost is amount + commission in internal units; the commission share is recorded",
    ) {
        val step = apply(AcbPool.empty(Activities.TAXPAYER, sec), buy("b", 3 * share, 10_000, 7, commission = 995))
        step.pool.shares shouldBe 3 * share
        step.pool.totalAcb shouldBe (10_000 + 995) * unit
        step.gains.shouldBeEmpty()
        step.explanation.ruleIds shouldBe setOf("DATE-BASIS", "POOL-IDENTICAL", "COST-BUY-COMMISSION", "ROUND-SCALE")
        step.explanation.text shouldBe "Buy added to the pool"
        val change = step.pool.history.single()
        change.entryId shouldBe 7
        change.activityId shouldBe "act-b"
        change.taxDate shouldBe day
        change.sharesDelta shouldBe 3 * share
        change.acbDelta shouldBe (10_000 + 995) * unit
        change.ruleIds shouldBe step.explanation.ruleIds
        change.ruleAmounts shouldBe mapOf("COST-BUY-COMMISSION" to 995 * unit)
    }

    test("F-08 buy: a buy with no quantity and no cost changes nothing and writes no history row") {
        val empty = AcbPool.empty(Activities.TAXPAYER, sec)
        val noop = buy("b0", 0, 0, 1)
        apply(empty, noop).pool.history.shouldBeEmpty()
        // A free (zero-cost) buy of shares still moves the pool and is recorded: only both deltas zero skip the row.
        val free = apply(empty, buy("b-free", 2 * share, 0, 2)).pool
        free.shares shouldBe 2 * share
        free.totalAcb shouldBe 0
        free.history.size shouldBe 1
        // A cost with no shares is recorded too.
        val costOnly = apply(empty, buy("b-cost", 0, 50, 3)).pool
        costOnly.history.size shouldBe 1
        costOnly.totalAcb shouldBe 50 * unit
    }

    test("F-08 sell: partial sell removes ACB pro rata, rounding the removal down at internal scale") {
        // 3 shares for 100 cents: ACB 1_000_000 units; selling 1 share removes floor(1_000_000 / 3) = 333_333.
        val pool = poolOf(buy("b", 3 * share, 100, 1))
        val step = apply(pool, sell("s", 1 * share, 60, 2, commission = 5))
        val acbSold = 1_000_000L / 3
        step.pool.shares shouldBe 2 * share
        step.pool.totalAcb shouldBe 1_000_000 - acbSold
        val gain = step.gains.single()
        gain.kind shouldBe GainKind.DISPOSITION
        gain.activityId shouldBe "act-s"
        gain.taxDate shouldBe day.plusDays(1)
        gain.acbSold shouldBe acbSold
        gain.gain shouldBe (60 - 5) * unit - acbSold
        gain.gainCents shouldBe rules.toReportedCents(gain.gain)
        gain.ruleIds shouldBe setOf("ACB-SOLD", "PROCEEDS-SELL-COMMISSION", "ROUND-MODE", "ROUND-BOUNDARY")
        step.explanation.ruleIds shouldBe
            setOf("DATE-BASIS", "POOL-IDENTICAL", "ACB-SOLD", "PROCEEDS-SELL-COMMISSION", "ROUND-SCALE")
        step.explanation.text shouldBe "Sell removed shares at pool average ACB"
        val change = step.pool.history.last()
        change.sharesDelta shouldBe -share
        change.acbDelta shouldBe -acbSold
        change.ruleIds shouldBe step.explanation.ruleIds
        change.ruleAmounts shouldBe emptyMap()
    }

    test("F-08 sell: commission reduces proceeds; selling everything empties the pool and the loss is negative") {
        val pool = poolOf(buy("b", 4 * share, 1_000, 1))
        val step = apply(pool, sell("s", 4 * share, 900, 2, commission = 30))
        step.pool.shares shouldBe 0
        step.pool.totalAcb shouldBe 0
        val gain = step.gains.single()
        gain.acbSold shouldBe 1_000 * unit
        gain.gain shouldBe (900 - 30 - 1_000) * unit
        gain.gainCents shouldBe -130
    }

    test("F-08 sell: a zero-quantity sell is a no-op with only ACB-SOLD") {
        val pool = poolOf(buy("b", 4 * share, 1_000, 1))
        val step = apply(pool, sell("s0", 0, 500, 2))
        step.pool shouldBe pool
        step.gains.shouldBeEmpty()
        step.explanation.ruleIds shouldBe setOf("ACB-SOLD")
        step.explanation.text shouldBe "Zero-quantity sell does not affect the pool"
    }

    test("F-08 sell: the gain line is dated by the settlement date when there is one") {
        val pool = poolOf(buy("b", 1 * share, 1_000, 1))
        val settle = day.plusDays(3)
        val gain = apply(pool, sell("s", 1 * share, 1_100, 2, settlement = settle)).gains.single()
        gain.taxDate shouldBe settle
        apply(pool, sell("s", 1 * share, 1_100, 2)).gains.single().taxDate shouldBe day.plusDays(1)
    }

    test("F-08 return of capital: below, exactly at and above the ACB") {
        val pool = poolOf(buy("b", 2 * share, 1_000, 1))

        fun roc(
            key: String,
            cents: Long,
        ) = L06Activities.roc(key, day.plusDays(2), sec, cents, seq = 9)

        val below = apply(pool, roc("r1", 400))
        below.pool.totalAcb shouldBe 600 * unit
        below.pool.shares shouldBe 2 * share
        below.gains.shouldBeEmpty()
        below.explanation.ruleIds shouldBe setOf("DATE-BASIS", "ROC-REDUCES-ACB", "ROUND-SCALE")
        below.explanation.text shouldBe "Return of capital reduced ACB"
        below.pool.history.last().acbDelta shouldBe -400 * unit
        below.pool.history.last().sharesDelta shouldBe 0

        val exact = apply(pool, roc("r2", 1_000))
        exact.pool.totalAcb shouldBe 0
        exact.gains.shouldBeEmpty()
        exact.explanation.ruleIds shouldBe setOf("DATE-BASIS", "ROC-REDUCES-ACB", "ROUND-SCALE")

        val above = apply(pool, roc("r3", 1_250))
        above.pool.totalAcb shouldBe 0
        above.pool.shares shouldBe 2 * share
        above.pool.history.last().acbDelta shouldBe -1_000 * unit
        val deemed = above.gains.single()
        deemed.kind shouldBe GainKind.DEEMED_GAIN_ROC
        deemed.gain shouldBe 250 * unit
        deemed.gainCents shouldBe 250
        deemed.acbSold shouldBe 0
        deemed.taxDate shouldBe day.plusDays(2)
        deemed.activityId shouldBe "act-r3"
        deemed.ruleIds shouldBe setOf("ROC-NEG-GAIN", "ROC-NEG-DATE", "ROUND-MODE", "ROUND-BOUNDARY")
        above.explanation.ruleIds shouldBe
            setOf("DATE-BASIS", "ROC-REDUCES-ACB", "ROUND-SCALE", "ROC-NEG-GAIN", "ROC-NEG-RESET", "ROC-NEG-DATE")
    }

    test("F-08 return of capital: a zero amount on an empty pool writes no history row") {
        val empty = AcbPool.empty(Activities.TAXPAYER, sec)
        apply(empty, L06Activities.roc("r0", day, sec, 0, seq = 1)).pool.history.shouldBeEmpty()
    }

    test("F-08 acbPerShareCents: empty pool is 0; display value is rounded half up at the cent") {
        engine.acbPerShareCents(AcbPool.empty(Activities.TAXPAYER, sec)) shouldBe 0
        // 2 shares for 101 cents: 50.5 cents a share, exactly half, rounds away from zero to 51.
        engine.acbPerShareCents(poolOf(buy("b", 2 * share, 101, 1))) shouldBe 51
        // 3 shares for 100 cents: 33.33.. cents a share rounds to 33.
        engine.acbPerShareCents(poolOf(buy("b3", 3 * share, 100, 2))) shouldBe 33
        // Half a share: per whole share is twice the ACB.
        engine.acbPerShareCents(poolOf(buy("bh", share / 2, 100, 3))) shouldBe 200
    }

    test("F-08 ROUND-MODE: half up away from zero, at every side of the half and for negatives") {
        val u = rules.acbUnitsPerCent
        rules.toReportedCents(0) shouldBe 0
        rules.toReportedCents(u / 2 - 1) shouldBe 0
        rules.toReportedCents(u / 2) shouldBe 1
        rules.toReportedCents(u / 2 + 1) shouldBe 1
        rules.toReportedCents(u) shouldBe 1
        rules.toReportedCents(u + u / 2 - 1) shouldBe 1
        rules.toReportedCents(u + u / 2) shouldBe 2
        rules.toReportedCents(-(u / 2 - 1)) shouldBe 0
        rules.toReportedCents(-(u / 2)) shouldBe -1
        rules.toReportedCents(-(u + u / 2 - 1)) shouldBe -1
        rules.toReportedCents(-(u + u / 2)) shouldBe -2
        rules.toReportedCents(-u) shouldBe -1
        rules.toReportedCents(Long.MAX_VALUE) shouldBe Long.MAX_VALUE / u + (if (Long.MAX_VALUE % u * 2 >= u) 1 else 0)
    }

    test("F-08 rule set constants: id, scale and the full rule id set") {
        rules.id shouldBe "CA-ITA-2026.1"
        rules.acbUnitsPerCent shouldBe 10_000L
        rules.ruleIds.containsAll(
            listOf("SL-DEFINITION", "SL-WINDOW", "SL-IDENTICAL", "SL-HELD-END", "SL-PARTIAL", "SL-REGISTERED"),
        ) shouldBe true
        rules.ruleIds.contains("UNEXPLAINED") shouldBe true
    }

    test("F-08 DATE-BASIS and SL-WINDOW: settlement date wins; the window is 30 days either side, inclusive") {
        val a = buy("b", share, 100, 1).activity
        rules.taxDate(a) shouldBe day
        rules.taxDate(a.copy(settlementDate = day.plusDays(2))) shouldBe day.plusDays(2)
        val w = rules.superficialWindow(LocalDate.parse("2024-03-31"))
        w.start shouldBe LocalDate.parse("2024-03-01")
        w.endInclusive shouldBe LocalDate.parse("2024-04-30")
    }

    test("F-08 SL-PARTIAL: least(S, P, B) / S x L rounded down; zero when any input leaves nothing to deny") {
        // Citation: CRA TI 2004-0073011E5 (tests/fixtures/cra/cra-ti-2004-0073011e5-partial-sl.properties): S=50, P=20,
        // B=20 gives 20/50 of the loss. Scaled to 10^-6 shares, loss 1_000 units: 400.
        rules.superficialLossDenied(50 * share, 20 * share, 20 * share, 1_000) shouldBe 400
        // Each of the three inputs can be the least.
        rules.superficialLossDenied(10, 4, 7, 1_000) shouldBe 400
        rules.superficialLossDenied(10, 7, 4, 1_000) shouldBe 400
        rules.superficialLossDenied(10, 10, 10, 1_000) shouldBe 1_000
        rules.superficialLossDenied(10, 40, 70, 1_000) shouldBe 1_000
        // Rounded down, never up.
        rules.superficialLossDenied(3, 1, 1, 1_000) shouldBe 333
        rules.superficialLossDenied(3, 2, 3, 1_000) shouldBe 666
        // One unit of loss, a third of the sale: 0.
        rules.superficialLossDenied(3, 1, 3, 1) shouldBe 0
        // Nothing to deny.
        rules.superficialLossDenied(10, 0, 10, 1_000) shouldBe 0
        rules.superficialLossDenied(10, 10, 0, 1_000) shouldBe 0
        rules.superficialLossDenied(10, 10, 10, 0) shouldBe 0
        rules.superficialLossDenied(10, 10, 10, -5) shouldBe 0
        rules.superficialLossDenied(0, 10, 10, 1_000) shouldBe 0
        rules.superficialLossDenied(-10, 10, 10, 1_000) shouldBe 0
        rules.superficialLossDenied(10, -3, 10, 1_000) shouldBe 0
        rules.superficialLossDenied(10, 10, -3, 1_000) shouldBe 0
        // The product loss x matched overflows a Long; the answer is still exact.
        val big = 9_000_000_000_000_000_000L
        rules.superficialLossDenied(big, big / 2, big, big) shouldBe big / 2
        rules.superficialLossDenied(Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE) shouldBe
            Long.MAX_VALUE
    }
})
