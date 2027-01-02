package dev.ledgerline.spec

import dev.ledgerline.app.acbVsBookFromActivities
import dev.ledgerline.app.explainFromActivities
import dev.ledgerline.calc.PostedActivity
import dev.ledgerline.ingest.CanonicalCsv
import dev.ledgerline.testsupport.AppFx
import dev.ledgerline.testsupport.L06Activities
import dev.ledgerline.testsupport.SourceText
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * B-048 (docs/bugs/B-048-holdings-table-reasons-differ-from-explain-for-syn-demo.md), found on screen in the demo. The
 * Holdings table shows the reasons of `GET /v1/holdings/{tp}/acb-vs-book`; the row badge and the timeline come from
 * `GET /v1/holdings/{tp}/{security}/explain`. For the seeded demo holding the two disagree.
 *
 * Source of every input: the files the demo itself ships, read as they are (no copy in `tests/`):
 * `docs/demo/sample-trades.csv` (TP-0098 rows, SYN-DEMO is USD) and `demo/book-values.csv` (SYN-DEMO 8420.00), with the
 * production FX cache, exactly as `Main.kt` wires both routes. No tax figure is stated here. The only amounts asserted
 * are the demo's own headline from `docs/status.md` and `docs/api.md` ("book $8,420.00, +$726.80, three adjustments"),
 * i.e. 842000 cents book value and +72680 cents difference, and equality between the two routes. Rule ids of the three
 * adjustments are the ones named in `docs/stories/L-27-combined-adjustments.md` AC3.
 *
 * Contract under test (the fix is Dev's, in production code): for a holding with a book value, the `reasons` that
 * `acb-vs-book` lists are the reasons `/explain` lists (same `ruleId`, same `amountMinor`, same order), so they sum to
 * `differenceCents`, and a holding `/explain` calls EXPLAINED never carries a non-zero `UNEXPLAINED` reason there.
 */
class B048SynDemoHoldingsMatchExplainSpec : FunSpec({
    val taxpayer = "TP-0098"
    val security = "SYN-DEMO"

    /** The demo file's TP-0098 rows as posted activities; entry id = physical CSV line, so ids are stable. */
    fun demoRows(): List<PostedActivity> {
        val parsed = CanonicalCsv.parse(SourceText.read("docs/demo/sample-trades.csv"))
        // The demo file carries one deliberately invalid row (the preview demo); confirm posts only the good rows.
        check(parsed.fileErrors.isEmpty()) { "demo CSV must be readable: ${parsed.fileErrors}" }
        return parsed.activityLines.zip(parsed.activities)
            .filter { (_, a) -> a.taxpayerId == taxpayer }
            .map { (line, a) -> L06Activities.posted(a, line.toLong()) }
    }

    class Reasons(val ids: List<String>, val amounts: List<Long>)

    class Answer(
        val holdings: Map<String, JsonObject>,
        val explain: Map<String, JsonObject>,
    )

    fun JsonObject.long(name: String): Long = getValue(name).jsonPrimitive.content.toLong()

    fun JsonObject.reasons(): Reasons {
        val list = getValue("reasons").jsonArray.map { it.jsonObject }
        return Reasons(list.map { it.getValue("ruleId").jsonPrimitive.content }, list.map { it.long("amountMinor") })
    }

    /** Both routes wired as Main wires them (same activity source, book value file and FX cache). */
    suspend fun ask(): Answer {
        val rows = demoRows()
        val csv = SourceText.read("demo/book-values.csv")
        val fx = AppFx.cache()
        var answer: Answer? = null
        testApplication {
            application {
                acbVsBookFromActivities({ tp -> rows.filter { it.activity.taxpayerId == tp } }, csv, fx)
                explainFromActivities({ tp -> rows.filter { it.activity.taxpayerId == tp } }, csv, fx)
            }
            val table = client.get("/v1/holdings/$taxpayer/acb-vs-book")
            table.status shouldBe HttpStatusCode.OK
            val holdings =
                Json.parseToJsonElement(table.bodyAsText()).jsonObject.getValue("holdings").jsonArray
                    .map { it.jsonObject }.associateBy { it.getValue("securityId").jsonPrimitive.content }
            val explained = linkedMapOf<String, JsonObject>()
            holdings.keys.forEach { id ->
                val res = client.get("/v1/holdings/$taxpayer/$id/explain")
                if (res.status == HttpStatusCode.OK) {
                    explained[id] = Json.parseToJsonElement(res.bodyAsText()).jsonObject
                }
            }
            answer = Answer(holdings, explained)
        }
        return requireNotNull(answer)
    }

    test("B-048: the SYN-DEMO row of acb-vs-book lists the same reasons (ruleIds and amountMinor) as /explain") {
        val a = ask()
        val row = a.holdings.getValue(security)
        val ex = a.explain.getValue(security)
        // Guard: /explain still shows the three adjustments of L-27 AC3 (fails loudly if the demo input itself moved).
        withClue("/explain reasons for the demo holding") {
            ex.reasons().ids.sorted() shouldBe listOf("COMMISSION-NOT-IN-BOOK", "FX-HISTORICAL", "SL-ADDBACK-TARGET")
        }
        assertSoftly {
            row.reasons().ids shouldBe ex.reasons().ids
            row.reasons().amounts shouldBe ex.reasons().amounts
        }
    }

    test("B-048: the SYN-DEMO reasons sum to the difference, which is +72680 cents against the 842000 book value") {
        val a = ask()
        val row = a.holdings.getValue(security)
        assertSoftly {
            row.long("bookValueCents") shouldBe 842_000L
            row.long("differenceCents") shouldBe 72_680L
            (row.long("acbCents") - row.long("bookValueCents")) shouldBe 72_680L
            row.reasons().amounts.sum() shouldBe 72_680L
            // The two routes agree on the headline, too.
            a.explain.getValue(security).long("differenceCents") shouldBe 72_680L
        }
    }

    test("B-048: a row is Explained only if its acb-vs-book reasons list no non-zero UNEXPLAINED amount") {
        val a = ask()
        a.explain.keys.shouldNotBeEmpty()
        a.explain.forEach { (id, ex) ->
            val row = a.holdings.getValue(id)
            val listed = row.reasons()
            val unexplainedListed =
                listed.ids.zip(listed.amounts).any { (rule, amount) -> rule == "UNEXPLAINED" && amount != 0L }
            withClue("$id: explain status=${ex.getValue("status").jsonPrimitive.content}, row reasons=${listed.ids}") {
                if (ex.getValue("status").jsonPrimitive.content == "EXPLAINED") {
                    unexplainedListed shouldBe false
                    ex.getValue("fullyExplained").jsonPrimitive.content shouldBe "true"
                }
                if (unexplainedListed) {
                    ex.getValue("status").jsonPrimitive.content shouldBe "DISCREPANCY"
                }
            }
        }
        // The seeded demo holding must be one of those checked, and it is Explained.
        a.explain.getValue(security).getValue("status").jsonPrimitive.content shouldBe "EXPLAINED"
    }
})
