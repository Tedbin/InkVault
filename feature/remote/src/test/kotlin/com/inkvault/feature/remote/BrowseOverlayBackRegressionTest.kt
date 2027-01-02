package com.inkvault.feature.remote

import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.SavedStateHandle
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.inkvault.core.thumbnails.ThumbnailPipeline
import com.inkvault.core.ui.InkVaultTheme
import com.inkvault.remote.core.RangeTransport
import com.inkvault.remote.core.TransportCoverFetcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Regression test for reader-over-SMB back dispatch:
 * When `BrowseScreen` lives inside a `NavHost` whose graph reads `paused` via a `() -> Boolean`
 * lambda (rather than capturing a stale `Boolean` at graph-creation time), opening an overlay
 * sheet (e.g. Reader) must disable `BrowseScreen`'s `BackHandler` immediately so the very first
 * back press closes the overlay without calling `goUp()` on the underlying SMB folder.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BrowseOverlayBackRegressionTest {

    @get:Rule val temp = TemporaryFolder()
    @get:Rule val compose = createComposeRule()

    @Test fun `back closes overlay on first press and preserves nested SMB subfolder`() {
        val vm = createNestedBrowseViewModelAt("/Manga", "/Manga/Vol01")
        assertTrue((vm.state.value as BrowseState.Content).canGoUp())

        var overlayOpen by mutableStateOf(false)
        lateinit var nav: NavHostController
        var dispatcher: androidx.activity.OnBackPressedDispatcher? = null

        compose.setContent {
            InkVaultTheme(darkTheme = true, dynamicColor = false, trueBlack = true) {
                dispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
                nav = rememberNavController()
                val pausedProvider: () -> Boolean = { overlayOpen }
                Box {
                    NavHost(navController = nav, startDestination = "home") {
                        composable("home") {}
                        composable("browse") {
                            BrowseScreen(
                                viewModel = vm,
                                paused = pausedProvider(),
                                onBack = { nav.popBackStack() },
                            )
                        }
                    }
                    // Registered at startup (before navigating to "browse"), mirroring OverlaySheet.
                    PredictiveBackHandler(enabled = overlayOpen) { gesture ->
                        gesture.collect { }
                        overlayOpen = false
                    }
                }
            }
        }

        // Navigate into BrowseScreen after the overlay host is already mounted (LIFO edge case).
        compose.runOnUiThread { nav.navigate("browse") }
        compose.waitForIdle()

        // Open reader overlay over the nested SMB subfolder.
        compose.runOnUiThread { overlayOpen = true }
        compose.waitForIdle()

        // First back press must close the overlay, NOT walk the underlying SMB folder up.
        compose.runOnUiThread { dispatcher!!.onBackPressed() }
        compose.waitForIdle()

        assertFalse("First back press should close the reader overlay", overlayOpen)
        assertEquals(
            "Underlying SMB folder must stay at /Manga/Vol01 after closing overlay",
            "/Manga/Vol01",
            (vm.state.value as BrowseState.Content).path,
        )

        // Second back press (now that overlay is gone) should navigate up one SMB directory.
        compose.runOnUiThread { dispatcher!!.onBackPressed() }
        compose.waitForIdle()

        assertEquals(
            "Back press after overlay closes should resume SMB goUp()",
            "/Manga",
            (vm.state.value as BrowseState.Content).path,
        )
    }

    @Test fun `close button in nested SMB subfolder exits browser directly in one tap`() {
        val vm = createNestedBrowseViewModelAt("/Manga", "/Manga/Vol01")
        var exitedBrowser = false

        compose.setContent {
            InkVaultTheme(darkTheme = true, dynamicColor = false, trueBlack = true) {
                BrowseScreen(
                    viewModel = vm,
                    onBack = { exitedBrowser = true },
                )
            }
        }
        compose.waitForIdle()

        compose.onNodeWithContentDescription("More options").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Close browser").performScrollTo().performClick()
        compose.waitForIdle()

        assertTrue("Tapping close button in nested folder should exit SMB browser directly", exitedBrowser)
    }

    private fun createNestedBrowseViewModelAt(vararg dirs: String): BrowseViewModel {
        val browser = object : RemoteBrowser {
            override suspend fun rootPath(serverId: String): String = "/"
            override suspend fun listDir(serverId: String, path: String): List<RemoteEntry> = when (path) {
                "/" -> listOf(RemoteEntry("Manga", "/Manga", isDirectory = true, sizeBytes = 0L))
                "/Manga" -> listOf(RemoteEntry("Vol01", "/Manga/Vol01", isDirectory = true, sizeBytes = 0L))
                "/Manga/Vol01" -> listOf(
                    RemoteEntry("Ch01.cbz", "/Manga/Vol01/Ch01.cbz", isDirectory = false, sizeBytes = 1024L),
                )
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
                produceFile = { File(temp.root, "browse_overlay_back.preferences_pb") },
            ),
        )
        return BrowseViewModel(
            savedStateHandle = SavedStateHandle(mapOf("serverId" to "nas1")),
            browser = browser,
            covers = covers,
            history = history,
            thumbnails = ThumbnailPipeline(temp.newFolder("thumbs")),
        ).also { vm ->
            awaitPath(vm, "/")
            for (dir in dirs) {
                vm.openDir(dir)
                awaitPath(vm, dir)
            }
        }
    }

    private fun awaitPath(vm: BrowseViewModel, expectedPath: String) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10L)
        while ((vm.state.value as? BrowseState.Content)?.path != expectedPath) {
            ShadowLooper.idleMainLooper()
            if ((vm.state.value as? BrowseState.Content)?.path != expectedPath) {
                check(System.nanoTime() < deadline) { "Timed out waiting for $expectedPath; last=${vm.state.value}" }
                Thread.sleep(10L)
            }
        }
    }
}
