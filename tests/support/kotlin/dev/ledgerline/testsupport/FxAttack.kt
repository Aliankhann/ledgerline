package dev.ledgerline.testsupport

import dev.ledgerline.calc.AcbEngine
import dev.ledgerline.calc.CaIta2026v1
import dev.ledgerline.calc.Explanation
import dev.ledgerline.calc.HoldingExplanation
import dev.ledgerline.calc.PoolKey
import dev.ledgerline.calc.PostedActivity
import dev.ledgerline.calc.fx.FxRateCache
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe

/** F-03 attack helpers shared by `FxExplainAttackSpec` and `FxExplainAttackCommissionSpec`. */
object FxAttack {
    private val rules = CaIta2026v1
    const val SEC = "SYN-ATK"
    val key = PoolKey(L25.tp, SEC)
    const val COMMISSION = "COMMISSION-NOT-IN-BOOK"
    const val FX_HISTORICAL = "FX-HISTORICAL"
    const val SL_ADDBACK = "SL-ADDBACK-TARGET"

    /** The reported ACB of [key] after the superficial-loss replay, with the commissions of [zeroed] entries removed. */
    fun acbWithout(
        rows: List<PostedActivity>,
        zeroed: Set<Long>,
        cache: FxRateCache?,
    ): Long {
        val changed =
            rows.map {
                if (it.entryId in zeroed) it.copy(activity = it.activity.copy(commissionMinor = 0L)) else it
            }
        return rules.toReportedCents(AcbEngine(rules, cache).replaySuperficial(changed).pools[key]?.totalAcb ?: 0L)
    }

    fun explain(
        rows: List<PostedActivity>,
        book: Long?,
        cache: FxRateCache?,
    ): Explanation = requireNotNull(HoldingExplanation.explain(rows, book, key, cache)) { "no explanation" }

    /** Structural identities every explanation must keep, whatever the input. */
    fun check(
        ex: Explanation,
        rows: List<PostedActivity>,
        cache: FxRateCache?,
    ) = with(ex) {
        val diff = differenceCents
        if (diff != null && steps.isNotEmpty()) {
            withClue("reasons ${reasons.map { it.ruleId to it.amountMinor }} must sum to the difference $diff") {
                reasons.sumOf { it.amountMinor } shouldBe diff
            }
        }
        val known = rows.map { it.entryId }.toSet()
        reasons.forEach { r ->
            withClue("${r.ruleId} cites entries ${r.entryIds}") { known.containsAll(r.entryIds) shouldBe true }
            if (r.ruleId == COMMISSION) {
                r.amountMinor shouldBe acbCents - acbWithout(rows, r.entryIds.toSet(), cache)
            }
        }
        if (fullyExplained) {
            reasons.none { it.ruleId == "UNEXPLAINED" && it.amountMinor != 0L } shouldBe true
            reasons.none { it.amountMinor != 0L && it.entryIds.isEmpty() } shouldBe true
            unexplainedCents shouldBe 0L
        }
    }
}
