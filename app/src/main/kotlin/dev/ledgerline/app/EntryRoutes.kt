package dev.ledgerline.app

import dev.ledgerline.ledger.EntryDetail
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * L-30 `GET /v1/entries/{entryId}`: one ledger entry with its lines, state and activity. Read only. An id that is not
 * a positive `Long` in plain ASCII digits is `ENTRY_NOT_FOUND` without a database call (OWNER-INPUT: 404, not 400).
 */
internal fun Route.entryRoute(service: IngestionService) {
    get("/v1/entries/{entryId}") {
        val id = parseEntryId(requireNotNull(call.parameters["entryId"]))
        val detail = id?.let { service.entry(it) }
        if (detail == null) {
            call.respondJson(HttpStatusCode.NotFound, buildJsonObject { put("code", "ENTRY_NOT_FOUND") })
        } else {
            call.respondJson(HttpStatusCode.OK, entryJson(detail))
        }
    }
}

private fun parseEntryId(raw: String): Long? {
    if (raw.isEmpty() || raw.length > MAX_ID_DIGITS || !raw.all { it in '0'..'9' }) return null
    return raw.toLongOrNull()?.takeIf { it > 0L }
}

private const val MAX_ID_DIGITS = 19

private fun entryJson(d: EntryDetail): JsonObject =
    buildJsonObject {
        put("entryId", d.entry.sequence)
        put("idempotencyKey", d.entry.idempotencyKey)
        put("effectiveDate", d.entry.effectiveDate.toString())
        put("sourceSeq", d.entry.sourceSeq)
        put("state", d.status.state.name)
        put("reversesEntryId", d.entry.reversesSequence)
        put("reversedByEntryId", d.status.reversalSequence)
        val record = d.activity
        if (record == null) {
            put("activity", JsonNull)
        } else {
            put(
                "activity",
                buildJsonObject {
                    put("activityId", record.activityId)
                    put("activityType", record.activity.activityType.name)
                    put("taxpayerId", record.activity.taxpayerId)
                    put("accountId", record.activity.accountId)
                    put("settlementDate", record.activity.settlementDate?.toString())
                    put("securityId", record.activity.securityId)
                },
            )
        }
        put(
            "lines",
            buildJsonArray {
                d.entry.lines.forEachIndexed { i, l ->
                    add(
                        buildJsonObject {
                            put("lineNo", i + 1)
                            put("account", l.account)
                            put("unit", l.unit)
                            put("side", l.side.name)
                            put("amount", l.amount)
                        },
                    )
                }
            },
        )
    }
