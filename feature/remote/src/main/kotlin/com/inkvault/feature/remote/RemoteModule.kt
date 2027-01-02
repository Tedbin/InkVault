package com.inkvault.feature.remote

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import com.inkvault.core.data.RemoteUnreadSyncEngine
import com.inkvault.core.decode.DecodeDispatchers
import com.inkvault.core.thumbnails.ThumbnailPipeline
import com.inkvault.remote.core.RemoteBookOpener
import com.inkvault.remote.core.RemoteOpenResult
import com.inkvault.remote.core.RemotePdfCoverRenderer
import com.inkvault.remote.core.TransportBookOpener
import com.inkvault.remote.core.TransportCoverFetcher
import com.inkvault.remote.smb.SmbSessionPool
import dagger.Binds
import dagger.BindsOptionalOf
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.io.File
import java.util.Optional
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Remote reading graph. [RemoteBookOpener] resolves `inkvault-remote://` Uris through
 * [RemoteBackendResolver] (SMB/FTP transports, Keystore secrets) into the shared
 * streaming stack. Singleton-scoped and inert: merely depending on `:feature:remote`
 * opens no connections; the first open dials.
 */
@Module
@InstallIn(SingletonComponent::class)
object RemoteModule {

    /**
     * Folder listing behind the [RemoteBrowser] seam: the browse ViewModel lists through
     * the interface, the resolver owns the backends.
     */
    @Provides
    @Singleton
    fun remoteBrowser(resolver: RemoteListingResolver): RemoteBrowser = resolver

    /**
     * Grid covers through the shared fetcher, wired to the same backend function as
     * opens — one seam for both flows, so covers never need a hand-built Uri.
     */
    @Provides
    @Singleton
    fun coverFetcher(
        resolver: RemoteBackendResolver,
        pdfCoverRenderer: Optional<RemotePdfCoverRenderer>,
    ): TransportCoverFetcher =
        TransportCoverFetcher(resolver::transportFor, pdfCoverRenderer.orElse(null))

    /** Last-folder-per-server store for the browser's cross-launch memory. */
    @Provides
    @Singleton
    fun browseHistoryFile(@ApplicationContext context: Context): DataStore<Preferences> =
        context.browseHistoryFile

    /**
     * Dedicated L1/L2 WebP thumbnail pipeline for remote browsing. Uses its own cache directory
     * so its disk journal never contends with the reader's `ThumbPipelineHolder` ("thumbs").
     */
    @Provides
    @Singleton
    fun smbSessionPool(): SmbSessionPool = SmbSessionPool()

    @Provides
    @Singleton
    fun remoteThumbnailPipeline(@ApplicationContext context: Context): ThumbnailPipeline =
        ThumbnailPipeline(File(context.cacheDir, "remote_thumbs"))

    @Provides
    @Singleton
    fun browseSnapshotCache(@ApplicationContext context: Context): BrowseSnapshotCache =
        BrowseSnapshotCache(File(context.cacheDir, "browse_dir_snapshots.json"))

    /**
     * Network-change monitor: one callback for the app, watched per book (see
     * [RemoteBackendResolver]). Inert until `:feature:remote`'s own manifest permission
     * resolves — books still open without it.
     */
    @Provides
    @Singleton
    fun networkMonitor(@ApplicationContext context: Context): RemoteNetworkMonitor =
        RemoteNetworkMonitor(context)

    @Provides
    @Singleton
    fun bookOpener(resolver: RemoteBackendResolver): RemoteBookOpener {
        val transport = TransportBookOpener(resolver::transportFor)
        // TransportBookOpener lives in :remote:core (plain JVM, no Android/Hilt — see its own
        // KDoc), so it cannot see DecodeDispatchers itself. This is the seam where Hilt exists:
        // SMBJ and Commons Net are blocking by design (SmbjTransport's KDoc), so the real opener
        // must get off Main here, same pool local archive extraction already blocks on.
        //
        // RemoteBookOpener.open is a real suspend fun and the reader calls it plainly — no
        // NonCancellable dance the way it needs one for the blocking local BookOpener — but the
        // dispatcher switch above is itself a withContext, and withContext has the same hazard
        // NonCancellable exists for elsewhere in this codebase: if the reader's job is cancelled
        // while [transport.open] is already running, the switch can finish opening the book and
        // then still resume the caller with a CancellationException instead of the result,
        // discarding the just-opened [RemoteOpenResult] — and the transport it owns — before
        // anyone ever sees it to close it. `opened` is captured from inside the block, so it
        // survives that discard: the catch below is what closes it. This is the opener's own
        // job, per its KDoc ("the reader calls it ... same as every other open path") — the
        // reader only has to trust the suspend contract, not defeat cancellation for it.
        return object : RemoteBookOpener {
            override suspend fun open(uri: String): RemoteOpenResult {
                var opened: RemoteOpenResult? = null
                return try {
                    withContext(DecodeDispatchers.extract) { transport.open(uri).also { opened = it } }
                } catch (e: CancellationException) {
                    // NonCancellable + the extract pool, not inline: this catch runs after
                    // withContext has resumed the caller on ITS dispatcher, which is Main, and
                    // closing a transport is a session teardown round trip (SMB logoff, FTP QUIT
                    // bounded only by a 30 s socket timeout). Closing here directly would block a
                    // frame — or the whole UI, against a NAS that has gone away.
                    val handle: java.io.Closeable? = when (val result = opened) {
                        is RemoteOpenResult.Ready -> result.source
                        is RemoteOpenResult.ReadyPdf -> result
                        is RemoteOpenResult.ReadyTextEpub -> result
                        else -> null
                    }
                    handle?.let { toClose ->
                        withContext(NonCancellable + DecodeDispatchers.extract) {
                            runCatching { toClose.close() }
                        }
                    }
                    throw e
                }
            }
        }
    }
}

@Module
@InstallIn(SingletonComponent::class)
interface RemotePdfCoverOptionalModule {
    @BindsOptionalOf
    fun remotePdfCoverRenderer(): RemotePdfCoverRenderer

    @Binds
    @Singleton
    fun remoteUnreadSyncEngine(impl: DefaultRemoteUnreadSyncEngine): RemoteUnreadSyncEngine
}
