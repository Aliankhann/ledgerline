package dev.ledgerline.spec

import dev.ledgerline.app.ImportPreview
import dev.ledgerline.app.PreviewStatus
import dev.ledgerline.core.Activity
import dev.ledgerline.core.ActivityType
import dev.ledgerline.ingest.BrokerFormat
import dev.ledgerline.ingest.BrokerFormats
import dev.ledgerline.ingest.CanonicalCsv
import dev.ledgerline.ledger.BatchResult
import dev.ledgerline.ledger.LedgerRepository
import dev.ledgerline.ledger.SubmitOutcome
import dev.ledgerline.testsupport.CsvRows
import dev.ledgerline.testsupport.Integration
import dev.ledgerline.testsupport.L02Env
import dev.ledgerline.testsupport.L19
import dev.ledgerline.testsupport.L20.allowInserts
import dev.ledgerline.testsupport.L20.failEveryInsert
import dev.ledgerline.testsupport.LedgerDb
import dev.ledgerline.testsupport.PostgresLedger
import dev.ledgerline.testsupport.l02Env
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.time.Instant
import javax.sql.DataSource

/**
 * F-04 QE attack on L-19 (Broker B adapter and format detection), L-20 (preview and confirm) and the batched import.
 * The first seven tests are pure and run in `./gradlew build`. The last three need Postgres and are tagged
 * Integration (CI only). No owner decision is asserted: only that a malformed row is never accepted as another value,
 * that no input crashes the parser, and that the batched path equals the row-by-row path.
 */
class F04IngestionAttackSpec : FunSpec({
    val d = L19.defaults

    fun row(vararg o: Pair<String, String>) = L19.row(*o)

    fun brokerB(vararg rows: String) = L19.file(*rows)

    // ---------------------------------------------------------------------------------------------------------
    test("F04-1 CRLF, BOM and a quoted memo spanning lines give the same activities on the same lines") {
        val lf =
            brokerB(
                row("Reference" to "R1"),
                row("Reference" to "R2", "Memo" to "\"two\nlines\""),
                row("Reference" to "R3"),
            )
        val base = BrokerFormats.parse(lf, d)
        base.fileErrors shouldBe emptyList()
        base.rejections shouldBe emptyList()
        base.activityLines shouldBe listOf(2, 3, 5)

        fun List<Activity>.plain() = map { it.copy(description = null) }
        listOf(
            "CRLF" to lf.replace("\n", "\r\n"),
            "BOM+LF" to CsvRows.BOM + lf,
            "BOM+CRLF" to CsvRows.BOM + lf.replace("\n", "\r\n"),
        ).forEach { (name, text) ->
            withClue(name) {
                BrokerFormats.detectFile(text) shouldBe BrokerFormat.BROKER_B
                val r = BrokerFormats.parse(text, d)
                r.fileErrors shouldBe emptyList()
                r.rejections shouldBe emptyList()
                r.activityLines shouldBe base.activityLines
                r.activities.plain() shouldBe base.activities.plain()
            }
        }
    }

    // ---------------------------------------------------------------------------------------------------------
    test("F04-2 near-miss first lines never crash the parser, and a canonical file that parsed before still parses") {
        val canonical = CsvRows.file(CsvRows.row())
        val quotedHeader = CanonicalCsv.COLUMNS.joinToString(",") { "\"$it\"" } + "\n" + CsvRows.row() + "\n"
        val leadingBlank = "\n\n" + canonical
        val leadingBlankCrlf = "\r\n" + canonical.replace("\n", "\r\n")
        val junk =
            listOf(
                "",
                "\n",
                CsvRows.BOM,
                ",",
                L19.BROKER_B_HEADER + ",",
                L19.BROKER_B_HEADER.replace(",", ", "),
                L19.BROKER_B_HEADER.split(",").joinToString(",") { "\"$it\"" } + "\n",
                "\n" + L19.BROKER_B_HEADER + "\n" + row() + "\n",
                L19.BROKER_B_HEADER.lowercase() + "\n" + row() + "\n",
                CsvRows.header.uppercase() + "\n",
                CsvRows.header + "," + "extra" + "\n",
            )
        junk.forEach { text ->
            val outcome = runCatching { ImportPreview.classify(text, { null }, emptyList(), d) }
            withClue("input ${text.take(40).replace("\n", "\\n")} threw ${outcome.exceptionOrNull()}") {
                // Either a clean parse or at least one file error that names the problem; never an exception.
                outcome.isSuccess shouldBe true
                (outcome.getOrThrow().let { it.fileErrors.isNotEmpty() || it.rowsRead > 0 }) shouldBe true
            }
        }
        // Regression against L-01: whatever CanonicalCsv accepts, the multi-format entry point must accept too.
        val cases =
            mapOf(
                "quoted header" to quotedHeader,
                "leading blank lines" to leadingBlank,
                "leading CRLF blank" to leadingBlankCrlf,
            )
        assertSoftly {
            cases.forEach { (name, text) ->
                val old = CanonicalCsv.parse(text)
                val attempt = runCatching { BrokerFormats.parse(text, d) }
                withClue(
                    "canonical $name: L-01 errors ${old.fileErrors}; parse threw ${attempt.exceptionOrNull()}",
                ) {
                    old.fileErrors shouldBe emptyList()
                    attempt.getOrNull()?.fileErrors shouldBe emptyList()
                    attempt.getOrNull()?.activities shouldBe old.activities
                    attempt.getOrNull()?.activityLines shouldBe old.activityLines
                }
            }
        }
    }

    // ---------------------------------------------------------------------------------------------------------
    test("F04-3 two accounts with one reference are two keys; a colon in an account cannot forge another key") {
        val a = "ACC-1"
        val b = "ACC-2"
        val twin =
            ImportPreview.classify(
                brokerB(row("Account" to a, "Reference" to "R1"), row("Account" to b, "Reference" to "R1")),
                { null },
                emptyList(),
                d,
            )
        twin.rows.map { it.status } shouldBe listOf(PreviewStatus.NEW, PreviewStatus.NEW)
        twin.rows.map { it.key }.distinct().size shouldBe 2
        // BROKERB:A:B:C is both (account "A", reference "B:C") and (account "A:B", reference "C").
        val r =
            ImportPreview.classify(
                brokerB(
                    row("Account" to "A", "Reference" to "B:C", "Gross Amount" to "100.00"),
                    row("Account" to "A:B", "Reference" to "C", "Gross Amount" to "200.00"),
                ),
                { null },
                emptyList(),
                d,
            )
        val keys = r.rows.mapNotNull { it.key }
        withClue("rows ${r.rows.map { it.status to it.key }}") {
            // Allowed: both accepted under different keys, or the ambiguous account rejected. Not allowed: one key
            // shared by two different accounts (the second row would be a false CONFLICT or a swallowed DUPLICATE).
            keys.distinct().size shouldBe keys.size
        }
    }

    // ---------------------------------------------------------------------------------------------------------
    test("F04-4 money cells: thousands separators parse exactly; a malformed grouping is rejected, never re-read") {
        fun amountOf(
            cell: String,
            col: String = "Gross Amount",
        ): Pair<Long?, String?> {
            val r = BrokerFormats.parse(brokerB(row(col to cell)), d)
            return r.activities.singleOrNull()?.let { if (col == "Fees") it.commissionMinor else it.amountMinor } to
                r.rejections.singleOrNull()?.code
        }
        // Valid spellings.
        amountOf("\$1,234,567.89").first shouldBe 123_456_789L
        amountOf("\"\$1,234,567.89\"").first shouldBe 123_456_789L
        amountOf("1234567.89").first shouldBe 123_456_789L
        amountOf("\$1,000.00", "Fees").first shouldBe 100_000L
        // Malformed groupings inside quotes must not collapse into a different number (1,23.00 is not 123.00).
        assertSoftly {
            listOf("\"1,23.00\"", "\"12,34.00\"", "\"1,2,3.00\"", "\"\$,500.00\"", "\"1,000,.00\"", "\"1,0000.00\"")
                .forEach { withClue("cell $it") { amountOf(it).first shouldBe null } }
        }
        // An unquoted comma in the last column is a column-count error, not a shifted row.
        val shifted = BrokerFormats.parse(brokerB(row("Gross Amount" to "5", "Fees" to "100", "Memo" to "a, b")), d)
        withClue("rejections ${shifted.rejections}") { shifted.activities shouldBe emptyList() }
    }

    // ---------------------------------------------------------------------------------------------------------
    test("F04-5 sell quantity, missing reference and bad dates are rejected on their line and the rest still imports") {
        // Lines: 2 ok; 3-6 sells with a bad quantity; 7 blank reference; 8-11 bad Trade Dates (8 is not a leap day);
        // 12 bad Settle Date; 13 unknown action; 14 ok.
        val text =
            brokerB(
                row("Reference" to "G1"),
                row("Reference" to "S1", "Action" to "Sell", "Quantity" to "5"),
                row("Reference" to "S2", "Action" to "Sell", "Quantity" to "+5"),
                row("Reference" to "S3", "Action" to "Sell", "Quantity" to "0"),
                row("Reference" to "S4", "Action" to "Sell", "Quantity" to "--5"),
                row("Reference" to "   "),
                row("Reference" to "D1", "Trade Date" to "02/29/2025"),
                row("Reference" to "D2", "Trade Date" to "13/01/2025"),
                row("Reference" to "D3", "Trade Date" to "1/7/2025"),
                row("Reference" to "D4", "Trade Date" to "2025-01-07"),
                row("Reference" to "D5", "Settle Date" to "01/32/2025"),
                row("Reference" to "U1", "Action" to "Short"),
                row("Reference" to "G2", "Action" to "Sell", "Quantity" to "-10", "Gross Amount" to "\$3,500.00"),
            )
        val r = BrokerFormats.parse(text, d)
        assertSoftly {
            r.activityLines shouldBe listOf(2, 14)
            r.activities.map { it.activityType } shouldBe listOf(ActivityType.BUY, ActivityType.SELL)
            r.rejections.map { it.line } shouldBe (3..13).toList()
            r.rejections.filter { it.line in 3..6 }.forEach { it.field shouldBe "Quantity" }
            r.rejections.first { it.line == 7 }.field shouldBe "Reference"
            r.rejections.filter { it.line in 8..11 }.forEach { it.field shouldBe "Trade Date" }
            r.rejections.first { it.line == 12 }.field shouldBe "Settle Date"
            r.rejections.first { it.line == 13 }.field shouldBe "Action"
        }
    }

    // ---------------------------------------------------------------------------------------------------------
    test(
        "F04-6 in-file repeats: same reference twice is NEW then DUPLICATE, a changed amount is a CONFLICT on its row",
    ) {
        val text =
            brokerB(
                row("Reference" to "R1"),
                row("Reference" to "R1"),
                row("Reference" to "R1", "Gross Amount" to "\$3,012.51"),
                row("Reference" to "R2"),
            )
        val r = ImportPreview.classify(text, { null }, emptyList(), d)
        r.rows.map { it.line to it.status } shouldBe
            listOf(
                2 to PreviewStatus.NEW,
                3 to PreviewStatus.DUPLICATE,
                4 to PreviewStatus.CONFLICT,
                5 to PreviewStatus.NEW,
            )
        (r.rowsRead == r.new + r.duplicates + r.conflicts + r.rejected) shouldBe true
    }

    // ---------------------------------------------------------------------------------------------------------
    test("F04-7 a 30,000-row file and out-of-range amounts are classified without a throw, in bounded time") {
        val body =
            (1..30_000).joinToString("") {
                row(
                    "Reference" to "R$it",
                    "Symbol" to "SYN-${it % 50}",
                    "Trade Date" to "01/%02d/2025".format(it % 28 + 1),
                    "Settle Date" to "12/31/2025",
                ) + "\n"
            }
        val huge = row("Reference" to "BIG1", "Gross Amount" to "\"\$99,999,999,999,999,999,999.00\"") + "\n"
        val huge2 = row("Reference" to "BIG2", "Quantity" to "99999999999999999999") + "\n"
        val text = L19.BROKER_B_HEADER + "\n" + body + huge + huge2
        val started = System.nanoTime()
        val r = ImportPreview.classify(text, { null }, emptyList(), d)
        val ms = (System.nanoTime() - started) / 1_000_000
        assertSoftly {
            r.rowsRead shouldBe 30_002
            r.new shouldBe 30_000
            r.rejected shouldBe 2
            r.rows.map { it.line } shouldBe (2..30_003).toList()
            withClue("classify took $ms ms") { (ms < 60_000) shouldBe true }
        }
    }

    // ---------------------------------------------------------------------------------------------------------
    // Integration (Docker, CI only). Tagged; skipped locally.
    val pg = PostgresLedger()
    afterSpec { pg.close() }
    val tag = setOf(Integration)

    fun act(
        key: String,
        amountMinor: Long = 100_00,
    ): Activity =
        CanonicalCsv.parse(
            CsvRows.file(
                CsvRows.row(
                    "idempotency_key" to key,
                    "amount" to "%d.%02d".format(amountMinor / 100, amountMinor % 100),
                ),
            ),
        ).activities.single().copy(sourceSeq = 0)

    fun LedgerDb.shape(repo: LedgerRepository) =
        repo.entries().map {
            Triple(
                it.idempotencyKey, it.effectiveDate,
                it.lines.map {
                        l ->
                    l.account to l.amount
                },
            )
        } to
            rowCounts()

    fun describe(r: BatchResult): String =
        when (r) {
            is BatchResult.Done ->
                when (r.outcome) {
                    is SubmitOutcome.Posted -> "POSTED"
                    is SubmitOutcome.Duplicate -> "DUPLICATE"
                    SubmitOutcome.Mismatch -> "MISMATCH"
                }
            is BatchResult.Refused -> "REFUSED:" + r.cause::class.simpleName
        }

    test("F04-8 a duplicate, a conflict, a zero amount and oversized events inside 500-row chunks equal row-by-row")
        .config(tags = tag) {
            val limit = 4096
            val acts = (0 until 1_300).map { act("K-$it", 100_00L + it) }.toMutableList()
            acts[10] = acts[3] // same key, same payload, same chunk: duplicate
            acts[499] = act("K-3", 999_99L) // same key as row 3, other amount, last row of chunk 1: conflict
            acts[500] = acts[500].copy(description = "x".repeat(50_000)) // first row of chunk 2 is oversized
            acts[501] = act("K-1", 999_99L) // conflict against a key stored by chunk 1
            // cash-only zero amount: the repository refuses it and does not consume the key
            acts[750] = acts[750].copy(activityType = ActivityType.DEPOSIT, amountMinor = 0)
            acts[751] = act("K-750", 150_00L) // so this takes the key of the refused row
            acts[1_299] = acts[1_299].copy(description = "y".repeat(50_000)) // oversized, last row of the last chunk
            val at = Instant.parse("2025-01-07T15:00:00Z")

            val batchDb = pg.freshDatabase()
            val batchRepo = LedgerRepository(batchDb.app, limit)
            val batch = batchRepo.submitAll(acts, at).map(::describe)

            val rowDb = pg.freshDatabase()
            val rowRepo = LedgerRepository(rowDb.app, limit)
            val single = acts.map { a -> describe(BatchResult.of { rowRepo.submit(a, at) }) }

            assertSoftly {
                batch.size shouldBe acts.size
                batch shouldBe single
                batch[10] shouldBe "DUPLICATE"
                batch[499] shouldBe "MISMATCH"
                batch[500] shouldBe "REFUSED:EventTooLargeException"
                batch[501] shouldBe "MISMATCH"
                batch[750] shouldBe "REFUSED:ZeroAmountException"
                batch[751] shouldBe "POSTED"
                batch[1_299] shouldBe "REFUSED:EventTooLargeException"
                batchDb.shape(batchRepo) shouldBe rowDb.shape(rowRepo)
            }
        }

    test("F04-9 two concurrent confirms of one 1,200-row file post each row once and report NEW once per row")
        .config(tags = tag) {
            val e: L02Env = pg.l02Env()
            val text = CsvRows.file(*(1..1_200).map { CsvRows.row("idempotency_key" to "C-$it") }.toTypedArray())
            val reports =
                runBlocking {
                    withTimeout(120_000) {
                        List(2) { async(Dispatchers.IO) { e.service.confirm(text) } }.awaitAll()
                    }
                }
            assertSoftly {
                reports.sumOf { it.new } shouldBe 1_200
                reports.sumOf { it.duplicates } shouldBe 1_200
                reports.forEach { (it.new + it.duplicates + it.conflicts + it.rejected) shouldBe 1_200 }
                e.repo.entries().map { it.idempotencyKey }.sorted() shouldBe (1..1_200).map { "C-$it" }.sorted()
                e.count("outbox") shouldBe 1_200L
            }
        }

    test("F04-10 the import lock is released after a failed confirm, on a connection that is reused")
        .config(tags = tag) {
            val e: L02Env = pg.l02Env()
            val one = pg.freshDatabase()
            // One physical connection that close() does not close, like a pool that hands the same session back.
            val session = one.app.connection
            val pooled =
                object : DataSource by one.app {
                    override fun getConnection(): Connection =
                        Proxy.newProxyInstance(
                            Connection::class.java.classLoader,
                            arrayOf(Connection::class.java),
                        ) { _, m, args ->
                            if (m.name == "close") {
                                null
                            } else {
                                try {
                                    m.invoke(session, *(args ?: emptyArray()))
                                } catch (t: InvocationTargetException) {
                                    throw t.targetException
                                }
                            }
                        } as Connection
                }
            val service =
                dev.ledgerline.app.IngestionService(LedgerRepository(pooled), e.clock)
            val text = CsvRows.file(*(1..40).map { CsvRows.row("idempotency_key" to "L-$it") }.toTypedArray())
            one.failEveryInsert()
            val failed = runCatching { service.confirm(text) }
            failed.isFailure shouldBe true

            fun advisoryLocks(): Long =
                one.owner.connection.use { c ->
                    c.createStatement().use { st ->
                        st.executeQuery(
                            "SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND granted AND " +
                                "database = (SELECT oid FROM pg_database WHERE datname = current_database())",
                        ).use {
                            it.next()
                            it.getLong(1)
                        }
                    }
                }
            withClue("advisory locks held after the failure") { advisoryLocks() shouldBe 0L }
            one.allowInserts()
            val retry = runBlocking { withTimeout(30_000) { async(Dispatchers.IO) { service.confirm(text) }.await() } }
            retry.new shouldBe 40
            advisoryLocks() shouldBe 0L
        }
})
