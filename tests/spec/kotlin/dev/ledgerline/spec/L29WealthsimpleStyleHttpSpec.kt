package dev.ledgerline.spec

import dev.ledgerline.testsupport.Integration
import dev.ledgerline.testsupport.L20
import dev.ledgerline.testsupport.L29Api.confirmWs
import dev.ledgerline.testsupport.L29Api.previewWs
import dev.ledgerline.testsupport.L29Demo
import dev.ledgerline.testsupport.PostgresLedger
import dev.ledgerline.testsupport.preview
import dev.ledgerline.testsupport.withL20Api
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.ktor.http.HttpStatusCode

/**
 * L-29 over HTTP on a real ledger: AC1 and AC3 (`?taxpayer=` only), AC19 (confirm posts 46, re-upload is 46
 * DUPLICATE and posts 0). Needs Docker, so every test is tagged Integration. PROVISIONAL: the story is a Draft; the
 * query parameter and the JSON `format` field follow `docs/api.md` and L-19 (the enum name as a string).
 */
class L29WealthsimpleStyleHttpSpec : FunSpec({

    val pg = PostgresLedger()
    afterSpec { pg.close() }

    val tag = setOf(Integration)

    test("L-29 AC1: preview?taxpayer=TP-0001 answers format WEALTHSIMPLE_STYLE and 46 rows read")
        .config(tags = tag) {
            pg.withL20Api { e, http ->
                val res = http.previewWs(L29Demo.text)
                res.status shouldBe HttpStatusCode.OK
                res.str("format") shouldBe "WEALTHSIMPLE_STYLE"
                res.counts() shouldBe listOf(46, 46, 0, 0, 0)
                e.count("entry") shouldBe 0L
            }
        }

    test("L-29 AC3: no taxpayer query is one IMPORT_DEFAULTS_REQUIRED file error, nothing read")
        .config(tags = tag) {
            pg.withL20Api { e, http ->
                val res = http.preview(L29Demo.text)
                res.fileErrorCodes() shouldContainExactly listOf("IMPORT_DEFAULTS_REQUIRED")
                res.int("rowsRead") shouldBe 0
                e.count("entry") shouldBe 0L
            }
        }

    test("L-29 AC19: confirm posts 46 activities; the same file again is 46 DUPLICATE and posts 0").config(tags = tag) {
        pg.withL20Api { e, http ->
            val posted = http.confirmWs(L29Demo.text)
            posted.status shouldBe HttpStatusCode.OK
            posted.int("posted") shouldBe 46
            e.count("entry") shouldBe 46L
            val again = http.previewWs(L29Demo.text)
            again.counts() shouldBe listOf(46, 0, 46, 0, 0)
            val second = http.confirmWs(L29Demo.text)
            second.status shouldBe HttpStatusCode.OK
            second.int("posted") shouldBe 0
            e.count("entry") shouldBe 46L
            L20.sha256(L29Demo.text) shouldBe again.str("fileSha256")
        }
    }
})
