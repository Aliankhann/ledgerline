package dev.ledgerline.spec

import dev.ledgerline.calc.AcbEngine
import dev.ledgerline.calc.AcbPool
import dev.ledgerline.calc.BookValueComparison
import dev.ledgerline.calc.CaIta2026v1
import dev.ledgerline.calc.GainKind
import dev.ledgerline.calc.PoolChange
import dev.ledgerline.calc.PoolKey
import dev.ledgerline.calc.PostedActivity
import dev.ledgerline.calc.TaxYearReport
import dev.ledgerline.calc.fx.FxRateCache
import dev.ledgerline.calc.fx.ValetResponse
import dev.ledgerline.core.Currency
import dev.ledgerline.testsupport.Activities
import dev.ledgerline.testsupport.L06Activities
import dev.ledgerline.testsupport.L08Fx
import dev.ledgerline.testsupport.L18
import dev.ledgerline.testsupport.L25
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import java.time.LocalDate

/**
 * F-08 mutation-kill tests for `TaxYearReport` (L-18, L-25 notes) and `BookValueComparison` (L-11). The only tax figure
 * is the CRA XYZ worked example (`tests/fixtures/cra/cra-xyz-gain.properties`: gain 244000 cents, taxable $1,220); all
 * other values are the pooled-average arithmetic of the engine's own definition.
 */
class F08MutationKillSpecReports : FunSpec({
    val rules = CaIta2026v1
    val unit = rules.acbUnitsPerCent
    val tp = Activities.TAXPAYER
    val sec = "SYN-F08"
    val share = Activities.SHARE
    val engine = AcbEngine(rules)

    fun d(s: String) = LocalDate.parse(s)

    val first = d("2025-01-02")

    test("F-08 TaxYearReport.taxableCents: half, truncated; nothing taxable at or below zero") {
        TaxYearReport.taxableCents(244_000) shouldBe 122_000 // CRA XYZ example: $1,220
        TaxYearReport.taxableCents(0) shouldBe 0
        TaxYearReport.taxableCents(-1) shouldBe 0
        TaxYearReport.taxableCents(-244_000) shouldBe 0
        TaxYearReport.taxableCents(1) shouldBe 0
        TaxYearReport.taxableCents(2) shouldBe 1
        TaxYearReport.taxableCents(3) shouldBe 1
        TaxYearReport.taxableCents(Long.MAX_VALUE) shouldBe Long.MAX_VALUE / 2
    }

    fun book(): List<PostedActivity> =
        listOf(
            L18.buy("b", sec, first, 20 * share, 200_000, 1),
            L18.sell("s1", sec, d("2025-03-10"), 5 * share, 70_000, 2, seq = 20, commission = 500),
            L18.sell("s2", sec, d("2025-04-10"), 5 * share, 40_000, 3, seq = 30),
            L18.sell("s3", sec, d("2025-05-10"), 5 * share, 50_000, 4, seq = 40),
            L18.sell("s4", sec, d("2026-01-05"), 5 * share, 90_000, 5, seq = 50),
            L18.buy("other-b", sec, first, 5 * share, 5_000, 6).let {
                L06Activities.posted(it.activity.copy(taxpayerId = "TP-0002", accountId = "TP-0002-NR1"), 6)
            },
            L06Activities.posted(
                L18.sell("other-s", sec, d("2025-06-01"), 5 * share, 9_999, 7).activity.copy(
                    taxpayerId = "TP-0002",
                    accountId = "TP-0002-NR1",
                ),
                7,
            ),
        )

    test("F-08 TaxYearReport.build: rows, totals and fields for one year, other taxpayers and years excluded") {
        val y = TaxYearReport.build(book().reversed(), tp, 2025)
        y.taxpayerId shouldBe tp
        y.year shouldBe 2025
        y.rows.map { it.activityId } shouldBe listOf("act-s1", "act-s2", "act-s3")
        val r = y.rows[0]
        r.securityId shouldBe sec
        r.kind shouldBe GainKind.DISPOSITION
        r.taxDate shouldBe d("2025-03-10")
        r.sequence shouldBe 20
        r.sharesUnits shouldBe 5 * share
        r.proceedsCents shouldBe 70_000
        r.outlaysCents shouldBe 500
        r.acbSoldCents shouldBe 50_000
        r.gainCents shouldBe 19_500
        r.superficialLossDeniedCents shouldBe 0
        r.notes.shouldBeEmpty()
        r.entryIds shouldBe listOf(2L)
        r.substituteEntryIds.shouldBeEmpty()
        r.currency shouldBe Currency.CAD
        r.ruleIds shouldBe listOf("SL-DEFINITION", "SL-HELD-END", "SL-IDENTICAL", "SL-WINDOW")
        y.rows.map { it.gainCents } shouldBe listOf(19_500L, -10_000L, 0L)
        y.totals.gainsCents shouldBe 19_500
        y.totals.lossesCents shouldBe -10_000
        y.totals.netCents shouldBe 9_500
        y.totals.taxableCapitalGainCents shouldBe 4_750
        y.totals.superficialLossesDeniedCents shouldBe 0
        y.warnings.shouldBeEmpty()
    }

    test("F-08 TaxYearReport.build: a year with no sales is empty with zero totals; 2026 holds only its own sale") {
        val empty = TaxYearReport.build(book(), tp, 2024)
        empty.rows.shouldBeEmpty()
        listOf(
            empty.totals.gainsCents,
            empty.totals.lossesCents,
            empty.totals.netCents,
            empty.totals.taxableCapitalGainCents,
            empty.totals.superficialLossesDeniedCents,
        ).forEach { it shouldBe 0 }
        val y26 = TaxYearReport.build(book(), tp, 2026)
        y26.rows.map { it.activityId } shouldBe listOf("act-s4")
        y26.totals.taxableCapitalGainCents shouldBe 20_000 // 90_000 - 50_000 = 40_000 gain, half taxable
        TaxYearReport.build(book(), "TP-0002", 2025).rows.map { it.activityId } shouldBe listOf("act-other-s")
        TaxYearReport.build(book(), "TP-nobody", 2025).rows.shouldBeEmpty()
    }

    test("F-08 TaxYearReport: the year is the tax date (settlement date when present), not the trade date") {
        val buy = L18.buy("b", sec, d("2024-06-03"), 10 * share, 100_000, 1)
        val crossIn = L18.sell("s-in", sec, d("2025-12-31"), 5 * share, 80_000, 2, settlement = d("2026-01-02"))
        val crossOut = L18.sell("s-out", sec, d("2024-12-31"), 4 * share, 80_000, 3, settlement = d("2025-01-02"))
        val acts = listOf(buy, crossIn, crossOut)
        TaxYearReport.build(acts, tp, 2024).rows.shouldBeEmpty()
        TaxYearReport.build(acts, tp, 2025).rows.map { it.activityId } shouldBe listOf("act-s-out")
        TaxYearReport.build(acts, tp, 2026).rows.map { it.activityId } shouldBe listOf("act-s-in")
        TaxYearReport.build(acts, tp, 2025).rows.single().taxDate shouldBe d("2025-01-02")
        TaxYearReport.yearsWithRows(acts, tp) shouldBe listOf(2026, 2025)
    }

    test("F-08 TaxYearReport.yearsWithRows: newest first, one entry per year, only the asked taxpayer") {
        TaxYearReport.yearsWithRows(book(), tp) shouldBe listOf(2026, 2025)
        TaxYearReport.yearsWithRows(book(), "TP-0002") shouldBe listOf(2025)
        TaxYearReport.yearsWithRows(book(), "TP-nobody").shouldBeEmpty()
    }

    test("F-08 TaxYearReport: rows sort by tax date, then sequence, then entry id, not by replay order") {
        fun sale(
            key: String,
            date: String,
            seq: Long,
            entry: Long,
        ) = L18.sell(key, sec, d(date), share, 20_000, entry, seq = seq)
        val buy = L18.buy("b", sec, first, 10 * share, 100_000, 1)
        // Date decides over sequence: the later date has the smaller sequence.
        val byDate = listOf(buy, sale("a", "2025-06-02", 1, 10), sale("b2", "2025-06-01", 9, 11))
        TaxYearReport.build(byDate, tp, 2025).rows.map { it.activityId } shouldBe listOf("act-b2", "act-a")
        // Same date: sequence decides over entry id.
        val bySeq = listOf(buy, sale("x", "2025-06-01", 2, 10), sale("y", "2025-06-01", 1, 11))
        TaxYearReport.build(bySeq, tp, 2025).rows.map { it.activityId } shouldBe listOf("act-y", "act-x")
        // Same date and sequence: entry id decides over idempotency key (which is what replay order would use).
        val byEntry = listOf(buy, sale("a", "2025-06-01", 5, 12), sale("b3", "2025-06-01", 5, 11))
        TaxYearReport.build(byEntry, tp, 2025).rows.map { it.activityId } shouldBe listOf("act-b3", "act-a")
    }

    test("F-08 TaxYearReport: a denied superficial loss shows in the row, the note and the totals") {
        val acts =
            listOf(
                L18.buy("b", sec, first, 10 * share, 100_000, 1),
                L18.sell("s", sec, d("2025-08-15"), 10 * share, 50_000, 2),
                L18.buy("r1", sec, d("2025-08-20"), 4 * share, 24_000, 9),
                L18.buy("r2", sec, d("2025-08-25"), 6 * share, 36_000, 4),
            )
        val y = TaxYearReport.build(acts, tp, 2025)
        val r = y.rows.single()
        r.superficialLossDeniedCents shouldBe 50_000
        r.gainCents shouldBe 0
        r.substituteEntryIds shouldBe listOf(4L, 9L)
        r.notes shouldBe
            listOf(
                "SL-PARTIAL: loss denied 50000 cents; sale entry 2; " +
                    "substituted buy entries 4, 9; outcome ADDED_TO_ACB",
            )
        y.totals.superficialLossesDeniedCents shouldBe 50_000
        y.totals.lossesCents shouldBe 0
    }

    test("F-08 TaxYearReport FX: a USD sale is converted at its own trade-date rate and says so, with zero padding") {
        val fx = L08Fx.cache()
        val buy = L25.usdBuy("b", sec, d("2025-03-04"), 10 * share, 100_000, 1)
        val sell = L25.usdSell("s", sec, d("2025-03-05"), 4 * share, 50_001, 2, commission = 402)
        val y = TaxYearReport.build(listOf(buy, sell), tp, 2025, fx)
        val r = y.rows.single()
        r.currency shouldBe Currency.CAD
        r.proceedsCents shouldBe L25.cad(fx, 50_001, d("2025-03-05"))
        r.outlaysCents shouldBe L25.cad(fx, 402, d("2025-03-05"))
        r.notes shouldBe
            listOf(
                "FX: USD 500.01 proceeds and 4.02 commission converted at 1.4370 " +
                    "(Bank of Canada rate of 2025-03-05)",
            )
        TaxYearReport.yearsWithRows(listOf(buy, sell), tp, fx) shouldBe listOf(2025)
        // Without a cache (fx == null) the USD buy is rejected FX-RATE-MISSING (owner decision E13, 2026-12-30), so the
        // sale has no shares behind it: no row, never a USD amount shown as CAD cents.
        val plain = TaxYearReport.build(listOf(buy, sell), tp, 2025)
        plain.rows.shouldBeEmpty()
        plain.warnings.map { it.ruleId } shouldContain "FX-RATE-MISSING"
        // Small amounts and a rate below 1.1 keep their leading zeros: 0.05, 0.01 and 1.0050.
        val synthetic =
            FxRateCache.fromValetJson(
                listOf(
                    ValetResponse(
                        """{"observations":[{"d":"2025-01-02","FXUSDCAD":{"v":"1.0050"}},""" +
                            """{"d":"2025-03-05","FXUSDCAD":{"v":"1.0050"}}]}""",
                        d("2025-01-02"),
                        d("2025-03-05"),
                    ),
                ),
            )
        val buy2 = L25.usdBuy("b2", sec, d("2025-01-02"), 10 * share, 100_000, 1)
        val sell2 = L25.usdSell("s2", sec, d("2025-03-05"), 4 * share, 5, 2, commission = 1)
        TaxYearReport.build(listOf(buy2, sell2), tp, 2025, synthetic).rows.single().notes shouldBe
            listOf("FX: USD 0.05 proceeds and 0.01 commission converted at 1.0050 (Bank of Canada rate of 2025-03-05)")
    }

    // ---- BookValueComparison ----

    val key = PoolKey(tp, sec)

    fun poolOf(vararg acts: PostedActivity): AcbPool = engine.replaySuperficial(acts.toList()).pools.getValue(key)

    test("F-08 BookValueComparison: a return of capital the book value ignores is described with a positive amount") {
        val pool =
            poolOf(
                L18.buy("b", sec, first, 10 * share, 100_000, 1),
                L06Activities.roc("r", d("2025-02-01"), sec, 10_000, 5),
            )
        val diff = BookValueComparison.compare(mapOf(key to pool), mapOf(key to 100_000L)).single()
        diff.acbCents shouldBe 90_000
        diff.differenceCents shouldBe -10_000
        val reason = diff.reasons.single()
        reason.ruleId shouldBe "ROC-REDUCES-ACB"
        reason.amountMinor shouldBe -10_000
        reason.entryIds shouldBe listOf(1005L)
        reason.text shouldBe "Returns of capital lower ACB by \$100.00; book value that ignores them is higher."
    }

    test("F-08 BookValueComparison: buy commissions and denied superficial losses are told apart and add up") {
        val commission = poolOf(L18.buy("b", sec, first, 10 * share, 100_000, 1, commission = 995))
        val c = BookValueComparison.compare(mapOf(key to commission), mapOf(key to 100_000L)).single()
        c.differenceCents shouldBe 995
        c.reasons.single().let {
            it.ruleId shouldBe "COST-BUY-COMMISSION"
            it.amountMinor shouldBe 995
            it.entryIds shouldBe listOf(1L)
            it.text shouldBe "Buy commissions of \$9.95 are added to ACB; book value that omits them is lower."
        }
        val sl =
            poolOf(
                L18.buy("b0", sec, first, 10 * share, 100_000, 1),
                L18.sell("s", sec, d("2025-08-15"), 10 * share, 50_000, 2),
                L18.buy("r", sec, d("2025-08-20"), 10 * share, 60_000, 3),
            )
        sl.totalAcb shouldBe 110_000L * unit
        val s = BookValueComparison.compare(mapOf(key to sl), mapOf(key to 60_000L)).single()
        s.differenceCents shouldBe 50_000
        s.reasons.single().let {
            it.ruleId shouldBe "SL-ADDBACK-TARGET"
            it.amountMinor shouldBe 50_000
            it.text shouldBe
                "Denied superficial losses of \$500.00 are added back to ACB; book value without them is lower."
        }
        // A remainder no step explains is labelled, never given to another rule, and the parts sum to the difference.
        val off = BookValueComparison.compare(mapOf(key to sl), mapOf(key to 59_999L)).single()
        off.reasons.sumOf { it.amountMinor } shouldBe off.differenceCents
        off.reasons.last().ruleId shouldBe "UNEXPLAINED"
        off.reasons.last().amountMinor shouldBe 1
        off.reasons.last().text shouldBe
            "\$0.01 of the difference is not explained by any recorded pool step; " +
            "the broker's book value may follow a different method."
        BookValueComparison.compare(mapOf(key to sl), mapOf(key to 110_000L)).single().reasons.shouldBeEmpty()
    }

    test("F-08 BookValueComparison.compare: which holdings are compared, and in key order") {
        val sold = PoolKey(tp, "A-SOLD")
        val empty = PoolKey(tp, "B-EMPTY")
        val held = PoolKey(tp, "C-HELD")
        val missing = PoolKey(tp, "D-NOPOOL")
        val change = PoolChange("a", 1, first, 0, 0, emptySet())
        val pools =
            mapOf(
                held to AcbPool(held, 1, 0, emptyList()),
                empty to AcbPool(empty, 0, 0, emptyList()),
                sold to AcbPool(sold, 0, 0, listOf(change)),
            )
        val books = mapOf(missing to 5L, held to 0L, empty to 0L, sold to 0L)
        val out = BookValueComparison.compare(pools, books)
        // A fully sold holding (history, no shares) and a pool with shares are kept; a never-used empty pool is not.
        out.map { it.key.securityId } shouldBe listOf("A-SOLD", "C-HELD", "D-NOPOOL")
        out.last().reasons.single().ruleId shouldBe BookValueComparison.NO_LEDGER_HISTORY
        out.last().reasons.single().amountMinor shouldBe -5
        out.last().reasons.single().entryIds.shouldBeEmpty()
        // Two taxpayers: the taxpayer id orders before the security id.
        val laterTp = PoolKey("TP-B", "AAA")
        val earlierTp = PoolKey("TP-A", "ZZZ")
        BookValueComparison.compare(emptyMap(), mapOf(laterTp to 1L, earlierTp to 2L)).map { it.key } shouldBe
            listOf(earlierTp, laterTp)
    }

    test("F-08 BookValueComparison.compareAll: no book value, no pool, and warning-only holdings each get their row") {
        val a =
            poolOf(L18.buy("b", sec, first, 10 * share, 100_000, 1), L18.buy("b2", sec, first.plusDays(1), 0, 500, 2))
        val noPool = PoolKey(tp, "SYN-NOPOOL")
        val warnOnly = PoolKey(tp, "SYN-WARN")
        val warning = dev.ledgerline.calc.Reason("DATA-GAP-X", "text", listOf(9L), 0)
        val rows =
            BookValueComparison.compareAll(
                pools = mapOf(key to a),
                bookValues = mapOf(noPool to 700L),
                warnings = mapOf(warnOnly to listOf(warning)),
            )
        rows.map { it.key.securityId } shouldBe listOf("SYN-F08", "SYN-NOPOOL", "SYN-WARN")
        val noBook = rows[0]
        noBook.bookValueCents shouldBe null
        noBook.differenceCents shouldBe null
        noBook.acbCents shouldBe 100_500
        noBook.reasons.single().ruleId shouldBe BookValueComparison.NO_BROKER_VALUE
        noBook.reasons.single().entryIds shouldBe listOf(1L, 2L)
        noBook.reasons.single().amountMinor shouldBe 0
        val gap = rows[1]
        gap.bookValueCents shouldBe 700
        gap.acbCents shouldBe 0
        gap.differenceCents shouldBe -700
        gap.reasons.single().ruleId shouldBe BookValueComparison.DATA_GAP
        gap.reasons.single().amountMinor shouldBe -700
        rows[2].bookValueCents shouldBe null
        rows[2].acbCents shouldBe 0
        rows[2].reasons shouldBe listOf(warning)
        // A zero book value with no pool differs by nothing: no reason.
        BookValueComparison.compareAll(emptyMap(), mapOf(noPool to 0L)).single().reasons.shouldBeEmpty()
        // Warnings are appended after the row's own reasons.
        BookValueComparison.compareAll(mapOf(key to a), emptyMap(), mapOf(key to listOf(warning))).single().reasons
            .map { it.ruleId } shouldBe listOf(BookValueComparison.NO_BROKER_VALUE, "DATA-GAP-X")
    }

    test("F-08 BookValueCsv: header, dollars with optional two decimals, whitespace, duplicates and malformed rows") {
        val ok = dev.ledgerline.calc.BookValueCsv.parse(tp, "security_id,book_value\n\n A , 10 \nB,0.05\nC,1234.50\n")
        ok shouldBe mapOf(PoolKey(tp, "A") to 1_000L, PoolKey(tp, "B") to 5L, PoolKey(tp, "C") to 123_450L)
        ok.keys.map { it.securityId } shouldBe listOf("A", "B", "C")
        dev.ledgerline.calc.BookValueCsv.parse(tp, "security_id,book_value\n").isEmpty() shouldBe true

        fun bad(csv: String) = runCatching { dev.ledgerline.calc.BookValueCsv.parse(tp, csv) }.isFailure shouldBe true
        bad("")
        bad("security,book_value\nA,1")
        bad("security_id,book_value\nA")
        bad("security_id,book_value\nA,1,2")
        bad("security_id,book_value\n,5")
        bad("security_id,book_value\nA,5.5")
        bad("security_id,book_value\nA,.50")
        bad("security_id,book_value\nA,5.123")
        bad("security_id,book_value\nA,-5")
        bad("security_id,book_value\nA,x")
        bad("security_id,book_value\nA,1\nA,2")
    }
})
