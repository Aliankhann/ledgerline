package dev.ledgerline.spec

import dev.ledgerline.calc.AcbEngine
import dev.ledgerline.calc.CaIta2026v1
import dev.ledgerline.calc.PoolKey
import dev.ledgerline.calc.RejectionCode
import dev.ledgerline.calc.TaxRuleSet
import dev.ledgerline.calc.fx.FxRate
import dev.ledgerline.calc.fx.FxRateCache
import dev.ledgerline.calc.fx.FxRateUnavailableException
import dev.ledgerline.calc.fx.ValetResponse
import dev.ledgerline.core.Activity
import dev.ledgerline.testsupport.Activities
import dev.ledgerline.testsupport.L08Fx
import dev.ledgerline.testsupport.L25
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.time.LocalDate

/**
 * F-08 mutation-kill tests for `FxRateCache` and the engine's FX path. Real rates come from the committed Bank of
 * Canada responses in `tests/fixtures/l08/` (source URLs in its README). Parsing tests use tiny hand-written Valet
 * bodies with synthetic numbers, which test the parser only and are not tax data.
 */
class F08MutationKillSpecFx : FunSpec({
    fun d(s: String) = LocalDate.parse(s)

    fun body(vararg obs: Pair<String, String>): String =
        """{"observations":[${obs.joinToString(",") { """{"d":"${it.first}","FXUSDCAD":{"v":"${it.second}"}}""" }}]}"""

    fun cacheOf(vararg r: ValetResponse) = FxRateCache.fromValetJson(r.toList())

    fun one(
        start: String,
        end: String,
        vararg obs: Pair<String, String>,
    ) = ValetResponse(body(*obs), d(start), d(end))

    val fx = L08Fx.cache()

    test("F-08 FX-COVERAGE: the first and last day of every declared range resolve to their own rate") {
        for (r in L08Fx.responses) {
            fx.rateFor(r.start).date shouldBe r.start
            fx.rateFor(r.end).date shouldBe r.end
        }
        fx.rateFor(d("2025-03-04")).rateScaled shouldBe 14_489
        fx.rateFor(d("2025-03-14")).rateScaled shouldBe 14_388
    }

    test("F-08 FX-FALLBACK: a day with no rate takes the closest earlier one inside the same range") {
        // 2025-03-08 is a Saturday: the Friday rate applies, and its date is reported.
        val r = fx.rateFor(d("2025-03-08"))
        r.date shouldBe d("2025-03-07")
        r.rateScaled shouldBe 14_371
        fx.rateFor(d("2025-03-09")).date shouldBe d("2025-03-07")
    }

    test("F-08 FX-COVERAGE: outside every declared range is unavailable even when an earlier rate exists") {
        for (outside in listOf("2025-03-02", "2025-03-15", "2025-04-14", "2025-04-23", "2026-01-06", "2030-01-01")) {
            shouldThrow<FxRateUnavailableException> { fx.rateFor(d(outside)) }.message shouldContain outside
        }
        shouldThrow<FxRateUnavailableException> { fx.rateFor(d("2000-01-01")) }
    }

    test("F-08 FX-COVERAGE: a rate from an earlier range is never borrowed by a later range that has none") {
        // Range 2 starts on a day with no observation; the only earlier rate belongs to range 1.
        val c =
            cacheOf(
                one("2025-01-01", "2025-01-10", "2025-01-02" to "1.4000"),
                one("2025-01-20", "2025-01-31", "2025-01-27" to "1.3000"),
            )
        c.rateFor(d("2025-01-10")).date shouldBe d("2025-01-02")
        shouldThrow<FxRateUnavailableException> { c.rateFor(d("2025-01-20")) }
        shouldThrow<FxRateUnavailableException> { c.rateFor(d("2025-01-26")) }
        c.rateFor(d("2025-01-27")).rateScaled shouldBe 13_000
        c.rateFor(d("2025-01-31")).date shouldBe d("2025-01-27")
    }

    test("F-08 FX lookups: only real lookups count; CAD skips, publishedRates is free, other currencies are refused") {
        val c = L08Fx.cache()
        c.lookupCount shouldBe 0
        c.rateFor("CAD", d("2025-03-04")) shouldBe null
        c.lookupCount shouldBe 0
        c.rateFor("USD", d("2025-03-04"))!!.rateScaled shouldBe 14_489
        c.lookupCount shouldBe 1
        c.rateFor(d("2025-03-05"))
        c.lookupCount shouldBe 2
        shouldThrow<FxRateUnavailableException> { c.rateFor(d("2020-01-01")) }
        c.lookupCount shouldBe 3
        val published = c.publishedRates()
        c.lookupCount shouldBe 3
        published.first() shouldBe FxRate(d("2025-03-03"), 14_428)
        published.last() shouldBe FxRate(d("2026-01-05"), 13_768)
        published.map { it.date } shouldBe published.map { it.date }.sorted()
        published.size shouldBe L08Fx.publishedDates.size
        shouldThrow<IllegalArgumentException> { c.rateFor("EUR", d("2025-03-04")) }.message shouldBe
            "Unsupported currency EUR"
        c.lookupCount shouldBe 3
    }

    test("F-08 FX-SCALE: conversion is the exact integer product, rounded once half up, with overflow refused") {
        val rate = FxRate(d("2025-03-04"), 14_489)
        fx.toCadInternal(100, rate) shouldBe 1_448_900
        fx.toCadCents(CaIta2026v1, 100, rate) shouldBe 145 // 144.89 rounds up
        fx.toCadCents(CaIta2026v1, 1, FxRate(d("2025-03-04"), 5_000)) shouldBe 1 // exactly half a cent
        fx.toCadCents(CaIta2026v1, 1, FxRate(d("2025-03-04"), 4_999)) shouldBe 0
        fx.toCadCents(CaIta2026v1, -1, FxRate(d("2025-03-04"), 5_000)) shouldBe -1
        fx.toCadCents(CaIta2026v1, 0, rate) shouldBe 0
        shouldThrow<ArithmeticException> { fx.toCadInternal(Long.MAX_VALUE, rate) }
        val wrongScale =
            object : TaxRuleSet by CaIta2026v1 {
                override val acbUnitsPerCent: Long = 100L
            }
        shouldThrow<IllegalStateException> { fx.toCadCents(wrongScale, 100, rate) }.message shouldBe
            "Rule set scale must match FX-SCALE"
    }

    test("F-08 FX parse: whole numbers, short fractions and four decimals are scaled to 10^-4") {
        val c =
            cacheOf(
                one(
                    "2025-02-01",
                    "2025-02-28",
                    "2025-02-03" to "1",
                    "2025-02-04" to "1.5",
                    "2025-02-05" to "1.0001",
                    "2025-02-06" to "12.3456",
                ),
            )
        c.rateFor(d("2025-02-03")).rateScaled shouldBe 10_000
        c.rateFor(d("2025-02-04")).rateScaled shouldBe 15_000
        c.rateFor(d("2025-02-05")).rateScaled shouldBe 10_001
        c.rateFor(d("2025-02-06")).rateScaled shouldBe 123_456
    }

    test("F-08 FX parse: malformed, over-precise, non-positive and conflicting inputs are rejected") {
        fun bad(
            v: String,
            expect: String,
        ) = shouldThrow<IllegalArgumentException> {
            cacheOf(one("2025-02-01", "2025-02-28", "2025-02-03" to v))
        }.message shouldContain expect
        bad("1.23456", "more than 4 decimals")
        bad("0", "must be positive")
        bad("0.0000", "must be positive")
        bad("", "Bad rate")
        bad("1.", "Bad rate")
        bad(".5", "Bad rate")
        bad("1.2.3", "Bad rate")
        bad("-1.5", "Bad rate")
        bad("1,5", "Bad rate")
        // A date outside its own declared range, on either side.
        shouldThrow<IllegalArgumentException> { cacheOf(one("2025-02-04", "2025-02-28", "2025-02-03" to "1.1")) }
            .message shouldContain "outside declared range"
        shouldThrow<IllegalArgumentException> { cacheOf(one("2025-02-01", "2025-02-02", "2025-02-03" to "1.1")) }
            .message shouldContain "outside declared range"
        // The range ends are inclusive.
        val single = cacheOf(one("2025-02-03", "2025-02-03", "2025-02-03" to "1.1"))
        single.rateFor(d("2025-02-03")).rateScaled shouldBe 11_000
        // The same day twice: equal is fine, different is a conflict.
        cacheOf(
            one("2025-02-01", "2025-02-10", "2025-02-03" to "1.1"),
            one("2025-02-03", "2025-02-20", "2025-02-03" to "1.1"),
        ).rateFor(d("2025-02-15")).date shouldBe d("2025-02-03")
        shouldThrow<IllegalArgumentException> {
            cacheOf(
                one("2025-02-01", "2025-02-10", "2025-02-03" to "1.1"),
                one("2025-02-03", "2025-02-20", "2025-02-03" to "1.2"),
            )
        }.message shouldContain "Conflicting rates for 2025-02-03"
        // A response with no observations adds coverage but no rates.
        val c =
            cacheOf(
                ValetResponse("{}", d("2025-02-01"), d("2025-02-10")),
                one("2025-03-01", "2025-03-05", "2025-03-03" to "1.1"),
            )
        shouldThrow<FxRateUnavailableException> { c.rateFor(d("2025-02-05")) }
        c.publishedRates().size shouldBe 1
    }

    // ---- the engine's FX path ----

    val sec = "SYN-F08"
    val rules = CaIta2026v1
    val key = PoolKey(Activities.TAXPAYER, sec)
    val share = Activities.SHARE

    test(
        "F-08 engine FX: a CAD activity never touches the cache; a USD one with no cache is rejected (E13)",
    ) {
        val cache = L08Fx.cache()
        val withCache = AcbEngine(rules, cache)
        val cad = L25.usd(L25.usdBuy("c", sec, d("2025-03-04"), share, 1_000, 1))
        val cadActivity = cad.copy(activity = cad.activity.copy(currency = dev.ledgerline.core.Currency.CAD))
        withCache.replay(listOf(cadActivity)).pools.getValue(key).totalAcb shouldBe 1_000 * rules.acbUnitsPerCent
        cache.lookupCount shouldBe 0
        // Owner decision E13 (2026-12-30): fx == null fails loudly; it never treats USD cents as CAD cents.
        val bare = AcbEngine(rules, null).replay(listOf(cad))
        bare.rejections.single().code shouldBe RejectionCode.FX_RATE_MISSING
        (bare.pools[key]?.totalAcb ?: 0L) shouldBe 0L
    }

    test("F-08 engine FX: a USD sell, return of capital and buy all convert; other USD activity types do not look up") {
        val cache = L08Fx.cache()
        val engine = AcbEngine(rules, cache)
        val buy = L25.usdBuy("b", sec, d("2025-03-04"), 10 * share, 100_000, 1)
        val sell = L25.usdSell("s", sec, d("2025-03-05"), 4 * share, 50_000, 2, commission = 1_000)
        val buyCad = rules.toReportedCents(100_000L * 14_489)
        val sellNet = rules.toReportedCents(50_000L * 14_370) - rules.toReportedCents(1_000L * 14_370)
        val replay = engine.replay(listOf(buy, sell))
        val gain = replay.gains.single()
        gain.acbSold shouldBe buyCad * rules.acbUnitsPerCent * 4 / 10
        gain.gain shouldBe sellNet * rules.acbUnitsPerCent - gain.acbSold
        val roc = L25.usd(dev.ledgerline.testsupport.L06Activities.roc("r", d("2025-03-06"), sec, 10_000, seq = 9))
        val afterRoc = engine.replay(listOf(buy, roc)).pools.getValue(key)
        afterRoc.totalAcb shouldBe (buyCad - rules.toReportedCents(10_000L * 14_309)) * rules.acbUnitsPerCent
        val before = cache.lookupCount
        val dividend: Activity =
            Activities.activity(
                "d",
                dev.ledgerline.core.ActivityType.DIVIDEND,
                d("2025-03-06"),
                500,
                dev.ledgerline.core.Currency.USD,
                sec,
            )
        engine.apply(afterRoc, dev.ledgerline.testsupport.L06Activities.posted(dividend, 5))
        cache.lookupCount shouldBe before
    }

    test("F-08 engine FX: a trade date with no rate rejects the activity FX-RATE-MISSING and leaves the pool alone") {
        val cache = L08Fx.cache()
        val engine = AcbEngine(rules, cache)
        val ok = L25.usdBuy("ok", sec, d("2025-03-04"), 2 * share, 1_000, 1)
        val missing = L25.usdBuy("missing", sec, d("2025-05-01"), 3 * share, 9_000, 2)
        val replay = engine.replay(listOf(ok, missing))
        val rej = replay.rejections.single()
        rej.code shouldBe RejectionCode.FX_RATE_MISSING
        rej.idempotencyKey shouldBe "missing"
        rej.held shouldBe 0
        rej.requested shouldBe 3 * share
        rej.taxpayerId shouldBe Activities.TAXPAYER
        rej.securityId shouldBe sec
        rej.message shouldContain "FX-RATE-MISSING: No FXUSDCAD rate available on or before 2025-05-01"
        replay.pools.getValue(key).shares shouldBe 2 * share
    }

    test("F-08 engine FX: a fixed rate overrides the trade date's rate but a date with no rate is still rejected") {
        val cache = L08Fx.cache()
        val fixed = cache.rateFor(d("2025-03-14"))
        val engine = AcbEngine(rules, cache, fixed)
        val buy = L25.usdBuy("b", sec, d("2025-03-04"), 2 * share, 1_000, 1)
        engine.replay(listOf(buy)).pools.getValue(key).totalAcb shouldBe
            rules.toReportedCents(1_000L * fixed.rateScaled) * rules.acbUnitsPerCent
        val missing = L25.usdBuy("m", sec, d("2025-05-01"), 2 * share, 1_000, 2)
        engine.replay(listOf(missing)).rejections.single().code shouldBe RejectionCode.FX_RATE_MISSING
    }
})
