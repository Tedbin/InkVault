package com.inkvault.feature.reader

import com.inkvault.core.stats.PageSettled
import com.inkvault.core.data.ReadingHistory
import com.inkvault.core.data.runCatchingCancellable
import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Trace
import android.provider.OpenableColumns
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.inkvault.core.data.OpenedBooks
import com.inkvault.core.data.ProgressDao
import com.inkvault.core.data.ReadingProgress
import com.inkvault.core.data.TotalRamBytes
import com.inkvault.core.data.settings.ReaderPrefs
import com.inkvault.core.data.settings.ReaderPrefsSource
import com.inkvault.core.data.settings.AppPrefs
import com.inkvault.core.data.settings.AppPrefsSource
import com.inkvault.core.data.settings.RenderingPrefs
import com.inkvault.core.data.settings.RenderingPrefsSource
import com.inkvault.core.decode.DecodeClassifier
import com.inkvault.core.decode.DecodeDispatchers
import com.inkvault.core.decode.MemoryBudget
import com.inkvault.core.decode.PageImage
import com.inkvault.core.thumbnails.ThumbRequest
import com.inkvault.core.thumbnails.ThumbnailPipeline
import com.inkvault.core.decode.PrefetchEngine
import com.inkvault.core.decode.TileCache
import com.inkvault.model.BookIdentity
import com.inkvault.model.Toc
import com.inkvault.model.TocEntry
import com.inkvault.remote.core.REMOTE_URI_SCHEME
import com.inkvault.remote.core.RemoteBookOpener
import com.inkvault.remote.core.parseRemoteUri
import com.inkvault.remote.core.RemoteOpenResult
import com.inkvault.source.ComicSource
import com.inkvault.source.libarchive.ArchivePasswordException
import com.inkvault.source.libarchive.LibArchiveSource
import com.inkvault.source.libarchive.UnsupportedEncryptionException
import com.inkvault.source.libarchive.WrongPasswordException
import com.inkvault.source.pdf.PdfBlockReader
import com.inkvault.source.pdf.PdfDocument
import com.inkvault.source.pdf.PdfPasswordException
import com.inkvault.source.pdf.RenderedPageSource
import java.io.Closeable
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject

private const val TAG = "Reader"

/** A page is never four times taller than it is wide; the thumbnail fits inside that box. */
private const val THUMB_HEIGHT_LIMIT = 4

/** Conservative pages-per-book estimate for seeding the running-max page byte budget. */
private const val PAGES_PER_BOOK_ESTIMATE = 1000

data class ReaderUiState(
    val loading: Boolean = false,
    val title: String = "",
    val pageCount: Int = 0,
    val currentPage: Int = 0,
    /** Scopes cached tiles to this book. Empty until a book is open. */
    val bookId: String = "",
    val error: String? = null,
    /** Graded category for remote open failures; null for local or non-error states. */
    val remoteErrorKind: RemoteErrorKind? = null,
    /** Payload recovery report, never used as the pager/progress count. */
    val recoveryNotice: String? = null,
    /**
     * An encrypted PDF or archive is waiting for its password. Set alongside [error] (the same generic
     * string) so the screen behind the prompt is the ordinary failure; cancelling clears it and
     * leaves the reader (see [ReaderViewModel.cancelPasswordPrompt]). The password
     * itself is never held here: it travels as an argument to [ReaderViewModel.open] and lives
     * otherwise only in the dialog's own text field, which composition drops on dismiss.
     */
    val passwordRequired: Boolean = false,
    /** The prompt is a retry: a password was offered and the PDF or archive refused it. */
    val passwordIncorrect: Boolean = false,
    /** A reflowable text EPUB: the screen shows the text reader instead of pages. */
    val textEpub: Boolean = false,
    /** A PDF: a document, which reads best as a continuous scroll unless the book says otherwise. */
    val isPdf: Boolean = false,
)

@HiltViewModel
@Suppress("TooManyFunctions")
class ReaderViewModel internal constructor(
    @ApplicationContext private val context: Context,
    private val progressDao: ProgressDao,
    @TotalRamBytes private val totalRamBytes: Long,
    prefs: ReaderPrefsSource,
    rendering: RenderingPrefsSource,
    private val appPrefs: AppPrefsSource,
    private val bookOpener: BookOpener,
    private val remoteBookOpener: RemoteBookOpener,
    /** Where settled pages are logged for reading stats; null in tests that do not care. */
    private val history: ReadingHistory? = null,
    /** Persists opened remote books into library_book for Recent & Home (#19). */
    private val openedBooks: OpenedBooks? = null,
) : ViewModel() {

    /**
     * The constructor Hilt uses; only the seven Hilt-known params above are real dependencies.
     * Needs its own internal constructor rather than a Kotlin default argument for [bookOpener]
     * because Dagger cannot see Kotlin defaults on an `@Inject` constructor (see
     * LibraryRepository for the same pattern and the same reason). Tests use the internal
     * constructor to supply a fake [BookOpener] and [RemoteBookOpener].
     */
    @Inject constructor(
        @ApplicationContext context: Context,
        progressDao: ProgressDao,
        @TotalRamBytes totalRamBytes: Long,
        prefs: ReaderPrefsSource,
        rendering: RenderingPrefsSource,
        appPrefs: AppPrefsSource,
        remoteBookOpener: RemoteBookOpener,
        history: ReadingHistory,
        openedBooks: OpenedBooks,
    ) : this(
        context, progressDao, totalRamBytes, prefs, rendering, appPrefs, ContextBookOpener(context), remoteBookOpener,
        history, openedBooks,
    )

    /**
     * Reading flow and fit mode, live. Eager so the value is usually in hand before the first page:
     * the archive open that gates rendering takes longer than the first DataStore read.
     */
    val readerPrefs: StateFlow<ReaderPrefs> =
        prefs.readerPrefs.stateIn(viewModelScope, SharingStarted.Eagerly, ReaderPrefs())

    /** Draw-time rendering behaviour (§5.4, Rendering group) — colour, upscaler, auto background. */
    val renderingPrefs: StateFlow<RenderingPrefs> =
        rendering.renderingPrefs.stateIn(viewModelScope, SharingStarted.Eagerly, RenderingPrefs())

    private val _ui = MutableStateFlow(ReaderUiState())
    val ui: StateFlow<ReaderUiState> = _ui.asStateFlow()

    private val _leave = Channel<Unit>(Channel.BUFFERED)

    /**
     * One-shot: the user chose to leave the reader rather than fail to open a book (cancelling the
     * password prompt). A channel, not state, so it is delivered once and cannot replay on a later
     * book or a recomposition. The host consumes it and goes back to where the user came from.
     */
    val leave: Flow<Unit> = _leave.receiveAsFlow()

    /** Whether the open book is a PDF, on its own so a page recomposes only when that changes. */
    val isPdf: StateFlow<Boolean> = _ui.map { it.isPdf }.distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, _ui.value.isPdf)

    // Pages whose bytes failed to decode. The UI shows a generic string for these —
    // never the raw entry name — while detail goes to logcat.
    /** The open book's contents, empty when it has none (§5.2). */
    private val _toc = MutableStateFlow<List<TocEntry>>(emptyList())
    val toc: StateFlow<List<TocEntry>> = _toc.asStateFlow()

    private val _failedPages = MutableStateFlow<Set<Int>>(emptySet())
    val failedPages: StateFlow<Set<Int>> = _failedPages.asStateFlow()

    private val _failedPageReasons = MutableStateFlow<Map<Int, PageReadError>>(emptyMap())
    val failedPageReasons: StateFlow<Map<Int, PageReadError>> = _failedPageReasons.asStateFlow()

    val tileCache = TileCache(MemoryBudget.defaultCacheBytes(totalRamBytes))

    /**
     * Applies cache-size changes mid-book, started once from init on viewModelScope — NOT
     * from open(): a child of openJob would keep openJob active forever, and lines that
     * treat openJob.isActive as "an open is in flight" would inherit a permanent hang. The
     * collector is per-ViewModel, not per-book; open() still applies the setting once, first,
     * for ordering. Resize clamps and trims on shrink, so a mid-read downsize evicts
     * correctly. distinctUntilChanged: resize is idempotent but not free, and every app-pref
     * write re-emits the whole AppPrefs object.
     */
    private var cacheSizeJob: Job = viewModelScope.launch {
        appPrefs.appPrefs
            .map { it.cacheSizeMiB }
            .distinctUntilChanged()
            .collect { mib -> tileCache.resize(userCacheBytes(mib, totalRamBytes)) }
    }

    /**
     * Running max of decoded page byte costs in this book. Comics are near-uniform, so the
     * max is a good estimate for the NEXT page; it only ever grows, so one double-page
     * spread early on shrinks prefetch depth for the rest of the book — deliberate and
     * conservative (never an OOM), not accidental. Seeded from the budget floor so the
     * first window of a book has a non-zero estimate before any page has landed.
     */
    internal val maxPageBytes: AtomicLong = AtomicLong(
        MemoryBudget.FLOOR_BYTES / PAGES_PER_BOOK_ESTIMATE,
    )

    /**
     * The prefetch engine (§3, M10). Source-free by design: it owns decoded pages, never
     * the archive — its decode lambda goes through [pageImage], which returns only the
     * decoded image, so no engine path can close a remote source (those route through
     * closeSource exclusively). The budget is shared with the tile cache and supplied as a
     * function so a live cache-size resize is honoured, not just onTrimMemory. The estimate
     * is the running max above; the actual cost reconciles when the decode lands.
     */
    internal val prefetch = PrefetchEngine(
        scope = viewModelScope,
        decodeDispatcher = DecodeDispatchers.decode,
        budgetBytes = { tileCache.maxBytes().toLong() },
        tileBytes = { tileCache.sizeBytes().toLong() },
        pageBytesEstimate = { maxPageBytes.get() },
        onDecoded = { _, estimated, image ->
            maxPageBytes.accumulateAndGet(
                image.estimatedResidentBytes,
            ) { cur, next -> maxOf(cur, next) }
            estimated
        },
        // CRITICAL fix: route the production decode through DecodeClassifier so an
        // OutOfMemoryError (which propagates as Error, not RuntimeException, from
        // pageImage's catch block) becomes DecodeOutcome.OutOfMemory instead of a throw.
        // Before this, the entire OOM path — host shed, budget renegotiation, and the
        // generation-guarded stale-OOM logic — was unreachable in the shipped app.
        decode = { page ->
            DecodeClassifier.classify { pageImage(page, catchOom = false, preemptible = true) }
        },
        // One archive walk per prefetch window instead of one per page. Only a LibArchive
        // source has a batch reader; a folder, a PDF and a remote source return null here
        // and every page then decodes exactly as it did before.
        prefetchWindow = { pages -> batchPageBytes(source, pages, batchRequests, batchSources) },
    )

    /**
     * Windows the prefetch engine has asked this host to read in one walk.
     *
     * Recorded inside [batchPageBytes], not beside its call: a recording at the call site
     * still fires when the call is replaced with a literal null, so it would not catch the
     * unwired case. That is what these two are for.
     */
    internal val batchRequests = mutableListOf<List<Int>>()

    /** Sources the batch path has actually consulted. See [batchRequests]. */
    internal val batchSources = mutableListOf<Any?>()

    init {
        // The engine has already dropped its own set when this fires; shed the host's
        // decode state the same way onTrimMemory does, minus the tile trim (the engine's
        // budget supplier re-reads the tile cache, and halving it here would punish a
        // transient pressure spike with a permanently smaller cache).
        prefetch.onOutOfMemory = {
            val keepSize = bases.keys.firstOrNull { it.page == settledPage }
            bases.keys.retainAll(setOfNotNull(keepSize))
        }
    }

    /** The open book: a [ComicSource] whose pages are encoded images, or a [PdfDocument]. */
    private var source: Closeable? = null

    /**
     * Whether [source] is a remote book, which decides how it may be closed.
     *
     * A local close is in-process — a recycled bitmap, a native PDF handle. A remote one is a
     * session teardown round trip: SMB logs off, FTP sends QUIT bounded only by its 30 s socket
     * timeout. The flag is set where the book is opened rather than sniffed from the type, so
     * the close path cannot be wrong about a source it did not open.
     */
    private var sourceIsRemote = false

    /**
     * Page thumbnails for the chrome's strip, on their own caches and dispatcher so a strip scroll
     * can never starve the page being read. One per book: its disk entries are keyed by book.
     * Built lazily (see [ThumbPipelineHolder]), not in [open]: a book's first page never needs one.
     */
    private val thumbs = ThumbPipelineHolder(context.cacheDir)
    private val snapshots = ReaderSnapshotCache(context.cacheDir)
    private val _reopenSnapshot = MutableStateFlow<LoadedSnapshot?>(null)
    val reopenSnapshot: StateFlow<LoadedSnapshot?> = _reopenSnapshot.asStateFlow()
    private val completedBases = ConcurrentHashMap<Int, Bitmap>()
    @Volatile private var reopenBaseReady = false
    @Volatile private var lastSavedSnapshot: Pair<String, Int>? = null
    private var bookId: String = ""
    /** The Uri currently open, for the same-book check. Distinct from [bookId], the book's identity. */
    private var openedUri: String = ""
    /** The Uri an open is in flight for, so a repeat request for it joins rather than restarts. */
    private var openingUri: String = ""
    // Thread-safe for get-on-Main + put-on-decode-pool; bounded to a sliding window
    // around the current page (see evictFarPages). ConcurrentHashMap needs the manual
    // bound because it has no access-order eviction of its own. A plain HashMap here was
    // a data race: reads happen on Main, writes on the decode pool.
    private val pageImages = ConcurrentHashMap<Int, PageImage>()

    /**
     * Base layers, finished or still decoding, keyed by page and size. A second request for the same
     * base awaits the first instead of starting another decode. On the reference phone the resumed
     * page was decoded twice at once on every open, identical page, size and viewport, which cost
     * ~150 ms of the tap-to-first-page budget; swiping back to a page also re-decoded its base.
     * Native decodes cannot be cancelled, so a duplicate is paid for in full.
     */
    private val bases = ConcurrentHashMap<BaseKey, Deferred<Bitmap?>>()

    private val openGeneration = AtomicInteger(0)
    private var openJob: Job? = null
    // Coalesces fling bursts into one Room write: cancel-and-relaunch around the upsert.
    private var pendingProgressWrite: Job? = null
    /** Last progress handed to the debounce, so onCleared can flush what it still owes. */
    private var pendingProgress: ReadingProgress? = null
    /**
     * Page the pager has settled on. Deliberately NOT in [ReaderUiState]: only the initial
     * pager position reads currentPage, so writing it per settle recomposed ReaderScreen,
     * Pages, the pager and every composed page for a value nothing looked at again.
     */
    private var settledPage: Int = 0

    /** The book page being read: where a reader rebuilt for a new page layout reopens. */
    val readingPage: Int get() = settledPage

    companion object {
        /** Resident decoded pages. ~12 covers viewport + prefetch without ballooning native heap. */
        const val MAX_RESIDENT_PAGES = 12

        /** Total resident encoded/decoded page byte budget (issue #18). */
        const val MAX_RESIDENT_BYTES_LOCAL = 32L * 1024 * 1024
        const val MAX_RESIDENT_BYTES_REMOTE = 20L * 1024 * 1024

        const val PREFETCH_DEPTH = 10

        /** Lower prefetch depth for remote archives so distant seeks do not flood the SMB link (#18/#24). */
        const val REMOTE_PREFETCH_DEPTH = 2

        /** Remote huge PDFs prefetch only the immediate next page so blocks don't thrash native LRU. */
        const val REMOTE_PDF_PREFETCH_DEPTH = 1
        private const val REMOTE_THUMB_CONCURRENCY = 1

        /** Base layers kept around the settled page: it and two either side, ~9 MB each here. */
        const val BASE_WINDOW = 2

        /** A fast fling settles dozens of pages; only the landing page should hit disk. */
        const val PROGRESS_DEBOUNCE_MS = 300L

        private const val BYTES_PER_MIB = 1024L * 1024
    }

    /**
     * Opens [uri], joining an in-flight open of the same Uri rather than restarting it.
     *
     * [password] is the encrypted-PDF or encrypted-archive retry: the prompt submits back through
     * this same function. Remote books never take the password path — [RemoteOpenResult.Ready]
     * carries a ComicSource, and a PDF is not one — so it reaches only the local open inside
     * [openAttempt].
     */
    @Suppress("CyclomaticComplexMethod", "LongMethod")
    fun open(uri: Uri, password: String? = null) {
        // Already open, and nothing else is in flight to contradict it: a genuine no-op. The
        // "nothing else in flight" half matters because a request to reopen the current book can
        // arrive while a DIFFERENT book's open is still running — rapid back-and-forth on the one
        // activity-scoped instance every book shares. openedUri/source are only written when an
        // open finishes, so both still describe the current book for that whole in-flight window;
        // without this check, reopening it here returned early having done nothing, leaving the
        // other book's job as the only thing still running and its result the one that would win.
        if (openedUri == uri.toString() && source != null && openJob?.isActive != true) return
        // The activity starts opening a launch Uri in onCreate, before the reader composes, and the
        // reader then asks for the same Uri. That second call must join the open in flight, not
        // cancel and restart it — a restart would throw away the head start it exists to give.
        // Password retries for the same Uri must never be swallowed by this join guard.
        if (password == null && openingUri == uri.toString() && openJob?.isActive == true) return
        openingUri = uri.toString()
        // Cancel any in-flight open so a rapid book switch cannot land stale state.
        openJob?.cancel()
        val generation = openGeneration.incrementAndGet()
        // Drop the previous book's decoded state now so tiles/pages cannot alias
        // across books while the new archive extracts. Prefetch drops first — its
        // in-flight decodes belong to the old book and must not land into the new one.
        prefetch.dropAll()
        // HIGH fix: maxPageBytes is a running-max-of-decoded-pages estimate for the
        // CURRENT book (its KDoc says "in this book"). It survived dropAll() across
        // book switches, so one double-page spread in book A permanently shrunk
        // prefetch depth in every book after. Reset it here alongside the other
        // per-book state so each book starts from the conservative seed and builds
        // its own estimate from its first decoded page.
        maxPageBytes.set(MemoryBudget.FLOOR_BYTES / PAGES_PER_BOOK_ESTIMATE)
        tileCache.clear()
        pageImages.values.forEach { runCatching { it.close() } }
        pageImages.clear()
        bases.clear()
        completedBases.clear()
        reopenBaseReady = false
        lastSavedSnapshot = null
        _reopenSnapshot.value = null
        _failedPages.value = emptySet()
        _failedPageReasons.value = emptyMap()
        _ui.value = ReaderUiState(loading = true)
        viewModelScope.launch(Dispatchers.IO) {
            val snap = runCatching { snapshots.loadForUri(uri.toString()) }.getOrNull()
            if (snap != null && generation == openGeneration.get() && !reopenBaseReady) {
                _reopenSnapshot.value = snap
            }
        }
        openJob = viewModelScope.launch {
            // Apply the user's cache-size setting before the book opens, and keep applying it
            // for the rest of this scope (see cacheSizeJob's own KDoc for why a mid-book change
            // still has to land).
            cacheSizeJob?.cancel()
            // viewModelScope as the receiver, not this launch: the collector never returns, and
            // as a child of the open it would keep the open job active forever — after which a
            // same-uri resubmission (the error screen's Retry, a password submit) mistakes
            // itself for a join of an open still in flight and is silently dropped.
            cacheSizeJob = viewModelScope.applyCacheSizePref(appPrefs, tileCache, totalRamBytes)

            when (val attempt = openAttempt(context, bookOpener, remoteBookOpener, uri, password)) {
                is OpenAttempt.Opened -> {
                    val source0 = attempt.source
                    val identity = attempt.identity
                    val remote = attempt.remote
                    val count = (source0 as? PdfDocument)?.pageCount
                        ?: (source0 as ComicSource).pages.size
                    if (generation != openGeneration.get()) {
                        closeSource(source0, remote)
                        return@launch
                    }
                    // Close the old source only now, immediately before replacing, so in-flight
                    // page decodes against it fail cleanly instead of racing a premature close.
                    val old = source
                    val oldWasRemote = sourceIsRemote
                    source = source0
                    sourceIsRemote = remote
                    // Closed now, but not rebuilt until first use (see ThumbPipelineHolder): its
                    // disk-journal reconciliation is a real cost that must not land before the
                    // state below, which gates the first page.
                    thumbs.reset()
                    openedUri = uri.toString()
                    bookId = identity
                    closeSource(old, oldWasRemote)
                    val resume = if (count > 0) {
                        runCatchingCancellable {
                            progressDao.recordOpened(bookId, count, System.currentTimeMillis()).pageIndex
                        }.getOrElse {
                            runCatchingCancellable { progressDao.get(bookId)?.pageIndex ?: 0 }.getOrDefault(0)
                        }
                    } else 0
                    if (remote) {
                        val historyBookId = bookId
                        val historyDisplayName = attempt.remoteDisplayName
                        val historySizeBytes = attempt.remoteSizeBytes
                        viewModelScope.launch(Dispatchers.IO) {
                            runCatching {
                                openedBooks?.recordRemoteHistory(
                                    uri, historyDisplayName, historySizeBytes, historyBookId, count,
                                )
                            }
                        }
                    }
                    // The previous book's settled page would otherwise stand in until the pager settles.
                    settledPage = resume.coerceIn(0, (count - 1).coerceAtLeast(0))
                    _ui.value = ReaderUiState(
                        loading = false,
                        title = bookOpener.titleOf(uri),
                        pageCount = count,
                        bookId = bookId,
                        currentPage = settledPage,
                        recoveryNotice = recoveryNoticeFor(context, source0),
                        isPdf = source0 is PdfDocument,
                    )
                    // After the state that gates the first page: contents are chrome, and a PDF
                    // outline is a JNI call whose cost must not land in the tap-to-first-page budget.
                    _toc.value = withContext(DecodeDispatchers.extract) { contentsOf(source0) }
                }
                is OpenAttempt.Show -> if (generation == openGeneration.get()) _ui.value = attempt.state
            }
        }
    }

    /**
     * Decoded page, cached. Called off the main thread by the reader.
     *
     * Staged across two pools: archive I/O on [DecodeDispatchers.extract], pixel decode on
     * [DecodeDispatchers.decode]. Only the byte[] crosses between them.
     */
    @Suppress("TooGenericExceptionCaught", "ReturnCount", "CyclomaticComplexMethod", "LongMethod")
    suspend fun pageImage(
        index: Int,
        catchOom: Boolean = true,
        preemptible: Boolean = false,
    ): PageImage? {
        val src = source ?: return null
        pageImages[index]?.let { return it }

        if (preemptible && sourceIsRemote && src is PdfDocument) {
            val staged = runInterruptible(DecodeDispatchers.extract) {
                src.prefetchPageAvailable(index)
            }
            if (!staged) return null
        }

        val maxAttempts = if (src is PdfDocument || sourceIsRemote) 2 else 1
        var attempt = 0
        var decoded: PageImage? = null
        while (attempt < maxAttempts && decoded == null) {
            attempt++
            try {
                decoded = if (src is PdfDocument) {
                    withContext(DecodeDispatchers.decode) { PdfPageImage.open(src, index) }
                } else {
                    // Claim first: bytes staged by the prefetch window came from ONE archive
                    // walk serving several pages, so using them is the entire point. Null means
                    // this page was not in the window, or the window could not serve it, and the
                    // per-page read below is the pre-existing behaviour.
                    val staged = prefetch.takeStagedBytes(index)
                    // Interruptible: a page of a solid archive still being decoded into the cache waits
                    // for the pass, and a page the reader has moved on from must not hold this thread.
                    val bytes = staged ?: runInterruptible(DecodeDispatchers.extract) {
                        (src as ComicSource).openPage(index).readBytes()
                    }
                    withContext(DecodeDispatchers.decode) { PageImage.from(bytes) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                if (attempt < maxAttempts && source === src) {
                    delay(TRANSIENT_PAGE_RETRY_MS)
                } else {
                    return recordPageFailure(index, e, sourceIsRemote, _failedPages, _failedPageReasons)
                }
            } catch (e: RuntimeException) {
                return recordPageFailure(index, e, sourceIsRemote, _failedPages, _failedPageReasons)
            } catch (e: OutOfMemoryError) {
                shedMemoryOnOom(pageImages, bases, tileCache, settledPage)
                if (!catchOom) throw e
                return recordPageFailure(index, e, sourceIsRemote, _failedPages, _failedPageReasons)
            }
        }
        val image = decoded ?: return null

        // Never cache poison: a decode with no dimensions is an unreadable page, not a page.
        if (image.width <= 0 || image.height <= 0) {
            runCatching { image.close() }
            return recordPageFailure(
                index,
                IOException("decoded page $index has no dimensions"),
                sourceIsRemote,
                _failedPages,
                _failedPageReasons,
            )
        }

        // Another coroutine may have decoded the same page concurrently; keep the winner and
        // close the loser rather than leaking its BitmapRegionDecoder.
        val prev = pageImages.putIfAbsent(index, image)
        return if (prev != null) {
            runCatching { image.close() }
            prev
        } else {
            val byteBudget = if (sourceIsRemote) {
                com.inkvault.model.RemotePerfRuntime.current.remotePageResidentBytes
            } else {
                MAX_RESIDENT_BYTES_LOCAL
            }
            evictFarPages(pageImages, settledPage, byteBudget)
            image
        }
    }

    /** Clears one cached page and its failure mark so the UI retry forces a fresh decode. */
    fun invalidatePage(index: Int) {
        pageImages.remove(index)?.let { runCatching { it.close() } }
        bases.keys.removeIf { it.page == index }
        completedBases.remove(index)
        _failedPages.value -= index
        _failedPageReasons.value -= index
    }

    /**
     * The page's base layer at [width]x[height], decoded once however many callers ask. The decode
     * runs in the ViewModel's scope, so a caller leaving composition does not waste a decode someone
     * else is about to await. A failed decode is not remembered, so a retry decodes again.
     */
    @Suppress("TooGenericExceptionCaught")
    suspend fun baseLayer(index: Int, image: PageImage, width: Int, height: Int): Bitmap? {
        val key = BaseKey(bookId, index, width, height)
        val remote = sourceIsRemote
        val src = source
        val decode = bases.computeIfAbsent(key) {
            viewModelScope.async(DecodeDispatchers.decode, start = CoroutineStart.LAZY) {
                decodeBaseWithRetry(
                    index = index,
                    image = image,
                    width = width,
                    height = height,
                    retryOnFailure = image is PdfPageImage || remote,
                    stillOpen = { source === src },
                    onFailed = { cause ->
                        if (source === src) {
                            recordPageFailure(index, cause, remote, _failedPages, _failedPageReasons)
                        }
                    },
                )
            }
        }
        val bitmap = decode.await()
        if (bitmap == null) {
            bases.remove(key, decode)
        } else {
            // Keep only the settled page's neighbourhood, and only this size for the page just
            // decoded (see baseKeysToKeep): BaseKey carries width and height, and a page resized
            // more than once while still in the window — a multi-window drag, a foldable
            // fold/unfold, a rotation — must not keep one ~9 MB bitmap per size it was ever
            // measured at.
            val keep = baseKeysToKeep(bases.keys, settledPage, BASE_WINDOW, key)
            bases.keys.retainAll(keep)
            completedBases[index] = bitmap
            val keepPages = keep.mapTo(HashSet()) { it.page }
            completedBases.keys.retainAll(keepPages)
            if (index == settledPage && bookId.isNotEmpty()) {
                persistSnapshotAsync(bookId, index, openedUri, bitmap)
            }
        }
        return bitmap
    }

    /**
     * Cancels the password prompt: a choice to leave, not a failed open. The state is reset clean
     * (no error, nothing to retry) and [leave] fires once so the host goes back.
     *
     * The guard is the whole point: a submit already in flight has cleared the prompt for a
     * loading state, and leaving over it would abandon an open still running. A member (rather
     * than top-level like [openAttempt]) because only the class may write its own state — the room
     * for it comes from [evictFarPages] moving the other way.
     */
    /** Loads a cached disk snapshot for ([bookId], [pageIndex]), reusing any in-memory reopen hit (#62). */
    suspend fun loadSnapshot(bookId: String, pageIndex: Int): Bitmap? {
        val current = _reopenSnapshot.value
        if (current != null && current.bookId == bookId && current.pageIndex == pageIndex) {
            return current.bitmap
        }
        return withContext(Dispatchers.IO) {
            runCatching { snapshots.load(bookId, pageIndex) }.getOrNull()
        }
    }

    /** Releases the in-memory reopen snapshot once the live base layer has painted (#62). */
    fun clearReopenSnapshot() {
        reopenBaseReady = true
        _reopenSnapshot.value = null
    }

    private fun persistSnapshotAsync(id: String, pageIndex: Int, uri: String, bitmap: Bitmap) {
        if (lastSavedSnapshot == (id to pageIndex)) return
        lastSavedSnapshot = id to pageIndex
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { snapshots.save(id, pageIndex, uri, bitmap) }
        }
    }

    fun cancelPasswordPrompt() {
        if (_ui.value.passwordRequired) {
            _ui.value = ReaderUiState()
            _leave.trySend(Unit)
        }
    }

    /**
     * Releases the active book, cancels any in-flight open/render/prefetch work without blocking
     * the main thread, and purges resident caches (#55, #56).
     *
     * Because [ReaderViewModel] is scoped to the host Activity, closing the reader overlay does
     * not trigger [onCleared]; the host calls this immediately on exit so native PDFium handles
     * and remote SMB streams are torn down off-thread instead of leaking or blocking Back.
     */
    fun closeBook() {
        openGeneration.incrementAndGet()
        openJob?.cancel()
        openJob = null
        pendingProgressWrite?.cancel()
        pendingProgressWrite = null
        pendingProgress?.let { progress ->
            pendingProgress = null
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                runCatching { progressDao.upsert(progress) }
            }
        }
        val exitBookId = bookId
        val exitPage = settledPage
        val exitUri = openedUri
        val exitBitmap = if (exitBookId.isNotEmpty() && lastSavedSnapshot != (exitBookId to exitPage)) {
            completedBases[exitPage]
        } else null
        if (exitBitmap != null && !exitBitmap.isRecycled) {
            lastSavedSnapshot = exitBookId to exitPage
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                runCatching { snapshots.save(exitBookId, exitPage, exitUri, exitBitmap) }
            }
        }
        reopenBaseReady = true
        _reopenSnapshot.value = null
        lastSavedSnapshot = null
        completedBases.clear()
        prefetch.dropAll()
        bases.values.forEach { it.cancel() }
        bases.clear()
        pageImages.values.forEach { runCatching { it.close() } }
        pageImages.clear()
        tileCache.clear()
        thumbs.reset()
        maxPageBytes.set(MemoryBudget.FLOOR_BYTES / PAGES_PER_BOOK_ESTIMATE)
        openedUri = ""
        openingUri = ""
        bookId = ""
        settledPage = 0
        _toc.value = emptyList()
        _failedPages.value = emptySet()
        _failedPageReasons.value = emptyMap()
        _ui.value = ReaderUiState()
        val closing = source
        source = null
        sourceIsRemote = false
        (closing as? RenderedPageSource)?.cancelPending()
        if (closing != null) {
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                withContext(NonCancellable) { runCatching { closing.close() } }
            }
        }
    }

    fun onPageChanged(index: Int) {
        if (index == settledPage) return
        settledPage = index
        reopenBaseReady = true
        _reopenSnapshot.value = null
        if (bookId.isNotEmpty()) {
            completedBases[index]?.let { ready ->
                persistSnapshotAsync(bookId, index, openedUri, ready)
            }
        }
        // Prefetch reacts to the settle: cancels behind-work on a reversal, plans the
        // window ahead in the reading direction, inside the shared budget.
        val prefetchDepth = when {
            sourceIsRemote && source is PdfDocument -> REMOTE_PDF_PREFETCH_DEPTH
            sourceIsRemote -> REMOTE_PREFETCH_DEPTH
            else -> PREFETCH_DEPTH
        }
        prefetch.onSettled(
            page = index,
            pageCount = _ui.value.pageCount,
            layout = readerPrefs.value.pageLayout,
            depth = prefetchDepth,
        )
        val id = bookId
        // Capture before launching: a book switch mid-write must not persist the new
        // book's index against the old count (or vice versa).
        val count = _ui.value.pageCount
        if (id.isEmpty()) return
        pendingProgressWrite?.cancel()
        val progress = ReadingProgress(
            bookId = id,
            pageIndex = index,
            pageCount = count,
            // Every row carries its own timestamp: §5.5 sync is last-write-wins.
            updatedAt = System.currentTimeMillis(),
        )
        pendingProgress = progress
        // Reading history (stats: pages per day, streaks, time read) — one row per settled page.
        history?.let { log ->
            viewModelScope.launch(Dispatchers.IO) {
                runCatching { log.record(listOf(PageSettled(id, index, progress.updatedAt))) }
            }
        }
        pendingProgressWrite = viewModelScope.launch {
            delay(PROGRESS_DEBOUNCE_MS)
            progressDao.upsert(progress)
            pendingProgress = null
        }
    }

    override fun onCleared() {
        closeBook()
        super.onCleared()
    }

    /**
     * One page thumbnail, for the chrome's strip (§5.2).
     *
     * An archive goes through [ThumbnailPipeline], which caches to disk, so reopening a book does
     * not re-extract 45 pages. A PDF has no encoded bytes to cache, so PDFium renders the page
     * small, which is already cheap.
     */
    suspend fun thumbnail(index: Int, width: Int): Bitmap? {
        val src = source ?: return null
        return runCatching {
            if (src is PdfDocument) {
                withContext(DecodeDispatchers.decode) {
                    PdfPageImage.open(src, index).decodeBase(width, width * THUMB_HEIGHT_LIMIT)
                }
            } else {
                val concurrency = if (sourceIsRemote) {
                    REMOTE_THUMB_CONCURRENCY
                } else {
                    com.inkvault.core.thumbnails.ThumbnailPipeline.MAX_CONCURRENT_LOADS
                }
                thumbs.get(concurrency).load(
                    src as ComicSource,
                    ThumbRequest(bookId, index, ThumbRequest.snapWidth(width)),
                )
            }
        }.getOrNull()
    }

    /**
     * Writes the page to Pictures/Absolutex (§5.2) and returns its Uri, or null if it could not be
     * written. An archive page is exported byte for byte: re-encoding a scan to export it would
     * lose quality for nothing. A PDF page has no bytes of its own, so it is rendered and encoded.
     */
    /** Records the currently opened external local file into the library so it appears in Documents/Recent (#39). */
    fun addCurrentToLibrary(uri: Uri) {
        val name = _ui.value.title.ifBlank { uri.lastPathSegment.orEmpty() }
        val fileName = if ('.' in name) name else if (_ui.value.isPdf) "$name.pdf" else name
        viewModelScope.launch {
            openedBooks?.record(uri.toString(), fileName, null)
        }
    }

    /** Renders [index] and stores it as this book's cached cover thumbnail (#38). */
    suspend fun setPageAsCover(index: Int): Boolean {
        val bookId = _ui.value.bookId
        if (bookId.isEmpty()) return false
        val bmp = thumbnail(index, 384) ?: return false
        return withContext(Dispatchers.IO) {
            runCatching {
                val dir = java.io.File(context.cacheDir, "custom_covers").apply { mkdirs() }
                val out = java.io.File(dir, "${bookId.hashCode().toUInt().toString(16)}.jpg")
                out.outputStream().use { stream ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, COVER_JPEG_QUALITY, stream)
                }
                true
            }.getOrDefault(false)
        }
    }

    suspend fun exportPage(index: Int): Uri? {
        val src = source ?: return null
        val title = _ui.value.title
        return runCatching {
            if (src is PdfDocument) {
                // Its own dispatcher, not extract's (see DecodeDispatchers.export): a
                // full-resolution render (up to EXPORT_MAX_EDGE, already the bound export needs —
                // PageImage.fitInside never renders larger than that box) can run for hundreds of
                // milliseconds, and extract's pool is what archive prefetch needs free while a book
                // is open. The size bound was already sensible; what moved is where the render runs.
                withContext(DecodeDispatchers.export) {
                    val page = PdfPageImage.open(src, index)
                    context.exportPageBitmap(title, index, page.decodeBase(EXPORT_MAX_EDGE, EXPORT_MAX_EDGE))
                }
            } else {
                withContext(DecodeDispatchers.extract) {
                    val source1 = src as ComicSource
                    val bytes = source1.openPage(index).use { it.readBytes() }
                    context.exportPageBytes(title, index, source1.pages[index].entryName, bytes)
                }
            }
        }.onFailure { Log.e(TAG, "export failed", it) }.getOrNull()
    }

    /** Halves the tile budget on memory pressure; called from MainActivity's callbacks. */
    fun onTrimMemory(level: Int) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            tileCache.trimToSize(tileCache.maxBytes() / 2)
            // Under memory pressure only the settled page is worth keeping at all, and only at
            // one size: keeping every size it had ever been measured at (the same unbounded shape
            // baseLayer's own eviction used to have) would defeat the trim it's supposed to do.
            val keepSize = bases.keys.firstOrNull { it.page == settledPage }
            bases.keys.retainAll(setOfNotNull(keepSize))
        }
    }
}

/**
 * The user's cache-size choice in bytes, clamped to the user-facing bounds: the floor is
 * [AppPrefs.MIN_CACHE_MIB] (deliberately ~two flagship pages, see its KDoc), NOT
 * [MemoryBudget.FLOOR_BYTES], which bounds the RAM-derived default rather than a value
 * the user picked. The ceiling stays MemoryBudget's.
 */
private fun userCacheBytes(mib: Int, totalRamBytes: Long): Long =
    (mib.toLong() * BYTES_PER_MIB).coerceIn(
        AppPrefs.MIN_CACHE_MIB.toLong() * BYTES_PER_MIB,
        MemoryBudget.maxSafeCacheBytes(totalRamBytes),
    )

private const val BYTES_PER_MIB = 1024L * 1024

/**
 * Applies the user's [appPrefs] cache-size setting to [tileCache] once, then launches (and
 * returns) a collector that keeps applying it for the rest of [this] scope's life, so a
 * mid-book change to the setting still resizes the live cache.
 *
 * Top-level, not a member of [ReaderViewModel]: the class is already at detekt's function-count
 * ceiling, and this needs nothing from it but its parameters.
 */
private suspend fun CoroutineScope.applyCacheSizePref(
    appPrefs: AppPrefsSource,
    tileCache: TileCache,
    totalRamBytes: Long,
): Job {
    tileCache.resize(userCacheBytes(appPrefs.currentAppPrefs().cacheSizeMiB, totalRamBytes))
    return launch {
        appPrefs.appPrefs
            .map { it.cacheSizeMiB }
            .distinctUntilChanged()
            .collect { mib -> tileCache.resize(userCacheBytes(mib, totalRamBytes)) }
    }
}

/**
 * Opens an `inkvault-remote://` [uri] through [opener] and reshapes the result to the same
 * (source, identity) pair [BookOpener.open] returns, so everything after the branch in
 * [ReaderViewModel.open] — generation check, close-the-superseded-source, identity, count —
 * needs no idea which path it came from. [RemoteOpenResult.Ready.identity] is already
 * `BookIdentity.of(displayName, sizeBytes)` ([CoreComicSource.open] builds it): sizeBytes is the
 * transport's own [RangeTransport.sizeBytes][com.inkvault.remote.core.RangeTransport], read
 * once to seek the ZIP central directory, so identity costs no extra round trip.
 *
 * A format streaming can't serve ([RemoteOpenResult.DownloadRequired]) becomes an IOException,
 * same generic error path as a transport failure — its reason names a container format, never a
 * host or path, so it is as safe to log as any other detail.
 *
 * Top-level, not a member of [ReaderViewModel]: the class is already at detekt's function-count
 * ceiling, and this needs nothing from it but [opener] and [uri].
 */
/**
 * The payload-recovery notice for a freshly opened source, or null when it reported none.
 *
 * Top-level, like [closeSource] below, and for the same reason: inlined at the call site the
 * safe cast and the null-chain cost a branch each in `open`, which detekt's cyclomatic limit has
 * no room for — and as a member it would put the class over its function limit. Both limits are
 * right; `open` is already the longest decision path in this file.
 */
private fun recoveryNoticeFor(context: Context, source: Closeable): String? =
    (source as? ComicSource)?.pageReadability?.let { context.recoveryNotice(it) }

/**
 * Closes a book source without ever blocking Main.
 *
 * A remote close is network I/O (see [sourceIsRemote]), so it goes to the pool the
 * transports already block on; a local close stays inline, because moving a PDF close to
 * another thread would race in-flight renders for no benefit. NonCancellable: a cancelled
 * or superseded open must still close what it opened.
 */
private suspend fun closeSource(handle: Closeable?, remote: Boolean) {
    if (handle == null) return
    if (remote) {
        withContext(NonCancellable + DecodeDispatchers.extract) { runCatching { handle.close() } }
    } else {
        runCatching { handle.close() }
    }
}

private data class RemoteOpened(
    val handle: Closeable,
    val identity: String,
    val displayName: String,
    val sizeBytes: Long,
)

private suspend fun openRemote(
    opener: RemoteBookOpener,
    uri: Uri,
    password: String?,
): RemoteOpened =
    when (val result = opener.open(uri.toString())) {
        is RemoteOpenResult.Ready -> RemoteOpened(result.source, result.identity, result.displayName, result.sizeBytes)
        is RemoteOpenResult.ReadyPdf -> {
            try {
                // Bypass SeekableReader's 16 MiB JVM BlockCache: pdfium_jni.c owns the 32–128 MiB
                // native 256 KiB-aligned block cache and coalesces runs up to 4 MiB, so routing
                // directly to RangeTransport eliminates redundant 4 MB copies and LOS GC churn.
                val doc = withContext(DecodeDispatchers.extract) {
                    PdfDocument.open(
                        reader = PdfBlockReader { offset, length -> result.transport.readAt(offset, length) },
                        sizeBytes = result.sizeBytes,
                        backing = result,
                        password = password,
                    )
                }
                RemoteOpened(doc, result.identity, result.displayName, result.sizeBytes)
            } catch (t: Throwable) {
                withContext(NonCancellable + DecodeDispatchers.extract) {
                    runCatching { result.close() }
                }
                throw t
            }
        }
        // ponytail: reflowable text EPUB handoff into local L2 cache + TextEpubReader lands with
        // M3a offline copy routing; close the transport cleanly here so no SMB handle leaks.
        is RemoteOpenResult.ReadyTextEpub -> {
            withContext(NonCancellable + DecodeDispatchers.extract) {
                runCatching { result.close() }
            }
            throw IOException("reflowable text EPUB requires cached handoff: ${result.displayName}")
        }
        is RemoteOpenResult.DownloadRequired -> throw IOException(result.reason)
    }

/**
 * What one attempt to open a book produced. Success carries the handle; every other outcome
 * already knows the exact UI state it shows, so [ReaderViewModel.open] stays a straight switch
 * rather than re-branching on exception types it just caught.
 */
private sealed interface OpenAttempt {
    data class Opened(
        val source: Closeable,
        val identity: String,
        val remote: Boolean,
        val remoteDisplayName: String? = null,
        val remoteSizeBytes: Long? = null,
    ) : OpenAttempt
    data class Show(val state: ReaderUiState) : OpenAttempt
}

/**
 * Tries the open behind [uri] and maps every outcome but success to its end state.
 *
 * Top-level, like [closeSource]: inlined, the three catches and the state-building would put
 * `open` over detekt's complexity and length limits, and as a member they would put the class
 * over its function limit. Both limits are right; `open` is already the longest decision path
 * in this file.
 *
 * Throwable on purpose: any failure to open a book must reach the user as one generic message,
 * and the detail is logged. Narrowing would let an unlisted failure crash instead.
 *
 * A wrong or absent PDF password is not that generic failure: it returns the prompt state, with
 * [ReaderUiState.passwordIncorrect] set exactly when a non-null password was refused. The
 * password itself is never stored — it arrives here as an argument and goes no further.
 */
@Suppress("TooGenericExceptionCaught")
private suspend fun openAttempt(
    context: Context,
    bookOpener: BookOpener,
    remoteBookOpener: RemoteBookOpener,
    uri: Uri,
    password: String?,
): OpenAttempt {
    val remote = uri.scheme == REMOTE_URI_SCHEME
    val generic = ReaderUiState(
        loading = false,
        error = context.getString(R.string.reader_open_failed),
    )
    return try {
        if (remote) {
            val opened = openRemote(remoteBookOpener, uri, password)
            OpenAttempt.Opened(
                source = opened.handle,
                identity = opened.identity,
                remote = true,
                remoteDisplayName = opened.displayName,
                remoteSizeBytes = opened.sizeBytes,
            )
        } else {
            val (source, identity) = withContext(NonCancellable) { bookOpener.open(uri, password) }
            OpenAttempt.Opened(source, identity, remote = false)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: ReflowableEpubException) {
        Log.i(TAG, "text EPUB; opening in the text reader", e)
        OpenAttempt.Show(ReaderUiState(loading = false, textEpub = true, title = bookOpener.titleOf(uri)))
    } catch (e: PdfPasswordException) {
        // An encrypted PDF, with no password offered or the wrong one: prompt rather
        // than fail. The generic error rides along under the prompt; cancelling clears it
        // and leaves the reader rather than stranding the user on that failure.
        Log.e(TAG, "open needs password", e)
        OpenAttempt.Show(generic.copy(passwordRequired = true, passwordIncorrect = password != null))
    } catch (e: ArchivePasswordException) {
        archivePasswordAttempt(context, e, password, generic)
    } catch (t: Throwable) {
        // Generic UI string: t.message can embed the raw Uri or an archive entry name.
        // The detail goes to logcat only.
        Log.e(TAG, "open failed", t)
        val kind = if (remote) classifyRemoteError(t) else null
        OpenAttempt.Show(generic.copy(remoteErrorKind = kind))
    }
}

/**
 * The end state for an archive that would not open for want of, or in spite of, a password.
 *
 * Required and wrong reuse the PDF prompt: [ReaderUiState.passwordIncorrect] is set when the
 * archive said "wrong password", or when a non-null password was offered and it still asked for
 * one. Unsupported encryption is terminal — no prompt, since no password can help — and says so.
 * Only the exception's class is logged: its message is native text this file does not control,
 * and neither it nor [password] belongs in a log line.
 */
private fun archivePasswordAttempt(
    context: Context,
    e: ArchivePasswordException,
    password: String?,
    generic: ReaderUiState,
): OpenAttempt.Show {
    Log.i(TAG, "archive password: ${e.javaClass.simpleName}")
    return OpenAttempt.Show(
        if (e is UnsupportedEncryptionException) {
            generic.copy(error = context.getString(R.string.reader_open_unsupported_encryption))
        } else {
            generic.copy(passwordRequired = true, passwordIncorrect = password != null || e is WrongPasswordException)
        },
    )
}

/**
 * Keeps only a sliding window around the current page; closes evicted pages.
 *
 * Top-level, like [closeSource]: it needs nothing but its two parameters, and as a member it
 * would put `ReaderViewModel` over detekt's function-count ceiling — the room the password
 * prompt's [cancelPasswordPrompt][ReaderViewModel.cancelPasswordPrompt] member needed.
 */
internal fun evictFarPages(
    pages: ConcurrentHashMap<Int, PageImage>,
    center: Int,
    maxResidentBytes: Long = ReaderViewModel.MAX_RESIDENT_BYTES_LOCAL,
) {
    while (pages.size > 1 && needsEviction(pages, maxResidentBytes)) {
        val farthest = pages.keys
            .filter { it != center }
            .maxByOrNull { kotlin.math.abs(it - center) }
            ?: break
        pages.remove(farthest)?.let { runCatching { it.close() } }
    }
}

private fun shedMemoryOnOom(
    pages: ConcurrentHashMap<Int, PageImage>,
    bases: ConcurrentHashMap<BaseKey, Deferred<Bitmap?>>,
    tileCache: com.inkvault.core.decode.TileCache,
    settledPage: Int,
) {
    for (key in pages.keys.toList()) {
        if (key != settledPage) {
            pages.remove(key)?.let { runCatching { it.close() } }
        }
    }
    bases.keys.removeIf { it.page != settledPage }
    tileCache.clear()
}


/**
 * Fetches a contiguous run of pages' compressed bytes in one archive walk.
 *
 * Null whenever the source cannot batch — a PDF (rendered, nothing to extract), a
 * folder, a remote source, or no source at all — and null again on any failure, so the
 * prefetch is a pure optimisation that can never fail a page. A page that comes back
 * unreadable is left out of the map rather than mapped to null, which is why
 * [com.inkvault.core.decode.PrefetchEngine] treats a short map as "no prefetch" and
 * lets each page read itself.
 *
 * Top-level rather than a member because it needs nothing but its arguments, and
 * [ReaderViewModel] was already a function over detekt's limit.
 *
 * @param requested appended with each window asked for, and @param consulted with the
 *   source actually looked at. Both recorded HERE rather than at the call site on
 *   purpose: a recording beside the call still fires when the call is replaced with a
 *   literal null, so it cannot catch an unwired batch path.
 */
private suspend fun batchPageBytes(
    source: Closeable?,
    pages: List<Int>,
    requested: MutableList<List<Int>>,
    consulted: MutableList<Any?>,
): Map<Int, ByteArray?>? {
    requested += pages
    consulted += source
    return when (source) {
        is com.inkvault.source.pdf.RenderedPageSource -> {
            // Issue #49: warm only the immediate next remote PDF page's SMB blocks in the bounded
            // native LRU cache outside g_pdfium; yields immediately when a visible render waits.
            runInterruptible(DecodeDispatchers.extract) {
                pages.take(PDF_PREFETCH_PAGES).forEach { page ->
                    if (Thread.currentThread().isInterrupted) return@runInterruptible
                    runCatching { source.prefetchPage(page) }
                }
            }
            null
        }
        is LibArchiveSource -> runInterruptible(DecodeDispatchers.extract) {
            runCatching {
                source.openPages(pages).mapIndexedNotNull { i, stream ->
                    // readBytes on a ByteArrayInputStream, but the contract is a generic
                    // InputStream and a source could return a slower one.
                    val bytes = stream?.use { it.readBytes() }
                    if (bytes != null) pages[i] to bytes else null
                }.toMap()
            }.getOrNull()
        }
        else -> null
    }
}

/**
 * The open book's contents: a PDF's own outline, or the folders an archive's pages sit in. A
 * book with neither returns nothing, and the reader shows no contents button.
 */
private fun contentsOf(source: Closeable): List<TocEntry> = runCatching {
    if (source is PdfDocument) {
        source.outline().map { TocEntry(it.title, it.pageIndex, it.depth) }
    } else {
        Toc.fromEntryNames((source as ComicSource).pages.map { it.entryName })
    }
}.getOrDefault(emptyList())


private const val COVER_JPEG_QUALITY = 90
private const val PDF_PREFETCH_PAGES = 1
