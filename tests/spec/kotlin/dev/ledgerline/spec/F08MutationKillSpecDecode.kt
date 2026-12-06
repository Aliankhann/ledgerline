package dev.ledgerline.spec

import dev.ledgerline.calc.AcbPool
import dev.ledgerline.calc.PoolKey
import dev.ledgerline.calc.PoolStore
import dev.ledgerline.calc.PostedActivity
import dev.ledgerline.core.AccountType
import dev.ledgerline.core.Activity
import dev.ledgerline.core.ActivityType
import dev.ledgerline.core.Currency
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Statement
import java.time.LocalDate
import javax.sql.DataSource

/**
 * F-08 mutation-kill tests for the two Docker-only calc readers that need no Docker to test: `EventDecoder` (pure JSON,
 * `internal`, reached by reflection) and `PoolStore` (read-only SQL, driven through a scripted `DataSource`). The event
 * bodies follow the shape `OutboxPayloads` writes (`ledger/outbox/OutboxPayloads.kt`); nothing here is a tax figure.
 */
class F08MutationKillSpecDecode : FunSpec({
    val type = Class.forName("dev.ledgerline.calc.EventDecoder")
    val instance = type.getDeclaredField("INSTANCE").also { it.isAccessible = true }.get(null)

    fun call(
        name: String,
        json: String,
    ): Any? {
        val m = type.getDeclaredMethod(name, ByteArray::class.java).also { it.isAccessible = true }
        try {
            return m.invoke(instance, json.toByteArray(Charsets.UTF_8))
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    fun decode(json: String) = call("decode", json) as PostedActivity?

    fun reversedId(json: String) = call("reversedEntryId", json) as Long?

    val full =
        """
        {"eventId":1,"eventType":"ACTIVITY_POSTED","taxpayerId":"TP-9","idempotencyKey":"k-1","entryId":42,
         "sequence":42,"effectiveDate":"2025-02-03","sourceSeq":5,"activityId":"act-custom",
         "activity":{"idempotencyKey":"k-1","taxpayerId":"TP-9","accountId":"ACC-9","accountType":"TFSA",
           "activityType":"BUY","effectiveDate":"2025-02-03","settlementDate":"2025-02-05","securityId":"SYN-Z",
           "quantity":7000000,"currency":"USD","amountMinor":12345,"commissionMinor":67,"counterCurrency":"CAD",
           "counterAmountMinor":89,"description":"a description","sourceSeq":5}}
        """.trimIndent()

    test("F-08 EventDecoder.decode: every field of a posted activity lands in its own place") {
        val posted = decode(full)!!
        posted.activityId shouldBe "act-custom"
        posted.entryId shouldBe 42
        posted.activity shouldBe
            Activity(
                idempotencyKey = "k-1", taxpayerId = "TP-9", accountId = "ACC-9", accountType = AccountType.TFSA,
                activityType = ActivityType.BUY, effectiveDate = LocalDate.parse("2025-02-03"),
                settlementDate = LocalDate.parse("2025-02-05"), securityId = "SYN-Z", quantity = 7_000_000L,
                currency = Currency.USD, amountMinor = 12_345L, commissionMinor = 67L, counterCurrency = Currency.CAD,
                counterAmountMinor = 89L, description = "a description", sourceSeq = 5L,
            )
    }

    test(
        "F-08 EventDecoder.decode: optional fields may be missing or null, and the activity id falls back to the key",
    ) {
        val sparse =
            """
            {"eventType":"ACTIVITY_POSTED","entryId":7,"activityId":null,
             "activity":{"idempotencyKey":"k-2","taxpayerId":"TP-1","accountId":"A","accountType":"NON_REGISTERED",
               "activityType":"DEPOSIT","effectiveDate":"2025-01-01","settlementDate":null,"securityId":null,
               "quantity":null,"currency":"CAD","amountMinor":-5,"commissionMinor":0,"counterAmountMinor":null,
               "sourceSeq":0}}
            """.trimIndent()
        val p = decode(sparse)!!
        p.activityId shouldBe "act-k-2"
        p.entryId shouldBe 7
        p.activity.settlementDate shouldBe null
        p.activity.securityId shouldBe null
        p.activity.quantity shouldBe null
        p.activity.counterCurrency shouldBe null
        p.activity.counterAmountMinor shouldBe null
        p.activity.description shouldBe null
        p.activity.amountMinor shouldBe -5
        p.activity.sourceSeq shouldBe 0
        decode(sparse.replace(""""activityId":null,""", ""))!!.activityId shouldBe "act-k-2"
    }

    test("F-08 EventDecoder: events of another type carry no activity; only a reversal carries a reversed entry") {
        val reversal =
            """{"eventType":"ENTRY_REVERSED","entryId":50,"idempotencyKey":"rev","reversesEntryId":42,"reason":"x"}"""
        decode(reversal) shouldBe null
        reversedId(reversal) shouldBe 42
        reversedId(full) shouldBe null
        decode("""{"eventType":"SOMETHING_ELSE","entryId":1}""") shouldBe null
        reversedId("""{"eventType":"SOMETHING_ELSE","reversesEntryId":3}""") shouldBe null
        shouldThrow<NoSuchElementException> { decode("""{"entryId":1}""") }
        shouldThrow<NoSuchElementException> { reversedId("""{"entryId":1}""") }
    }

    fun poolStoreOf(
        rows: List<List<Any>>,
        sqls: MutableList<String>,
        closes: MutableList<String> = mutableListOf(),
    ): DataSource {
        fun rs(): ResultSet {
            var at = -1
            return Proxy.newProxyInstance(
                ResultSet::class.java.classLoader,
                arrayOf(ResultSet::class.java),
                InvocationHandler { _, m, a ->
                    when (m.name) {
                        "next" -> ++at < rows.size
                        "getString" -> rows[at][(a!![0] as Int) - 1] as String
                        "getLong" -> rows[at][(a!![0] as Int) - 1] as Long
                        "close" -> closes.add("resultSet")
                        else -> throw UnsupportedOperationException(m.name)
                    }
                },
            ) as ResultSet
        }

        fun st(): Statement =
            Proxy.newProxyInstance(
                Statement::class.java.classLoader,
                arrayOf(Statement::class.java),
                InvocationHandler { _, m, a ->
                    when (m.name) {
                        "executeQuery" -> {
                            sqls += a!![0] as String
                            rs()
                        }
                        "close" -> closes.add("statement")
                        else -> throw UnsupportedOperationException(m.name)
                    }
                },
            ) as Statement

        fun conn(): Connection =
            Proxy.newProxyInstance(
                Connection::class.java.classLoader,
                arrayOf(Connection::class.java),
                InvocationHandler { _, m, _ ->
                    when (m.name) {
                        "createStatement" -> st()
                        "close" -> closes.add("connection")
                        else -> throw UnsupportedOperationException(m.name)
                    }
                },
            ) as Connection
        return Proxy.newProxyInstance(
            DataSource::class.java.classLoader,
            arrayOf(DataSource::class.java),
            InvocationHandler { _, m, _ ->
                if (m.name == "getConnection") conn() else throw UnsupportedOperationException(m.name)
            },
        ) as DataSource
    }

    test("F-08 PoolStore.pools: columns map to key, shares and total ACB; history is empty; no rows is an empty map") {
        val sqls = mutableListOf<String>()
        val closes = mutableListOf<String>()
        val rows = listOf(listOf("TP-1", "SYN-A", 5_000_000L, 123_456L), listOf("TP-2", "SYN-B", 0L, 0L))
        val pools = PoolStore(poolStoreOf(rows, sqls, closes)).pools()
        // Connection, statement and result set are all closed again.
        closes.sorted() shouldBe listOf("connection", "resultSet", "statement")
        pools shouldBe
            mapOf(
                PoolKey("TP-1", "SYN-A") to AcbPool(PoolKey("TP-1", "SYN-A"), 5_000_000L, 123_456L, emptyList()),
                PoolKey("TP-2", "SYN-B") to AcbPool(PoolKey("TP-2", "SYN-B"), 0L, 0L, emptyList()),
            )
        sqls.single() shouldBe "SELECT taxpayer_id, security_id, shares, total_acb FROM calc.pool"
        PoolStore(poolStoreOf(emptyList(), mutableListOf())).pools() shouldBe emptyMap()
    }
})
