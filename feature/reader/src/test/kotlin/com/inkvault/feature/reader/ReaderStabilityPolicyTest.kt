package com.inkvault.feature.reader

import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.inkvault.core.data.PageView
import com.inkvault.core.data.ProgressDao
import com.inkvault.core.data.ReadingProgress
import com.inkvault.core.data.settings.InMemorySettings
import com.inkvault.model.Page
import com.inkvault.remote.core.RemoteBookOpener
import com.inkvault.remote.core.RemoteOpenResult
import com.inkvault.source.ComicSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReaderStabilityPolicyTest {

    private val mainDispatcher = StandardTestDispatcher()

    @Before fun setUp() {
        Dispatchers.setMain(mainDispatcher)
    }

    @After fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test fun `classifyPageReadError distinguishes network timeouts from decode errors`() {
        assertEquals(
            PageReadError.NETWORK_TIMEOUT,
            classifyPageReadError(SocketTimeoutException("read timed out"), isRemote = false),
        )
        assertEquals(
            PageReadError.NETWORK_TIMEOUT,
            classifyPageReadError(IOException("SMB connection reset by peer"), isRemote = true),
        )
        assertEquals(
            PageReadError.DECODE_ERROR,
            classifyPageReadError(IOException("corrupt image header"), isRemote = true),
        )
        assertEquals(
            PageReadError.DECODE_ERROR,
            classifyPageReadError(IOException("broken pipe"), isRemote = false),
        )
    }

    @Test fun `closeBook resets reader state and closes active source off-thread`() = runTest(mainDispatcher) {
        val closedLatch = CountDownLatch(1)
        val closedThread = AtomicReference<String?>(null)
        val source = object : ComicSource {
            override val pages = listOf(Page(0, "001.png"))
            override fun openPage(index: Int): InputStream = ByteArrayInputStream(TINY_PNG)
            override fun close() {
                closedThread.set(Thread.currentThread().name)
                closedLatch.countDown()
            }
        }
        val vm = buildVm(
            totalRamBytes = 4L * 1024 * 1024 * 1024,
            opener = object : BookOpener {
                override suspend fun open(uri: Uri, password: String?): Pair<Closeable, String> = source to "book-1"
            },
        )
        vm.open(Uri.parse("file:///tmp/test.cbz"))
        advanceUntilIdle()
        assertEquals(1, vm.ui.value.pageCount)

        vm.closeBook()

        assertEquals(0, vm.ui.value.pageCount)
        assertEquals("", vm.ui.value.bookId)
        assertFalse(vm.ui.value.loading)
        assertTrue(vm.failedPages.value.isEmpty())
        assertTrue("source.close() should run off-thread", closedLatch.await(5, TimeUnit.SECONDS))
        assertNotNull(closedThread.get())
    }

    @Test fun `remote pageImage retries once on transient IOException and records reason when exhausted`() =
        runTest(mainDispatcher) {
            val page0Attempts = AtomicInteger(0)
            val page1Attempts = AtomicInteger(0)
            val source = object : ComicSource {
                override val pages = listOf(Page(0, "001.png"), Page(1, "002.png"))
                override fun openPage(index: Int): InputStream = when (index) {
                    0 -> {
                        if (page0Attempts.incrementAndGet() == 1) {
                            throw SocketTimeoutException("transient SMB timeout")
                        }
                        ByteArrayInputStream(TINY_PNG)
                    }
                    else -> {
                        page1Attempts.incrementAndGet()
                        throw SocketTimeoutException("persistent SMB timeout")
                    }
                }
                override fun close() = Unit
            }
            val vm = buildVm(
                totalRamBytes = 8L * 1024 * 1024 * 1024,
                remoteOpener = object : RemoteBookOpener {
                    override suspend fun open(uri: String): RemoteOpenResult =
                        RemoteOpenResult.Ready(source, "remote-1", "test.cbz", 128L)
                },
            )
            vm.open(Uri.parse("inkvault-remote://srv/share/test.cbz"))
            advanceUntilIdle()

            val p0 = vm.pageImage(0)
            assertNotNull("page 0 should succeed on automatic retry", p0)
            assertEquals(2, page0Attempts.get())
            assertFalse(0 in vm.failedPages.value)

            val p1 = vm.pageImage(1)
            assertNull("page 1 should fail after exhausting retry", p1)
            assertEquals(2, page1Attempts.get())
            assertTrue(1 in vm.failedPages.value)
            assertEquals(PageReadError.NETWORK_TIMEOUT, vm.failedPageReasons.value[1])

            vm.invalidatePage(1)
            assertFalse(1 in vm.failedPages.value)
            assertNull(vm.failedPageReasons.value[1])
        }

    private fun buildVm(
        totalRamBytes: Long,
        opener: BookOpener = object : BookOpener {
            override suspend fun open(uri: Uri, password: String?): Pair<Closeable, String> =
                throw IOException("unused")
        },
        remoteOpener: RemoteBookOpener = object : RemoteBookOpener {
            override suspend fun open(uri: String): RemoteOpenResult =
                throw IOException("unused")
        },
    ): ReaderViewModel {
        val settings = InMemorySettings()
        val dao = object : ProgressDao {
            override suspend fun get(bookId: String): ReadingProgress? = null
            override fun observe(bookId: String): Flow<ReadingProgress?> = flowOf(null)
            override suspend fun upsert(progress: ReadingProgress) = Unit
            override suspend fun clearOpening(bookId: String) = Unit
            override suspend fun recordOpening(view: PageView) = Unit
            override suspend fun clear(bookId: String) = Unit
            override suspend fun mostRecent(): ReadingProgress? = null
            override fun observeAll(): Flow<List<ReadingProgress>> = flowOf(emptyList())
        }
        return ReaderViewModel(
            context = ApplicationProvider.getApplicationContext(),
            progressDao = dao,
            totalRamBytes = totalRamBytes,
            prefs = settings,
            rendering = settings,
            appPrefs = settings,
            bookOpener = opener,
            remoteBookOpener = remoteOpener,
        )
    }

    companion object {
        private val TINY_PNG = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
            0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
            0x08, 0x02, 0x00, 0x00, 0x00, 0x90.toByte(), 0x77, 0x53,
            0xDE.toByte(), 0x00, 0x00, 0x00, 0x0C, 0x49, 0x44, 0x41,
            0x54, 0x08, 0xD7.toByte(), 0x63, 0xF8.toByte(), 0xCF.toByte(), 0xC0.toByte(), 0x00,
            0x00, 0x03, 0x01, 0x01, 0x00, 0x18, 0xDD.toByte(), 0x8D.toByte(),
            0xB0.toByte(), 0x00, 0x00, 0x00, 0x00, 0x49, 0x45, 0x4E,
            0x44, 0xAE.toByte(), 0x42, 0x60, 0x82.toByte(),
        )
    }
}
