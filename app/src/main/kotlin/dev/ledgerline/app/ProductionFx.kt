package dev.ledgerline.app

import dev.ledgerline.calc.fx.FxRateCache
import dev.ledgerline.calc.fx.ValetResponse
import java.time.LocalDate

/**
 * The single production FX source: the committed Bank of Canada files, loaded once and merged (ADR 0008: never fetched live).
 *
 * The 2026 file was retrieved on 2026-12-28 from
 * `https://www.bankofcanada.ca/valet/observations/FXUSDCAD/json?start_date=2026-01-01&end_date=2026-12-31`.
 * It holds observations up to 2026-12-24 only; later days in the declared range fall back to that last published rate
 * until the file is refreshed.
 */
object ProductionFx {
    private val FILES =
        listOf(
            Triple("/fx/FXUSDCAD_2023-01-01_2025-12-31.json", LocalDate.of(2023, 1, 1), LocalDate.of(2025, 12, 31)),
            Triple("/fx/FXUSDCAD_2026-01-01_2026-12-31.json", LocalDate.of(2026, 1, 1), LocalDate.of(2026, 12, 31)),
        )
    private val cache: FxRateCache by lazy {
        FxRateCache.fromValetJson(
            FILES.map { (resource, start, end) ->
                val json =
                    requireNotNull(ProductionFx::class.java.getResourceAsStream(resource)) { "Missing $resource" }
                        .use { String(it.readBytes(), Charsets.UTF_8) }
                ValetResponse(json, start, end)
            },
        )
    }

    fun cache(): FxRateCache = cache
}
