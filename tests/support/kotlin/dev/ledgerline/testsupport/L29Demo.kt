package dev.ledgerline.testsupport

import kotlin.random.Random

/**
 * L-29 demo file helpers (docs/stories/L-29-wealthsimple-style-csv-adapter.md). Pure text work on
 * `tests/fixtures/ws_style/activities_demo.csv`; no production API is used here. Physical line `n` is `lines[n - 1]`
 * (header = line 1, first data row = line 2, last = line 47), as the story counts them.
 */
object L29Demo {
    const val TP = "TP-0001"
    const val HEADER =
        "transaction_date,transaction_time,settlement_date,account_id,account_type,activity_type,activity_sub_type," +
            "description,direction,symbol,name,currency,quantity,unit_price,commission,net_cash_amount"
    val COLUMNS: List<String> = HEADER.split(",")

    val text: String = Fixtures.text("ws_style/activities_demo.csv")
    val lines: List<String> = text.lines().filter { it.isNotEmpty() }
    val rows: List<String> = lines.drop(1)

    /** The row on physical line [n] (2..47). */
    fun line(n: Int): String = lines[n - 1]

    /** Splits one CSV record, honouring double quotes ("" is an escaped quote). */
    fun cells(record: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var quoted = false
        var i = 0
        while (i < record.length) {
            val c = record[i]
            when {
                quoted && c == '"' && record.getOrNull(i + 1) == '"' -> cur.append('"').also { i++ }
                c == '"' -> quoted = !quoted
                c == ',' && !quoted -> out.add(cur.toString()).also { cur.clear() }
                else -> cur.append(c)
            }
            i++
        }
        return out + cur.toString()
    }

    private fun quote(cell: String): String =
        if (cell.any { it == ',' || it == '"' }) "\"" + cell.replace("\"", "\"\"") + "\"" else cell

    /** [record] with the named columns replaced by the given values. */
    fun edit(
        record: String,
        vararg overrides: Pair<String, String>,
    ): String {
        val c = cells(record).toMutableList()
        check(c.size == COLUMNS.size) { "not a 16-field row: $record" }
        overrides.forEach { (col, v) -> c[COLUMNS.indexOf(col).also { require(it >= 0) { "no column $col" } }] = v }
        return c.joinToString(",") { quote(it) }
    }

    /** One column of [record]. */
    fun cell(
        record: String,
        column: String,
    ): String = cells(record)[COLUMNS.indexOf(column)]

    /** A WS-style file: the header and then [rows], LF after each. */
    fun file(rows: List<String>): String = HEADER + "\n" + rows.joinToString("") { it + "\n" }

    /** The demo file with the row on [line] edited. */
    fun withEdit(
        line: Int,
        vararg overrides: Pair<String, String>,
    ): String = file(rows.mapIndexed { i, r -> if (i + 2 == line) edit(r, *overrides) else r })

    /** The demo file with the rows on [drop] removed. */
    fun without(vararg drop: Int): String = file(rows.filterIndexed { i, _ -> (i + 2) !in drop })

    /** The same 46 rows, oldest first (lines 2 to 47 reversed). */
    fun reversed(): String = file(rows.reversed())

    /** The same 46 rows in a seeded random order. */
    fun shuffled(seed: Long): String = file(rows.shuffled(Random(seed)))
}
