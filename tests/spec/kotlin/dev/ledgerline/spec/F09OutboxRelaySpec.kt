package dev.ledgerline.spec

import dev.ledgerline.ledger.outbox.DrainResult
import dev.ledgerline.ledger.outbox.OutboxRelay
import dev.ledgerline.testsupport.FakeLedgerJdbc
import dev.ledgerline.testsupport.Sent
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.apache.kafka.clients.producer.MockProducer
import org.apache.kafka.clients.producer.Producer
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.clients.producer.RecordMetadata
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.errors.RecordTooLargeException
import org.apache.kafka.common.serialization.ByteArraySerializer
import org.apache.kafka.common.serialization.StringSerializer
import java.sql.SQLException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Future

private const val PENDING = "SELECT o.outbox_id, o.entry_id, o.activity_id, o.taxpayer_id, o.payload"
private const val RECORD_DELIVERY =
    "INSERT INTO ledger.outbox_delivery (outbox_id, topic, kafka_partition, kafka_offset)"
private const val RECORD_PARKED = "INSERT INTO ledger.outbox_parked (outbox_id, taxpayer_id, reason_code, detail)"

/**
 * F-09 kill tests for `OutboxRelay` and `OutboxStore` without Docker: the JDBC double answers the pending query and
 * records the delivery and parked inserts; Kafka's `MockProducer` (or a small wrapper that fails chosen sends) plays the
 * broker. Covers what is sent (key, header, value), in which order, what is recorded, and what is parked and why.
 */
class F09OutboxRelaySpec : FunSpec({

    afterEach { FakeLedgerJdbc.assertNoLeaksAndReset() }

    fun body(
        id: Long,
        taxpayer: String,
    ) = """{"eventType":"ACTIVITY_POSTED","taxpayerId":"$taxpayer","idempotencyKey":"K-$id",""" +
        """"entryId":$id,"sequence":$id}"""

    /** A pending row: outbox id, entry id, activity id, taxpayer, payload, message key taxpayer. */
    fun row(
        id: Long,
        taxpayer: String?,
        payload: String? = taxpayer?.let { body(id, it) },
    ): List<Any?> = listOf(id, id + 1000, "act-$id", taxpayer, payload, taxpayer)

    class Pending(vararg val batches: List<List<Any?>>) {
        var call = 0
        val queries = mutableListOf<Sent>()
        val db =
            FakeLedgerJdbc(respond = { s ->
                if (s.sql.startsWith(PENDING)) {
                    queries += s
                    batches.getOrElse(call++) { emptyList() }
                } else {
                    null
                }
            })
    }

    fun mock() = MockProducer(true, StringSerializer(), ByteArraySerializer())

    /**
     * A producer that fails the send of the given outbox ids (as the broker would) and acknowledges everything else.
     */
    class Flaky(private val delegate: MockProducer<String, ByteArray>, private val failing: Map<String, Throwable>) :
        Producer<String, ByteArray> by delegate {
        val attempted = mutableListOf<String>()

        override fun send(record: ProducerRecord<String, ByteArray>): Future<RecordMetadata> {
            val id = String(record.headers().lastHeader("eventId").value())
            attempted += id
            return failing[id]?.let { CompletableFuture<RecordMetadata>().also { f -> f.completeExceptionally(it) } }
                ?: delegate.send(record)
        }
    }

    test("F-09 relay: sends key, eventId header and value (eventId first) to the topic; records one delivery per ack") {
        val p = Pending(listOf(row(1, "TP-A"), row(2, "TP-B"), row(3, "TP-A")))
        val producer = mock()
        val relay = OutboxRelay(p.db.dataSource(), producer, topic = "t.test")
        relay.drainOnce() shouldBe DrainResult(published = 3, failed = 0, parked = 0)
        producer.history().map { it.topic() } shouldBe listOf("t.test", "t.test", "t.test")
        // Rounds: one event per taxpayer per round (TP-A, TP-B), then TP-A's second.
        producer.history().map { it.key() } shouldBe listOf("TP-A", "TP-B", "TP-A")
        producer.history().map { String(it.headers().lastHeader("eventId").value()) } shouldBe listOf("1", "2", "3")
        String(producer.history()[0].value()) shouldBe
            """{"eventId":1,"eventType":"ACTIVITY_POSTED","taxpayerId":"TP-A","idempotencyKey":"K-1",""" +
            """"entryId":1,"sequence":1}"""
        val deliveries = p.db.sent.single { it.sql.startsWith(RECORD_DELIVERY) }
        deliveries.sql shouldContain "ON CONFLICT (outbox_id) DO NOTHING"
        deliveries.batch.map { it[1] } shouldBe listOf(1L, 2L, 3L)
        deliveries.batch.map { it[2] } shouldBe List(3) { "t.test" }
        deliveries.batch.map { it[3] } shouldBe listOf(0, 0, 0)
        deliveries.batch.map { it[4] } shouldBe listOf(0L, 1L, 2L)
        p.db.sent.count { it.sql.startsWith(RECORD_PARKED) } shouldBe 0
        p.db.events shouldBe listOf("close", "autoCommit=false", "commit", "autoCommit=true", "close")
    }

    test(
        "F-09 relay: the pending query binds the delivered prefix and batch size; the prefix advances",
    ) {
        val p = Pending(listOf(row(5, "TP-A"), row(6, "TP-A")), listOf(row(7, "TP-A")))
        val relay = OutboxRelay(p.db.dataSource(), mock())
        relay.drainOnce(max = 2)
        relay.drainOnce(max = 2)
        p.queries[0].params shouldBe mapOf(1 to 0L, 2 to 2)
        p.queries[1].params shouldBe mapOf(1 to 6L, 2 to 2)
        shouldThrow<IllegalArgumentException> { relay.drainOnce(0) }.message shouldBe "max must be positive: 0"
        shouldThrow<IllegalArgumentException> { relay.drainOnce(-1) }
    }

    test("F-09 relay: nothing pending is an empty result and writes nothing; the default max is 500") {
        val p = Pending()
        OutboxRelay(p.db.dataSource(), mock()).drainOnce() shouldBe DrainResult(0, 0)
        p.queries.single().params shouldBe mapOf(1 to 0L, 2 to 500)
        p.db.sent.size shouldBe 1
    }

    test(
        "F-09 relay: a failed send stops that taxpayer for the drain, counts failed, records only acks",
    ) {
        val p =
            Pending(
                listOf(row(1, "TP-A"), row(2, "TP-B"), row(3, "TP-A"), row(4, "TP-B")),
                listOf(row(1, "TP-A"), row(3, "TP-A")),
            )
        val mock = mock()
        val flaky = Flaky(mock, mapOf("1" to java.io.IOException("broker down")))
        val relay = OutboxRelay(p.db.dataSource(), flaky)
        relay.drainOnce() shouldBe DrainResult(published = 2, failed = 1, parked = 0)
        flaky.attempted shouldBe listOf("1", "2", "4")
        p.db.sent.single { it.sql.startsWith(RECORD_DELIVERY) }.batch.map { it[1] } shouldBe listOf(2L, 4L)
        relay.drainOnce()
        // The first unrecorded id (1) is the new floor: the next query starts below it.
        p.queries[1].params[1] shouldBe 0L
    }

    test(
        "F-09 relay: a broker size refusal parks the event as RECORD_TOO_LARGE and holds back its taxpayer",
    ) {
        val p = Pending(listOf(row(1, "TP-A"), row(2, "TP-A"), row(3, "TP-B")))
        val flaky = Flaky(mock(), mapOf("1" to RecordTooLargeException("too big")))
        val result = OutboxRelay(p.db.dataSource(), flaky).drainOnce()
        result shouldBe DrainResult(published = 1, failed = 0, parked = 1)
        flaky.attempted shouldBe listOf("1", "3")
        val parked = p.db.sent.single { it.sql.startsWith(RECORD_PARKED) }
        parked.batch.size shouldBe 1
        parked.batch[0].filterKeys { it <= 3 } shouldBe mapOf(1 to 1L, 2 to "TP-A", 3 to "RECORD_TOO_LARGE")
        (parked.batch[0][4] as String) shouldContain "too big"
    }

    test(
        "F-09 relay: an unreadable body is parked as PAYLOAD_UNREADABLE and later events of its taxpayer are not sent",
    ) {
        val p = Pending(listOf(row(1, "TP-A", payload = "not json"), row(2, "TP-A"), row(3, "TP-B")))
        val producer = mock()
        OutboxRelay(p.db.dataSource(), producer).drainOnce() shouldBe DrainResult(published = 1, failed = 0, parked = 1)
        producer.history().map { it.key() } shouldBe listOf("TP-B")
        val parked = p.db.sent.single { it.sql.startsWith(RECORD_PARKED) }.batch.single()
        parked[3] shouldBe "PAYLOAD_UNREADABLE"
        (parked[4] as String) shouldContain "Exception"
        (parked[4] as String).length shouldBeLessThanOrEqual 500
    }

    test("F-09 relay: a message value over the maximum is parked as EVENT_TOO_LARGE; exactly the maximum is sent") {
        val value =
            """{"eventId":1,"eventType":"ACTIVITY_POSTED","taxpayerId":"TP-A","idempotencyKey":"K-1",""" +
                """"entryId":1,"sequence":1}"""
        val size = value.toByteArray().size
        val fits = Pending(listOf(row(1, "TP-A")))
        OutboxRelay(fits.db.dataSource(), mock(), maxEventBytes = size).drainOnce() shouldBe DrainResult(1, 0, 0)
        val over = Pending(listOf(row(1, "TP-A")))
        OutboxRelay(over.db.dataSource(), mock(), maxEventBytes = size - 1).drainOnce() shouldBe DrainResult(0, 0, 1)
        val parked = over.db.sent.single { it.sql.startsWith(RECORD_PARKED) }.batch.single()
        parked[3] shouldBe "EVENT_TOO_LARGE"
        parked[4] shouldBe "message value is $size bytes; the maximum is ${size - 1}"
        shouldThrow<IllegalArgumentException> { OutboxRelay(fits.db.dataSource(), mock(), maxEventBytes = 0) }
    }

    test("F-09 relay: delivery rows hold partition and offset; a negative offset is stored as 0") {
        val p = Pending(listOf(row(1, "TP-A"), row(2, "TP-A")))
        val mock = mock()
        val meta =
            mapOf(
                "1" to RecordMetadata(TopicPartition("t", 3), 41L, 0, 0L, 0, 0),
                "2" to RecordMetadata(TopicPartition("t", 2), -1L, 0, 0L, 0, 0),
            )
        val producer =
            object : Producer<String, ByteArray> by mock {
                override fun send(record: ProducerRecord<String, ByteArray>): Future<RecordMetadata> =
                    CompletableFuture.completedFuture(
                        meta.getValue(String(record.headers().lastHeader("eventId").value())),
                    )
            }
        OutboxRelay(p.db.dataSource(), producer).drainOnce().published shouldBe 2
        val batch = p.db.sent.single { it.sql.startsWith(RECORD_DELIVERY) }.batch
        batch.map { it[3] } shouldBe listOf(3, 2)
        batch.map { it[4] } shouldBe listOf(41L, 0L)
    }

    test("F-09 relay: a database error while recording rolls back, restores auto-commit and is thrown") {
        val db =
            FakeLedgerJdbc(
                respond = { s -> if (s.sql.startsWith(PENDING)) listOf(row(1, "TP-A")) else null },
                failOn = { s -> if (s.sql.startsWith(RECORD_DELIVERY)) SQLException("down") else null },
            )
        shouldThrow<SQLException> { OutboxRelay(db.dataSource(), mock()).drainOnce() }
        db.events.takeLast(4) shouldBe listOf("autoCommit=false", "rollback", "autoCommit=true", "close")
    }

    test("F-09 relay: legacy rows (no payload) are rebuilt from the activity row, or parked as LEGACY_UNREADABLE") {
        val legacy = listOf(7L, 1007L, "act-7", null, null, null)
        val none =
            FakeLedgerJdbc(respond = { s -> if (s.sql.startsWith(PENDING)) listOf(legacy) else null })
        OutboxRelay(none.dataSource(), mock()).drainOnce() shouldBe DrainResult(0, 0, 1)
        val parked = none.sent.single { it.sql.startsWith(RECORD_PARKED) }.batch.single()
        val text = "outbox row 7 has no event payload and no activity row"
        parked shouldBe mapOf(1 to 7L, 2 to null, 3 to "LEGACY_UNREADABLE", 4 to text)
        none.sent.first { it.sql.startsWith("SELECT idempotency_key FROM ledger.activity WHERE activity_id = ?") }
            .values() shouldBe listOf("act-7")

        val at = java.time.OffsetDateTime.of(2025, 1, 1, 0, 0, 0, 0, java.time.ZoneOffset.UTC)
        val activityRow =
            listOf<Any?>(
                "act-7", 1007L, at, "TP-L", "TP-L-NR1", "NON_REGISTERED", "DEPOSIT",
                java.time.LocalDate.of(
                    2025,
                    1,
                    1,
                ),
                null,
                null, null, "CAD", 500L, 0L, null, null, null, 0L, "K-L",
            )

        fun rebuilt(row: List<Any?>) =
            FakeLedgerJdbc(respond = { s ->
                when {
                    s.sql.startsWith(PENDING) -> listOf(legacy)
                    s.sql.startsWith("SELECT idempotency_key FROM") -> listOf(listOf("K-L"))
                    s.sql.startsWith("SELECT activity_id, entry_id, recorded_at") -> listOf(row)
                    else -> null
                }
            })
        val good = rebuilt(activityRow)
        val producer = mock()
        OutboxRelay(good.dataSource(), producer).drainOnce() shouldBe DrainResult(1, 0, 0)
        producer.history().single().key() shouldBe "TP-L"
        String(producer.history().single().value()) shouldContain "\"entryId\":1007"
        String(producer.history().single().value()) shouldContain "\"activityId\":\"act-7\""

        val bad = rebuilt(activityRow.toMutableList().also { it[6] = "NOT_A_TYPE" })
        OutboxRelay(bad.dataSource(), mock()).drainOnce() shouldBe DrainResult(0, 0, 1)
        val detail = bad.sent.single { it.sql.startsWith(RECORD_PARKED) }.batch.single()
        detail[3] shouldBe "LEGACY_UNREADABLE"
        (detail[4] as String) shouldContain "activity row: java.lang.IllegalArgumentException"
    }

    test(
        "F-09 relay: a send that throws counts as failed; a size refusal thrown by send is parked",
    ) {
        fun throwing(error: Exception) =
            object : Producer<String, ByteArray> by mock() {
                override fun send(record: ProducerRecord<String, ByteArray>): Future<RecordMetadata> = throw error
            }
        val p1 = Pending(listOf(row(1, "TP-A"), row(2, "TP-B")))
        val closed = throwing(IllegalStateException("closed"))
        OutboxRelay(p1.db.dataSource(), closed).drainOnce() shouldBe DrainResult(0, 2, 0)
        p1.db.sent.count { it.sql.startsWith(RECORD_DELIVERY) } shouldBe 0
        val p2 = Pending(listOf(row(1, "TP-A")))
        val big = throwing(RecordTooLargeException("big"))
        OutboxRelay(p2.db.dataSource(), big).drainOnce() shouldBe DrainResult(0, 0, 1)
        p2.db.sent.single { it.sql.startsWith(RECORD_PARKED) }.batch.single()[3] shouldBe "RECORD_TOO_LARGE"
        val p3 = Pending(listOf(row(1, "TP-A")))
        val cancelled =
            object : Producer<String, ByteArray> by mock() {
                override fun send(record: ProducerRecord<String, ByteArray>): Future<RecordMetadata> =
                    CompletableFuture<RecordMetadata>().also { it.cancel(true) }
            }
        OutboxRelay(p3.db.dataSource(), cancelled).drainOnce() shouldBe DrainResult(0, 1, 0)
    }

    test("F-09 relay: an unreadable legacy row with a known taxpayer holds back that taxpayer's later events only") {
        val unreadable = listOf(7L, 1007L, "act-7", null, null, "TP-A")
        val p =
            FakeLedgerJdbc(respond = {
                    s ->
                if (s.sql.startsWith(PENDING)) listOf(unreadable, row(8, "TP-A"), row(9, "TP-B")) else null
            })
        val producer = mock()
        OutboxRelay(p.dataSource(), producer).drainOnce() shouldBe DrainResult(published = 1, failed = 0, parked = 1)
        producer.history().map { it.key() } shouldBe listOf("TP-B")
    }

    test("F-09 relay: the drain lock is released after each drain (another thread can drain next)") {
        val p = Pending(listOf(row(1, "TP-A")), listOf(row(2, "TP-A")))
        val relay = OutboxRelay(p.db.dataSource(), mock())
        relay.drainOnce().published shouldBe 1
        var second: DrainResult? = null
        val t = Thread { second = relay.drainOnce() }
        t.start()
        t.join(5_000)
        t.isAlive shouldBe false
        second shouldBe DrainResult(1, 0, 0)
    }

    test(
        "F-09 relay: the loop is a daemon thread, retries after send and database errors, close() ends it",
    ) {
        val flakySend = Flaky(mock(), emptyMap())
        var sendFailures = 1
        val producer =
            object : Producer<String, ByteArray> by flakySend {
                override fun send(record: ProducerRecord<String, ByteArray>): Future<RecordMetadata> =
                    if (sendFailures-- > 0) {
                        CompletableFuture<RecordMetadata>().also {
                            it.completeExceptionally(
                                java.io.IOException("down"),
                            )
                        }
                    } else {
                        flakySend.send(record)
                    }
            }
        var dbFailures = 1
        val db =
            FakeLedgerJdbc(
                respond = { s -> if (s.sql.startsWith(PENDING)) listOf(row(1, "TP-A")) else null },
                failOn = { s -> if (s.sql.startsWith(PENDING) && dbFailures-- > 0) SQLException("db down") else null },
            )
        val relay = OutboxRelay(db.dataSource(), producer)
        relay.start()
        val deadline = System.nanoTime() + 15_000_000_000L
        while (flakySend.attempted.isEmpty() && System.nanoTime() < deadline) Thread.sleep(20)
        flakySend.attempted shouldBe listOf("1")
        val worker = Thread.getAllStackTraces().keys.single { it.name == "outbox-relay" && it.isAlive }
        worker.isDaemon shouldBe true
        relay.close()
        worker.isAlive shouldBe false
    }

    test("F-09 relay: start runs a background drain loop, a second start is a no-op, stop and close end it") {
        val p = Pending(listOf(row(1, "TP-A")))
        val producer = mock()
        val relay = OutboxRelay(p.db.dataSource(), producer)
        relay.start()
        relay.start()
        val deadline = System.nanoTime() + 10_000_000_000L
        while (producer.history().isEmpty() && System.nanoTime() < deadline) Thread.sleep(20)
        producer.history().size shouldBe 1
        relay.stop()
        val queriesAtStop = p.queries.size
        Thread.sleep(300)
        p.queries.size shouldBe queriesAtStop
        Thread.getAllStackTraces().keys.count { it.name == "outbox-relay" && it.isAlive } shouldBe 0
        relay.close()
    }

    test(
        "F-09 store: events, pending ids and parked events are read by column position, with a null taxpayer kept null",
    ) {
        val db =
            FakeLedgerJdbc(respond = { s ->
                when {
                    s.sql.startsWith("SELECT o.outbox_id, COALESCE(o.event_type") ->
                        listOf(
                            listOf(1L, "ACTIVITY_POSTED", "TP-A", 11L, "K-1"),
                            listOf(2L, "ENTRY_REVERSED", "TP-B", 12L, "R-1"),
                        )
                    s.sql.startsWith(
                        "SELECT o.outbox_id FROM ledger.outbox o WHERE NOT EXISTS",
                    ) -> listOf(listOf(4L), listOf(9L))
                    s.sql.startsWith("SELECT outbox_id, taxpayer_id, reason_code, detail") ->
                        listOf(
                            listOf(4L, null, "EVENT_TOO_LARGE", "why"),
                            listOf(9L, "TP-A", "PAYLOAD_UNREADABLE", "bad"),
                        )
                    else -> null
                }
            })
        val store = dev.ledgerline.ledger.outbox.OutboxStore(db.dataSource())
        store.events().map {
                e ->
            listOf(e.eventId, e.eventType.name, e.taxpayerId, e.entryId, e.idempotencyKey)
        } shouldBe
            listOf(listOf(1L, "ACTIVITY_POSTED", "TP-A", 11L, "K-1"), listOf(2L, "ENTRY_REVERSED", "TP-B", 12L, "R-1"))
        store.pendingEventIds() shouldBe listOf(4L, 9L)
        store.parkedEvents().map { listOf(it.eventId, it.taxpayerId, it.reason.name, it.detail) } shouldBe
            listOf(listOf(4L, null, "EVENT_TOO_LARGE", "why"), listOf(9L, "TP-A", "PAYLOAD_UNREADABLE", "bad"))
        db.sent.last().sql shouldContain "ORDER BY outbox_id"
    }
})
