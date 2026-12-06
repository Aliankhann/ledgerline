package dev.ledgerline.testsupport

import dev.ledgerline.calc.AcbEngine
import dev.ledgerline.calc.PostedActivity
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.time.LocalDate
import javax.sql.DataSource

/** One prepared statement the code under test ran: its SQL, the bound parameters by 1-based index, and its kind. */
data class RecordedStatement(val sql: String, val params: Map<Int, Any?>, val executed: String)

/**
 * A JDBC connection that records every statement and its bound parameters, and answers reads with the given rows.
 * Unlike `ScriptedLedger` it does not ignore parameters: F-08 uses it to prove the code binds the right values in
 * the right positions. No database is evaluated, so the real SQL filters are covered only by Integration tests.
 */
class RecordingLedger(
    private val history: List<PostedActivity>,
    private val reversedKey: Pair<String, String>? = null,
) {
    val statements = mutableListOf<RecordedStatement>()

    /** Open and close counts per resource kind, so a test can prove nothing is leaked. */
    val opened = mutableMapOf("connection" to 0, "statement" to 0, "resultSet" to 0)
    val closed = mutableMapOf("connection" to 0, "statement" to 0, "resultSet" to 0)

    private fun track(
        kind: String,
        name: String,
    ) {
        if (name == "close") closed.merge(kind, 1, Int::plus)
    }

    val leaked: Map<String, Int> get() = opened.mapValues { (k, v) -> v - closed.getValue(k) }.filterValues { it != 0 }

    fun dataSource(): DataSource =
        Proxy.newProxyInstance(
            DataSource::class.java.classLoader,
            arrayOf(DataSource::class.java),
            InvocationHandler { _, m, _ ->
                if (m.name == "getConnection") connection() else throw UnsupportedOperationException(m.name)
            },
        ) as DataSource

    fun connection(): Connection {
        opened.merge("connection", 1, Int::plus)
        return Proxy.newProxyInstance(
            Connection::class.java.classLoader,
            arrayOf(Connection::class.java),
            InvocationHandler { _, m, args ->
                track("connection", m.name)
                when (m.name) {
                    "prepareStatement" -> statement(args!![0] as String)
                    "close" -> null
                    else -> throw UnsupportedOperationException("RecordingLedger: Connection.${m.name}")
                }
            },
        ) as Connection
    }

    private fun statement(sql: String): PreparedStatement {
        val params = mutableMapOf<Int, Any?>()
        opened.merge("statement", 1, Int::plus)
        return Proxy.newProxyInstance(
            PreparedStatement::class.java.classLoader,
            arrayOf(PreparedStatement::class.java),
            InvocationHandler { _, m, args ->
                track("statement", m.name)
                when (m.name) {
                    "setString", "setLong" -> {
                        params[args!![0] as Int] = args[1]
                        null
                    }
                    "executeQuery" -> {
                        statements += RecordedStatement(sql, params.toMap(), "query")
                        rows(sql)
                    }
                    "executeUpdate" -> {
                        statements += RecordedStatement(sql, params.toMap(), "update")
                        1
                    }
                    "close" -> null
                    else -> throw UnsupportedOperationException("RecordingLedger: PreparedStatement.${m.name}")
                }
            },
        ) as PreparedStatement
    }

    private fun rows(sql: String): ResultSet =
        when {
            sql.startsWith("SELECT taxpayer_id, security_id FROM ledger.activity") ->
                result(listOfNotNull(reversedKey?.let { listOf(it.first, it.second) }), emptyList())
            sql.contains("FROM ledger.activity a WHERE") -> result(history.map(::row), COLUMNS)
            else -> throw UnsupportedOperationException("RecordingLedger: query `$sql`")
        }

    private fun row(p: PostedActivity): List<Any?> {
        val a = p.activity
        return listOf(
            p.activityId, p.entryId, a.idempotencyKey, a.taxpayerId, a.accountId, a.accountType.name,
            a.activityType.name, a.effectiveDate, a.settlementDate, a.securityId, a.quantity, a.currency.name,
            a.amountMinor, a.commissionMinor, a.counterCurrency?.name, a.counterAmountMinor, a.description,
            a.sourceSeq,
        )
    }

    private fun result(
        rows: List<List<Any?>>,
        columns: List<String>,
    ): ResultSet {
        var at = -1
        var last: Any? = null
        opened.merge("resultSet", 1, Int::plus)

        fun cell(label: Any?): Any? {
            val col = if (label is Int) label - 1 else columns.indexOf(label as String)
            require(col >= 0) { "RecordingLedger: no such column $label" }
            return rows[at][col].also { last = it }
        }
        return Proxy.newProxyInstance(
            ResultSet::class.java.classLoader,
            arrayOf(ResultSet::class.java),
            InvocationHandler { _, m, args ->
                track("resultSet", m.name)
                when (m.name) {
                    "next" -> ++at < rows.size
                    "getString" -> cell(args!![0]) as String?
                    "getLong" -> (cell(args!![0]) as Number?)?.toLong() ?: 0L
                    "getObject" -> cell(args!![0]) as LocalDate?
                    "wasNull" -> last == null
                    "close" -> null
                    else -> throw UnsupportedOperationException("RecordingLedger: ResultSet.${m.name}")
                }
            },
        ) as ResultSet
    }

    private companion object {
        val COLUMNS =
            listOf(
                "activity_id", "entry_id", "idempotency_key", "taxpayer_id", "account_id", "account_type",
                "activity_type", "effective_date", "settlement_date", "security_id", "quantity", "currency",
                "amount", "commission", "counter_currency", "counter_amount", "description", "source_seq",
            )
    }
}

/** Calls `ReversalRecompute(engine).apply(...)` (internal to `calc`) by reflection and rethrows what it threw. */
fun applyReversalRecompute(
    engine: AcbEngine,
    ledger: RecordingLedger,
    reversedEntryId: Long,
    reversalEntryId: Long,
) {
    val type = Class.forName("dev.ledgerline.calc.ReversalRecompute")
    val ctor = type.getDeclaredConstructor(AcbEngine::class.java).also { it.isAccessible = true }
    val long = Long::class.javaPrimitiveType
    val apply = type.getDeclaredMethod("apply", Connection::class.java, long, long).also { it.isAccessible = true }
    try {
        apply.invoke(ctor.newInstance(engine), ledger.connection(), reversedEntryId, reversalEntryId)
    } catch (e: InvocationTargetException) {
        throw e.targetException
    }
}
