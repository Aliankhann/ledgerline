package dev.ledgerline.spec

import dev.ledgerline.calc.PoolKey
import dev.ledgerline.core.AccountType
import dev.ledgerline.core.ActivityType
import dev.ledgerline.core.Currency
import dev.ledgerline.ingest.BrokerFormat
import dev.ledgerline.ingest.BrokerFormats
import dev.ledgerline.ingest.CanonicalCsv
import dev.ledgerline.testsupport.L29Api
import dev.ledgerline.testsupport.L29Api.byLine
import dev.ledgerline.testsupport.L29Demo
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.time.LocalDate

/**
 * L-29 Wealthsimple-style CSV adapter, AC1 to AC8 and AC12 (header, mapping, row checks). PROVISIONAL: the story is a
 * Draft. AC9 to AC11 and AC13 to AC15 are `L29WealthsimpleStyleRowsSpec`, AC16 to AC19 `L29WealthsimpleStyleFxSpec`,
 * HTTP is `L29WealthsimpleStyleHttpSpec` (Integration). Split only for the 400-line file limit.
 *
 * Every input is a row of the owner's synthetic demo file (`tests/fixtures/ws_style/activities_demo.csv`, physical
 * line numbers as in the story, header = line 1) or that row with one named column edited. Every expected value is
 * the story's own arithmetic. No tax value is asserted. The new production surface is listed on [L29Api].
 */
class L29WealthsimpleStyleSpec : FunSpec({

    val demo = L29Api.parse(L29Demo.text)
    val acts by lazy { demo.byLine() }

    fun one(csv: String) = L29Api.parse(csv).let { it.rejections to it.byLine() }

    // ---------------- AC1 / AC2 / AC3 header and taxpayer ----------------

    test("L-29 AC1: the exact 16-column header is WS-style and the demo file previews 46 rows read") {
        L29Demo.lines shouldHaveSize 47
        L29Demo.COLUMNS shouldHaveSize 16
        BrokerFormats.detect(L29Demo.HEADER) shouldBe BrokerFormat.WEALTHSIMPLE_STYLE
        BrokerFormats.detectFile(L29Demo.text) shouldBe L29Api.FORMAT
        val r = L29Api.classify(L29Demo.text)
        r.format shouldBe L29Api.FORMAT
        r.format shouldBe BrokerFormat.WEALTHSIMPLE_STYLE
        r.rowsRead shouldBe 46
        r.fileErrors.shouldBeEmpty()
        // the other two formats are still detected as themselves
        BrokerFormats.detect(CanonicalCsv.COLUMNS.joinToString(",")) shouldBe BrokerFormat.CANONICAL
        BrokerFormats.detect(BrokerFormats.BROKER_B_COLUMNS.joinToString(",")) shouldBe BrokerFormat.BROKER_B
    }

    test("L-29 AC2: net_cash_amount renamed to net_cash is HEADER_INVALID, no row is read, all three headers named") {
        val bad = L29Demo.text.replaceFirst("net_cash_amount", "net_cash")
        val r = L29Api.classify(bad)
        r.format shouldBe null
        r.rows.shouldBeEmpty()
        r.rowsRead shouldBe 0
        r.fileErrors.map { it.code } shouldContainExactly listOf("HEADER_INVALID")
        val message = r.fileErrors.single().message
        message shouldContain CanonicalCsv.COLUMNS.joinToString(",")
        message shouldContain BrokerFormats.BROKER_B_COLUMNS.joinToString(",")
        message shouldContain L29Demo.HEADER
        val parsed = L29Api.parse(bad)
        parsed.activities.shouldBeEmpty()
        parsed.rejections.shouldBeEmpty()
        // never guessed by position or similar name: a reordered header is unknown too
        val reordered = (listOf(L29Demo.COLUMNS[1], L29Demo.COLUMNS[0]) + L29Demo.COLUMNS.drop(2)).joinToString(",")
        L29Api.classify(L29Demo.text.replaceFirst(L29Demo.HEADER, reordered)).fileErrors.map { it.code } shouldBe
            listOf("HEADER_INVALID")
    }

    test("L-29 AC3: a WS-style file with no taxpayer is one IMPORT_DEFAULTS_REQUIRED file error and no row is read") {
        val r = L29Api.classify(L29Demo.text, taxpayer = null)
        r.format shouldBe L29Api.FORMAT
        r.fileErrors.map { it.code } shouldContainExactly listOf("IMPORT_DEFAULTS_REQUIRED")
        r.rows.shouldBeEmpty()
        r.new shouldBe 0
        r.rowsRead shouldBe 0
        val p = L29Api.parse(L29Demo.text, taxpayer = null)
        p.activities.shouldBeEmpty()
        p.rejections.shouldBeEmpty()
        p.fileErrors.map { it.code } shouldContainExactly listOf("IMPORT_DEFAULTS_REQUIRED")
    }

    // ---------------- AC4 / AC5 mapping ----------------

    test("L-29 AC4: line 6 (MSFT BUY 3.5 @ 468.20, net -1638.70) maps to one canonical BUY") {
        demo.rejections.shouldBeEmpty()
        val a = acts.getValue(6)
        a.activityType shouldBe ActivityType.BUY
        a.securityId shouldBe "MSFT"
        a.effectiveDate shouldBe LocalDate.of(2026, 11, 18)
        a.settlementDate shouldBe LocalDate.of(2026, 11, 19)
        a.quantity shouldBe 3_500_000L
        a.amountMinor shouldBe 163_870L
        a.commissionMinor shouldBe 0L
        a.currency shouldBe Currency.USD
        a.accountType shouldBe AccountType.NON_REGISTERED
        a.accountId shouldBe "DEMO-NR-001"
        a.taxpayerId shouldBe "TP-0001"
        a.description shouldBe "MSFT - Microsoft Corporation: Bought 3.5000 shares"
    }

    test("L-29 AC4: a buy with a commission has amount = |net_cash_amount| minus commission (derived from line 6)") {
        // DERIVED (synthetic edit): 3.5 x 468.20 = 1638.70 gross; with a 0.10 commission the cash out is 1638.80.
        val (rej, byLine) = one(L29Demo.withEdit(6, "commission" to "0.10", "net_cash_amount" to "-1638.80"))
        rej.shouldBeEmpty()
        byLine.getValue(6).amountMinor shouldBe 163_870L
        byLine.getValue(6).commissionMinor shouldBe 10L
    }

    test("L-29 AC5: line 5 (AAPL SELL -5 @ 283.20, commission 0.02, net 1415.98) is a SELL of gross 1416.00 USD") {
        val a = acts.getValue(5)
        a.activityType shouldBe ActivityType.SELL
        a.securityId shouldBe "AAPL"
        a.quantity shouldBe 5_000_000L
        a.commissionMinor shouldBe 2L
        a.amountMinor shouldBe 141_600L
        a.currency shouldBe Currency.USD
        a.effectiveDate shouldBe LocalDate.of(2026, 12, 3)
        a.settlementDate shouldBe LocalDate.of(2026, 12, 4)
    }

    // ---------------- AC6 net-cash consistency ----------------

    test("L-29 AC6 A: line 27 (XEQT 12.3750 x 35.6200 = 440.7975, net -440.80) is accepted at 440.80 CAD") {
        val a = acts.getValue(27)
        a.amountMinor shouldBe 44_080L
        a.currency shouldBe Currency.CAD
    }

    test("L-29 AC6 B: line 5 with net_cash_amount 1415.00 is rejected on that line only; 45 other rows are read") {
        val r = L29Api.parse(L29Demo.withEdit(5, "net_cash_amount" to "1415.00"))
        r.rejections.map { Triple(it.line, it.code, it.field) } shouldContainExactly
            listOf(Triple(5, L29Api.NET_CASH_MISMATCH, "net_cash_amount"))
        r.activities shouldHaveSize 45
        r.fileErrors.shouldBeEmpty()
    }

    test("L-29 AC6 C: line 3 (VFV SELL 8 x 177.75 = 1422.00, commission 0.00, net 1422.00) is accepted at 1422.00") {
        acts.getValue(3).amountMinor shouldBe 142_200L
        acts.getValue(3).commissionMinor shouldBe 0L
    }

    test("L-29 AC6: the half-cent boundary: a difference of exactly 0.005 is accepted, anything larger is rejected") {
        // 1.0000 x 10.0050 = 10.0050 gross, so net -10.00 and -10.01 are both 0.005 away (accepted: not "more than").
        fun edited(net: String) =
            one(L29Demo.withEdit(6, "quantity" to "1.0000", "unit_price" to "10.0050", "net_cash_amount" to net))
        listOf("-10.00", "-10.01").forEach { edited(it).first.shouldBeEmpty() }
        listOf("-9.99", "-10.02", "-10.50").forEach { net ->
            edited(net).first.map { it.line to it.code } shouldContainExactly listOf(6 to L29Api.NET_CASH_MISMATCH)
        }
    }

    test("L-29 AC6: commission goes the story's way: minus on a sell, plus on a buy; the wrong way is a mismatch") {
        // Line 5 as if the commission had been added (1416.02) and line 6 as if it had been subtracted (-1638.60).
        L29Api.parse(L29Demo.withEdit(5, "net_cash_amount" to "1416.02")).rejections.map { it.line to it.code } shouldBe
            listOf(5 to L29Api.NET_CASH_MISMATCH)
        L29Api.parse(L29Demo.withEdit(6, "commission" to "0.10", "net_cash_amount" to "-1638.60"))
            .rejections.map { it.line to it.code } shouldBe listOf(6 to L29Api.NET_CASH_MISMATCH)
    }

    // ---------------- AC7 sign rules ----------------

    test("L-29 AC7 A: line 3 with quantity 8.0000 (a SELL not negative) is SELL_QUANTITY_NOT_NEGATIVE on quantity") {
        val r = L29Api.parse(L29Demo.withEdit(3, "quantity" to "8.0000"))
        r.rejections.map { Triple(it.line, it.code, it.field) } shouldContainExactly
            listOf(Triple(3, "SELL_QUANTITY_NOT_NEGATIVE", "quantity"))
        r.activities shouldHaveSize 45
    }

    test("L-29 AC7 B: line 6 with quantity -3.5000 (a BUY negative) is BUY_QUANTITY_NOT_POSITIVE on quantity") {
        val r = L29Api.parse(L29Demo.withEdit(6, "quantity" to "-3.5000"))
        r.rejections.map { Triple(it.line, it.code, it.field) } shouldContainExactly
            listOf(Triple(6, L29Api.BUY_QUANTITY_NOT_POSITIVE, "quantity"))
        r.activities shouldHaveSize 45
    }

    // ---------------- AC8 fractional shares ----------------

    test("L-29 AC8: line 27 XEQT 12.3750 is exactly 12375000 units at the 10^-6 scale") {
        acts.getValue(27).quantity shouldBe 12_375_000L
        acts.getValue(27).securityId shouldBe "XEQT"
    }

    test("L-29 AC8: more decimals than the scale is QUANTITY_TOO_PRECISE on quantity (as L-01), only that row") {
        // 12.3750001 x 35.62 = 440.79753 stays within half a cent of 440.80, so only the precision rule applies.
        val r = L29Api.parse(L29Demo.withEdit(27, "quantity" to "12.3750001"))
        r.rejections.map { Triple(it.line, it.code, it.field) } shouldContainExactly
            listOf(Triple(27, "QUANTITY_TOO_PRECISE", "quantity"))
        r.activities shouldHaveSize 45
    }

    test("L-29 AC8: XEQT holds 112.375 shares before the 10-share sale of line 4 and 102.375 after it") {
        val key = PoolKey("TP-0001", "XEQT")
        val xeqt = L29Api.postedByLine(demo) { it.securityId == "XEQT" && it.activityType != ActivityType.DIVIDEND }
        xeqt.map { it.entryId }.sorted() shouldContainExactly listOf(4L, 12L, 27L, 42L)
        val beforeSale = L29Api.replay(xeqt.filter { it.entryId != 4L })
        beforeSale.pools.getValue(key).shares shouldBe 112_375_000L
        val after = L29Api.replay(xeqt)
        after.rejections.shouldBeEmpty()
        after.pools.getValue(key).shares shouldBe 102_375_000L
    }

    // ---------------- AC12 unmapped values are rejected ----------------

    test("L-29 AC12 A: line 3 with activity_type Transfer is UNKNOWN_ACTIVITY_TYPE on activity_type; others posted") {
        val r = L29Api.parse(L29Demo.withEdit(3, "activity_type" to "Transfer"))
        r.rejections.map { Triple(it.line, it.code, it.field) } shouldContainExactly
            listOf(Triple(3, "UNKNOWN_ACTIVITY_TYPE", "activity_type"))
        r.activities shouldHaveSize 45
    }

    test("L-29 AC12: a Trade sub-type other than BUY or SELL is UNKNOWN_ACTIVITY_TYPE on activity_sub_type") {
        val r = L29Api.parse(L29Demo.withEdit(3, "activity_sub_type" to "SHORT"))
        r.rejections.map { Triple(it.line, it.code, it.field) } shouldContainExactly
            listOf(Triple(3, "UNKNOWN_ACTIVITY_TYPE", "activity_sub_type"))
        r.activities shouldHaveSize 45
    }

    test("L-29 AC12 B: line 3 with account_type TFSA is UNKNOWN_ACCOUNT_TYPE on account_type") {
        val r = L29Api.parse(L29Demo.withEdit(3, "account_type" to "TFSA"))
        r.rejections.map { Triple(it.line, it.code, it.field) } shouldContainExactly
            listOf(Triple(3, "UNKNOWN_ACCOUNT_TYPE", "account_type"))
        r.activities shouldHaveSize 45
    }

    test("L-29 AC12: a trade direction other than LONG is rejected naming direction; nothing is guessed") {
        val r = L29Api.parse(L29Demo.withEdit(3, "direction" to "SHORT"))
        r.rejections.map { it.line to it.field } shouldContainExactly listOf(3 to "direction")
        r.rejections.single().code.isNotBlank() shouldBe true
        r.activities shouldHaveSize 45
    }
})
