package dev.ledgerline.ingest

import dev.ledgerline.core.Activity
import dev.ledgerline.core.FixedPoint
import dev.ledgerline.core.Scale
import java.security.MessageDigest
import java.time.LocalTime
import java.time.format.DateTimeParseException

/**
 * L-29: the Wealthsimple-style (synthetic demo) 16-column adapter. Defined by the owner's demo file only; not verified
 * against a real broker export. Integer arithmetic only: decimal text is read as scaled Long by [FixedPoint].
 */
internal object WealthsimpleStyle {
    val COLUMNS: List<String> =
        listOf(
            "transaction_date", "transaction_time", "settlement_date", "account_id", "account_type", "activity_type",
            "activity_sub_type", "description", "direction", "symbol", "name", "currency", "quantity", "unit_price",
            "commission", "net_cash_amount",
        )

    const val KEY_PREFIX = "WS:"
    private const val NON_REGISTERED = "Non-registered"
    private const val PRICE_DECIMALS = 6
    private const val HALF_CENT_AT_1E12 = 5_000_000_000L // 0.005 in units of 10^-12 (quantity 10^-6 x price 10^-6)
    private const val CENT_AT_1E12 = 10_000_000_000L

    private val hashed =
        listOf(
            "transaction_date", "transaction_time", "settlement_date", "account_id", "account_type", "activity_type",
            "activity_sub_type", "symbol", "currency", "quantity", "unit_price", "commission", "net_cash_amount",
        )

    private val columnOf =
        mapOf(
            "effective_date" to "transaction_date",
            "security_id" to "symbol",
            "amount" to "net_cash_amount",
            "idempotency_key" to "account_id",
        )

    private class Bad(val code: String, val field: String, detail: String) : Exception(detail)

    fun parse(
        records: List<Pair<Int, List<String>>>,
        defaults: ImportDefaults,
    ): ParseResult {
        val activities = mutableListOf<Activity>()
        val lines = mutableListOf<Int>()
        val rejections = mutableListOf<Rejection>()
        val seen = mutableMapOf<String, Int>()
        for ((line, raw) in records) {
            try {
                val f = fields(raw)
                val activity = toActivity(f, defaults, seen)
                activities += activity
                lines += line
            } catch (e: Bad) {
                rejections += Rejection(line, e.code, e.field, e.message.orEmpty())
            }
        }
        return ParseResult(activities, rejections, emptyList(), lines)
    }

    private fun fields(raw: List<String>): Map<String, String> {
        if (raw.size != COLUMNS.size) {
            throw Bad("WRONG_COLUMN_COUNT", "", "Expected ${COLUMNS.size} fields but found ${raw.size}")
        }
        return COLUMNS.zip(raw.map { it.trim() }).toMap()
    }

    private fun toActivity(
        f: Map<String, String>,
        defaults: ImportDefaults,
        seen: MutableMap<String, Int>,
    ): Activity {
        val type = activityType(f)
        if (f.getValue("account_type") != NON_REGISTERED) {
            throw Bad("UNKNOWN_ACCOUNT_TYPE", "account_type", "Unknown account type '${f.getValue("account_type")}'")
        }
        val direction = f.getValue("direction")
        if (type == "BUY" || type == "SELL") {
            if (direction != "LONG") {
                throw Bad(
                    "UNKNOWN_DIRECTION",
                    "direction",
                    "Direction must be LONG, got '$direction'",
                )
            }
        } else if (direction.isNotEmpty()) {
            throw Bad("UNKNOWN_DIRECTION", "direction", "A cash row has no direction, got '$direction'")
        }
        val seconds = secondsOfDay(f.getValue("transaction_time"))
        val net = cents(f.getValue("net_cash_amount"), "net_cash_amount")
        val commission = if (type == "BUY" || type == "SELL") cents(f.getValue("commission"), "commission") else 0L
        val quantityText: String
        val amount: Long
        when (type) {
            "BUY", "SELL" -> {
                quantityText = signedQuantity(type, f.getValue("quantity"))
                amount = tradeAmount(type, quantityText, f, net, commission)
            }
            "DIVIDEND" -> {
                if (net < 0) throw Bad("INVALID_AMOUNT", "net_cash_amount", "A dividend must not be negative")
                quantityText = ""
                amount = net
            }
            else -> {
                quantityText = ""
                amount = Math.absExact(net)
            }
        }
        val canonical =
            mapOf(
                "idempotency_key" to key(f, seen),
                "taxpayer_id" to defaults.taxpayerId,
                "account_id" to f.getValue("account_id"),
                "account_type" to "NON_REGISTERED",
                "activity_type" to type,
                "effective_date" to f.getValue("transaction_date"),
                "settlement_date" to f.getValue("settlement_date"),
                "security_id" to if (type == "DEPOSIT" || type == "WITHDRAWAL") "" else f.getValue("symbol"),
                "quantity" to quantityText,
                "currency" to f.getValue("currency"),
                "amount" to FixedPoint.format(amount, Scale.MONEY_DECIMALS, minimal = false),
                "commission" to FixedPoint.format(commission, Scale.MONEY_DECIMALS, minimal = false),
                "counter_currency" to "",
                "counter_amount" to "",
                "description" to f.getValue("description"),
            )
        return when (val r = CanonicalCsv.parseFields(canonical)) {
            is FieldsResult.Valid ->
                r.activity.copy(sourceSeq = Math.addExact(r.activity.effectiveDate.toEpochDay() * 86_400L, seconds))
            is FieldsResult.Invalid -> throw Bad(r.code, columnOf[r.field] ?: r.field, r.message)
        }
    }

    private fun activityType(f: Map<String, String>): String {
        val kind = f.getValue("activity_type")
        return when (kind) {
            "Trade" ->
                when (f.getValue("activity_sub_type")) {
                    "BUY" -> "BUY"
                    "SELL" -> "SELL"
                    else ->
                        throw Bad(
                            "UNKNOWN_ACTIVITY_TYPE",
                            "activity_sub_type",
                            "Unknown trade sub-type '${f.getValue("activity_sub_type")}'",
                        )
                }
            "Dividend" -> "DIVIDEND"
            "Deposit" -> "DEPOSIT"
            "Withdrawal" -> "WITHDRAWAL"
            else -> throw Bad("UNKNOWN_ACTIVITY_TYPE", "activity_type", "Unknown activity type '$kind'")
        }
    }

    /** The unsigned quantity text; a sell must be negative and a buy positive. */
    private fun signedQuantity(
        type: String,
        q: String,
    ): String {
        val negative = q.startsWith("-")
        if (type == "SELL" && !negative) {
            throw Bad("SELL_QUANTITY_NOT_NEGATIVE", "quantity", "A sell must have a negative quantity")
        }
        if (type == "BUY" && negative) {
            throw Bad("BUY_QUANTITY_NOT_POSITIVE", "quantity", "A buy must have a positive quantity")
        }
        return q.removePrefix("-")
    }

    /** Gross cents of a trade, after checking quantity x unit_price against the net cash within half a cent. */
    private fun tradeAmount(
        type: String,
        quantityText: String,
        f: Map<String, String>,
        net: Long,
        commission: Long,
    ): Long {
        val quantity =
            when (val p = FixedPoint.parse(quantityText, Scale.SHARE_DECIMALS)) {
                is FixedPoint.Parsed.Ok -> p.value
                FixedPoint.Parsed.TooPrecise ->
                    throw Bad("QUANTITY_TOO_PRECISE", "quantity", "At most ${Scale.SHARE_DECIMALS} decimal places")
                FixedPoint.Parsed.Invalid -> throw Bad(
                    "INVALID_NUMBER",
                    "quantity",
                    "'$quantityText' is not a decimal number",
                )
            }
        val price =
            when (val p = FixedPoint.parse(f.getValue("unit_price"), PRICE_DECIMALS)) {
                is FixedPoint.Parsed.Ok -> p.value
                else -> throw Bad("INVALID_AMOUNT", "unit_price", "'${f.getValue("unit_price")}' is not a valid price")
            }
        val gross = if (type == "BUY") Math.absExact(net) - commission else Math.absExact(net) + commission
        val mismatch =
            Bad(
                "NET_CASH_MISMATCH",
                "net_cash_amount",
                "quantity x unit_price does not match net_cash_amount and commission",
            )
        try {
            val diff = Math.absExact(Math.multiplyExact(quantity, price) - Math.multiplyExact(gross, CENT_AT_1E12))
            if (gross < 0 || diff > HALF_CENT_AT_1E12) throw mismatch
        } catch (e: ArithmeticException) {
            throw mismatch
        }
        return gross
    }

    private fun cents(
        v: String,
        column: String,
    ): Long =
        when (val p = FixedPoint.parse(v, Scale.MONEY_DECIMALS)) {
            is FixedPoint.Parsed.Ok -> p.value
            else -> throw Bad("INVALID_AMOUNT", column, "'$v' is not a valid amount in column $column")
        }

    private fun secondsOfDay(v: String): Long =
        try {
            if (!Regex("^\\d{2}:\\d{2}:\\d{2}$").matches(v)) throw DateTimeParseException("shape", v, 0)
            LocalTime.parse(v).toSecondOfDay().toLong()
        } catch (e: DateTimeParseException) {
            throw Bad("INVALID_DATE", "transaction_time", "'$v' is not HH:MM:SS")
        }

    // OWNER-INPUT: L-29 key scheme. WS:<40 hex of SHA-256 over the content columns>:<1-based occurrence in the file>
    private fun key(
        f: Map<String, String>,
        seen: MutableMap<String, Int>,
    ): String {
        val content = hashed.joinToString(":") { escape(f.getValue(it)) }
        val hex =
            MessageDigest.getInstance("SHA-256").digest(content.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }.take(40)
        val occurrence = seen.merge(hex, 1, Int::plus)!!
        return "$KEY_PREFIX$hex:$occurrence"
    }

    private fun escape(v: String) = v.replace("%", "%25").replace(":", "%3A")
}
