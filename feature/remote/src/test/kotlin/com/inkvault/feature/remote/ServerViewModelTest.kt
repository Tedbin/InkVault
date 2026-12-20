package com.inkvault.feature.remote

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.SavedStateHandle
import com.inkvault.core.data.ProgressDao
import com.inkvault.core.data.ReadingProgress
import com.inkvault.remote.core.HttpBytesResponse
import com.inkvault.remote.core.HttpCall
import com.inkvault.remote.core.HttpResponse
import com.inkvault.remote.core.HttpStreamResponse
import com.inkvault.remote.core.InMemoryCredentialStore
import com.inkvault.remote.sync.ConnectionResult
import com.inkvault.remote.sync.KavitaConnectionProbe
import com.inkvault.remote.sync.KomgaConnectionProbe
import com.inkvault.remote.sync.KomgaServer
import com.inkvault.remote.sync.RemoteKind
import com.inkvault.remote.sync.RemoteServers
import com.inkvault.remote.sync.ServerAdmin
import com.inkvault.remote.sync.ServerClock
import com.inkvault.remote.sync.SmbServer
import com.inkvault.remote.sync.SyncController
import com.inkvault.remote.sync.SyncQueue
import com.inkvault.remote.sync.SyncSecrets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

/**
 * Form and list ViewModels over real stores (DataStore + secrets) with a scripted HTTP
 * transport. Robolectric stands up org.json and resources on the JVM.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ServerViewModelTest {

    @get:Rule val tmp = TemporaryFolder()

    // viewModelScope runs on Dispatchers.Main: an eager test dispatcher keeps it synchronous.
    @OptIn(ExperimentalCoroutinesApi::class)
    @Before fun setMain() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @After fun resetMain() {
        Dispatchers.resetMain()
    }

    private class FakeProgressDao : ProgressDao {
        val rows = mutableMapOf<String, ReadingProgress>()
        private val feed = MutableStateFlow<List<ReadingProgress>>(emptyList())

        override suspend fun get(bookId: String): ReadingProgress? = rows[bookId]

        override suspend fun upsert(progress: ReadingProgress) {
            rows[progress.bookId] = progress
            feed.value = rows.values.toList()
        }

        override fun observe(bookId: String): Flow<ReadingProgress?> =
            feed.map { list -> list.firstOrNull { it.bookId == bookId } }

        override suspend fun clearOpening(bookId: String) = Unit

        override suspend fun recordOpening(view: com.inkvault.core.data.PageView) = Unit
        override suspend fun clear(bookId: String) { rows.remove(bookId) }
        override suspend fun mostRecent(): ReadingProgress? = rows.values.maxByOrNull { it.updatedAt }

        override fun observeAll(): Flow<List<ReadingProgress>> = feed
    }

    private class FakeHttp : HttpCall {
        // Synchronized: the sync under test appends on Dispatchers.IO while the test polls.
        val calls = java.util.Collections.synchronizedList(mutableListOf<String>())
        var loginBody = "{\"token\":\"t\",\"refreshToken\":\"r\"}"
        var seriesBody = "{\"content\":[{\"id\":\"s1\",\"name\":\"S\"}],\"last\":true}"

        override fun request(method: String, url: String, headers: Map<String, String>, body: String?): HttpResponse {
            calls += "$method $url"
            return when {
                url.endsWith("/api/Account/login") -> HttpResponse(200, loginBody)
                url.contains("/api/v1/series/list") -> HttpResponse(200, seriesBody)
                url.contains("/api/v1/books/list") -> HttpResponse(
                    200,
                    "{\"content\":[{\"id\":\"b1\",\"name\":\"B.cbz\",\"seriesId\":\"s1\"," +
                        "\"media\":{\"pagesCount\":24},\"sizeBytes\":100}],\"last\":true}",
                )
                url.endsWith("/api/v1/books/b1") -> HttpResponse(
                    200,
                    "{\"id\":\"b1\",\"name\":\"B.cbz\",\"seriesId\":\"s1\",\"media\":{\"pagesCount\":24}," +
                        "\"sizeBytes\":100,\"readProgress\":{\"page\":1,\"completed\":false," +
                        "\"lastModified\":\"2026-09-01T12:00:00Z\"}}",
                )
                url.endsWith("/api/Reader/progress") -> HttpResponse(200, "")
                url.endsWith("/api/Library/libraries") -> HttpResponse(200, "[{\"id\":1,\"name\":\"L\"}]")
                method == "PATCH" -> HttpResponse(204, "")
                else -> HttpResponse(404, "")
            }
        }

        override fun requestBytes(
            method: String,
            url: String,
            headers: Map<String, String>,
            maxBytes: Long,
        ): HttpBytesResponse = HttpBytesResponse(404, ByteArray(0))

        // This fake serves the sync flows, which never stream; 404 with an empty body keeps
        // that explicit rather than leaving a method that cannot be called.
        override fun requestStream(
            method: String,
            url: String,
            headers: Map<String, String>,
        ): HttpStreamResponse = HttpStreamResponse(404, java.io.InputStream.nullInputStream())
    }

    private fun dataStore(name: String) = PreferenceDataStoreFactory.create(
        scope = CoroutineScope(Dispatchers.IO + Job()),
        produceFile = { File(tmp.root, name) },
    )

    private fun stores() = RemoteServers(dataStore("remote.preferences_pb"))

    private fun secrets() = SyncSecrets(InMemoryCredentialStore())

    private fun listViewModel(
        servers: RemoteServers = stores(),
        http: FakeHttp = FakeHttp(),
        dao: FakeProgressDao = FakeProgressDao(),
        secrets: SyncSecrets = secrets(),
    ): ServerListViewModel {
        val queue = SyncQueue(dataStore("queue.preferences_pb"))
        val controller = SyncController(dao, servers, secrets, queue, http, ServerClock())
        return ServerListViewModel(servers, ServerAdmin(servers, secrets), controller)
    }

    private fun formViewModel(
        servers: RemoteServers = stores(),
        http: FakeHttp = FakeHttp(),
        serverId: String? = null,
    ): ServerFormViewModel = ServerFormViewModel(
        SavedStateHandle(if (serverId == null) emptyMap() else mapOf("serverId" to serverId)),
        servers,
        secrets(),
        KomgaConnectionProbe(http),
        KavitaConnectionProbe(http),
        FtpConnectionProbe(),
        SmbConnectionTester(),
    )

    @Test fun `empty store shows the empty state`() = runTest {
        val viewModel = listViewModel()
        val state = viewModel.state.first { it is ServerListState.Ready }
        assertEquals(ServerListState.Ready(emptyList()), state)
    }

    @Test fun `saved servers list with labels`() = runTest {
        val servers = stores()
        servers.save(SmbServer("a", "nas", "comics", "books", username = "u"))
        val viewModel = listViewModel(servers)
        val state = viewModel.state.first { it is ServerListState.Ready } as ServerListState.Ready
        assertEquals(listOf("a"), state.servers.map { it.id })
    }

    @Test fun `delete wipes the record and its secrets`() = runTest {
        val servers = stores()
        val store = secrets()
        servers.save(SmbServer("a", "nas", "comics", "books", username = "u"))
        store.saveSmbPassword("a", "pw".toCharArray())
        val viewModel = listViewModel(servers, secrets = store)
        // The delete Job is the completion signal: joining it awaits the record write
        // and the secret wipe in program order — no wall-clock poll, no virtual delay.
        viewModel.deleteServer("a").join()
        viewModel.state.first {
            it is ServerListState.Ready && it.servers.isEmpty()
        }
        assertNull(store.loadSmbPassword("a"))
    }

    @Test fun `refresh runs a sync pass and settles`() = runTest {
        val servers = stores()
        val http = FakeHttp()
        val dao = FakeProgressDao()
        val store = secrets()
        servers.save(KomgaServer("k", "http://k:8080", allowCleartext = true, username = "u"))
        // Basic auth loads the password per call: without it the pull fails before networking.
        store.savePassword("k", "pw".toCharArray())
        dao.upsert(ReadingProgress("B.cbz:100", 3, 24, 1_800_000_000_000L))
        val viewModel = listViewModel(servers, http, dao, store)
        viewModel.refresh()
        // Awaiting the indicator instead of polling the call log: virtual-time friendly,
        // no wall clock, and nothing is left running at cleanup. The state write that
        // clears the indicator is ordered after the last network append, so the log is
        // fully visible once the indicator settles. The read stays synchronized: the
        // sync under test appends on Dispatchers.IO.
        fun listed(): Boolean = synchronized(http.calls) {
            http.calls.any { it.contains("/api/v1/books/list") }
        }
        viewModel.refreshing.first { it }
        viewModel.refreshing.first { !it }
        assertTrue(listed())
        viewModel.refreshing.first { !it }
    }

    @Test fun `blank smb form blocks save with field errors`() = runTest {
        val servers = stores()
        val viewModel = formViewModel(servers)
        viewModel.update(ServerForm(kind = RemoteKind.SMB))
        viewModel.save()
        val status = viewModel.status.first { it.saveBlocked }
        assertTrue(status.invalidFields.contains(ServerFormViewModel.FIELD_HOST))
        assertTrue(status.invalidFields.contains(ServerFormViewModel.FIELD_USERNAME))
        assertTrue(status.invalidFields.contains(ServerFormViewModel.FIELD_PASSWORD))
        assertTrue(servers.current().isEmpty())
    }

    @Test fun `minimal smb form without share path or port saves with defaults`() = runTest {
        val servers = stores()
        val store = secrets()
        val viewModel = ServerFormViewModel(
            SavedStateHandle(emptyMap()),
            servers,
            store,
            KomgaConnectionProbe(FakeHttp()),
            KavitaConnectionProbe(FakeHttp()),
            FtpConnectionProbe(),
            SmbConnectionTester(),
        )
        viewModel.update(
            ServerForm(
                kind = RemoteKind.SMB,
                host = "192.168.1.50",
                username = "reader",
                password = "pw",
            ),
        )
        viewModel.save()
        viewModel.status.first { it.saved }
        val saved = servers.current().single() as SmbServer
        assertEquals("192.168.1.50", saved.host)
        assertEquals("", saved.share)
        assertEquals("/", saved.path)
        assertEquals(SmbServer.DEFAULT_PORT, saved.port)
    }

    @Test fun `valid smb form saves the record and the secret`() = runTest {
        val servers = stores()
        val store = secrets()
        val viewModel = ServerFormViewModel(
            SavedStateHandle(emptyMap()),
            servers,
            store,
            KomgaConnectionProbe(FakeHttp()),
            KavitaConnectionProbe(FakeHttp()),
            FtpConnectionProbe(),
            SmbConnectionTester(),
        )
        viewModel.update(
            ServerForm(
                kind = RemoteKind.SMB, host = "nas", share = "comics", path = "books",
                port = "445", username = "u", password = "pw",
            ),
        )
        viewModel.save()
        viewModel.status.first { it.saved }
        val saved = servers.current().single() as SmbServer
        assertEquals("nas", saved.host)
        assertTrue(store.loadSmbPassword(saved.id)?.contentEquals("pw".toCharArray()) == true)
    }

    @Test fun `guest smb form allows blank username and password without storing a secret`() = runTest {
        val servers = stores()
        val store = secrets()
        val viewModel = ServerFormViewModel(
            SavedStateHandle(emptyMap()),
            servers,
            store,
            KomgaConnectionProbe(FakeHttp()),
            KavitaConnectionProbe(FakeHttp()),
            FtpConnectionProbe(),
            SmbConnectionTester(),
        )
        viewModel.update(
            ServerForm(
                kind = RemoteKind.SMB,
                host = "nas.lan",
                share = "public",
                isGuest = true,
                allowUnsigned = true,
            ),
        )
        viewModel.save()
        viewModel.status.first { it.saved }
        val saved = servers.current().single() as SmbServer
        assertEquals("nas.lan", saved.host)
        assertEquals("guest", saved.username)
        assertTrue(saved.isGuest)
        assertTrue(saved.allowUnsigned)
        assertNull(store.loadSmbPassword(saved.id))
    }

    @Test fun `edit prefills guest smb flag`() = runTest {
        val servers = stores()
        servers.save(SmbServer("g", "nas", "public", "/", username = "guest", isGuest = true, allowUnsigned = true))
        val viewModel = formViewModel(servers, serverId = "g")
        val form = viewModel.form.first { it.serverId == "g" }
        assertTrue(form.isGuest)
        assertTrue(form.allowUnsigned)
        assertEquals("guest", form.username)
    }

    @Test fun `komga live test reports ok on the current values`() = runTest {
        val viewModel = formViewModel()
        viewModel.update(
            ServerForm(kind = RemoteKind.KOMGA, baseUrl = "https://k:8080", username = "u", password = "pw"),
        )
        viewModel.testConnection()
        val result = viewModel.status.first { it.testResult != null }.testResult
        assertEquals(ConnectionResult.Ok, result)
    }

    @Test fun `smb live test is gated on validation before any network`() = runTest {
        // The mapping itself is unit-tested on SmbConnectionTester with scripted failures;
        // here the form must refuse invalid input without touching the network.
        val viewModel = formViewModel()
        viewModel.update(ServerForm(kind = RemoteKind.SMB))
        viewModel.testConnection()
        val status = viewModel.status.first { it.saveBlocked }
        assertTrue(status.invalidFields.contains(ServerFormViewModel.FIELD_HOST))
        assertNull(status.testResult)
    }

    @Test fun `edit prefills the record`() = runTest {
        val servers = stores()
        servers.save(KomgaServer("k", "https://komga.lan", username = "u"))
        val viewModel = formViewModel(servers, serverId = "k")
        val form = viewModel.form.first { it.serverId == "k" }
        assertEquals(RemoteKind.KOMGA, form.kind)
        assertEquals("https://komga.lan", form.baseUrl)
        assertEquals("u", form.username)
    }

    @Test fun `changing kind while editing blocks save without leaking secrets`() = runTest {
        val servers = stores()
        val store = secrets()
        servers.save(SmbServer("x", "nas", "comics", "books", username = "u"))
        store.saveSmbPassword("x", "nas-pw".toCharArray())
        val viewModel = ServerFormViewModel(
            SavedStateHandle(mapOf("serverId" to "x")),
            servers,
            store,
            KomgaConnectionProbe(FakeHttp()),
            KavitaConnectionProbe(FakeHttp()),
            FtpConnectionProbe(),
            SmbConnectionTester(),
        )
        viewModel.form.first { it.serverId == "x" }
        // Switch SMB -> Komga with the prefilled NAS password still in the field.
        viewModel.update(
            ServerForm(
                serverId = "x",
                kind = RemoteKind.KOMGA,
                baseUrl = "https://k:8080",
                username = "u",
                password = "nas-pw",
            ),
        )
        viewModel.save()
        val status = viewModel.status.first { it.saveBlocked }
        assertTrue(status.invalidFields.contains(ServerFormViewModel.FIELD_KIND))
        // Record untouched, and the NAS password never reached the Komga slot.
        assertTrue(servers.current().single() is SmbServer)
        assertNull(store.loadApiKey("x"))
        assertTrue(store.loadSmbPassword("x")?.contentEquals("nas-pw".toCharArray()) == true)
        // The live test is gated the same way: nothing is sent anywhere.
        viewModel.testConnection()
        val tested = viewModel.status.first {
            it.saveBlocked && it.invalidFields.contains(ServerFormViewModel.FIELD_KIND)
        }
        assertNull(tested.testResult)
    }

    @Test fun `discovered LAN host prefills SMB host and label when creating new server`() = runTest {
        val servers = stores()
        val viewModel = ServerFormViewModel(
            SavedStateHandle(mapOf("host" to "192.168.11.100", "label" to "NAS-Home")),
            servers,
            secrets(),
            KomgaConnectionProbe(FakeHttp()),
            KavitaConnectionProbe(FakeHttp()),
            FtpConnectionProbe(),
            SmbConnectionTester(),
        )
        val form = viewModel.form.value
        assertNull(form.serverId)
        assertEquals(RemoteKind.SMB, form.kind)
        assertEquals("192.168.11.100", form.host)
        assertEquals("NAS-Home", form.label)
    }

    @Test fun `serverFormRoute encodes optional serverId, host, and label`() {
        assertEquals("remote/form", serverFormRoute())
        assertEquals("remote/form?serverId=srv-1", serverFormRoute(serverId = "srv-1"))
        val discovered = serverFormRoute(host = "192.168.11.100", label = "Home NAS")
        assertTrue(discovered.contains("host=192.168.11.100"))
        assertTrue(discovered.contains("label=Home%20NAS"))
    }
}
