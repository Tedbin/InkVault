package com.inkvault.feature.reader

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.inkvault.core.data.ProgressDao
import com.inkvault.core.data.ReadingProgress
import com.inkvault.core.data.settings.InMemorySettings
import com.inkvault.core.gpu.ColourParams
import com.inkvault.core.gpu.Upscaler
import com.inkvault.model.BookIdentity
import com.inkvault.model.Page
import com.inkvault.remote.core.REMOTE_URI_SCHEME
import com.inkvault.remote.core.parseRemoteUri
import com.inkvault.remote.core.RemoteBookOpener
import com.inkvault.remote.core.RemoteOpenResult
import com.inkvault.source.ComicSource
import com.inkvault.source.PageReadability
import com.inkvault.source.pdf.PdfPasswordException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ReaderViewModel.open()'s races, against a [FakeBookOpener] instead of a real archive or PDF:
 * dropping a reopen of the current book while a different one is in flight (review finding 7),
 * and leaking the just-opened handle when a cancel lands mid-open (finding 8).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReaderViewModelTest {

    @get:Rule val main = MainDispatcherRule()

    private fun test(body: suspend TestScope.() -> Unit) = runTest(main.dispatcher) { body() }

    private fun vm(
        opener: BookOpener,
        remote: RemoteBookOpener = FakeRemoteBookOpener(),
        progress: ProgressDao = FakeProgressDao(),
    ): ReaderViewModel {
        val settings = InMemorySettings()
        return ReaderViewModel(
            context = ApplicationProvider.getApplicationContext(),
            progressDao = progress,
            totalRamBytes = TOTAL_RAM_BYTES,
            prefs = settings,
            rendering = settings,
            appPrefs = settings,
            bookOpener = opener,
            remoteBookOpener = remote,
        )
    }

    private fun uri(name: String): Uri = Uri.parse("content://books/$name")

    private fun String.asIdentity() = "content://books/$this"

    private fun remoteUri(name: String): Uri = Uri.parse("$REMOTE_URI_SCHEME://nas/comics/$name")

    @Test fun `reopening the current book while a different one is in flight is not dropped`() = test {
        val opener = FakeBookOpener()
        val vm = vm(opener)
        val bookA = uri("a")
        val bookB = uri("b")

        vm.open(bookA)
        advanceUntilIdle()
        assertEquals("a".asIdentity(), vm.ui.value.bookId)

        // B starts, and blocks before it can finish — the shared ReaderViewModel now has a
        // different book's open in flight.
        val gateB = opener.gate(bookB)
        vm.open(bookB)
        assertTrue(vm.ui.value.loading)

        // Reopening A must not be a silent no-op just because openedUri/source still describe A
        // from before B started: B's job must be cancelled and A actually reopened.
        vm.open(bookA)
        advanceUntilIdle()

        assertEquals("a".asIdentity(), vm.ui.value.bookId)
        assertTrue("must not still be waiting on B", !vm.ui.value.loading)
        gateB.complete(Unit) // tidy up; B's job was cancelled before it could ever await this
    }

    @Test fun `cancelling an in-flight open still closes the handle it had already opened`() = test {
        val opener = FakeBookOpener()
        val vm = vm(opener)
        val bookA = uri("a")
        val bookB = uri("b")

        val gateA = opener.gate(bookA)
        vm.open(bookA)
        advanceUntilIdle() // let A's open actually start and suspend on the gate
        assertTrue(vm.ui.value.loading)

        // Supersedes A before its gate is released: open() cancels A's job right away, but the
        // fake's own open() call — like the real openBook()/identityOf() it stands in for — is
        // wrapped in NonCancellable by the caller, so cancelling the job cannot interrupt it. It
        // only finishes once the gate is released, after the cancel already landed.
        vm.open(bookB)
        gateA.complete(Unit)
        advanceUntilIdle()

        val openedA = opener.opened.single { it.name == "a" }
        assertTrue("the superseded book's handle must be closed, not leaked", openedA.closed)
    }

    @Test
    fun `a 64 MiB cache preference yields a 64 MiB cache, not the RAM-derived floor`() = test {
        // The user-facing floor is AppPrefs.MIN_CACHE_MIB (64), deliberately below
        // MemoryBudget.FLOOR_BYTES (256): the latter bounds the RAM-derived default,
        // not a value the user picked (review finding 2 on #46).
        val settings = InMemorySettings()
        settings.updateApp { it.copy(cacheSizeMiB = 64) }
        val vm = ReaderViewModel(
            context = ApplicationProvider.getApplicationContext(),
            progressDao = FakeProgressDao(),
            totalRamBytes = TOTAL_RAM_BYTES,
            prefs = settings,
            rendering = settings,
            appPrefs = settings,
            bookOpener = FakeBookOpener(),
            remoteBookOpener = FakeRemoteBookOpener(),
        )
        vm.open(uri("a"))
        advanceUntilIdle()
        assertEquals(64L * 1024 * 1024, vm.tileCache.maxBytes().toLong())
    }

    @Test
    fun `a cache-size change mid-book resizes the live cache`() = test {
        val settings = InMemorySettings()
        val vm = ReaderViewModel(
            context = ApplicationProvider.getApplicationContext(),
            progressDao = FakeProgressDao(),
            totalRamBytes = 8L * 1024 * 1024 * 1024,
            prefs = settings,
            rendering = settings,
            appPrefs = settings,
            bookOpener = FakeBookOpener(),
            remoteBookOpener = FakeRemoteBookOpener(),
        )
        vm.open(uri("a"))
        advanceUntilIdle()
        val before = vm.tileCache.maxBytes()
        settings.updateApp { it.copy(cacheSizeMiB = 1024) }
        advanceUntilIdle()
        assertEquals(1024L * 1024 * 1024, vm.tileCache.maxBytes().toLong())
        assertTrue("resize must actually change the budget", before != vm.tileCache.maxBytes())
    }

    @Test
    fun `upscaler state does not change identity when only colour changes`() = test {
        // RenderingPrefs is one data class: a colour edit re-emits a new instance. The
        // upscaler read must be distinctUntilChanged, or every colour change recomposes
        // the page slot through it (review finding 1 on #46). Asserted on the flow shape
        // the composable collects, without a recomposition-counting harness.
        val settings = InMemorySettings()
        val emissions = mutableListOf<Upscaler>()
        val job = launch {
            settings.renderingPrefs
                .map { it.upscaler }
                .distinctUntilChanged()
                .collect { emissions += it }
        }
        advanceUntilIdle() // let the collector start and receive the initial PLATFORM
        settings.updateRendering { it.copy(colour = ColourParams(brightness = 0.5f)) }
        settings.updateRendering { it.copy(colour = ColourParams(brightness = -0.5f)) }
        settings.updateRendering { it.copy(colour = ColourParams(contrast = 2f)) }
        settings.updateRendering { it.copy(upscaler = Upscaler.LANCZOS) }
        advanceUntilIdle()
        job.cancel()
        // Three colour changes emitted one upscaler value; only the real switch added one.
        assertEquals(listOf(Upscaler.PLATFORM, Upscaler.LANCZOS), emissions)
    }

    @Test fun `a remote uri opens through RemoteBookOpener and never touches OpenBook`() = test {
        val local = FakeBookOpener()
        val remote = FakeRemoteBookOpener()
        val vm = vm(local, remote)

        vm.open(remoteUri("book.cbz"))
        advanceUntilIdle()

        assertEquals(BookIdentity.of("book.cbz", FakeRemoteBookOpener.SIZE_BYTES), vm.ui.value.bookId)
        assertTrue("a remote uri must never reach OpenBook", local.opened.isEmpty())
    }

    @Test fun `a local uri still goes through OpenBook, untouched by RemoteBookOpener`() = test {
        val local = FakeBookOpener()
        val remote = FakeRemoteBookOpener()
        val vm = vm(local, remote)

        vm.open(uri("a"))
        advanceUntilIdle()

        assertEquals("a".asIdentity(), vm.ui.value.bookId)
        assertTrue("a local uri must never reach RemoteBookOpener", remote.opened.isEmpty())
    }

    @Test fun `a superseded remote open closes the first result`() = test {
        val remote = FakeRemoteBookOpener()
        val vm = vm(FakeBookOpener(), remote)
        val bookA = remoteUri("a.cbz")
        val bookB = remoteUri("b.cbz")

        remote.gate(bookA.toString())
        vm.open(bookA)
        advanceUntilIdle() // A is stuck mid "network read", same shape as a live SMB/FTP call

        // Supersedes A before its gate is released: open() cancels A's job right away, and
        // (unlike the local path) that is a real cancel — RemoteBookOpener.open is a genuine
        // suspend fun with no NonCancellable wrapper, so it lands while A is suspended on the
        // gate. FakeRemoteBookOpener closes what it had already built before rethrowing, the
        // same contract the production binding (RemoteModule) upholds.
        vm.open(bookB)
        advanceUntilIdle()

        val openedA = remote.opened.single { it.name == "a.cbz" }
        assertTrue("the superseded remote result must be closed, not leaked", openedA.closed)
        assertEquals(BookIdentity.of("b.cbz", FakeRemoteBookOpener.SIZE_BYTES), vm.ui.value.bookId)
    }

    @Test fun `a cancelled remote open closes what it opened`() = test {
        val local = FakeBookOpener()
        val remote = FakeRemoteBookOpener()
        val vm = vm(local, remote)
        val bookA = remoteUri("a.cbz")
        val bookB = uri("b")

        remote.gate(bookA.toString())
        vm.open(bookA)
        advanceUntilIdle() // A is stuck mid "network read"

        // A switch to an entirely different (local) book cancels A's job the same way any other
        // supersede does — the reader has one openJob, not one per opener — and that cancel
        // reaches FakeRemoteBookOpener directly, with no NonCancellable in the way.
        vm.open(bookB)
        advanceUntilIdle()

        val openedA = remote.opened.single { it.name == "a.cbz" }
        assertTrue("the cancelled remote open's transport must be closed, not leaked", openedA.closed)
        assertEquals("b".asIdentity(), vm.ui.value.bookId)
    }

    @Test fun `a remote IOException surfaces the generic error and never the host or path`() = test {
        val remote = FakeRemoteBookOpener()
        remote.failure = IOException(
            "smb://admin:hunter2@192.168.1.50/private/secret-diary.cbz: connection refused",
        )
        val vm = vm(FakeBookOpener(), remote)

        vm.open(remoteUri("secret-diary.cbz"))
        advanceUntilIdle()

        val expected = ApplicationProvider.getApplicationContext<Context>()
            .getString(R.string.reader_open_failed)
        val error = vm.ui.value.error
        assertEquals(expected, error)
        assertTrue("must never leak the host", error?.contains("192.168.1.50") != true)
        assertTrue("must never leak the path", error?.contains("secret-diary") != true)
        assertTrue("must never leak a credential", error?.contains("hunter2") != true)
    }

    @Test fun `a remote book and the same file opened locally share one identity`() {
        // Both sides run the real identity code for one file, rather than being handed a
        // precomputed string: the local path derives it from the file's own name and length,
        // the remote path from parseRemoteUri's decoding plus the size the transport reports.
        // A decode that mangled the '+' — or a size taken from somewhere else — forks a
        // reader's progress and bookmarks between the NAS copy and the local one, and that is
        // exactly what this asserts cannot happen.
        val name = "Batman + Robin 001.cbz"
        val bytes = 4096L
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = File(context.cacheDir, name).apply { writeBytes(ByteArray(bytes.toInt())) }

        val local = context.identityOf(Uri.fromFile(file))
        val parsed = parseRemoteUri("$REMOTE_URI_SCHEME://nas/" + Uri.encode(name))
        val remote = BookIdentity.of(parsed.displayName, bytes)

        assertEquals("the same book read two ways must key one history", local, remote)
        file.delete()
    }

    @Test fun `closing a remote book never runs on the main thread`() = test {
        // A remote close is a session teardown round trip — SMB logoff, FTP QUIT bounded only
        // by a 30 s socket timeout — so running it inline on Main is an ANR against a NAS that
        // has gone away. Opening a second book closes the first, which is the ordinary path.
        val remote = FakeRemoteBookOpener()
        val vm = vm(FakeBookOpener(), remote)
        vm.open(remoteUri("first.cbz"))
        advanceUntilIdle()
        vm.open(remoteUri("second.cbz"))
        advanceUntilIdle()

        val closing = remote.opened.first().closedOn
        // withTimeout inside runTest bounds VIRTUAL time, not the wall clock: the moment this
        // coroutine parks on await() the test scheduler has nothing runnable, so it advances
        // straight to the deadline and the extract pool gets ~0 real milliseconds to answer.
        // The test then passed only when the pool happened to finish first — measured, the 10 s
        // bound fired after 3 ms of wall clock. Dispatchers.Default is not a Delay, so withTimeout
        // falls back to DefaultDelay and the bound becomes real milliseconds, which is what a
        // handoff to a real thread needs.
        val closingThread = withContext(Dispatchers.Default) {
            withTimeout(CLOSE_TIMEOUT_MS) { closing.await() }
        }
        // The close runs on the pool, then the open coroutine resumes on Main; let that
        // resumption land before the test ends, or teardown resets Main underneath it.
        advanceUntilIdle()
        // Asserting the pool by name, not "not the main thread": under Robolectric the main
        // looper's thread is not the one this coroutine runs on, so a not-equals check passes
        // even when the close is inline — it proved nothing until it was made to fail first.
        assertTrue(
            "a remote close must run on the extract pool, not inline; ran on $closingThread",
            closingThread.startsWith("extract-"),
        )
    }

    @Test fun `recovery notice does not change pagination and clears on the next book`() = test {
        val damaged = object : ComicSource {
            override val pages = List(14) { Page(it, "page$it.png") }
            override val pageReadability = PageReadability(13, 20)
            override fun openPage(index: Int): InputStream = ByteArrayInputStream(ByteArray(0))
            override fun close() = Unit
        }
        val vm = vm(object : BookOpener {
            override suspend fun open(uri: Uri, password: String?): Pair<Closeable, String> =
                (if (uri.lastPathSegment == "damaged") damaged else FakeComicSource("normal")) to uri.toString()
        })
        vm.open(uri("damaged"))
        advanceUntilIdle()
        assertEquals(14, vm.ui.value.pageCount)
        assertEquals("13 of 20 pages readable", vm.ui.value.recoveryNotice)
        vm.open(uri("normal"))
        assertEquals(null, vm.ui.value.recoveryNotice)
        advanceUntilIdle()
        assertEquals(1, vm.ui.value.pageCount)
        assertEquals(null, vm.ui.value.recoveryNotice)
    }

    @Test fun `recovery notice never invents a missing total`() = test {
        val context: Context = ApplicationProvider.getApplicationContext()
        assertEquals(
            "13 pages readable (total unknown)",
            context.recoveryNotice(PageReadability(13, null)),
        )
    }

    // ---- encrypted PDFs: the one open failure the reader recovers from in place ----------

    @Test fun `an encrypted pdf prompts for a password instead of failing`() = test {
        val vm = vm(PasswordBookOpener(correct = "secret"))
        vm.open(uri("locked.pdf"))
        advanceUntilIdle()

        val state = vm.ui.value
        assertTrue("must prompt, not just fail", state.passwordRequired)
        assertTrue("first prompt is not a retry", !state.passwordIncorrect)
        assertTrue("the prompt must not spin", !state.loading)
        assertEquals(genericError(), state.error)
    }

    @Test fun `submitting the right password opens the book and clears the prompt`() = test {
        val opener = PasswordBookOpener(correct = "secret")
        val vm = vm(opener)
        vm.open(uri("locked.pdf"))
        advanceUntilIdle()

        vm.open(uri("locked.pdf"), "secret")
        advanceUntilIdle()

        assertEquals(listOf(null, "secret"), opener.attempts)
        assertEquals(1, vm.ui.value.pageCount)
        assertTrue("the prompt must be gone", !vm.ui.value.passwordRequired)
        assertTrue(
            "the password must never land in the UI state",
            !vm.ui.value.toString().contains("secret"),
        )
    }

    @Test fun `a wrong password re-shows the prompt as incorrect`() = test {
        val vm = vm(PasswordBookOpener(correct = "secret"))
        vm.open(uri("locked.pdf"), "guess")
        advanceUntilIdle()

        assertTrue(vm.ui.value.passwordRequired)
        assertTrue("a refused password must read as incorrect", vm.ui.value.passwordIncorrect)
        assertEquals(genericError(), vm.ui.value.error)
    }

    @Test fun `cancelling the prompt leaves with no error and opens nothing`() = test {
        val opener = PasswordBookOpener(correct = "secret")
        val vm = vm(opener)
        vm.open(uri("locked.pdf"))
        advanceUntilIdle()

        vm.cancelPasswordPrompt()

        assertTrue("the prompt must be gone", !vm.ui.value.passwordRequired)
        assertEquals("cancelling is a choice, not a failure", null, vm.ui.value.error)
        assertEquals("cancel asks the host to leave", Unit, vm.leave.first())
        assertEquals("cancel must not retry the open", listOf(null), opener.attempts)
    }

    @Test fun `an ordinary failure never prompts for a password`() = test {
        val vm = vm(object : BookOpener {
            override suspend fun open(uri: Uri, password: String?): Pair<Closeable, String> =
                throw IOException("not a pdf")
        })
        vm.open(uri("broken.cbz"))
        advanceUntilIdle()

        assertTrue(!vm.ui.value.passwordRequired)
        assertEquals(genericError(), vm.ui.value.error)
    }

    private fun genericError(): String =
        ApplicationProvider.getApplicationContext<Context>().getString(R.string.reader_open_failed)

    // ---- M10: mutation-pinned wiring tests (driving the real production lambda) ----------

    @Test fun `a page that throws OutOfMemoryError fires the host OOM shed without crashing`() = test {
        // Pins the CRITICAL wiring fix: the production decode lambda MUST route through the
        // classifier so an OutOfMemoryError (Error, not RuntimeException — propagates through
        // pageImage's catch) becomes DecodeOutcome.OutOfMemory. This test exercises the REAL
        // production lambda — it never names DecodeClassifier, because naming it is what lets
        // a test pass while production doesn't use it (the defect class as the bug, one level up).
        val oom = OutOfMemoryError("synthetic decode failure")
        val shedFired = CompletableDeferred<Unit>()

        val opener = object : BookOpener {
            override suspend fun open(uri: Uri, password: String?): Pair<Closeable, String> {
                val src = object : ComicSource {
                    override val pages = (0 until 10).map { Page(it, "p$it.jpg") }
                    override fun openPage(index: Int): InputStream = throw oom
                    override fun close() = Unit
                }
                return src to uri.toString()
            }
        }
        val vm = vm(opener)
        vm.prefetch.onOutOfMemory = { shedFired.complete(Unit) }

        // Open the book (10 pages). After open, settledPage = 0.
        vm.open(uri("oom-book"))
        advanceUntilIdle()
        assertEquals("book must open successfully", 10, vm.ui.value.pageCount)

        // Settle on page 1 to trigger a prefetch window (page 0 would early-return).
        vm.onPageChanged(1)

        // Engine decodes on DecodeDispatchers.decode (real pool) — await with real-time bound.
        val fired = withContext(Dispatchers.Default) {
            withTimeout(10_000) { shedFired.await(); true }
        }
        assertTrue("the host shed must fire when a page throws OOM", fired)
    }

    @Test fun `a settle asks the host for the whole window in ONE batch`() = test {
        // The "built but never called" defect, at the ViewModel level. The engine-level test
        // proves the ENGINE batches; this proves the shipped ReaderViewModel hands it a
        // supplier that reaches the archive. Unwire either and this goes red.
        //
        // 20 pages, because a one-page book plans no window at all and a settle past the end
        // is out of range -- a vacuous pass is the failure mode here, not a red one.
        //
        // The source is a FakeComicSource, not a LibArchiveSource, so batchPageBytes returns
        // null and the pages decode individually exactly as before. What is proven is that
        // the ViewModel's OWN wiring reaches the batch supplier with the whole window as ONE
        // request, not that this particular fake could serve it.
        val pageRead = CompletableDeferred<Unit>()
        val awaitingWindow = AtomicBoolean(false)
        val opener = object : BookOpener {
            override suspend fun open(uri: Uri, password: String?): Pair<Closeable, String> {
                val src = object : ComicSource {
                    override val pages = (0 until 20).map { Page(it, "p$it.jpg") }
                    override fun openPage(index: Int): InputStream {
                        if (awaitingWindow.get() && index > 1) pageRead.complete(Unit)
                        return ByteArrayInputStream(ByteArray(0))
                    }
                    override fun close() = Unit
                }
                return src to uri.toString()
            }
        }
        val vm = vm(opener)
        vm.open(uri("batch-book"))
        advanceUntilIdle()
        assertEquals("book must open", 20, vm.ui.value.pageCount)
        vm.batchRequests.clear()
        awaitingWindow.set(true)

        vm.onPageChanged(1)
        // open() does not prefetch. Signal only an armed, ahead-of-settle page, never page 0/1.
        // The real decode pool is not driven by Main's virtual scheduler. pageImage awaits
        // this window's stage before openPage, so this also waits for the batch supplier.
        withContext(Dispatchers.Default) { withTimeout(10_000) { pageRead.await() } }
        advanceUntilIdle()

        assertEquals(
            "the ViewModel must be asked once for the whole window, got ${vm.batchRequests}",
            1,
            vm.batchRequests.size,
        )
        val asked = vm.batchRequests.first()
        // Consecutive and ahead of the settled page: the shape a single archive walk serves.
        assertEquals(asked.indices.map { asked.first() + it }, asked)
        assertTrue("window must be ahead of the settled page, got $asked", asked.all { it > 1 })
        // The batch path must have CONSULTED the live source, not been short-circuited to
        // null. A recording beside the call site would still pass with the call removed, so
        // the assertion is on the source that was actually asked -- that is what makes this
        // test catch an unwired batchPageBytes rather than merely count requests.
        assertTrue(
            "the batch path must consult the open source, saw ${vm.batchSources}",
            vm.batchSources.any { it != null },
        )
    }

    @Test fun `a source with no batch reader leaves the pages to decode individually`() = test {
        // The other half of the contract: a non-archive source must be completely unaffected.
        // batchPageBytes returns null, nothing is staged, and no page is lost.
        val vm = vm(FakeBookOpener())
        vm.open(uri("plain-book"))
        advanceUntilIdle()
        assertEquals("book must open", 1, vm.ui.value.pageCount)

        vm.onPageChanged(0)
        advanceUntilIdle()
        assertEquals("nothing may be staged when the source cannot batch", 0, vm.prefetch.stagedPageCount)
        assertNull("no staged bytes for a non-batchable page", vm.prefetch.takeStagedBytes(0))
    }

    @Test fun `a book switch resets the running-max estimate`() = test {
        // Pins the HIGH fix. maxPageBytes is a running-max-of-decoded-pages for the CURRENT
        // book. It only ever grows. Without the reset in open(), a double-page spread in book A
        // would permanently shrink prefetch depth in every book after.
        //
        // We expose the estimate directly (same internal-test seam as `prefetch`) — not through
        // residentBytes, which stays 0 when an empty ByteArrayInputStream decodes to a
        // no-dimension page and is rejected as unreadable before onDecoded runs.
        val vm = vm(FakeBookOpener())
        val seed = vm.maxPageBytes.get()

        // Open book A and simulate a double-page spread landing (inflating the estimate).
        vm.open(uri("book-a"))
        advanceUntilIdle()
        vm.maxPageBytes.set(seed * 4)

        // Switch to book B — the estimate must reset to the seed.
        vm.open(uri("book-b"))
        advanceUntilIdle()
        assertEquals("maxPageBytes must reset to the seed on book switch", seed, vm.maxPageBytes.get())
    }

    @Test fun `the seed estimate is non-zero and conservative`() = test {
        // Pins the MEDIUM fix. The old seed was FLOOR_BYTES / Integer.MAX_VALUE which
        // evaluates to 0 — the first window of every book planned against zero. The lead's
        // mutation (1000 -> 4) survived the earlier suite because no test asserted the value.
        val vm = vm(FakeBookOpener())
        val seed = vm.maxPageBytes.get()

        // Non-zero: the first window must plan against a real estimate.
        assertTrue("seed must be non-zero so the first window plans decodes", seed > 0)
        // Conservative: a 256 MiB floor divided by 1000 pages = ~262 KiB per page. A typical
        // phone page (1080x1920 @ 4 bytes) is ~8 MiB, so the seed under-estimates — the safe
        // direction (over-budgeting is safe; under-budgeting would OOM). The running max takes
        // over from the first decoded page.
        assertTrue("seed must be less than a typical page cost (under-estimate is safe)",
            seed < 1024 * 1024 * 8)
    }
    private companion object {
        const val TOTAL_RAM_BYTES = 4L * 1024 * 1024 * 1024

        /** Real milliseconds now, so it is a genuine bound rather than a virtual-clock no-op. */
        const val CLOSE_TIMEOUT_MS = 10_000L
    }
}

/**
 * A [BookOpener] guarding one encrypted book: only [correct] opens it, anything else throws
 * [PdfPasswordException] the way `PdfDocument.open` does for a real encrypted PDF — without
 * needing the native library, so the reader's prompt routing is a plain JVM test.
 */
private class PasswordBookOpener(val correct: String) : BookOpener {
    val attempts = mutableListOf<String?>()

    override suspend fun open(uri: Uri, password: String?): Pair<Closeable, String> {
        attempts += password
        if (password != correct) throw PdfPasswordException()
        return FakeComicSource(uri.lastPathSegment.orEmpty()) to uri.toString()
    }
}

/** A [BookOpener] whose completion can be held open per Uri, to land these races deterministically. */
private class FakeBookOpener : BookOpener {
    private val gates = mutableMapOf<String, CompletableDeferred<Unit>>()
    val opened = mutableListOf<FakeComicSource>()

    /** [open] for [uri] suspends until the returned gate is completed. */
    fun gate(uri: Uri): CompletableDeferred<Unit> = CompletableDeferred<Unit>().also { gates[uri.toString()] = it }

    override suspend fun open(uri: Uri, password: String?): Pair<Closeable, String> {
        gates[uri.toString()]?.await()
        val name = uri.lastPathSegment.orEmpty()
        val source = FakeComicSource(name)
        opened += source
        return source to uri.toString()
    }
}

private class FakeComicSource(val name: String) : ComicSource {
    var closed = false
        private set

    /** Completed with the thread that ran [close], so a caller can await the close itself. */
    val closedOn = CompletableDeferred<String>()
    override val pages: List<Page> = listOf(Page(0, "page0.jpg"))
    override fun openPage(index: Int): InputStream = ByteArrayInputStream(ByteArray(0))
    override fun close() {
        closed = true
        closedOn.complete(Thread.currentThread().name)
    }
}

/**
 * A [RemoteBookOpener] whose completion can be held open per Uri, mirroring [FakeBookOpener].
 *
 * Unlike [FakeBookOpener], [ReaderViewModel] does not wrap this call in `NonCancellable` — a
 * cancel reaching [open] while it awaits a gate is a real [CancellationException], and [open]
 * closes the source it already built before rethrowing, exactly like the production binding
 * ([RemoteModule] in `:feature:remote`) closes the [RemoteOpenResult] its own dispatcher switch
 * can otherwise discard on a cancel. This is the contract [RemoteBookOpener.open]'s own KDoc
 * means by "the reader calls it ... same as every other open path": the reader trusts it,
 * rather than defeating cancellation for it the way it must for the blocking local path.
 */
private class FakeRemoteBookOpener : RemoteBookOpener {
    private val gates = mutableMapOf<String, CompletableDeferred<Unit>>()
    val opened = mutableListOf<FakeComicSource>()
    var failure: IOException? = null

    /** [open] for [uri] suspends until the returned gate is completed. */
    fun gate(uri: String): CompletableDeferred<Unit> = CompletableDeferred<Unit>().also { gates[uri] = it }

    override suspend fun open(uri: String): RemoteOpenResult {
        val displayName = uri.substringAfterLast('/')
        val source = FakeComicSource(displayName)
        opened += source
        try {
            gates[uri]?.await()
        } catch (e: CancellationException) {
            source.close()
            throw e
        }
        failure?.let { throw it }
        return RemoteOpenResult.Ready(source, BookIdentity.of(displayName, SIZE_BYTES), displayName, SIZE_BYTES)
    }

    companion object {
        const val SIZE_BYTES = 4096L
    }
}

private class FakeProgressDao : ProgressDao {
    override suspend fun get(bookId: String): ReadingProgress? = null
    override fun observe(bookId: String): Flow<ReadingProgress?> = flowOf(null)
    override suspend fun upsert(progress: ReadingProgress) = Unit
    override suspend fun clearOpening(bookId: String) = Unit

    override suspend fun recordOpening(view: com.inkvault.core.data.PageView) = Unit
    override suspend fun clear(bookId: String) = Unit
    override suspend fun mostRecent(): ReadingProgress? = null
    override fun observeAll(): Flow<List<ReadingProgress>> = flowOf(emptyList())
}

@OptIn(ExperimentalCoroutinesApi::class)
class MainDispatcherRule(
    val dispatcher: TestDispatcher = StandardTestDispatcher(),
) : TestWatcher() {
    override fun starting(description: Description) = Dispatchers.setMain(dispatcher)
    override fun finished(description: Description) = Dispatchers.resetMain()
}
