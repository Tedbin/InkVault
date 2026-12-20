package com.absolutex.source.libarchive

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ProgressiveArchiveListingTest {

    @Test
    fun releasesInitialEightPagesBeforeScanCompletes() {
        val listing = ProgressiveArchiveListing()
        val allowRestOfScan = CountDownLatch(1)
        val initialReadyAtCount = AtomicInteger(-1)
        val emitted = AtomicInteger(0)
        val executor = Executors.newSingleThreadExecutor()

        try {
            val future = executor.submit<CompleteArchiveListing> {
                listing.runScan(
                    onInitialReady = { snap ->
                        initialReadyAtCount.set(emitted.get())
                        assertEquals(8, snap.pages.size)
                        assertFalse(snap.reachedEnd)
                    },
                ) { emit ->
                    // Include non-image metadata and junk entries that must NOT count toward the 8 pages.
                    emit(0, "ComicInfo.xml", 0L, 1024L, false)
                    emit(1, "__MACOSX/._001.jpg", 1024L, 128L, false)
                    for (i in 1..20) {
                        val ord = i + 1
                        val count = emitted.incrementAndGet()
                        assertTrue(emit(ord, "page_${i.toString().padStart(3, '0')}.jpg", ord * 512L, 10_000L, false))
                        if (count == 8) {
                            // Block remaining scan until caller verifies initial snapshot is already unblocked.
                            assertTrue(allowRestOfScan.await(5, TimeUnit.SECONDS))
                        }
                    }
                    true
                }
            }

            val initial = listing.awaitInitial(timeoutMs = 5_000)
            assertNotNull(initial)
            assertTrue(listing.isInitialReady)
            assertEquals(8, initial!!.pages.size)
            assertFalse(initial.reachedEnd)
            assertEquals(8, initialReadyAtCount.get())
            assertArrayEquals(intArrayOf(2, 3, 4, 5, 6, 7, 8, 9), initial.ordinals)
            // Background scan is still waiting at page 8 while first screen is already open.
            assertNull(listing.completeListing)

            allowRestOfScan.countDown()
            val complete = future.get(5, TimeUnit.SECONDS)
            assertTrue(complete.isComplete)
            assertEquals(20, complete.pages.size)
            assertEquals(22, complete.offsetEntries.size) // 2 non-pages + 20 pages
            assertEquals(2 * 512L, complete.offsetEntries[2].headerOffset)
        } finally {
            allowRestOfScan.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun releasesOnEofWhenArchiveHasFewerThanEightPages() {
        val listing = ProgressiveArchiveListing()
        val callbacks = AtomicInteger(0)

        val complete = listing.runScan(
            onInitialReady = { callbacks.incrementAndGet() },
        ) { emit ->
            emit(0, "page_10.png", 0L, 100L, false)
            emit(1, "page_2.png", 512L, 200L, false)
            emit(2, "page_1.png", 1024L, 300L, false)
            true
        }

        assertEquals(1, callbacks.get())
        assertTrue(listing.isInitialReady)
        val initial = listing.initialSnapshot!!
        assertEquals(3, initial.pages.size)
        assertTrue(initial.reachedEnd)

        assertTrue(complete.isComplete)
        // Final listing is naturally sorted.
        assertEquals(listOf("page_1.png", "page_2.png", "page_10.png"), complete.pages.map { it.entryName })
        assertArrayEquals(intArrayOf(2, 1, 0), complete.ordinals)
    }

    @Test
    fun cancelStopsBackgroundScanCleanly() {
        val listing = ProgressiveArchiveListing()
        val seen = AtomicInteger(0)

        val complete = listing.runScan(
            onInitialReady = { listing.cancel() },
        ) { emit ->
            for (i in 1..50) {
                seen.incrementAndGet()
                if (!emit(i - 1, "p$i.webp", i * 100L, 100L, false)) {
                    return@runScan false
                }
            }
            true
        }

        assertEquals(8, seen.get())
        assertFalse(complete.isComplete)
        assertEquals(8, listing.initialSnapshot?.pages?.size)
        assertEquals(8, complete.offsetEntries.size)
    }

    @Test
    fun errorReleasesWaitingCallerWithoutDeadlock() {
        val listing = ProgressiveArchiveListing()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit<Unit> {
                try {
                    listing.runScan { _ ->
                        throw IllegalStateException("corrupt header")
                    }
                } catch (_: IllegalStateException) {
                    // expected
                }
            }
            val initial = listing.awaitInitial(timeoutMs = 5_000)
            assertNull(initial)
            assertTrue(listing.isInitialReady)
            assertTrue(listing.failure is IllegalStateException)
            future.get(5, TimeUnit.SECONDS)
        } finally {
            executor.shutdownNow()
        }
    }
}
