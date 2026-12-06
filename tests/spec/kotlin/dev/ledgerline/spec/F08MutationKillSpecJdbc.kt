package dev.ledgerline.spec

import dev.ledgerline.calc.AcbEngine
import dev.ledgerline.calc.ActivityStore
import dev.ledgerline.calc.CaIta2026v1
import dev.ledgerline.calc.PostedActivity
import dev.ledgerline.core.AccountType
import dev.ledgerline.core.Activity
import dev.ledgerline.core.ActivityType
import dev.ledgerline.core.Currency
import dev.ledgerline.testsupport.Activities
import dev.ledgerline.testsupport.L18
import dev.ledgerline.testsupport.RecordingLedger
import dev.ledgerline.testsupport.applyReversalRecompute
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.time.LocalDate

/**
 * F-08 mutation-kill tests for the two JDBC-facing calc classes, driven without Docker by a recording connection
 * (`testsupport/RecordingJdbc.kt`). They prove which values are bound at which position and that every column is
 * read into the right field. The real SQL semantics (the `NOT EXISTS` reversal filter) are covered only by the
 * Integration suite; nothing here evaluates SQL.
 */
class F08MutationKillSpecJdbc : FunSpec({
    val share = Activities.SHARE
    val tp = Activities.TAXPAYER
    val sec = "SYN-F08"

    test("F-08 ActivityStore: every column lands in its own field; nullable columns come back null") {
        val full =
            Activity(
                idempotencyKey = "k-77", taxpayerId = "TP-9", accountId = "ACC-9", accountType = AccountType.TFSA,
                activityType = ActivityType.BUY, effectiveDate = LocalDate.parse("2025-02-03"),
                settlementDate = LocalDate.parse("2025-02-05"), securityId = "SYN-Z", quantity = 7_000_000L,
                currency = Currency.USD, amountMinor = 12_345L, commissionMinor = 67L, counterCurrency = Currency.CAD,
                counterAmountMinor = 89L, description = "a description", sourceSeq = 5L,
            )
        val sparse =
            full.copy(
                idempotencyKey = "k-78", accountType = AccountType.NON_REGISTERED, activityType = ActivityType.DEPOSIT,
                settlementDate = null, securityId = null, quantity = null, currency = Currency.CAD,
                counterCurrency = null, counterAmountMinor = null, description = null, sourceSeq = 6L,
            )
        val rows = listOf(PostedActivity("act-77", 77L, full), PostedActivity("act-78", 78L, sparse))
        val ledger = RecordingLedger(rows)
        ActivityStore(ledger.dataSource()).effectiveActivities("TP-9") shouldBe rows
        ledger.leaked shouldBe emptyMap()
        ledger.opened shouldBe mapOf("connection" to 1, "statement" to 1, "resultSet" to 1)
        val q = ledger.statements.single()
        q.params shouldBe mapOf(1 to "TP-9")
        q.sql shouldContain "WHERE a.taxpayer_id = ?"
        q.sql shouldContain "ORDER BY a.entry_id"
        q.sql shouldContain "NOT EXISTS (SELECT 1 FROM ledger.reversal r WHERE r.original_entry_id = a.entry_id)"
    }

    test("F-08 ActivityStore: a taxpayer with no rows gets an empty list") {
        ActivityStore(RecordingLedger(emptyList()).dataSource()).effectiveActivities("TP-none") shouldBe emptyList()
    }

    val engine = AcbEngine(CaIta2026v1)
    val day = LocalDate.parse("2025-05-05")
    val buy = L18.buy("b", sec, day, 10 * share, 100_000, 1)
    val sell = L18.sell("s", sec, day.plusDays(1), 4 * share, 50_000, 2)

    test("F-08 ReversalRecompute: binds the reversed entry, then the three history queries, then the pool upsert") {
        val ledger = RecordingLedger(listOf(buy, sell), reversedKey = tp to sec)
        applyReversalRecompute(engine, ledger, reversedEntryId = 2, reversalEntryId = 5)
        ledger.statements shouldHaveSize 4
        // The caller's connection stays open; every statement and result set the code opened is closed again.
        ledger.leaked shouldBe mapOf("connection" to 1)
        ledger.opened["statement"] shouldBe 4
        ledger.opened["resultSet"] shouldBe 3

        val key = ledger.statements[0]
        key.sql shouldBe "SELECT taxpayer_id, security_id FROM ledger.activity WHERE entry_id = ?"
        key.params shouldBe mapOf(1 to 2L)

        // The state before the reversal: the reversed entry itself stays in, so the reversal's own effect is isolated.
        val before = ledger.statements[1]
        before.params shouldBe mapOf(1 to tp, 2 to sec, 3 to 5L, 4 to 5L, 5 to 2L)
        before.sql shouldNotContain "ledger.correction"
        before.sql shouldContain "AND r.reversal_entry_id <= ? "
        before.sql shouldContain "AND r.original_entry_id <> ?) "

        // The state after the reversal and its correction replacement (B-029).
        val after = ledger.statements[2]
        after.params shouldBe mapOf(1 to tp, 2 to sec, 3 to 5L, 4 to 5L, 5 to 5L, 6 to 5L)
        after.sql shouldContain "OR a.entry_id IN (SELECT replacement_entry_id FROM ledger.correction "
        after.sql shouldContain "WHERE reversal_entry_id = ?)"
        after.sql shouldContain "GREATEST(?, COALESCE((SELECT MAX(k.replacement_entry_id)"
        after.sql shouldNotContain "<> ?"

        val write = ledger.statements[3]
        write.executed shouldBe "update"
        write.sql shouldContain "INSERT INTO calc.pool (taxpayer_id, security_id, shares, total_acb)"
        write.sql shouldContain "VALUES (?, ?, ?, ?)"
        // 10 bought for 1000.00, 4 sold: 6 shares left holding 6/10 of the cost, in internal units.
        write.params shouldBe mapOf(1 to tp, 2 to sec, 3 to 6 * share, 4 to 600_00L * CaIta2026v1.acbUnitsPerCent)
    }

    test("F-08 ReversalRecompute: distinct entry ids reach the right positions") {
        val ledger = RecordingLedger(listOf(buy, sell), reversedKey = tp to sec)
        applyReversalRecompute(engine, ledger, reversedEntryId = 2, reversalEntryId = 9)
        ledger.statements[1].params shouldBe mapOf(1 to tp, 2 to sec, 3 to 9L, 4 to 9L, 5 to 2L)
        ledger.statements[2].params shouldBe mapOf(1 to tp, 2 to sec, 3 to 9L, 4 to 9L, 5 to 9L, 6 to 9L)
    }

    test("F-08 ReversalRecompute: an emptied pool is deleted, binding taxpayer then security") {
        val ledger = RecordingLedger(emptyList(), reversedKey = "TP-A" to "SYN-B")
        applyReversalRecompute(engine, ledger, reversedEntryId = 2, reversalEntryId = 5)
        val write = ledger.statements.last()
        write.executed shouldBe "update"
        write.sql shouldBe "DELETE FROM calc.pool WHERE taxpayer_id = ? AND security_id = ?"
        write.params shouldBe mapOf(1 to "TP-A", 2 to "SYN-B")
        ledger.leaked shouldBe mapOf("connection" to 1)
    }

    test("F-08 ReversalRecompute: a reversed entry with no security has nothing to recompute") {
        val ledger = RecordingLedger(listOf(buy), reversedKey = null)
        applyReversalRecompute(engine, ledger, reversedEntryId = 2, reversalEntryId = 5)
        ledger.statements shouldHaveSize 1
        ledger.statements.single().params shouldBe mapOf(1 to 2L)
        ledger.leaked shouldBe mapOf("connection" to 1)
    }
})
