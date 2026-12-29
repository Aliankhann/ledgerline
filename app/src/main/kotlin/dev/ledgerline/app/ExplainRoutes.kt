package dev.ledgerline.app

import dev.ledgerline.calc.BookValueCsv
import dev.ledgerline.calc.ExplainStep
import dev.ledgerline.calc.Explanation
import dev.ledgerline.calc.HoldingExplanation
import dev.ledgerline.calc.IdenticalRows
import dev.ledgerline.calc.PoolKey
import dev.ledgerline.calc.PostedActivity
import dev.ledgerline.calc.fx.FxRateCache
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** `GET /v1/holdings/{taxpayer}/{security}/explain` (L-17). Amounts are cents; the explanation is built in `calc`. */
fun Application.explainFromActivities(
    activities: (taxpayer: String) -> List<PostedActivity>,
    bookValueCsv: String,
    fx: FxRateCache? = null,
) {
    routing {
        // Always 200: one SELECT-only read lists every security of the taxpayer that has identical rows (may be empty).
        get("/v1/taxpayers/{taxpayer}/identical-rows") {
            val taxpayer = call.parameters["taxpayer"].orEmpty()
            val all = activities(taxpayer)
            val items =
                all.mapNotNull { it.activity.securityId }.distinct().sorted().mapNotNull { security ->
                    IdenticalRows.explain(all, PoolKey(taxpayer, security), fx)?.let { security to it }
                }
            val body =
                buildJsonObject {
                    put(
                        "items",
                        buildJsonArray {
                            items.forEach { (security, r) ->
                                add(
                                    buildJsonObject {
                                        put("securityId", security)
                                        put("identicalRows", identicalJson(r))
                                    },
                                )
                            }
                        },
                    )
                }
            call.respondText(body.toString(), ContentType.Application.Json)
        }
        get("/v1/holdings/{taxpayer}/{security}/explain") {
            val taxpayer = call.parameters["taxpayer"].orEmpty()
            val security = call.parameters["security"].orEmpty()
            val key = PoolKey(taxpayer, security)
            val book =
                runCatching { BookValueCsv.parse(taxpayer, bookValueCsv)[key] }
                    .getOrElse {
                        val msg = "Bad book value file: ${it.message}"
                        return@get call.respondText(msg, ContentType.Text.Plain, HttpStatusCode.BadRequest)
                    }
            val explanation = HoldingExplanation.explain(activities(taxpayer), book, key, fx)
            if (explanation == null) {
                call.respondText(
                    "No holding $security for taxpayer $taxpayer",
                    ContentType.Text.Plain,
                    HttpStatusCode.NotFound,
                )
            } else {
                val identical = IdenticalRows.explain(activities(taxpayer), key, fx)
                call.respondText(explanationJson(explanation, identical).toString(), ContentType.Application.Json)
            }
        }
    }
}

private fun explanationJson(
    e: Explanation,
    identical: IdenticalRows.Result?,
): JsonElement =
    buildJsonObject {
        put("taxpayerId", e.key.taxpayerId)
        put("securityId", e.key.securityId)
        put("currency", "CAD")
        put("bookValueCents", e.bookValueCents.json())
        put("acbCents", e.acbCents)
        put("differenceCents", e.differenceCents.json())
        put("status", e.status.name)
        put("fullyExplained", e.fullyExplained)
        put("adjustmentCount", e.adjustmentCount)
        put("unexplainedCents", e.unexplainedCents)
        put("identicalRows", identical?.let { identicalJson(it) } ?: JsonNull)
        put("steps", buildJsonArray { e.steps.forEach { add(stepJson(it)) } })
        put(
            "reasons",
            buildJsonArray {
                e.reasons.forEach { r ->
                    add(
                        buildJsonObject {
                            put("ruleId", r.ruleId)
                            put("text", r.text)
                            put("entryIds", r.entryIds.jsonIds())
                            put("amountMinor", r.amountMinor)
                        },
                    )
                }
            },
        )
    }

private fun stepJson(s: ExplainStep): JsonElement =
    buildJsonObject {
        put("entryId", s.entryId)
        put("activityId", s.activityId)
        put("idempotencyKey", s.idempotencyKey)
        put("taxDate", s.taxDate.toString())
        put("type", s.type.name)
        put("ruleIds", buildJsonArray { s.ruleIds.forEach { add(JsonPrimitive(it)) } })
        put("sharesDeltaUnits", s.sharesDeltaUnits)
        put("costDeltaCents", s.costDeltaCents)
        put("runningSharesUnits", s.runningSharesUnits)
        put("runningAcbCents", s.runningAcbCents)
        put(
            "fx",
            s.fx?.let {
                buildJsonObject {
                    put("currency", it.currency.name)
                    put("originalMinor", it.originalMinor)
                    put("rateScaled", it.rateScaled)
                    put("rateDate", it.rateDate.toString())
                    put("cadCents", it.cadCents)
                }
            } ?: JsonNull,
        )
        val sl = s.superficialLoss
        put(
            "superficialLoss",
            if (sl == null) {
                JsonNull
            } else {
                buildJsonObject {
                    put("saleEntryId", sl.saleEntryId)
                    put("targetEntryIds", sl.targetEntryIds.jsonIds())
                    put("lossCents", sl.lossCents)
                    put("deniedCents", sl.deniedCents)
                    put("addBackCents", sl.addBackCents)
                }
            },
        )
    }

private fun Long?.json(): JsonElement = JsonPrimitive(this)

private fun List<Long>.jsonIds(): JsonElement = buildJsonArray { forEach { add(JsonPrimitive(it)) } }

private fun identicalJson(r: IdenticalRows.Result): JsonElement =
    buildJsonObject {
        put(
            "groups",
            buildJsonArray {
                r.groups.forEach { g ->
                    add(
                        buildJsonObject {
                            put("lines", g.lines.jsonIds())
                            put("entryIds", g.entryIds.jsonIds())
                            put("count", g.count)
                            put("tradeCurrency", g.tradeCurrency.name)
                            put("extraCostMinor", g.extraCostMinor)
                        },
                    )
                }
            },
        )
        put("used", outcomeJson(r.used))
        put("alternative", outcomeJson(r.alternative))
    }

private fun outcomeJson(o: IdenticalRows.Outcome): JsonElement =
    buildJsonObject {
        put("sharesUnits", o.sharesUnits)
        put("costMinor", o.costMinor)
        put("costCadCents", o.costCadCents)
        put("acbCents", o.acbCents)
    }
