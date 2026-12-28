package dev.ledgerline.spec

import dev.ledgerline.app.IngestionService
import dev.ledgerline.app.ingestionModule
import dev.ledgerline.ledger.LedgerRepository
import dev.ledgerline.testsupport.FakeLedgerJdbc
import dev.ledgerline.testsupport.Integration
import dev.ledgerline.testsupport.L02Json
import dev.ledgerline.testsupport.PostgresLedger
import dev.ledgerline.testsupport.asJson
import dev.ledgerline.testsupport.entryId
import dev.ledgerline.testsupport.entryIdsOf
import dev.ledgerline.testsupport.entryLines
import dev.ledgerline.testsupport.getEntry
import dev.ledgerline.testsupport.holdings
import dev.ledgerline.testsupport.idOrNull
import dev.ledgerline.testsupport.objects
import dev.ledgerline.testsupport.postJson
import dev.ledgerline.testsupport.readOnlyCounts
import dev.ledgerline.testsupport.reasons
import dev.ledgerline.testsupport.seededTaxpayers
import dev.ledgerline.testsupport.storedLines
import dev.ledgerline.testsupport.text
import dev.ledgerline.testsupport.withEntryApi
import dev.ledgerline.testsupport.withSeededApi
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/**
 * L-30 acceptance tests (docs/stories/L-30-entry-detail-route.md, Draft, owner has not approved the response shape).
 * One test per criterion, named "L-30 ACn: ...". The route does not exist yet, so every test here fails today, and only
 * for that reason (Ktor answers 404 with an empty body where the route should answer 200 or `ENTRY_NOT_FOUND`).
 *
 * API CONTRACT Dev must satisfy: see the header of `testsupport/L30Api.kt` (route, JSON field names, 404 body, the
 * module that serves it). Nothing new is referenced from Kotlin, so this file compiles before the route exists.
 *
 * Inputs are existing fixtures only: the L-03 AC1 buy (`L02Json.a1`, key `TP-0001-2025-0002`) and seed 42. Entry ids
 * are read from the POST response, never hard-coded. No tax value appears; every figure is the story's own arithmetic
 * (301250 + 495 = 301745; 100 shares = 100000000 units at the 10^-6 scale).
 *
 * Docker: AC1 to AC5, AC7 and AC8 need Postgres and are tagged Integration (run with -PincludeIntegration). AC6 (and its
 * attack companion) run with a JDBC double, so they run in every build and prove that no database call is made.
 *
 * OWNER-INPUT in the story, not asserted here beyond the story's own text: 404 versus 400 for a malformed id (AC6).
 */
class L30EntryRouteSpec : FunSpec({

    val pg = PostgresLedger()
    afterSpec { pg.close() }

    val key = L02Json.a1.getValue("idempotencyKey")
    val reversalKey = "$key-REV"

    test("L-30 AC1: a posted buy is returned with its header and activity")
        .config(tags = setOf(Integration)) {
            pg.withEntryApi { _, http ->
                val posted = http.postJson(L02Json.body()).also { it.first shouldBe HttpStatusCode.Created }.second
                val id = posted.entryId()
                val response = http.get("/v1/entries/$id")
                response.status shouldBe HttpStatusCode.OK
                response.contentType()?.match(ContentType.Application.Json) shouldBe true
                val body = response.bodyAsText().asJson()
                assertSoftly {
                    body.entryId() shouldBe id
                    body.text("idempotencyKey") shouldBe "TP-0001-2025-0002"
                    body.text("effectiveDate") shouldBe "2025-01-07"
                    body.text("state") shouldBe "POSTED"
                    body.idOrNull("reversesEntryId") shouldBe null
                    body.idOrNull("reversedByEntryId") shouldBe null
                    val activity = body.getValue("activity").jsonObject
                    activity.text("activityType") shouldBe "BUY"
                    activity.text("taxpayerId") shouldBe "TP-0001"
                    activity.text("accountId") shouldBe "TP-0001-NR1"
                    activity.text("settlementDate") shouldBe "2025-01-08"
                    activity.text("securityId") shouldBe "SYN-AAA"
                    activity.text("activityId") shouldBe posted.text("activityId")
                }
            }
        }

    test("L-30 AC2: the lines are the stored lines, in lineNo order, and balance per unit")
        .config(tags = setOf(Integration)) {
            pg.withEntryApi { e, http ->
                val id = http.postJson(L02Json.body()).second.entryId()
                val body = http.getEntry(id.toString()).also { it.first shouldBe HttpStatusCode.OK }.second.asJson()
                val lines = body.entryLines()
                assertSoftly {
                    lines shouldBe e.db.storedLines(id)
                    lines.map { it.lineNo } shouldBe lines.map { it.lineNo }.sorted().distinct()

                    fun sum(
                        unit: String,
                        side: String,
                    ) = lines.filter { it.unit == unit && it.side == side }.sumOf { it.amount }
                    sum("CAD", "DEBIT") shouldBe 301_745L
                    sum("CAD", "CREDIT") shouldBe 301_745L
                    sum("SEC:SYN-AAA", "DEBIT") shouldBe 100_000_000L
                    sum("SEC:SYN-AAA", "CREDIT") shouldBe 100_000_000L
                    // The buyer's own account: one CAD credit and one share debit (L-03 AC1). The system-account lines
                    // follow Posting.linesFor and are compared as a set against the stored rows above, not here.
                    lines.filter { it.account == "TP-0001-NR1" }.map { Triple(it.unit, it.side, it.amount) }
                        .shouldContainExactlyInAnyOrder(
                            Triple("CAD", "CREDIT", 301_745L),
                            Triple("SEC:SYN-AAA", "DEBIT", 100_000_000L),
                        )
                    lines.forEach { it.amount shouldBeGreaterThan 0L }
                }
            }
        }

    test("L-30 AC3: a reversed entry shows its reversal and its lines are unchanged")
        .config(tags = setOf(Integration)) {
            pg.withEntryApi { e, http ->
                val id = http.postJson(L02Json.body()).second.entryId()
                val before = http.getEntry(id.toString()).second.asJson()
                val reversal = e.repo.reverse(id, reversalKey, "test")
                val after = http.getEntry(id.toString()).also { it.first shouldBe HttpStatusCode.OK }.second.asJson()
                assertSoftly {
                    after.entryId() shouldBe id
                    after.text("state") shouldBe "REVERSED"
                    after.idOrNull("reversedByEntryId") shouldBe reversal.sequence
                    after.idOrNull("reversesEntryId") shouldBe null
                    // Invariant 3: the original is never updated.
                    after.entryLines() shouldBe before.entryLines()
                    after.text("idempotencyKey") shouldBe before.text("idempotencyKey")
                    after.text("effectiveDate") shouldBe before.text("effectiveDate")
                }
            }
        }

    test("L-30 AC4: a reversal entry points to its original and mirrors it with opposite sides")
        .config(tags = setOf(Integration)) {
            pg.withEntryApi { e, http ->
                val id = http.postJson(L02Json.body()).second.entryId()
                val original = http.getEntry(id.toString()).second.asJson()
                val reversalId = e.repo.reverse(id, reversalKey, "test").sequence
                val reversal =
                    http.getEntry(
                        reversalId.toString(),
                    ).also { it.first shouldBe HttpStatusCode.OK }.second.asJson()
                assertSoftly {
                    reversal.entryId() shouldBe reversalId
                    reversal.idOrNull("reversesEntryId") shouldBe id
                    reversal.text("idempotencyKey") shouldBe "TP-0001-2025-0002-REV"
                    // Owner decision C17: the reversal carries the original's effective date and source sequence.
                    reversal.text("effectiveDate") shouldBe "2025-01-07"
                    reversal.idOrNull("sourceSeq") shouldBe original.idOrNull("sourceSeq")
                    reversal.text("state") shouldBe "POSTED"
                    reversal.getValue("activity").toString() shouldBe "null"

                    // Invariant 4: same account, unit and amount as the matching original line, opposite side.
                    fun flip(side: String) = if (side == "DEBIT") "CREDIT" else "DEBIT"
                    val mirrored = original.entryLines().map { listOf(it.account, it.unit, flip(it.side), it.amount) }
                    reversal.entryLines().map { listOf(it.account, it.unit, it.side, it.amount) }
                        .shouldContainExactlyInAnyOrder(mirrored)
                }
            }
        }

    test("L-30 AC5: an unknown id is a 404 ENTRY_NOT_FOUND and nothing is written")
        .config(tags = setOf(Integration)) {
            pg.withEntryApi { e, http ->
                // Empty ledger: the next id is 1.
                val emptySnapshot = e.db.snapshot()
                val empty = http.getEntry("1")
                empty.first shouldBe HttpStatusCode.NotFound
                empty.second.asJson() shouldBe """{"code":"ENTRY_NOT_FOUND"}""".asJson()
                e.db.snapshot() shouldBe emptySnapshot
                // One entry (and its reversal) in the ledger: highest id + 1 is unknown.
                val id = http.postJson(L02Json.body()).second.entryId()
                val reversalId = e.repo.reverse(id, reversalKey, "test").sequence
                val snapshot = e.db.snapshot()
                val missing = http.getEntry((maxOf(id, reversalId) + 1).toString())
                missing.first shouldBe HttpStatusCode.NotFound
                missing.second.asJson() shouldBe """{"code":"ENTRY_NOT_FOUND"}""".asJson()
                e.db.snapshot() shouldBe snapshot
            }
        }

    // AC6 runs with a JDBC double: no Docker, and "no database call" is observable as zero statements and zero events.
    fun withDoubleApi(block: suspend io.ktor.server.testing.ApplicationTestBuilder.(FakeLedgerJdbc) -> Unit) {
        val jdbc = FakeLedgerJdbc()
        testApplication {
            application { ingestionModule(IngestionService(LedgerRepository(jdbc.dataSource()))) }
            block(jdbc)
        }
        FakeLedgerJdbc.assertNoLeaksAndReset()
    }

    test("L-30 AC6: a malformed id (abc, 0, -1, Long.MAX_VALUE + 1) is 404 ENTRY_NOT_FOUND without a database call") {
        withDoubleApi { jdbc ->
            val malformed = listOf("abc", "0", "-1", "9223372036854775808")
            assertSoftly {
                malformed.forEach { id ->
                    withClue("GET /v1/entries/$id") {
                        val (status, body) = client.get("/v1/entries/$id").let { it.status to it.bodyAsText() }
                        status shouldBe HttpStatusCode.NotFound
                        body.asJson() shouldBe """{"code":"ENTRY_NOT_FOUND"}""".asJson()
                    }
                }
                jdbc.sent.size shouldBe 0
                jdbc.events.size shouldBe 0
            }
        }
    }

    test(
        "L-30 AC6 attack: lookalike ids (+1, space, Arabic-Indic digit, 1.0, 1e0, 0x1) are 404; no database call",
    ) {
        withDoubleApi { jdbc ->
            val lookalikes =
                mapOf(
                    "plus sign" to "+1", "trailing space" to "1%20", "leading space" to "%201",
                    "Arabic-Indic one" to "%D9%A1", "fullwidth one" to "%EF%BC%91", "decimal" to "1.0",
                    "exponent" to "1e0", "hex" to "0x1", "twenty digits" to "99999999999999999999",
                )
            assertSoftly {
                lookalikes.forEach { (name, id) ->
                    withClue("$name: GET /v1/entries/$id") {
                        val (status, body) = client.get("/v1/entries/$id").let { it.status to it.bodyAsText() }
                        status shouldBe HttpStatusCode.NotFound
                        body.asJson() shouldBe """{"code":"ENTRY_NOT_FOUND"}""".asJson()
                    }
                }
                jdbc.sent.size shouldBe 0
            }
        }
    }

    test("L-30 AC7: every entry id a holding explanation cites can be opened (seed 42, TP-0001 to TP-0005)")
        .config(tags = setOf(Integration)) {
            pg.withSeededApi(42L) { _, http ->
                val cited = linkedSetOf<Long>()
                seededTaxpayers().forEach { tp ->
                    val view = http.get("/v1/holdings/$tp/acb-vs-book").bodyAsText().asJson()
                    view.holdings().forEach { holding ->
                        holding.reasons().forEach { cited += it.entryIdsOf() }
                        val security = holding.text("securityId")!!
                        val explain = http.get("/v1/holdings/$tp/$security/explain")
                        explain.status shouldBe HttpStatusCode.OK
                        val doc = explain.bodyAsText().asJson()
                        doc.getValue(
                            "steps",
                        ).jsonArray.objects().forEach { cited += it.getValue("entryId").jsonPrimitive.long }
                        doc.reasons().forEach { cited += it.entryIdsOf() }
                    }
                }
                cited.size shouldBeGreaterThan 0
                assertSoftly {
                    cited.forEach { id ->
                        withClue("cited entry id $id") {
                            val (status, body) = http.getEntry(id.toString())
                            status shouldBe HttpStatusCode.OK
                            body.asJson().entryId() shouldBe id
                        }
                    }
                }
            }
        }

    test("L-30 AC8: the route only reads: byte-identical answers, unchanged counts, works as ledgerline_app")
        .config(tags = setOf(Integration)) {
            pg.withEntryApi { e, http ->
                val id = http.postJson(L02Json.body()).second.entryId()
                e.db.query(e.db.app, "SELECT current_user")[0][0] shouldBe PostgresLedger.APP_ROLE
                val counts = e.db.readOnlyCounts()
                val snapshot = e.db.snapshot()
                val first = http.getEntry(id.toString())
                val second = http.getEntry(id.toString())
                first.first shouldBe HttpStatusCode.OK
                first shouldBe second
                e.db.readOnlyCounts() shouldBe counts
                e.db.snapshot() shouldBe snapshot
                counts.getValue("entry") shouldBe 1L
            }
        }
})
