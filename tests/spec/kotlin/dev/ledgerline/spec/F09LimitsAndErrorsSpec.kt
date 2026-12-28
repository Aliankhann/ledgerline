package dev.ledgerline.spec

import dev.ledgerline.core.ActivityType
import dev.ledgerline.ledger.CanonicalOrder
import dev.ledgerline.ledger.LedgerLine
import dev.ledgerline.ledger.LedgerMigrations
import dev.ledgerline.ledger.LedgerRepository
import dev.ledgerline.ledger.PostedEntry
import dev.ledgerline.ledger.Posting
import dev.ledgerline.ledger.ReversalRefusedException
import dev.ledgerline.ledger.Side
import dev.ledgerline.ledger.UnbalancedEntryException
import dev.ledgerline.ledger.ZeroAmountException
import dev.ledgerline.ledger.outbox.DrainResult
import dev.ledgerline.ledger.outbox.EventTooLargeException
import dev.ledgerline.ledger.outbox.OutboxLimits
import dev.ledgerline.testsupport.Activities
import dev.ledgerline.testsupport.FakeLedgerJdbc
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.time.Instant
import java.time.LocalDate

/** F-09 kill tests: the outbox size rule at its exact boundary, error types and migration login SQL. */
class F09LimitsAndErrorsSpec : FunSpec({

    afterEach { FakeLedgerJdbc.assertNoLeaksAndReset() }

    /**
     * The real stored body of an activity whose entry id is `Long.MAX_VALUE` and whose activity id is a UUID: the same
     * length as the worst-case body `OutboxLimits.exceeds` measures, so the boundary can be computed from outside.
     */
    fun storedBodyBytes(description: String?): Int {
        val db =
            FakeLedgerJdbc(respond = {
                    s ->
                if (s.sql.startsWith("INSERT INTO ledger.entry")) listOf(listOf(Long.MAX_VALUE)) else null
            })
        val a =
            Activities.activity(
                "K-1",
                ActivityType.DEPOSIT,
                LocalDate.of(2025, 1, 2),
                100,
            ).copy(description = description)
        LedgerRepository(db.dataSource()).submit(a, Instant.EPOCH)
        return (
            db.sent.single {
                it.sql.startsWith(
                    "INSERT INTO ledger.outbox",
                )
            }.values()[4] as String
        ).toByteArray().size
    }

    fun activity(description: String?) =
        Activities.activity("K-1", ActivityType.DEPOSIT, LocalDate.of(2025, 1, 2), 100).copy(description = description)

    test("F-09 OutboxLimits.exceeds: the event fits at stored body bytes + 31 and not one byte less") {
        val bytes = storedBodyBytes(null)
        OutboxLimits.exceeds(activity(null), bytes + 31) shouldBe false
        OutboxLimits.exceeds(activity(null), bytes + 30) shouldBe true
    }

    test("F-09 OutboxLimits.exceeds counts UTF-8 bytes: 1 for ASCII, 2, 3, and 4 for a surrogate pair") {
        val base = storedBodyBytes("")
        listOf(
            "e" to 1,
            "\u00e9" to 2,
            "\u20ac" to 3,
            "\uD83D\uDE00" to 4,
            "\u007f" to 1,
            "\u0080" to 2,
            "\u07ff" to 2,
            "\u0800" to 3,
        )
            .forEach { (text, utf8) ->
                val bytes = storedBodyBytes(text)
                (bytes - base) shouldBe utf8
                OutboxLimits.exceeds(activity(text), bytes + 31) shouldBe false
                OutboxLimits.exceeds(activity(text), bytes + 30) shouldBe true
            }
    }

    test(
        "F-09 OutboxLimits.exceeds: an unpaired surrogate counts as 3 bytes (an upper bound)",
    ) {
        val base = storedBodyBytes("")
        listOf("\uD83D", "\uDE00", "\uDE00\uD83D").forEach { text ->
            val bound = base + 3 * text.length + 31
            OutboxLimits.exceeds(activity(text), bound) shouldBe false
            OutboxLimits.exceeds(activity(text), bound - 1) shouldBe true
        }
    }

    test(
        "F-09 the size check at posting is exact: N bytes fit a maximum of N, not N - 1",
    ) {
        val bytes = storedBodyBytes(null) + 31

        fun submitWith(max: Int): FakeLedgerJdbc {
            val db =
                FakeLedgerJdbc(respond = {
                        s ->
                    if (s.sql.startsWith("INSERT INTO ledger.entry")) listOf(listOf(Long.MAX_VALUE)) else null
                })
            LedgerRepository(db.dataSource(), max).submit(activity(null), Instant.EPOCH)
            return db
        }
        submitWith(bytes).starting("INSERT INTO ledger.outbox").size shouldBe 1
        val e = shouldThrow<EventTooLargeException> { submitWith(bytes - 1) }
        (e.eventBytes to e.maxBytes) shouldBe (bytes to bytes - 1)
        e.idempotencyKey shouldBe "K-1"
    }

    fun pair(
        amount: Long,
        account: String,
    ) = listOf(LedgerLine(account, "CAD", Side.DEBIT, amount), LedgerLine("B", "CAD", Side.CREDIT, amount))

    test("F-09 Posting.requireBalanced: a line of amount 0 or a blank account or unit is refused; amount 1 is fine") {
        Posting.requireBalanced(pair(1, "A"))
        shouldThrow<IllegalArgumentException> {
            Posting.requireBalanced(pair(0, "A"))
        }.message shouldContain "line amount must be positive"
        shouldThrow<IllegalArgumentException> {
            Posting.requireBalanced(pair(1, " "))
        }.message shouldContain "blank account or unit"
        shouldThrow<IllegalArgumentException> {
            Posting.requireBalanced(listOf(LedgerLine("A", "", Side.DEBIT, 1), LedgerLine("B", "CAD", Side.CREDIT, 1)))
        }
    }

    test("F-09 CanonicalOrder.sort: date, then source sequence, then key; a reversal right after its original") {
        val d = LocalDate.of(2025, 1, 1)

        fun e(
            seq: Long,
            key: String,
            date: LocalDate = d,
            src: Long = 0,
            reverses: Long? = null,
        ) = PostedEntry(seq, key, date, src, listOf(LedgerLine("A", "CAD", Side.DEBIT, 1)), reverses)

        fun keys(entries: List<PostedEntry>) = CanonicalOrder.sort(entries).map { it.idempotencyKey }
        // Same date and source sequence: the key decides, not storage order.
        keys(listOf(e(1, "B"), e(2, "A"))) shouldBe listOf("A", "B")
        // Same date: source sequence decides before the key.
        keys(listOf(e(1, "A", src = 2), e(2, "B", src = 1))) shouldBe listOf("B", "A")
        // Date decides first.
        keys(listOf(e(1, "A", d.plusDays(1)), e(2, "B", d))) shouldBe listOf("B", "A")
        // The reversal R carries a key that sorts before its original but is placed right after it.
        val orig = e(1, "M")
        val rev = e(3, "A", reverses = 1)
        val other = e(2, "N")
        keys(listOf(rev, other, orig)) shouldBe listOf("M", "A", "N")
        // A reversal whose original is absent sorts by its own tuple.
        keys(listOf(e(5, "Z", reverses = 99), e(6, "B"))) shouldBe listOf("B", "Z")
        // Replay drops each reversed entry with its reversal, and a reversal whose original is missing.
        CanonicalOrder.forReplay(listOf(orig, rev, other, e(7, "X", reverses = 99))).map {
            it.idempotencyKey
        } shouldBe listOf("N")
    }

    test(
        "F-09 OutboxLimits.requireValid: 1 and 900 KiB are valid, 0 and one over are refused",
    ) {
        OutboxLimits.requireValid(1)
        OutboxLimits.requireValid(OutboxLimits.DEFAULT_MAX_EVENT_BYTES)
        OutboxLimits.DEFAULT_MAX_EVENT_BYTES shouldBe 900 * 1024
        listOf(0, -5, OutboxLimits.DEFAULT_MAX_EVENT_BYTES + 1).forEach {
            val e = shouldThrow<IllegalArgumentException> { OutboxLimits.requireValid(it) }
            e.message shouldContain "1..921600"
            e.message shouldContain "1048576-byte request limit"
            e.message shouldContain ": $it"
        }
    }

    test(
        "F-09 errors carry code, fields and message; DrainResult defaults",
    ) {
        EventTooLargeException("K", 12, 10).let {
            it.code shouldBe "EVENT_TOO_LARGE"
            (it.idempotencyKey to (it.eventBytes to it.maxBytes)) shouldBe ("K" to (12 to 10))
            it.message shouldBe "EVENT_TOO_LARGE: the event for K would be about 12 bytes; the maximum is 10"
        }
        ReversalRefusedException("ALREADY_REVERSED", 5, 9).message shouldBe "ALREADY_REVERSED: entry 5 (reversed by 9)"
        ReversalRefusedException("UNKNOWN_ENTRY", 5).message shouldBe "UNKNOWN_ENTRY: entry 5"
        listOf(
            ReversalRefusedException.UNKNOWN_ENTRY, ReversalRefusedException.ALREADY_REVERSED,
            ReversalRefusedException.REVERSAL_OF_REVERSAL, ReversalRefusedException.NEGATIVE_SHARES,
        ) shouldBe listOf("UNKNOWN_ENTRY", "ALREADY_REVERSED", "REVERSAL_OF_REVERSAL", "NEGATIVE_SHARES")
        val unbalanced =
            shouldThrow<UnbalancedEntryException> {
                Posting.requireBalanced(
                    listOf(LedgerLine("A", "CAD", Side.DEBIT, 7), LedgerLine("B", "CAD", Side.CREDIT, 4)),
                )
            }
        unbalanced.unit shouldBe "CAD"
        unbalanced.difference shouldBe 3
        unbalanced.code shouldBe "UNBALANCED"
        unbalanced.message shouldBe "UNBALANCED: unit CAD is off by 3 (debits minus credits)"
        ZeroAmountException("Z", ActivityType.FEE).let {
            it.code shouldBe "ZERO_AMOUNT"
            it.idempotencyKey shouldBe "Z"
            it.message shouldBe "ZERO_AMOUNT: Z is a FEE with amount 0, which posts nothing"
        }
        DrainResult(2, 1).parked shouldBe 0
        DrainResult(2, 1, 3).let { (it.published to (it.failed to it.parked)) shouldBe (2 to (1 to 3)) }
    }

    test(
        "F-09 enableAppLogin: the password is bound, never concatenated; the server-built statement is then executed",
    ) {
        val db =
            FakeLedgerJdbc(respond = {
                    s ->
                if (s.sql.startsWith(
                        "SELECT format(",
                    )
                ) {
                    listOf(listOf("ALTER ROLE ledgerline_app LOGIN PASSWORD 'p'"))
                } else {
                    null
                }
            })
        LedgerMigrations.enableAppLogin(db.dataSource(), "p'; DROP TABLE x; --")
        db.sent[0].sql shouldBe "SELECT format('ALTER ROLE %I LOGIN PASSWORD %L', ?::text, ?::text)"
        db.sent[0].values() shouldBe listOf("ledgerline_app", "p'; DROP TABLE x; --")
        db.sent[1].sql shouldBe "ALTER ROLE ledgerline_app LOGIN PASSWORD 'p'"
        db.sent[1].kind shouldBe "statement"
        db.events.last() shouldBe "close"
        shouldThrow<IllegalArgumentException> { LedgerMigrations.enableAppLogin(db.dataSource(), "") }.message shouldBe
            "the ledgerline_app password is empty"
        LedgerMigrations.APP_ROLE shouldBe "ledgerline_app"
        LedgerMigrations.LOCATION shouldBe "classpath:db/migration"
    }
})
