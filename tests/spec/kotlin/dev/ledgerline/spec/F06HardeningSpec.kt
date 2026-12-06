package dev.ledgerline.spec

import dev.ledgerline.app.PreviewStatus
import dev.ledgerline.ledger.LedgerRepository
import dev.ledgerline.testsupport.CsvRows
import dev.ledgerline.testsupport.Integration
import dev.ledgerline.testsupport.L17.parse
import dev.ledgerline.testsupport.L17.text
import dev.ledgerline.testsupport.L18
import dev.ledgerline.testsupport.L18.parseCsv
import dev.ledgerline.testsupport.L18.rowList
import dev.ledgerline.testsupport.L20
import dev.ledgerline.testsupport.PostgresLedger
import dev.ledgerline.testsupport.l02Env
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.time.LocalDate
import javax.sql.DataSource

/**
 * F-06 hardening, QE phase A. (a) L-20 import lock: a connection whose `pg_advisory_unlock` failed or returned false
 * still holds the session lock, so it must be aborted, never handed back to the pool. (b) L-18 CSV: a leading tab or CR
 * is neutralised like `= + - @`. (c) L-20 preview predicts `EVENT_TOO_LARGE` as importCsv does. Parts (a), (b) and the
 * classify half of (c) need no Docker; the preview-versus-importCsv agreement test is tagged Integration.
 */
class F06HardeningSpec : FunSpec({

    // ---------------------------------------------------------------------------------------------- (a) fakes

    /** Records every call on a fake pooled connection; `unlock` decides what `pg_advisory_unlock` does. */
    class Unlock(val throws: Boolean = false, val result: Boolean = true)

    class FakePool(private val unlock: Unlock) {
        val calls = mutableListOf<String>()
        var connectionsOpened = 0

        private fun defaultFor(m: Method): Any? =
            when (m.returnType) {
                java.lang.Boolean.TYPE -> false
                Integer.TYPE -> 0
                java.lang.Long.TYPE -> 0L
                else -> null
            }

        private inline fun <reified T> fake(crossinline handle: (Method, Array<Any?>) -> Any?): T =
            Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, m, args ->
                try {
                    handle(m, args ?: emptyArray())
                } catch (e: InvocationTargetException) {
                    throw e.targetException
                }
            } as T

        private fun resultSet(): ResultSet =
            fake { m, _ ->
                when (m.name) {
                    "next" -> true
                    "getBoolean" -> unlock.result
                    "getObject" -> unlock.result
                    "getString" -> if (unlock.result) "t" else "f"
                    else -> defaultFor(m)
                }
            }

        private fun statement(sql: String): PreparedStatement {
            val isUnlock = sql.contains("pg_advisory_unlock")
            return fake { m, _ ->
                when (m.name) {
                    "execute", "executeQuery", "executeUpdate" -> {
                        calls += if (isUnlock) "unlock" else "lock"
                        if (isUnlock && unlock.throws) throw SQLException("unlock failed (fake)")
                        when (m.name) {
                            "execute" -> true
                            "executeQuery" -> resultSet()
                            else -> 1
                        }
                    }
                    "getResultSet" -> resultSet()
                    "getMoreResults" -> false
                    "getUpdateCount" -> -1
                    else -> defaultFor(m)
                }
            }
        }

        private val connection: Connection =
            fake { m, args ->
                when (m.name) {
                    "prepareStatement" -> statement(args[0] as String)
                    "abort" -> {
                        calls += "abort"
                        null
                    }
                    "close" -> {
                        calls += "close"
                        null
                    }
                    "isClosed" -> false
                    "setAutoCommit" -> {
                        calls += "autoCommit=${args[0]}"
                        null
                    }
                    "getAutoCommit" -> true
                    "unwrap" -> connection()
                    "isWrapperFor" -> true
                    else -> defaultFor(m)
                }
            }

        private fun connection(): Connection = connection

        val dataSource: DataSource =
            fake { m, _ ->
                when (m.name) {
                    "getConnection" -> {
                        connectionsOpened++
                        connection
                    }
                    else -> defaultFor(m)
                }
            }

        fun count(call: String) = calls.count { it == call }
    }

    fun runLock(
        pool: FakePool,
        block: () -> String = { "done" },
    ): Result<String> = runCatching { LedgerRepository(pool.dataSource).withImportLock { block() } }

    test("F06-a1 a normal unlock returns the block's value, uses one connection and never aborts it") {
        val pool = FakePool(Unlock())
        runLock(pool).getOrThrow() shouldBe "done"
        withClue("calls: ${pool.calls}") {
            pool.connectionsOpened shouldBe 1
            pool.count("lock") shouldBe 1
            pool.count("unlock") shouldBe 1
            pool.count("abort") shouldBe 0
            pool.count("close") shouldBe 1
        }
    }

    test("F06-a2 pg_advisory_unlock throwing aborts the connection before it can return to the pool") {
        val pool = FakePool(Unlock(throws = true))
        runLock(pool) // whether the failure is thrown or swallowed is the owner's call; the abort is not
        withClue("calls: ${pool.calls}") {
            pool.count("unlock") shouldBe 1
            pool.count("abort") shouldBe 1
            val close = pool.calls.indexOf("close")
            if (close >= 0) (pool.calls.indexOf("abort") < close) shouldBe true
        }
    }

    test("F06-a3 pg_advisory_unlock returning false (lock not held) aborts the connection") {
        val pool = FakePool(Unlock(result = false))
        runLock(pool)
        withClue("calls: ${pool.calls}") {
            pool.count("unlock") shouldBe 1
            pool.count("abort") shouldBe 1
            val close = pool.calls.indexOf("close")
            if (close >= 0) (pool.calls.indexOf("abort") < close) shouldBe true
        }
    }

    test("F06-a4 a failed unlock after a failing block still surfaces the block's exception and aborts") {
        val pool = FakePool(Unlock(throws = true))
        val r = runLock(pool) { throw IllegalStateException("block failed") }
        r.isFailure shouldBe true
        withClue("the unlock failure must not mask the original error: ${r.exceptionOrNull()}") {
            (r.exceptionOrNull() is IllegalStateException) shouldBe true
        }
        pool.count("abort") shouldBe 1
    }

    test("F06-a5 a failing block with a clean unlock rethrows it and does not abort") {
        val pool = FakePool(Unlock())
        val r = runLock(pool) { throw IllegalStateException("block failed") }
        (r.exceptionOrNull() is IllegalStateException) shouldBe true
        pool.count("unlock") shouldBe 1
        pool.count("abort") shouldBe 0
    }

    // ---------------------------------------------------------------------------------------------- (b) CSV

    val share = L18.SHARE

    fun d(text: String) = LocalDate.parse(text)

    test("F06-b1 an id starting with tab or CR is neutralised in CSV, stays one record, and JSON keeps the raw id") {
        val ids = listOf("\t=1+1", "\r@x", "\tplain", "\rplain", "\t", "\r", "\t\t-1", "\r\n=2")
        val book =
            ids.flatMapIndexed { i, id ->
                listOf(
                    L18.buy("t$i-b", id, d("2025-02-01"), share, 1_000, 10L + 2 * i),
                    L18.sell("t$i-s", id, d("2025-03-01"), share, if (i % 2 == 0) 2_000 else 500, 11L + 2 * i),
                )
            }
        val res =
            L18.fetchAll(
                book,
                listOf(
                    HttpMethod.Get to "/v1/tax-year/${L18.tp}/2025",
                    HttpMethod.Get to "/v1/tax-year/${L18.tp}/2025.csv",
                ),
            )
        res.forEach { it.status shouldBe HttpStatusCode.OK }
        parse(res[0].body).rowList().map { it.text("securityId") }.sorted() shouldBe ids.sorted()
        val recs = parseCsv(res[1].body)
        recs.size shouldBe ids.size + 2 // header, one record per id, totals
        recs.forEach { it.size shouldBe L18.CSV_HEADER.size }
        val secCol = L18.CSV_HEADER.indexOf("security")
        val cells = recs.subList(1, recs.size - 1).map { it[secCol] }
        val dangerous = setOf('=', '+', '-', '@', '\t', '\r')
        cells.forEach { cell ->
            withClue("security cell ${cell.map { it.code }}") {
                (cell.firstOrNull() in dangerous) shouldBe false
            }
        }
        cells.map { it.removePrefix("'") }.sorted() shouldBe ids.sorted()
        // The prefix is added, never doubled or dropped: every dangerous id starts with exactly one quote.
        cells.forEach { (it.startsWith("'") && !it.startsWith("''")) shouldBe true }
    }

    test("F06-b2 ids that merely contain tab, CR or the trigger characters inside are left exactly as they are") {
        val ids = listOf("SYN\tA", "SYN\rA", "SYN=1", "SYN@x", "S-1+2")
        val book =
            ids.flatMapIndexed { i, id ->
                listOf(
                    L18.buy("m$i-b", id, d("2025-02-01"), share, 1_000, 10L + 2 * i),
                    L18.sell("m$i-s", id, d("2025-03-01"), share, 2_000, 11L + 2 * i),
                )
            }
        val res = L18.fetch(book, "/v1/tax-year/${L18.tp}/2025.csv")
        val recs = parseCsv(res.body)
        val secCol = L18.CSV_HEADER.indexOf("security")
        recs.subList(1, recs.size - 1).map { it[secCol] }.sorted() shouldBe ids.sorted()
    }

    // ---------------------------------------------------------------------------------------------- (c) preview

    val limit = 900 * 1024 // OutboxLimits.DEFAULT_MAX_EVENT_BYTES, the production default

    fun big(
        key: String,
        description: String,
    ) = L20.row(key, "description" to description)

    test("F06-c1 a row whose event would exceed the limit is previewed REJECTED EVENT_TOO_LARGE, not NEW") {
        val csv = L20.file(L20.row("K-OK-1"), big("K-BIG", "x".repeat(limit + 10_000)), L20.row("K-OK-2"))
        val r = L20.classify(csv)
        r.rows.map { it.line to it.status } shouldBe
            listOf(2 to PreviewStatus.NEW, 3 to PreviewStatus.REJECTED, 4 to PreviewStatus.NEW)
        r.rows[1].code shouldBe "EVENT_TOO_LARGE"
        r.rows[1].message shouldNotBe null
        listOf(r.rowsRead, r.new, r.duplicates, r.conflicts, r.rejected) shouldBe listOf(3, 2, 0, 0, 1)
    }

    test("F06-c2 the limit is in UTF-8 bytes: 500,000 two-byte characters are too large, 300,000 are not") {
        val tooBig = L20.classify(L20.file(big("K-U1", "é".repeat(500_000)))).rows.single()
        tooBig.status shouldBe PreviewStatus.REJECTED
        tooBig.code shouldBe "EVENT_TOO_LARGE"
        L20.classify(L20.file(big("K-U2", "é".repeat(300_000)))).rows.single().status shouldBe PreviewStatus.NEW
    }

    test("F06-c3 an oversized row does not consume its key: a later small row with that key is NEW (C21)") {
        val csv = L20.file(big("K-SAME", "x".repeat(limit + 1)), L20.row("K-SAME"))
        val r = L20.classify(csv)
        r.rows.map { it.line to it.status } shouldBe listOf(2 to PreviewStatus.REJECTED, 3 to PreviewStatus.NEW)
        r.rows[0].code shouldBe "EVENT_TOO_LARGE"
    }

    test("F06-c4 a good row before an oversized one stays NEW and the oversized one adds no warning") {
        val csv = L20.file(L20.row("K-A"), big("K-B", "x".repeat(limit + 1)))
        L20.classify(csv).rows.map { it.status } shouldBe listOf(PreviewStatus.NEW, PreviewStatus.REJECTED)
        L20.classify(csv).warnings.shouldBeEmpty()
    }

    // ---------------------------------------------------------------------------------------------- (c) Integration

    val pg = PostgresLedger()
    afterSpec { pg.close() }

    test("F06-c5 preview and importCsv agree on an oversized row: same line, same code, same counts")
        .config(tags = setOf(Integration)) {
            val e = pg.l02Env()
            val csv =
                L20.file(
                    L20.row("K-OK-1"),
                    big("K-BIG", "x".repeat(limit + 10_000)),
                    L20.row("K-OK-2"),
                    CsvRows.row("idempotency_key" to "K-OK-3"),
                )
            val preview = e.service.preview(csv)
            val imported = e.service.importCsv(csv)
            val refused = imported.rejected.single()
            refused.code shouldBe "EVENT_TOO_LARGE"
            preview.rows.filter { it.status == PreviewStatus.REJECTED }.map { it.line to it.code } shouldBe
                listOf(refused.line to refused.code)
            preview.new shouldBe imported.posted
            preview.rejected shouldBe imported.rejected.size
        }
})
