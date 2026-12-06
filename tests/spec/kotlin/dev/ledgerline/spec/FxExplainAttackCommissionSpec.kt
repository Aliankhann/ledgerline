package dev.ledgerline.spec

import dev.ledgerline.calc.CaIta2026v1
import dev.ledgerline.calc.Explanation
import dev.ledgerline.calc.PostedActivity
import dev.ledgerline.calc.fx.FxRateCache
import dev.ledgerline.testsupport.FxAttack
import dev.ledgerline.testsupport.L17
import dev.ledgerline.testsupport.L18
import dev.ledgerline.testsupport.L25
import dev.ledgerline.testsupport.L25.d
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * F-03 QE attack on L-26 (commission reason) and L-27 (split of a difference): subset search at 0, 1, 20 and 21 buys,
 * a commission on a buy that feeds a superficial-loss sale, an SL add-back already in the book value, rounding after a
 * partial sale, and the entries a reason cites. Expected values are structural or sums of the input commissions.
 */
class FxExplainAttackCommissionSpec : FunSpec({
    val share = L25.SHARE
    val rules = CaIta2026v1
    val fx = L25.cache()
    val sec = FxAttack.SEC
    val key = FxAttack.key
    val comId = FxAttack.COMMISSION
    val fxId = FxAttack.FX_HISTORICAL
    val slId = FxAttack.SL_ADDBACK

    fun explain(
        rows: List<PostedActivity>,
        book: Long?,
        cache: FxRateCache? = fx,
    ): Explanation = FxAttack.explain(rows, book, cache)

    fun Explanation.checkIdentities(
        rows: List<PostedActivity>,
        cache: FxRateCache? = fx,
    ) {
        FxAttack.check(this, rows, cache)
    }

    // ---------------------------------------------------------------------------------------------------------
    fun cadBuys(
        commissions: List<Long>,
        gross: Long = 200_000,
    ) = commissions.mapIndexed { i, c ->
        L18.buy("c${i + 1}", sec, d("2025-01-01").plusDays(i.toLong()), share, gross, i + 1L, commission = c)
    }

    test("FXA-3 commission subset search at 0, 1, 20 and 21 buys (owner limit: whole holding only above 20)") {
        // 0 commissions: nothing to attribute.
        val none = cadBuys(List(5) { 0L })
        val e0 = explain(none, L17.cents(none, key) - 300)
        e0.reasons.map { it.ruleId } shouldBe listOf("UNEXPLAINED")
        e0.fullyExplained shouldBe false
        // 1 buy: exact, and one cent off is not forced.
        val one = cadBuys(listOf(777L))
        val e1 = explain(one, L17.cents(one, key) - 777)
        e1.reasons.map { Triple(it.ruleId, it.entryIds, it.amountMinor) } shouldBe
            listOf(Triple(comId, listOf(1L), 777L))
        e1.fullyExplained shouldBe true
        val e1x = explain(one, L17.cents(one, key) - 776)
        e1x.reasons.map { it.ruleId } shouldBe listOf("UNEXPLAINED")
        e1x.fullyExplained shouldBe false
        // 20 buys: commissions are distinct powers of two, so exactly one subset sums to the omitted amount.
        val c20 = cadBuys(List(20) { 1L shl it })
        val picked = listOf(0, 3, 7, 19)
        val omitted = picked.sumOf { 1L shl it }
        val started = System.nanoTime()
        val e20 = explain(c20, L17.cents(c20, key) - omitted)
        val e20Ms = (System.nanoTime() - started) / 1_000_000
        e20.reasons.single().let {
            it.ruleId shouldBe comId
            it.amountMinor shouldBe omitted
            it.entryIds shouldBe picked.map { i -> i + 1L }
        }
        e20.fullyExplained shouldBe true
        // 20 buys and nothing matches: the full 2^20 search must finish in sane time and stay UNEXPLAINED.
        val miss = System.nanoTime()
        val e20x = explain(c20, L17.cents(c20, key) - omitted - 1_048_576)
        val e20xMs = (System.nanoTime() - miss) / 1_000_000
        withClue("20-buy search took ${e20Ms}ms (hit) and ${e20xMs}ms (miss)") { (e20xMs < 60_000) shouldBe true }
        e20x.reasons.map { it.ruleId } shouldBe listOf("UNEXPLAINED")
        // 21 buys: only the whole-holding sum is tried.
        val c21 = cadBuys(List(21) { 1L shl it })
        val total = (1L shl 21) - 1
        val whole = explain(c21, L17.cents(c21, key) - total)
        whole.reasons.single().let {
            it.ruleId shouldBe comId
            it.amountMinor shouldBe total
            it.entryIds shouldBe (1L..21L).toList()
        }
        whole.fullyExplained shouldBe true
        val partial = explain(c21, L17.cents(c21, key) - ((1L shl 3) + (1L shl 7)))
        partial.reasons.map { it.ruleId } shouldBe listOf("UNEXPLAINED")
        partial.fullyExplained shouldBe false
        partial.unexplainedCents shouldBe (1L shl 3) + (1L shl 7)
    }

    // ---------------------------------------------------------------------------------------------------------
    test(
        "FXA-4 a commission on a buy that feeds a superficial-loss sale ends UNEXPLAINED or exact, never a wrong split",
    ) {
        // b1's commission is inside the cost of the shares sold at a loss, so removing it also changes the denied loss.
        val rows =
            listOf(
                L18.buy("b1", sec, d("2025-02-03"), 10 * share, 100_000, 1, commission = 500),
                L18.sell("s1", sec, d("2025-03-03"), 10 * share, 20_000, 2),
                L18.buy("b3", sec, d("2025-03-10"), 5 * share, 30_000, 3),
            )
        val acb = L17.cents(rows, key)
        val omitted = listOf(500L, 400L, 250L)
        omitted.forEach { c ->
            withClue("book value $c below ACB") {
                val ex = explain(rows, acb - c, null)
                ex.checkIdentities(rows)
                val commission = ex.reasons.filter { it.ruleId == comId }
                if (commission.isEmpty()) {
                    ex.fullyExplained shouldBe false
                    ex.reasons.any { it.ruleId == "UNEXPLAINED" && it.amountMinor != 0L } shouldBe true
                }
            }
        }
        // The same book with the commission on the rebuy (which does not feed the sale's loss) is exact.
        val rebuy =
            listOf(
                L18.buy("b1", sec, d("2025-02-03"), 10 * share, 100_000, 1),
                rows[1],
                L18.buy("b3", sec, d("2025-03-10"), 5 * share, 30_000, 3, commission = 400),
            )
        val ex = explain(rebuy, L17.cents(rebuy, key) - 400, null)
        ex.reasons.filter { it.ruleId == comId }.single().amountMinor shouldBe 400L
        ex.checkIdentities(rebuy)
    }

    // ---------------------------------------------------------------------------------------------------------
    test("FXA-5 L-26 AC1: a small SL add-back already in the book value must not hide a commission-only difference") {
        // Loss 1000 cents, 5 of 10 shares rebought: 500 denied and added back. The broker includes the add-back
        // (its book value is the engine's ACB) and omits only the rebuy's 700 cent commission.
        val rows =
            listOf(
                L18.buy("b1", sec, d("2025-02-03"), 10 * share, 100_000, 1),
                L18.sell("s1", sec, d("2025-03-03"), 10 * share, 99_000, 2),
                L18.buy("b3", sec, d("2025-03-10"), 5 * share, 30_000, 3, commission = 700),
            )
        val acb = L17.cents(rows, key)
        (acb - L17.plainCents(rows, key)) shouldBe 500L
        val ex = explain(rows, acb - 700, null)
        ex.checkIdentities(rows)
        withClue("reasons ${ex.reasons.map { it.ruleId to it.amountMinor }}") {
            ex.reasons.map { Triple(it.ruleId, it.entryIds, it.amountMinor) } shouldBe
                listOf(Triple(comId, listOf(3L), 700L))
            ex.fullyExplained shouldBe true
        }
    }

    // ---------------------------------------------------------------------------------------------------------
    test(
        "FXA-6 L-26 AC1/AC4: omitting every commission after a partial sale is explained, whatever the cent rounding",
    ) {
        // Found by seeded search: each buy's pro-rated share is rounded on its own, and 2 shares + 3 shares do not
        // add up to the rounded whole. ACB 64216, book (every commission removed) 63643.
        val rows =
            listOf(
                L18.buy("b1", sec, d("2025-02-03"), 3 * share, 28_045, 1, commission = 132),
                L18.buy("b2", sec, d("2025-02-10"), 7 * share, 62_874, 2, commission = 686),
                L18.sell("s1", sec, d("2025-03-03"), 3 * share, 500_000, 3),
            )
        val noCommission = rows.map { it.copy(activity = it.activity.copy(commissionMinor = 0)) }
        val acb = L17.cents(rows, key)
        val book = L17.cents(noCommission, key)
        (acb to book) shouldBe (64_216L to 63_643L)
        val ex = explain(rows, book, null)
        ex.checkIdentities(rows)
        withClue("reasons ${ex.reasons.map { it.ruleId to it.amountMinor }}") {
            ex.reasons.single().ruleId shouldBe comId
            ex.reasons.single().amountMinor shouldBe acb - book
            ex.reasons.single().entryIds shouldBe listOf(1L, 2L)
            ex.fullyExplained shouldBe true
        }
    }

    // ---------------------------------------------------------------------------------------------------------
    test("FXA-11 an SL add-back reason cites each entry once and only buys inside the 30-day window") {
        // The broker's book value omits both the 500 cent superficial-loss add-back and b3's 700 cent commission (it is
        // the plain ACB minus 700), so the difference is 1200 and the add-back is a genuine part of it (unlike FXA-5,
        // where the book value already contains the add-back and only the commission is missing).
        val rows =
            listOf(
                L18.buy("b1", sec, d("2025-02-03"), 10 * share, 100_000, 1),
                L18.sell("s1", sec, d("2025-03-03"), 10 * share, 99_000, 2),
                L18.buy("b3", sec, d("2025-03-10"), 5 * share, 30_000, 3, commission = 700),
                // five months after the sale
                L18.buy("b9", sec, d("2025-08-01"), 1 * share, 10_000, 9),
            )
        (L17.cents(rows, key) - L17.plainCents(rows, key)) shouldBe 500L
        val ex = explain(rows, L17.plainCents(rows, key) - 700, null)
        ex.checkIdentities(rows)
        val sl = ex.reasons.single { it.ruleId == slId }
        assertSoftly {
            sl.amountMinor shouldBe 500L
            ex.reasons.single { it.ruleId == comId }.amountMinor shouldBe 700L
            ex.fullyExplained shouldBe true
            withClue("SL reason cites ${sl.entryIds}") {
                (9L in sl.entryIds) shouldBe false
                (2L in sl.entryIds) shouldBe true // the sale step that carries the add-back
                // only the sale, its trigger and window buys
                (sl.entryIds.toSet() - setOf(1L, 2L, 3L)) shouldBe emptySet()
            }
            ex.reasons.forEach { r ->
                withClue("${r.ruleId} cites ${r.entryIds}") { r.entryIds shouldBe r.entryIds.distinct() }
            }
        }
    }
})
