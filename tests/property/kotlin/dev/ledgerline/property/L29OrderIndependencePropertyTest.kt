package dev.ledgerline.property

import dev.ledgerline.calc.PoolKey
import dev.ledgerline.core.Activity
import dev.ledgerline.testsupport.L29Api
import dev.ledgerline.testsupport.L29Api.byLine
import dev.ledgerline.testsupport.L29Demo
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldMatch
import io.kotest.property.Arb
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlin.random.Random

/**
 * L-29 order independence (invariant 6) and key stability (invariants 2 and 5) over the owner's synthetic demo file.
 * Source: docs/stories/L-29 AC13 and AC14. No expected value is written by hand: the same 46 rows are read in a
 * seeded random order and everything must come out equal to the file order. A failing seed replays.
 *
 * Properties, for every seed:
 * 1. the multiset of activities and the set of idempotency keys are equal (the occurrence index of the two identical
 *    NVDA rows makes no difference, since the rows are identical);
 * 2. every key matches `^[A-Za-z0-9._:-]{1,64}$` and keys are distinct;
 * 3. CAD pools and the replay output hash are equal and the replay rejects nothing;
 * 4. a random subset of the rows keeps its keys: each key of the subset is a key of the full file;
 * 5. the preview of the shuffled file counts the same (46 NEW), and against the ledger holding file order it is all
 *    DUPLICATE.
 * `sourceSeq` is excluded from 1 only: the story ties it to date and time, which AC13 tests separately.
 */
class L29OrderIndependencePropertyTest : FunSpec({
    val seeds = Arb.long()
    val tp = L29Demo.TP
    val base = L29Api.parse(L29Demo.text)

    fun Activity.noSeq(): Activity = copy(sourceSeq = 0L)

    test("L-29 invariant 6: a shuffled file gives the same activities, keys, pools and replay hash") {
        val replay = L29Api.replay(L29Api.posted(base, L29Api::isCad))
        checkAll(60, seeds) { seed ->
            val r = L29Api.parse(L29Demo.shuffled(seed))
            r.rejections.shouldBeEmpty()
            r.fileErrors.shouldBeEmpty()
            r.activities.map { it.noSeq() }.sortedBy { it.idempotencyKey } shouldBe
                base.activities.map { it.noSeq() }.sortedBy { it.idempotencyKey }
            val keys = r.activities.map { it.idempotencyKey }
            keys.toSet().size shouldBe keys.size
            keys.forEach { it shouldMatch L29Api.KEY_PATTERN }
            val shuffled = L29Api.replay(L29Api.posted(r, L29Api::isCad))
            shuffled.rejections.shouldBeEmpty()
            shuffled.pools shouldBe replay.pools
            shuffled.outputHash shouldBe replay.outputHash
            shuffled.pools.getValue(PoolKey(tp, "XEQT")).shares shouldBe 102_375_000L
        }
    }

    test("L-29 invariant 7: no ordering of the whole file turns a sale into an over-sell") {
        checkAll(60, seeds) { seed ->
            val r = L29Api.parse(L29Demo.shuffled(seed))
            r.activities.size shouldBe 46
            L29Api.replay(L29Api.posted(r)).rejections.shouldBeEmpty()
        }
    }

    test("L-29 invariant 2: a subset of the rows keeps its keys; the preview of any order is 46 NEW") {
        val fullKeys = base.activities.map { it.idempotencyKey }.toSet()
        checkAll(60, seeds) { seed ->
            val rnd = Random(seed)
            val subset = L29Demo.rows.filter { rnd.nextInt(3) != 0 }.shuffled(rnd)
            val r = L29Api.parse(L29Demo.file(subset))
            r.rejections.shouldBeEmpty()
            (r.activities.map { it.idempotencyKey }.toSet() - fullKeys).shouldBeEmpty()
            L29Api.classify(L29Demo.shuffled(seed)).let { listOf(it.rowsRead, it.new, it.rejected) } shouldBe
                listOf(46, 46, 0)
        }
    }

    test("L-29 invariant 2: a file read in any order is all DUPLICATE against the ledger that holds file order") {
        val held = L29Api.stored(L29Demo.text)
        checkAll(40, seeds) { seed ->
            val r = L29Api.classify(L29Demo.shuffled(seed), held)
            listOf(r.rowsRead, r.new, r.duplicates, r.conflicts) shouldBe listOf(46, 0, 46, 0)
            L29Api.parse(L29Demo.shuffled(seed)).byLine().size shouldBe 46
        }
    }
})
