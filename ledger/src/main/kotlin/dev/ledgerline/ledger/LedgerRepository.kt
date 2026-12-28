package dev.ledgerline.ledger

import dev.ledgerline.core.Activity
import dev.ledgerline.ledger.outbox.OutboxLimits
import dev.ledgerline.ledger.outbox.OutboxWrites
import java.sql.Connection
import java.sql.SQLException
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

/**
 * The append-only ledger store. Works with connections that run as role `ledgerline_app` (SELECT and INSERT only).
 * Each append is one transaction; appends are serialised by a transaction-scoped advisory lock, so
 * [PostedEntry.sequence] increases in commit order (draft ADR 0005). An append whose outbox event would exceed
 * [maxEventBytes] throws [dev.ledgerline.ledger.outbox.EventTooLargeException] and writes nothing (OWNER-INPUT: C27).
 */
class LedgerRepository(
    private val dataSource: DataSource,
    val maxEventBytes: Int = OutboxLimits.DEFAULT_MAX_EVENT_BYTES,
) {
    init {
        OutboxLimits.requireValid(maxEventBytes)
    }

    /** Posts [activity] as one entry with the lines from [Posting.linesFor]. */
    fun post(activity: Activity): PostedEntry =
        append(
            EntryRequest(
                activity.idempotencyKey,
                activity.effectiveDate,
                activity.sourceSeq,
                Posting.linesFor(activity),
            ),
        )

    /** Direct posting API. Refuses unbalanced lines with [UnbalancedEntryException] before touching the database. */
    fun append(request: EntryRequest): PostedEntry {
        require(request.idempotencyKey.isNotBlank()) { "idempotencyKey is blank" }
        Posting.requireBalanced(request.lines)
        return dataSource.connection.use { c -> EntryStore.inTransaction(c) { EntryStore.insert(c, request) } }
    }

    /**
     * The idempotent funnel (ADR 0001, story L-02). In one transaction: a new key posts the entry, its activity row
     * (payload hash, `recordedAt`) and one outbox row; a known key with the same [PayloadHash] changes nothing and
     * returns the original ids; a known key with another hash changes nothing and is a [SubmitOutcome.Mismatch].
     *
     * Lines are computed before anything is written, so an activity the ledger refuses (for example
     * [ZeroAmountException]) throws without consuming its key (OWNER-INPUT: C21). Concurrent submissions of one key
     * are serialised by the append lock; the unique constraints on `ledger.entry` and `ledger.activity` are the
     * backstop, and a 23505 is answered by reading the winner's row.
     */
    fun submit(
        activity: Activity,
        recordedAt: Instant,
    ): SubmitOutcome = dataSource.connection.use { c -> submitOn(c, activity, recordedAt) }

    /**
     * [submit] for many activities: chunks of [BatchSubmit.CHUNK] rows, each in one transaction with one append-lock
     * acquisition and JDBC batch inserts. Results are per row, in input order, identical to calling [submit] row by row.
     */
    fun submitAll(
        activities: List<Activity>,
        recordedAt: Instant,
    ): List<BatchResult> =
        dataSource.connection.use {
                c ->
            BatchSubmit(this, maxEventBytes).submitAll(c, activities, recordedAt)
        }

    /** [submit] on the caller's connection, one transaction per call (and one retry on a unique violation). */
    internal fun submitOn(
        c: Connection,
        activity: Activity,
        recordedAt: Instant,
    ): SubmitOutcome {
        val request =
            EntryRequest(
                activity.idempotencyKey,
                activity.effectiveDate,
                activity.sourceSeq,
                Posting.linesFor(activity),
            )
        Posting.requireBalanced(request.lines)
        val hash = PayloadHash.of(activity)

        fun attempt() = EntryStore.inTransaction(c) { submitOnce(c, activity, request, hash, recordedAt) }
        return try {
            attempt()
        } catch (e: SQLException) {
            if (e.sqlState != UNIQUE_VIOLATION) throw e
            attempt()
        }
    }

    /** The accepted activity for [idempotencyKey] as first stored, or null. */
    fun findActivity(idempotencyKey: String): ActivityRecord? =
        dataSource.connection.use { c ->
            c.prepareStatement("SELECT $ACTIVITY_COLUMNS FROM ledger.activity WHERE idempotency_key = ?").use { st ->
                st.setString(1, idempotencyKey)
                st.executeQuery().use { rs -> if (rs.next()) rs.toActivityRecord() else null }
            }
        }

    /** L-30: the entry with [entrySequence], read with SELECTs only on one read-only connection; null if unknown. */
    fun entryDetail(entrySequence: Long): EntryDetail? =
        dataSource.connection.use { c ->
            c.isReadOnly = true
            try {
                val entry = EntryStore.loadEntry(c, entrySequence) ?: return@use null
                val reversal = EntryStore.reversalOf(c, entrySequence)
                val status =
                    if (reversal == null) {
                        EntryStatus(
                            EntryState.POSTED,
                            null,
                        )
                    } else {
                        EntryStatus(EntryState.REVERSED, reversal)
                    }
                val sql = "SELECT $ACTIVITY_COLUMNS FROM ledger.activity WHERE entry_id = ?"
                val activity =
                    c.prepareStatement(sql).use { st ->
                        st.setLong(1, entrySequence)
                        st.executeQuery().use { rs -> if (rs.next()) rs.toActivityRecord() else null }
                    }
                EntryDetail(entry, status, activity)
            } finally {
                c.isReadOnly = false
            }
        }

    /**
     * Runs [block] on one read-only, repeatable-read transaction (L-20 preview): the connection is marked read-only, so
     * the database refuses any write, and both reads see the same ledger state.
     */
    fun <T> readOnly(block: (LedgerReader) -> T): T =
        dataSource.connection.use { c ->
            c.isReadOnly = true
            c.autoCommit = false
            c.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
            try {
                block(LedgerReader(c))
            } finally {
                c.rollback()
                c.transactionIsolation = Connection.TRANSACTION_READ_COMMITTED
                c.autoCommit = true
                c.isReadOnly = false
            }
        }

    /**
     * Runs [block] while holding a session-level advisory lock that every [withImportLock] caller shares (L-20), so two
     * imports of a file never interleave. It is a different lock from the append lock that [submit] takes. The lock
     * holder never needs a second connection: [block] submits rows through the [Submitter] it is given, which runs on
     * the lock's own connection, one transaction (and one append-lock acquisition) per row, exactly as [submit] does.
     * Lock order is import lock, then append lock, everywhere. The lock is released in `finally`, and by the database if
     * the connection drops.
     */
    fun <T> withImportLock(block: (Submitter) -> T): T {
        val c = dataSource.connection
        var released = false
        try {
            c.autoCommit = true
            c.prepareStatement("SELECT pg_advisory_lock(?)").use {
                it.setLong(1, IMPORT_LOCK)
                it.execute()
            }
            var failure: Throwable? = null
            val result =
                try {
                    block(
                        object : Submitter {
                            override fun submit(
                                activity: Activity,
                                recordedAt: Instant,
                            ) = submitOn(c, activity, recordedAt)

                            override fun submitAll(
                                activities: List<Activity>,
                                recordedAt: Instant,
                            ) = BatchSubmit(this@LedgerRepository, maxEventBytes).submitAll(c, activities, recordedAt)
                        },
                    )
                } catch (e: Throwable) {
                    failure = e
                    null
                }
            try {
                c.autoCommit = true
                check(unlocked(c)) { "pg_advisory_unlock returned false: the import lock was not held" }
                released = true
            } catch (e: Throwable) {
                failure?.addSuppressed(e) ?: run { failure = e }
            }
            failure?.let { throw it }
            @Suppress("UNCHECKED_CAST")
            return result as T
        } finally {
            // A connection that may still hold the session lock must never go back to the pool.
            if (!released) runCatching { c.abort(Runnable::run) }
            runCatching { c.close() }
        }
    }

    private fun unlocked(c: Connection): Boolean =
        c.prepareStatement("SELECT pg_advisory_unlock(?)").use {
            it.setLong(1, IMPORT_LOCK)
            it.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
        }

    /** Every entry with its lines, in ascending sequence. */
    fun entries(): List<PostedEntry> = dataSource.connection.use { c -> EntryStore.loadEntries(c, "", 0L) }

    /** Every entry in the order calculation and replay use: see [CanonicalOrder]. */
    fun entriesInCanonicalOrder(): List<PostedEntry> = CanonicalOrder.sort(entries())

    /**
     * OWNER-INPUT: C19. The entries replay and calculation apply: canonical order without any reversed entry or its
     * reversal (they net to zero, invariant 4). The ledger still stores and lists both rows; see [CanonicalOrder.forReplay].
     */
    fun entriesForReplay(): List<PostedEntry> = CanonicalOrder.forReplay(entries())

    /**
     * Reverses entry [entrySequence] with one appended entry keyed [reversalKey]: the original's lines with the sides
     * swapped, carrying the original's effective date and source sequence (OWNER-INPUT: C17). The same key and entry
     * again returns the existing reversal. Refusals throw [ReversalRefusedException]; nothing is written.
     */
    fun reverse(
        entrySequence: Long,
        reversalKey: String,
        reason: String,
    ): PostedEntry {
        requireReversalArguments(reversalKey, reason)
        return dataSource.connection.use { c ->
            EntryStore.inTransaction(c) {
                EntryStore.lockAppends(c)
                EntryStore.existingReversal(c, entrySequence, reversalKey)
                    ?: EntryStore.appendReversal(c, entrySequence, reversalKey, reason, null, maxEventBytes)
            }
        }
    }

    /** Whether [entrySequence] is reversed, derived from the reversal's link row. Unknown entry: IllegalArgumentException. */
    fun statusOf(entrySequence: Long): EntryStatus =
        dataSource.connection.use { c ->
            requireNotNull(EntryStore.loadEntry(c, entrySequence)) { "no entry with sequence $entrySequence" }
            c.prepareStatement("SELECT reversal_entry_id FROM ledger.reversal WHERE original_entry_id = ?").use { st ->
                st.setLong(1, entrySequence)
                st.executeQuery().use { rs ->
                    if (rs.next()) {
                        EntryStatus(
                            EntryState.REVERSED,
                            rs.getLong(1),
                        )
                    } else {
                        EntryStatus(EntryState.POSTED, null)
                    }
                }
            }
        }

    /**
     * Reverses [entrySequence] (as [reverse], keyed [correctionKey]) and posts [replacement] in one transaction; if
     * either fails neither is written. The same [correctionKey] again returns the existing result.
     */
    fun correct(
        entrySequence: Long,
        correctionKey: String,
        reason: String,
        replacement: Activity,
    ): CorrectionResult {
        requireReversalArguments(correctionKey, reason)
        val request =
            EntryRequest(
                replacement.idempotencyKey,
                replacement.effectiveDate,
                replacement.sourceSeq,
                Posting.linesFor(replacement),
            )
        require(request.idempotencyKey.isNotBlank()) { "idempotencyKey is blank" }
        Posting.requireBalanced(request.lines)
        return dataSource.connection.use { c ->
            EntryStore.inTransaction(c) {
                EntryStore.lockAppends(c)
                val existing = EntryStore.existingReversal(c, entrySequence, correctionKey)
                if (existing != null) {
                    val posted = EntryStore.findByKey(c, request.idempotencyKey)
                    val same = posted?.let { it.effectiveDate == request.effectiveDate && it.lines == request.lines }
                    check(posted != null && same == true) {
                        "idempotency key $correctionKey was not used for a correction with this replacement"
                    }
                    CorrectionResult(existing, posted)
                } else {
                    val reversal =
                        EntryStore.appendReversal(
                            c,
                            entrySequence,
                            correctionKey,
                            reason,
                            ShareHoldings.Replacement(request),
                            maxEventBytes,
                        )
                    val posted = EntryStore.insert(c, request)
                    // B-029: record the pair so the consumer judges the correction as one unit.
                    c.prepareStatement(
                        "INSERT INTO ledger.correction (reversal_entry_id, replacement_entry_id) VALUES (?, ?)",
                    ).use {
                        it.setLong(1, reversal.sequence)
                        it.setLong(2, posted.sequence)
                        it.executeUpdate()
                    }
                    // OWNER-INPUT: C25: the replacement is published like any posted activity.
                    // B-029: the replacement also gets its ledger.activity row, like any submitted activity. The calc
                    // consumer replays from that table, so without the row the replacement never reaches a pool.
                    val activityId = UUID.randomUUID().toString()
                    EntryStore.insertActivity(
                        c,
                        activityId,
                        posted.sequence,
                        PayloadHash.of(replacement),
                        Instant.now(),
                        replacement,
                    )
                    OutboxWrites.activityPosted(c, posted, activityId, replacement, maxEventBytes)
                    CorrectionResult(reversal, posted)
                }
            }
        }
    }

    private fun requireReversalArguments(
        key: String,
        reason: String,
    ) {
        require(key.isNotBlank()) { "idempotencyKey is blank" }
        require(reason.isNotBlank()) { "reason is blank" }
    }

    private fun submitOnce(
        c: Connection,
        activity: Activity,
        request: EntryRequest,
        hash: String,
        recordedAt: Instant,
    ): SubmitOutcome {
        EntryStore.lockAppends(c)
        c.prepareStatement("SELECT activity_id, entry_id, payload_hash FROM ledger.activity WHERE idempotency_key = ?")
            .use { st ->
                st.setString(1, activity.idempotencyKey)
                st.executeQuery().use { rs ->
                    if (rs.next()) {
                        return if (rs.getString(3) == hash) {
                            SubmitOutcome.Duplicate(rs.getString(1), rs.getLong(2))
                        } else {
                            SubmitOutcome.Mismatch
                        }
                    }
                }
            }
        val entry = EntryStore.insertEntry(c, request)
        val activityId = UUID.randomUUID().toString()
        EntryStore.insertActivity(c, activityId, entry.sequence, hash, recordedAt, activity)
        OutboxWrites.activityPosted(c, entry, activityId, activity, maxEventBytes)
        return SubmitOutcome.Posted(activityId, entry.sequence)
    }

    internal fun lockAppends(c: Connection) = EntryStore.lockAppends(c)

    internal fun <T> inTransaction(
        c: Connection,
        block: () -> T,
    ): T = EntryStore.inTransaction(c, block)

    private companion object {
        /** Advisory lock key that serialises whole-file imports ("LEDGRIMP" in ASCII). */
        const val IMPORT_LOCK = 0x4C45444752494D50L
        const val UNIQUE_VIOLATION = "23505"
    }
}
