package dev.ledgerline.testsupport

import dev.ledgerline.app.IngestionService
import dev.ledgerline.app.SeedLoader
import dev.ledgerline.app.acbVsBookFromActivities
import dev.ledgerline.app.explainFromActivities
import dev.ledgerline.app.ingestionModule
import dev.ledgerline.calc.ActivityStore
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/**
 * L-30 entry detail route (docs/stories/L-30-entry-detail-route.md) and the L-11 AC3 / AC6 checks that open entries.
 *
 * API CONTRACT Dev must satisfy (QE reading of the story's "Proposed response"; the field names are the story's, the
 * owner approves the shape; if the owner changes a name, only this file and `L30EntryRouteSpec` change):
 *
 * - `GET /v1/entries/{entryId}` is served by the module the tests already mount: `Application.ingestionModule(
 *   IngestionService)` (also mounted by `Main.kt`). The tests never call a new Kotlin function, so they compile before
 *   the route exists. If Dev wants a different module signature, QE changes [withEntryApi] only.
 * - 200, `Content-Type: application/json`, one JSON object:
 *   `entryId` (number, the ledger.entry.entry_id), `idempotencyKey` (string), `effectiveDate` (ISO date string),
 *   `sourceSeq` (number), `state` (`"POSTED"` or `"REVERSED"`), `reversesEntryId` (number or null),
 *   `reversedByEntryId` (number or null), `activity` (object or null) with `activityId`, `activityType`, `taxpayerId`,
 *   `accountId`, `settlementDate` (ISO string or null), `securityId` (string or null), and `lines`: an array of
 *   `{lineNo (number), account, unit, side ("DEBIT" or "CREDIT"), amount (number: integer in the unit's own scale)}`,
 *   in ascending `lineNo`, one element per `ledger.line` row of that entry.
 * - 404 with exactly the body `{"code":"ENTRY_NOT_FOUND"}` (JSON) for an id that is unknown, not a positive `Long`
 *   (`abc`, `0`, `-1`, `9223372036854775808`) or not in plain ASCII digits (`+1`, ` 1`, Arabic-Indic `١`). A malformed
 *   id never reaches the database (zero JDBC calls).
 * - Read only: the handler issues SELECTs only and works with the `ledgerline_app` login.
 */
private object L30Contract

/** Runs [block] against the HTTP routes of a fresh ledger: the L-02 harness, which mounts `ingestionModule`. */
suspend fun PostgresLedger.withEntryApi(block: suspend ApplicationTestBuilder.(L02Env, HttpClient) -> Unit) =
    withL02Api(block)

/** The status and the raw body of `GET /v1/entries/{id}` (the id is sent as given, already URL-safe). */
suspend fun HttpClient.getEntry(id: String): Pair<HttpStatusCode, String> =
    get("/v1/entries/$id").let { it.status to it.bodyAsText() }

fun String.asJson(): JsonObject = Json.parseToJsonElement(this).jsonObject

/** One line of the response as a comparable tuple. */
data class EntryLineView(
    val lineNo: Long,
    val account: String,
    val unit: String,
    val side: String,
    val amount: Long,
)

fun JsonObject.entryId(): Long = getValue("entryId").jsonPrimitive.long

fun JsonObject.entryLines(): List<EntryLineView> =
    getValue("lines").jsonArray.map {
        val o = it.jsonObject
        EntryLineView(
            o.getValue("lineNo").jsonPrimitive.long,
            o.getValue("account").jsonPrimitive.content,
            o.getValue("unit").jsonPrimitive.content,
            o.getValue("side").jsonPrimitive.content,
            o.getValue("amount").jsonPrimitive.long,
        )
    }

/** A JSON value that must be a string; null for JSON null. */
fun JsonElement?.textOrNull(): String? = if (this == null || this is JsonNull) null else jsonPrimitive.content

fun JsonObject.text(name: String): String? = this[name].textOrNull()

fun JsonObject.idOrNull(name: String): Long? =
    this[name].let {
        if (it == null || it is JsonNull) null else it.jsonPrimitive.long
    }

/** The `ledger.line` rows of an entry as the owner reads them, ordered by `line_no`: the oracle for AC2. */
fun LedgerDb.storedLines(entryId: Long): List<EntryLineView> =
    query(
        owner,
        "SELECT line_no, account, unit, side, amount FROM ledger.line WHERE entry_id = $entryId ORDER BY line_no",
    )
        .map { EntryLineView(it[0]!!.toLong(), it[1]!!, it[2]!!, it[3]!!, it[4]!!.toLong()) }

/** The four tables AC8 counts. */
fun LedgerDb.readOnlyCounts(): Map<String, Long> =
    listOf("entry", "line", "activity", "outbox").associateWith {
        query(owner, "SELECT count(*) FROM ledger.$it")[0][0]!!.toLong()
    }

/**
 * Runs [block] against a ledger loaded with the generator's year for [seed] (5 taxpayers, 2025), with the ledger
 * entry route, `/acb-vs-book` (book values from [bookCsv]) and `/explain` mounted over the same database.
 */
suspend fun PostgresLedger.withSeededApi(
    seed: Long,
    bookCsv: String = "security_id,book_value\n",
    block: suspend ApplicationTestBuilder.(LedgerDb, HttpClient) -> Unit,
) {
    val db = freshDatabase()
    SeedLoader.load(db.app, seed)
    val store = ActivityStore(db.app)
    testApplication {
        application {
            ingestionModule(IngestionService(dev.ledgerline.ledger.LedgerRepository(db.app)))
            acbVsBookFromActivities(store::effectiveActivities, bookCsv, AppFx.cache())
            explainFromActivities(store::effectiveActivities, bookCsv, AppFx.cache())
        }
        block(db, client)
    }
}

/** Taxpayer ids the seed makes: `TP-0001` to `TP-0005` (SeedSupport.TAXPAYERS). */
fun seededTaxpayers(): List<String> = (1..SeedSupport.TAXPAYERS).map { "TP-%04d".format(it) }

fun JsonObject.holdings(): List<JsonObject> = getValue("holdings").jsonArray.map { it.jsonObject }

fun JsonObject.reasons(): List<JsonObject> = getValue("reasons").jsonArray.map { it.jsonObject }

fun JsonObject.entryIdsOf(): List<Long> = getValue("entryIds").jsonArray.map { it.jsonPrimitive.long }

fun JsonArray.objects(): List<JsonObject> = map { it.jsonObject }
