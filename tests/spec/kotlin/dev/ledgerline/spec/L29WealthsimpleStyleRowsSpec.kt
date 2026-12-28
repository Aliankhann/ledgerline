package dev.ledgerline.spec

import dev.ledgerline.app.PreviewStatus
import dev.ledgerline.calc.CaIta2026v1
import dev.ledgerline.calc.PoolKey
import dev.ledgerline.calc.TaxYearReport
import dev.ledgerline.core.ActivityType
import dev.ledgerline.core.Currency
import dev.ledgerline.testsupport.L29Api
import dev.ledgerline.testsupport.L29Api.byLine
import dev.ledgerline.testsupport.L29Demo
import dev.ledgerline.testsupport.NominalFx
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldMatch
import java.time.LocalDate

/**
 * L-29 AC9 to AC11 and AC13 to AC15 (dates, cash rows, order independence, keys, identical rows). PROVISIONAL: the
 * story is a Draft. Owner inputs these tests follow only as the story states them: C7 tax date = settlement date (AC9),
 * the `transaction_time` tie-break (AC13, amends C4), the key scheme as far as its observable properties (AC14), the
 * warning id (AC15). The tests assert no CAD amount and no tax figure; USD rows run with the nominal 1:1 table (NominalFx), so only shares,
 * dates and identities are compared (see `L29WealthsimpleStyleFxSpec` for rates).
 */
class L29WealthsimpleStyleRowsSpec : FunSpec({

    fun d(
        y: Int,
        m: Int,
        day: Int,
    ): LocalDate = LocalDate.of(y, m, day)

    val demo = L29Api.parse(L29Demo.text)
    val acts by lazy { demo.byLine() }
    val tp = L29Demo.TP

    // ---------------- AC9 tax date ----------------

    test("L-29 AC9: line 5 AAPL SELL carries trade 2026-12-03 and settlement 2026-12-04; its tax date is 12-04") {
        val a = acts.getValue(5)
        a.effectiveDate shouldBe d(2026, 12, 3)
        a.settlementDate shouldBe d(2026, 12, 4)
        CaIta2026v1.taxDate(a) shouldBe d(2026, 12, 4)
    }

    test("L-29 AC9 B: line 14 (Friday 2026-08-21, settles Monday 2026-08-24) has tax date 2026-08-24") {
        val a = acts.getValue(14)
        a.effectiveDate shouldBe d(2026, 8, 21)
        a.settlementDate shouldBe d(2026, 8, 24)
        CaIta2026v1.taxDate(a) shouldBe d(2026, 8, 24)
        val rows =
            TaxYearReport.build(
                L29Api.postedByLine(demo) { it.securityId == "AAPL" },
                tp,
                2026,
                NominalFx.cache(),
            ).rows
        rows.map { it.taxDate } shouldContainExactly listOf(d(2026, 3, 13), d(2026, 8, 24), d(2026, 12, 4))
    }

    test("L-29 AC9 (synthetic boundary): trade 2025-12-30, settlement 2026-01-02 is a 2026 tax-year row, not 2025") {
        // SYNTHETIC, not in the demo file (the story lets QE build it): line 42 (XEQT BUY 75) then line 4 re-dated.
        val csv =
            L29Demo.file(
                listOf(
                    L29Demo.line(42),
                    L29Demo.edit(
                        L29Demo.line(4),
                        "transaction_date" to "2025-12-30",
                        "settlement_date" to "2026-01-02",
                    ),
                ),
            )
        val posted = L29Api.postedByLine(L29Api.parse(csv))
        posted shouldHaveSize 2
        TaxYearReport.build(posted, tp, 2026).rows.map { it.taxDate } shouldContainExactly listOf(d(2026, 1, 2))
        TaxYearReport.build(posted, tp, 2025).rows.shouldBeEmpty()
    }

    // ---------------- AC10 dividends ----------------

    test("L-29 AC10 A: line 2 is DIVIDEND XEQT 30.71 CAD, 2026-12-22 both dates, no quantity, no commission") {
        val a = acts.getValue(2)
        a.activityType shouldBe ActivityType.DIVIDEND
        a.securityId shouldBe "XEQT"
        a.amountMinor shouldBe 3_071L
        a.currency shouldBe Currency.CAD
        a.effectiveDate shouldBe d(2026, 12, 22)
        a.settlementDate shouldBe d(2026, 12, 22)
        a.quantity shouldBe null
        a.commissionMinor shouldBe 0L
        a.description shouldBe "Cash dividend/distribution"
    }

    test("L-29 AC10 B: line 23 AAPL 4.13 USD; the quoted comma does not split the row and the text is kept") {
        L29Demo.cells(L29Demo.line(23)) shouldHaveSize 16
        val a = acts.getValue(23)
        a.activityType shouldBe ActivityType.DIVIDEND
        a.securityId shouldBe "AAPL"
        a.amountMinor shouldBe 413L
        a.currency shouldBe Currency.USD
        a.description shouldBe "Cash dividend, net of withholding"
        a.quantity shouldBe null
        a.commissionMinor shouldBe 0L
    }

    test("L-29 AC10: a dividend does not change the pool (shares or ACB): XEQT with and without its 5 dividends") {
        val key = PoolKey(tp, "XEQT")
        val all = L29Api.postedByLine(demo) { it.securityId == "XEQT" }
        val noDividends = all.filter { it.activity.activityType != ActivityType.DIVIDEND }
        all.size - noDividends.size shouldBe 5
        L29Api.replay(all).pools.getValue(key) shouldBe L29Api.replay(noDividends).pools.getValue(key)
    }

    // ---------------- AC11 deposits and withdrawals ----------------

    test("L-29 AC11 A and B: lines 47 and 46 are DEPOSIT 30000.00 CAD and DEPOSIT 25000.00 USD, no security") {
        val cad = acts.getValue(47)
        val usd = acts.getValue(46)
        listOf(cad, usd).forEach {
            it.activityType shouldBe ActivityType.DEPOSIT
            it.securityId shouldBe null
            it.quantity shouldBe null
            it.commissionMinor shouldBe 0L
            it.effectiveDate shouldBe d(2025, 12, 1)
        }
        cad.amountMinor shouldBe 3_000_000L
        cad.currency shouldBe Currency.CAD
        usd.amountMinor shouldBe 2_500_000L
        usd.currency shouldBe Currency.USD
    }

    test("L-29 AC11 C: line 17 WITHDRAWAL -1200.00 CAD is a WITHDRAWAL of 1200.00 (non-negative canonical amount)") {
        val a = acts.getValue(17)
        a.activityType shouldBe ActivityType.WITHDRAWAL
        a.amountMinor shouldBe 120_000L
        a.currency shouldBe Currency.CAD
        a.securityId shouldBe null
        acts.values.all { it.amountMinor >= 0 && it.commissionMinor >= 0 } shouldBe true
        acts.values.none { it.activityType == ActivityType.FX_CONVERSION } shouldBe true
    }

    // ---------------- AC13 order independence ----------------

    fun figures(csv: String): Triple<Map<PoolKey, Pair<Long, Long>>, String, List<List<Any?>>> {
        val posted = L29Api.posted(L29Api.parse(csv), L29Api::isCad)
        val replay = L29Api.replay(posted)
        replay.rejections.shouldBeEmpty()
        val rows =
            TaxYearReport.build(posted, tp, 2026).rows.map {
                listOf(
                    it.taxDate,
                    it.securityId,
                    it.sharesUnits,
                    it.proceedsCents,
                    it.outlaysCents,
                    it.acbSoldCents,
                    it.gainCents,
                )
            }
        return Triple(replay.pools.mapValues { it.value.shares to it.value.totalAcb }, replay.outputHash, rows)
    }

    test("L-29 AC13: file order and oldest-first order give equal pools, tax-year rows and replay hash (CAD rows)") {
        val newestFirst = figures(L29Demo.text)
        val oldestFirst = figures(L29Demo.reversed())
        L29Demo.cells(L29Demo.line(2))[0] shouldBe "2026-12-22"
        L29Demo.cells(L29Demo.line(47))[0] shouldBe "2025-12-01"
        oldestFirst.first shouldBe newestFirst.first
        oldestFirst.third shouldBe newestFirst.third
        oldestFirst.second shouldBe newestFirst.second
        newestFirst.first.getValue(PoolKey(tp, "XEQT")).first shouldBe 102_375_000L
    }

    test("L-29 AC13: no sale of the whole file is an over-sell in either order (shares per security)") {
        listOf(L29Demo.text, L29Demo.reversed()).forEach { csv ->
            val read = L29Api.parse(csv)
            read.activities shouldHaveSize 46
            L29Api.replay(L29Api.posted(read)).rejections.shouldBeEmpty()
        }
    }

    test("L-29 AC13 tie-break: lines 46 (USD, 08:02:21) and 47 (CAD, 08:01:21) on 2025-12-01 sequence CAD first") {
        // OWNER-INPUT (amends C4): same-date rows are sequenced by transaction_time, not by row position.
        listOf(L29Demo.text, L29Demo.reversed()).forEach { csv ->
            val r = L29Api.parse(csv)
            val byDay = r.activities.filter { it.effectiveDate == d(2025, 12, 1) }
            byDay shouldHaveSize 2
            val cad = byDay.single { it.currency == Currency.CAD }
            val usd = byDay.single { it.currency == Currency.USD }
            (cad.sourceSeq < usd.sourceSeq) shouldBe true
        }
    }

    // ---------------- AC14 idempotency key ----------------

    test("L-29 AC14: all 46 keys are distinct and match ^[A-Za-z0-9._:-]{1,64}$") {
        val keys = demo.activities.map { it.idempotencyKey }
        keys shouldHaveSize 46
        keys.toSet() shouldHaveSize 46
        keys.forEach { it shouldMatch L29Api.KEY_PATTERN }
    }

    test("L-29 AC14: re-uploading the same file is 46 DUPLICATE") {
        val r = L29Api.classify(L29Demo.text, L29Api.stored(L29Demo.text))
        listOf(r.rowsRead, r.new, r.duplicates, r.conflicts, r.rejected) shouldBe listOf(46, 0, 46, 0, 0)
        r.rows.map { it.status }.toSet() shouldBe setOf(PreviewStatus.DUPLICATE)
    }

    test("L-29 AC14: changing line 5's unit_price changes its key: NEW, not CONFLICT") {
        // 283.2004 keeps |5 x price - gross| = 0.002, inside AC6's half cent. (AC14's literal edit to a price that
        // moves the gross by more than half a cent would be rejected by AC6 before it could be NEW.)
        val held = L29Api.stored(L29Demo.text)
        val edited = L29Demo.withEdit(5, "unit_price" to "283.2004")
        val r = L29Api.classify(edited, held)
        listOf(r.rowsRead, r.new, r.duplicates, r.conflicts, r.rejected) shouldBe listOf(46, 1, 45, 0, 0)
        r.rows.single { it.status == PreviewStatus.NEW }.line shouldBe 5
        r.rows.single { it.line == 5 }.key shouldNotBe demo.byLine().getValue(5).idempotencyKey
    }

    fun keysByRow(csv: String): Map<String, List<String>> {
        val r = L29Api.parse(csv)
        val rows = csv.lines().filter { it.isNotEmpty() }
        return r.activityLines.zip(r.activities).groupBy({ rows[it.first - 1] }, { it.second.idempotencyKey })
            .mapValues { it.value.sorted() }
    }

    test("L-29 AC14: a row's key does not depend on its position in the file (only the occurrence index)") {
        keysByRow(L29Demo.text).size shouldBe 45 // 46 rows, two of them byte-identical
        keysByRow(L29Demo.reversed()) shouldBe keysByRow(L29Demo.text)
        keysByRow(L29Demo.without(2, 3, 4, 47)).forEach { (row, keys) ->
            keys.forEach { it shouldMatch L29Api.KEY_PATTERN }
            (keysByRow(L29Demo.text).getValue(row).containsAll(keys)) shouldBe true
        }
    }

    // ---------------- AC15 identical rows ----------------

    test("L-29 AC15: lines 15 and 16 are identical rows, both NEW and posted, keys equal apart from :1 and :2") {
        L29Demo.line(15) shouldBe L29Demo.line(16)
        val k15 = acts.getValue(15).idempotencyKey
        val k16 = acts.getValue(16).idempotencyKey
        k15 shouldNotBe k16
        k15.substringBeforeLast(':') shouldBe k16.substringBeforeLast(':')
        listOf(k15.substringAfterLast(':'), k16.substringAfterLast(':')) shouldContainExactly listOf("1", "2")
        val r = L29Api.classify(L29Demo.text)
        r.rows.filter { it.line in setOf(15, 16) }.map { it.status } shouldBe List(2) { PreviewStatus.NEW }
        r.new shouldBe 46
        L29Api.classify(L29Demo.text, L29Api.stored(L29Demo.text)).rows.filter { it.line in setOf(15, 16) }
            .map { it.status } shouldBe List(2) { PreviewStatus.DUPLICATE }
    }

    test("L-29 AC15: the preview warns IDENTICAL-ROWS-TREATED-AS-SEPARATE for NVDA lines [15, 16], 169250 cents") {
        val w = L29Api.classify(L29Demo.text).warnings.filter { it.ruleId == L29Api.IDENTICAL_ROWS }
        w shouldHaveSize 1
        w.single().securityId shouldBe "NVDA"
        w.single().lines shouldContainExactly listOf(15, 16)
        w.single().amountMinor shouldBe 169_250L
        w.single().text shouldContain "2"
        w.single().text.lowercase() shouldContain "separate"
    }

    test("L-29 AC15: with line 16 removed there is no identical-rows warning and the key of line 15 is unchanged") {
        val one = L29Demo.without(16)
        L29Api.classify(one).warnings.none { it.ruleId == L29Api.IDENTICAL_ROWS } shouldBe true
        L29Api.parse(one).byLine().getValue(15).idempotencyKey shouldBe acts.getValue(15).idempotencyKey
    }
})
