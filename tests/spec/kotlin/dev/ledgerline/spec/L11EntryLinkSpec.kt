package dev.ledgerline.spec

import dev.ledgerline.app.IngestionService
import dev.ledgerline.app.acbVsBookFromActivities
import dev.ledgerline.app.ingestionModule
import dev.ledgerline.calc.ActivityStore
import dev.ledgerline.ledger.LedgerRepository
import dev.ledgerline.testsupport.AppFx
import dev.ledgerline.testsupport.Integration
import dev.ledgerline.testsupport.L02Json
import dev.ledgerline.testsupport.PostgresLedger
import dev.ledgerline.testsupport.asJson
import dev.ledgerline.testsupport.entryId
import dev.ledgerline.testsupport.entryIdsOf
import dev.ledgerline.testsupport.entryLines
import dev.ledgerline.testsupport.getEntry
import dev.ledgerline.testsupport.holdings
import dev.ledgerline.testsupport.postJson
import dev.ledgerline.testsupport.reasons
import dev.ledgerline.testsupport.seededTaxpayers
import dev.ledgerline.testsupport.text
import dev.ledgerline.testsupport.withSeededApi
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull

/**
 * L-11 AC3 and AC6, the halves that depend on `GET /v1/entries/{entryId}` (docs/stories/L-11-book-value-vs-acb-view.md,
 * BA note 2026-12-30; the route is story L-30). The API contract is the header of `testsupport/L30Api.kt`.
 *
 * - AC3 (API half): the entry a reason cites opens and shows its effective date, activity type, idempotency key and both
 *   lines. The click and the rendering are UI (Playwright), unchanged. The story's stub id `e-0042` is a string; real
 *   ids are integers (BA note), so the id is read from the reason.
 * - AC6 (real stack): seed 42, every generated taxpayer: difference = ACB - book value, the reasons sum to the
 *   difference exactly, each reason has text and at least one entry id, and every cited id opens. The route is
 *   `/v1/holdings/{taxpayer}/acb-vs-book` (the QE path the story's note records), not the story's `/v1/taxpayers/..`.
 *
 * Needs Docker (Integration). Until L-30 is built both fail at the first `GET /v1/entries/{id}` (Ktor 404, empty body).
 * Figures: the story's display fixtures (SYN-AAA, $12.00 return of capital); no tax claim.
 */
class L11EntryLinkSpec : FunSpec({

    val pg = PostgresLedger()
    afterSpec { pg.close() }

    fun cents(value: Long): String = "%d.%02d".format(value / 100, value % 100)

    test(
        "L-11 AC3 (API half): the entry a ROC-REDUCES-ACB reason cites opens with date, type, key and both lines",
    )
        .config(tags = setOf(Integration)) {
            val db = pg.freshDatabase()
            val service = IngestionService(LedgerRepository(db.app))
            val buyBody =
                L02Json.body(
                    "idempotencyKey" to "TP-0001-2025-0101",
                    "securityId" to "SYN-AAA",
                    "quantity" to "60",
                    "effectiveDate" to "2025-03-10",
                    "settlementDate" to "2025-03-11",
                    "amount" to "1807.50",
                    "commission" to "0.00",
                )
            val rocBody =
                L02Json.body(
                    "idempotencyKey" to "TP-0001-2025-0102",
                    "activityType" to "RETURN_OF_CAPITAL",
                    "securityId" to "SYN-AAA",
                    "quantity" to null,
                    "effectiveDate" to "2025-06-30",
                    "settlementDate" to null,
                    "amount" to "12.00",
                    "commission" to "0.00",
                )
            testApplication {
                application {
                    ingestionModule(service)
                    acbVsBookFromActivities(
                        ActivityStore(db.app)::effectiveActivities,
                        "security_id,book_value\nSYN-AAA,1807.50\n",
                        AppFx.cache(),
                    )
                }
                client.postJson(buyBody).first shouldBe HttpStatusCode.Created
                val rocEntry =
                    client.postJson(
                        rocBody,
                    ).also { it.first shouldBe HttpStatusCode.Created }.second.entryId()
                val row =
                    client.get("/v1/holdings/TP-0001/acb-vs-book").bodyAsText().asJson().holdings()
                        .single { it.text("securityId") == "SYN-AAA" }
                val reason = row.reasons().single { it.text("ruleId") == "ROC-REDUCES-ACB" }
                val cited = reason.entryIdsOf()
                cited shouldBe listOf(rocEntry)
                val (status, body) = client.getEntry(cited.single().toString())
                status shouldBe HttpStatusCode.OK
                val entry = body.asJson()
                assertSoftly {
                    entry.entryId() shouldBe rocEntry
                    entry.text("effectiveDate") shouldBe "2025-06-30"
                    entry.text("idempotencyKey") shouldBe "TP-0001-2025-0102"
                    entry.getValue("activity").jsonObject.text("activityType") shouldBe "RETURN_OF_CAPITAL"
                    val lines = entry.entryLines()
                    lines.size shouldBe 2
                    lines.map { Triple(it.unit, it.side, it.amount) }
                        .shouldContainExactlyInAnyOrder(Triple("CAD", "DEBIT", 1_200L), Triple("CAD", "CREDIT", 1_200L))
                    lines.single { it.side == "DEBIT" }.account shouldBe "TP-0001-NR1"
                }
            }
        }

    test("L-11 AC6 (real stack): seed 42, every taxpayer: sums are exact and every reason's entry ids open")
        .config(tags = setOf(Integration)) {
            // Pass 1 (no book values) lists the holdings and their ACB; pass 2 gives each one a book value that differs
            // from its ACB by a known, varied amount, so reasons exist. The book values are test inputs, not tax values.
            val holdings = linkedMapOf<String, Long>()
            pg.withSeededApi(42L) { _, http ->
                seededTaxpayers().forEach { tp ->
                    http.get("/v1/holdings/$tp/acb-vs-book").bodyAsText().asJson().holdings()
                        .forEach {
                            holdings["$tp/${it.text("securityId")}"] = it.getValue("acbCents").jsonPrimitive.long
                        }
                }
            }
            holdings.size shouldBeGreaterThan 0
            // The book-value file names no taxpayer, so it is keyed by security only: the first taxpayer's ACB decides.
            val bySecurity =
                holdings.entries.groupBy(
                    { it.key.substringAfter('/') },
                    { it.value },
                ).mapValues { it.value.first() }
            val bookCsv =
                bySecurity.entries.withIndex().joinToString("\n", "security_id,book_value\n", "\n") { (i, e) ->
                    val book = maxOf(0L, e.value + (i % 3 - 1) * 1_500L + i)
                    "${e.key},${cents(book)}"
                }
            var compared = 0
            var withReasons = 0
            pg.withSeededApi(42L, bookCsv) { _, http ->
                assertSoftly {
                    seededTaxpayers().forEach { tp ->
                        http.get("/v1/holdings/$tp/acb-vs-book").bodyAsText().asJson().holdings().forEach { h ->
                            val label = "$tp ${h.text("securityId")}"
                            val book = h.getValue("bookValueCents").jsonPrimitive.longOrNull
                            val acb = h.getValue("acbCents").jsonPrimitive.long
                            val difference = h.getValue("differenceCents").jsonPrimitive.longOrNull
                            if (book != null) {
                                compared++
                                withClue("$label: difference = ACB - book value") { difference shouldBe acb - book }
                                withClue("$label: reasons sum to the difference") {
                                    h.reasons().sumOf { it.getValue("amountMinor").jsonPrimitive.long } shouldBe
                                        difference
                                }
                            }
                            h.reasons().forEach { r ->
                                withHeldClue(label, r.text("ruleId")) {
                                    withReasons++
                                    r.text("text").orEmpty().isNotBlank() shouldBe true
                                    val ids = r.entryIdsOf()
                                    // C29 (owner-inputs.md): NO-LEDGER-HISTORY cites no entry by design (the ledger
                                    // has none for the holding; see L11BookValueSpec). Other reasons cite at least one.
                                    if (r.text("ruleId") == "NO-LEDGER-HISTORY") {
                                        ids.size shouldBe 0
                                    } else {
                                        ids.size shouldBeGreaterThan 0
                                    }
                                    ids.forEach { id ->
                                        val (status, body) = http.getEntry(id.toString())
                                        withClue("entry $id") {
                                            status shouldBe HttpStatusCode.OK
                                            body.asJson().entryId() shouldBe id
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            compared shouldBeGreaterThan 0
            withReasons shouldBeGreaterThan 0
        }
})

private inline fun withHeldClue(
    label: String,
    rule: String?,
    block: () -> Unit,
) = withClue("$label reason $rule", block)
