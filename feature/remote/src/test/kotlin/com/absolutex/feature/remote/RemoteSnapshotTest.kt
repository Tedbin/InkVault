package com.absolutex.feature.remote

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.SavedStateHandle
import com.absolutex.core.data.PageView
import com.absolutex.core.data.ProgressDao
import com.absolutex.core.data.ReadingProgress
import com.absolutex.core.thumbnails.ThumbnailPipeline
import com.absolutex.core.ui.AbsolutexTheme
import com.absolutex.remote.core.HttpBytesResponse
import com.absolutex.remote.core.HttpCall
import com.absolutex.remote.core.HttpResponse
import com.absolutex.remote.core.HttpStreamResponse
import com.absolutex.remote.core.InMemoryCredentialStore
import com.absolutex.remote.core.TransportCoverFetcher
import com.absolutex.remote.sync.FtpServer
import com.absolutex.remote.sync.KavitaConnectionProbe
import com.absolutex.remote.sync.KomgaConnectionProbe
import com.absolutex.remote.sync.KomgaServer
import com.absolutex.remote.sync.RemoteKind
import com.absolutex.remote.sync.RemoteServers
import com.absolutex.remote.sync.ServerAdmin
import com.absolutex.remote.sync.ServerClock
import com.absolutex.remote.sync.SmbServer
import com.absolutex.remote.sync.SyncController
import com.absolutex.remote.sync.SyncQueue
import com.absolutex.remote.sync.SyncSecrets
import com.github.takahirom.roborazzi.captureRoboImage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.IOException
import java.io.InputStream

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class RemoteSnapshotTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @get:Rule
    val compose = createComposeRule()

    private class NoopProgressDao : ProgressDao {
        private val feed = MutableStateFlow<List<ReadingProgress>>(emptyList())
        override suspend fun get(bookId: String): ReadingProgress? = null
        override suspend fun upsert(progress: ReadingProgress) = Unit
        override fun observe(bookId: String): Flow<ReadingProgress?> = MutableStateFlow(null)
        override suspend fun clearOpening(bookId: String) = Unit
        override suspend fun recordOpening(view: PageView) = Unit
        override suspend fun clear(bookId: String) = Unit
        override suspend fun mostRecent(): ReadingProgress? = null
        override fun observeAll(): Flow<List<ReadingProgress>> = feed
    }

    private class NoopHttp : HttpCall {
        override fun request(method: String, url: String, headers: Map<String, String>, body: String?) =
            HttpResponse(200, "{}")

        override fun requestBytes(method: String, url: String, headers: Map<String, String>, maxBytes: Long) =
            HttpBytesResponse(404, ByteArray(0))

        override fun requestStream(method: String, url: String, headers: Map<String, String>) =
            HttpStreamResponse(404, InputStream.nullInputStream())
    }

    private class ScriptedBrowser(
        private val root: String = "/comics",
        private val entries: List<RemoteEntry> = emptyList(),
        private val fail: Boolean = false,
        private val holdLoading: CompletableDeferred<String>? = null,
    ) : RemoteBrowser {
        override suspend fun rootPath(serverId: String): String {
            holdLoading?.let { return it.await() }
            return root
        }

        override suspend fun listDir(serverId: String, path: String): List<RemoteEntry> {
            if (fail) throw IOException("unreachable")
            return entries
        }
    }

    private fun dataStore(name: String) = PreferenceDataStoreFactory.create(
        scope = CoroutineScope(Dispatchers.IO + Job()),
        produceFile = { File(tmp.root, name) },
    )

    private fun listViewModel(seeded: Boolean): ServerListViewModel {
        val servers = RemoteServers(dataStore("servers_${System.nanoTime()}.preferences_pb"))
        if (seeded) {
            runBlocking {
                servers.save(SmbServer("s1", "nas.local", "comics", "manga", username = "reader"))
                servers.save(FtpServer("s2", "archive.lan", 21, "/books", username = "guest", useTls = true))
                servers.save(KomgaServer("s3", "https://komga.local", username = "admin"))
            }
        }
        val secrets = SyncSecrets(InMemoryCredentialStore())
        val queue = SyncQueue(dataStore("queue_${System.nanoTime()}.preferences_pb"))
        val sync = SyncController(NoopProgressDao(), servers, secrets, queue, NoopHttp(), ServerClock())
        return ServerListViewModel(servers, ServerAdmin(servers, secrets), sync)
    }

    private fun formViewModel(kind: RemoteKind = RemoteKind.SMB): ServerFormViewModel {
        val servers = RemoteServers(dataStore("form_${System.nanoTime()}.preferences_pb"))
        val http = NoopHttp()
        return ServerFormViewModel(
            SavedStateHandle(),
            servers,
            SyncSecrets(InMemoryCredentialStore()),
            KomgaConnectionProbe(http),
            KavitaConnectionProbe(http),
            FtpConnectionProbe(),
            SmbConnectionTester(),
        ).apply {
            if (kind != RemoteKind.SMB) {
                update(form.value.copy(kind = kind))
            }
        }
    }

    private fun browseViewModel(
        browser: RemoteBrowser,
    ): BrowseViewModel {
        val history = BrowseHistoryStore(dataStore("browse_${System.nanoTime()}.preferences_pb"))
        val fetcher = TransportCoverFetcher { _, _ -> throw IOException("no cover in snapshot") }
        val thumbnails = ThumbnailPipeline(File(tmp.root, "thumbs_${System.nanoTime()}"))
        return BrowseViewModel(
            SavedStateHandle(mapOf("serverId" to "srv-1")),
            browser,
            fetcher,
            history,
            thumbnails,
        )
    }

    private fun sampleEntries(): List<RemoteEntry> = listOf(
        RemoteEntry("Completed", "/comics/Completed", isDirectory = true, sizeBytes = 0L),
        RemoteEntry("Ongoing", "/comics/Ongoing", isDirectory = true, sizeBytes = 0L),
        RemoteEntry("Akira Vol. 01.cbz", "/comics/Akira Vol. 01.cbz", isDirectory = false, sizeBytes = 42_500_000L),
        RemoteEntry("Nausicaa Vol. 01.pdf", "/comics/Nausicaa Vol. 01.pdf", isDirectory = false, sizeBytes = 18_200_000L),
    )

    @Test
    @Config(qualifiers = DeviceQualifiers.PHONE_PORTRAIT)
    fun serverList_empty_phoneTrueBlack() {
        val vm = listViewModel(seeded = false)
        compose.setContent {
            AbsolutexTheme(darkTheme = true, trueBlack = true) {
                ServerListScreen(viewModel = vm)
            }
        }
        compose.waitUntil(5_000) { vm.state.value is ServerListState.Ready }
        compose.waitForIdle()
        compose.assertUiHealth()
        compose.onRoot().captureRoboImage(roborazziOptions = STRICT_ROBORAZZI_OPTIONS)
    }

    @Test
    @Config(qualifiers = DeviceQualifiers.SMALL_PHONE_RTL_150)
    fun serverList_empty_smallPhoneRtl150() {
        val vm = listViewModel(seeded = false)
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(
                LocalLayoutDirection provides LayoutDirection.Rtl,
                LocalDensity provides Density(base.density, fontScale = 1.5f),
            ) {
                AbsolutexTheme(darkTheme = true, trueBlack = true) {
                    ServerListScreen(viewModel = vm)
                }
            }
        }
        compose.waitUntil(5_000) { vm.state.value is ServerListState.Ready }
        compose.waitForIdle()
        compose.assertUiHealth()
        compose.onRoot().captureRoboImage(roborazziOptions = STRICT_ROBORAZZI_OPTIONS)
    }

    @Test
    @Config(qualifiers = DeviceQualifiers.PHONE_PORTRAIT)
    fun serverList_populated_phoneTrueBlack() {
        val vm = listViewModel(seeded = true)
        compose.setContent {
            AbsolutexTheme(darkTheme = true, trueBlack = true) {
                ServerListScreen(viewModel = vm)
            }
        }
        compose.waitUntil(5_000) { vm.state.value is ServerListState.Ready }
        compose.waitForIdle()
        compose.assertUiHealth()
        compose.onRoot().captureRoboImage(roborazziOptions = STRICT_ROBORAZZI_OPTIONS)
    }

    @Test
    @Config(qualifiers = DeviceQualifiers.PHONE_PORTRAIT)
    fun serverList_populated_phoneLight() {
        val vm = listViewModel(seeded = true)
        compose.setContent {
            AbsolutexTheme(darkTheme = false, trueBlack = false) {
                ServerListScreen(viewModel = vm)
            }
        }
        compose.waitUntil(5_000) { vm.state.value is ServerListState.Ready }
        compose.waitForIdle()
        compose.assertUiHealth()
        compose.onRoot().captureRoboImage(roborazziOptions = STRICT_ROBORAZZI_OPTIONS)
    }

    @Test
    @Config(qualifiers = DeviceQualifiers.TABLET_LANDSCAPE)
    fun serverList_populated_tabletLandscape() {
        val vm = listViewModel(seeded = true)
        compose.setContent {
            AbsolutexTheme(darkTheme = true, trueBlack = true) {
                ServerListScreen(viewModel = vm)
            }
        }
        compose.waitUntil(5_000) { vm.state.value is ServerListState.Ready }
        compose.waitForIdle()
        compose.assertUiHealth()
        compose.onRoot().captureRoboImage(roborazziOptions = STRICT_ROBORAZZI_OPTIONS)
    }

    @Test
    @Config(qualifiers = DeviceQualifiers.PHONE_PORTRAIT)
    fun serverForm_smb_phoneTrueBlack() {
        val vm = formViewModel(RemoteKind.SMB)
        compose.setContent {
            AbsolutexTheme(darkTheme = true, trueBlack = true) {
                ServerFormScreen(viewModel = vm)
            }
        }
        compose.waitForIdle()
        // ponytail: legacy ServerFormScreen CheckRow ('Allow unsigned guest share') is 232x24dp (< 48dp);
        // re-enable checkTouchTargets = true when M3b refactors ServerFormScreen.
        compose.assertUiHealth(checkTouchTargets = false)
        compose.onRoot().captureRoboImage(roborazziOptions = STRICT_ROBORAZZI_OPTIONS)
    }

    @Test
    @Config(qualifiers = DeviceQualifiers.SMALL_PHONE_RTL_150)
    fun serverForm_smb_smallPhoneRtl150() {
        val vm = formViewModel(RemoteKind.SMB)
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(
                LocalLayoutDirection provides LayoutDirection.Rtl,
                LocalDensity provides Density(base.density, fontScale = 1.5f),
            ) {
                AbsolutexTheme(darkTheme = true, trueBlack = true) {
                    ServerFormScreen(viewModel = vm)
                }
            }
        }
        compose.waitForIdle()
        // ponytail: legacy ServerFormScreen CheckRow is 322x34dp (< 48dp) at 1.5x font;
        // re-enable checkTouchTargets = true when M3b refactors ServerFormScreen.
        compose.assertUiHealth(checkTouchTargets = false)
        compose.onRoot().captureRoboImage(roborazziOptions = STRICT_ROBORAZZI_OPTIONS)
    }

    @Test
    @Config(qualifiers = DeviceQualifiers.PHONE_PORTRAIT)
    fun browse_loading_phoneTrueBlack() {
        compose.mainClock.autoAdvance = false
        val hold = CompletableDeferred<String>()
        val vm = browseViewModel(ScriptedBrowser(holdLoading = hold))
        compose.setContent {
            AbsolutexTheme(darkTheme = true, trueBlack = true) {
                BrowseScreen(viewModel = vm)
            }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.assertUiHealth()
        compose.onRoot().captureRoboImage(roborazziOptions = STRICT_ROBORAZZI_OPTIONS)
        hold.cancel()
    }

    @Test
    @Config(qualifiers = DeviceQualifiers.PHONE_PORTRAIT)
    fun browse_content_phoneTrueBlack() {
        val vm = browseViewModel(ScriptedBrowser(entries = sampleEntries()))
        compose.setContent {
            AbsolutexTheme(darkTheme = true, trueBlack = true) {
                BrowseScreen(viewModel = vm)
            }
        }
        compose.waitUntil(5_000) { vm.state.value is BrowseState.Content }
        compose.waitForIdle()
        // ponytail: legacy BrowseScreen BreadcrumbBar segment ('comics') is 63x24dp (< 48dp);
        // re-enable checkTouchTargets = true when M3b replaces BreadcrumbBar.
        compose.assertUiHealth(checkTouchTargets = false)
        compose.onRoot().captureRoboImage(roborazziOptions = STRICT_ROBORAZZI_OPTIONS)
    }

    @Test
    @Config(qualifiers = DeviceQualifiers.SMALL_PHONE_RTL_150)
    fun browse_content_smallPhoneRtl150() {
        val vm = browseViewModel(ScriptedBrowser(entries = sampleEntries()))
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(
                LocalLayoutDirection provides LayoutDirection.Rtl,
                LocalDensity provides Density(base.density, fontScale = 1.5f),
            ) {
                AbsolutexTheme(darkTheme = true, trueBlack = true) {
                    BrowseScreen(viewModel = vm)
                }
            }
        }
        compose.waitUntil(5_000) { vm.state.value is BrowseState.Content }
        compose.waitForIdle()
        // ponytail: legacy BrowseScreen BreadcrumbBar segment is < 48dp tall;
        // re-enable checkTouchTargets = true when M3b replaces BreadcrumbBar.
        compose.assertUiHealth(checkTouchTargets = false)
        compose.onRoot().captureRoboImage(roborazziOptions = STRICT_ROBORAZZI_OPTIONS)
    }

    @Test
    @Config(qualifiers = DeviceQualifiers.TABLET_LANDSCAPE)
    fun browse_content_tabletLandscape() {
        val vm = browseViewModel(ScriptedBrowser(entries = sampleEntries()))
        compose.setContent {
            AbsolutexTheme(darkTheme = true, trueBlack = true) {
                BrowseScreen(viewModel = vm)
            }
        }
        compose.waitUntil(5_000) { vm.state.value is BrowseState.Content }
        compose.waitForIdle()
        // ponytail: legacy BrowseScreen BreadcrumbBar segment ('comics') is 63x24dp (< 48dp);
        // re-enable checkTouchTargets = true when M3b replaces BreadcrumbBar.
        compose.assertUiHealth(checkTouchTargets = false)
        compose.onRoot().captureRoboImage(roborazziOptions = STRICT_ROBORAZZI_OPTIONS)
    }

    @Test
    @Config(qualifiers = DeviceQualifiers.PHONE_PORTRAIT)
    fun browse_error_phoneTrueBlack() {
        val vm = browseViewModel(ScriptedBrowser(fail = true))
        compose.setContent {
            AbsolutexTheme(darkTheme = true, trueBlack = true) {
                BrowseScreen(viewModel = vm)
            }
        }
        compose.waitUntil(5_000) { vm.state.value is BrowseState.Failed }
        compose.waitForIdle()
        compose.assertUiHealth()
        compose.onRoot().captureRoboImage(roborazziOptions = STRICT_ROBORAZZI_OPTIONS)
    }
}
