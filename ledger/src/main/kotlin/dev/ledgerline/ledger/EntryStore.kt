package dev.ledgerline.ledger

import dev.ledgerline.core.Activity
import dev.ledgerline.ledger.outbox.OutboxWrites
import java.sql.Connection
import java.time.Instant
import java.time.LocalDate

/** Connection-level ledger reads and appends shared by [LedgerRepository] and [BatchSubmit]. Callers own transactions. */
internal object EntryStore {
    /** Advisory lock key that serialises appends ("LEDGERLN" in ASCII). */
    const val APPEND_LOCK = 0x4C45444745524C4EL

    private const val ENTRY_WITH_LINES =
        "WITH e AS (INSERT INTO ledger.entry (idempotency_key, effective_date, source_seq) VALUES (?, ?, ?) " +
            "RETURNING entry_id), " +
            "l AS (INSERT INTO ledger.line (entry_id, line_no, account, unit, side, amount) " +
            "SELECT e.entry_id, t.n, t.account, t.unit, t.side, t.amount " +
            "FROM e, unnest(?::int4[], ?::text[], ?::text[], ?::text[], ?::int8[]) " +
            "AS t(n, account, unit, side, amount)) " +
            "SELECT entry_id FROM e"

    /**
     * The reversal already stored under [key], if it reverses [entrySequence]. A key that exists for anything else is
     * refused: OWNER-INPUT: C18, a key stays bound to its first payload forever, even after that entry is reversed.
     */
    fun existingReversal(
        c: Connection,
        entrySequence: Long,
        key: String,
    ): PostedEntry? {
        val existing = findByKey(c, key) ?: return null
        check(existing.reversesSequence == entrySequence) {
            "idempotency key $key is already bound to a different payload (entry ${existing.sequence})"
        }
        return existing
    }

    /** Runs the refusal checks, then appends the reversal entry and its link row. The append lock is held. */
    fun appendReversal(
        c: Connection,
        entrySequence: Long,
        key: String,
        reason: String,
        replacement: ShareHoldings.Replacement?,
        maxEventBytes: Int,
    ): PostedEntry {
        val original =
            loadEntry(c, entrySequence)
                ?: throw ReversalRefusedException(ReversalRefusedException.UNKNOWN_ENTRY, entrySequence)
        // OWNER-INPUT: C16 reversing a reversal is refused.
        if (original.reversesSequence != null) {
            throw ReversalRefusedException(ReversalRefusedException.REVERSAL_OF_REVERSAL, entrySequence)
        }
        reversalOf(c, entrySequence)?.let {
            throw ReversalRefusedException(ReversalRefusedException.ALREADY_REVERSED, entrySequence, it)
        }
        ShareHoldings.requireNonNegativeWithout(c, original, replacement)
        // OWNER-INPUT: C17 the reversal carries the original's effective date and source sequence.
        val request = EntryRequest(key, original.effectiveDate, original.sourceSeq, Posting.reversalOf(original.lines))
        val reversal = insert(c, request, ReversalLink(entrySequence, reason))
        // OWNER-INPUT: C25: a reversal writes its ENTRY_REVERSED outbox row in the same transaction.
        OutboxWrites.entryReversed(c, reversal, entrySequence, reason, maxEventBytes)
        return reversal
    }

    fun reversalOf(
        c: Connection,
        entrySequence: Long,
    ): Long? =
        c.prepareStatement("SELECT reversal_entry_id FROM ledger.reversal WHERE original_entry_id = ?").use { st ->
            st.setLong(1, entrySequence)
            st.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else null }
        }

    fun loadEntry(
        c: Connection,
        entrySequence: Long,
    ): PostedEntry? = loadEntries(c, "WHERE e.entry_id = ?", entrySequence).singleOrNull()

    fun findByKey(
        c: Connection,
        key: String,
    ): PostedEntry? =
        c.prepareStatement("SELECT entry_id FROM ledger.entry WHERE idempotency_key = ?").use { st ->
            st.setString(1, key)
            st.executeQuery().use { rs -> if (rs.next()) loadEntry(c, rs.getLong(1)) else null }
        }

    /** Entries matching [where] (which binds one long parameter, or none when [where] is empty), with their lines. */
    fun loadEntries(
        c: Connection,
        where: String,
        param: Long,
    ): List<PostedEntry> =
        c.prepareStatement(
            "SELECT e.entry_id, e.idempotency_key, e.effective_date, e.source_seq, " +
                "l.account, l.unit, l.side, l.amount, rv.original_entry_id " +
                "FROM ledger.entry e JOIN ledger.line l ON l.entry_id = e.entry_id " +
                "LEFT JOIN ledger.reversal rv ON rv.reversal_entry_id = e.entry_id " +
                "$where ORDER BY e.entry_id, l.line_no",
        ).use { st ->
            if (where.isNotEmpty()) st.setLong(1, param)
            st.executeQuery().use { rs ->
                val entries = mutableListOf<PostedEntry>()
                var lines = mutableListOf<LedgerLine>()
                while (rs.next()) {
                    val id = rs.getLong(1)
                    if (entries.lastOrNull()?.sequence != id) {
                        lines = mutableListOf()
                        val date = rs.getObject(3, LocalDate::class.java)
                        val reverses = rs.getObject(9, java.lang.Long::class.java)?.toLong()
                        entries += PostedEntry(id, rs.getString(2), date, rs.getLong(4), lines, reverses)
                    }
                    val side = Side.valueOf(rs.getString(7))
                    lines += LedgerLine(rs.getString(5), rs.getString(6), side, rs.getLong(8))
                }
                entries.map { it.copy(lines = it.lines.toList()) }
            }
        }

    fun insertActivity(
        c: Connection,
        activityId: String,
        entryId: Long,
        hash: String,
        recordedAt: Instant,
        a: Activity,
    ) {
        c.prepareStatement(ActivityRows.INSERT).use { st ->
            ActivityRows.bind(st, activityId, entryId, hash, recordedAt, a)
            st.executeUpdate()
        }
    }

    fun lockAppends(c: Connection) {
        c.prepareStatement("SELECT pg_advisory_xact_lock(?)").use {
            it.setLong(1, APPEND_LOCK)
            it.execute()
        }
    }

    /** The link row that makes an entry a reversal of [originalSequence]. */
    class ReversalLink(val originalSequence: Long, val reason: String)

    fun insert(
        c: Connection,
        request: EntryRequest,
        link: ReversalLink? = null,
    ): PostedEntry {
        lockAppends(c)
        return insertEntry(c, request, link)
    }

    fun insertEntry(
        c: Connection,
        request: EntryRequest,
        link: ReversalLink? = null,
    ): PostedEntry {
        // One statement (one round trip) inserts the entry and all its lines; the CTE returns the new entry_id.
        val lines = request.lines
        val sequence =
            c.prepareStatement(ENTRY_WITH_LINES).use { st ->
                st.setString(1, request.idempotencyKey)
                st.setObject(2, request.effectiveDate)
                st.setLong(3, request.sourceSeq)
                st.setArray(4, c.createArrayOf("int4", Array<Any>(lines.size) { it + 1 }))
                st.setArray(5, c.createArrayOf("text", Array<Any>(lines.size) { lines[it].account }))
                st.setArray(6, c.createArrayOf("text", Array<Any>(lines.size) { lines[it].unit }))
                st.setArray(7, c.createArrayOf("text", Array<Any>(lines.size) { lines[it].side.name }))
                st.setArray(8, c.createArrayOf("int8", Array<Any>(lines.size) { lines[it].amount }))
                st.executeQuery().use { rs ->
                    rs.next()
                    rs.getLong(1)
                }
            }
        link?.let {
            c.prepareStatement(
                "INSERT INTO ledger.reversal (reversal_entry_id, original_entry_id, reason) VALUES (?, ?, ?)",
            ).use { st ->
                st.setLong(1, sequence)
                st.setLong(2, it.originalSequence)
                st.setString(3, it.reason)
                st.execute()
            }
        }
        return PostedEntry(
            sequence,
            request.idempotencyKey,
            request.effectiveDate,
            request.sourceSeq,
            request.lines,
            link?.originalSequence,
        )
    }

    fun <T> inTransaction(
        c: Connection,
        block: () -> T,
    ): T {
        val previous = c.autoCommit
        c.autoCommit = false
        try {
            val result = block()
            c.commit()
            return result
        } catch (e: Throwable) {
            c.rollback()
            throw e
        } finally {
            c.autoCommit = previous
        }
    }
}
