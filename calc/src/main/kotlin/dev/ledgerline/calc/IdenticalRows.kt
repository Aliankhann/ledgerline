package dev.ledgerline.calc

import dev.ledgerline.calc.fx.FxRateCache
import dev.ledgerline.calc.fx.FxRateUnavailableException
import dev.ledgerline.core.Currency

/**
 * L-29 AC15/AC16/AC19: two rows of one file with identical content are two posted fills. The ledger does not mark
 * them, so they are found from the key scheme `WS:<hash>:<occurrence>`: the same hash with occurrence 2 or more.
 * The holding is then shown both ways: as posted (`used`) and with every repeated row dropped (`alternative`).
 * Integer arithmetic only; CAD figures come from the engine's own conversion.
 */
object IdenticalRows {
    // OWNER-INPUT: L-29 key scheme prefix (the same text as `WealthsimpleStyle.KEY_PREFIX` in `ingest/`).
    private const val KEY_PREFIX = "WS:"

    /**
     * One group of identical rows. [lines] are 1-based occurrence indices within the group (1 = the first row, 2 =
     * the second ...), NOT physical file lines: the ledger stores no physical line numbers. [entryIds] ascend by
     * occurrence index. [extraCostMinor] is the amount of the rows from occurrence 2 on, in [tradeCurrency] minor units.
     */
    data class Group(
        val lines: List<Long>,
        val entryIds: List<Long>,
        val count: Long,
        val tradeCurrency: Currency,
        val extraCostMinor: Long,
    )

    /** [costMinor] and [costCadCents] cover the identical fills only; shares and ACB cover the whole holding. */
    data class Outcome(val sharesUnits: Long, val costMinor: Long, val costCadCents: Long, val acbCents: Long)

    data class Result(val groups: List<Group>, val used: Outcome, val alternative: Outcome)

    private class Fill(val posted: PostedActivity, val hash: String, val occurrence: Long)

    private fun fillOf(p: PostedActivity): Fill? {
        val key = p.activity.idempotencyKey
        if (!key.startsWith(KEY_PREFIX)) return null
        val occurrence = key.substringAfterLast(':').toLongOrNull() ?: return null
        return Fill(p, key.substringBeforeLast(':'), occurrence)
    }

    /** Null when [key] has no identical group, or when a USD fill has no usable rate (no CAD figure can be given). */
    fun explain(
        activities: List<PostedActivity>,
        key: PoolKey,
        fx: FxRateCache?,
    ): Result? {
        val own =
            activities.filter {
                it.activity.taxpayerId == key.taxpayerId && it.activity.securityId == key.securityId
            }
        val groups =
            own.mapNotNull(::fillOf).groupBy { it.hash }.values.filter { it.size > 1 }
                .map { g -> g.sortedBy { it.occurrence } }
                .sortedWith(
                    compareBy({ it.first().posted.activity.effectiveDate }, { it.first().posted.activity.sourceSeq }),
                )
        if (groups.isEmpty()) return null
        val dropped = groups.flatMap { g -> g.drop(1).map { it.posted.activityId } }.toSet()
        val engine = AcbEngine(CaIta2026v1, fx)
        return try {
            val all = groups.flatten().map { it.posted }
            val kept = groups.flatMap { g -> g.take(1).map { it.posted } }
            Result(
                groups.map { g ->
                    Group(
                        g.indices.map { it + 1L },
                        g.map { it.posted.entryId },
                        g.size.toLong(),
                        g.first().posted.activity.currency,
                        g.drop(1).sumOf { it.posted.activity.amountMinor },
                    )
                },
                outcome(activities, key, engine, all),
                outcome(activities.filter { it.activityId !in dropped }, key, engine, kept),
            )
        } catch (_: FxRateUnavailableException) {
            null
        }
    }

    private fun outcome(
        activities: List<PostedActivity>,
        key: PoolKey,
        engine: AcbEngine,
        fills: List<PostedActivity>,
    ): Outcome {
        val pool = engine.replaySuperficial(activities).pools[key]
        val cost = fills.sumOf { it.activity.amountMinor }
        val cad =
            fills.sumOf {
                val rate = engine.rateFor(it.activity)
                engine.cadCents(it.activity.amountMinor, rate)
            }
        return Outcome(pool?.shares ?: 0L, cost, cad, CaIta2026v1.toReportedCents(pool?.totalAcb ?: 0L))
    }
}
