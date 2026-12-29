package dev.ledgerline.spec

import dev.ledgerline.calc.AcbEngine
import dev.ledgerline.calc.CaIta2026v1
import dev.ledgerline.calc.PoolKey
import dev.ledgerline.calc.PostedActivity
import dev.ledgerline.calc.fx.FxRateCache
import dev.ledgerline.testsupport.AppFx
import dev.ledgerline.testsupport.Fx2026
import dev.ledgerline.testsupport.Integration
import dev.ledgerline.testsupport.L20
import dev.ledgerline.testsupport.L29Api
import dev.ledgerline.testsupport.L29Api.previewWs
import dev.ledgerline.testsupport.L29Demo
import dev.ledgerline.testsupport.L29Identical.amountCurrency
import dev.ledgerline.testsupport.L29Identical.explainDemo
import dev.ledgerline.testsupport.L29Identical.groups
import dev.ledgerline.testsupport.L29Identical.identicalRows
import dev.ledgerline.testsupport.L29Identical.outcome
import dev.ledgerline.testsupport.L29Identical.topAcbCents
import dev.ledgerline.testsupport.NominalFx
import dev.ledgerline.testsupport.PostgresLedger
import dev.ledgerline.testsupport.withL20Api
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.core.test.TestScope
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

/**
 * Identical-rows display: docs/ui-identical-rows.md sections 1 to 3 and L-29 AC15, AC16, AC19 (the preview warning
 * and the `/explain` block). PROVISIONAL: the spec is a Draft proposal; the contract is in [L29Identical].
 *
 * Source of every number: file arithmetic only. NVDA lines 15 and 16 are 10 shares at 169.25 USD each, so the extra
 * cost counted is 169250 USD cents (10 x 169.25 = 1,692.50), used cost 338500, alternative 169250; shares after every
 * row of the file are 35 (used) and 25 (one fill), at the 10^-6 scale. No CAD cost and no ACB is written down: the
 * tests only require the two columns to differ, and the used column to equal the engine's own pool (the same replay
 * the ledger holds), so the test device NominalFx never supplies a tax figure. Docker-free tests call the route through
 * `explainFromActivities`; the preview tests need Docker and are tagged Integration.
 */
class L29IdenticalRowsDisplaySpec : FunSpec({

    val pg = PostgresLedger()
    afterSpec { pg.close() }

    val tp = L29Demo.TP
    val nvda = PoolKey(tp, "NVDA")
    val demo = L29Api.parse(L29Demo.text)
    val rows: List<PostedActivity> by lazy { L29Api.posted(demo) }
    val fxReady = L29Api.shippedFxCovers2026

    fun fxTest(
        name: String,
        block: suspend TestScope.() -> Unit,
    ) = test(name).config(enabled = fxReady, tags = setOf(Fx2026), test = block)

    /** Entry ids as `L29Api.posted` assigns them: the rank of the key among all keys. */
    fun entryIdOf(line: Int): Long {
        val key = demo.activityLines.zip(demo.activities).first { it.first == line }.second.idempotencyKey
        return demo.activities.map { it.idempotencyKey }.sorted().indexOf(key) + 1L
    }

    fun poolOf(
        posted: List<PostedActivity>,
        fx: FxRateCache,
    ) = AcbEngine(CaIta2026v1, fx).replaySuperficial(posted).pools.getValue(nvda)

    // ---------------- /explain: the identicalRows block (Docker-free) ----------------

    /** The NVDA explain body and its identicalRows block; a missing block fails the test with a plain message. */
    suspend fun nvdaBlock(fx: FxRateCache): Pair<JsonObject, JsonObject> {
        val (status, body) = explainDemo(rows, "NVDA", fx)
        status shouldBe HttpStatusCode.OK
        val block = body.identicalRows() ?: throw AssertionError("NVDA explain has no identicalRows block: $body")
        return body to block
    }

    test("UI-IR s3: NVDA explain carries one identicalRows group of 2 USD fills with extra cost 169250") {
        val (_, block) = nvdaBlock(NominalFx.cache())
        val g = block.groups().single()
        g.count shouldBe 2L
        g.tradeCurrency shouldBe "USD"
        g.extraCostMinor shouldBe 169_250L
        g.entryIds shouldContainExactly listOf(entryIdOf(15), entryIdOf(16))
        g.lines.size shouldBe 2 // numbers only: how Dev derives physical lines is an open point (see L29Identical)
    }

    test("UI-IR s2/s3, L-29 AC16: used holds 35 shares and 338500 USD cents; the alternative 25 shares and 169250") {
        val (_, block) = nvdaBlock(NominalFx.cache())
        val used = block.outcome("used")
        val alt = block.outcome("alternative")
        used.sharesUnits shouldBe 35_000_000L
        used.costMinor shouldBe 338_500L
        alt.sharesUnits shouldBe 25_000_000L
        alt.costMinor shouldBe 169_250L
    }

    test("UI-IR s2, L-29 AC16: the CAD cost and the ACB differ between the two columns (values come from the engine)") {
        val block = nvdaBlock(NominalFx.cache()).second
        val used = block.outcome("used")
        val alt = block.outcome("alternative")
        used.costCadCents shouldNotBe alt.costCadCents
        used.acbCents shouldNotBe alt.acbCents
    }

    test("UI-IR s3: used equals the pool the ledger holds, and the top-level acbCents") {
        val fx = NominalFx.cache()
        val (body, block) = nvdaBlock(fx)
        val pool = poolOf(rows, fx)
        val used = block.outcome("used")
        used.sharesUnits shouldBe pool.shares
        used.acbCents shouldBe CaIta2026v1.toReportedCents(pool.totalAcb)
        used.acbCents shouldBe body.topAcbCents()
    }

    test("UI-IR s3: the alternative is the replay with line 16 dropped (shares and ACB)") {
        val fx = NominalFx.cache()
        val one = L29Api.posted(L29Api.parse(L29Demo.without(16)))
        val pool = poolOf(one, fx)
        val alt = nvdaBlock(fx).second.outcome("alternative")
        alt.sharesUnits shouldBe pool.shares
        alt.acbCents shouldBe CaIta2026v1.toReportedCents(pool.totalAcb)
    }

    test("UI-IR s3: the demo without line 16 has no identical group, so NVDA has no block") {
        val one = L29Api.posted(L29Api.parse(L29Demo.without(16)))
        val (status, body) = explainDemo(one, "NVDA", NominalFx.cache())
        status shouldBe HttpStatusCode.OK
        body.identicalRows() shouldBe null
    }

    test("UI-IR s3: holdings without identical rows answer 200 and omit the block") {
        listOf("AAPL", "MSFT", "SHOP", "TD", "RY", "VFV", "XEQT").forEach { sec ->
            val (status, body) = explainDemo(rows, sec, NominalFx.cache())
            status shouldBe HttpStatusCode.OK
            withClue(sec) { body.identicalRows() shouldBe null }
        }
    }

    fxTest("UI-IR s2 (2026 FX): with the shipped rates used equals the real pool and the columns differ") {
        val fx = AppFx.cache()
        val (body, block) = nvdaBlock(fx)
        val pool = poolOf(rows, fx)
        val used = block.outcome("used")
        val alt = block.outcome("alternative")
        used.sharesUnits shouldBe pool.shares
        used.acbCents shouldBe CaIta2026v1.toReportedCents(pool.totalAcb)
        used.acbCents shouldBe body.topAcbCents()
        used.costCadCents shouldNotBe alt.costCadCents
        used.acbCents shouldNotBe alt.acbCents
        alt.acbCents shouldBe
            CaIta2026v1.toReportedCents(poolOf(L29Api.posted(L29Api.parse(L29Demo.without(16))), fx).totalAcb)
    }

    // ---------------- preview warning (Docker) ----------------

    val tag = setOf(Integration)

    test("L-29 AC15, UI-IR s1: the identical-rows warning is NVDA lines [15, 16], 169250 in USD").config(tags = tag) {
        pg.withL20Api { _, http ->
            val res = http.previewWs(L29Demo.text)
            res.status shouldBe HttpStatusCode.OK
            val w = res.warnings().single { it.getValue("ruleId").jsonPrimitive.content == L29Api.IDENTICAL_ROWS }
            w.getValue("securityId").jsonPrimitive.content shouldBe "NVDA"
            w.getValue("lines").jsonArray.map { it.jsonPrimitive.content.toInt() } shouldContainExactly listOf(15, 16)
            val amount = w.getValue("amountMinor") as JsonPrimitive
            amount.isString shouldBe false
            amount.content.toLong() shouldBe 169_250L
            w.amountCurrency() shouldBe "USD"
        }
    }

    test("UI-IR s1: only the USD warning carries amountCurrency; a CAD data-gap warning has none").config(tags = tag) {
        pg.withL20Api { _, http ->
            // Line 4 becomes an RY sale of 500 shares on 2026-12-23; RY holds 18 then, so DATA-GAP-OVERSELL appears.
            val text =
                L29Demo.withEdit(
                    4,
                    "transaction_date" to "2026-12-23",
                    "settlement_date" to "2026-12-24",
                    "symbol" to "RY",
                    "name" to "Royal Bank of Canada",
                    "quantity" to "-500.0000",
                    "unit_price" to "1.0000",
                    "net_cash_amount" to "500.00",
                )
            val byRule = http.previewWs(text).warnings().associateBy { it.getValue("ruleId").jsonPrimitive.content }
            byRule.keys shouldBe setOf(L20.OVERSELL, L29Api.IDENTICAL_ROWS)
            byRule.getValue(L20.OVERSELL).amountCurrency() shouldBe null
            byRule.getValue(L29Api.IDENTICAL_ROWS).amountCurrency() shouldBe "USD"
        }
    }
})
