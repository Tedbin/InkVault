package com.inkvault.feature.remote

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.SavedStateHandle
import com.inkvault.core.thumbnails.ThumbnailPipeline
import com.inkvault.remote.core.RangeTransport
import com.inkvault.remote.core.TransportCoverFetcher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/**
 * Regression tests for Issue #26:
 * - `BrowseState.canGoUp()` is false at the server root so `BackHandler` is disabled and
 *   Android Predictive Back delegates to NavHost.
 * - `BrowseViewModel.goUp()` renders the cached parent directory snapshot immediately without
 *   flashing `BrowseState.Loading` or failing on a transient refresh error.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BrowseNavigationRegressionTest {

    @get:Rule val temp = TemporaryFolder()

    @Before fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test fun `canGoUp is false at root and true in nested folders`() {
        val atRoot = BrowseState.Content(path = "/", rootPath = "/", entries = emptyList())
        val atCustomRoot = BrowseState.Content(path = "/comics", rootPath = "/comics", entries = emptyList())
        val nested = BrowseState.Content(path = "/comics/vol1", rootPath = "/comics", entries = emptyList())

        assertFalse(atRoot.canGoUp())
        assertFalse(atCustomRoot.canGoUp())
        assertFalse(BrowseState.Loading.canGoUp())
        assertTrue(nested.canGoUp())
    }

    @Test fun `goUp immediately serves cached parent directory without flashing Loading`() = runBlocking {
        val rootEntries = listOf(
            RemoteEntry("Manga", "/Manga", isDirectory = true, sizeBytes = 0L),
            RemoteEntry("OneShot.cbz", "/OneShot.cbz", isDirectory = false, sizeBytes = 1024L),
        )
        val childEntries = listOf(
            RemoteEntry("Vol01.cbz", "/Manga/Vol01.cbz", isDirectory = false, sizeBytes = 2048L),
        )
        var failRootRefresh = false
        val rootRefreshGate = CompletableDeferred<Unit>()
        var rootListCount = 0

        val browser = object : RemoteBrowser {
            override suspend fun rootPath(serverId: String): String = "/"
            override suspend fun listDir(serverId: String, path: String): List<RemoteEntry> = when (path) {
                "/" -> {
                    rootListCount += 1
                    if (rootListCount > 1) {
                        rootRefreshGate.await()
                        if (failRootRefresh) throw IOException("transient refresh hiccup")
                    }
                    rootEntries
                }
                "/Manga" -> childEntries
                else -> emptyList()
            }
        }
        val covers = TransportCoverFetcher { _, _ ->
            object : RangeTransport {
                override fun sizeBytes(): Long = 0L
                override fun readAt(offset: Long, length: Int): ByteArray = ByteArray(0)
                override fun close() = Unit
            }
        }
        val history = BrowseHistoryStore(
            PreferenceDataStoreFactory.create(
                scope = CoroutineScope(Dispatchers.IO + Job()),
                produceFile = { File(temp.root, "browse_reg.preferences_pb") },
            ),
        )

        val vm = BrowseViewModel(
            savedStateHandle = SavedStateHandle(mapOf("serverId" to "nas1")),
            browser = browser,
            covers = covers,
            history = history,
            thumbnails = ThumbnailPipeline(temp.newFolder("thumbs")),
        )
        val initial = withTimeout(5_000) {
            vm.state.first { it is BrowseState.Content && it.path == "/" } as BrowseState.Content
        }
        assertEquals("/", initial.path)
        assertFalse(initial.canGoUp())

        vm.openDir("/Manga")
        val inChild = withTimeout(5_000) {
            vm.state.first { it is BrowseState.Content && it.path == "/Manga" } as BrowseState.Content
        }
        assertEquals("/Manga", inChild.path)
        assertTrue(inChild.canGoUp())

        // Go up while the background refresh of "/" is gated and will fail transiently.
        failRootRefresh = true
        assertTrue(vm.goUp())
        // Immediately after goUp() (before rootRefreshGate completes), cached "/" is already visible!
        val immediate = vm.state.value as BrowseState.Content
        assertEquals("/", immediate.path)
        assertEquals(rootEntries.map { it.name }, immediate.entries.map { it.name })

        // Even if the background refresh throws IOException, cached parent content stays visible.
        rootRefreshGate.complete(Unit)
        kotlinx.coroutines.delay(150)
        val afterRefreshFail = vm.state.value as BrowseState.Content
        assertEquals("/", afterRefreshFail.path)
    }

    @Test fun `openDir into fast uncached subfolder does not flash BrowseState Loading`() = runBlocking {
        val childGate = CompletableDeferred<Unit>()
        val browser = object : RemoteBrowser {
            override suspend fun rootPath(serverId: String): String = "/"
            override suspend fun listDir(serverId: String, path: String): List<RemoteEntry> = when (path) {
                "/" -> listOf(RemoteEntry("Manga", "/Manga", isDirectory = true, sizeBytes = 0L))
                "/Manga" -> {
                    childGate.await()
                    listOf(RemoteEntry("Vol01.cbz", "/Manga/Vol01.cbz", isDirectory = false, sizeBytes = 1024L))
                }
                else -> emptyList()
            }
        }
        val covers = TransportCoverFetcher { _, _ ->
            object : RangeTransport {
                override fun sizeBytes(): Long = 0L
                override fun readAt(offset: Long, length: Int): ByteArray = ByteArray(0)
                override fun close() = Unit
            }
        }
        val history = BrowseHistoryStore(
            PreferenceDataStoreFactory.create(
                scope = CoroutineScope(Dispatchers.IO + Job()),
                produceFile = { File(temp.root, "browse_no_flash.preferences_pb") },
            ),
        )
        val vm = BrowseViewModel(
            savedStateHandle = SavedStateHandle(mapOf("serverId" to "nas1")),
            browser = browser,
            covers = covers,
            history = history,
            thumbnails = ThumbnailPipeline(temp.newFolder("thumbs_no_flash")),
        )
        withTimeout(5_000) { vm.state.first { it is BrowseState.Content && it.path == "/" } }

        // Open uncached subfolder: parent Content must remain visible during the grace window.
        vm.openDir("/Manga")
        assertTrue(
            "Opening uncached subfolder must not immediately flash Loading",
            vm.state.value is BrowseState.Content && (vm.state.value as BrowseState.Content).path == "/",
        )

        // Complete fast LAN listing: transitions directly to /Manga Content without Loading flash.
        childGate.complete(Unit)
        val child = withTimeout(5_000) {
            vm.state.first { it is BrowseState.Content && it.path == "/Manga" } as BrowseState.Content
        }
        assertEquals("/Manga", child.path)
    }
}
