package dev.ledgerline.testsupport

import dev.ledgerline.app.explainFromActivities
import dev.ledgerline.calc.PostedActivity
import dev.ledgerline.calc.fx.FxRateCache
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Identical-rows display (docs/ui-identical-rows.md sections 1 to 3; L-29 AC15, AC16, AC19). Helpers only.
 *
 * CONTRACT the tests hold Dev to (field names are the spec's proposals; the spec is a Draft):
 * - `GET /v1/holdings/{taxpayer}/{security}/explain` 200 body gains `identicalRows`: absent or JSON null when the holding
 *   has no identical group (both count as "no block"), else
 *   `{groups:[{lines, entryIds, count, tradeCurrency, extraCostMinor}], used:{...}, alternative:{...}}` where each
 *   outcome is `{sharesUnits, costMinor, costCadCents, acbCents}`, all JSON integers.
 * - `used.sharesUnits` and `used.acbCents` are the pool the route already reports (top-level `acbCents`).
 *   `alternative` is the same replay with the second and later rows of every group dropped.
 * - Groups are ordered by first occurrence; `entryIds` ascend by occurrence index (`...:1`, `...:2`).
 * - `lines` must be an array of numbers. Their values are NOT asserted here: the ledger does not store physical line
 *   numbers (spec open point 2), so Dev must say how they are derived. The e2e test needs only the tag
 *   "identical to line N".
 * - The preview warning gains an optional string `amountCurrency`: serialised as "USD" for the identical-rows warning,
 *   absent (or null) for every CAD warning. `amountMinor` stays a JSON number.
 * No CAD or ACB value is written in any test: NominalFx is a test device and the real figures come from the engine.
 */
object L29Identical {
    /** One outcome of the `identicalRows` block. */
    data class Outcome(val sharesUnits: Long, val costMinor: Long, val costCadCents: Long, val acbCents: Long)

    data class Group(
        val lines: List<Long>,
        val entryIds: List<Long>,
        val count: Long,
        val tradeCurrency: String,
        val extraCostMinor: Long,
    )

    /** GET the explain route for [security] of the demo taxpayer; [rows] are what the activity source returns. */
    suspend fun explainDemo(
        rows: List<PostedActivity>,
        security: String,
        fx: FxRateCache,
    ): Pair<HttpStatusCode, JsonObject> {
        var out: Pair<HttpStatusCode, JsonObject>? = null
        testApplication {
            application {
                explainFromActivities(
                    { t -> if (t == L29Demo.TP) rows else emptyList() },
                    L17.csvFor(security, null),
                    fx,
                )
            }
            val res = client.get("/v1/holdings/${L29Demo.TP}/$security/explain")
            out = res.status to Json.parseToJsonElement(res.bodyAsText()).jsonObject
        }
        return requireNotNull(out)
    }

    /** The `identicalRows` object, or null when it is absent or JSON null. */
    fun JsonObject.identicalRows(): JsonObject? = get("identicalRows")?.takeIf { it !is JsonNull }?.jsonObject

    private fun JsonObject.num(name: String): Long {
        val p = getValue(name) as? JsonPrimitive ?: error("$name is not a primitive")
        check(!p.isString) { "$name must be a JSON number, got the string ${p.content}" }
        return p.content.toLong()
    }

    fun JsonObject.outcome(name: String): Outcome =
        getValue(name).jsonObject.let {
            Outcome(it.num("sharesUnits"), it.num("costMinor"), it.num("costCadCents"), it.num("acbCents"))
        }

    fun JsonObject.groups(): List<Group> =
        getValue("groups").jsonArray.map { g ->
            val o = g.jsonObject
            Group(
                o.numbers("lines"),
                o.numbers("entryIds"),
                o.num("count"),
                o.getValue("tradeCurrency").jsonPrimitive.content,
                o.num("extraCostMinor"),
            )
        }

    private fun JsonObject.numbers(name: String): List<Long> {
        val a: JsonArray = getValue(name).jsonArray
        return a.map { e ->
            val p = e as? JsonPrimitive ?: error("$name holds a non-primitive")
            check(!p.isString) { "$name must hold JSON numbers" }
            p.content.toLong()
        }
    }

    fun JsonObject.topAcbCents(): Long = num("acbCents")

    /** The `amountCurrency` of a preview warning: null when absent or JSON null (meaning CAD). */
    fun JsonObject.amountCurrency(): String? = get("amountCurrency")?.takeIf { it !is JsonNull }?.jsonPrimitive?.content
}
