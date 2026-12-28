package dev.ledgerline.testsupport

import dev.ledgerline.calc.fx.FxRateCache
import dev.ledgerline.calc.fx.ValetResponse
import java.time.LocalDate

/**
 * An FX table where one USD is exactly one CAD (rate `1.0000`) on every day of 2000 to 2039. It is a test device for
 * checks that only compare shares, dates, identities or relations ("nominal units") and must not depend on a real
 * rate. It is not a rate source and no expected value may be derived from it as a tax figure.
 *
 * Since the owner decision of 2026-12-30 (E13, ADR 0008 note) `AcbEngine(rules, null)` rejects every USD activity with
 * `FX_RATE_MISSING`; tests that used the old "USD treated as CAD cents" shortcut use this table instead, which
 * converts to the identical cents and so keeps their intent. At rate `1.0000`, `toCadCents(x) == x` exactly.
 */
object NominalFx {
    private val start = LocalDate.of(2000, 1, 1)
    private val end = LocalDate.of(2039, 12, 31)

    private val json: String by lazy {
        val days = generateSequence(start) { if (it < end) it.plusDays(1) else null }
        days.joinToString(",", "{\"observations\":[", "]}") { "{\"d\":\"$it\",\"FXUSDCAD\":{\"v\":\"1.0000\"}}" }
    }

    fun cache(): FxRateCache = FxRateCache.fromValetJson(listOf(ValetResponse(json, start, end)))
}
