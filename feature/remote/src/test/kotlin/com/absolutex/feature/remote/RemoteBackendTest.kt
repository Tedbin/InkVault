package com.absolutex.feature.remote

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.absolutex.remote.core.InMemoryCredentialStore
import com.absolutex.remote.ftp.FtpLocation
import com.absolutex.remote.smb.RemoteFileHandle
import com.absolutex.remote.smb.SmbConnection
import com.absolutex.remote.smb.SmbLocation
import com.absolutex.remote.sync.ConnectionResult
import com.absolutex.remote.sync.FtpServer
import com.absolutex.remote.sync.KomgaServer
import com.absolutex.remote.sync.SmbServer
import com.absolutex.remote.sync.RemoteServers
import com.absolutex.remote.sync.SyncSecrets
import com.hierynomus.mssmb2.SMB2MessageCommandCode
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.smbj.session.SMB2GuestSigningRequiredException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path

/**
 * SMB failure mapping over real smbj exception types, plus backend resolution without a
 * network: construction never dials, so every transport here is built, never connected.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RemoteBackendTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun smbApi(status: Long) =
        SMBApiException(status, SMB2MessageCommandCode.SMB2_SESSION_SETUP, null)

    private class FakeShare(private val onClose: () -> Unit = {}) : SmbConnection {
        override fun openFile(remotePath: String): RemoteFileHandle {
            throw IOException("unused in connection tests")
        }

        override fun listDir(remotePath: String): List<com.absolutex.remote.smb.SmbEntry> =
            throw IOException("unused in connection tests")

        override fun close() {
            onClose()
        }
    }

    private fun location() = SmbLocation("nas", "comics", "/books/b.cbz", 445, "reader")

    @Test fun `successful connect is ok and closes the share`() {
        var closed = false
        var seen: CharArray? = null
        val result = SmbConnectionTester().test("pw".toCharArray()) {
            seen = it.copyOf()
            FakeShare { closed = true }
        }
        assertEquals(ConnectionResult.Ok, result)
        assertTrue(closed)
        assertTrue(seen?.contentEquals("pw".toCharArray()) == true)
    }

    @Test fun `logon failure and access denied are auth failed`() {
        assertEquals(
            ConnectionResult.AuthFailed,
            SmbConnectionTester().test("pw".toCharArray()) { throw smbApi(0xC000006DL) },
        )
        assertEquals(
            ConnectionResult.AuthFailed,
            SmbConnectionTester().test("pw".toCharArray()) { throw smbApi(0xC0000022L) },
        )
    }

    @Test fun `missing share is not found`() {
        assertEquals(
            ConnectionResult.NotFound,
            SmbConnectionTester().test("pw".toCharArray()) { throw smbApi(0xC00000CCL) },
        )
    }

    @Test fun `signing refusal is security refused`() {
        assertEquals(
            ConnectionResult.SecurityRefused,
            SmbConnectionTester().test("pw".toCharArray()) {
                throw SMB2GuestSigningRequiredException()
            },
        )
    }

    @Test fun `unresolvable host is unreachable through the real connector`() {
        // Behavioural, not stubbed: the real SmbjConnector dials `.invalid` (RFC 2606,
        // never resolvable), so DNS fails and the mapping reads Unreachable — no fakes.
        val location = SmbLocation("nonexistent.invalid", "comics", "/", 445, "reader")
        val result = SmbConnectionTester().test("pw".toCharArray()) {
            com.absolutex.remote.smb.SmbjConnector(location).connect(it)
        }
        assertEquals(ConnectionResult.Unreachable, result)
    }

    @Test fun `ftp probe maps real server replies`() {
        // Behavioural, not string-matched: a wrong password, a missing path, a closed
        // port and a healthy listing against the in-process server.
        val root = Files.createTempDirectory("ftp-probe-test")
        val (port, server) = startFtpServer(root)
        try {
            val probe = FtpConnectionProbe()
            fun location(path: String) = FtpLocation(
                host = "127.0.0.1",
                port = port,
                username = "reader",
                path = path,
                useTls = false,
            )
            assertEquals(ConnectionResult.AuthFailed, probe.test(location("/"), "wrong".toCharArray()))
            assertEquals(ConnectionResult.NotFound, probe.test(location("/nope"), "pw".toCharArray()))
            assertEquals(ConnectionResult.Ok, probe.test(location("/"), "pw".toCharArray()))
        } finally {
            server.stop()
        }
        val refused = FtpLocation(
            host = "127.0.0.1",
            port = closedPort(),
            username = "reader",
            path = "/",
            useTls = false,
        )
        assertEquals(ConnectionResult.Unreachable, FtpConnectionProbe().test(refused, "pw".toCharArray()))
    }

    private fun startFtpServer(root: Path): Pair<Int, org.apache.ftpserver.FtpServer> {
        val userManager = org.apache.ftpserver.usermanager.PropertiesUserManagerFactory()
            .createUserManager()
        val user = org.apache.ftpserver.usermanager.impl.BaseUser().apply {
            name = "reader"
            password = "pw"
            homeDirectory = root.toString()
            authorities = listOf(org.apache.ftpserver.usermanager.impl.WritePermission())
        }
        userManager.save(user)
        val factory = org.apache.ftpserver.FtpServerFactory().apply {
            val listener = org.apache.ftpserver.listener.ListenerFactory().apply { port = 0 }.createListener()
            addListener("default", listener)
            setUserManager(userManager)
        }
        val server = factory.createServer().also { it.start() }
        return factory.getListener("default")!!.port to server
    }

    private fun closedPort(): Int {
        ServerSocket(0).use { return it.localPort }
    }

    private fun dataStore(name: String) = PreferenceDataStoreFactory.create(
        scope = CoroutineScope(Dispatchers.IO + Job()),
        produceFile = { File(tmp.root, name) },
    )

    private suspend fun seeded(): Seeded {
        val servers = RemoteServers(dataStore("remote.preferences_pb"))
        val secrets = SyncSecrets(InMemoryCredentialStore())
        servers.save(SmbServer("smb", "nas", "comics", "/books", 445, "u"))
        secrets.saveSmbPassword("smb", "pw".toCharArray())
        servers.save(FtpServer("ftp", "nas", 21, "/pub", "u", useTls = false))
        secrets.saveFtpPassword("ftp", "pw".toCharArray())
        servers.save(KomgaServer("komga", "https://k.lan", username = "u"))
        val monitor = RemoteNetworkMonitor(androidx.test.core.app.ApplicationProvider.getApplicationContext())
        val resolver = RemoteBackendResolver(servers, SmbBookBackend(secrets), FtpBookBackend(secrets), monitor)
        return Seeded(servers, secrets, resolver, monitor)
    }

    private data class Seeded(
        val servers: RemoteServers,
        val secrets: SyncSecrets,
        val resolver: RemoteBackendResolver,
        val monitor: RemoteNetworkMonitor,
    )

    @Test fun `dot-dot paths degrade to IOException, never crash`() {
        val smb = SmbServer("s", "nas", "comics", "/books", 445, "u")
        try {
            smb.toLocation("/../secret.cbz")
            throw AssertionError("expected IOException")
        } catch (expected: IOException) {
            assertTrue(expected.message?.contains("invalid SMB path") == true)
        }
        val ftp = FtpServer("f", "nas", 21, "/pub", "u", useTls = false)
        try {
            ftp.toLocation("/../secret.cbz")
            throw AssertionError("expected IOException")
        } catch (expected: IOException) {
            assertTrue(expected.message?.contains("invalid FTP path") == true)
        }
    }

    @Test fun `smb record maps to its location absolutely`() {
        val server = SmbServer("s", "nas", "comics", "/books", 445, "u", allowUnsigned = true)
        val location = server.toLocation("/books/b.cbz")
        assertEquals("nas", location.host)
        assertEquals("comics", location.share)
        assertEquals("/books/b.cbz", location.path)
        assertEquals(445, location.port)
        assertEquals("u", location.username)
        assertEquals(true, location.allowUnsigned)
        assertEquals("/books/b.cbz", absolutePath("/books/b.cbz"))
        assertEquals("/books/b.cbz", absolutePath("books/b.cbz"))
    }

    @Test fun `guest smb record maps isGuest and builds transport without stored password`() = runTest {
        val guestBlank = SmbServer("guest", "nas", "public", "/books", 445, "", allowUnsigned = true, isGuest = true)
        val location = guestBlank.toLocation("/books/a.cbz")
        assertTrue(location.isGuest)
        assertEquals("", location.username)
        assertTrue(location.allowUnsigned)

        // remote/sync/RemoteServerValidation.kt:47 currently requires non-blank username on save.
        val guestSaved = guestBlank.copy(username = "guest")
        val servers = RemoteServers(dataStore("guest.preferences_pb"))
        val secrets = SyncSecrets(InMemoryCredentialStore())
        servers.save(guestSaved)
        val monitor = RemoteNetworkMonitor(androidx.test.core.app.ApplicationProvider.getApplicationContext())
        val resolver = RemoteBackendResolver(servers, SmbBookBackend(secrets), FtpBookBackend(secrets), monitor)
        resolver.transportFor("guest", "/books/a.cbz").close()
    }

    @Test fun `resolver builds both transports without dialling`() = runTest {
        val resolver = seeded().resolver
        val smb = resolver.transportFor("smb", "/books/b.cbz")
        smb.close()
        val ftp = resolver.transportFor("ftp", "/pub/b.cbz")
        ftp.close()
    }

    @Test fun `resolver watches each book until it closes`() = runTest {
        // Proves the watch lifetime binds to the book session: one watched transport
        // per open book, and closing the book unwatches — the monitor never retains
        // a closed book's session.
        val seeded = seeded()
        val resolver = seeded.resolver
        val monitor = seeded.monitor
        assertEquals(0, monitor.watchedCount())
        val smb = resolver.transportFor("smb", "/books/b.cbz")
        assertEquals(1, monitor.watchedCount())
        val ftp = resolver.transportFor("ftp", "/pub/b.cbz")
        assertEquals(2, monitor.watchedCount())
        smb.close()
        assertEquals(1, monitor.watchedCount())
        ftp.close()
        assertEquals(0, monitor.watchedCount())
    }

    @Test fun `resolver rejects unknown sync and secretless servers`() = runTest {
        val resolver = seeded().resolver
        try {
            resolver.transportFor("nope", "/b.cbz")
            throw AssertionError("expected IOException")
        } catch (expected: IOException) {
            assertTrue(expected.message?.contains("unknown") == true)
        }
        try {
            resolver.transportFor("komga", "/b.cbz")
            throw AssertionError("expected IOException")
        } catch (expected: IOException) {
            assertTrue(expected.message?.contains("no files") == true)
        }
        val servers = RemoteServers(dataStore("other.preferences_pb"))
        val secrets = SyncSecrets(InMemoryCredentialStore())
        servers.save(SmbServer("nopw", "nas", "comics", "/b", 445, "u"))
        val bareMonitor = RemoteNetworkMonitor(androidx.test.core.app.ApplicationProvider.getApplicationContext())
        val bare = RemoteBackendResolver(servers, SmbBookBackend(secrets), FtpBookBackend(secrets), bareMonitor)
        try {
            bare.transportFor("nopw", "/b/b.cbz")
            throw AssertionError("expected IOException")
        } catch (expected: IOException) {
            assertTrue(expected.message?.contains("password") == true)
        }
    }
}
