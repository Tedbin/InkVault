package com.inkvault.remote.smb

import com.inkvault.remote.core.CredentialExpiredException
import com.inkvault.remote.core.RetryPolicy
import com.inkvault.remote.core.TransportInvalidator
import com.inkvault.remote.core.TransportPermanentException
import com.inkvault.remote.core.withBoundedRetryBlocking
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Identity key for pooling SMB connections and open file handles.
 */
data class SmbPoolKey(
    val serverId: String,
    val share: String,
    val host: String,
    val port: Int,
    val username: String,
    val isGuest: Boolean,
    val securityMode: SmbSecurityMode,
)

/**
 * Shared SMB session and file-handle pool.
 *
 * Leases returned by [acquire] multiplex over shared [SmbConnection] instances keyed by
 * [SmbPoolKey]. Closing a lease only releases that lease; the underlying connection remains
 * alive for subsequent directory listings, cover fetches, and reads until invalidated via
 * [invalidateServer], evicted by idle timeout after [onAppBackground], or pool [close].
 *
 * Preserves all [SmbjTransport] security invariants:
 * - Auth-failure latching ([SmbjTransport.AUTH_LATCH_MESSAGE]) to prevent NAS IP bans/lockouts.
 * - Mid-read `baselineSize` fail-closed re-verification across reconnects.
 * - Immediate `CharArray` zeroing after connect; Guest mode skips credential lookup.
 */
class SmbSessionPool(
    private val connectorFactory: (SmbLocation) -> SmbConnector = { SmbjConnector(it) },
    private val retryPolicy: RetryPolicy = RetryPolicy(maxAttempts = RECONNECT_ATTEMPTS),
    val maxSessionsPerHost: Int = MAX_SESSIONS_PER_HOST,
    val maxOpenHandlesPerShare: Int = MAX_OPEN_HANDLES_PER_SHARE,
    private val keepAliveIntervalMs: Long = ECHO_KEEPALIVE_SECS * 1_000L,
    private val backgroundIdleTimeoutMs: Long = BACKGROUND_IDLE_RELEASE_SECS * 1_000L,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val scheduler: ScheduledExecutorService = defaultScheduler(),
) : AutoCloseable {

    private val poolGuard = Any()
    private val entries = HashMap<SmbPoolKey, PoolEntry>()
    private var isForeground = true
    private var keepAliveTask: ScheduledFuture<*>? = null
    private var backgroundReleaseTask: ScheduledFuture<*>? = null
    private var poolClosed = false

    /**
     * Returns a leased [SmbTransport] backed by the shared [PoolEntry] for [location].
     * Calling [SmbTransport.close] on the returned lease never closes the shared connection.
     */
    fun acquire(
        location: SmbLocation,
        credentials: SmbCredentialStore,
        credentialAlias: String,
        serverId: String = credentialAlias,
    ): SmbTransport {
        val key = SmbPoolKey(
            serverId = serverId,
            share = location.share,
            host = location.host,
            port = location.port,
            username = if (location.isGuest) "" else location.username,
            isGuest = location.isGuest,
            securityMode = location.securityMode,
        )
        val entry = synchronized(poolGuard) {
            if (poolClosed) throw IOException("smb session pool closed")
            entries.getOrPut(key) {
                PoolEntry(
                    key = key,
                    connector = connectorFactory(location),
                    credentials = credentials,
                    credentialAlias = credentialAlias,
                    retryPolicy = retryPolicy,
                    maxOpenHandlesPerShare = maxOpenHandlesPerShare,
                    clockMs = clockMs,
                )
            }
        }
        entry.retainLease()
        return LeasedSmbTransport(entry)
    }

    /**
     * True when the pool already holds a live entry for [serverId], letting cover batches skip
     * redundant per-file Keystore credential presence decryptions.
     */
    fun hasActiveSession(serverId: String): Boolean = synchronized(poolGuard) {
        !poolClosed && entries.keys.any { it.serverId == serverId }
    }

    /**
     * Rebuilds pooled connections on next access so newly tuned SMB buffer sizes take effect
     * immediately without requiring an app restart.
     */
    fun invalidateAll() {
        val snapshot = synchronized(poolGuard) {
            val all = entries.values.toList()
            entries.clear()
            all
        }
        for (entry in snapshot) {
            entry.invalidateAndClose()
        }
    }

    /**
     * Drops and closes all pooled connections and handles for [serverId], and clears any
     * latched authentication failure so updated credentials can reconnect cleanly.
     */
    fun invalidateServer(serverId: String) {
        val removed = synchronized(poolGuard) {
            val matches = ArrayList<PoolEntry>()
            val it = entries.entries.iterator()
            while (it.hasNext()) {
                val (k, v) = it.next()
                if (k.serverId == serverId) {
                    matches.add(v)
                    it.remove()
                }
            }
            matches
        }
        for (entry in removed) {
            entry.invalidateAndClose()
        }
    }

    /**
     * Marks the app as foreground, cancels any pending background idle release, and enables
     * periodic keepalive every [ECHO_KEEPALIVE_SECS] seconds.
     */
    fun onAppForeground() {
        synchronized(poolGuard) {
            if (poolClosed) return
            isForeground = true
            backgroundReleaseTask?.cancel(false)
            backgroundReleaseTask = null
            if (keepAliveTask == null && keepAliveIntervalMs > 0L) {
                keepAliveTask = scheduler.scheduleAtFixedRate(
                    { runKeepAlive() },
                    keepAliveIntervalMs,
                    keepAliveIntervalMs,
                    TimeUnit.MILLISECONDS,
                )
            }
        }
    }

    /**
     * Marks the app as background, stops foreground keepalive, and schedules idle connection
     * release after [BACKGROUND_IDLE_RELEASE_SECS] seconds so HDD NAS devices can spin down.
     */
    fun onAppBackground() {
        synchronized(poolGuard) {
            if (poolClosed) return
            isForeground = false
            keepAliveTask?.cancel(false)
            keepAliveTask = null
            backgroundReleaseTask?.cancel(false)
            backgroundReleaseTask = scheduler.schedule(
                { releaseIdleConnections() },
                backgroundIdleTimeoutMs,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    /**
     * Releases any pooled connection that has been idle for at least [backgroundIdleTimeoutMs]
     * while the app is in the background with no active leases.
     */
    internal fun releaseIdleConnections(nowMs: Long = clockMs()) {
        val candidates = synchronized(poolGuard) {
            if (isForeground) return
            entries.values.toList()
        }
        for (entry in candidates) {
            entry.releaseIfIdle(nowMs, backgroundIdleTimeoutMs)
        }
    }

    /** Returns the number of currently active [PoolEntry] slots (for diagnostics and tests). */
    internal fun activeEntryCount(): Int = synchronized(poolGuard) { entries.size }

    private fun runKeepAlive() {
        val snapshot = synchronized(poolGuard) {
            if (poolClosed || !isForeground) return
            entries.values.toList()
        }
        for (entry in snapshot) {
            entry.touchIfConnected()
        }
    }

    override fun close() {
        val toClose = synchronized(poolGuard) {
            poolClosed = true
            keepAliveTask?.cancel(false)
            keepAliveTask = null
            backgroundReleaseTask?.cancel(false)
            backgroundReleaseTask = null
            entries.values.toList().also { entries.clear() }
        }
        for (entry in toClose) {
            entry.invalidateAndClose()
        }
        scheduler.shutdownNow()
    }

    companion object {
        const val MAX_SESSIONS_PER_HOST = 2
        const val MAX_OPEN_HANDLES_PER_SHARE = 16
        const val ECHO_KEEPALIVE_SECS = 45L
        const val BACKGROUND_IDLE_RELEASE_SECS = 60L

        private const val RECONNECT_ATTEMPTS = 2

        val shared: SmbSessionPool by lazy { SmbSessionPool() }

        private fun defaultScheduler(): ScheduledExecutorService =
            Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "smb-session-pool").apply { isDaemon = true }
            }
    }
}

private class LeasedSmbTransport(
    private val entry: PoolEntry,
) : SmbTransport, TransportInvalidator {

    private val released = AtomicBoolean(false)

    private fun ensureOpen() {
        if (released.get()) throw IOException("transport closed")
    }

    override fun sizeBytes(remotePath: String): Long {
        ensureOpen()
        return entry.sizeBytes(remotePath)
    }

    override fun readAt(remotePath: String, offset: Long, length: Int): ByteArray {
        ensureOpen()
        return entry.readAt(remotePath, offset, length)
    }

    override fun listDir(remotePath: String): List<SmbEntry> {
        ensureOpen()
        return entry.listDir(remotePath)
    }

    override fun invalidate() {
        entry.invalidate()
    }

    override fun close() {
        if (released.compareAndSet(false, true)) {
            entry.releaseLease()
        }
    }
}

private class PoolEntry(
    private val key: SmbPoolKey,
    private val connector: SmbConnector,
    private val credentials: SmbCredentialStore,
    private val credentialAlias: String,
    private val retryPolicy: RetryPolicy,
    private val maxOpenHandlesPerShare: Int,
    private val clockMs: () -> Long,
) {
    private data class CachedHandle(
        val connection: SmbConnection,
        val handle: RemoteFileHandle,
        val sizeBytes: Long,
    )

    private val guard = Any()
    private var connection: SmbConnection? = null
    // Access-ordered LinkedHashMap for LRU handle eviction capped at maxOpenHandlesPerShare.
    private val openHandles = LinkedHashMap<String, CachedHandle>(maxOpenHandlesPerShare, 0.75f, true)
    private var authFailure: IOException? = null
    private var staleCredentials = false
    private var establishTask: EstablishTask? = null
    private var activeLeases = 0
    private var lastUsedMs = clockMs()
    private var permanentlyClosed = false

    fun retainLease() {
        synchronized(guard) {
            activeLeases++
            lastUsedMs = clockMs()
        }
    }

    fun releaseLease() {
        synchronized(guard) {
            if (activeLeases > 0) activeLeases--
            lastUsedMs = clockMs()
        }
    }

    fun touchIfConnected() {
        synchronized(guard) {
            if (connection != null) {
                lastUsedMs = clockMs()
            }
        }
    }

    fun releaseIfIdle(nowMs: Long, idleTimeoutMs: Long) {
        val handlesToClose: List<RemoteFileHandle>
        val stale: SmbConnection?
        synchronized(guard) {
            if (activeLeases > 0 || connection == null) return
            if (nowMs - lastUsedMs < idleTimeoutMs) return
            handlesToClose = openHandles.values.map { it.handle }
            openHandles.clear()
            stale = connection
            connection = null
        }
        closeQuietly(handlesToClose, stale)
    }

    private fun connectedShare(): SmbConnection {
        while (true) {
            var mine = false
            val task = synchronized(guard) {
                if (permanentlyClosed) throw IOException("smb session pool entry invalidated")
                authFailure?.let { throw IOException(SmbjTransport.AUTH_LATCH_MESSAGE, it) }
                connection?.let {
                    lastUsedMs = clockMs()
                    return it
                }
                val inFlight = establishTask
                if (inFlight != null) {
                    inFlight
                } else {
                    mine = true
                    EstablishTask().also { establishTask = it }
                }
            }
            if (mine) {
                finishEstablish(task)
            } else {
                task.awaitEstablished()
            }
        }
    }

    private fun finishEstablish(task: EstablishTask) {
        var password: CharArray? = null
        try {
            password = if (key.isGuest) {
                CharArray(0)
            } else {
                storedPassword(credentials, credentialAlias)
            }
            installEstablished(connectIsolated(connector, password))
            synchronized(guard) {
                staleCredentials = false
                lastUsedMs = clockMs()
            }
        } catch (e: IOException) {
            val typed = mapConnectFailure(e, key.host, credentialAlias) {
                synchronized(guard) { staleCredentials }
            }
            if (isLatchableConnectFailure(typed)) {
                synchronized(guard) {
                    if (authFailure == null) {
                        authFailure = typed
                    }
                }
            }
            throw typed
        } finally {
            password?.fill(Char.MIN_VALUE)
            synchronized(guard) {
                if (establishTask === task) establishTask = null
            }
            task.complete()
        }
    }

    private fun installEstablished(established: SmbConnection): SmbConnection {
        var spare: SmbConnection? = null
        var failure: IOException? = null
        var winner: SmbConnection? = null
        synchronized(guard) {
            val latched = authFailure
            val current = connection
            when {
                permanentlyClosed -> {
                    spare = established
                    failure = IOException("smb session pool entry invalidated")
                }
                latched != null -> {
                    spare = established
                    failure = IOException(SmbjTransport.AUTH_LATCH_MESSAGE, latched)
                }
                current != null -> {
                    spare = established
                    winner = current
                }
                else -> connection = established
            }
        }
        spare?.let { runCatching { it.close() } }
        failure?.let { throw it }
        return winner ?: established
    }

    private fun acquireHandle(share: SmbConnection, remotePath: String): CachedHandle {
        synchronized(guard) {
            val existing = openHandles[remotePath]
            if (existing != null && existing.connection === share) {
                lastUsedMs = clockMs()
                return existing
            }
        }
        val (handle, size) = smbOpenHandle(share, remotePath, credentialAlias) {
            synchronized(guard) { staleCredentials = true }
        }
        val fresh = CachedHandle(share, handle, size)
        var spare: RemoteFileHandle? = null
        val evicted = ArrayList<RemoteFileHandle>()
        var winner: CachedHandle = fresh
        var failure: IOException? = null
        synchronized(guard) {
            when {
                permanentlyClosed -> {
                    spare = handle
                    failure = IOException("smb session pool entry invalidated")
                }
                connection !== share -> {
                    spare = handle
                    failure = IOException("smb session replaced during open")
                }
                else -> {
                    val existing = openHandles[remotePath]
                    if (existing != null && existing.connection === share) {
                        spare = handle
                        winner = existing
                    } else {
                        openHandles[remotePath] = fresh
                        while (openHandles.size > maxOpenHandlesPerShare) {
                            val oldest = openHandles.entries.iterator()
                            if (oldest.hasNext()) {
                                evicted.add(oldest.next().value.handle)
                                oldest.remove()
                            } else {
                                break
                            }
                        }
                    }
                    lastUsedMs = clockMs()
                }
            }
        }
        spare?.let { runCatching { it.close() } }
        for (h in evicted) {
            runCatching { h.close() }
        }
        failure?.let { throw it }
        return winner
    }

    private fun dropForReconnect(failed: SmbConnection) {
        val handlesToClose = ArrayList<RemoteFileHandle>()
        val stale = synchronized(guard) {
            val it = openHandles.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                if (entry.value.connection === failed) {
                    handlesToClose.add(entry.value.handle)
                    it.remove()
                }
            }
            if (connection === failed) {
                connection.also { connection = null }
            } else {
                null
            }
        }
        closeQuietly(handlesToClose, stale)
    }

    fun sizeBytes(remotePath: String): Long = reconnecting { share ->
        acquireHandle(share, remotePath).sizeBytes
    }

    fun readAt(remotePath: String, offset: Long, length: Int): ByteArray {
        require(offset >= 0) { "negative offset: $offset" }
        require(length >= 0) { "negative length: $length" }
        if (length == 0) return ByteArray(0)
        var baselineSize: Long? = null
        return reconnecting { share ->
            val cached = acquireHandle(share, remotePath)
            val baseline = baselineSize
            if (baseline == null) {
                baselineSize = cached.sizeBytes
            } else if (cached.sizeBytes != baseline) {
                throw TransportPermanentException("smb file changed during read: $remotePath")
            }
            smbReadFromHandle(cached.handle, remotePath, offset, length, credentialAlias) {
                synchronized(guard) { staleCredentials = true }
            }
        }
    }

    fun listDir(remotePath: String): List<SmbEntry> = reconnecting { share ->
        listShareEntries(share, remotePath, credentialAlias) {
            synchronized(guard) { staleCredentials = true }
        }
    }

    private inline fun <T> reconnecting(
        crossinline op: (SmbConnection) -> T,
    ): T {
        var share = connectedShare()
        try {
            return withBoundedRetryBlocking(retryPolicy, onRetry = { _, _ ->
                dropForReconnect(share)
                share = connectedShare()
            }) { op(share) }
        } catch (e: IOException) {
            if (e is CredentialExpiredException) dropForReconnect(share)
            throw e
        }
    }

    fun invalidate() {
        val handlesToClose: List<RemoteFileHandle>
        val stale = synchronized(guard) {
            handlesToClose = openHandles.values.map { it.handle }
            openHandles.clear()
            connection.also { connection = null }
        }
        closeQuietly(handlesToClose, stale)
    }

    fun invalidateAndClose() {
        val handlesToClose: List<RemoteFileHandle>
        val stale = synchronized(guard) {
            permanentlyClosed = true
            handlesToClose = openHandles.values.map { it.handle }
            openHandles.clear()
            authFailure = null
            staleCredentials = false
            connection.also { connection = null }
        }
        closeQuietly(handlesToClose, stale)
    }

    private fun closeQuietly(handles: List<RemoteFileHandle>, conn: SmbConnection?) {
        for (h in handles) {
            runCatching { h.close() }
        }
        if (conn != null) {
            runCatching { conn.close() }
        }
    }

    private class EstablishTask {
        private val done = CountDownLatch(1)

        fun complete() = done.countDown()

        fun awaitEstablished() {
            try {
                done.await()
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("interrupted while connecting", e)
            }
        }
    }
}
