package com.inkvault

import android.app.Activity
import android.app.Application
import android.os.Bundle
import com.inkvault.core.data.TotalRamBytes
import com.inkvault.core.data.runCatchingCancellable
import com.inkvault.core.data.settings.AppPrefsSource
import com.inkvault.feature.reader.configureRemotePdfCache
import com.inkvault.feature.remote.BrowseSnapshotCache
import com.inkvault.model.RemotePerfRuntime
import com.inkvault.model.recommendedRemotePerfConfig
import com.inkvault.remote.smb.SmbSessionPool
import com.inkvault.remote.sync.SyncController
import com.inkvault.remote.sync.migrateLegacySyncServers
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Application shell: fires the sync controller's app-start pull and the app-backgrounded
 * push, per the TODO(library) contract on [SyncController].
 *
 * Background detection is a manual visible-activity count, not lifecycle-process: that
 * artifact is deliberately not a dependency. The count reaches zero only when no activity
 * is visible — navigating library to reader stops one activity but starts another, so a
 * plain onActivityStopped would push on every navigation. Rotation is not a background
 * transition either: the stopping instance reports isChangingConfigurations, so only the
 * event is suppressed while the count still decrements (the recreating instance's start
 * rebalances it) — otherwise the count drifts +1 per rotation and background sync dies.
 *
 * Legacy sync-server migration runs here too (one-shot, idempotent): old sync records
 * become unified servers on first launch after update. The migration fails closed on an
 * unparseable legacy document, so its exception is caught and logged at the call site —
 * a torn document must never take down launch — and the start pull still runs.
 */
@HiltAndroidApp
class InkVaultApp : Application() {

    @Inject lateinit var sync: SyncController
    @Inject lateinit var appPrefsSource: AppPrefsSource
    @Inject lateinit var smbSessionPool: SmbSessionPool
    @Inject lateinit var browseSnapshotCache: BrowseSnapshotCache
    @Inject @JvmField @TotalRamBytes var totalRamBytes: Long = 0L

    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e ->
            android.util.Log.e("InkVaultApp", "unhandled sync coroutine", e)
        },
    )
    private var visibleActivities = 0

    override fun onCreate() {
        super.onCreate()
        // Seed hardware-recommended defaults synchronously so early SMB/PDF calls never use stale fallbacks.
        val initialPerf = recommendedRemotePerfConfig(totalRamBytes)
        RemotePerfRuntime.update(initialPerf)
        scope.launch(Dispatchers.IO) { browseSnapshotCache.warmUp() }
        scope.launch {
            var lastSmbBufferKb: Int? = null
            appPrefsSource.appPrefs
                .map { it.resolvedRemotePerf(totalRamBytes) }
                .distinctUntilChanged()
                .collect { perf ->
                    RemotePerfRuntime.update(perf)
                    configureRemotePdfCache(perf.pdfRemoteCacheBytes, perf.pdfPrefetchChunkBytes)
                    val previousBufferKb = lastSmbBufferKb
                    lastSmbBufferKb = perf.smbReadBufferKb
                    if (previousBufferKb != null && previousBufferKb != perf.smbReadBufferKb) {
                        withContext(Dispatchers.IO) { smbSessionPool.invalidateAll() }
                    }
                }
        }
        scope.launch {
            // runCatchingCancellable, not runCatching: the migration fails closed with an
            // IOException on a torn legacy document (kept for retry), which must not stop
            // onAppStart(); a cancellation must still propagate. Errors are still captured
            // and logged here — whether OOM should escape is docs/decode-oom-policy.md's call.
            runCatchingCancellable { migrateLegacySyncServers(this@InkVaultApp) }
                .onFailure { android.util.Log.e("InkVaultApp", "legacy sync migration failed", it) }
            sync.onAppStart()
        }
        registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                visibleActivities++
            }

            override fun onActivityStopped(activity: Activity) {
                // Always decrement: a config change still starts a replacement instance,
                // so skipping the decrement drifts +1 per rotation and background sync
                // dies for the rest of the process. Only the event is suppressed — a
                // rotation is not a background transition.
                visibleActivities--
                if (visibleActivities == 0 && !activity.isChangingConfigurations) {
                    scope.launch { sync.onAppBackgrounded() }
                }
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }
}
