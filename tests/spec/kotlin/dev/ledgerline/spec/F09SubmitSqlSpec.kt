package dev.ledgerline.spec

import dev.ledgerline.core.ActivityType
import dev.ledgerline.ledger.EntryRequest
import dev.ledgerline.ledger.LedgerLine
import dev.ledgerline.ledger.LedgerRepository
import dev.ledgerline.ledger.PayloadHash
import dev.ledgerline.ledger.Side
import dev.ledgerline.ledger.SubmitOutcome
import dev.ledgerline.ledger.UnbalancedEntryException
import dev.ledgerline.ledger.ZeroAmountException
import dev.ledgerline.ledger.outbox.EventTooLargeException
import dev.ledgerline.testsupport.Activities
import dev.ledgerline.testsupport.FakeLedgerJdbc
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.sql.SQLException
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset

private const val APPEND_LOCK = 0x4C45444745524C4EL
private const val ENTRY_ID = 77L
private const val BY_KEY = "SELECT activity_id, entry_id, payload_hash FROM ledger.activity WHERE idempotency_key = ?"
private val noon = Instant.parse("2025-03-04T12:30:00Z")

/**
 * F-09 mutation kill tests for `ledger/` (LedgerRepository, EntryStore, ActivityRows, OutboxWrites) that need no
 * Docker:
 * a JDBC double records what is sent and bound, in order. Exact statement order, parameter positions, transaction calls
 * and the refusals that must happen before a connection is touched. Whether Postgres accepts the SQL is covered by the
 * Integration tests; these only prove the code sends what it means to.
 */
class F09SubmitSqlSpec : FunSpec({

    afterEach { FakeLedgerJdbc.assertNoLeaksAndReset() }

    val buy =
        Activities.activity(
            key = "K-1",
            type = ActivityType.BUY,
            date = LocalDate.of(2025, 3, 3),
            amountMinor = 301_250,
            securityId = "SYN-AAA",
            quantity = 100_000_000L,
            commissionMinor = 495,
            sourceSeq = 9,
        )

    fun db(
        existing: List<Any?>? = null,
        failOn: (dev.ledgerline.testsupport.Sent) -> SQLException? = { null },
    ) = FakeLedgerJdbc(
        respond = { s ->
            when {
                s.sql == BY_KEY -> existing?.let { listOf(it) }
                s.sql.startsWith("INSERT INTO ledger.entry") -> listOf(listOf(ENTRY_ID))
                else -> null
            }
        },
        failOn = failOn,
    )

    test("F-09 submit of a new key: lock, lookup, entry, lines, activity, outbox, in one transaction, in this order") {
        val j = db()
        val outcome = LedgerRepository(j.dataSource()).submit(buy, noon)
        val posted = outcome as SubmitOutcome.Posted
        posted.entryId shouldBe ENTRY_ID
        posted.activityId.length shouldBe 36
        j.sent.map { it.sql.substringBefore(" (").substringBefore(" FROM") } shouldBe
            listOf(
                "SELECT pg_advisory_xact_lock(?)", BY_KEY.substringBefore(" FROM"), "INSERT INTO ledger.entry",
                "INSERT INTO ledger.line", "INSERT INTO ledger.activity", "INSERT INTO ledger.outbox",
            )
        j.events shouldBe listOf("autoCommit=false", "commit", "autoCommit=true", "close")
        j.sent[0].values() shouldBe listOf(APPEND_LOCK)
        j.sent[1].values() shouldBe listOf("K-1")
        j.sent[2].values() shouldBe listOf("K-1", LocalDate.of(2025, 3, 3), 9L)
    }

    test("F-09 submit: every line is bound to the entry id with line numbers 1..n, in posting order") {
        val j = db()
        LedgerRepository(j.dataSource()).submit(buy, noon)
        val lines = j.sent.single { it.sql.startsWith("INSERT INTO ledger.line") }
        lines.kind shouldBe "batch"
        val expected =
            dev.ledgerline.ledger.Posting.linesFor(buy).mapIndexed { i, l ->
                mapOf<Int, Any?>(
                    1 to ENTRY_ID,
                    2 to i + 1,
                    3 to l.account,
                    4 to l.unit,
                    5 to l.side.name,
                    6 to l.amount,
                )
            }
        lines.batch shouldBe expected
        (expected.size >= 4) shouldBe true
    }

    test("F-09 submit: the activity row binds all twenty columns in order, with the hash and a UTC recorded_at") {
        val j = db()
        val posted = LedgerRepository(j.dataSource()).submit(buy, noon) as SubmitOutcome.Posted
        val row = j.sent.single { it.sql.startsWith("INSERT INTO ledger.activity") }
        row.kind shouldBe "update"
        row.values() shouldBe
            listOf(
                posted.activityId, ENTRY_ID, "K-1", PayloadHash.of(buy), OffsetDateTime.ofInstant(noon, ZoneOffset.UTC),
                buy.taxpayerId, buy.accountId, "NON_REGISTERED", "BUY", LocalDate.of(2025, 3, 3), null,
                "SYN-AAA", 100_000_000L, "CAD", 301_250L, 495L, null, null, null, 9L,
            )
        row.sql shouldContain "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
    }

    test("F-09 submit: the outbox row carries the entry id, activity id, type, taxpayer and the stored body") {
        val j = db()
        val posted = LedgerRepository(j.dataSource()).submit(buy, noon) as SubmitOutcome.Posted
        val ob = j.sent.single { it.sql.startsWith("INSERT INTO ledger.outbox") }
        ob.values().take(4) shouldBe listOf(ENTRY_ID, posted.activityId, "ACTIVITY_POSTED", buy.taxpayerId)
        val body = Json.parseToJsonElement(ob.values()[4] as String).jsonObject
        body.getValue("idempotencyKey").jsonPrimitive.content shouldBe "K-1"
        body.getValue("entryId").jsonPrimitive.content shouldBe "77"
        body.getValue("sequence").jsonPrimitive.content shouldBe "77"
        body.getValue("activityId").jsonPrimitive.content shouldBe posted.activityId
        body.getValue("sourceSeq").jsonPrimitive.content shouldBe "9"
        body.getValue("effectiveDate").jsonPrimitive.content shouldBe "2025-03-03"
        body.getValue("activity").jsonObject.getValue("amountMinor").jsonPrimitive.content shouldBe "301250"
    }

    test("F-09 submit: the same key with the same hash is a Duplicate with the original ids and writes nothing") {
        val j = db(existing = listOf("act-1", 5L, PayloadHash.of(buy)))
        LedgerRepository(j.dataSource()).submit(buy, noon) shouldBe SubmitOutcome.Duplicate("act-1", 5L)
        j.sent.size shouldBe 2
        j.events shouldBe listOf("autoCommit=false", "commit", "autoCommit=true", "close")
    }

    test("F-09 submit: the same key with another hash is a Mismatch and writes nothing") {
        val j = db(existing = listOf("act-1", 5L, PayloadHash.of(buy.copy(amountMinor = 1))))
        LedgerRepository(j.dataSource()).submit(buy, noon) shouldBe SubmitOutcome.Mismatch
        j.sent.size shouldBe 2
    }

    test(
        "F-09 submit: a unique violation (23505) retries once; any other SQL error is not retried",
    ) {
        var first = true
        val racy =
            db(failOn = { s ->
                if (first && s.sql.startsWith("INSERT INTO ledger.entry")) {
                    first = false
                    SQLException("dup", "23505")
                } else {
                    null
                }
            })
        LedgerRepository(racy.dataSource()).submit(buy, noon).shouldBeInstanceOf()
        racy.events shouldBe
            listOf(
                "autoCommit=false", "rollback", "autoCommit=true", "autoCommit=false", "commit", "autoCommit=true",
                "close",
            )
        racy.starting("SELECT pg_advisory_xact_lock").size shouldBe 2

        val other =
            db(
                failOn = { s ->
                    if (s.sql.startsWith(
                            "INSERT INTO ledger.entry",
                        )
                    ) {
                        SQLException("boom", "40001")
                    } else {
                        null
                    }
                },
            )
        shouldThrow<SQLException> { LedgerRepository(other.dataSource()).submit(buy, noon) }.sqlState shouldBe "40001"
        other.starting("SELECT pg_advisory_xact_lock").size shouldBe 1
        other.events shouldBe listOf("autoCommit=false", "rollback", "autoCommit=true", "close")

        val twice =
            db(
                failOn = { s ->
                    if (s.sql.startsWith(
                            "INSERT INTO ledger.entry",
                        )
                    ) {
                        SQLException("dup", "23505")
                    } else {
                        null
                    }
                },
            )
        shouldThrow<SQLException> { LedgerRepository(twice.dataSource()).submit(buy, noon) }.sqlState shouldBe "23505"
        twice.starting("SELECT pg_advisory_xact_lock").size shouldBe 2
    }

    test("F-09 submit: a refused activity (zero amount) throws before any statement and the connection is closed") {
        val j = db()
        val zero = Activities.activity("K-0", ActivityType.DEPOSIT, LocalDate.of(2025, 1, 1), 0)
        val repo = LedgerRepository(j.dataSource())
        shouldThrow<ZeroAmountException> { repo.submit(zero, noon) }.code shouldBe "ZERO_AMOUNT"
        j.sent.size shouldBe 0
        j.events shouldBe listOf("close")
    }

    test("F-09 submit: an event over the size limit rolls the transaction back, after the rows were sent") {
        val j = db()
        shouldThrow<EventTooLargeException> { LedgerRepository(j.dataSource(), maxEventBytes = 100).submit(buy, noon) }
            .let { it.maxBytes shouldBe 100 }
        j.events shouldBe listOf("autoCommit=false", "rollback", "autoCommit=true", "close")
        j.starting("INSERT INTO ledger.outbox").size shouldBe 0
    }

    test("F-09 append and post: blank key and unbalanced lines are refused before a connection is opened") {
        val j = db()
        val repo = LedgerRepository(j.dataSource())
        val lines = listOf(LedgerLine("A", "CAD", Side.DEBIT, 5), LedgerLine("B", "CAD", Side.CREDIT, 5))
        shouldThrow<IllegalArgumentException> { repo.append(EntryRequest(" ", LocalDate.of(2025, 1, 1), 0, lines)) }
            .message shouldBe "idempotencyKey is blank"
        shouldThrow<UnbalancedEntryException> {
            repo.append(EntryRequest("K", LocalDate.of(2025, 1, 1), 0, lines.take(1)))
        }.difference shouldBe 5
        j.connectionsOpened shouldBe 0
    }

    test("F-09 append: one lock, entry and lines, committed; the result echoes the request and the new id") {
        val j = db()
        val lines = listOf(LedgerLine("A", "CAD", Side.DEBIT, 5), LedgerLine("B", "CAD", Side.CREDIT, 5))
        val entry = LedgerRepository(j.dataSource()).append(EntryRequest("K", LocalDate.of(2025, 1, 2), 3, lines))
        entry.sequence shouldBe ENTRY_ID
        entry.lines shouldBe lines
        entry.reversesSequence shouldBe null
        j.sent.map { it.kind } shouldBe listOf("execute", "query", "batch")
        j.sent[1].values() shouldBe listOf("K", LocalDate.of(2025, 1, 2), 3L)
        j.sent[2].batch shouldBe
            listOf(
                mapOf(1 to ENTRY_ID, 2 to 1, 3 to "A", 4 to "CAD", 5 to "DEBIT", 6 to 5L),
                mapOf(1 to ENTRY_ID, 2 to 2, 3 to "B", 4 to "CAD", 5 to "CREDIT", 6 to 5L),
            )
    }

    test("F-09 constructor: max event bytes must be 1..900 KiB") {
        val ds = db().dataSource()
        LedgerRepository(ds, 1).maxEventBytes shouldBe 1
        LedgerRepository(ds, 900 * 1024).maxEventBytes shouldBe 900 * 1024
        listOf(0, -1, 900 * 1024 + 1).forEach { shouldThrow<IllegalArgumentException> { LedgerRepository(ds, it) } }
    }
})

private fun Any?.shouldBeInstanceOf() {
    (this is SubmitOutcome.Posted) shouldBe true
}
