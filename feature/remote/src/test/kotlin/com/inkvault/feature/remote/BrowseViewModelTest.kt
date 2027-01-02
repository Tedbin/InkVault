package com.inkvault.feature.remote

import android.graphics.Bitmap
import android.net.Uri
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.inkvault.core.thumbnails.ThumbnailPipeline
import com.inkvault.remote.core.TransportCoverFetcher
import com.inkvault.remote.core.parseRemoteUri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import java.util.concurrent.Executors
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Browse ViewModel over a scripted in-memory folder tree: the listing seam is faked the
 * way [FakeRangeTransport]-style fakes fake the transport seam, while archive parsing
 * (covers decode real ZIPs through the real fetcher), Uri round-trips and the state
 * machine (loading/content/failure/retry/back/restore) are all real.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BrowseViewModelTest {

    @get:Rule val tmp = TemporaryFolder()

    private val viewModelStore = ViewModelStore()
    private val historyScopes = mutableListOf<CoroutineScope>()
    private var vmKeySeq = 0
    private lateinit var mainDispatcher: ExecutorCoroutineDispatcher

    // viewModelScope runs on Dispatchers.Main while listings/DataStore hop to Dispatchers.IO:
    // a dedicated single-thread dispatcher avoids UnconfinedTestDispatcher cross-thread races.
    @OptIn(ExperimentalCoroutinesApi::class)
    @Before fun setMain() {
        mainDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        Dispatchers.setMain(mainDispatcher)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @After fun resetMain() {
        viewModelStore.clear()
        historyScopes.forEach { it.cancel() }
        historyScopes.clear()
        runBlocking(mainDispatcher) {}
        Dispatchers.resetMain()
        mainDispatcher.close()
    }

    private class FakeBrowser(
        var root: String = "/books",
        var tree: Map<String, List<RemoteEntry>> = emptyMap(),
        var failures: Int = 0,
        var rootFailures: Int = 0,
    ) : RemoteBrowser {
        val listed = ArrayList<String>()

        override suspend fun rootPath(serverId: String): String {
            if (rootFailures > 0) {
                rootFailures--
                throw IOException("root probe failed")
            }
            return root
        }

        override suspend fun listDir(serverId: String, path: String): List<RemoteEntry> {
            listed.add(path)
            if (failures > 0) {
                failures--
                throw IOException("server down")
            }
            return tree[path] ?: throw IOException("no such dir: $path")
        }
    }

    /** In-memory range transport so covers parse real archives, never canned pages. */
    private class FakeCoverTransport(val bytes: ByteArray) : com.inkvault.remote.core.RangeTransport {
        var closes = 0

        override fun sizeBytes(): Long = bytes.size.toLong()

        override fun readAt(offset: Long, length: Int): ByteArray {
            if (offset + length > bytes.size) throw IOException("read past end")
            return bytes.copyOfRange(offset.toInt(), (offset + length).toInt())
        }

        override fun close() {
            closes++
        }
    }

    private fun zipBytes(entries: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            entries.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun history(name: String = "browse.preferences_pb"): BrowseHistoryStore {
        val scope = CoroutineScope(Dispatchers.IO + Job())
        historyScopes.add(scope)
        return BrowseHistoryStore(
            PreferenceDataStoreFactory.create(
                scope = scope,
                produceFile = { File(tmp.root, name) },
            ),
        )
    }

    private fun pngBytes(width: Int = 8, height: Int = 8): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.BLUE)
        return ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            bitmap.recycle()
            out.toByteArray()
        }
    }

    private fun thumbs(name: String = "thumbs_${System.nanoTime()}"): ThumbnailPipeline =
        ThumbnailPipeline(File(tmp.root, name), dispatcher = Dispatchers.Unconfined)

    private fun viewModel(
        handle: SavedStateHandle,
        browser: FakeBrowser = FakeBrowser(),
        archives: Map<String, ByteArray> = emptyMap(),
        store: BrowseHistoryStore = history(),
        pipeline: ThumbnailPipeline = thumbs(),
        onCoverFetch: ((String) -> Unit)? = null,
    ): BrowseViewModel {
        val fetcher = TransportCoverFetcher { _, path ->
            onCoverFetch?.invoke(path)
            FakeCoverTransport(archives[path] ?: throw IOException("no such book: $path"))
        }
        val vm = BrowseViewModel(handle, browser, fetcher, store, pipeline)
        return registerVm(vm)
    }

    private fun registerVm(vm: BrowseViewModel): BrowseViewModel {
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = vm as T
        }
        return ViewModelProvider(viewModelStore, factory)["vm_" + (vmKeySeq++), BrowseViewModel::class.java]
    }

    private fun handle(serverId: String = "srv-1", path: String? = null): SavedStateHandle =
        SavedStateHandle(
            buildMap {
                put("serverId", serverId)
                if (path != null) put("path", Uri.encode(path))
            },
        )

    private fun dir(path: String, vararg names: String): List<RemoteEntry> =
        names.map { name ->
            val isDir = !name.endsWith(".cbz")
            RemoteEntry(name, join(path, name), isDir, if (isDir) 0L else 128L)
        }

    /** Listings hop to IO, so every state assertion awaits instead of reading eagerly. */
    private fun runBrowseTest(block: suspend () -> Unit) = runBlocking {
        withTimeout(15_000L) { block() }
    }

    private suspend fun contentAt(vm: BrowseViewModel, path: String): BrowseState.Content =
        vm.state.first { it is BrowseState.Content && it.path == path } as BrowseState.Content

    @Test fun `starts at the root and lists content`() = runBrowseTest {
        val browser = FakeBrowser(tree = mapOf("/books" to dir("/books", "sub", "a.cbz")))
        val vm = viewModel(handle(), browser)
        val content = contentAt(vm, "/books")
        assertEquals("/books", content.rootPath)
        assertEquals(listOf("sub", "a.cbz"), content.entries.map { it.name })
        assertEquals(listOf("/books"), browser.listed)
    }

    @Test fun `failure shows the error and retry recovers`() = runBrowseTest {
        val browser = FakeBrowser(
            tree = mapOf("/books" to dir("/books", "a.cbz")),
            failures = 1,
        )
        val vm = viewModel(handle(), browser)
        val failed = vm.state.first { it is BrowseState.Failed } as BrowseState.Failed
        assertEquals("/books", failed.path)
        vm.retry()
        val content = contentAt(vm, "/books")
        assertEquals(listOf("a.cbz"), content.entries.map { it.name })
    }

    @Test fun `vanishing mid-listing never crashes and keeps its path`() = runBrowseTest {
        val browser = FakeBrowser(failures = Int.MAX_VALUE)
        val vm = viewModel(handle(), browser)
        val failed = vm.state.first { it is BrowseState.Failed } as BrowseState.Failed
        assertEquals("/books", failed.path)
    }

    @Test fun `descend and back climb the tree`() = runBrowseTest {
        val browser = FakeBrowser(
            tree = mapOf(
                "/books" to dir("/books", "sub"),
                "/books/sub" to dir("/books/sub", "deep", "a.cbz"),
                "/books/sub/deep" to dir("/books/sub/deep", "b.cbz"),
            ),
        )
        val vm = viewModel(handle(), browser)
        contentAt(vm, "/books")
        vm.openDir("/books/sub")
        contentAt(vm, "/books/sub")
        vm.openDir("/books/sub/deep")
        contentAt(vm, "/books/sub/deep")
        assertTrue(vm.goUp())
        contentAt(vm, "/books/sub")
        assertTrue(vm.goUp())
        contentAt(vm, "/books")
        // At the record root the host pops instead of climbing past it.
        assertEquals(false, vm.goUp())
        contentAt(vm, "/books")
    }

    @Test fun `openDir remembers the path for restore and history`() = runBrowseTest {
        val browser = FakeBrowser(
            tree = mapOf(
                "/books" to dir("/books", "sub"),
                "/books/sub" to dir("/books/sub", "a.cbz"),
            ),
        )
        val holder = handle()
        val store = history()
        val fetcher = TransportCoverFetcher { _, _ -> throw IOException("no covers here") }
        val vm = registerVm(BrowseViewModel(holder, browser, fetcher, store, thumbs()))
        contentAt(vm, "/books")
        vm.openDir("/books/sub")
        contentAt(vm, "/books/sub")
        // Restore is synchronous: the encoded path is in the handle before listing lands.
        assertEquals(Uri.encode("/books/sub"), holder.get<String>("path"))
        // The navigation awaits the persist before listing, so reaching content means the
        // history write has landed — no poll, no race.
        assertEquals("/books/sub", store.lastDir("srv-1"))
    }

    @Test fun `process death restores the saved folder over history`() = runBrowseTest {
        val browser = FakeBrowser(
            tree = mapOf(
                "/books" to dir("/books", "sub", "other"),
                "/books/sub" to dir("/books/sub", "a.cbz"),
                "/books/other" to dir("/books/other", "b.cbz"),
            ),
        )
        val store = history()
        store.saveDir("srv-1", "/books/other")
        // The SavedStateHandle carries what openDir stored: the encoded in-progress folder.
        val vm = viewModel(handle(path = "/books/sub"), browser, store = store)
        val content = contentAt(vm, "/books/sub")
        assertEquals(listOf("a.cbz"), content.entries.map { it.name })
    }

    @Test fun `favorite folder launch does not pollute Remote tab initial cached path`() = runBrowseTest {
        val browser = FakeBrowser(
            tree = mapOf(
                "/books" to dir("/books", "sub"),
                "/books/sub" to dir("/books/sub", "a.cbz"),
            ),
        )
        val store = history()
        val favVm = viewModel(handle(path = "/books/sub"), browser, store = store)
        contentAt(favVm, "/books/sub")

        // Next launch from Remote tab (no explicit path) must NOT seed /books/sub before settling on /books.
        val remoteVm = viewModel(handle(), browser, store = store)
        assertTrue(
            "Remote tab launch must not seed Favorite shortcut path /books/sub",
            (remoteVm.state.value as? BrowseState.Content)?.path != "/books/sub",
        )
        assertEquals("/books", contentAt(remoteVm, "/books").path)
    }

    @Test fun `first launch falls back to history then the record root`() = runBrowseTest {
        val browser = FakeBrowser(
            tree = mapOf(
                "/books" to dir("/books", "a.cbz"),
                "/books/sub" to dir("/books/sub", "b.cbz"),
            ),
        )
        val store = history()
        store.saveDir("srv-1", "/books/sub")
        val remembered = viewModel(handle(), browser, store = store)
        assertEquals("/books/sub", contentAt(remembered, "/books/sub").path)
        // No handle and no history: the record root, which the fake serves as "/books".
        // A separate store file: one DataStore per file, so no two instances share one.
        val fresh = viewModel(handle(serverId = "srv-9"), browser, store = history("fresh.preferences_pb"))
        assertEquals("/books", contentAt(fresh, "/books").path)
    }

    @Test fun `remembered and restored folders outside a narrowed root fall back to it`() = runBrowseTest {
        // The record root narrowed after the folder was remembered (or restored):
        // opening the stale path would browse outside the share, so both clamp —
        // including the sibling-prefix trap ("/books2" is not under "/books").
        val browser = FakeBrowser(
            root = "/books",
            tree = mapOf("/books" to dir("/books", "a.cbz")),
        )
        val store = history()
        store.saveDir("srv-1", "/old-root/deep")
        val remembered = viewModel(handle(), browser, store = store)
        assertEquals("/books", contentAt(remembered, "/books").path)
        val restored = viewModel(handle(path = "/old-root/deep"), browser)
        assertEquals("/books", contentAt(restored, "/books").path)
        val sibling = viewModel(handle(path = "/books2"), browser)
        assertEquals("/books", contentAt(sibling, "/books").path)
    }

    @Test fun `failed root probe loads nothing and retries when the server wakes`() = runBrowseTest {
        // The clamp cannot validate against an unknown root, so a failed probe loads
        // nothing at all — no listing attempt escapes — and retry re-resolves first.
        // Without the three-states shape this opens "/" unclamped once the hiccup clears.
        val browser = FakeBrowser(
            rootFailures = 1,
            tree = mapOf("/books" to dir("/books", "a.cbz")),
        )
        val vm = viewModel(handle(), browser)
        val failed = vm.state.first { it is BrowseState.Failed } as BrowseState.Failed
        assertTrue(browser.listed.isEmpty())
        vm.retry()
        assertEquals("/books", contentAt(vm, "/books").path)
        assertTrue(failed.path.isNotEmpty())
    }

    @Test fun `history round-trips per server and rejects hostile paths`() = runBrowseTest {
        val store = history()
        store.saveDir("a", "/books/sub")
        assertEquals("/books/sub", store.lastDir("a"))
        assertNull(store.lastDir("b"))
        // A hostile write never lands, so the good value survives it.
        store.saveDir("a", "/../escape")
        store.saveDir("a", "relative/path")
        assertEquals("/books/sub", store.lastDir("a"))
    }

    @Test fun `covers resolve to real decoded bitmaps via thumbnail pipeline and failures never block the list`() = runBrowseTest {
        val page = pngBytes(16, 24)
        val archives = mapOf(
            "/books/good.cbz" to zipBytes(mapOf("cover.png" to page, "p02.png" to pngBytes())),
            "/books/broken.cbz" to "not a zip at all".toByteArray(),
        )
        val browser = FakeBrowser(
            tree = mapOf("/books" to dir("/books", "good.cbz", "broken.cbz")),
        )
        val vm = viewModel(handle(), browser, archives)
        val content = contentAt(vm, "/books")
        // Pass-through order is the fake's insertion order; sorting is the resolver's job,
        // pinned in RemoteListingTest rather than asserted through the seam fake.
        assertEquals(listOf("good.cbz", "broken.cbz"), content.entries.map { it.name })
        // The list is content while covers resolve on their own pass; a hostile book
        // degrades per tile instead of failing the folder.
        val resolved = vm.coversByPath.first { it.size == 2 }
        val good = resolved["/books/good.cbz"] as CoverState.Ready
        assertTrue(good.bitmap.width > 0 && good.bitmap.height > 0)
        assertEquals(CoverState.Failed, resolved["/books/broken.cbz"])
    }

    @Test fun `switching directories reuses thumbnail pipeline cache without re-fetching`() = runBrowseTest {
        val fetches = java.util.concurrent.atomic.AtomicInteger(0)
        val archives = mapOf(
            "/books/a.cbz" to zipBytes(mapOf("cover.png" to pngBytes(16, 24))),
        )
        val browser = FakeBrowser(
            tree = mapOf(
                "/books" to dir("/books", "sub", "a.cbz"),
                "/books/sub" to dir("/books/sub"),
            ),
        )
        val pipeline = thumbs("reuse_thumbs")
        val vm = viewModel(
            handle(),
            browser,
            archives,
            pipeline = pipeline,
            onCoverFetch = { fetches.incrementAndGet() },
        )
        contentAt(vm, "/books")
        val firstPass = vm.coversByPath.first { it.containsKey("/books/a.cbz") }
        assertTrue(firstPass["/books/a.cbz"] is CoverState.Ready)
        assertEquals(1, fetches.get())

        // Descend and come back: disk/memory cache stays warm, zero extra network fetches.
        vm.openDir("/books/sub")
        contentAt(vm, "/books/sub")
        vm.openDir("/books")
        contentAt(vm, "/books")
        val secondPass = vm.coversByPath.first { it.containsKey("/books/a.cbz") }
        assertTrue(secondPass["/books/a.cbz"] is CoverState.Ready)
        assertEquals(1, fetches.get())
    }

    @Test fun `setSortOrder re-sorts entries by name, size, and lastModifiedMs with folders first`() = runBrowseTest {
        val entries = listOf(
            RemoteEntry("b.cbz", "/books/b.cbz", false, sizeBytes = 500L, lastModifiedMs = 100L),
            RemoteEntry("sub", "/books/sub", true, sizeBytes = 0L, lastModifiedMs = 50L),
            RemoteEntry("a.cbz", "/books/a.cbz", false, sizeBytes = 100L, lastModifiedMs = 300L),
            RemoteEntry("c.cbz", "/books/c.cbz", false, sizeBytes = 300L, lastModifiedMs = 200L),
        )
        val browser = FakeBrowser(tree = mapOf("/books" to entries))
        val vm = viewModel(handle(), browser)
        contentAt(vm, "/books")

        vm.setSortOrder(BrowseSortOrder.LAST_MODIFIED, ascending = false)
        assertEquals(
            listOf("sub", "a.cbz", "c.cbz", "b.cbz"),
            (vm.state.value as BrowseState.Content).entries.map { it.name },
        )

        vm.setSortOrder(BrowseSortOrder.SIZE, ascending = true)
        assertEquals(
            listOf("sub", "a.cbz", "c.cbz", "b.cbz"),
            (vm.state.value as BrowseState.Content).entries.map { it.name },
        )

        vm.setSortOrder(BrowseSortOrder.NAME, ascending = true)
        assertEquals(
            listOf("sub", "a.cbz", "b.cbz", "c.cbz"),
            (vm.state.value as BrowseState.Content).entries.map { it.name },
        )
    }

    @Test fun `content exposes scatter image detection counts`() = runBrowseTest {
        val entries = listOf(
            RemoteEntry("001.jpg", "/books/001.jpg", false, 100L),
            RemoteEntry("002.webp", "/books/002.webp", false, 200L),
            RemoteEntry("vol1.cbz", "/books/vol1.cbz", false, 300L),
            RemoteEntry("sub", "/books/sub", true, 0L),
        )
        val browser = FakeBrowser(tree = mapOf("/books" to entries))
        val vm = viewModel(handle(), browser)
        val content = contentAt(vm, "/books")
        assertTrue(content.hasScatterImages)
        assertEquals(2, content.imageEntryCount)
    }

    @Test fun `reader uris round-trip hostile names exactly`() = runBrowseTest {
        val names = listOf(
            "Batman + Robin.cbz",
            "a%2Fb.cbz",
            "100% legit + (special).cbz",
            "漫畫01.cbz",
            "plain.cbz",
        )
        val vm = viewModel(handle(serverId = "srv-1"))
        for (name in names) {
            val entry = RemoteEntry(name, "/books/$name", false, 1L)
            val parsed = parseRemoteUri(vm.readerUriFor(entry))
            assertEquals("srv-1", parsed.serverId)
            assertEquals("/books/$name", parsed.path)
            assertEquals(name, parsed.displayName)
        }
        // Spot-check the encoding itself: a literal plus must arrive encoded, never raw.
        val uri = vm.readerUriFor(RemoteEntry("Batman + Robin.cbz", "/Batman + Robin.cbz", false, 1L))
        assertEquals("inkvault-remote://srv-1/Batman%20%2B%20Robin.cbz", uri)
    }

    @Test fun `browse route round-trips hostile paths as one argument`() {
        val paths = listOf(
            "/Batman + Robin.cbz",
            "/comics/a%2Fb.cbz",
            "/漫畫/01.cbz",
            "/plain.cbz",
        )
        for (path in paths) {
            val route = browseRoute("srv-1", path)
            if (!route.startsWith("remote/browse/srv-1?path=")) {
                fail("route lost its shape: $route")
            }
            assertEquals(path, Uri.decode(route.substringAfter("?path=")))
        }
        // No start folder rides no path argument at all.
        assertEquals("remote/browse/srv-1", browseRoute("srv-1"))
    }

    @Test fun `tapping a book persists the active subfolder for return restore`() = runBlocking {
        val browser = FakeBrowser(
            root = "/",
            tree = mapOf(
                "/" to listOf(RemoteEntry("ACG", "/ACG", isDirectory = true, sizeBytes = 0L)),
                "/ACG" to listOf(RemoteEntry("01.cbz", "/ACG/01.cbz", isDirectory = false, sizeBytes = 42L)),
            ),
        )
        val hist = history("persist_book_tap.preferences_pb")
        val handle = SavedStateHandle(mapOf("serverId" to "srv-1"))
        val vm = BrowseViewModel(
            handle,
            browser,
            TransportCoverFetcher { _, _ -> throw IOException("no cover") },
            hist,
            thumbs(),
        )
        withTimeout(5_000) { vm.state.first { it is BrowseState.Content && it.path == "/" } }

        vm.openDir("/ACG")
        val content = withTimeout(5_000) {
            vm.state.first { it is BrowseState.Content && it.path == "/ACG" }
        } as BrowseState.Content
        var openedUri: String? = null
        vm.onEntryTap(content.entries.single(), { openedUri = it })
        withTimeout(5_000) {
            while (hist.lastDir("srv-1") != "/ACG") kotlinx.coroutines.delay(10)
        }

        assertEquals("inkvault-remote://srv-1/ACG/01.cbz", openedUri)
        assertEquals("/ACG", Uri.decode(handle.get<String>("path")))
        assertEquals("/ACG", hist.lastDir("srv-1"))
    }
}
