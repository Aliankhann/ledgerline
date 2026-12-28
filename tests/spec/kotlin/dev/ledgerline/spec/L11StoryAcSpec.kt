package dev.ledgerline.spec

import dev.ledgerline.app.acbVsBookModule
import dev.ledgerline.calc.AcbEngine
import dev.ledgerline.calc.BookValueComparison
import dev.ledgerline.calc.CaIta2026v1
import dev.ledgerline.calc.PoolKey
import dev.ledgerline.core.ActivityType
import dev.ledgerline.testsupport.L06Activities
import dev.ledgerline.testsupport.SourceText
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.LocalDate

/**
 * Story L-11 acceptance criteria AC1 to AC5 and AC7, quoted by id for the traceability gate.
 *
 * The story words AC1 to AC5 as a UI page over a stubbed `GET /v1/taxpayers/{id}/holdings`. The built service has
 * `GET /v1/holdings/{taxpayer}/acb-vs-book` (cents, `bookValueCents`/`acbCents`/`differenceCents`, reasons with
 * `ruleId`,
 * `amountMinor`, `entryIds`) and the UI formats it. These tests cover the data half of each AC at the route; the
 * formatting and rendering half is in the Playwright tests (`tests/e2e`, not run here) and the UI type check.
 *
 * The story's numbers are display fixtures, not tax results. They are reproduced here by the real engine on a plain
 * history, so the expected values come from the story, not from reasoning about tax: SYN-AAA bought for $1,807.50 and a
 * $12.00 return of capital gives ACB $1,795.50 against book value $1,807.50; SYN-BBB bought for $2,254.95 including a
 * $4.95 commission.
 *
 * NOT COVERED here, and why:
 * - AC3 (click an entry, `GET /v1/entries/e-0042` shows its date, type, key and lines): no `/v1/entries/{id}` route
 *   exists in `app/` (grep: none), so the entry drill-down cannot be tested; the reason's `entryIds` are checked below.
 * - AC5 input B (HTTP 500 shows an error and no stale numbers) and the exact `$` / `−` formatting of AC1, AC2, AC4:
 *   UI behaviour, no JS unit runner; the Playwright suite is the place.
 */
class L11StoryAcSpec : FunSpec({

    val engine = AcbEngine(CaIta2026v1)
    val tp1 = "TP-0001"
    val aaa = "SYN-AAA"
    val bbb = "SYN-BBB"
    val day = LocalDate.of(2025, 3, 10)

    // SYN-AAA: 60 shares for $1,807.50 (no commission), then a $12.00 return of capital. SYN-BBB: 50 shares,
    // $2,250.00 + $4.95.
    val buyA = L06Activities.trade("A1", ActivityType.BUY, day, aaa, 60_000_000L, 180_750, 0, 1)
    val buyB = L06Activities.trade("B1", ActivityType.BUY, day.plusDays(35), bbb, 50_000_000L, 225_000, 495, 2)
    val rocA = L06Activities.roc("A2", LocalDate.of(2025, 6, 30), aaa, 1_200, 3)
    val pools = engine.replay(listOf(buyA, buyB, rocA)).pools
    val csv = "security_id,book_value\nSYN-AAA,1807.50\nSYN-BBB,2254.95\n"

    fun holdings(
        taxpayer: String = tp1,
        bookCsv: String = csv,
        block: (JsonObject) -> Unit,
    ) = testApplication {
        application { acbVsBookModule(pools, bookCsv) }
        val res = client.get("/v1/holdings/$taxpayer/acb-vs-book")
        res.status shouldBe HttpStatusCode.OK
        block(Json.parseToJsonElement(res.bodyAsText()).jsonObject)
    }

    fun JsonObject.row(id: String) =
        getValue("holdings").jsonArray.map {
            it.jsonObject
        }.single { it.str("securityId") == id }

    test(
        "L-11 AC1: SYN-AAA book 180750, ACB 179550, difference -1200; SYN-BBB 225495, 225495, 0 (data)",
    ) {
        pools.getValue(PoolKey(tp1, aaa)).shares shouldBe 60_000_000L
        pools.getValue(PoolKey(tp1, bbb)).shares shouldBe 50_000_000L
        holdings { body ->
            body.getValue("holdings").jsonArray.map { it.jsonObject.str("securityId") } shouldBe listOf(aaa, bbb)
            body.row(aaa).let {
                it.num("bookValueCents") shouldBe 180_750L
                it.num("acbCents") shouldBe 179_550L
                it.num("differenceCents") shouldBe -1_200L
            }
            body.row(bbb).let {
                it.num("bookValueCents") shouldBe 225_495L
                it.num("acbCents") shouldBe 225_495L
                it.num("differenceCents") shouldBe 0L
            }
        }
    }

    test(
        "L-11 AC2: SYN-AAA has one return-of-capital reason of -1200 with text; SYN-BBB none (data)",
    ) {
        holdings { body ->
            val reasons = body.row(aaa).getValue("reasons").jsonArray.map { it.jsonObject }
            reasons.size shouldBe 1
            reasons[0].str("ruleId") shouldBe "ROC-REDUCES-ACB"
            reasons[0].num("amountMinor") shouldBe -1_200L
            reasons[0].str("text").isNotBlank() shouldBe true
            body.row(bbb).getValue("reasons").jsonArray.shouldBeEmpty()
        }
    }

    test(
        "L-11 AC3: the reason's entryIds are the return of capital's ledger entry (data; no entries route)",
    ) {
        holdings { body ->
            val ids =
                body.row(aaa).getValue("reasons").jsonArray.single().jsonObject
                    .getValue("entryIds").jsonArray.map { it.jsonPrimitive.content.toLong() }
            ids shouldBe listOf(rocA.entryId)
        }
    }

    test(
        "L-11 AC4: a -1500 difference with only a -1200 reason is delivered with a visible UNEXPLAINED reason of -300",
    ) {
        // Book value 1,810.50 against ACB 1,795.50: -1500; the return of capital explains -1200 and nothing explains
        // -300.
        val bookCsv = "security_id,book_value\nSYN-AAA,1810.50\nSYN-BBB,2254.95\n"
        holdings(bookCsv = bookCsv) { body ->
            val a = body.row(aaa)
            a.num("differenceCents") shouldBe -1_500L
            val reasons = a.getValue("reasons").jsonArray.map { it.jsonObject }
            reasons.map { it.str("ruleId") to it.num("amountMinor") } shouldBe
                listOf("ROC-REDUCES-ACB" to -1_200L, BookValueComparison.UNEXPLAINED to -300L)
            reasons.sumOf { it.num("amountMinor") } shouldBe a.num("differenceCents")
            reasons.last().str("text") shouldContain "$3.00"
        }
    }

    test("L-11 AC5: a taxpayer with no holdings gets holdings [] (input A, data half)") {
        testApplication {
            application { acbVsBookModule(emptyMap(), csv) }
            val res = client.get("/v1/holdings/$tp1/acb-vs-book")
            res.status shouldBe HttpStatusCode.OK
            res.bodyAsText() shouldContain "\"holdings\":[]"
        }
    }

    test("L-11 AC5: the UI says what to show for no holdings and for a failed load (source guard for input A and B)") {
        val ui = SourceText.read("ui/src/AcbVsBook.tsx")
        ui shouldContain "No holdings to compare for "
        ui shouldContain "Could not load: "
        // Input B: the table renders only when a view exists; an error alone does not render holdings rows.
        ui shouldContain "view && view.holdings.length > 0"
    }

    test(
        "L-11 AC7: type check and build are wired, strict TypeScript, and run in CI (guard; tsc itself is the CI step)",
    ) {
        val pkg = SourceText.read("ui/package.json")
        pkg shouldContain "\"typecheck\""
        pkg shouldContain "\"build\""
        SourceText.read("ui/tsconfig.json").replace(Regex("\\s"), "") shouldContain "\"strict\":true"
        val ci = SourceText.read(".github/workflows/ci.yml")
        listOf("npm ci", "npm run typecheck", "npm run build").forEach { ci shouldContain it }
    }
})

private fun JsonObject.str(key: String) = getValue(key).jsonPrimitive.content

private fun JsonObject.num(key: String) = getValue(key).jsonPrimitive.content.toLong()
