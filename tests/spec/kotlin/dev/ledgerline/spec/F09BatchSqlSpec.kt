package dev.ledgerline.spec

import dev.ledgerline.core.Activity
import dev.ledgerline.core.ActivityType
import dev.ledgerline.ledger.BatchResult
import dev.ledgerline.ledger.LedgerRepository
import dev.ledgerline.ledger.PayloadHash
import dev.ledgerline.ledger.SubmitOutcome
import dev.ledgerline.ledger.ZeroAmountException
import dev.ledgerline.ledger.outbox.EventTooLargeException
import dev.ledgerline.testsupport.Activities
import dev.ledgerline.testsupport.FakeLedgerJdbc
import dev.ledgerline.testsupport.Sent
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.sql.SQLException
import java.time.Instant
import java.time.LocalDate

private const val STORED =
    "SELECT idempotency_key, activity_id, entry_id, payload_hash FROM ledger.activity " +
        "WHERE idempotency_key = ANY (?)"
private val day = LocalDate.of(2025, 5, 6)

/**
 * F-09 kill tests for `BatchSubmit` (through `LedgerRepository.submitAll`): the SQL it sends, the outcomes, the
 * fallback.
 */
class F09BatchSqlSpec : FunSpec({

    afterEach { FakeLedgerJdbc.assertNoLeaksAndReset() }

    fun dep(
        key: String,
        amount: Long = 100,
        seq: Long = 0,
    ) = Activities.activity(key, ActivityType.DEPOSIT, day, amount, sourceSeq = seq)

    /**
     * Answers the stored-hash lookup from [stored] (key to activity id, entry id, hash) and numbers new entries from
     * 500.
     */
    fun fake(
        stored: Map<String, Triple<String, Long, String>> = emptyMap(),
        failOn: (Sent) -> SQLException? = { null },
    ) = FakeLedgerJdbc(
        respond = { s ->
            when {
                s.sql == STORED ->
                    ((s.params.getValue(1) as Pair<*, *>).second as List<*>).mapNotNull { k ->
                        stored[k]?.let { listOf(k, it.first, it.second, it.third) }
                    }
                s.sql.contains("RETURNING idempotency_key, entry_id") ->
                    s.params.entries.filter { (p, _) -> p % 3 == 1 }.sortedBy { it.key }
                        .mapIndexed { i, (_, k) -> listOf(k, 500L + i) }
                s.sql.startsWith("INSERT INTO ledger.entry") -> listOf(listOf(900L))
                else -> null
            }
        },
        failOn = failOn,
    )

    test(
        "F-09 submitAll: one lock, one key lookup, one multi-row entry insert, then line, activity, outbox batches",
    ) {
        val rows = listOf(dep("B-1", 100, 1), dep("B-2", 200, 2))
        val j = fake()
        val out = LedgerRepository(j.dataSource()).submitAll(rows, Instant.parse("2025-01-01T00:00:00Z"))
        val posted = out.map { (it as BatchResult.Done).outcome as SubmitOutcome.Posted }
        posted.map { it.entryId } shouldBe listOf(500L, 501L)
        j.sent.map { it.kind } shouldBe listOf("execute", "query", "query", "batch", "batch", "batch")
        j.sent[1].sql shouldBe STORED
        j.sent[1].params shouldBe mapOf(1 to Pair("array", listOf("B-1", "B-2")))
        j.sent[2].sql shouldBe
            "INSERT INTO ledger.entry (idempotency_key, effective_date, source_seq) VALUES (?, ?, ?), (?, ?, ?) " +
            "RETURNING idempotency_key, entry_id"
        j.sent[2].values() shouldBe listOf("B-1", day, 1L, "B-2", day, 2L)
        j.sent[3].batch.map { it[1] } shouldBe listOf(500L, 500L, 501L, 501L)
        j.sent[3].batch.map { it[2] } shouldBe listOf(1, 2, 1, 2)
        val lines = rows.flatMap { dev.ledgerline.ledger.Posting.linesFor(it) }
        j.sent[3].batch.map { it[3] } shouldBe lines.map { it.account }
        j.sent[3].batch.map { it[4] } shouldBe lines.map { it.unit }
        j.sent[3].batch.map { it[5] } shouldBe lines.map { it.side.name }
        j.sent[3].batch.map { it[6] } shouldBe lines.map { it.amount }
        j.sent[4].batch.map { it[3] } shouldBe listOf("B-1", "B-2")
        j.sent[4].batch.map { it[2] } shouldBe listOf(500L, 501L)
        j.sent[4].batch.map { it[4] } shouldBe listOf(PayloadHash.of(rows[0]), PayloadHash.of(rows[1]))
        j.sent[5].batch.map { it[1] } shouldBe listOf(500L, 501L)
        j.sent[5].batch.map { it[3] } shouldBe listOf("ACTIVITY_POSTED", "ACTIVITY_POSTED")
        j.sent[5].batch.map { it[2] } shouldBe j.sent[4].batch.map { it[1] }
        j.events shouldBe listOf("autoCommit=false", "commit", "autoCommit=true", "close")
    }

    test(
        "F-09 submitAll: stored keys are Duplicate or Mismatch; repeats inside the chunk follow the first",
    ) {
        val known = dep("OLD", 100)
        val rows =
            listOf(
                dep("NEW", 1),
                known,
                known.copy(amountMinor = 999),
                dep("NEW", 1),
                dep("NEW", 2),
                dep("NEW2", 3),
            )
        val j = fake(stored = mapOf("OLD" to Triple("act-old", 7L, PayloadHash.of(known))))
        val out =
            LedgerRepository(
                j.dataSource(),
            ).submitAll(rows, Instant.EPOCH).map { (it as BatchResult.Done).outcome }
        val first = out[0] as SubmitOutcome.Posted
        out[1] shouldBe SubmitOutcome.Duplicate("act-old", 7L)
        out[2] shouldBe SubmitOutcome.Mismatch
        out[3] shouldBe SubmitOutcome.Duplicate(first.activityId, first.entryId)
        out[4] shouldBe SubmitOutcome.Mismatch
        (out[5] as SubmitOutcome.Posted).entryId shouldBe 501L
        // Only the two new keys were inserted.
        j.sent[2].values() shouldBe listOf("NEW", day, 0L, "NEW2", day, 0L)
    }

    test(
        "F-09 submitAll: only duplicates insert nothing; an empty list sends nothing",
    ) {
        val known = dep("OLD", 100)
        val j = fake(stored = mapOf("OLD" to Triple("a", 1L, PayloadHash.of(known))))
        LedgerRepository(j.dataSource()).submitAll(listOf(known), Instant.EPOCH)
        j.sent.map { it.kind } shouldBe listOf("execute", "query")
        val none = fake()
        LedgerRepository(none.dataSource()).submitAll(emptyList(), Instant.EPOCH) shouldBe emptyList()
        none.sent.size shouldBe 0
    }

    test(
        "F-09 submitAll: a zero-amount row is Refused in its own slot, the others post",
    ) {
        val rows = listOf(dep("Z-1", 5), dep("Z-0", 0), dep("Z-2", 6))
        val j = fake()
        val out = LedgerRepository(j.dataSource()).submitAll(rows, Instant.EPOCH)
        out[0].shouldBeInstanceOf<BatchResult.Done>()
        (out[1] as BatchResult.Refused).cause.shouldBeInstanceOf<ZeroAmountException>()
        out[2].shouldBeInstanceOf<BatchResult.Done>()
        j.sent[2].values() shouldBe listOf("Z-1", day, 0L, "Z-2", day, 0L)

        val onlyZero = fake()
        LedgerRepository(onlyZero.dataSource()).submitAll(listOf(dep("Z-0", 0)), Instant.EPOCH)
            .single().shouldBeInstanceOf<BatchResult.Refused>()
        onlyZero.sent.size shouldBe 0
    }

    test(
        "F-09 submitAll: a database error rolls the chunk back and redoes each row on its own, with the same outcomes",
    ) {
        var failures = 0
        val j =
            fake(failOn = { s ->
                val multiRow = s.sql.startsWith("INSERT INTO ledger.entry") && s.sql.contains("RETURNING idempotency")
                if (multiRow && failures++ == 0) {
                    SQLException("chunk failed", "40001")
                } else {
                    null
                }
            })
        val out = LedgerRepository(j.dataSource()).submitAll(listOf(dep("R-1"), dep("R-2")), Instant.EPOCH)
        out.map { ((it as BatchResult.Done).outcome as SubmitOutcome.Posted).entryId } shouldBe listOf(900L, 900L)
        j.events.take(3) shouldBe listOf("autoCommit=false", "rollback", "autoCommit=true")
        val singleRow = "INSERT INTO ledger.entry (idempotency_key, effective_date, source_seq) VALUES (?, ?, ?)"
        j.starting(singleRow).size shouldBe 3
        j.events.count { it == "commit" } shouldBe 2
    }

    test("F-09 submitAll: one oversized event sends the chunk to row-by-row, and only that row is Refused") {
        val big = Activities.activity("BIG", ActivityType.DEPOSIT, day, 1).copy(description = "x".repeat(2_000))
        val j = fake()
        val out =
            LedgerRepository(
                j.dataSource(),
                maxEventBytes = 1_500,
            ).submitAll(listOf(dep("SMALL-1"), big, dep("SMALL-2")), Instant.EPOCH)
        out[0].shouldBeInstanceOf<BatchResult.Done>()
        (out[1] as BatchResult.Refused).cause.shouldBeInstanceOf<EventTooLargeException>()
        out[2].shouldBeInstanceOf<BatchResult.Done>()
        j.events.count { it == "rollback" } shouldBe 2
        j.events.count { it == "commit" } shouldBe 2
    }

    test("F-09 submitAll: chunks of 500 rows, one transaction each") {
        val rows: List<Activity> = (1..501).map { dep("C-$it") }
        val j = fake()
        val out = LedgerRepository(j.dataSource()).submitAll(rows, Instant.EPOCH)
        out.size shouldBe 501
        j.events.count { it == "commit" } shouldBe 2
        j.starting("SELECT pg_advisory_xact_lock").size shouldBe 2
        (j.starting("INSERT INTO ledger.entry")[0].params.size) shouldBe 1500
        (j.starting("INSERT INTO ledger.entry")[1].params.size) shouldBe 3
    }
})
