package dev.ledgerline.testsupport

import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Array
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import javax.sql.DataSource

/** One statement the code under test sent: its text, how it was run, and the values bound (1-based) at that moment. */
data class Sent(
    val sql: String,
    val kind: String,
    val params: Map<Int, Any?>,
    /** For `executeBatch`: the parameter set of each `addBatch`, in order. */
    val batch: List<Map<Int, Any?>> = emptyList(),
) {
    /** The values bound to positions 1..n, in order (a gap is a test error). */
    fun values(): List<Any?> = (1..(params.keys.maxOrNull() ?: 0)).map { params.getValue(it) }
}

/**
 * An in-memory JDBC double for the ledger's SQL (no database, no SQL evaluation). It records, in order, every statement
 * with the parameters bound and every connection-level call (`events`), and answers queries through [respond], which
 * sees
 * the statement text and bound values and returns the rows (one list per row, columns by 1-based position) or null for
 * "no rows". [failOn] may return an exception to throw when a statement is run. Only what ledger code uses is
 * supported;
 * anything else throws UnsupportedOperationException, so a new JDBC call in production code fails these tests loudly.
 *
 * It is exact about WHAT was sent and bound; it says nothing about whether Postgres accepts it (the Integration tests
 * do that). Used by the F-09 mutation kill tests for `ledger/`.
 */
class FakeLedgerJdbc(
    private val respond: (Sent) -> List<List<Any?>>? = { null },
    private val failOn: (Sent) -> SQLException? = { null },
) {
    val sent = mutableListOf<Sent>()

    private val open = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()

    private fun count(
        kind: String,
        delta: Int,
    ) {
        open.computeIfAbsent(kind) { java.util.concurrent.atomic.AtomicInteger() }.addAndGet(delta)
    }

    init {
        created += this
    }

    /** Resources opened and not closed, by kind (`connection`, `statement`, `resultSet`); empty when nothing leaked. */
    val leaked: Map<String, Int> get() = open.mapValues { it.value.get() }.filterValues { it != 0 }

    /**
     * Connection-level calls in order: `autoCommit=false`, `commit`, `rollback`, `readOnly=true`, `isolation=4`,
     * `close`, ...
     */
    val events = mutableListOf<String>()
    var connectionsOpened = 0
        private set

    /** The value `getAutoCommit` answers at first; `setAutoCommit` changes it. */
    var autoCommit = true

    /** Statement texts sent, in order. */
    fun sqls(): List<String> = sent.map { it.sql }

    /** The statements whose text starts with [prefix]. */
    fun starting(prefix: String): List<Sent> = sent.filter { it.sql.startsWith(prefix) }

    fun dataSource(): DataSource =
        Proxy.newProxyInstance(
            DataSource::class.java.classLoader,
            arrayOf(DataSource::class.java),
            InvocationHandler { _, m, _ ->
                if (m.name == "getConnection") {
                    connection()
                } else {
                    throw UnsupportedOperationException(
                        "DataSource.${m.name}",
                    )
                }
            },
        ) as DataSource

    fun connection(): Connection {
        connectionsOpened++
        count("connection", 1)
        return Proxy.newProxyInstance(
            Connection::class.java.classLoader,
            arrayOf(Connection::class.java),
            InvocationHandler { _, m, args ->
                when (m.name) {
                    "prepareStatement" -> statement(args!![0] as String)
                    "getAutoCommit" -> autoCommit
                    "setAutoCommit" -> {
                        autoCommit = args!![0] as Boolean
                        events += "autoCommit=$autoCommit"
                        null
                    }
                    "commit", "rollback", "close" -> {
                        events += m.name
                        if (m.name == "close") count("connection", -1)
                        null
                    }
                    "setReadOnly" -> {
                        events += "readOnly=${args!![0]}"
                        null
                    }
                    "setTransactionIsolation" -> {
                        events += "isolation=${args!![0]}"
                        null
                    }
                    "abort" -> {
                        events += "abort"
                        null
                    }
                    "createStatement" -> plainStatement()
                    "createArrayOf" -> array(args!![0] as String, (args[1] as kotlin.Array<*>).toList())
                    else -> throw UnsupportedOperationException("Connection.${m.name}")
                }
            },
        ) as Connection
    }

    /** `Connection.createStatement().execute(sql)`: recorded as a `Sent` of kind `statement` with no parameters. */
    private fun plainStatement(): java.sql.Statement {
        count("statement", 1)
        return Proxy.newProxyInstance(
            java.sql.Statement::class.java.classLoader,
            arrayOf(java.sql.Statement::class.java),
            InvocationHandler { _, m, args ->
                when (m.name) {
                    "execute" -> {
                        run(Sent(args!![0] as String, "statement", emptyMap()))
                        false
                    }
                    "close" -> {
                        count("statement", -1)
                        null
                    }
                    else -> throw UnsupportedOperationException("Statement.${m.name}")
                }
            },
        ) as java.sql.Statement
    }

    private class ArrayValue(val type: String, val items: List<Any?>) {
        override fun toString() = "$type$items"
    }

    private fun array(
        type: String,
        items: List<Any?>,
    ): Array =
        Proxy.newProxyInstance(
            Array::class.java.classLoader,
            arrayOf(Array::class.java),
            object : InvocationHandler {
                val value = ArrayValue(type, items)

                override fun invoke(
                    proxy: Any,
                    m: java.lang.reflect.Method,
                    args: kotlin.Array<out Any?>?,
                ): Any? =
                    when (m.name) {
                        "getArray" -> items.toTypedArray()
                        "toString" -> value.toString()
                        "hashCode" -> value.hashCode()
                        "equals" -> proxy === args!![0]
                        else -> throw UnsupportedOperationException("Array.${m.name}")
                    }
            },
        ) as Array

    private fun bound(v: Any?): Any? =
        if (v != null && Proxy.isProxyClass(v.javaClass) && v is Array) {
            Pair("array", (v.array as kotlin.Array<*>).toList())
        } else {
            v
        }

    private fun statement(sql: String): PreparedStatement {
        val params = mutableMapOf<Int, Any?>()
        val batch = mutableListOf<Map<Int, Any?>>()
        count("statement", 1)
        return Proxy.newProxyInstance(
            PreparedStatement::class.java.classLoader,
            arrayOf(PreparedStatement::class.java),
            InvocationHandler { _, m, args ->
                try {
                    when (m.name) {
                        "setString", "setLong", "setInt", "setObject", "setArray", "setBoolean" -> {
                            params[args!![0] as Int] = bound(args[1])
                            null
                        }
                        "addBatch" -> {
                            batch += params.toMap()
                            null
                        }
                        "executeBatch" -> {
                            run(Sent(sql, "batch", params.toMap(), batch.toList()))
                            IntArray(batch.size) { 1 }
                        }
                        "executeQuery" -> rowsOf(run(Sent(sql, "query", params.toMap())))
                        "executeUpdate" -> {
                            run(Sent(sql, "update", params.toMap()))
                            1
                        }
                        "execute" -> {
                            run(Sent(sql, "execute", params.toMap()))
                            false
                        }
                        "close" -> {
                            count("statement", -1)
                            null
                        }
                        else -> throw UnsupportedOperationException("PreparedStatement.${m.name}")
                    }
                } catch (e: InvocationTargetException) {
                    throw e.targetException
                }
            },
        ) as PreparedStatement
    }

    private fun run(s: Sent): List<List<Any?>>? {
        sent += s
        failOn(s)?.let { throw it }
        return respond(s)
    }

    private fun rowsOf(rows: List<List<Any?>>?): ResultSet {
        val data = rows.orEmpty()
        count("resultSet", 1)
        var at = -1
        var last: Any? = null

        fun cell(i: Any?): Any? {
            check(i is Int) { "FakeLedgerJdbc: columns are read by position, got $i" }
            return data[at][i - 1].also { last = it }
        }
        return Proxy.newProxyInstance(
            ResultSet::class.java.classLoader,
            arrayOf(ResultSet::class.java),
            InvocationHandler { _, m, args ->
                when (m.name) {
                    "next" -> ++at < data.size
                    "getString" -> cell(args!![0])?.toString()
                    "getLong" -> (cell(args!![0]) as Number?)?.toLong() ?: 0L
                    "getBoolean" -> cell(args!![0]) as Boolean? ?: false
                    "getObject" -> cell(args!![0])
                    "wasNull" -> last == null
                    "close" -> {
                        count("resultSet", -1)
                        null
                    }
                    else -> throw UnsupportedOperationException("ResultSet.${m.name}")
                }
            },
        ) as ResultSet
    }

    companion object {
        private val created = java.util.concurrent.CopyOnWriteArrayList<FakeLedgerJdbc>()

        /**
         * Fails if any double created since the last call left a connection, statement or result set open; then
         * forgets them.
         */
        fun assertNoLeaksAndReset() {
            val leaks = created.map { it.leaked }.filter { it.isNotEmpty() }
            created.clear()
            check(leaks.isEmpty()) { "JDBC resources left open (the code under test must close what it opens): $leaks" }
        }
    }
}
