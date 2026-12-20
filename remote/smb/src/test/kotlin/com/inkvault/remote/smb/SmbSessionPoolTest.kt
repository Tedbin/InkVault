package com.inkvault.remote.smb

import com.inkvault.remote.core.TransportAuthException
import com.inkvault.remote.core.TransportPermanentException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.SocketException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class SmbSessionPoolTest {

    private val defaultLocation = SmbLocation(
        host = "nas.local",
        share = "comics",
        path = "books/b0.cbz",
        port = 445,
        username = "reader",
    )

    private fun creds(alias: String = "srv-1", pass: String = "secret"): InMemoryCredentialStore =
        InMemoryCredentialStore().apply { store(alias, pass.toCharArray()) }

    private class TrackingHandle(
        val path: String,
        private val bytes: ByteArray = ByteArray(16) { it.toByte() },
        private val readHook: (() -> Unit)? = null,
    ) : RemoteFileHandle {
        val closes = AtomicInteger(0)
        override val length: Long get() = bytes.size.toLong()

        override fun read(buffer: ByteArray, fileOffset: Long, bufferOffset: Int, length: Int): Int {
            readHook?.invoke()
            if (fileOffset >= bytes.size) return -1
            val take = minOf(length, bytes.size - fileOffset.toInt())
            bytes.copyInto(buffer, bufferOffset, fileOffset.toInt(), fileOffset.toInt() + take)
            return take
        }

        override fun close() {
            closes.incrementAndGet()
        }
    }

    private class TrackingConnection(
        private val handleFactory: (String) -> TrackingHandle = { TrackingHandle(it) },
    ) : SmbConnection {
        val opens = AtomicInteger(0)
        val lists = AtomicInteger(0)
        val closes = AtomicInteger(0)
        val openedHandles = mutableListOf<TrackingHandle>()

        override fun openFile(remotePath: String): RemoteFileHandle {
            opens.incrementAndGet()
            return handleFactory(remotePath).also { synchronized(openedHandles) { openedHandles.add(it) } }
        }

        override fun listDir(remotePath: String): List<SmbEntry> {
            lists.incrementAndGet()
            return listOf(SmbEntry("book.cbz", isDirectory = false, sizeBytes = 16L, lastModifiedMs = 1_700_000_000_000L))
        }

        override fun close() {
            closes.incrementAndGet()
        }
    }

    @Test fun `200 reads and listings reuse at most MAX_SESSIONS_PER_HOST connections`() {
        val connects = AtomicInteger(0)
        val conn = TrackingConnection()
        val pool = SmbSessionPool(
            connectorFactory = {
                object : SmbConnector {
                    override fun connect(password: CharArray): SmbConnection {
                        connects.incrementAndGet()
                        return conn
                    }
                }
            },
        )
        try {
            val store = creds()
            repeat(200) { i ->
                pool.acquire(defaultLocation, store, "srv-1").use { lease ->
                    if (i % 2 == 0) {
                        val bytes = lease.readAt("books/b0.cbz", 0, 16)
                        assertEquals(16, bytes.size)
                    } else {
                        val entries = lease.listDir("books")
                        assertEquals(1, entries.size)
                    }
                }
            }
            assertTrue(
                "expected connects <= ${SmbSessionPool.MAX_SESSIONS_PER_HOST}, got ${connects.get()}",
                connects.get() <= SmbSessionPool.MAX_SESSIONS_PER_HOST,
            )
            assertEquals(1, connects.get())
            assertEquals("closing leases must not close shared connection", 0, conn.closes.get())
            assertEquals("persistent file handle should be opened once", 1, conn.opens.get())
        } finally {
            pool.close()
        }
        assertEquals(1, conn.closes.get())
    }

    @Test fun `handle cache evicts least recently used beyond MAX_OPEN_HANDLES_PER_SHARE`() {
        val conn = TrackingConnection()
        val pool = SmbSessionPool(
            connectorFactory = {
                object : SmbConnector {
                    override fun connect(password: CharArray): SmbConnection = conn
                }
            },
        )
        try {
            val store = creds()
            pool.acquire(defaultLocation, store, "srv-1").use { lease ->
                // Open handles 0..15 (exact cap of 16).
                repeat(SmbSessionPool.MAX_OPEN_HANDLES_PER_SHARE) { i ->
                    lease.sizeBytes("books/f$i.cbz")
                }
                // Touch handle 0 so handle 1 becomes the LRU victim.
                lease.sizeBytes("books/f0.cbz")
                // Open 4 more files -> should evict 4 LRU handles (f1, f2, f3, f4).
                repeat(4) { i ->
                    lease.sizeBytes("books/extra$i.cbz")
                }
            }
            val closedPaths = conn.openedHandles.filter { it.closes.get() > 0 }.map { it.path }.toSet()
            assertEquals(4, closedPaths.size)
            assertFalse("recently touched f0 must stay open", "books/f0.cbz" in closedPaths)
            assertEquals(
                setOf("books/f1.cbz", "books/f2.cbz", "books/f3.cbz", "books/f4.cbz"),
                closedPaths,
            )
        } finally {
            pool.close()
        }
    }

    @Test fun `auth failure latches across leases until invalidateServer`() {
        val connects = AtomicInteger(0)
        var shouldFail = true
        val conn = TrackingConnection()
        val pool = SmbSessionPool(
            connectorFactory = {
                object : SmbConnector {
                    override fun connect(password: CharArray): SmbConnection {
                        connects.incrementAndGet()
                        if (shouldFail) throw TransportAuthException("logon denied")
                        return conn
                    }
                }
            },
        )
        try {
            val store = creds()
            pool.acquire(defaultLocation, store, "srv-1").use { first ->
                try {
                    first.readAt("books/b0.cbz", 0, 8)
                    fail("expected IOException")
                } catch (expected: IOException) {
                    assertTrue(expected.message?.contains("logon denied") == true)
                }
            }
            // Second independent lease hits the latch without dialling the NAS again.
            pool.acquire(defaultLocation, store, "srv-1").use { second ->
                try {
                    second.listDir("books")
                    fail("expected latched IOException")
                } catch (expected: IOException) {
                    assertTrue(expected.message?.contains(SmbjTransport.AUTH_LATCH_MESSAGE) == true)
                }
            }
            assertEquals(1, connects.get())

            // User updates credentials and invalidates server -> latch clears.
            shouldFail = false
            pool.invalidateServer("srv-1")
            pool.acquire(defaultLocation, store, "srv-1").use { third ->
                assertEquals(1, third.listDir("books").size)
            }
            assertEquals(2, connects.get())
        } finally {
            pool.close()
        }
    }

    @Test fun `mid-read file size change fails closed on reconnect`() {
        val opens = AtomicInteger(0)
        val conn = TrackingConnection { path ->
            if (opens.incrementAndGet() == 1) {
                TrackingHandle(path, ByteArray(16)) {
                    throw SocketException("connection reset")
                }
            } else {
                TrackingHandle(path, ByteArray(8))
            }
        }
        val pool = SmbSessionPool(
            connectorFactory = {
                object : SmbConnector {
                    override fun connect(password: CharArray): SmbConnection = conn
                }
            },
        )
        try {
            pool.acquire(defaultLocation, creds(), "srv-1").use { lease ->
                try {
                    lease.readAt("books/b0.cbz", 0, 8)
                    fail("expected TransportPermanentException")
                } catch (expected: TransportPermanentException) {
                    assertTrue(expected.message?.contains("changed during read") == true)
                }
            }
        } finally {
            pool.close()
        }
    }

    @Test fun `password char array is zeroed after connect`() {
        var capturedPassword: CharArray? = null
        val conn = TrackingConnection()
        val pool = SmbSessionPool(
            connectorFactory = {
                object : SmbConnector {
                    override fun connect(password: CharArray): SmbConnection {
                        capturedPassword = password
                        return conn
                    }
                }
            },
        )
        try {
            pool.acquire(defaultLocation, creds(pass = "super-secret"), "srv-1").use { lease ->
                assertEquals(16L, lease.sizeBytes("books/b0.cbz"))
            }
            val pwd = capturedPassword!!
            assertTrue("password buffer must be zeroed in finally", pwd.all { it == Char.MIN_VALUE })
        } finally {
            pool.close()
        }
    }

    @Test fun `guest login skips credential lookup`() {
        val guestLocation = defaultLocation.copy(username = "", isGuest = true)
        var retrieveCalled = false
        var receivedLen = -1
        val rejectingStore = object : SmbCredentialStore {
            override fun store(alias: String, password: CharArray) = Unit
            override fun retrieve(alias: String): CharArray? {
                retrieveCalled = true
                throw IOException("should not query keystore for guest")
            }
            override fun clear(alias: String) = Unit
        }
        val conn = TrackingConnection()
        val pool = SmbSessionPool(
            connectorFactory = {
                object : SmbConnector {
                    override fun connect(password: CharArray): SmbConnection {
                        receivedLen = password.size
                        return conn
                    }
                }
            },
        )
        try {
            pool.acquire(guestLocation, rejectingStore, "guest-srv").use { lease ->
                assertEquals(1, lease.listDir("books").size)
            }
            assertFalse("guest must not read credentials", retrieveCalled)
            assertEquals(0, receivedLen)
        } finally {
            pool.close()
        }
    }

    @Test fun `background idle release closes idle connection after timeout`() {
        val now = AtomicLong(1_000L)
        val conn = TrackingConnection()
        val pool = SmbSessionPool(
            connectorFactory = {
                object : SmbConnector {
                    override fun connect(password: CharArray): SmbConnection = conn
                }
            },
            backgroundIdleTimeoutMs = 60_000L,
            clockMs = { now.get() },
        )
        try {
            pool.acquire(defaultLocation, creds(), "srv-1").use { lease ->
                assertEquals(1, lease.listDir("books").size)
            }
            pool.onAppBackground()
            // Before 60s elapses: connection remains open.
            now.set(50_000L)
            pool.releaseIdleConnections()
            assertEquals(0, conn.closes.get())

            // Returning to foreground prevents release even after 60s.
            pool.onAppForeground()
            now.set(120_000L)
            pool.releaseIdleConnections()
            assertEquals(0, conn.closes.get())

            // Going background again and waiting >= 60s releases the idle connection.
            pool.onAppBackground()
            now.set(120_000L + 60_000L)
            pool.releaseIdleConnections()
            assertEquals(1, conn.closes.get())
        } finally {
            pool.close()
        }
    }

    @Test fun `invalidateServer closes only the target server`() {
        val conn1 = TrackingConnection()
        val conn2 = TrackingConnection()
        val loc2 = defaultLocation.copy(host = "nas2.local")
        val pool = SmbSessionPool(
            connectorFactory = { loc ->
                object : SmbConnector {
                    override fun connect(password: CharArray): SmbConnection =
                        if (loc.host == "nas.local") conn1 else conn2
                }
            },
        )
        try {
            pool.acquire(defaultLocation, creds("srv-1"), "srv-1").use { it.listDir("books") }
            pool.acquire(loc2, creds("srv-2"), "srv-2").use { it.listDir("books") }
            pool.invalidateServer("srv-1")
            assertEquals(1, conn1.closes.get())
            assertEquals(0, conn2.closes.get())
            assertEquals(1, pool.activeEntryCount())
        } finally {
            pool.close()
        }
    }

    @Test fun `closed lease throws without closing shared connection`() {
        val conn = TrackingConnection()
        val pool = SmbSessionPool(
            connectorFactory = {
                object : SmbConnector {
                    override fun connect(password: CharArray): SmbConnection = conn
                }
            },
        )
        try {
            val lease = pool.acquire(defaultLocation, creds(), "srv-1")
            lease.close()
            try {
                lease.listDir("books")
                fail("expected IOException")
            } catch (expected: IOException) {
                assertTrue(expected.message?.contains("closed") == true)
            }
            assertEquals(0, conn.closes.get())
        } finally {
            pool.close()
        }
    }

    @Test fun `transient connect failure does not latch authFailure and retry succeeds`() {
        val connects = AtomicInteger(0)
        val conn = TrackingConnection()
        val pool = SmbSessionPool(
            connectorFactory = {
                object : SmbConnector {
                    override fun connect(password: CharArray): SmbConnection {
                        if (connects.incrementAndGet() == 1) {
                            throw IOException("transient timeout")
                        }
                        return conn
                    }
                }
            },
        )
        try {
            val store = creds("srv-transient")
            pool.acquire(defaultLocation, store, "srv-transient").use { lease ->
                try {
                    lease.listDir("books")
                    fail("expected transient IOException on first attempt")
                } catch (expected: IOException) {
                    assertFalse(expected.message?.contains(SmbjTransport.AUTH_LATCH_MESSAGE) == true)
                }
                // Immediate retry must NOT hit authFailure latch and must succeed.
                assertEquals(1, lease.listDir("books").size)
            }
            assertEquals(2, connects.get())
        } finally {
            pool.close()
        }
    }

    @Test fun `interrupted waiter during connect does not poison pool entry`() {
        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val connects = AtomicInteger(0)
        val conn = TrackingConnection()
        val pool = SmbSessionPool(
            connectorFactory = {
                object : SmbConnector {
                    override fun connect(password: CharArray): SmbConnection {
                        val n = connects.incrementAndGet()
                        if (n == 1) {
                            started.countDown()
                            release.await()
                        }
                        return conn
                    }
                }
            },
        )
        try {
            val store = creds("srv-interrupt")
            val waiterFailed = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
            val waiter = Thread {
                try {
                    pool.acquire(defaultLocation, store, "srv-interrupt").use { it.listDir("books") }
                } catch (t: Throwable) {
                    waiterFailed.set(t)
                }
            }
            waiter.start()
            assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS))
            waiter.interrupt()
            waiter.join(5_000)
            release.countDown()
            assertTrue(waiterFailed.get() is IOException)
            // Subsequent call must succeed without hitting AUTH_LATCH_MESSAGE.
            pool.acquire(defaultLocation, store, "srv-interrupt").use { lease ->
                assertEquals(1, lease.listDir("books").size)
            }
        } finally {
            pool.close()
        }
    }
}
