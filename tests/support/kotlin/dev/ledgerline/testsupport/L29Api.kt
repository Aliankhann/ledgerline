package dev.ledgerline.testsupport

import dev.ledgerline.app.ImportPreview
import dev.ledgerline.app.PreviewReport
import dev.ledgerline.calc.AcbEngine
import dev.ledgerline.calc.CaIta2026v1
import dev.ledgerline.calc.PostedActivity
import dev.ledgerline.calc.Replay
import dev.ledgerline.calc.fx.FxRateCache
import dev.ledgerline.calc.fx.FxRateUnavailableException
import dev.ledgerline.core.AccountType
import dev.ledgerline.core.Activity
import dev.ledgerline.core.Currency
import dev.ledgerline.ingest.BrokerFormat
import dev.ledgerline.ingest.BrokerFormats
import dev.ledgerline.ingest.ImportDefaults
import dev.ledgerline.ingest.ParseResult
import dev.ledgerline.ledger.PayloadHash
import io.kotest.core.Tag
import io.ktor.client.HttpClient
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import java.time.LocalDate

/** Needs the shipped FX data to reach 2026-12-31 (parallel Dev task). Tests carrying it are enabled only then. */
object Fx2026 : Tag()

/**
 * L-29 Wealthsimple-style adapter: the ONE place the new production surface is touched by the tests.
 * PROVISIONAL: the story (docs/stories/L-29-...) is a Draft with open owner decisions; see the spec headers.
 *
 * API CONTRACT (PROPOSED by QE; Dev may add members, not change these). Everything else the tests call already exists
 * (`BrokerFormats.detectFile/parse`, `ImportPreview.classify(csv, stored, existing, defaults)`, `PreviewReport.format`,
 * `PreviewWarning`, `ParseResult.activityLines`, `AcbEngine`, `TaxYearReport`, `HoldingExplanation`).
 *
 * ```kotlin
 * // dev.ledgerline.ingest.BrokerFormats.kt
 * enum class BrokerFormat { CANONICAL, BROKER_B, WEALTHSIMPLE_STYLE }     // one new constant
 * ```
 * - `BrokerFormats.detectFile(text)` returns `WEALTHSIMPLE_STYLE` for the exact 16-column header
 *   ([L29Demo.HEADER]); any other header is `null` and `parse` gives one `HEADER_INVALID` whose message names the
 *   canonical, Broker B and WS-style headers (comma-joined, in full).
 * - `BrokerFormats.parse(text, defaults)`: for this format only `defaults.taxpayerId` is used; the account type is the
 *   file's `account_type` column. [defaults] is `ImportDefaults(taxpayer, NON_REGISTERED)` here ([defaults]); if Dev
 *   makes the account type optional for this format, change that one line. `defaults == null` is one file error
 *   `IMPORT_DEFAULTS_REQUIRED`. The HTTP routes take `?taxpayer=TP-0001` alone for this format (no `accountType`).
 * - Row codes (the story's proposals, one place each): [NET_CASH_MISMATCH], [BUY_QUANTITY_NOT_POSITIVE]; existing
 *   codes are used for the rest. `Rejection.field` is the SOURCE column name (`net_cash_amount`, `quantity`,
 *   `activity_type`, `activity_sub_type`, `account_type`, `direction`).
 * - `Activity.idempotencyKey` matches `^[A-Za-z0-9._:-]{1,64}$`; identical rows in one file get the same key apart from
 *   a trailing `:<occurrence index>` (1-based). `Activity.sourceSeq` is derived from (tax date, transaction time), not
 *   the row position (AC13 tie-break proposal).
 * - Identical-row warning on `PreviewReport.warnings`: ruleId [IDENTICAL_ROWS], `securityId`, `lines`, `amountMinor` =
 *   cost of the extra fills; the text names the count and says the rows were counted as separate fills.
 */
object L29Api {
    val FORMAT: BrokerFormat = BrokerFormat.WEALTHSIMPLE_STYLE
    const val NET_CASH_MISMATCH = "NET_CASH_MISMATCH"
    const val BUY_QUANTITY_NOT_POSITIVE = "BUY_QUANTITY_NOT_POSITIVE"
    const val IDENTICAL_ROWS = "IDENTICAL-ROWS-TREATED-AS-SEPARATE"
    val KEY_PATTERN = Regex("^[A-Za-z0-9._:-]{1,64}$")

    val defaults = ImportDefaults(L29Demo.TP, AccountType.NON_REGISTERED)

    fun parse(
        csv: String,
        taxpayer: String? = L29Demo.TP,
    ): ParseResult = BrokerFormats.parse(csv, taxpayer?.let { ImportDefaults(it, AccountType.NON_REGISTERED) })

    fun classify(
        csv: String,
        stored: Map<String, String> = emptyMap(),
        taxpayer: String? = L29Demo.TP,
    ): PreviewReport =
        ImportPreview.classify(
            csv,
            { stored[it] },
            emptyList(),
            taxpayer?.let { ImportDefaults(it, AccountType.NON_REGISTERED) },
        )

    /** Key to stored payload hash for every good row: what a ledger holding exactly this file would return. */
    fun stored(csv: String): Map<String, String> =
        parse(csv).activities.associate { it.idempotencyKey to PayloadHash.of(it) }

    /** The activity of each good row by its physical line. */
    fun ParseResult.byLine(): Map<Int, Activity> {
        check(fileErrors.isEmpty()) { "the file was not read: $fileErrors" }
        return activityLines.zip(activities).toMap()
    }

    /** Activities as posted: entry id = rank of the key among all keys, so two orderings of one file share ids. */
    fun posted(
        result: ParseResult,
        only: (Activity) -> Boolean = { true },
    ): List<PostedActivity> {
        val rank = result.activities.map { it.idempotencyKey }.sorted().withIndex().associate { (i, k) -> k to i + 1L }
        return result.activities.filter(only).map { L06Activities.posted(it, rank.getValue(it.idempotencyKey)) }
    }

    /** Posted with entry id = physical line, so a test can find the step of "line 5". */
    fun postedByLine(
        result: ParseResult,
        only: (Activity) -> Boolean = { true },
    ): List<PostedActivity> =
        result.activityLines.zip(result.activities).filter { only(it.second) }
            .map { (line, a) -> L06Activities.posted(a, line.toLong()) }

    fun isCad(a: Activity): Boolean = a.currency == Currency.CAD

    fun replay(
        posted: List<PostedActivity>,
        // Nominal 1:1 table: USD rows convert to the same cents, so share and relation checks need no real rate (E13).
        fx: FxRateCache? = NominalFx.cache(),
    ): Replay = AcbEngine(CaIta2026v1, fx).replay(posted)

    // ---------- 2026 FX gate ----------

    /** True once the shipped Bank of Canada data reaches the last day of 2026. */
    val shippedFxCovers2026: Boolean by lazy {
        try {
            AppFx.cache().rateFor(LocalDate.of(2026, 12, 31))
            true
        } catch (_: FxRateUnavailableException) {
            false
        }
    }

    // ---------- HTTP (Integration) ----------

    suspend fun HttpClient.previewWs(
        body: String,
        taxpayer: String? = L29Demo.TP,
    ): L20.Resp =
        post(L20.PREVIEW_PATH) {
            if (taxpayer != null) parameter("taxpayer", taxpayer)
            contentType(ContentType.Text.CSV)
            setBody(body)
        }.let { L20.Resp(it.status, it.bodyAsText()) }

    suspend fun HttpClient.confirmWs(
        body: String,
        taxpayer: String? = L29Demo.TP,
    ): L20.Resp =
        post(L20.CONFIRM_PATH) {
            parameter("fileSha256", L20.sha256(body))
            if (taxpayer != null) parameter("taxpayer", taxpayer)
            contentType(ContentType.Text.CSV)
            setBody(body)
        }.let { L20.Resp(it.status, it.bodyAsText()) }
}
