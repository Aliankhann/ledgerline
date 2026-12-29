package dev.ledgerline.spec

import dev.ledgerline.app.explainFromActivities
import dev.ledgerline.testsupport.L17
import dev.ledgerline.testsupport.L29Api
import dev.ledgerline.testsupport.L29Demo
import dev.ledgerline.testsupport.L29Identical.groups
import dev.ledgerline.testsupport.L29Identical.outcome
import dev.ledgerline.testsupport.NominalFx
import io.kotest.core.spec.style.FunSpec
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
 * `GET /v1/taxpayers/{taxpayer}/identical-rows` (docs/api.md; L-29 AC15, AC16). Docker-free: the route is mounted by
 * `explainFromActivities` over an in-memory activity source. The page calls it on load, so it must never be a 404.
 */
class L29IdenticalRowsListSpec : FunSpec({
    val rows = L29Api.posted(L29Api.parse(L29Demo.text))

    suspend fun list(taxpayer: String): Pair<HttpStatusCode, JsonObject> {
        var out: Pair<HttpStatusCode, JsonObject>? = null
        testApplication {
            application {
                explainFromActivities(
                    { t -> if (t == L29Demo.TP) rows else emptyList() },
                    L17.csvFor("NVDA", null),
                    NominalFx.cache(),
                )
            }
            val res = client.get("/v1/taxpayers/$taxpayer/identical-rows")
            out = res.status to Json.parseToJsonElement(res.bodyAsText()).jsonObject
        }
        return requireNotNull(out)
    }

    test("identical-rows list: a taxpayer with no activities answers 200 and an empty items array") {
        val (status, body) = list("TP-NONE")
        status shouldBe HttpStatusCode.OK
        body.getValue("items").jsonArray.size shouldBe 0
    }

    test("identical-rows list: the demo taxpayer lists NVDA only, with the same block as /explain") {
        val (status, body) = list(L29Demo.TP)
        status shouldBe HttpStatusCode.OK
        val item = body.getValue("items").jsonArray.single().jsonObject
        item.getValue("securityId").jsonPrimitive.content shouldBe "NVDA"
        val block = item.getValue("identicalRows").jsonObject
        val g = block.groups().single()
        g.count shouldBe 2L
        g.tradeCurrency shouldBe "USD"
        g.extraCostMinor shouldBe 169_250L
        block.outcome("used").sharesUnits shouldBe 35_000_000L
        block.outcome("alternative").sharesUnits shouldBe 25_000_000L
    }
})
