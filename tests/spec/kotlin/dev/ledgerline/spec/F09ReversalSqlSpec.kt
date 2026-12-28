package dev.ledgerline.spec

import dev.ledgerline.core.ActivityType
import dev.ledgerline.ledger.EntryState
import dev.ledgerline.ledger.LedgerLine
import dev.ledgerline.ledger.LedgerRepository
import dev.ledgerline.ledger.PayloadHash
import dev.ledgerline.ledger.PostedEntry
import dev.ledgerline.ledger.ReversalRefusedException
import dev.ledgerline.ledger.Side
import dev.ledgerline.testsupport.Activities
import dev.ledgerline.testsupport.FakeLedgerJdbc
import dev.ledgerline.testsupport.Sent
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.LocalDate

private const val LOAD = "SELECT e.entry_id, e.idempotency_key"
private const val BY_KEY = "SELECT entry_id FROM ledger.entry WHERE idempotency_key = ?"
private const val REVERSAL_OF = "SELECT reversal_entry_id FROM ledger.reversal WHERE original_entry_id = ?"
private const val MOVES = "SELECT e.effective_date, e.source_seq"
private const val TAXPAYER_OF = "SELECT COALESCE(o.taxpayer_id"
private val date = LocalDate.of(2025, 3, 3)

/** F-09 kill tests for the reversal and correction paths of `LedgerRepository`, `EntryStore` and `ShareHoldings`. */
class F09ReversalSqlSpec : FunSpec({

    afterEach { FakeLedgerJdbc.assertNoLeaksAndReset() }

    /** Two lines of a purchase of 100 shares by `TP-0001-NR1` (5 = entry id), the second a SYS line. */
    fun buyRows(
        id: Long = 5,
        reverses: Long? = null,
    ): List<List<Any?>> =
        listOf(
            listOf(id, "K-$id", date, 9L, "TP-0001-NR1", "SEC:AAA", "DEBIT", 100L, reverses),
            listOf(id, "K-$id", date, 9L, "SYS:MARKET", "SEC:AAA", "CREDIT", 100L, reverses),
        )

    class Script(
        val entries: Map<Long, List<List<Any?>>> = mapOf(5L to buyRows()),
        val reversedBy: Map<Long, Long> = emptyMap(),
        val keyOwner: Map<String, Long> = emptyMap(),
        val moves: List<List<Any?>> = emptyList(),
        val taxpayer: String? = "TP-0001",
    ) {
        var nextId = 100L

        fun db() =
            FakeLedgerJdbc(respond = { s: Sent ->
                when {
                    s.sql.startsWith(LOAD) -> entries[s.params[1]]
                    s.sql == BY_KEY -> keyOwner[s.params[1]]?.let { listOf(listOf(it)) }
                    s.sql == REVERSAL_OF -> reversedBy[s.params[1]]?.let { listOf(listOf(it)) }
                    s.sql.startsWith(MOVES) -> moves
                    s.sql.startsWith(TAXPAYER_OF) -> taxpayer?.let { listOf(listOf(it)) }
                    s.sql.startsWith("INSERT INTO ledger.entry") -> listOf(listOf(nextId++))
                    else -> null
                }
            })
    }

    test("F-09 reverse: sends lock, key lookup, load, reversed-check, share walk, entry, swapped lines, link, outbox") {
        val s = Script()
        val j = s.db()
        val r = LedgerRepository(j.dataSource()).reverse(5, "R-1", "typo")
        r shouldBe
            PostedEntry(
                100, "R-1", date, 9,
                listOf(
                    LedgerLine("TP-0001-NR1", "SEC:AAA", Side.CREDIT, 100),
                    LedgerLine("SYS:MARKET", "SEC:AAA", Side.DEBIT, 100),
                ),
                5,
            )
        val order =
            listOf(
                "SELECT pg_advisory_xact_lock(?)", BY_KEY, LOAD, REVERSAL_OF, MOVES, "SELECT pg_advisory_xact_lock(?)",
                "INSERT INTO ledger.entry (", "INSERT INTO ledger.line (", "INSERT INTO ledger.reversal (", TAXPAYER_OF,
                "INSERT INTO ledger.outbox (",
            )
        j.sent.size shouldBe order.size
        j.sent.zip(order).forEach { (sent, prefix) -> sent.sql shouldStartWith prefix }
        j.sent[1].values() shouldBe listOf("R-1")
        j.sent[2].values() shouldBe listOf(5L)
        j.sent[3].values() shouldBe listOf(5L)
        j.sent[4].values() shouldBe listOf("TP-0001-NR1", "SEC:AAA", 5L)
        j.sent[6].values() shouldBe listOf("R-1", date, 9L)
        j.sent[7].batch shouldBe
            listOf(
                mapOf(1 to 100L, 2 to 1, 3 to "TP-0001-NR1", 4 to "SEC:AAA", 5 to "CREDIT", 6 to 100L),
                mapOf(1 to 100L, 2 to 2, 3 to "SYS:MARKET", 4 to "SEC:AAA", 5 to "DEBIT", 6 to 100L),
            )
        j.sent[8].values() shouldBe listOf(100L, 5L, "typo")
        j.sent[9].values() shouldBe listOf(5L)
        val ob = j.sent[10]
        ob.values().take(4) shouldBe listOf(100L, null, "ENTRY_REVERSED", "TP-0001")
        val body = Json.parseToJsonElement(ob.values()[4] as String).jsonObject
        body.getValue("reversesEntryId").jsonPrimitive.content shouldBe "5"
        body.getValue("reason").jsonPrimitive.content shouldBe "typo"
        body.getValue("idempotencyKey").jsonPrimitive.content shouldBe "R-1"
        body.getValue("effectiveDate").jsonPrimitive.content shouldBe "2025-03-03"
        body.getValue("sourceSeq").jsonPrimitive.content shouldBe "9"
        j.events shouldBe listOf("autoCommit=false", "commit", "autoCommit=true", "close")
    }

    test("F-09 reverse: an original with no published event (direct post) is reversed without an outbox row") {
        val j = Script(taxpayer = null).db()
        LedgerRepository(j.dataSource()).reverse(5, "R-1", "typo").sequence shouldBe 100
        j.starting("INSERT INTO ledger.outbox").size shouldBe 0
        j.starting("INSERT INTO ledger.reversal").size shouldBe 1
    }

    test(
        "F-09 reverse refusals: unknown entry, reversal of a reversal, already reversed; each rolled back",
    ) {
        val unknown = Script(entries = emptyMap()).db()
        shouldThrow<ReversalRefusedException> { LedgerRepository(unknown.dataSource()).reverse(5, "R-1", "x") }.let {
            it.code shouldBe "UNKNOWN_ENTRY"
            it.entrySequence shouldBe 5
            it.existingReversalSequence shouldBe null
        }
        unknown.events shouldBe listOf("autoCommit=false", "rollback", "autoCommit=true", "close")
        unknown.starting("INSERT").size shouldBe 0

        val ofReversal = Script(entries = mapOf(5L to buyRows(reverses = 3))).db()
        val repo = LedgerRepository(ofReversal.dataSource())
        shouldThrow<ReversalRefusedException> { repo.reverse(5, "R-1", "x") }.code shouldBe
            "REVERSAL_OF_REVERSAL"
        ofReversal.starting("INSERT").size shouldBe 0

        val again = Script(reversedBy = mapOf(5L to 9L)).db()
        shouldThrow<ReversalRefusedException> { LedgerRepository(again.dataSource()).reverse(5, "R-1", "x") }.let {
            it.code shouldBe "ALREADY_REVERSED"
            it.existingReversalSequence shouldBe 9
            it.message shouldContain "(reversed by 9)"
        }
        again.starting("INSERT").size shouldBe 0
    }

    test(
        "F-09 reverse: same key and entry returns the stored reversal; a key bound elsewhere is refused",
    ) {
        val reversalRows = listOf(listOf(9L, "R-1", date, 9L, "TP-0001-NR1", "SEC:AAA", "CREDIT", 100L, 5L))
        val same = Script(entries = mapOf(9L to reversalRows), keyOwner = mapOf("R-1" to 9L)).db()
        val got = LedgerRepository(same.dataSource()).reverse(5, "R-1", "typo")
        got.sequence shouldBe 9
        got.reversesSequence shouldBe 5
        same.starting("INSERT").size shouldBe 0
        same.events shouldBe listOf("autoCommit=false", "commit", "autoCommit=true", "close")

        val other = Script(entries = mapOf(9L to reversalRows), keyOwner = mapOf("R-1" to 9L)).db()
        shouldThrow<IllegalStateException> { LedgerRepository(other.dataSource()).reverse(6, "R-1", "typo") }
            .message shouldBe "idempotency key R-1 is already bound to a different payload (entry 9)"

        val plain = listOf(listOf(9L, "R-1", date, 9L, "A", "CAD", "DEBIT", 1L, null))
        val notReversal = Script(entries = mapOf(9L to plain), keyOwner = mapOf("R-1" to 9L)).db()
        shouldThrow<IllegalStateException> { LedgerRepository(notReversal.dataSource()).reverse(5, "R-1", "typo") }
    }

    test("F-09 reverse: blank key or reason is refused before a connection is opened") {
        val j = Script().db()
        val repo = LedgerRepository(j.dataSource())
        shouldThrow<IllegalArgumentException> { repo.reverse(5, " ", "x") }.message shouldBe "idempotencyKey is blank"
        shouldThrow<IllegalArgumentException> { repo.reverse(5, "R", "  ") }.message shouldBe "reason is blank"
        j.connectionsOpened shouldBe 0
    }

    fun move(
        d: String,
        seq: Long,
        key: String,
        side: String,
        amount: Long,
    ) = listOf<Any?>(LocalDate.parse(d), seq, key, side, amount)

    test("F-09 share walk: reversing a buy that a later sell depends on is NEGATIVE_SHARES; exactly zero is allowed") {
        // Stored (not reversed, not the original): a sell of 60 on 2025-04-01 and nothing else; removing the 100 buy
        // leaves -60.
        val short = Script(moves = listOf(move("2025-04-01", 1, "S-1", "CREDIT", 60))).db()
        shouldThrow<ReversalRefusedException> { LedgerRepository(short.dataSource()).reverse(5, "R-1", "x") }.let {
            it.code shouldBe "NEGATIVE_SHARES"
            it.entrySequence shouldBe 5
        }
        short.starting("INSERT").size shouldBe 0

        // Another buy of 60 first, then a sell of 60: held 60 then 0, never negative: allowed.
        val exact =
            Script(
                moves = listOf(move("2025-04-01", 1, "S-1", "CREDIT", 60), move("2025-03-01", 1, "B-0", "DEBIT", 60)),
            ).db()
        LedgerRepository(exact.dataSource()).reverse(5, "R-1", "x").sequence shouldBe 100

        // The same two moves in the wrong date order (sell first) would dip below zero: the walk sorts by date.
        val late =
            Script(
                moves = listOf(move("2025-02-01", 1, "S-1", "CREDIT", 60), move("2025-03-01", 1, "B-0", "DEBIT", 60)),
            ).db()
        val lateRepo = LedgerRepository(late.dataSource())
        shouldThrow<ReversalRefusedException> { lateRepo.reverse(5, "R-1", "x") }.code shouldBe
            "NEGATIVE_SHARES"

        // Same date: source sequence then key order the walk (buy B-0 seq 1 before sell seq 2).
        val seq =
            Script(
                moves = listOf(move("2025-03-03", 2, "A-1", "CREDIT", 60), move("2025-03-03", 1, "B-0", "DEBIT", 60)),
            ).db()
        LedgerRepository(seq.dataSource()).reverse(5, "R-1", "x").sequence shouldBe 100
        val key =
            Script(
                moves = listOf(move("2025-03-03", 1, "S-1", "CREDIT", 60), move("2025-03-03", 1, "B-0", "DEBIT", 60)),
            ).db()
        LedgerRepository(key.dataSource()).reverse(5, "R-1", "x").sequence shouldBe 100
        val keyBad =
            Script(
                moves = listOf(move("2025-03-03", 1, "A-1", "CREDIT", 60), move("2025-03-03", 1, "B-0", "DEBIT", 60)),
            ).db()
        shouldThrow<ReversalRefusedException> { LedgerRepository(keyBad.dataSource()).reverse(5, "R-1", "x") }
    }

    test("F-09 share walk: a replacement SELL counts as a credit, so it can make holdings negative") {
        val sell60 =
            Activities.activity(
                "K-SELL",
                ActivityType.SELL,
                date,
                6_000,
                securityId = "AAA",
                quantity = 60L,
                sourceSeq = 4,
            )
                .copy(accountId = "TP-0001-NR1")
        // Nothing else stored: the reversed buy is removed and the replacement sells 60: held -60.
        val bad = Script().db()
        shouldThrow<ReversalRefusedException> {
            LedgerRepository(bad.dataSource()).correct(5, "C-1", "x", sell60)
        }.code shouldBe
            "NEGATIVE_SHARES"
        // With 100 held by another stored buy, selling 60 leaves 40: allowed.
        val ok = Script(moves = listOf(move("2025-03-01", 1, "B-0", "DEBIT", 100))).db()
        LedgerRepository(ok.dataSource()).correct(5, "C-1", "x", sell60).replacement.sequence shouldBe 101
    }

    test("F-09 share walk: only investor-account share lines are walked, one query per account and unit") {
        val cashOnly =
            Script(entries = mapOf(5L to listOf(listOf(5L, "K-5", date, 9L, "A", "CAD", "DEBIT", 5L, null)))).db()
        LedgerRepository(cashOnly.dataSource()).reverse(5, "R-1", "x")
        cashOnly.starting(MOVES).size shouldBe 0

        val j = Script().db()
        LedgerRepository(j.dataSource()).reverse(5, "R-1", "x")
        j.starting(MOVES).size shouldBe 1
    }

    test("F-09 share walk: holdings beyond Long.MAX do not overflow the check") {
        val huge = Long.MAX_VALUE
        val j =
            Script(
                moves =
                    listOf(
                        move("2025-01-01", 1, "B-1", "DEBIT", huge),
                        move("2025-01-02", 1, "B-2", "DEBIT", huge),
                    ),
            ).db()
        LedgerRepository(j.dataSource()).reverse(5, "R-1", "x").sequence shouldBe 100
    }

    test("F-09 statusOf: unknown entry, posted, and reversed with the reversal's sequence") {
        val repo = { s: Script -> LedgerRepository(s.db().dataSource()) }
        shouldThrow<IllegalArgumentException> { repo(Script(entries = emptyMap())).statusOf(5) }.message shouldBe
            "no entry with sequence 5"
        repo(Script()).statusOf(5).let {
            it.state shouldBe EntryState.POSTED
            it.reversalSequence shouldBe null
        }
        val reversed = Script(reversedBy = mapOf(5L to 9L)).db()
        LedgerRepository(reversed.dataSource()).statusOf(5).let {
            it.state shouldBe EntryState.REVERSED
            it.reversalSequence shouldBe 9
        }
        reversed.sent.last().values() shouldBe listOf(5L)
    }

    val replacement =
        Activities.activity("K-NEW", ActivityType.BUY, date, 7_000, securityId = "AAA", quantity = 100L, sourceSeq = 4)

    test(
        "F-09 correct: reversal, replacement, correction link, activity row and both outbox events in one tx",
    ) {
        val s = Script()
        val j = s.db()
        val result = LedgerRepository(j.dataSource()).correct(5, "C-1", "wrong price", replacement)
        result.reversal.sequence shouldBe 100
        result.reversal.reversesSequence shouldBe 5
        result.replacement.sequence shouldBe 101
        result.replacement.idempotencyKey shouldBe "K-NEW"
        j.starting("INSERT INTO ledger.correction").single().values() shouldBe listOf(100L, 101L)
        j.starting("INSERT INTO ledger.correction").single().kind shouldBe "update"
        val act = j.starting("INSERT INTO ledger.activity").single().values()
        act[1] shouldBe 101L
        act[2] shouldBe "K-NEW"
        act[3] shouldBe PayloadHash.of(replacement)
        val outbox = j.starting("INSERT INTO ledger.outbox")
        outbox.map { it.values()[2] } shouldBe listOf("ENTRY_REVERSED", "ACTIVITY_POSTED")
        outbox[1].values()[0] shouldBe 101L
        outbox[1].values()[1] shouldBe act[0]
        j.events shouldBe listOf("autoCommit=false", "commit", "autoCommit=true", "close")
    }

    test(
        "F-09 correct: the replacement's moves count in the share walk",
    ) {
        // Sell of 60 depends on the 100-share buy; the replacement buys 100 again on the same date: allowed.
        val moves = listOf(move("2025-04-01", 1, "S-1", "CREDIT", 60))
        val ok = Script(moves = moves).db()
        LedgerRepository(
            ok.dataSource(),
        ).correct(5, "C-1", "x", replacement.copy(accountId = "TP-0001-NR1", securityId = "AAA"))
        // A replacement for another security leaves the sell uncovered: refused, nothing written.
        val bad = Script(moves = moves).db()
        shouldThrow<ReversalRefusedException> {
            val other = replacement.copy(accountId = "TP-0001-NR1", securityId = "ZZZ")
            LedgerRepository(bad.dataSource()).correct(5, "C-1", "x", other)
        }.code shouldBe "NEGATIVE_SHARES"
        bad.starting("INSERT").size shouldBe 0
    }

    test("F-09 correct: argument checks happen before a connection is opened") {
        val j = Script().db()
        val repo = LedgerRepository(j.dataSource())
        shouldThrow<IllegalArgumentException> {
            repo.correct(5, " ", "x", replacement)
        }.message shouldBe "idempotencyKey is blank"
        shouldThrow<IllegalArgumentException> { repo.correct(5, "C", " ", replacement) }.message shouldBe
            "reason is blank"
        shouldThrow<IllegalArgumentException> {
            repo.correct(5, "C", "x", replacement.copy(idempotencyKey = " "))
        }.message shouldBe
            "idempotencyKey is blank"
        j.connectionsOpened shouldBe 0
    }

    test(
        "F-09 correct: repeating the correction returns the stored pair; a key used for another replacement is refused",
    ) {
        val reversalRows = listOf(listOf(9L, "C-1", date, 9L, "TP-0001-NR1", "SEC:AAA", "CREDIT", 100L, 5L))
        val lines = dev.ledgerline.ledger.Posting.linesFor(replacement)
        val postedRows =
            lines.map { listOf<Any?>(11L, "K-NEW", date, 4L, it.account, it.unit, it.side.name, it.amount, null) }
        val same =
            Script(
                entries = mapOf(9L to reversalRows, 11L to postedRows),
                keyOwner = mapOf("C-1" to 9L, "K-NEW" to 11L),
            ).db()
        val got = LedgerRepository(same.dataSource()).correct(5, "C-1", "x", replacement)
        got.reversal.sequence shouldBe 9
        got.replacement.sequence shouldBe 11
        same.starting("INSERT").size shouldBe 0

        val noReplacement = Script(entries = mapOf(9L to reversalRows), keyOwner = mapOf("C-1" to 9L)).db()
        val repo = LedgerRepository(noReplacement.dataSource())
        shouldThrow<IllegalStateException> { repo.correct(5, "C-1", "x", replacement) }
            .message shouldBe "idempotency key C-1 was not used for a correction with this replacement"

        val otherDate = postedRows.map { it.toMutableList().also { r -> r[2] = date.plusDays(1) } }
        val wrongDate =
            Script(
                entries = mapOf(9L to reversalRows, 11L to otherDate),
                keyOwner = mapOf("C-1" to 9L, "K-NEW" to 11L),
            ).db()
        shouldThrow<IllegalStateException> {
            LedgerRepository(
                wrongDate.dataSource(),
            ).correct(5, "C-1", "x", replacement)
        }

        val otherLines = postedRows.map { it.toMutableList().also { r -> r[7] = 1L } }
        val wrongLines =
            Script(
                entries = mapOf(9L to reversalRows, 11L to otherLines),
                keyOwner = mapOf("C-1" to 9L, "K-NEW" to 11L),
            ).db()
        shouldThrow<IllegalStateException> {
            LedgerRepository(
                wrongLines.dataSource(),
            ).correct(5, "C-1", "x", replacement)
        }
    }
})
