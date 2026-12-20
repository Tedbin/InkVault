package com.inkvault.core.decode

import com.inkvault.model.PageLayout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * PrefetchEngine behaviour, driven entirely by a TestScope and a fake decoder whose decodes
 * gate on CompletableDeferreds — no real clock, no Bitmaps (no Robolectric in core/decode by
 * design). Asserts decode counts for a scroll pattern, prompt reversal cancellation, the
 * shared-budget invariant across a synthetic 200-page book, and both book ends.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PrefetchEngineTest {

    /** A fake decode that records starts, and can be held at a page or released at will. */
    private class FakeDecode {
        val started = mutableListOf<Int>()
        val cancelled = mutableListOf<Int>()
        /**
         * Pages whose decode actually RETURNED an outcome.
         *
         * Distinct from [started]: a decode that has started but is parked on the window's
         * stage has not run, and a test that only watched `started` would call that
         * "finished" and pass while the ordering it meant to pin was broken.
         */
        val finished = mutableListOf<Int>()
        val gates = mutableMapOf<Int, CompletableDeferred<Unit>>()
        var autoComplete = true
        /** Pages whose decode reports OutOfMemory instead of completing. */
        val oomPages = mutableSetOf<Int>()
        /** Pages that park non-cancellably and THEN report OutOfMemory when released. */
        val parkThenOomPages = mutableSetOf<Int>()
        /** Pages whose decode reports Unreadable instead of completing. */
        val unreadablePages = mutableSetOf<Int>()
        /** Pages that park NON-cancellably, like a blocking native decodeRegion. */
        val nonCancellablePages = mutableSetOf<Int>()

        suspend fun decode(page: Int): DecodeOutcome {
            started += page
            val early: DecodeOutcome? = when {
                page in oomPages -> DecodeOutcome.OutOfMemory
                page in unreadablePages -> DecodeOutcome.Unreadable
                autoComplete -> DecodeOutcome.Decoded(FAKE_IMAGE)
                else -> null
            }
            if (early != null) {
                finished += page
                return early
            }
            val outcome = parkAndDecode(page)
            finished += page
            return outcome
        }

        /**
         * Parks on the page's gate, then reports Decoded. The non-cancellable variant
         * models the real decoder: a blocking native call does not observe the job's
         * cancellation until it returns, so withContext(NonCancellable) keeps the gate
         * await running to completion even under cancel().
         */
        private suspend fun parkAndDecode(page: Int): DecodeOutcome {
            val gate = gates.getOrPut(page) { CompletableDeferred() }
            if (page in nonCancellablePages || page in parkThenOomPages) {
                withContext(kotlinx.coroutines.NonCancellable) { gate.await() }
                return if (page in parkThenOomPages) {
                    DecodeOutcome.OutOfMemory
                } else {
                    DecodeOutcome.Decoded(FAKE_IMAGE)
                }
            }
            try {
                gate.await()
            } catch (e: kotlinx.coroutines.CancellationException) {
                cancelled += page
                throw e
            }
            return DecodeOutcome.Decoded(FAKE_IMAGE)
        }
    }

    private class Harness(
        val scope: TestScope,
        val decode: FakeDecode,
        val engine: PrefetchEngine,
        val budget: java.util.concurrent.atomic.AtomicLong,
        val tileBytes: java.util.concurrent.atomic.AtomicLong,
        val evicted: MutableList<Int>,
        /** Every (page, staged bytes or null) the engine's decodes actually claimed. */
        val stagedClaims: MutableList<Pair<Int, ByteArray?>>,
    )

    private fun TestScope.harness(
        budgetBytes: Long = 1_000_000,
        pageBytes: Long = 100_000,
        decodeDispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
        batch: (suspend (List<Int>) -> Map<Int, ByteArray?>?)? = null,
        onStagedClaim: (Int, ByteArray?) -> Unit = { _, _ -> },
    ): Harness {
        val decode = FakeDecode()
        val budget = java.util.concurrent.atomic.AtomicLong(budgetBytes)
        val tile = java.util.concurrent.atomic.AtomicLong(0)
        val evicted = mutableListOf<Int>()
        val claims = mutableListOf<Pair<Int, ByteArray?>>()
        // Held so the decode lambda can claim from the engine it is a member of: the two are
        // mutually referential, and a lateinit would hide the ordering this actually has.
        var engineRef: PrefetchEngine? = null
        val engine = PrefetchEngine(
            scope = this,
            decodeDispatcher = decodeDispatcher,
            budgetBytes = { budget.get() },
            tileBytes = { tile.get() },
            pageBytesEstimate = { pageBytes },
            onDecoded = { _, est, _ -> est },
            prefetchWindow = batch,
            decode = { page ->
                // Stands in for the host's claim in ReaderViewModel.pageImage: the engine
                // stages bytes, and whoever decodes has to take them. Without this the
                // staging path would look exercised in a test and never actually feed a
                // decode, which is the "built but never called" defect one level down.
                //
                // A null claim is the single-read path: the host falls back to
                // source.openPage(index) when this yields nothing. Recording it is what lets
                // a test assert the fallback was NOT taken for a batch-served page.
                val claimed = engineRef?.takeStagedBytes(page)
                claims += page to claimed
                onStagedClaim(page, claimed)
                decode.decode(page)
            },
        )
        engineRef = engine
        engine.onEvicted = { page, _ -> evicted += page }
        return Harness(this, decode, engine, budget, tile, evicted, claims)
    }

    @Test
    fun `a settle forward decodes the window ahead once`() = runTest {
        val h = harness()
        h.engine.onSettled(10, 200, PageLayout.SINGLE, depth = 3)
        advanceUntilIdle()
        assertEquals(listOf(11, 12, 13), h.decode.started)
    }

    @Test
    fun `a contiguous window is fetched in ONE batch call, not one per page`() = runTest {
        // The defect class this exists to catch: a batch reader that is built, wired and
        // correct, and never called. The window must reach the host's batch supplier as a
        // SINGLE request for the whole run, because one request is the entire saving.
        val asked = mutableListOf<List<Int>>()
        val h = harness(
            batch = { pages ->
                asked += pages
                pages.associateWith { byteArrayOf(1, 2, 3) }
            },
        )
        h.engine.onSettled(10, 200, PageLayout.SINGLE, depth = 3)
        advanceUntilIdle()
        assertEquals(listOf(listOf(11, 12, 13)), asked)
    }

    @Test
    fun `a decoded page consumes the bytes staged for it`() = runTest {
        // Without the claim the staging map would fill and never drain: the batch read would
        // happen, and the decode would then read the same page again from the archive. That
        // is strictly worse than not batching at all.
        val claimed = mutableMapOf<Int, ByteArray?>()
        val h = harness(
            batch = { pages -> pages.associateWith { byteArrayOf(7, 7) } },
            onStagedClaim = { page, bytes -> claimed[page] = bytes },
        )
        h.engine.onSettled(10, 200, PageLayout.SINGLE, depth = 3)
        advanceUntilIdle()
        assertEquals(listOf(11, 12, 13), claimed.keys.toList())
        assertTrue(claimed.values.all { it != null && it.size == 2 })
        assertEquals(0, h.engine.stagedPageCount)
    }

    @Test
    fun `staged bytes are claimed once, so a re-decode reads for itself`() = runTest {
        val h = harness(batch = { pages -> pages.associateWith { byteArrayOf(7) } })
        h.engine.onSettled(10, 200, PageLayout.SINGLE, depth = 3)
        advanceUntilIdle()
        assertEquals(0, h.engine.stagedPageCount)
        // The map was drained by the decodes, so a second claim finds nothing.
        assertNull(h.engine.takeStagedBytes(11))
    }

    @Test
    fun `a source with no batch reader decodes exactly as before`() = runTest {
        // The regression guard for the whole optimisation: a null batch supplier must be
        // invisible. Same pages, same order, no staging.
        val h = harness(batch = null)
        h.engine.onSettled(10, 200, PageLayout.SINGLE, depth = 3)
        advanceUntilIdle()
        assertEquals(listOf(11, 12, 13), h.decode.started)
        assertEquals(0, h.engine.stagedPageCount)
    }

    @Test
    fun `a batch that returns fewer pages than asked stages nothing`() = runTest {
        // A short map means a page was unreadable. Staging a partial window would leave the
        // decodes for the missing pages reading individually anyway, while claiming the
        // window was batched -- so the honest answer is to stage nothing at all.
        val h = harness(batch = { pages -> pages.dropLast(1).associateWith { byteArrayOf(1) } })
        h.engine.onSettled(10, 200, PageLayout.SINGLE, depth = 3)
        advanceUntilIdle()
        assertEquals(0, h.engine.stagedPageCount)
        assertEquals(listOf(11, 12, 13), h.decode.started)
    }

    @Test
    fun `a batch that throws stages nothing and does not fail the pages`() = runTest {
        val h = harness(batch = { throw java.io.IOException("archive went away") })
        h.engine.onSettled(10, 200, PageLayout.SINGLE, depth = 3)
        advanceUntilIdle()
        assertEquals(listOf(11, 12, 13), h.decode.started)
        assertEquals(0, h.engine.stagedPageCount)
    }

    @Test
    fun `a spread window is batched, and DOUBLE starts after the spread it lands on`() = runTest {
        // Settling on 4 shows the spread 4-5, so the window starts at 6 -- the cursor advances
        // by the step, not by one. Worth pinning rather than assuming: if DOUBLE ever returned
        // a true stride-2 window the contiguity check would correctly refuse to batch it, and
        // this is the test that would notice the change first.
        val asked = mutableListOf<List<Int>>()
        val h = harness(batch = { pages -> asked += pages; pages.associateWith { byteArrayOf(1) } })
        h.engine.onSettled(4, 40, PageLayout.DOUBLE, depth = 4)
        advanceUntilIdle()
        assertEquals(listOf(listOf(6, 7, 8, 9)), asked)
    }

    @Test
    fun `both spread parities plan the same window`() = runTest {
        // Settling on 5 also shows the spread 6-7 first, so its window is [6,7,8,9] too.
        // Both parities are pinned because the two look like they ought to differ -- the
        // cursor starts at page+2 either way -- and that coincidence is worth a test rather
        // than an assumption. If DOUBLE ever changed to start after the reader's own half,
        // this is where it would show.
        val asked = mutableListOf<List<Int>>()
        val h = harness(batch = { pages -> asked += pages; pages.associateWith { byteArrayOf(1) } })
        h.engine.onSettled(5, 40, PageLayout.DOUBLE, depth = 4)
        advanceUntilIdle()
        assertEquals(listOf(listOf(6, 7, 8, 9)), asked)
    }

    @Test
    fun `a window already covered by the settled page stages nothing`() = runTest {
        // Settling on the last page of a book leaves an empty window, so there is nothing to
        // batch and nothing to ask for. The staging map must stay empty rather than
        // requesting a zero-length run.
        val asked = mutableListOf<List<Int>>()
        val h = harness(batch = { pages -> asked += pages; pages.associateWith { byteArrayOf(1) } })
        h.engine.onSettled(5, 6, PageLayout.SINGLE, depth = 3)
        advanceUntilIdle()
        assertEquals(emptyList<List<Int>>(), asked)
        assertEquals(0, h.engine.stagedPageCount)
    }

    @Test
    fun `a walk still in flight at a book switch stages nothing`() = runTest {
        // The race, not the clear. The previous version of this test settled, THEN called
        // advanceUntilIdle(), then dropped -- so the walk had already finished and staged its
        // bytes before the drop ever happened. It proved the clear works and said nothing
        // about a write that arrives after it, which is the actual defect.
        //
        // Here the batch supplier parks on a gate that is only released AFTER dropAll(), so
        // the walk is provably in flight across the switch.
        val gate = CompletableDeferred<Unit>()
        val walked = CompletableDeferred<Unit>()
        val h = harness(
            batch = { pages ->
                walked.complete(Unit)
                // NON-cancellable, and that is the whole point. openPages is a blocking JNI
                // call: cancel() is not observed until it returns, so the walk really does
                // finish and reach its `put` after the book switch. A cancellable gate here
                // would let dropAll's cancel() defeat the bug on its own and the test would
                // pass against broken code -- which is exactly what it did on first run.
                withContext(kotlinx.coroutines.NonCancellable) {
                    gate.await()
                }
                pages.associateWith { byteArrayOf(3) }
            },
        )
        h.decode.autoComplete = false            // keep the decodes from claiming early
        h.engine.onSettled(10, 200, PageLayout.SINGLE, depth = 3)
        runCurrent()                             // let the walk reach the gate
        walked.await()                           // it is now provably in flight

        h.engine.dropAll()                       // book switch, walk still running
        gate.complete(Unit)                      // now let it return
        advanceUntilIdle()

        assertEquals(
            "a walk from the old book must not stage into the new book",
            0,
            h.engine.stagedPageCount,
        )
        assertNull("and the new book's decode must find no old bytes", h.engine.takeStagedBytes(11))
    }

    @Test
    fun `a batch-served page never falls back to a single read`() = runTest {
        // The saving the whole change exists for. If a decode can reach takeStagedBytes
        // BEFORE the window's walk returns, it finds nothing, reads its page individually,
        // and the window costs N walks PLUS the batch walk -- strictly worse than before.
        // So: the batch must be asked once, and no page may take the single-read path.
        //
        // The walk is gated so it is still in flight when the decodes start, which is
        // precisely the ordering that used to lose the race. Decodes must WAIT for it.
        val gate = CompletableDeferred<Unit>()
        val h = harness(
            batch = { pages -> gate.await(); pages.associateWith { byteArrayOf(7) } },
            onStagedClaim = { _, _ -> },
        )
        h.engine.onSettled(10, 200, PageLayout.SINGLE, depth = 3)
        runCurrent()                        // decodes are launched; the walk is still gated
        assertTrue(
            "decodes must not have completed before the walk returned",
            h.decode.finished.isEmpty(),
        )
        gate.complete(Unit)                 // release the walk
        advanceUntilIdle()

        val singleReads = h.stagedClaims.filter { it.second == null }.map { it.first }
        assertEquals(
            "batch-served pages must not take the single-read path, but $singleReads did",
            emptyList<Int>(),
            singleReads,
        )
        assertEquals(
            "and every staged claim must have found its bytes",
            h.stagedClaims.size,
            h.stagedClaims.count { it.second != null },
        )
    }

    @Test
    fun `a decode waits for the walk rather than reading past it`() = runTest {
        // The ordering, stated directly: the walk is gated, so any decode that finished
        // before the gate opened provably did not have the bytes and must have read alone.
        val gate = CompletableDeferred<Unit>()
        val h = harness(
            batch = { pages -> gate.await(); pages.associateWith { byteArrayOf(7) } },
            onStagedClaim = { _, _ -> },
        )
        h.engine.onSettled(10, 200, PageLayout.SINGLE, depth = 3)
        runCurrent()
        assertEquals("no decode may complete while the walk is gated", 0, h.decode.finished.size)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals("all three must complete once the walk returns", 3, h.decode.finished.size)
        assertEquals("staged bytes must be left unclaimed, not left behind", 0, h.engine.stagedPageCount)
    }

    @Test
    fun `a page outside the window does not wait for the walk`() = runTest {
        // The on-screen page, a seek target and a thumbnail tap all reach takeStagedBytes,
        // and the walk cannot produce their bytes -- so making them wait on it would put a
        // background 10-page read in front of a user-visible page load for nothing. The
        // gate stays SHUT for this whole test.
        //
        // withTimeout, not advanceUntilIdle: a non-window page that wrongly blocks never
        // completes, so the FIRST version of this test hung the whole suite instead of
        // failing it -- which in CI reads as a timed-out job with no diagnosis. A timeout
        // turns the same regression into a named assertion failure.
        val gate = CompletableDeferred<Unit>()
        val h = harness(
            batch = { pages -> gate.await(); pages.associateWith { byteArrayOf(7) } },
        )
        h.engine.onSettled(10, 200, PageLayout.SINGLE, depth = 3)
        runCurrent()                              // window is [11,12,13]; the walk is gated

        // Page 10 is the SETTLED page, outside the window, and is what the reader shows.
        assertNull(
            "the on-screen page must not wait for a background walk",
            withTimeout(1_000) { h.engine.takeStagedBytes(10) },
        )

        // A far seek target, likewise outside the window.
        assertNull(
            "a seek target outside the window must not wait either",
            withTimeout(1_000) { h.engine.takeStagedBytes(180) },
        )

        // And a window page DOES wait, which is what the timeout above is protecting.
        val inWindow = async { h.engine.takeStagedBytes(11) }
        runCurrent()
        assertTrue("a page inside the window must still wait for the walk", !inWindow.isCompleted)
        gate.complete(Unit)
        advanceUntilIdle()
        assertTrue("and resolves once the walk returns", inWindow.isCompleted)
    }

    @Test
    fun `dropAll clears staged bytes so a new book cannot claim them`() = runTest {
        // The clear itself, kept as its own test: a walk that COMPLETED before the drop must
        // not survive it either. Separate from the race above because they fail differently.
        val h = harness(
            batch = { pages -> pages.associateWith { byteArrayOf(3) } },
            onStagedClaim = { _, _ -> },
        )
        h.decode.autoComplete = false          // park every decode so staging outlives them
        h.engine.onSettled(10, 200, PageLayout.SINGLE, depth = 3)
        advanceUntilIdle()
        h.engine.dropAll()
        assertEquals(0, h.engine.stagedPageCount)
        assertNull(h.engine.takeStagedBytes(11))
    }

    @Test
    fun `a settle on the same page plans nothing new`() = runTest {
        val h = harness()
        h.engine.onSettled(10, 200, PageLayout.SINGLE, depth = 3)
        advanceUntilIdle()
        h.decode.started.clear()
        h.engine.onSettled(10, 200, PageLayout.SINGLE, depth = 3)
        advanceUntilIdle()
        assertTrue(h.decode.started.isEmpty())
    }

    @Test
    fun `reversal cancels in-flight pages now behind, promptly`() = runTest {
        val h = harness()
        h.decode.autoComplete = false
        h.engine.onSettled(10, 200, PageLayout.SINGLE, depth = 3)
        advanceUntilIdle() // 11, 12, 13 started, all parked on their gates
        assertEquals(listOf(11, 12, 13), h.decode.started)
        // Reader turns back: 11-13 are now behind. The cancel must land without any gate
        // being released — that is the "no orphaned decode finishing into a cache nobody
        // will read" requirement.
        h.engine.onSettled(9, 200, PageLayout.SINGLE, depth = 3)
        advanceUntilIdle()
        assertEquals(setOf(11, 12, 13), h.decode.cancelled.toSet())
        // The new window plans backward from 9: 8, 7, 6.
        assertEquals(listOf(11, 12, 13, 8, 7, 6), h.decode.started)
        // The new window's decodes park on their gates; drop them so the test scope
        // completes (backgroundScope would also work, but the engine is the thing under
        // test and dropAll is part of its contract).
        h.engine.dropAll()
        advanceUntilIdle()
    }

    @Test
    fun `budget is never exceeded across a synthetic 200-page book`() = runTest {
        // Budget 450k, page 100k, tiles grow with every settle: 4 pages fit beside the
        // tiles at the start, fewer as tiles grow. Walk the whole book settling every page.
        val h = harness(budgetBytes = 450_000, pageBytes = 100_000)
        for (page in 0 until 200) {
            h.tileBytes.set((page * 1_000L).coerceAtMost(200_000))
            h.engine.onSettled(page, 200, PageLayout.SINGLE, depth = 5)
            advanceUntilIdle()
            val tiles = h.tileBytes.get()
            val resident = h.engine.residentBytes
            assertTrue(
                "budget blown at page $page: tiles=$tiles resident=$resident budget=${h.budget.get()}",
                tiles + resident <= h.budget.get(),
            )
        }
    }

    @Test
    fun `a budget shrink evicts down to the new ceiling without a decode landing`() = runTest {
        val h = harness(budgetBytes = 1_000_000, pageBytes = 100_000)
        h.engine.onSettled(10, 200, PageLayout.SINGLE, depth = 3)
        advanceUntilIdle()
        assertEquals(3 * 100_000, h.engine.residentBytes)
        // The user shrinks the cache mid-book (live resize, #46): tiles claim 700k of the
        // new 900k budget, so the prefetch set is over by exactly 100k — one page.
        h.tileBytes.set(700_000)
        h.budget.set(900_000)
        h.engine.onBudgetChanged()
        assertTrue(
            "tiles=${h.tileBytes.get()} resident=${h.engine.residentBytes} budget=${h.budget.get()}",
            h.tileBytes.get() + h.engine.residentBytes <= h.budget.get(),
        )
        // Eviction is farthest-first: 13 goes, and that alone restores the invariant.
        assertEquals(listOf(13), h.evicted)
    }

    @Test
    fun `settling at the last page plans nothing forward`() = runTest {
        val h = harness()
        h.engine.onSettled(199, 200, PageLayout.SINGLE, depth = 4)
        advanceUntilIdle()
        assertTrue(h.decode.started.isEmpty())
    }

    @Test
    fun `settling at page zero plans nothing backward`() = runTest {
        val h = harness()
        h.engine.onSettled(0, 200, PageLayout.SINGLE, depth = 4)
        advanceUntilIdle()
        assertEquals(listOf(1, 2, 3, 4), h.decode.started)
        h.decode.started.clear()
        // A reversal at the book's start: nothing behind page zero to plan or cancel.
        h.engine.onSettled(0, 200, PageLayout.SINGLE, depth = 4)
        advanceUntilIdle()
        assertTrue(h.decode.started.isEmpty())
    }

    @Test
    fun `dropAll cancels in-flight and clears resident`() = runTest {
        val h = harness()
        h.decode.autoComplete = false
        h.engine.onSettled(10, 200, PageLayout.SINGLE, depth = 3)
        advanceUntilIdle()
        h.engine.dropAll()
        advanceUntilIdle()
        assertEquals(setOf(11, 12, 13), h.decode.cancelled.toSet())
        assertEquals(0, h.engine.residentBytes)
    }

    @Test
    fun `an OOM decode sheds, stops the batch, and leaves the page unmarked`() = runTest {
        val h = harness()
        h.decode.oomPages += 12
        var shed = 0
        h.engine.onOutOfMemory = { shed++ }
        h.engine.onSettled(10, 200, PageLayout.SINGLE, depth = 3)
        advanceUntilIdle()
        // 11 decoded fine; 12 OOMed and the batch stopped — 13 never starts.
        assertEquals(listOf(11, 12), h.decode.started)
        assertEquals(1, shed)
        // Everything resident was dropped: the budget is restored.
        assertEquals(0, h.engine.residentBytes)
        // The stopped batch stays stopped: a same-page settle is a no-op, and even a new
        // layout hint through onBudgetChanged plans nothing while stopped.
        h.engine.onBudgetChanged()
        assertTrue(h.decode.started.size == 2)
        // A new settle is a new batch: pressure may have passed, so the window replans.
        // Depth 2 from page 11 is {12, 13}: 12 now decodes (the OOM never marked it),
        // 13 starts fresh — it never ran in the stopped batch.
        h.decode.oomPages.clear()
        h.engine.onSettled(11, 200, PageLayout.SINGLE, depth = 2)
        advanceUntilIdle()
        assertEquals(listOf(11, 12, 12, 13), h.decode.started)
    }

    @Test
    fun `an unreadable prefetch decode is done-not-resident, not a failure`() = runTest {
        val h = harness()
        h.decode.unreadablePages += 12
        h.engine.onSettled(10, 200, PageLayout.SINGLE, depth = 3)
        advanceUntilIdle()
        // 12 was attempted, reported unreadable, and the batch carried on to 13.
        assertEquals(listOf(11, 12, 13), h.decode.started)
        // Only the two decodable pages are resident; 12 holds no bytes.
        assertEquals(2 * 100_000, h.engine.residentBytes)
    }

    @Test
    fun `cancelInFlight waits for the gated decode to stop before the caller closes`() = runTest {
        // The recycle-under-decode race: evictFarPages closes a far page's PageImage on
        // Main while a decodeRegion for that page is still running on the decode pool —
        // the close blocks on the decoder's native lock until the decode finishes. The
        // contract under test: cancelInFlight(page) returns only after the decode has
        // actually stopped, so the close that follows runs against a quiet decoder.
        val h = harness()
        h.decode.autoComplete = false
        h.engine.onSettled(10, 200, PageLayout.SINGLE, depth = 3)
        advanceUntilIdle() // 11, 12, 13 started, parked on their gates

        var closeAfterCancel = false
        val closer = launch {
            h.engine.cancelInFlight(12)
            // If cancelInFlight returned while the decode still held the gate, this
            // would race the decode's cancellation instead of ordering after it.
            closeAfterCancel = 12 in h.decode.cancelled
        }
        advanceUntilIdle()
        // Under Unconfined the cancellation is delivered synchronously, so the closer may
        // already be done — what must hold is the ORDER: the decode recorded its
        // cancellation before cancelInFlight returned, which closeAfterCancel asserts.
        // Release the gate in case the decode is still parked (a queueing dispatcher
        // would leave it so until cancellation is processed).
        h.decode.gates[12]?.complete(Unit)
        advanceUntilIdle()
        assertTrue(closer.isCompleted)
        assertTrue("close must observe the decode as already cancelled", closeAfterCancel)
        // The other gated decodes are untouched — cancelInFlight is per-page.
        assertTrue(11 !in h.decode.cancelled)
        assertTrue(13 !in h.decode.cancelled)
        h.engine.dropAll()
        advanceUntilIdle()
    }

    @Test
    fun `cancelInFlight suspends until the decode stops, on a queueing dispatcher`() = runTest {
        // This is the suspension half of the contract, against a decode that models the
        // real one: a blocking native decodeRegion does not observe cancellation until it
        // returns, so the join in cancelInFlight must hold the closer until the gate opens.
        val queued = StandardTestDispatcher(testScheduler)
        val h = harness(decodeDispatcher = queued)
        h.decode.autoComplete = false
        h.decode.nonCancellablePages += 12
        h.engine.onSettled(10, 200, PageLayout.SINGLE, depth = 3)
        advanceUntilIdle() // 11 and 13 parked cancellably, 12 parked non-cancellably

        var closeAfterCancel = false
        val closer = launch {
            h.engine.cancelInFlight(12)
            closeAfterCancel = 12 in h.decode.cancelled
        }
        // The decode ignores the cancel until its gate opens, so the join holds the
        // closer across a full drain.
        advanceUntilIdle()
        assertTrue("closer must be suspended until the decode stops", !closer.isCompleted)
        // The native call returns; the job completes; only now does the join release.
        h.decode.gates.getValue(12).complete(Unit)
        advanceUntilIdle()
        assertTrue(closer.isCompleted)
        h.engine.dropAll()
        advanceUntilIdle()
    }

    @Test
    fun `a decode held across a book switch does not land into the new book`() = runTest {
        // The lead's finding (b): dropAll() at book open cancels in-flight decodes, but a
        // NON-CANCELLABLE decode (a blocking native call, per the fake above) outlives the
        // drop and its completion then writes into the engine's book-agnostic resident map.
        // Book B must not be billed for book A's page. If the engine has no way to express
        // "which book", the difficulty of this test IS the finding.
        val queued = StandardTestDispatcher(testScheduler)
        val h = harness(decodeDispatcher = queued)
        h.decode.autoComplete = false
        h.decode.nonCancellablePages += 11 // book A's page, mid native call

        // Book A: settle, decode 11 parks non-cancellably.
        h.engine.onSettled(10, 200, PageLayout.SINGLE, depth = 1)
        advanceUntilIdle()

        // Book B opens: dropAll (as ReaderViewModel.open does), then B reads page 10.
        h.engine.dropAll()
        h.engine.onSettled(10, 200, PageLayout.SINGLE, depth = 1)
        advanceUntilIdle()

        // Book A's decode finally returns from its native call.
        h.decode.gates.getValue(11).complete(Unit)
        advanceUntilIdle()

        // Book B's resident map must not contain page 11 — B never planned it — and B's
        // budget must not be billed for it.
        assertEquals(
            "book A's late decode must not land into book B's resident set",
            0,
            h.engine.residentBytes,
        )
        h.engine.dropAll()
        advanceUntilIdle()
    }

    @Test
    fun `a stale OOM does not stop the new book's batch`() = runTest {
        // The other half of the generation guard: book A's decode reporting OutOfMemory
        // AFTER book B opened must not shed B's fresh batch — B would start degraded for
        // a resource event that happened in a book the user already closed. Found by
        // reasoning during the guard's fix, so this test pins it: guarded-but-unpinned
        // survives one refactor and dies in the next.
        val queued = StandardTestDispatcher(testScheduler)
        val h = harness(decodeDispatcher = queued)
        h.decode.autoComplete = false
        h.decode.parkThenOomPages += 11 // book A's page: parks, then reports OOM on release

        // Book A: settle, decode 11 parks non-cancellably.
        h.engine.onSettled(10, 200, PageLayout.SINGLE, depth = 1)
        advanceUntilIdle()

        // Book B opens: dropAll, then B settles and plans its own window (page 11 again,
        // same index — the engine is book-agnostic, which is exactly why the guard needs
        // to be a generation and not a page key).
        var shed = 0
        h.engine.onOutOfMemory = { shed++ }
        h.engine.dropAll()
        h.engine.onSettled(10, 200, PageLayout.SINGLE, depth = 1)
        advanceUntilIdle()
        assertTrue("book B's own decode must be planned", 11 in h.decode.started)

        // Book A's decode returns from its native call — reporting OOM.
        h.decode.gates.getValue(11).complete(Unit)
        advanceUntilIdle()

        // The stale OOM must not have stopped B's batch or fired the host shed.
        assertEquals("a stale OOM must not fire the host shed", 0, shed)
        // And B's batch still plans: a further settle decodes ahead normally.
        h.engine.onSettled(11, 200, PageLayout.SINGLE, depth = 1)
        advanceUntilIdle()
        assertTrue(12 in h.decode.started)
        h.engine.dropAll()
        advanceUntilIdle()
    }

}

/** A stand-in image the fake decode hands back; the engine only forwards it to onDecoded. */
private val FAKE_IMAGE: PageImage = object : PageImage {
    override val width = 1
    override val height = 1
    override fun decodeBase(targetWidth: Int, targetHeight: Int): android.graphics.Bitmap =
        throw UnsupportedOperationException("not used in engine tests")
    override fun decodeTile(tile: Tile): android.graphics.Bitmap? = null
    override fun decodeThumbnail(targetEdge: Int): android.graphics.Bitmap? = null
    override fun close() = Unit
}
