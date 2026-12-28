package dev.ledgerline.spec

import dev.ledgerline.app.PreviewStatus
import dev.ledgerline.calc.AcbEngine
import dev.ledgerline.calc.CaIta2026v1
import dev.ledgerline.calc.HoldingExplanation
import dev.ledgerline.calc.PoolKey
import dev.ledgerline.calc.PostedActivity
import dev.ledgerline.calc.RejectionCode
import dev.ledgerline.calc.TaxYearReport
import dev.ledgerline.core.Activity
import dev.ledgerline.core.ActivityType
import dev.ledgerline.core.Currency
import dev.ledgerline.testsupport.AppFx
import dev.ledgerline.testsupport.Fx2026
import dev.ledgerline.testsupport.L08Fx
import dev.ledgerline.testsupport.L29Api
import dev.ledgerline.testsupport.L29Api.byLine
import dev.ledgerline.testsupport.L29Demo
import dev.ledgerline.testsupport.NominalFx
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.core.test.TestScope
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import java.math.BigInteger
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * L-29 AC16 to AC19 (identical-row outcomes, the NVDA superficial-loss candidate, 2026 USD rates, whole file).
 * PROVISIONAL: the story is a Draft. Expected values are the story's USD arithmetic on file rows only; NO CAD amount
 * and no tax figure is written down (rates, rounding order and add-back timing are owner inputs: ROUND-BOUNDARY,
 * SL-ADDBACK-TIMING). Relational checks (denied > 0, allowed loss 0, "differs") stand in for them.
 *
 * Tests tagged [Fx2026] need Bank of Canada rates to 2026-12-31 (the parallel Dev task); they are enabled only once
 * the shipped cache covers that day. The first AC18 test fails until then, so the dependency is visible, not a skip.
 * Not covered, story leaves the shape open: how the holding explanation and data checks DISPLAY the alternative
 * outcome of AC16 and the identical-rows reason of AC15; only the numbers behind them are tested here.
 */
class L29WealthsimpleStyleFxSpec : FunSpec({

    val demo = L29Api.parse(L29Demo.text)
    val acts by lazy { demo.byLine() }
    val tp = L29Demo.TP
    val nvda = PoolKey(tp, "NVDA")
    val fxReady = L29Api.shippedFxCovers2026

    fun fxTest(
        name: String,
        block: suspend TestScope.() -> Unit,
    ) = test(name).config(enabled = fxReady, tags = setOf(Fx2026), test = block)

    /** One buy or sell with the own-currency running pool (cents, 10^-6 shares) around it. No FX, no add-back. */
    data class Snap(
        val line: Int,
        val sharesBefore: Long,
        val costBefore: Long,
        val sharesAfter: Long,
        val costAfter: Long,
    )

    fun running(
        lineActs: List<Pair<Int, Activity>>,
        security: String,
    ): List<Snap> {
        var shares = 0L
        var cost = 0L
        return lineActs.filter { it.second.securityId == security }
            .filter { it.second.activityType == ActivityType.BUY || it.second.activityType == ActivityType.SELL }
            .sortedWith(compareBy({ CaIta2026v1.taxDate(it.second) }, { it.second.sourceSeq }, { it.first }))
            .map { (line, a) ->
                val (s0, c0) = shares to cost
                if (a.activityType == ActivityType.BUY) {
                    shares += a.quantity!!
                    cost += a.amountMinor + a.commissionMinor
                } else {
                    val out = BigInteger.valueOf(cost) * BigInteger.valueOf(a.quantity!!) / BigInteger.valueOf(shares)
                    shares -= a.quantity!!
                    cost -= out.toLong()
                }
                Snap(line, s0, c0, shares, cost)
            }
    }

    val allLines = demo.activityLines.zip(demo.activities)

    // ---------------- AC16 both outcomes (USD arithmetic) ----------------

    test("L-29 AC16: NVDA before the 2026-11-04 sale: 50 shares, 8,059.00 USD (primary); 40, 6,366.50 (alternative)") {
        allLines.filter { it.second.securityId == "NVDA" }.map { it.first }.sorted() shouldContainExactly
            listOf(7, 15, 16, 28, 29, 41)
        val primary = running(allLines, "NVDA").single { it.line == 7 }
        val alternative = running(allLines.filter { it.first != 16 }, "NVDA").single { it.line == 7 }
        // the two 2026-08-12 buys: 2 x 10 x 169.25 = 3,385.00 USD, or 1,692.50 as one fill
        acts.getValue(15).amountMinor shouldBe 169_250L
        (acts.getValue(15).amountMinor + acts.getValue(16).amountMinor) shouldBe 338_500L
        // 4,674.00 (the 2026-04-20 repurchase after the pool was emptied) + the 2026-08-12 buys
        listOf(primary.sharesBefore, primary.costBefore, primary.sharesAfter) shouldBe
            listOf(50_000_000L, 805_900L, 35_000_000L)
        listOf(alternative.sharesBefore, alternative.costBefore, alternative.sharesAfter) shouldBe
            listOf(40_000_000L, 636_650L, 25_000_000L)
        // average per share in hundredths of a cent: 161.18 USD and exactly 159.1625 USD
        primary.costBefore * 1_000_000L * 100L / primary.sharesBefore shouldBe 1_611_800L
        alternative.costBefore * 1_000_000L * 100L / alternative.sharesBefore shouldBe 1_591_625L
        (alternative.costBefore * 1_000_000L * 100L) % alternative.sharesBefore shouldBe 0L
    }

    fxTest("L-29 AC16 (2026 FX): primary and alternative differ in NVDA shares, pool ACB and the 2026-11-05 gain") {
        val fx = AppFx.cache()
        val all = L29Api.postedByLine(demo)
        val one = all.filter { it.entryId != 16L }
        val engine = AcbEngine(CaIta2026v1, fx)
        val pa = engine.replay(all).pools.getValue(nvda)
        val pb = engine.replay(one).pools.getValue(nvda)
        pa.shares shouldBe 35_000_000L
        pb.shares shouldBe 25_000_000L
        pa.totalAcb shouldNotBe pb.totalAcb

        fun gain(rows: List<PostedActivity>) =
            TaxYearReport.build(rows, tp, 2026, fx).rows
                .single { it.securityId == "NVDA" && it.taxDate == LocalDate.of(2026, 11, 5) }.gainCents
        gain(all) shouldNotBe gain(one)
    }

    // ---------------- AC17 superficial-loss candidate ----------------

    test("L-29 AC17: the NVDA loss is 5,292.00 - 4,507.45 = 784.55 USD, repurchased 12 days later, still held") {
        val buy = acts.getValue(41)
        val sell = acts.getValue(29)
        val repurchase = acts.getValue(28)
        buy.amountMinor shouldBe 529_200L
        (sell.amountMinor - sell.commissionMinor) shouldBe 450_745L
        (buy.amountMinor - (sell.amountMinor - sell.commissionMinor)) shouldBe 78_455L
        ChronoUnit.DAYS.between(sell.effectiveDate, repurchase.effectiveDate) shouldBe 12L
        ChronoUnit.DAYS.between(sell.settlementDate, repurchase.settlementDate) shouldBe 12L
        val end = sell.settlementDate!!.plusDays(30)
        val laterSales =
            demo.activities.filter { it.securityId == "NVDA" && it.activityType == ActivityType.SELL }
                .map { CaIta2026v1.taxDate(it) }.filter { it > CaIta2026v1.taxDate(sell) }
        laterSales shouldContainExactly listOf(LocalDate.of(2026, 11, 5))
        (laterSales.single() > end) shouldBe true
        repurchase.quantity shouldBe sell.quantity
        sell.quantity shouldBe buy.quantity
    }

    test("L-29 AC17: the sale on line 29 is the only sale at a loss in the file (running average, own currency)") {
        val losses =
            allLines.filter { it.second.activityType == ActivityType.SELL }.filter { (line, a) ->
                val s = running(allLines, a.securityId!!).single { it.line == line }
                val net = BigInteger.valueOf(a.amountMinor - a.commissionMinor)
                val soldCost = BigInteger.valueOf(s.costBefore) * BigInteger.valueOf(a.quantity!!)
                net * BigInteger.valueOf(s.sharesBefore) < soldCost
            }
        losses.map { it.first } shouldBe listOf(29)
    }

    test("L-29 AC17 (nominal units, no FX): the 2026-04-09 sale has denied loss > 0 and an allowed loss of 0") {
        // Relational only: with the nominal 1:1 table (NominalFx; a null cache now rejects USD rows, E13) nothing is converted, so this checks the shape (full repurchase, whole
        // loss denied, L-07 AC1 / AC6) and no CAD figure. The 30-share pool after 2026-04-21 is checked too.
        val rows = L29Api.postedByLine(demo) { it.securityId == "NVDA" }
        val row =
            TaxYearReport.build(
                rows,
                tp,
                2026,
                NominalFx.cache(),
            ).rows.single { it.taxDate == LocalDate.of(2026, 4, 9) }
        row.superficialLossDeniedCents shouldBeGreaterThan 0L
        row.gainCents shouldBe 0L
        val afterRepurchase = rows.filter { it.entryId != 7L && it.entryId != 15L && it.entryId != 16L }
        AcbEngine(CaIta2026v1, NominalFx.cache()).replaySuperficial(afterRepurchase)
            .pools.getValue(nvda).shares shouldBe 30_000_000L
    }

    fxTest("L-29 AC17 (2026 FX): in CAD the 2026-04-09 sale is fully denied and the add-back is in the pool") {
        val fx = AppFx.cache()
        val rows = L29Api.postedByLine(demo) { it.securityId == "NVDA" }
        val row = TaxYearReport.build(rows, tp, 2026, fx).rows.single { it.taxDate == LocalDate.of(2026, 4, 9) }
        row.superficialLossDeniedCents shouldBeGreaterThan 0L
        row.gainCents shouldBe 0L
        val upToRepurchase = rows.filter { it.entryId in setOf(41L, 29L, 28L) }
        val pool = AcbEngine(CaIta2026v1, fx).replaySuperficial(upToRepurchase).pools.getValue(nvda)
        pool.shares shouldBe 30_000_000L
        val costOnly = fx.toCadCents(CaIta2026v1, 467_400L, fx.rateFor(LocalDate.of(2026, 4, 20)))
        CaIta2026v1.toReportedCents(pool.totalAcb) shouldBeGreaterThan costOnly
    }

    // ---------------- AC18 USD trades need 2026 rates ----------------

    test("L-29 AC18 dependency: the shipped FX data covers 2026-12-31 (fails until the parallel Dev task is merged)") {
        withClue("the shipped Bank of Canada cache must reach 2026-12-31 for the USD rows of the demo file") {
            L29Api.shippedFxCovers2026 shouldBe true
        }
    }

    test("L-29 AC18: without 2026 rates a USD row is refused with FX-RATE-MISSING, never converted at zero") {
        // The L-08 fixture cache ends 2026-01-05; line 6 (MSFT BUY, trade 2026-11-18) is beyond it.
        val key = acts.getValue(6).idempotencyKey
        val replay =
            AcbEngine(CaIta2026v1, L08Fx.cache()).replay(L29Api.postedByLine(demo) { it.currency == Currency.USD })
        val refusal = replay.rejections.single { it.code == RejectionCode.FX_RATE_MISSING && it.idempotencyKey == key }
        refusal.message shouldContain "FX-RATE-MISSING"
    }

    fxTest("L-29 AC18 (2026 FX): lines 5 and 14 convert at their trade dates, 2026-12-03 and 2026-08-21") {
        val fx = AppFx.cache()
        val aapl = L29Api.postedByLine(demo) { it.securityId == "AAPL" && it.activityType != ActivityType.DIVIDEND }
        val steps = HoldingExplanation.explain(aapl, null, PoolKey(tp, "AAPL"), fx)!!.steps
        val s5 = steps.single { it.entryId == 5L }
        val s14 = steps.single { it.entryId == 14L }
        s5.fx!!.rateDate shouldBe LocalDate.of(2026, 12, 3)
        s14.fx!!.rateDate shouldBe LocalDate.of(2026, 8, 21)
        s5.fx!!.rateScaled shouldBe fx.rateFor(LocalDate.of(2026, 12, 3)).rateScaled
        s14.fx!!.rateScaled shouldBe fx.rateFor(LocalDate.of(2026, 8, 21)).rateScaled
    }

    // ---------------- AC19 whole file ----------------

    val expectedUnits =
        mapOf(
            "AAPL" to 5_000_000L,
            "MSFT" to 9_500_000L,
            "NVDA" to 35_000_000L,
            "SHOP" to 20_000_000L,
            "TD" to 25_000_000L,
            "RY" to 18_000_000L,
            "VFV" to 20_000_000L,
            "XEQT" to 102_375_000L,
        )

    test("L-29 AC19: the demo previews as 46 read, 0 rejected, 46 NEW plus the one identical-rows warning") {
        val r = L29Api.classify(L29Demo.text)
        listOf(r.rowsRead, r.new, r.duplicates, r.conflicts, r.rejected) shouldBe listOf(46, 46, 0, 0, 0)
        r.rows.map { it.status }.toSet() shouldBe setOf(PreviewStatus.NEW)
        r.fileErrors.shouldBeEmpty()
        r.warnings.count { it.ruleId == L29Api.IDENTICAL_ROWS } shouldBe 1
        val again = L29Api.classify(L29Demo.text, L29Api.stored(L29Demo.text))
        listOf(again.rowsRead, again.new, again.duplicates) shouldBe listOf(46, 0, 46)
    }

    test("L-29 AC19: positions are AAPL 5, MSFT 9.5, NVDA 35, SHOP 20, TD 25, RY 18, VFV 20, XEQT 102.375") {
        val signed =
            demo.activities.filter { it.activityType == ActivityType.BUY || it.activityType == ActivityType.SELL }
                .groupBy({ it.securityId!! }, {
                    if (it.activityType == ActivityType.BUY) it.quantity!! else -it.quantity!!
                })
                .mapValues { it.value.sum() }
        signed shouldBe expectedUnits
        val replay = L29Api.replay(L29Api.posted(demo))
        replay.rejections.shouldBeEmpty()
        replay.pools.mapKeys { it.key.securityId }.mapValues { it.value.shares } shouldBe expectedUnits
    }

    fxTest("L-29 AC19 (2026 FX): the file replays with no rejection in either order and warns only once") {
        val fx = AppFx.cache()
        val hashes =
            listOf(L29Demo.text, L29Demo.reversed()).map {
                val replay = AcbEngine(CaIta2026v1, fx).replay(L29Api.posted(L29Api.parse(it)))
                replay.rejections.shouldBeEmpty()
                replay.pools.mapKeys { p -> p.key.securityId }.mapValues { p -> p.value.shares } shouldBe expectedUnits
                replay.outputHash
            }
        hashes[0] shouldBe hashes[1]
        L29Api.classify(L29Demo.text).warnings.map { it.ruleId } shouldContainExactly listOf(L29Api.IDENTICAL_ROWS)
    }
})
