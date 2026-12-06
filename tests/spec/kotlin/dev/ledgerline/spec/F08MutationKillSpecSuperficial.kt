package dev.ledgerline.spec

import dev.ledgerline.calc.AcbEngine
import dev.ledgerline.calc.CaIta2026v1
import dev.ledgerline.calc.DataGapWarnings
import dev.ledgerline.calc.PoolKey
import dev.ledgerline.calc.PostedActivity
import dev.ledgerline.calc.RejectionCode
import dev.ledgerline.calc.SlOutcome
import dev.ledgerline.core.AccountType
import dev.ledgerline.core.ActivityType
import dev.ledgerline.testsupport.Activities
import dev.ledgerline.testsupport.L06Activities
import dev.ledgerline.testsupport.L18
import dev.ledgerline.testsupport.L25
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.time.LocalDate

/**
 * F-08 mutation-kill tests for the superficial-loss replay and the L-16 data-gap warnings. The window rule (30 days
 * before to 30 days after the sale's tax date, both ends inclusive) is `SL-WINDOW` in `docs/tax-model.md`, cited in
 * `tests/fixtures/l07/ita54-window.properties`; the denied share is `least(S, P, B) / S x L` (CRA TI 2004-0073011E5).
 * Every dollar figure is the pooled-average arithmetic of the engine's own definition, not a tax claim.
 */
class F08MutationKillSpecSuperficial : FunSpec({
    val rules = CaIta2026v1
    val engine = AcbEngine(rules)
    val sec = "SYN-F08"
    val share = Activities.SHARE
    val unit = rules.acbUnitsPerCent
    val sale = LocalDate.parse("2025-08-15")
    val first = LocalDate.parse("2025-01-02")

    fun buy(
        key: String,
        shares: Long,
        cents: Long,
        entry: Long,
        date: LocalDate,
    ) = L18.buy(key, sec, date, shares, cents, entry)

    fun sell(
        key: String,
        shares: Long,
        cents: Long,
        entry: Long,
        date: LocalDate = sale,
    ) = L18.sell(key, sec, date, shares, cents, entry)

    /** 10 shares for 1000.00, sold at [sale] for 500.00 (a 500.00 loss), with a 10-share buy [offset] days from it. */
    fun book(offset: Long): List<PostedActivity> =
        listOf(
            buy("b0", 10 * share, 100_000, 1, first),
            sell("s", 10 * share, 50_000, 2),
            buy("r", 10 * share, 60_000, 3, sale.plusDays(offset)),
        )

    test("F-08 SL-WINDOW: a replacement buy on day +30 or -30 denies the loss; day +31 or -31 does not") {
        for (offset in listOf(-30L, -1L, 0L, 1L, 30L)) {
            val r = engine.replaySuperficial(book(offset)).sales.single()
            // Bought on the sale day itself is inside the window too; a buy before the sale joins the pool first.
            (r.denied > 0) shouldBe true
            r.triggers.single().activityId shouldBe "act-r"
        }
        for (offset in listOf(-31L, 31L, 90L)) {
            val r = engine.replaySuperficial(book(offset)).sales.single()
            r.denied shouldBe 0
            r.outcome shouldBe SlOutcome.NONE
            r.triggers.shouldBeEmpty()
        }
    }

    test("F-08 SL-WINDOW: DATE-BASIS decides the window, so a settlement date moves a buy in or out of it") {
        fun withSettlement(
            p: PostedActivity,
            on: LocalDate,
        ) = L06Activities.posted(p.activity.copy(settlementDate = on), p.entryId)
        // Trades 31 days after the sale (outside by trade date) but settles on day +30: inside.
        val settlesIn = book(31).let { listOf(it[0], it[1], withSettlement(it[2], sale.plusDays(30))) }
        engine.replaySuperficial(settlesIn).sales.single().denied shouldBe 500_00L * unit
        // Trades 10 days after the sale but settles on day +31: outside.
        val settlesOut = book(10).let { listOf(it[0], it[1], withSettlement(it[2], sale.plusDays(31))) }
        engine.replaySuperficial(settlesOut).sales.single().denied shouldBe 0
        // A sale that settles later moves its own window: the buy at +31 from the trade date is +29 from settlement.
        val saleSettlesLate = book(31).let { listOf(it[0], withSettlement(it[1], sale.plusDays(2)), it[2]) }
        val r = engine.replaySuperficial(saleSettlesLate).sales.single()
        r.taxDate shouldBe sale.plusDays(2)
        r.denied shouldBe 500_00L * unit
    }

    test("F-08 SL: a full loss is denied in full, added back to the replacement pool, with exact result fields") {
        val replay = engine.replaySuperficial(book(10))
        val r = replay.sales.single()
        val loss = 500_00L * unit
        r.activityId shouldBe "act-s"
        r.taxDate shouldBe sale
        r.gainBeforeRule shouldBe -loss
        r.denied shouldBe loss
        r.reportedGain shouldBe 0
        r.outcome shouldBe SlOutcome.ADDED_TO_ACB
        r.triggers.single().shares shouldBe 10 * share
        r.triggers.single().accountType shouldBe AccountType.NON_REGISTERED
        r.ruleIds shouldBe
            setOf(
                "SL-DEFINITION", "SL-WINDOW", "SL-IDENTICAL", "SL-HELD-END", "SL-PARTIAL",
                "SL-ADDBACK-TARGET", "SL-ADDBACK-TIMING",
            )
        r.reason shouldContain "Superficial loss on act-s"
        r.reason shouldContain "added to ACB $loss, permanently lost 0"
        r.reason shouldContain "act-r (NON_REGISTERED, 10000000)"
        val pool = replay.pools.getValue(PoolKey(Activities.TAXPAYER, sec))
        pool.shares shouldBe 10 * share
        pool.totalAcb shouldBe 600_00L * unit + loss
        val addBack = pool.history.last()
        addBack.sharesDelta shouldBe 0
        addBack.acbDelta shouldBe loss
        addBack.ruleIds shouldBe setOf("SL-ADDBACK-TARGET", "SL-ADDBACK-TIMING")
        addBack.ruleAmounts shouldBe mapOf("SL-ADDBACK-TARGET" to loss)
        addBack.taxDate shouldBe sale.plusDays(10)
        addBack.activityId shouldBe "act-s"
        addBack.entryId shouldBe 2
        replay.ruleSetId shouldBe "CA-ITA-2026.1"
        replay.rejections.shouldBeEmpty()
    }

    test("F-08 SL: add-back for a buy before the sale is applied at the sale, after it at the buy") {
        // Replacement 5 days BEFORE the sale: the pool already holds 20 shares; sell 10 of them.
        val before = engine.replaySuperficial(book(-5)).pools.getValue(PoolKey(Activities.TAXPAYER, sec))
        before.history.last().ruleIds shouldBe setOf("SL-ADDBACK-TARGET", "SL-ADDBACK-TIMING")
        before.history.last().entryId shouldBe 2
        before.shares shouldBe 10 * share
    }

    test(
        "F-08 SL-PARTIAL: only the matched share of the sale is denied; the rest is reported and the outcome is added",
    ) {
        val book =
            listOf(
                buy("b0", 10 * share, 100_000, 1, first),
                sell("s", 10 * share, 50_000, 2),
                buy("r", 4 * share, 24_000, 3, sale.plusDays(3)),
            )
        val r = engine.replaySuperficial(book).sales.single()
        val loss = 500_00L * unit
        r.denied shouldBe loss * 4 / 10
        r.reportedGain shouldBe -loss + r.denied
        r.outcome shouldBe SlOutcome.ADDED_TO_ACB
        r.triggers.single().shares shouldBe 4 * share
        r.reason shouldContain "added to ACB ${r.denied}, permanently lost 0"
    }

    test("F-08 SL-HELD-END: shares not held at the end of the window limit the denial") {
        // Sell all 10, buy 10 in window, then sell those 10 inside the window too: nothing held at the end.
        val book =
            listOf(
                buy("b0", 10 * share, 100_000, 1, first),
                sell("s", 10 * share, 50_000, 2),
                buy("r", 10 * share, 60_000, 3, sale.plusDays(5)),
                sell("s2", 10 * share, 60_000, 4, sale.plusDays(20)),
            )
        val r = engine.replaySuperficial(book).sales.first { it.activityId == "act-s" }
        r.denied shouldBe 0
        // The same but selling only 4 of the 10: B = 6 is not the limit (S = 10 > P = 10 > B = 6), so 6/10 is denied.
        val partial = book.dropLast(1) + sell("s2", 4 * share, 24_000, 4, sale.plusDays(20))
        val p = engine.replaySuperficial(partial).sales.first { it.activityId == "act-s" }
        p.denied shouldBe 500_00L * unit * 6 / 10
        p.triggers.single().shares shouldBe 6 * share
    }

    test("F-08 SL: a gain, or a loss with no replacement, is never flagged and says why") {
        val gain =
            listOf(buy("b0", 10 * share, 100_000, 1, first), sell("s", 10 * share, 150_000, 2), book(5)[2])
        val g = engine.replaySuperficial(gain).sales.single()
        g.denied shouldBe 0
        g.outcome shouldBe SlOutcome.NONE
        g.reason shouldContain "a gain is never flagged"
        g.ruleIds shouldBe setOf("SL-DEFINITION", "SL-WINDOW", "SL-IDENTICAL", "SL-HELD-END")
        val none = engine.replaySuperficial(book(60)).sales.single()
        none.reason shouldBe "No superficial loss"
        none.reason shouldNotContain "gain"
        // A zero gain is a gain for this purpose: nothing to deny.
        val flat = listOf(buy("b0", 10 * share, 100_000, 1, first), sell("s", 10 * share, 100_000, 2), book(5)[2])
        engine.replaySuperficial(flat).sales.single().denied shouldBe 0
    }

    test("F-08 SL-REGISTERED: a replacement bought in a TFSA denies the loss and it is permanently lost") {
        val tfsa =
            L06Activities.trade(
                "r-tfsa", ActivityType.BUY, sale.plusDays(7), sec, 10 * share, 60_000, 0, 3,
                accountId = L06Activities.TFSA, accountType = AccountType.TFSA,
            )
        val replay =
            engine.replaySuperficial(
                listOf(buy("b0", 10 * share, 100_000, 1, first), sell("s", 10 * share, 50_000, 2), tfsa),
            )
        val r = replay.sales.single()
        r.denied shouldBe 500_00L * unit
        r.outcome shouldBe SlOutcome.PERMANENTLY_LOST
        r.triggers.single().accountType shouldBe AccountType.TFSA
        ("SL-REGISTERED" in r.ruleIds) shouldBe true
        ("SL-ADDBACK-TARGET" in r.ruleIds) shouldBe false
        r.reason shouldContain "permanently lost ${500_00L * unit}"
        replay.pools.getValue(PoolKey(Activities.TAXPAYER, sec)).history.none {
            "SL-ADDBACK-TARGET" in it.ruleIds
        } shouldBe true
    }

    test("F-08 SL: another taxpayer's or another security's buy in the window is not a replacement") {
        val other =
            L06Activities.trade(
                "r-other-tp", ActivityType.BUY, sale.plusDays(3), sec, 10 * share, 60_000, 0, 3,
                taxpayerId = "TP-0002", accountId = "TP-0002-NR1",
            )
        val otherSec = L18.buy("r-other-sec", "SYN-OTHER", sale.plusDays(3), 10 * share, 60_000, 4)
        val base = listOf(buy("b0", 10 * share, 100_000, 1, first), sell("s", 10 * share, 50_000, 2))
        engine.replaySuperficial(base + other + otherSec).sales.single().denied shouldBe 0
    }

    test("F-08 SL: one replacement buy is matched to one sale, the earliest first") {
        val book =
            listOf(
                buy("b0", 20 * share, 200_000, 1, first),
                sell("s1", 10 * share, 50_000, 2, sale),
                sell("s2", 10 * share, 50_000, 3, sale.plusDays(1)),
                buy("r", 10 * share, 60_000, 4, sale.plusDays(5)),
            )
        val sales = engine.replaySuperficial(book).sales
        val s1 = sales.first { it.activityId == "act-s1" }
        val s2 = sales.first { it.activityId == "act-s2" }
        s1.triggers.single().shares shouldBe 10 * share
        (s1.denied > 0) shouldBe true
        s2.triggers.shouldBeEmpty()
        s2.denied shouldBe 0
        (sales.sumOf { s -> s.triggers.sumOf { it.shares } } <= 10 * share) shouldBe true
    }

    test("F-08 SL: a rejected oversell produces no sale result and its shares never count as held") {
        val book =
            listOf(buy("b0", 5 * share, 50_000, 1, first), sell("s-over", 6 * share, 10_000, 2), book(3)[2])
        val replay = engine.replaySuperficial(book)
        replay.sales.shouldBeEmpty()
        replay.rejections.single().code shouldBe RejectionCode.INSUFFICIENT_SHARES
        replay.rejections.single().idempotencyKey shouldBe "s-over"
    }

    test("F-08 SL replay: the output hash is stable for the same book and changes with any input") {
        val a = engine.replaySuperficial(book(10))
        engine.replaySuperficial(book(10).reversed()).outputHash shouldBe a.outputHash
        a.outputHash.length shouldBe 64
        val seen = mutableSetOf(a.outputHash)
        seen += engine.replaySuperficial(book(40)).outputHash // no denial
        seen += engine.replaySuperficial(book(11)).outputHash // add-back lands on another date
        seen += engine.replaySuperficial(book(10).dropLast(1)).outputHash // no replacement
        seen +=
            engine.replaySuperficial(
                book(10).map {
                    L06Activities.posted(it.activity.copy(amountMinor = it.activity.amountMinor + 1), it.entryId)
                },
            ).outputHash
        seen.size shouldBe 5
    }

    // ---- DataGapWarnings (L-16) ----

    val tp = Activities.TAXPAYER
    val key = PoolKey(tp, sec)

    fun transfer(
        k: String,
        entry: Long,
        security: String = sec,
        accountType: AccountType = AccountType.NON_REGISTERED,
        taxpayerId: String = tp,
    ): PostedActivity {
        val a = L18.transferIn(k, security, sale, 3 * share, entry).activity
        return L06Activities.posted(a.copy(accountType = accountType, taxpayerId = taxpayerId), entry)
    }

    fun detect(
        acts: List<PostedActivity>,
        e: AcbEngine = engine,
    ) = DataGapWarnings.detect(acts, e.replay(acts))

    test("F-08 DataGap: transfers with no cost give one sorted, zero-amount reason per security") {
        val acts = listOf(transfer("t3", 30), transfer("t1", 10), transfer("t2", 20))
        val reasons = detect(acts).getValue(key)
        val r = reasons.single()
        r.ruleId shouldBe "DATA-GAP-TRANSFER-NO-COST"
        r.entryIds shouldBe listOf(10L, 20L, 30L)
        r.amountMinor shouldBe 0
        r.text shouldBe "shares arrived with no cost basis in the file"
        detect(acts.reversed()) shouldBe detect(acts)
    }

    test("F-08 DataGap: registered, other-taxpayer and other-security transfers are separated or ignored") {
        detect(listOf(transfer("t-reg", 1, accountType = AccountType.TFSA))).isEmpty() shouldBe true
        val mixed =
            listOf(transfer("t1", 1), transfer("t1", 2, taxpayerId = "TP-0002"), transfer("t9", 3, security = "SYN-B"))
        val result = detect(mixed)
        result.getValue(key).single().entryIds shouldBe listOf(1L)
        result.getValue(PoolKey("TP-0002", sec)).single().entryIds shouldBe listOf(2L)
        result.getValue(PoolKey(tp, "SYN-B")).single().entryIds shouldBe listOf(3L)
        result.size shouldBe 3
    }

    test(
        "F-08 DataGap: an oversell is reported against its own entry only, even when another taxpayer reuses the key",
    ) {
        val acts =
            listOf(
                buy("b", 2 * share, 2_000, 1, first),
                sell("same-key", 5 * share, 1_000, 2),
                // Same idempotency key and security under another taxpayer, which holds enough shares.
                L06Activities.trade(
                    "b-other", ActivityType.BUY, first, sec, 9 * share, 9_000, 0, 5,
                    taxpayerId = "TP-0002", accountId = "TP-0002-NR1",
                ),
                L06Activities.trade(
                    "same-key", ActivityType.SELL, sale, sec, 1 * share, 900, 0, 6,
                    taxpayerId = "TP-0002", accountId = "TP-0002-NR1",
                ),
            )
        val result = detect(acts)
        val r = result.getValue(key).single()
        r.ruleId shouldBe "DATA-GAP-OVERSELL"
        r.entryIds shouldBe listOf(2L)
        r.text shouldBe "a sale exceeds the shares the file shows as held"
        r.amountMinor shouldBe 0
        result.containsKey(PoolKey("TP-0002", sec)) shouldBe false
    }

    test("F-08 DataGap: a USD buy with no Bank of Canada rate is an FX-RATE-MISSING reason, not an oversell") {
        val fx = L25.cache()
        val fxEngine = AcbEngine(rules, fx)
        val noRate = L25.usdBuy("u", sec, LocalDate.parse("2025-05-01"), 2 * share, 1_000, 5)
        val ok = L25.usdBuy("u-ok", sec, LocalDate.parse("2025-03-04"), 2 * share, 1_000, 6)
        val result = detect(listOf(noRate, ok), fxEngine)
        val r = result.getValue(key).single()
        r.ruleId shouldBe "FX-RATE-MISSING"
        r.entryIds shouldBe listOf(5L)
        r.text shouldBe "no Bank of Canada USD/CAD rate exists for the trade date; the activity was rejected"
        r.amountMinor shouldBe 0
    }

    test("F-08 DataGap: no gaps, no warnings") {
        detect(listOf(buy("b", share, 100, 1, first), sell("s", share, 120, 2))).isEmpty() shouldBe true
    }
})
