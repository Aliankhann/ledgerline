package dev.ledgerline.spec

import dev.ledgerline.app.ProductionFx
import dev.ledgerline.calc.AcbEngine
import dev.ledgerline.calc.CaIta2026v1
import dev.ledgerline.calc.Explanation
import dev.ledgerline.calc.HoldingExplanation
import dev.ledgerline.calc.PostedActivity
import dev.ledgerline.calc.Reconciler
import dev.ledgerline.calc.RejectionCode
import dev.ledgerline.calc.TaxYearReport
import dev.ledgerline.calc.fx.FxRateCache
import dev.ledgerline.calc.fx.FxRateUnavailableException
import dev.ledgerline.core.ActivityType
import dev.ledgerline.testsupport.FxAttack
import dev.ledgerline.testsupport.L18
import dev.ledgerline.testsupport.L25
import dev.ledgerline.testsupport.L25.cad
import dev.ledgerline.testsupport.L25.d
import dev.ledgerline.testsupport.L25.usdBuy
import dev.ledgerline.testsupport.L25.usdSell
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.math.BigInteger
import java.time.LocalDate
import java.util.TreeMap
import kotlin.random.Random

/**
 * F-03 QE attack on L-25 (FX) and L-27 (FX + SL + commission split): file edges, partial USD sells, a rejected buy,
 * a reversal or correction in the history, a seeded fuzz and determinism. Commission-search attacks are in
 * `FxExplainAttackCommissionSpec`.
 *
 * No tax figure is claimed. Expected values are (a) arithmetic from the Bank of Canada fixture rates of
 * `tests/fixtures/l08/` through `FxRateCache.toCadCents` (source cited in `tests/fixtures/l08/README.md`), (b) the
 * committed production rate file read with an independent parser, or (c) structural identities: reasons sum to the
 * difference, every cited entry exists, a commission reason equals the engine's own ACB with and without those
 * buys' commissions.
 */
class FxExplainAttackSpec : FunSpec({
    val share = L25.SHARE
    val rules = CaIta2026v1
    val fx = L25.cache()
    val sec = FxAttack.SEC
    val key = FxAttack.key
    val comId = FxAttack.COMMISSION
    val fxId = FxAttack.FX_HISTORICAL
    val slId = FxAttack.SL_ADDBACK

    fun explain(
        rows: List<PostedActivity>,
        book: Long?,
        cache: FxRateCache? = fx,
    ): Explanation = FxAttack.explain(rows, book, cache)

    fun Explanation.checkIdentities(
        rows: List<PostedActivity>,
        cache: FxRateCache? = fx,
    ) {
        FxAttack.check(this, rows, cache)
    }

    // ---------------------------------------------------------------------------------------------------------
    test("FXA-1 file edges: every day resolves to the last earlier published day; one day outside is FX-RATE-MISSING") {
        val prod = ProductionFx.cache()
        val published = TreeMap<LocalDate, Long>()
        val text =
            requireNotNull(ProductionFx::class.java.getResourceAsStream("/fx/FXUSDCAD_2023-01-01_2025-12-31.json"))
                .use { String(it.readBytes(), Charsets.UTF_8) }
        Json.parseToJsonElement(text).jsonObject.getValue("observations").jsonArray.forEach { o ->
            val row = o.jsonObject
            val v = row.getValue("FXUSDCAD").jsonObject.getValue("v").jsonPrimitive.content
            val (whole, frac) = v.split('.').let { it[0] to it.getOrElse(1) { "" } }
            published[LocalDate.parse(row.getValue("d").jsonPrimitive.content)] =
                whole.toLong() * 10_000 + frac.padEnd(4, '0').toLong()
        }
        published.firstKey() shouldBe d("2023-01-03")
        published.lastKey() shouldBe d("2025-12-31")
        var day = d("2023-01-03")
        while (day <= d("2025-12-31")) {
            val expected = published.floorEntry(day)
            val got = prod.rateFor(day)
            if (got.date != expected.key || got.rateScaled != expected.value) {
                withClue("trade date $day") { got.date to got.rateScaled shouldBe (expected.key to expected.value) }
            }
            day = day.plusDays(1)
        }
        // Weekend and holiday: New Year 2023-01-02 has no rate and is before the first one; 2025-12-27/28 weekend.
        prod.rateFor(d("2025-12-28")).date shouldBe published.floorKey(d("2025-12-28"))
        val outside = listOf("2022-12-31", "2023-01-01", "2023-01-02", "2026-01-01", "2026-06-30")
        outside.forEach { t ->
            withClue("trade date $t") {
                runCatching { prod.rateFor(d(t)) }.exceptionOrNull().shouldBeInstanceOfFx()
                val buy = usdBuy("edge-b", sec, d(t), 5 * share, 50_000, 2)
                val held = usdBuy("held", sec, d("2025-03-04"), 5 * share, 50_000, 1)
                val engine = AcbEngine(rules, prod)
                val replay = engine.replay(listOf(held, buy))
                replay.rejections.map { it.code } shouldBe listOf(RejectionCode.FX_RATE_MISSING)
                replay.pools.getValue(key).shares shouldBe 5 * share
                val ex = explain(listOf(held, buy), null, prod)
                ex.reasons.filter { it.ruleId == "FX-RATE-MISSING" }.flatMap { it.entryIds } shouldBe listOf(2L)
                TaxYearReport.build(listOf(held, buy), L25.tp, buy.activity.effectiveDate.year, prod).warnings
                    .map { it.ruleId } shouldBe listOf("FX-RATE-MISSING")
            }
        }
        // A CAD trade on a day with no rate is never rejected and never looks one up (L-08 AC12).
        val before = prod.lookupCount
        val cadReplay = AcbEngine(rules, prod).replay(listOf(L18.buy("cad", sec, d("2026-01-01"), share, 1_000, 1)))
        cadReplay.rejections.shouldBeEmpty()
        prod.lookupCount shouldBe before
    }

    // ---------------------------------------------------------------------------------------------------------
    test("FXA-2 partial sells of a USD holding: remaining ACB and each gain use the trade-date rates, exactly") {
        val buyDay = d("2025-03-04")
        val sell1 = d("2025-03-08") // a Saturday: the last earlier published rate is 2025-03-07
        val sell2 = d("2025-03-13")
        val rows =
            listOf(
                usdBuy("b1", sec, buyDay, 10 * share, 100_001, 1, commission = 503),
                usdSell("s1", sec, sell1, 4 * share, 53_333, 2, commission = 777),
                usdSell("s2", sec, sell2, 6 * share, 91_111, 3, commission = 321),
            )
        listOf(buyDay, sell1, sell2).map { fx.rateFor(it).rateScaled }.toSet().size shouldBe 3
        fx.rateFor(sell1).date shouldBe d("2025-03-07")
        val unit = BigInteger.valueOf(rules.acbUnitsPerCent)
        val cost = BigInteger.valueOf(cad(fx, 100_001 + 503, buyDay)) * unit
        val acbSold1 = cost * BigInteger.valueOf(4 * share) / BigInteger.valueOf(10 * share)
        val remaining1 = cost - acbSold1
        val gain1 =
            (BigInteger.valueOf(cad(fx, 53_333, sell1) - cad(fx, 777, sell1)) * unit) - acbSold1
        val gain2 =
            (BigInteger.valueOf(cad(fx, 91_111, sell2) - cad(fx, 321, sell2)) * unit) - remaining1

        val engine = AcbEngine(rules, fx)
        val afterFirst = engine.replay(rows.take(2)).pools.getValue(key)
        BigInteger.valueOf(afterFirst.totalAcb) shouldBe remaining1
        afterFirst.shares shouldBe 6 * share
        val replay = engine.replay(rows)
        replay.rejections.shouldBeEmpty()
        replay.pools.getValue(key).totalAcb shouldBe 0L
        replay.gains.map { it.acbSold } shouldBe listOf(acbSold1.toLong(), remaining1.toLong())
        replay.gains.sumOf { it.acbSold } shouldBe cost.toLong()
        replay.gains.map { it.gainCents } shouldBe
            listOf(rules.toReportedCents(gain1.toLong()), rules.toReportedCents(gain2.toLong()))
        val year = TaxYearReport.build(rows, L25.tp, 2025, fx)
        year.rows.map { it.proceedsCents } shouldBe listOf(cad(fx, 53_333, sell1), cad(fx, 91_111, sell2))
        year.rows.map { it.outlaysCents } shouldBe listOf(cad(fx, 777, sell1), cad(fx, 321, sell2))
        year.rows.map { it.gainCents } shouldBe replay.gains.map { it.gainCents }
        year.totals.netCents shouldBe year.rows.sumOf { it.gainCents }
        val ex = explain(rows, null)
        ex.steps[1].fx!!.rateDate shouldBe d("2025-03-07")
        ex.steps[1].fx!!.cadCents shouldBe cad(fx, 53_333, sell1)
        ex.steps.last().fx!!.cadCents shouldBe cad(fx, 91_111, sell2)
        ex.steps.map { it.runningAcbCents } shouldBe
            listOf(rules.toReportedCents(cost.toLong()), rules.toReportedCents(remaining1.toLong()), 0L)
    }

    // ---------------------------------------------------------------------------------------------------------
    test("FXA-7 a buy rejected FX-RATE-MISSING is not part of an FX-HISTORICAL explanation") {
        val single = fx.rateFor(d("2025-03-14"))
        fx.rateFor(d("2025-03-04")).rateScaled shouldNotBe single.rateScaled
        val rows =
            listOf(
                usdBuy("b1", sec, d("2025-03-04"), 10 * share, 100_000, 1),
                // after the last rate: rejected
                usdBuy("b2", sec, d("2026-01-06"), 5 * share, 50_000, 2),
            )
        val engine = AcbEngine(rules, fx)
        engine.replay(rows).rejections.map { it.code } shouldBe listOf(RejectionCode.FX_RATE_MISSING)
        // A book value that converts BOTH buys at one rate: it holds the rejected buy's cost, which is not an FX effect.
        val book = L25.cadAt(fx, 150_000, single)
        val ex = explain(rows, book)
        ex.checkIdentities(rows)
        withClue("reasons ${ex.reasons.map { it.ruleId to it.amountMinor }}") {
            ex.fullyExplained shouldBe false
        }
    }

    // ---------------------------------------------------------------------------------------------------------
    test("FXA-8 FX + SL + commission after a reversal or a correction: no stale entry, amounts match the engine") {
        val single = fx.rateFor(d("2025-03-14"))

        fun book(buy3: PostedActivity?): List<PostedActivity> =
            listOfNotNull(
                usdBuy("b1", sec, d("2025-03-04"), 10 * share, 100_000, 1, commission = 500),
                usdSell("s1", sec, d("2025-03-06"), 10 * share, 40_000, 2),
                buy3,
                usdBuy("b4", sec, d("2025-03-11"), 2 * share, 12_000, 4, commission = 700),
            )

        fun parts(
            rows: List<PostedActivity>,
            bookValue: Long,
        ): Triple<Long, Long, Long> {
            val noCom = rows.map { it.copy(activity = it.activity.copy(commissionMinor = 0)) }
            val e = AcbEngine(rules, fx)

            fun plain(r: List<PostedActivity>) = rules.toReportedCents(e.replay(r).pools.getValue(key).totalAcb)

            fun withSl(r: List<PostedActivity>) =
                rules.toReportedCents(
                    e.replaySuperficial(r).pools.getValue(key).totalAcb,
                )
            return Triple(plain(noCom) - bookValue, plain(rows) - plain(noCom), withSl(rows) - plain(rows))
        }

        // Reversal: b3 is reversed, so the effective history has no b3. Correction: b3 is replaced by entry 5.
        val reversed = book(null)
        val corrected =
            book(usdBuy("b3x", sec, d("2025-03-10"), 3 * share, 18_000, 5, commission = 400))
        listOf(reversed, corrected).forEachIndexed { i, rows ->
            withClue(if (i == 0) "reversed b3" else "b3 corrected to entry 5") {
                val held = rows.filter { it.activity.activityType == ActivityType.BUY && it.entryId != 1L }
                val bookValue = L25.cadAt(fx, held.sumOf { it.activity.amountMinor }, single)
                val (fxPart, comPart, slPart) = parts(rows, bookValue)
                val ex = explain(rows, bookValue)
                ex.checkIdentities(rows)
                ex.reasons.none { 3L in it.entryIds } shouldBe true
                ex.reasons.single { it.ruleId == fxId }.amountMinor shouldBe fxPart
                ex.reasons.single { it.ruleId == slId }.amountMinor shouldBe slPart
                ex.reasons.single { it.ruleId == comId }.amountMinor shouldBe comPart
                ex.fullyExplained shouldBe true
                ex.adjustmentCount shouldBe 3
            }
        }
    }

    // ---------------------------------------------------------------------------------------------------------
    test("FXA-9 seeded fuzz of USD and CAD books: identities hold, nothing throws, arrival order never matters") {
        val prod = ProductionFx.cache()
        val published = prod.publishedRates()
        val failures = mutableListOf<String>()
        val seen = mutableMapOf<String, Int>()
        repeat(120) { seed ->
            val rnd = Random(seed)
            val usd = rnd.nextBoolean()
            val n = rnd.nextInt(2, 8)
            val start = d("2022-12-20")
            val rows =
                (1..n).map { i ->
                    val date = start.plusDays(rnd.nextLong(0, 1_120))
                    val units = rnd.nextLong(1, 10) * share + rnd.nextLong(0, 100) * 10_000
                    val gross = rnd.nextLong(1_000, 90_000)
                    val c = if (rnd.nextInt(3) == 0) 0L else rnd.nextLong(1, 900)
                    val isSell = i > 2 && rnd.nextInt(3) == 0
                    val a =
                        if (usd) {
                            if (isSell) {
                                usdSell("f$i", sec, date, units, gross, i.toLong(), commission = c)
                            } else {
                                usdBuy("f$i", sec, date, units, gross, i.toLong(), commission = c)
                            }
                        } else if (isSell) {
                            L18.sell("f$i", sec, date, units, gross, i.toLong(), commission = c)
                        } else {
                            L18.buy("f$i", sec, date, units, gross, i.toLong(), commission = c)
                        }
                    a
                }
            val poolNow = AcbEngine(rules, prod).replaySuperficial(rows).pools[key]
            if (poolNow == null) return@repeat
            val acb = rules.toReportedCents(poolNow.totalAcb)
            val noCom = rows.map { it.copy(activity = it.activity.copy(commissionMinor = 0)) }
            val singleRate = published[rnd.nextInt(published.size)]
            val books =
                listOf(
                    acb,
                    acb - 1,
                    FxAttack.acbWithout(rows, rows.map { it.entryId }.toSet(), prod),
                    rules.toReportedCents(AcbEngine(rules, prod).replay(noCom).pools[key]?.totalAcb ?: 0L) + 3,
                    rnd.nextLong(0, 200_000),
                    run {
                        val rate = singleRate
                        val buys = rows.filter { it.activity.activityType == ActivityType.BUY }
                        val gross = buys.sumOf { it.activity.amountMinor }
                        prod.toCadCents(rules, gross, rate)
                    },
                )
            books.forEachIndexed { b, book ->
                try {
                    val ex = requireNotNull(HoldingExplanation.explain(rows, book, key, prod))
                    ex.checkIdentities(rows, prod)
                    ex.reasons.forEach { seen.merge(it.ruleId, 1, Int::plus) }
                    val shuffled = HoldingExplanation.explain(rows.shuffled(Random(seed * 31 + b)), book, key, prod)
                    if (shuffled != ex) failures += "seed $seed book#$b: arrival order changed the explanation"
                } catch (e: Throwable) {
                    failures += "seed $seed book#$b (usd=$usd): ${e::class.simpleName}: ${e.message?.take(160)}"
                }
            }
        }
        withClue("failures:\n" + failures.take(8).joinToString("\n")) { failures.shouldBeEmpty() }
        withClue("the fuzz must reach every reason kind, saw $seen") {
            listOf(fxId, comId, slId, "FX-RATE-MISSING", "UNEXPLAINED").forEach { (seen[it] ?: 0) shouldNotBe 0 }
        }
    }

    // ---------------------------------------------------------------------------------------------------------
    test("FXA-10 USD replay, reconcile and explain are deterministic in any arrival order, with any cache instance") {
        val rows =
            listOf(
                usdBuy("b1", sec, d("2025-03-04"), 10 * share, 100_001, 1, commission = 503),
                usdSell("s1", sec, d("2025-03-06"), 10 * share, 40_000, 2, commission = 100),
                usdBuy("b3", sec, d("2025-03-10"), 3 * share, 18_000, 3, commission = 400),
                usdBuy("b4", sec, d("2025-03-11"), 2 * share, 12_000, 4, commission = 700),
                // no rate: rejected
                usdSell("late", sec, d("2026-01-06"), 1 * share, 9_000, 5),
                // Saturday
                usdBuy("b6", sec, d("2025-03-08"), 1 * share, 7_777, 6),
            ) + listOf(L18.buy("cad", "SYN-CAD", d("2025-03-09"), 4 * share, 40_000, 7))
        val engine = AcbEngine(rules, fx)
        val canonical = engine.replay(rows)
        val sl = engine.replaySuperficial(rows)
        canonical.rejections.map { it.code } shouldBe listOf(RejectionCode.FX_RATE_MISSING)
        val fresh = L25.cache()
        repeat(40) { seed ->
            val order = rows.shuffled(Random(seed))
            val other = AcbEngine(rules, if (seed % 2 == 0) fresh else L25.cache())
            other.replay(order).outputHash shouldBe canonical.outputHash
            other.replaySuperficial(order).outputHash shouldBe sl.outputHash
            val live = other.replay(order).pools
            val report = Reconciler(engine).reconcile(live, rows)
            report.drift.shouldBeEmpty()
            report.ok shouldBe true
            report.liveHash shouldBe report.replayHash
            explain(order, 12_345, fresh) shouldBe explain(rows, 12_345, fx)
        }
        // Control: the hash does see the conversion (a cache-less engine converts nothing).
        AcbEngine(rules, null).replay(rows).outputHash shouldNotBe canonical.outputHash
    }
})

private fun Throwable?.shouldBeInstanceOfFx() {
    (this is FxRateUnavailableException) shouldBe true
}
