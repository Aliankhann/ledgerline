package dev.ledgerline.spec

import dev.ledgerline.core.AccountType
import dev.ledgerline.core.ActivityType
import dev.ledgerline.core.Currency
import dev.ledgerline.ledger.LedgerRepository
import dev.ledgerline.ledger.SubmitOutcome
import dev.ledgerline.testsupport.Activities
import dev.ledgerline.testsupport.FakeLedgerJdbc
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset

private const val IMPORT_LOCK = 0x4C45444752494D50L
private const val LOAD = "SELECT e.entry_id, e.idempotency_key"
private val d1 = LocalDate.of(2025, 1, 10)
private val d2 = LocalDate.of(2025, 2, 20)

/**
 * F-09 kill tests for the read side of `LedgerRepository`: findActivity, entries, readOnly, import lock,
 * LedgerReader.
 */
class F09ReadSqlSpec : FunSpec({

    afterEach { FakeLedgerJdbc.assertNoLeaksAndReset() }

    test("F-09 findActivity: every column is read from its own position; absent optionals come back null") {
        val at = OffsetDateTime.of(2025, 3, 4, 12, 30, 0, 0, ZoneOffset.UTC)
        val full =
            listOf<Any?>(
                "act-1", 41L, at, "TP-1", "TP-1-NR1", "NON_REGISTERED", "SELL", d1, d2, "AAA", 5_000_000L, "USD",
                123L, 45L,
                "CAD", 167L, "memo", 8L, "K-1",
            )
        val j = FakeLedgerJdbc(respond = { listOf(full) })
        val rec = LedgerRepository(j.dataSource()).findActivity("K-1")!!
        j.sent.single().values() shouldBe listOf("K-1")
        j.sent.single().sql shouldContain "FROM ledger.activity WHERE idempotency_key = ?"
        rec.activityId shouldBe "act-1"
        rec.entryId shouldBe 41
        rec.recordedAt shouldBe Instant.parse("2025-03-04T12:30:00Z")
        with(rec.activity) {
            idempotencyKey shouldBe "K-1"
            taxpayerId shouldBe "TP-1"
            accountId shouldBe "TP-1-NR1"
            accountType shouldBe AccountType.NON_REGISTERED
            activityType shouldBe ActivityType.SELL
            effectiveDate shouldBe d1
            settlementDate shouldBe d2
            securityId shouldBe "AAA"
            quantity shouldBe 5_000_000L
            currency shouldBe Currency.USD
            amountMinor shouldBe 123
            commissionMinor shouldBe 45
            counterCurrency shouldBe Currency.CAD
            counterAmountMinor shouldBe 167
            description shouldBe "memo"
            sourceSeq shouldBe 8
        }
        val sparse =
            full.toMutableList().also {
                it[8] = null
                it[10] = null
                it[14] = null
                it[15] = null
                it[16] = null
            }
        val s =
            LedgerRepository(
                FakeLedgerJdbc(respond = { listOf(sparse) }).dataSource(),
            ).findActivity("K-1")!!.activity
        s.quantity shouldBe null
        s.counterAmountMinor shouldBe null
        s.counterCurrency shouldBe null
        s.settlementDate shouldBe null
        s.description shouldBe null
        LedgerRepository(FakeLedgerJdbc().dataSource()).findActivity("none") shouldBe null
    }

    fun entryRows(): List<List<Any?>> =
        listOf(
            listOf(1L, "K-1", d2, 3L, "A", "CAD", "DEBIT", 10L, null),
            listOf(1L, "K-1", d2, 3L, "B", "CAD", "CREDIT", 10L, null),
            listOf(2L, "K-2", d1, 4L, "C", "CAD", "DEBIT", 5L, null),
            listOf(2L, "K-2", d1, 4L, "D", "CAD", "CREDIT", 5L, null),
            listOf(3L, "R-1", d2, 3L, "A", "CAD", "CREDIT", 10L, 1L),
            listOf(3L, "R-1", d2, 3L, "B", "CAD", "DEBIT", 10L, 1L),
        )

    test("F-09 entries: rows are grouped into entries with their own lines and reversal link; no WHERE, no parameter") {
        val j = FakeLedgerJdbc(respond = { entryRows() })
        val all = LedgerRepository(j.dataSource()).entries()
        j.sent.single().params shouldBe emptyMap()
        j.sent.single().sql shouldContain "ORDER BY e.entry_id, l.line_no"
        all.map { it.sequence } shouldBe listOf(1L, 2L, 3L)
        all.map { it.idempotencyKey } shouldBe listOf("K-1", "R-1".let { "K-2" }, "R-1")
        all.map { it.lines.size } shouldBe listOf(2, 2, 2)
        all[0].lines.map { it.account } shouldBe listOf("A", "B")
        all[1].lines.map { it.account } shouldBe listOf("C", "D")
        all[1].effectiveDate shouldBe d1
        all[1].sourceSeq shouldBe 4
        all.map { it.reversesSequence } shouldBe listOf(null, null, 1L)
        all[2].lines.map { it.side.name } shouldBe listOf("CREDIT", "DEBIT")
    }

    test(
        "F-09 entries in canonical order and for replay: reversal after its original, reversed pairs dropped",
    ) {
        val repo = LedgerRepository(FakeLedgerJdbc(respond = { entryRows() }).dataSource())
        repo.entriesInCanonicalOrder().map { it.sequence } shouldBe listOf(2L, 1L, 3L)
        repo.entriesForReplay().map { it.sequence } shouldBe listOf(2L)
    }

    test(
        "F-09 readOnly: read-only, manual commit, repeatable read; always rolled back and restored",
    ) {
        val j = FakeLedgerJdbc()
        LedgerRepository(j.dataSource()).readOnly { 7 } shouldBe 7
        val expected =
            listOf(
                "readOnly=true",
                "autoCommit=false",
                "isolation=${java.sql.Connection.TRANSACTION_REPEATABLE_READ}",
                "rollback",
                "isolation=${java.sql.Connection.TRANSACTION_READ_COMMITTED}",
                "autoCommit=true",
                "readOnly=false",
                "close",
            )
        j.events shouldBe expected
        val failing = FakeLedgerJdbc()
        shouldThrow<IllegalStateException> { LedgerRepository(failing.dataSource()).readOnly { error("boom") } }
        failing.events shouldBe expected
    }

    test(
        "F-09 LedgerReader: hashes and activities bind distinct keys as a text array; empty sends nothing",
    ) {
        val j =
            FakeLedgerJdbc(respond = { s ->
                if (s.sql.contains("payload_hash")) listOf(listOf("K-1", "h1"), listOf("K-2", "h2")) else emptyList()
            })
        val (hashes, none, noKeys, noTaxpayers) =
            LedgerRepository(j.dataSource()).readOnly { r ->
                listOf(
                    r.payloadHashes(listOf("K-1", "K-2", "K-1")),
                    r.activities(listOf("TP-1", "TP-1", "TP-2")),
                    r.payloadHashes(emptyList()),
                    r.activities(emptyList()),
                )
            }
        hashes shouldBe mapOf("K-1" to "h1", "K-2" to "h2")
        (none as List<*>).shouldBeEmpty()
        (noKeys as Map<*, *>).isEmpty() shouldBe true
        (noTaxpayers as List<*>).shouldBeEmpty()
        j.sent.size shouldBe 2
        j.sent[0].params shouldBe mapOf(1 to Pair("array", listOf("K-1", "K-2")))
        j.sent[1].params shouldBe mapOf(1 to Pair("array", listOf("TP-1", "TP-2")))
        j.sent[1].sql shouldContain "a.taxpayer_id = ANY (?)"
        j.sent[1].sql shouldContain
            "NOT EXISTS (SELECT 1 FROM ledger.reversal r WHERE r.original_entry_id = a.entry_id)"
        j.sent[1].sql shouldContain "ORDER BY a.entry_id"
    }

    val activity = Activities.activity("K-L", ActivityType.DEPOSIT, d1, 500)

    test("F-09 withImportLock: takes the session lock, runs the block on that connection, unlocks, closes") {
        val j =
            FakeLedgerJdbc(respond = { s ->
                when {
                    s.sql.startsWith("SELECT pg_advisory_unlock") -> listOf(listOf(true))
                    s.sql.startsWith("INSERT INTO ledger.entry") -> listOf(listOf(9L))
                    else -> null
                }
            })
        val out =
            LedgerRepository(j.dataSource()).withImportLock { sub ->
                sub.submit(activity, Instant.EPOCH)
                "done"
            }
        out shouldBe "done"
        j.connectionsOpened shouldBe 1
        j.sent.first().sql shouldBe "SELECT pg_advisory_lock(?)"
        j.sent.first().kind shouldBe "execute"
        j.sent.first().values() shouldBe listOf(IMPORT_LOCK)
        j.sent.last().sql shouldBe "SELECT pg_advisory_unlock(?)"
        j.sent.last().values() shouldBe listOf(IMPORT_LOCK)
        (j.sent.size > 3) shouldBe true
        j.events.first() shouldBe "autoCommit=true"
        j.events.last() shouldBe "close"
        (j.events.contains("abort")) shouldBe false

        val plain =
            FakeLedgerJdbc(
                respond = { s -> if (s.sql.startsWith("SELECT pg_advisory_unlock")) listOf(listOf(true)) else null },
            )
        LedgerRepository(plain.dataSource()).withImportLock { 1 } shouldBe 1
        plain.events shouldBe listOf("autoCommit=true", "autoCommit=true", "close")
        plain.sqls() shouldBe listOf("SELECT pg_advisory_lock(?)", "SELECT pg_advisory_unlock(?)")
    }

    test("F-09 Submitter default submitAll submits row by row, turning a refusal into Refused in its own slot") {
        val calls = mutableListOf<String>()
        val sub =
            object : dev.ledgerline.ledger.Submitter {
                override fun submit(
                    activity: dev.ledgerline.core.Activity,
                    recordedAt: Instant,
                ): SubmitOutcome {
                    calls += activity.idempotencyKey
                    if (activity.idempotencyKey == "Z") {
                        throw dev.ledgerline.ledger.ZeroAmountException(
                            "Z",
                            ActivityType.FEE,
                        )
                    }
                    return SubmitOutcome.Posted("a-${activity.idempotencyKey}", 3)
                }
            }
        val all =
            listOf(
                activity.copy(idempotencyKey = "A"),
                activity.copy(idempotencyKey = "Z"),
                activity.copy(idempotencyKey = "B"),
            )
        val out = sub.submitAll(all, Instant.EPOCH)
        calls shouldBe listOf("A", "Z", "B")
        (out[0] as dev.ledgerline.ledger.BatchResult.Done).outcome shouldBe SubmitOutcome.Posted("a-A", 3)
        (out[1] as dev.ledgerline.ledger.BatchResult.Refused).cause.message shouldContain "ZERO_AMOUNT"
        (out[2] as dev.ledgerline.ledger.BatchResult.Done).outcome shouldBe SubmitOutcome.Posted("a-B", 3)
        SubmitOutcome.Duplicate("x", 5).let { (it.activityId to it.entryId) shouldBe ("x" to 5L) }
    }

    test("F-09 LedgerReader.activities returns the stored records of the given taxpayers") {
        val at = OffsetDateTime.of(2025, 3, 4, 12, 30, 0, 0, ZoneOffset.UTC)

        fun rec(n: Int) =
            listOf<Any?>(
                "act-$n", n.toLong(), at, "TP-$n", "TP-$n-NR1", "NON_REGISTERED", "DEPOSIT", d1, null, null, null,
                "CAD", 100L, 0L,
                null, null, null, 0L, "K-$n",
            )
        val j = FakeLedgerJdbc(respond = { listOf(rec(1), rec(2)) })
        val got = LedgerRepository(j.dataSource()).readOnly { it.activities(listOf("TP-1", "TP-2")) }
        got.map { it.activityId } shouldBe listOf("act-1", "act-2")
        got.map { it.activity.taxpayerId } shouldBe listOf("TP-1", "TP-2")
        got.map { it.entryId } shouldBe listOf(1L, 2L)
    }

    test(
        "F-09 withImportLock: an unlock that finds no lock fails and the connection is aborted",
    ) {
        listOf<List<List<Any?>>?>(listOf(listOf(false)), null).forEach { answer ->
            val j =
                FakeLedgerJdbc(respond = {
                        s ->
                    if (s.sql.startsWith("SELECT pg_advisory_unlock")) answer else null
                })
            val repo = LedgerRepository(j.dataSource())
            shouldThrow<IllegalStateException> { repo.withImportLock { 1 } }.message shouldBe
                "pg_advisory_unlock returned false: the import lock was not held"
            j.events.takeLast(2) shouldBe listOf("abort", "close")
        }
    }

    test(
        "F-09 withImportLock: a failing block still unlocks and rethrows; an unlock failure is suppressed",
    ) {
        val ok =
            FakeLedgerJdbc(respond = {
                    s ->
                if (s.sql.startsWith("SELECT pg_advisory_unlock")) listOf(listOf(true)) else null
            })
        shouldThrow<IllegalArgumentException> {
            LedgerRepository(ok.dataSource()).withImportLock { throw IllegalArgumentException("mine") }
        }
            .message shouldBe "mine"
        ok.sent.last().sql shouldBe "SELECT pg_advisory_unlock(?)"
        ok.events.contains("abort") shouldBe false

        val bad = FakeLedgerJdbc(respond = { null })
        val e =
            shouldThrow<IllegalArgumentException> {
                LedgerRepository(bad.dataSource()).withImportLock { throw IllegalArgumentException("mine") }
            }
        e.message shouldBe "mine"
        e.suppressed.single().message shouldBe "pg_advisory_unlock returned false: the import lock was not held"
        bad.events.takeLast(2) shouldBe listOf("abort", "close")
    }

    test("F-09 submitAll through the import lock uses the same connection and gives per-row outcomes in input order") {
        val j =
            FakeLedgerJdbc(respond = { s ->
                when {
                    s.sql.startsWith("SELECT pg_advisory_unlock") -> listOf(listOf(true))
                    s.sql.startsWith("INSERT INTO ledger.entry") -> listOf(listOf("K-L", 9L))
                    else -> null
                }
            })
        val results = LedgerRepository(j.dataSource()).withImportLock { it.submitAll(listOf(activity), Instant.EPOCH) }
        (results.single() as dev.ledgerline.ledger.BatchResult.Done).outcome.shouldBePosted(9L)
        j.connectionsOpened shouldBe 1
    }
})

private fun SubmitOutcome.shouldBePosted(entryId: Long) {
    (this as SubmitOutcome.Posted).entryId shouldBe entryId
}
