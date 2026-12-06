package dev.ledgerline.calc

import dev.ledgerline.calc.fx.FxRateCache
import dev.ledgerline.core.Activity
import dev.ledgerline.core.ActivityType
import dev.ledgerline.core.Currency
import java.time.LocalDate

/** L-17: how a holding's ACB was built and how its difference to the book value is explained. */
enum class ExplainStatus { MATCHES, EXPLAINED, DISCREPANCY, DATA_GAP, NO_BOOK_VALUE }

/** Superficial-loss detail on the add-back step; amounts are reported cents. */
data class SuperficialLossStep(
    val saleEntryId: Long,
    val targetEntryIds: List<Long>,
    val lossCents: Long,
    val deniedCents: Long,
    val addBackCents: Long,
)

/** L-25: how a USD amount became CAD on a step. [originalMinor] is USD cents (buy: amount + commission). */
data class FxStep(
    val currency: Currency,
    val originalMinor: Long,
    val rateScaled: Long,
    val rateDate: LocalDate,
    val cadCents: Long,
)

data class ExplainStep(
    val entryId: Long,
    val activityId: String,
    val idempotencyKey: String,
    val taxDate: LocalDate,
    val type: ActivityType,
    val ruleIds: List<String>,
    val sharesDeltaUnits: Long,
    val costDeltaCents: Long,
    val runningSharesUnits: Long,
    val runningAcbCents: Long,
    val superficialLoss: SuperficialLossStep?,
    val fx: FxStep? = null,
)

data class Explanation(
    val key: PoolKey,
    val bookValueCents: Long?,
    val acbCents: Long,
    val differenceCents: Long?,
    val steps: List<ExplainStep>,
    val reasons: List<Reason>,
    val status: ExplainStatus,
    val fullyExplained: Boolean,
    val adjustmentCount: Int,
    val unexplainedCents: Long,
)

/** The honest summary of a difference: "fully explained" only when the cents add up and nothing is UNEXPLAINED. */
object ExplanationFooter {
    data class Footer(
        val status: ExplainStatus,
        val fullyExplained: Boolean,
        val adjustmentCount: Int,
        val unexplainedCents: Long,
    )

    fun of(
        differenceCents: Long,
        reasons: List<Reason>,
    ): Footer {
        val explained = reasons.filter { it.ruleId != BookValueComparison.UNEXPLAINED }.sumOf { it.amountMinor }
        val unexplained = Math.subtractExact(differenceCents, explained)
        val flagged =
            reasons.any { it.ruleId == BookValueComparison.UNEXPLAINED && it.amountMinor != 0L }
        val full = unexplained == 0L && !flagged
        val status =
            when {
                !full -> ExplainStatus.DISCREPANCY
                differenceCents == 0L -> ExplainStatus.MATCHES
                else -> ExplainStatus.EXPLAINED
            }
        return Footer(status, full, reasons.count { it.amountMinor != 0L }, unexplained)
    }
}

object HoldingExplanation {
    private val rules = CaIta2026v1

    // OWNER-INPUT: L-25 reason id and wording for a book value at one single historical rate.
    const val FX_HISTORICAL = "FX-HISTORICAL"

    // OWNER-INPUT: L-26 reason id for purchase commissions the broker's book value leaves out.
    const val COMMISSION_NOT_IN_BOOK = "COMMISSION-NOT-IN-BOOK"

    // OWNER-INPUT: L-26 subset limit: all subsets of buys up to this many, else the whole-holding sum only.
    private const val SUBSET_LIMIT = 20

    /** Null only for an unknown holding: no pool and no L-16 warning for [key]. */
    fun explain(
        activities: List<PostedActivity>,
        bookValueCents: Long?,
        key: PoolKey,
        fx: FxRateCache? = null,
    ): Explanation? {
        val engine = AcbEngine(rules, fx)
        val replay = engine.replaySuperficial(activities)
        val pool = replay.pools[key]
        val warnings = DataGapWarnings.detect(activities, engine.replay(activities))[key].orEmpty()
        if (pool == null && warnings.isEmpty() && bookValueCents == null) return null
        val compared =
            BookValueComparison.compareAll(
                listOfNotNull(pool).associateBy { it.key },
                listOfNotNull(bookValueCents).associate { key to it },
                mapOf(key to warnings).filterValues { it.isNotEmpty() },
            ).single()
        val fxRow = historicalFx(compared, pool, activities, fx) ?: compared
        val row = commissionReason(fxRow, pool, activities, key, fx)
        val steps = pool?.let { steps(it, activities, replay, engine) }.orEmpty()
        val diff = row.differenceCents
        val footer = diff?.let { ExplanationFooter.of(it, row.reasons) }
        val status =
            when {
                (warnings.isNotEmpty() || pool == null) && steps.isEmpty() -> ExplainStatus.DATA_GAP
                footer == null -> ExplainStatus.NO_BOOK_VALUE
                else -> footer.status
            }
        return Explanation(
            key,
            row.bookValueCents,
            row.acbCents,
            diff,
            steps,
            row.reasons,
            status,
            // A difference only "explained" by reasons that cite no entry (cannot be traced) is not fully explained.
            (footer?.fullyExplained ?: false) && row.reasons.none { it.amountMinor != 0L && it.entryIds.isEmpty() },
            footer?.adjustmentCount ?: 0,
            footer?.unexplainedCents ?: 0L,
        )
    }

    private fun steps(
        pool: AcbPool,
        activities: List<PostedActivity>,
        replay: SlReplay,
        engine: AcbEngine,
    ): List<ExplainStep> {
        val byActivity = activities.associateBy { it.activityId }
        var shares = 0L
        var acb = 0L
        var previousCents = 0L
        val stepEntryIds = pool.history.map { it.entryId }.toSet()
        // Tax-date order (AC5); sortedBy is stable, so ties keep history (sequence) order. Running totals follow it.
        return pool.history.sortedBy { it.taxDate }.map { change ->
            shares = Math.addExact(shares, change.sharesDelta)
            acb = Math.addExact(acb, change.acbDelta)
            val runningCents = rules.toReportedCents(acb)
            val posted = byActivity.getValue(change.activityId)
            val addBack = if ("SL-ADDBACK-TARGET" in change.ruleIds) change else null
            val step =
                ExplainStep(
                    change.entryId,
                    change.activityId,
                    posted.activity.idempotencyKey,
                    change.taxDate,
                    posted.activity.activityType,
                    change.ruleIds.sorted(),
                    change.sharesDelta,
                    Math.subtractExact(runningCents, previousCents),
                    shares,
                    runningCents,
                    addBack?.let { superficial(it, byActivity, replay, stepEntryIds) },
                    if (addBack == null) fxStep(posted.activity, engine) else null,
                )
            previousCents = runningCents
            step
        }
    }

    private fun fxStep(
        a: Activity,
        engine: AcbEngine,
    ): FxStep? {
        val rate = engine.rateFor(a) ?: return null
        val original =
            if (a.activityType == ActivityType.BUY) Math.addExact(a.amountMinor, a.commissionMinor) else a.amountMinor
        return FxStep(a.currency, original, rate.rateScaled, rate.date, engine.cadCents(original, rate))
    }

    /**
     * L-25 AC6 / L-27 AC1: when the book value is the cost of the holding converted at one published rate that none
     * of its buys used, the FX part of the difference is the engine's ACB at trade-date rates minus the same holding's
     * cost at that single rate (both plain replays, with the buys' commissions, else without them). Only that part
     * is attributed here; the rest goes on to the other reasons. Null when it does not apply.
     * OWNER-INPUT: L-25 detection scans every published day, earliest first; "today's rate" is not detected.
     */
    private fun historicalFx(
        row: HoldingRow,
        pool: AcbPool?,
        activities: List<PostedActivity>,
        fx: FxRateCache?,
    ): HoldingRow? {
        val book = row.bookValueCents
        val diff = row.differenceCents
        if (fx == null || pool == null || book == null || diff == null || diff == 0L) return null
        val own =
            activities.filter {
                it.activity.taxpayerId == row.key.taxpayerId && it.activity.securityId == row.key.securityId
            }
        // A buy rejected FX-RATE-MISSING is cost the pool does not hold: the difference is not an FX effect.
        val missingRate =
            AcbEngine(rules, fx).replay(own).rejections.any { it.code == RejectionCode.FX_RATE_MISSING }
        if (missingRate) return null
        val byActivity = activities.associateBy { it.activityId }
        val buys =
            pool.history.filter { it.sharesDelta > 0L }
                .map { byActivity.getValue(it.activityId) }
                .filter { it.activity.activityType == ActivityType.BUY }
        if (buys.isEmpty() || buys.any { it.activity.currency != Currency.USD }) return null
        val tradeDates = buys.map { fx.rateFor(it.activity.effectiveDate).date }.toSet()
        val stripped = own.map { it.copy(activity = it.activity.copy(commissionMinor = 0L)) }

        fun plainCents(
            engine: AcbEngine,
            rows: List<PostedActivity>,
        ) = rules.toReportedCents(engine.replay(rows).pools[row.key]?.totalAcb ?: 0L)
        for (rows in listOf(own, stripped)) {
            val single =
                fx.publishedRates().firstOrNull {
                    it.date !in tradeDates && plainCents(AcbEngine(rules, fx, it), rows) == book
                } ?: continue
            val part = Math.subtractExact(plainCents(AcbEngine(rules, fx), rows), book)
            if (part == 0L) continue
            val reason =
                Reason(
                    FX_HISTORICAL,
                    "The book value converts the USD cost of ${buys.size} buy(s) at one rate, " +
                        "${single.rateScaled / 10_000}." +
                        "${(single.rateScaled % 10_000).toString().padStart(4, '0')} of ${single.date}, " +
                        "not each buy's own trade-date rate.",
                    buys.map { it.entryId }.sorted(),
                    part,
                )
            return row.copy(reasons = listOf(reason) + row.reasons.filter { it.amountMinor == 0L })
        }
        return null
    }

    /**
     * L-26: after the other reasons, an unexplained remainder equal to the commission still inside the pool ACB for
     * a subset of whole buys is labelled COMMISSION-NOT-IN-BOOK. A buy's share is the engine's own ACB with and
     * without that buy's commission (so partial sales are pro-rated by the engine, with no new rounding).
     */
    private fun commissionReason(
        row: HoldingRow,
        pool: AcbPool?,
        activities: List<PostedActivity>,
        key: PoolKey,
        fx: FxRateCache?,
    ): HoldingRow {
        val diff = row.differenceCents
        val replaced = setOf("COST-BUY-COMMISSION", BookValueComparison.UNEXPLAINED)
        val touched = row.reasons.any { it.ruleId in replaced || it.ruleId == FX_HISTORICAL }
        if (pool == null || diff == null || !touched) return row
        val others = row.reasons.filter { it.ruleId !in replaced }
        // L-27 AC2: the SL add-back and the commission are tried on what the earlier reasons left.
        // OWNER-INPUT: L-27 attribution order is SL add-back first, then commission. Provisional (B-040): when that
        // leaves a remainder but the commission alone explains everything, the add-back is dropped (nothing UNEXPLAINED).
        val addBack =
            addBackReason(row, pool, Math.subtractExact(diff, others.sumOf { it.amountMinor }), activities, fx)
        val kept = others + addBack
        val rest = Math.subtractExact(diff, kept.sumOf { it.amountMinor })
        if (rest == 0L) return row.copy(reasons = kept)
        val engine = AcbEngine(rules, fx)

        fun acbWithout(ids: Set<Long>): Long {
            val changed =
                activities.map {
                    if (it.entryId in ids) it.copy(activity = it.activity.copy(commissionMinor = 0L)) else it
                }
            return rules.toReportedCents(engine.replaySuperficial(changed).pools[key]?.totalAcb ?: 0L)
        }
        val poolEntries = pool.history.map { h -> h.entryId }.toSet()
        val buys =
            activities.filter {
                it.activity.activityType == ActivityType.BUY && it.activity.commissionMinor != 0L &&
                    it.entryId in poolEntries
            }.sortedBy { it.entryId }
        val shares = buys.map { it.entryId to Math.subtractExact(row.acbCents, acbWithout(setOf(it.entryId))) }
        val usable = shares.filter { it.second != 0L }

        // A subset is accepted on the engine's whole-holding replay alone; the per-buy shares (each rounded on its own
        // after a partial sale) only prune the search, within one cent of rounding per buy.
        fun commissionIds(target: Long): List<Long>? =
            if (usable.size <= SUBSET_LIMIT) {
                (1 until (1 shl usable.size)).asSequence()
                    .map { mask -> usable.filterIndexed { i, _ -> mask and (1 shl i) != 0 } }
                    .firstOrNull { sub ->
                        Math.abs(sub.sumOf { it.second } - target) <= sub.size &&
                            row.acbCents - acbWithout(sub.map { it.first }.toSet()) == target
                    }?.map { it.first }
            } else {
                usable.takeIf { u -> row.acbCents - acbWithout(u.map { it.first }.toSet()) == target }
                    ?.map { it.first }
            }

        fun commission(
            ids: List<Long>,
            amount: Long,
        ) = Reason(
            COMMISSION_NOT_IN_BOOK,
            "Buy commissions of ${BookValueComparison.money(amount)} are in the ACB; " +
                "book value that omits them is lower.",
            ids,
            amount,
        )
        commissionIds(rest)?.let { return row.copy(reasons = kept + commission(it, rest)) }
        if (addBack.isNotEmpty()) {
            val whole = Math.subtractExact(diff, others.sumOf { it.amountMinor })
            commissionIds(whole)?.let { return row.copy(reasons = others + commission(it, whole)) }
        }
        val tail =
            row.reasons.firstOrNull { it.ruleId == BookValueComparison.UNEXPLAINED }?.copy(amountMinor = rest)
                ?: Reason(
                    BookValueComparison.UNEXPLAINED,
                    "${BookValueComparison.money(rest)} of the difference is not explained by any recorded pool " +
                        "step; the broker's book value may follow a different method.",
                    pool.history.map { it.entryId }.distinct(),
                    rest,
                )
        return row.copy(reasons = kept + tail.copy(entryIds = tail.entryIds.distinct()))
    }

    /** Denied superficial losses added back to the pool, as a reason when not already listed and it fits the diff. */
    private fun addBackReason(
        row: HoldingRow,
        pool: AcbPool,
        diff: Long,
        activities: List<PostedActivity>,
        fx: FxRateCache?,
    ): List<Reason> {
        val rule = "SL-ADDBACK-TARGET"
        if (row.reasons.any { it.ruleId == rule && it.amountMinor != 0L }) return emptyList()
        val changes = pool.history.filter { rule in it.ruleIds }
        val cents = rules.toReportedCents(changes.sumOf { it.acbDelta })
        val fits = cents != 0L && java.lang.Long.signum(cents) == java.lang.Long.signum(diff)
        if (!fits || Math.abs(cents) > Math.abs(diff)) return emptyList()
        val text =
            "Denied superficial losses of ${BookValueComparison.money(cents)} are added back to ACB; " +
                "book value without them is lower."
        // The sale entries that carry the add-back, the buys the replay names as triggers, and the buys the pool took
        // in within the 30 days after the sale (where the add-back lands); a later buy is not a cause.
        val sales = AcbEngine(rules, fx).replaySuperficial(activities).sales
        val byActivity = activities.associateBy { it.activityId }
        val saleIds = changes.map { it.activityId }.toSet()
        val triggered =
            sales.filter { it.activityId in saleIds }.flatMap {
                    s ->
                s.triggers.map { byActivity.getValue(it.activityId).entryId }
            }
        val saleDate = changes.minOf { c -> sales.first { it.activityId == c.activityId }.taxDate }
        val later =
            pool.history.filter {
                it.sharesDelta > 0L && it.taxDate > saleDate && it.taxDate <= saleDate.plusDays(30)
            }.map { it.entryId }
        return listOf(Reason(rule, text, (changes.map { it.entryId } + triggered + later).distinct().sorted(), cents))
    }

    private fun superficial(
        change: PoolChange,
        byActivity: Map<String, PostedActivity>,
        replay: SlReplay,
        stepEntryIds: Set<Long>,
    ): SuperficialLossStep? {
        val sale = replay.sales.firstOrNull { it.activityId == change.activityId } ?: return null
        return SuperficialLossStep(
            change.entryId,
            sale.triggers.map { byActivity.getValue(it.activityId).entryId }.filter { it in stepEntryIds },
            rules.toReportedCents(-sale.gainBeforeRule),
            rules.toReportedCents(sale.denied),
            rules.toReportedCents(change.acbDelta),
        )
    }
}
