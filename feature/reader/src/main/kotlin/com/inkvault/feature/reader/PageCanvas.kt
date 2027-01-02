package com.inkvault.feature.reader

import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import com.inkvault.core.ui.Motion
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animate
import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Rect
import android.os.Trace
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import com.inkvault.core.decode.DecodeDispatchers
import com.inkvault.core.decode.PageImage
import com.inkvault.core.decode.TileCache
import com.inkvault.core.decode.TileGrid
import com.inkvault.core.decode.TileKey
import com.inkvault.core.gpu.ColourParams
import com.inkvault.core.gpu.ColourPipeline
import com.inkvault.core.gpu.CropMath
import com.inkvault.core.gpu.CropRect
import com.inkvault.core.gpu.Upscaler
import com.inkvault.model.FitGeometry
import com.inkvault.model.FitMode
import com.inkvault.model.TapGrid
import com.inkvault.model.TapZone
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

private const val MAX_SCALE = 16f
private const val MIN_SCALE = 1f
/** Below this, the base layer already exceeds display density and tiles would add nothing. */
private const val TILE_THRESHOLD = 1.2f
/** Above this zoom the page owns every drag and the pager is locked; a hair above 1 absorbs float noise. */
private const val ZOOM_LOCK_THRESHOLD = 1.02f

/** Double-tap zoom from fit: large enough to read small lettering, small enough to keep context. */
private const val DOUBLE_TAP_SCALE = 2.5f

/** Long enough to read as a zoom, short enough never to feel like waiting. */
private const val DOUBLE_TAP_MS = 250

/** Zoom quantisation for the tile-fetch trigger: quarter steps of scale. */
private const val ZOOM_BUCKETS_PER_UNIT = 4

/** Tiles decoded per batch, so the nearest ones land before the whole ring is done. */
private const val TILE_FETCH_CHUNK = 4

/**
 * Larger output tile edge for PDF pages (1024x1024 = 1 MP, matching PdfPageImage.MAX_TILE_PIXELS).
 * Cuts serialized PDFium FPDF_RenderPageBitmap calls per screen by ~2.6x during 2D zoom/pan.
 */
private const val PDF_TILE_SIZE = 1024

/** Sentinel column index in [TileKey] distinguishing full-width PDF strip bands from 2D tiles. */
private const val STRIP_BAND_COL = -1
private const val MAX_STRIP_BAND_WIDTH = 2048
private const val MAX_STRIP_BAND_PIXELS = 1536 * 1024
private const val MIN_STRIP_BAND_HEIGHT = 512
private const val MAX_STRIP_BAND_HEIGHT = 1088
private const val STRIP_PREFETCH_SCREENS = 2
private const val TALL_WEBTOON_ASPECT = 3
private const val DEFER_BASE_FALLBACK_MS = 1200L

private fun stripBandHeight(renderWidth: Int): Int =
    (MAX_STRIP_BAND_PIXELS / renderWidth.coerceAtLeast(1))
        .coerceIn(MIN_STRIP_BAND_HEIGHT, MAX_STRIP_BAND_HEIGHT)

private fun useStripBands(
    isStrip: Boolean,
    isPdf: Boolean,
    hasCrop: Boolean,
    scale: Float,
    drawWInt: Int,
): Boolean = isStrip && isPdf && !hasCrop && scale <= ZOOM_LOCK_THRESHOLD && drawWInt in 1..MAX_STRIP_BAND_WIDTH

/** Delay before showing an in-page spinner so cached/fast pages never flash a loader (#57). */
private const val SPINNER_DELAY_MS = 250L

/** Stroke width (dp) for the delayed in-page loading spinner (#57). */
private const val SPINNER_STROKE_DP = 2.5f
/** Duration (ms) for crossfading from a disk-cached reopen snapshot to the live base layer (#62). */
private const val BASE_CROSSFADE_MS = 180
private const val FULL_ALPHA = 255
/** Safety ceiling below Android RecordingCanvas's 100 MiB throwIfCannotDraw hard limit. */
private const val MAX_CANVAS_BITMAP_BYTES = 90 * 1024 * 1024

private fun Bitmap.isSafeToDraw(): Boolean =
    !isRecycled && allocationByteCount <= MAX_CANVAS_BITMAP_BYTES

private fun floorDiv(a: Int, b: Int): Int = if (a >= 0) a / b else -(((-a) + b - 1) / b)

/**
 * Draws one page: a resident low-res base layer with high-res tiles streamed over the viewport.
 *
 * Three decisions carry the 8.3 ms budget here:
 *
 * 1. Pan/zoom state is read ONLY inside the Canvas draw lambda. Compose then invalidates the
 *    draw phase alone — composition and layout are skipped entirely on every gesture frame.
 *    Reading these values in the composable body instead would recompose the whole subtree per
 *    frame and blow the budget on its own.
 * 2. Rect and Paint are hoisted with remember and mutated in place. Allocating per tile per
 *    frame is exactly the garbage the brief forbids in the scroll hot path.
 * 3. Tiles are drawn through nativeCanvas.drawBitmap, which accepts hardware bitmaps directly
 *    with no readback. That is what lets colour correction stay a draw-time shader later.
 * 4. Colour correction (§4) is a RuntimeShader on the tile Paint, fed by one BitmapShader per
 *    bitmap — never a RenderEffect on the page layer, which would force the layer's contents
 *    through a separate offscreen pass. At neutral ([ColourParams.isNeutral]) the shader path
 *    is not entered at all: the draw calls below are the pre-shader ones, so correction off
 *    costs nothing by construction.
 * 5. Border crop (§4) is decided before the first paint and threaded as geometry, not pixels:
 *    every fit, clamp, fetch and draw computation below asks contentW/H (the cropped size),
 *    so a cropped page behaves like a smaller page everywhere and layout never snaps. Tiles
 *    are intersected with the crop per draw; the base layer draws its crop region.
 */
@Composable
fun PageCanvas(
    page: PageImage,
    pageIndex: Int,
    bookId: String,
    cache: TileCache,
    modifier: Modifier = Modifier,
    fitMode: FitMode = FitMode.FIT_SCREEN,
    /** Where an overflowing page starts: its right edge for a right-to-left book. */
    rightToLeft: Boolean = false,
    /** The tapped zone of §5.2's 3x3 grid, already mirrored for a right-to-left book. */
    onTapZone: (TapZone) -> Unit = {},
    onLongPressPage: ((Int) -> Unit)? = null,
    /**
     * The base layer is decoded and the next frame paints it. This is what "first page rendered"
     * means for §3's budget — the page object existing is not the same as pixels.
     */
    onBaseReady: () -> Unit = {},
    /**
     * Supplies the base layer at a size. The reader passes one that shares a decode per page and
     * size; the default decodes directly, for previews and tests.
     */
    /** Zoom factors from the keyboard or gamepad (§5.3), applied about the screen centre. */
    zoomSteps: Flow<Float>? = null,
    baseLayer: suspend (width: Int, height: Int) -> Bitmap? = { w, h ->
        withContext(DecodeDispatchers.decode) { runCatching { page.decodeBase(w, h) }.getOrNull() }
    },
    /** The pager's axis. A page that can scroll along it must own drags on it. */
    pagerVertical: Boolean = false,
    /**
     * True while the pager must stay off this page's drags: the page is zoomed, or overflows along
     * the pager's axis. Consuming a drag here does not stop the pager — it starts dragging before
     * this node decides — so the pager has to be switched off instead. Reported on change only.
     */
    onPagerLockChanged: (Boolean) -> Unit = {},
    /**
     * A swipe along the pager's axis that the page cannot absorb while the pager is locked, which is
     * the only way such a page turns. `forward` is the finger moving left (or up).
     */
    onEdgeSwipe: (forward: Boolean) -> Unit = {},
    /** Which half of a two-page spread this page fills, if any. */
    spreadSide: SpreadSide = SpreadSide.NONE,
    /**
     * Draw-time colour correction (§4), as snapshot state. The draw lambda reads `.value` in the
     * draw scope, so a slider drag repaints at 120 fps with no recomposition of the page — the
     * same reason pan/zoom state lives in draw-observed state above. Null (the default) is
     * neutral: the draw calls below are then exactly the pre-shader ones.
     */
    colour: State<ColourParams>? = null,
    /**
     * Resampling for draws above base resolution (§4, milestone 3): PLATFORM is the hardware
     * bilinear tap, MITCHELL/LANCZOS are kernel shaders applied only when the page is at rest
     * (see gestureActive below). A plain param, not draw-observed state: switches are rare
     * settings edits, not 120 fps drags, so one recomposition per switch is the right trade.
     */
    upscaler: Upscaler = Upscaler.PLATFORM,
    /**
     * Smart border crop (§4, milestone 4): uniform scan margins are detected on a thumbnail
     * before the first paint and the page draws cropped. True by default; a plain param like
     * `upscaler` — toggles are rare settings edits, and toggling reloads the base layer anyway.
     * The host passes `RenderingPrefs.cropEnabled` through `cropApplies` (CropPolicy.kt).
     */
    cropEnabled: Boolean = true,
    /**
     * The automatic background is on. With crop off the page's edge colour is still sampled from
     * the whole page (no crop, nothing trimmed) so Match background works without Trim margins;
     * with crop on the colour comes off the crop thumbnail either way. Off, with crop off too, no
     * thumbnail is decoded.
     */
    autoBackground: Boolean = false,
    /**
     * Fires once when the border crop is decided (or confirmed absent). Passes the [CropRect] the
     * page draws at, or null when uncropped / crop disabled. Lets a host re-size the page to the
     * cropped aspect so a cropped page leaves no clip or gap in a continuous strip.
     */
    onCropDecided: ((CropRect?) -> Unit)? = null,
    /**
     * Fires once per page load with the mean edge colour of the crop thumbnail (§4, §5.2,
     * milestone 5) — the crop's own border when a crop was detected, the whole thumbnail
     * otherwise. Piggybacks the M4 crop thumbnail this page already decodes: zero extra work
     * when a crop is active. Fires before the crop decision lands (same effect, computed first),
     * so the next page's colour is known before it settles. No report on a failed decode: the
     * caller keeps its last colour rather than flashing to black. Reports whenever crop is on, and
     * with crop off when [autoBackground] is on (whole-page edge sample, no crop) — the reader
     * (ReaderScreen) decides whether to animate off it, gated on RenderingPrefs.autoBackground.
     */
    onBackgroundColour: (Color) -> Unit = {},
    /**
     * In a continuous strip the strip zooms, not the page: a double-tap is handed to it, in
     * window coordinates, instead of zooming this page alone. Null in the pager.
     */
    onDoubleTapInWindow: ((Offset) -> Unit)? = null,
    /** Likewise a single tap, so the strip judges tap zones against the screen. */
    onTapInWindow: ((Offset) -> Unit)? = null,
    /**
     * Caps the base layer's width, in pixels. A zoomed strip lays pages out wider than the
     * screen, and without this each would decode a base the size of the zoomed page; capped,
     * the base stays near screen size and tiles supply the detail.
     */
    maxBaseWidth: Int? = null,
    lockedScale: Float? = null,
    onScaleSettled: ((Float) -> Unit)? = null,
    placeholder: Bitmap? = null,
    isOffscreen: Boolean = false,
) {
    var scale by remember(pageIndex) {
        mutableFloatStateOf(lockedScale?.coerceIn(MIN_SCALE, MAX_SCALE) ?: 1f)
    }
    LaunchedEffect(lockedScale, pageIndex) {
        if (lockedScale != null) {
            scale = lockedScale.coerceIn(MIN_SCALE, MAX_SCALE)
        }
    }
    val onScaleSettledNow by rememberUpdatedState(onScaleSettled)
    LaunchedEffect(pageIndex) {
        snapshotFlow { scale }.collect { currentScale ->
            onScaleSettledNow?.invoke(currentScale)
        }
    }
    // Not state: read only when a double-tap is handed on, and written on every placement.
    val placed = remember { arrayOfNulls<LayoutCoordinates>(1) }
    var offsetX by remember(pageIndex) { mutableFloatStateOf(0f) }
    var offsetY by remember(pageIndex) { mutableFloatStateOf(0f) }
    // The running double-tap zoom, cancelled the moment a finger lands so a pinch never fights it.
    val zoomScope = rememberCoroutineScope()
    val zoomJob = remember(pageIndex) { arrayOfNulls<Job>(1) }
    LaunchedEffect(isOffscreen, lockedScale) {
        val hasTransform = scale != 1f || offsetX != 0f || offsetY != 0f
        if (isOffscreen && lockedScale == null && hasTransform) {
            zoomJob[0]?.cancel()
            scale = 1f
            offsetX = 0f
            offsetY = 0f
        }
    }
    // Bumped when new tiles land, to invalidate the draw phase without touching composition.
    var tileGeneration by remember(pageIndex) { mutableIntStateOf(0) }
    var visibleStripReady by remember(pageIndex) { mutableStateOf(false) }
    var base by remember(pageIndex) { mutableStateOf<Bitmap?>(null) }
    var showSpinner by remember(pageIndex) { mutableStateOf(false) }
    var viewport by remember(pageIndex) { mutableStateOf(0 to 0) }
    // Clipped on-screen slice of this canvas in local pixels (non-null in CONTINUOUS_VERTICAL
    // strip mode where the item itself can be 20,000+ px tall). Read only in snapshotFlow and
    // the Canvas draw phase so scrolling never recomposes PageCanvas.
    var visibleClip by remember(pageIndex) { mutableStateOf<Rect?>(null) }
    // Null until first reported, so a page re-entering composition always clears a stale lock.
    var lastReportedLock by remember(pageIndex) { mutableStateOf<Boolean?>(null) }
    // The layout (fit mode, flow) this page was last put at its start position for. A viewport change
    // under the same layout only re-clamps, so a status-bar toggle or rotation never throws the
    // reader back to the top of a page they had scrolled down.
    var positionedFor by remember(pageIndex) { mutableStateOf<Pair<FitMode, Boolean>?>(null) }
    // The gesture coroutine outlives recompositions; read the callbacks through these so a flow change
    // mid-page cannot leave it turning pages with the old direction.
    val edgeSwipe by rememberUpdatedState(onEdgeSwipe)
    val lockChanged by rememberUpdatedState(onPagerLockChanged)
    val cropDecidedCb by rememberUpdatedState(onCropDecided)
    val backgroundColourCb by rememberUpdatedState(onBackgroundColour)
    // True while a pinch or a claimed pan owns this page. The draw lambda reads it to pick the
    // sampling kernel: kernel upscalers refine only at rest, so gesture frames never pay for
    // taps. Draw-observed like scale above — no recomposition on touch down or release.
    var gestureActive by remember(pageIndex) { mutableStateOf(false) }
    // Border crop, decided before the first paint so layout never snaps (decision 5 above).
    // cropDecided gates the base layer: with detection on, nothing paints until the thumbnail
    // has been analysed. Both reset with the toggle, so flipping it reloads the page cleanly.
    var crop by remember(pageIndex, cropEnabled) { mutableStateOf<CropRect?>(null) }
    var cropDecided by remember(pageIndex, cropEnabled) { mutableStateOf(!cropEnabled) }

    // Plain holder: tracing the first successful draw must not invalidate composition or draw.
    val firstDraw = remember(bookId, pageIndex) { booleanArrayOf(true) }
    val src = remember { Rect() }
    val dst = remember { Rect() }
    val paint = remember { Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG) }
    // Draw-time colour state. Hoisted like Rect/Paint above: uniforms update in place per frame,
    // nothing here allocates per frame, per tile or per draw call.
    val colourPipeline = remember(pageIndex) { ColourPipeline() }
    // Macrobenchmark hook: GpuBenchmark launches the reader with EXTRA_COLOUR /
    // EXTRA_UPSCALER on the intent to drive the corrected/upscaled path with no settings
    // UI. Read once per page, never per frame — the draw lambda below only reads the
    // resolved value. Gated on FLAG_DEBUGGABLE so the hook is inert in release — no
    // intent extra is read at all outside a debuggable build.
    // Precedence: the debuggable-only intent extra OVERRIDES the prefs value when
    // present (so benchmarks force a specific param), prefs apply otherwise. Resolving
    // prefs ?: benchmark would silently measure the neutral default while the extras
    // stay ignored, so the order below matters.
    val context = LocalContext.current
    // One gate for every benchmark hook below: per-hook gating is how two of the three were
    // missed the first time (#46 review). Release builds read no intent extra at all.
    val debugHooks = remember(pageIndex) {
        context.applicationInfo.flags and
            android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
    }
    val benchmarkColour = if (!debugHooks) {
        null
    } else {
        remember(pageIndex) {
            (context as? Activity)?.intent?.getStringExtra(ColourParams.EXTRA_COLOUR)
                ?.let(ColourParams::decode)
        }
    }
    // Upscaling rides a second extra, so each codec stays total on its own.
    val benchmarkUpscaler = if (!debugHooks) {
        null
    } else {
        remember(pageIndex) {
            (context as? Activity)?.intent?.getStringExtra(Upscaler.EXTRA_UPSCALER)
                ?.let(Upscaler::decodeExtra)
        }
    }
    // Crop rides a third: "0" disables it for the off-benchmark.
    val benchmarkCropOff = debugHooks && remember(pageIndex) {
        (context as? Activity)?.intent?.getStringExtra(CropMath.EXTRA_CROP) == "0"
    }
    val cropActive = cropEnabled && !benchmarkCropOff

    /**
     * Cropped page size and origin. Every geometry question below asks these, never
     * page.width/height directly, so a cropped page behaves like a smaller page in fit, pan
     * limits, tile fetch and draw alike — FitGeometry itself is untouched.
     */
    fun contentW(): Int = crop?.width ?: page.width
    fun contentH(): Int = crop?.height ?: page.height
    fun cropOx(): Int = crop?.left ?: 0
    fun cropOy(): Int = crop?.top ?: 0

    fun reportLock(atScale: Float, vw: Int, vh: Int) {
        val s = FitGeometry.baseScale(fitMode, vw, vh, contentW(), contentH())
        val overflowsPagerAxis = if (pagerVertical) {
            FitGeometry.maxOffsetY(vh, contentH(), s) > 0f
        } else {
            FitGeometry.maxOffsetX(vw, contentW(), s) > 0f
        }
        val locked = atScale > ZOOM_LOCK_THRESHOLD || overflowsPagerAxis
        if (locked != lastReportedLock) {
            lastReportedLock = locked
            lockChanged(locked)
        }
    }

    fun baseTarget(vw: Int, vh: Int): Pair<Int, Int> =
        baseTargetSize(fitMode, vw, vh, page.width, page.height, contentW(), contentH(), maxBaseWidth)

    // Reading starts at the top of an overflowing page, on the edge its flow starts from. This runs
    // before the base layer lands (that effect decodes first), so the page never flashes centred.
    // Keyed on crop: a landing crop re-clamps (never re-positions) into the smaller page.
    LaunchedEffect(pageIndex, viewport, fitMode, rightToLeft, pagerVertical, crop) {
        val (vw, vh) = viewport
        if (vw <= 0 || vh <= 0) return@LaunchedEffect
        reportLock(scale, vw, vh)
        val layout = fitMode to rightToLeft
        if (positionedFor != layout) {
            // New page or a deliberate layout change: start where that layout starts, at the current zoom.
            val s = FitGeometry.baseScale(fitMode, vw, vh, contentW(), contentH()) * scale
            offsetX = FitGeometry.startOffsetX(vw, contentW(), s, rightToLeft)
            offsetY = FitGeometry.startOffsetY(vh, contentH(), s)
            positionedFor = layout
        } else {
            val clamped = clampOffset(Offset(offsetX, offsetY), vw, vh, contentW(), contentH(), fitMode, scale)
            offsetX = clamped.x; offsetY = clamped.y
        }
    }

    LaunchedEffect(zoomSteps, viewport, crop) {
        val steps = zoomSteps ?: return@LaunchedEffect
        val (vw, vh) = viewport
        if (vw <= 0 || vh <= 0) return@LaunchedEffect
        steps.collect { factor ->
            val old = scale
            scale = (scale * factor).coerceIn(MIN_SCALE, MAX_SCALE)
            val ratio = scale / old
            val clamped = clampOffset(
                Offset(offsetX * ratio, offsetY * ratio), vw, vh, contentW(), contentH(), fitMode, scale,
            )
            offsetX = clamped.x; offsetY = clamped.y
            reportLock(scale, vw, vh)
        }
    }

    val isTallPdfStrip = page is PdfPageImage && onDoubleTapInWindow != null &&
        page.width > 0 && page.height > page.width * TALL_WEBTOON_ASPECT

    // Border-crop detection, before the base layer below: the thumbnail, its readback and
    // detection run off the main thread, so the crop is decided before the first paint and
    // layout never snaps. No hardware bitmap is ever touched on Main here: the thumbnail is
    // allocated software and the work runs entirely on DecodeDispatchers.decode.
    LaunchedEffect(pageIndex, cropEnabled) {
        if (!cropActive || isTallPdfStrip) {
            crop = null
            cropDecided = true
            cropDecidedCb?.invoke(null)
            return@LaunchedEffect
        }
        if (cropDecided) return@LaunchedEffect
        if (page.width <= 0 || page.height <= 0) return@LaunchedEffect
        try {
            // Background colour rides the same thumbnail and the same pixel readback as crop
            // detection (zero extra decode): sampled in thumbnail space, before the detected
            // rect is scaled to full resolution, since a mean colour needs no precision.
            val edges = analysePage(page, detectCrop = true)
            crop = edges?.crop
            // A failed decode reports neither: the caller keeps its last background colour
            // rather than flashing to black (keep-last semantics belong to the caller, not here).
            if (edges != null) backgroundColourCb(Color(edges.background))
        } finally {
            cropDecided = true
            cropDecidedCb?.invoke(crop)
        }
    }

    // Trim margins and Match background are independent settings: with crop off the effect above
    // decides nothing to trim, and this one still reads the page's edge colour for the automatic
    // background (whole page, no crop). With crop on the colour came off the crop pass above, and
    // with both off no thumbnail is decoded at all (sampleEdgesOnly is false).
    val sampleEdgesOnly = edgeSampleOnly(cropActive, autoBackground)
    LaunchedEffect(pageIndex, sampleEdgesOnly) {
        if (!sampleEdgesOnly || page.width <= 0 || page.height <= 0) return@LaunchedEffect
        // A failed decode reports nothing: the caller keeps its last colour.
        analysePage(page, detectCrop = false)?.let { backgroundColourCb(Color(it.background)) }
    }

    // Base layer: decoded once at its drawn size, kept resident for the whole page. Gated on
    // the crop decision, so the first paint is already cropped. Keyed on the crop itself too: the
    // decode size follows the fitted (cropped) size, and switching crop off decides nothing new
    // (cropDecided stays true), so without it the base would stay sized for the old crop.
    val baseAlpha by animateFloatAsState(
        targetValue = if (base != null) 1f else 0f,
        animationSpec = tween(BASE_CROSSFADE_MS),
        label = "baseCrossfade",
    )
    LaunchedEffect(pageIndex, base, placeholder) {
        if (base != null || placeholder != null) {
            showSpinner = false
        } else {
            delay(SPINNER_DELAY_MS)
            if (base == null && placeholder == null) showSpinner = true
        }
    }

    LaunchedEffect(pageIndex, viewport, fitMode, cropDecided, crop, visibleStripReady) {
        // Remote/large PDFs decode their full image stream per render, so gating the first base
        // render behind a preemptible crop thumbnail or doing a redundant half-res preview pass
        // causes multi-second black screens on reopen (#59). On tall PDF webtoon strips, let the
        // 3 visible full-width sharp bands acquire g_pdfium first before rendering the full-page
        // low-res base bitmap.
        if (!cropDecided && page !is PdfPageImage) return@LaunchedEffect
        if (isTallPdfStrip && !visibleStripReady) {
            delay(DEFER_BASE_FALLBACK_MS)
        }
        val (vw, vh) = viewport
        if (vw <= 0 || vh <= 0) return@LaunchedEffect
        val (tw, th) = baseTarget(vw, vh)
        val rendered = baseLayer(tw, th)
        base = rendered
        // Success or failure, the page has reached a stable state; reporting only on success left a
        // book whose first base failed never "fully drawn", which starves the startup metric.
        onBaseReady()
    }

    /**
     * Whether a one-finger drag heading along [travel] can move the page: only along an axis that
     * overflows at the current zoom, and only with room left in that direction.
     */
    fun canPan(travel: Offset, vw: Int, vh: Int): Boolean {
        val s = FitGeometry.baseScale(fitMode, vw, vh, contentW(), contentH()) * scale
        return if (abs(travel.x) >= abs(travel.y)) {
            val limit = FitGeometry.maxOffsetX(vw, contentW(), s)
            if (travel.x > 0) offsetX < limit else offsetX > -limit
        } else {
            val limit = FitGeometry.maxOffsetY(vh, contentH(), s)
            if (travel.y > 0) offsetY < limit else offsetY > -limit
        }
    }

    fun alongPagerAxis(travel: Offset): Boolean =
        if (pagerVertical) abs(travel.y) > abs(travel.x) else abs(travel.x) >= abs(travel.y)

    /** Decides a one-finger drag once, at touch slop. True when the page claims it. */
    fun decideAtSlop(travel: Offset, vw: Int, vh: Int): Boolean {
        if (canPan(travel, vw, vh)) return true
        // With the pager locked nothing else can turn the page, so the swipe the page could not
        // absorb turns it from here.
        if (alongPagerAxis(travel) && lastReportedLock == true) {
            edgeSwipe(if (pagerVertical) travel.y < 0 else travel.x < 0)
        }
        return false
    }

    // Tile streaming. Transform is observed via snapshotFlow so the composable body never
    // reads scale/offsetX/offsetY (which would recompose per gesture frame). Buckets are
    // computed in SOURCE space (offset/effective, not offset/TILE_SIZE) so a fixed source
    // region maps to a fixed bucket at any zoom; distinctUntilChangedBy keeps a steady
    // pinch from respawning the fetch on every frame, and collectLatest cancels stale
    // off-screen batches immediately when the user flings down a long webtoon strip.
    LaunchedEffect(pageIndex, viewport, fitMode, crop) {
        val (vw0, vh0) = viewport
        if (vw0 <= 0 || vh0 <= 0) return@LaunchedEffect
        if (contentW() <= 0 || contentH() <= 0) return@LaunchedEffect
        val fit = FitGeometry.baseScale(fitMode, vw0, vh0, contentW(), contentH())
        // Tiles start once the drawn page outresolves the base layer, not at a fixed zoom: fit
        // width and full size draw above the base's resolution at zoom 1 when MAX_BASE_EDGE caps it.
        val baseWidth = baseTarget(vw0, vh0).first
        // A base layer already at source resolution leaves tiles nothing to add.
        if (baseWidth >= contentW()) return@LaunchedEffect
        val tilesFrom = baseWidth.toFloat() / contentW() * TILE_THRESHOLD
        val isPdfPage = page is PdfPageImage
        val tileSize = if (isPdfPage) PDF_TILE_SIZE else TileGrid.TILE_SIZE
        snapshotFlow {
            val clip = visibleClip
            VisibleTileWindow(
                scale = scale,
                ox = offsetX,
                oy = offsetY,
                visL = clip?.left ?: 0,
                visT = clip?.top ?: 0,
                visR = clip?.right ?: vw0,
                visB = clip?.bottom ?: vh0,
                isStrip = clip != null,
            )
        }
            .distinctUntilChangedBy { w ->
                val eff = fit * w.scale
                if (eff <= 0f || eff < tilesFrom) return@distinctUntilChangedBy TileBucketKey(0, 0, 0, 0, 0)
                val drawWInt = (contentW() * eff).toInt()
                if (useStripBands(w.isStrip, isPdfPage, crop != null, w.scale, drawWInt)) {
                    val bandH = stripBandHeight(drawWInt)
                    return@distinctUntilChangedBy TileBucketKey(
                        zoomBucket = STRIP_BAND_COL,
                        leftBucket = drawWInt,
                        topBucket = floorDiv(w.visT, bandH),
                        rightBucket = 0,
                        bottomBucket = floorDiv(w.visB - w.visT, bandH),
                    )
                }
                val ox0 = w.ox - w.visL
                val oy0 = w.oy - w.visT
                val span = TileGrid.sourceSpan(TileGrid.sampleSizeFor(eff), tileSize)
                TileBucketKey(
                    zoomBucket = (w.scale * ZOOM_BUCKETS_PER_UNIT).toInt(),
                    leftBucket = floorDiv((ox0 / eff).toInt(), span),
                    topBucket = floorDiv((oy0 / eff).toInt(), span),
                    rightBucket = floorDiv(((w.visR - w.visL) / eff).toInt(), span),
                    bottomBucket = floorDiv(((w.visB - w.visT) / eff).toInt(), span),
                )
            }
            .collectLatest { w ->
                ensureActive()
                val effective = fit * w.scale
                if (effective <= 0f || effective < tilesFrom) return@collectLatest
                if (w.visR <= w.visL || w.visB <= w.visT) return@collectLatest

                // Inverse of the draw transform, clipped to the on-screen window [visL..visR, visT..visB].
                val drawW = contentW() * effective
                val drawH = contentH() * effective
                val drawWInt = drawW.toInt()
                if (useStripBands(w.isStrip, isPdfPage, crop != null, w.scale, drawWInt)) {
                    val pdfPage = page as PdfPageImage
                    val renderH = drawH.toInt().coerceAtLeast(1)
                    val bandH = stripBandHeight(drawWInt)
                    val visTopPx = ((w.visT - w.oy) - (vh0 - drawH) / 2f).toInt().coerceIn(0, renderH)
                    val visBotPx = ((w.visB - w.oy) - (vh0 - drawH) / 2f).toInt().coerceIn(visTopPx, renderH)
                    val (visibleBands, prefetchBands) = splitStripBands(renderH, bandH, visTopPx, visBotPx)
                    for (band in visibleBands) {
                        ensureActive()
                        val key = TileKey(pageIndex, STRIP_BAND_COL, band, drawWInt, bookId)
                        if (cache[key] != null) continue
                        val bTop = band * bandH
                        val bHeight = min(bandH, renderH - bTop)
                        val bmp = withContext(DecodeDispatchers.decode) {
                            ensureActive()
                            pdfPage.decodeStripBand(bTop, bHeight, drawWInt)
                        } ?: continue
                        cache.put(key, bmp)
                        tileGeneration++
                    }
                    if (!visibleStripReady && visibleBands.isNotEmpty()) {
                        visibleStripReady = true
                    }
                    for (band in prefetchBands) {
                        ensureActive()
                        val key = TileKey(pageIndex, STRIP_BAND_COL, band, drawWInt, bookId)
                        if (cache[key] != null) continue
                        val bTop = band * bandH
                        val bHeight = min(bandH, renderH - bTop)
                        val bmp = withContext(DecodeDispatchers.decode) {
                            ensureActive()
                            pdfPage.decodeStripBand(bTop, bHeight, drawWInt)
                        } ?: continue
                        cache.put(key, bmp)
                        tileGeneration++
                    }
                    return@collectLatest
                }
                val cox = cropOx()
                val coy = cropOy()
                val left = (((w.visL - w.ox) - (vw0 - drawW) / 2f) / effective).toInt() + cox
                val top = (((w.visT - w.oy) - (vh0 - drawH) / 2f) / effective).toInt() + coy
                val right = (((w.visR - w.ox) - (vw0 - drawW) / 2f) / effective).toInt() + cox + 1
                val bottom = (((w.visB - w.oy) - (vh0 - drawH) / 2f) / effective).toInt() + coy + 1

                val ordered = orderVisibleAndPrefetchTiles(
                    pageW = page.width,
                    pageH = page.height,
                    left = left,
                    top = top,
                    right = right,
                    bottom = bottom,
                    effective = effective,
                    tileSize = tileSize,
                    isStrip = w.isStrip,
                )
                if (ordered.isEmpty()) return@collectLatest
                if (isPdfPage) {
                    // PDFium serialises renders on a global mutex: decode tiles one-by-one and
                    // publish each immediately so the first sharp band lands without waiting on
                    // a 4-tile batch or contending across decode threads.
                    for (t in ordered) {
                        ensureActive()
                        val key = TileKey(pageIndex, t.col, t.row, t.sampleSize, bookId)
                        if (cache[key] != null) continue
                        val bmp = withContext(DecodeDispatchers.decode) {
                            ensureActive()
                            page.decodeTile(t)
                        } ?: continue
                        cache.put(key, bmp)
                        tileGeneration++
                    }
                } else {
                    var landed = false
                    for (chunk in ordered.chunked(TILE_FETCH_CHUNK)) {
                        ensureActive()
                        val decoded = coroutineScope {
                            chunk.map { t ->
                                async(DecodeDispatchers.decode) {
                                    ensureActive()
                                    val key = TileKey(pageIndex, t.col, t.row, t.sampleSize, bookId)
                                    if (cache[key] != null) return@async null
                                    val bmp = page.decodeTile(t) ?: return@async null
                                    t to bmp
                                }
                            }.awaitAll()
                        }.filterNotNull()
                        for ((t, bmp) in decoded) {
                            cache.put(TileKey(pageIndex, t.col, t.row, t.sampleSize, bookId), bmp)
                            landed = true
                        }
                        if (landed) {
                            tileGeneration++
                            landed = false
                        }
                    }
                }
            }
    }

    Box(modifier = modifier.fillMaxSize().clipToBounds()) {
    Canvas(
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { viewport = it.width to it.height }
            .then(
                if (onDoubleTapInWindow != null || onTapInWindow != null) {
                    Modifier.onGloballyPositioned { coords ->
                        placed[0] = coords
                        visibleClip = computeVisibleClip(coords)
                    }
                } else {
                    Modifier
                },
            )
            .pointerInput(pageIndex, fitMode, pagerVertical) {
                // Hand-rolled instead of detectTransformGestures, which consumes EVERY drag
                // once past touch slop — that swallowed the horizontal swipe and the pager
                // never turned a page. A one-finger drag is decided once, at touch slop: claimed
                // if it can move the page along the axis it is heading (see decideAtSlop). Along the
                // pager's own axis this node only ever sees drags while the pager is locked; the
                // cross axis (a fit-width page scrolling down inside a horizontal pager) is shared,
                // and deciding at slop keeps an early vertical wobble from panning a page turn.
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    zoomJob[0]?.cancel()
                    var travel = Offset.Zero
                    var claimed = false
                    // Set when the page declines a drag at slop. It stops panning but keeps watching,
                    // so a second finger that lands late still pinches.
                    var ceded = false
                    // Set when a declined drag runs along a free pager's axis: the pager is turning the
                    // page, and a pinch now would fight its drag, so the rest of the gesture is its.
                    var released = false
                    // The `gestureActive = false` reset runs in a `finally` so it fires on any
                    // exit — including when the coroutine is cancelled (e.g. fitMode changes
                    // mid-pinch, since the fit chips sit live over the page). Without `finally`,
                    // a cancelled gesture leaves `atRest` stuck false and the kernel never
                    // re-engages until the page changes. Fixes #24 review item 2.
                    try {
                        do {
                        val event = awaitPointerEvent()
                        if (event.changes.any { it.isConsumed }) break

                        val pressed = event.changes.count { it.pressed }
                        val pan = event.calculatePan()

                        if (pressed >= 2) {
                            // Pinch always belongs to us, at any scale.
                            gestureActive = true
                            val zoom = event.calculateZoom()
                            val old = scale
                            scale = (scale * zoom).coerceIn(MIN_SCALE, MAX_SCALE)
                            // Scaling the offset with the zoom keeps the point at screen centre
                            // still; the clamp keeps the page on screen, and at zoom 1 pulls a
                            // fitting page back to centre.
                            val ratio = scale / old
                            val clamped = clampOffset(
                                Offset(offsetX * ratio + pan.x, offsetY * ratio + pan.y),
                                size.width, size.height, contentW(), contentH(), fitMode, scale,
                            )
                            offsetX = clamped.x; offsetY = clamped.y
                            claimed = true
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                            if (old != scale) reportLock(scale, size.width, size.height)
                        } else if (pan != Offset.Zero) {
                            if (!claimed && !ceded) {
                                travel += pan
                                if (travel.getDistance() >= viewConfiguration.touchSlop) {
                                    claimed = decideAtSlop(travel, size.width, size.height)
                                    ceded = !claimed
                                    released = ceded && lastReportedLock != true && alongPagerAxis(travel)
                                }
                            }
                            if (claimed) {
                                gestureActive = true
                                val clamped = clampOffset(
                                    Offset(offsetX + pan.x, offsetY + pan.y),
                                    size.width, size.height, contentW(), contentH(), fitMode, scale,
                                )
                                offsetX = clamped.x; offsetY = clamped.y
                                event.changes.forEach { if (it.positionChanged()) it.consume() }
                            }
                        }
                        } while (!released && event.changes.any { it.pressed })
                    } finally {
                        // Fingers up (or the coroutine was cancelled): the next repaint refines
                        // with the kernel, if one is selected.
                        gestureActive = false
                    }
                }
            }
            // rightToLeft is a key: onTap mirrors the grid by it, and a flow change mid-page would
            // otherwise leave taps turning pages the old way while swipes already go the new way.
            .pointerInput(pageIndex, fitMode, pagerVertical, rightToLeft, spreadSide) {
                detectTapGestures(
                    onLongPress = onLongPressPage?.let { cb -> { cb(pageIndex) } },
                    onDoubleTap = double@{ at ->
                        onDoubleTapInWindow?.let { handOn ->
                            placed[0]?.let { handOn(it.localToWindow(at)) }
                            return@double
                        }
                        // Double-tap toggles between fit and a useful reading zoom, animated and
                        // about the point tapped, so what was under the finger stays under it. It
                        // jumped in one frame before, which read as a glitch rather than a zoom.
                        val from = scale
                        val to = if (scale > MIN_SCALE) MIN_SCALE else DOUBLE_TAP_SCALE
                        val start = Offset(offsetX, offsetY)
                        val anchor = at - Offset(size.width / 2f, size.height / 2f)
                        zoomJob[0]?.cancel()
                        zoomJob[0] = zoomScope.launch {
                            // In motion, like a pinch: frames draw the fast path and the sharp
                            // refine runs once, at rest, instead of on every frame of the zoom.
                            gestureActive = true
                            try {
                                val spec = tween<Float>(DOUBLE_TAP_MS, easing = Motion.Emphasized)
                                animate(0f, 1f, animationSpec = spec) { t, _ ->
                                    scale = from + (to - from) * t
                                    val moved = (start - anchor) * (scale / from) + anchor
                                    val clamped = clampOffset(
                                        moved, size.width, size.height, contentW(), contentH(), fitMode, scale,
                                    )
                                    offsetX = clamped.x; offsetY = clamped.y
                                }
                            } finally {
                                gestureActive = false
                            }
                            reportLock(scale, size.width, size.height)
                        }
                    },
                    onTap = tap@{ at ->
                        // In a strip the zones are the screen's, not this page's: a page can be
                        // shorter than the screen, or, zoomed, far wider than it.
                        onTapInWindow?.let { handOn ->
                            placed[0]?.let { handOn(it.localToWindow(at)) }
                            return@tap
                        }
                        // Mirrored for RTL, so "the column that turns forward" stays under the same
                        // thumb whichever way the book reads.
                        onTapZone(spreadSide.zoneAt(at.x, at.y, size.width, size.height, rightToLeft))
                    },
                )
            },
    ) {
        val vw = size.width.toInt()
        val vh = size.height.toInt()

        // Draw-phase reads. Touching these here is what keeps gestures off the composition path.
        val s = scale
        val ox = offsetX
        val oy = offsetY
        @Suppress("UNUSED_EXPRESSION") tileGeneration
        // Colour resolution is a draw-phase read too: a slider drag (milestone 2) repaints without
        // recomposing. The branch below is the only divergence from today's path.
        val activeColour = benchmarkColour ?: colour?.value ?: ColourParams.NEUTRAL
        // Sampling follows the same rule, with the gesture flag folded in: kernel upscalers
        // refine only at rest, so a lift of the fingers is what swaps bilinear for the kernel.
        val activeUpscaler = benchmarkUpscaler ?: upscaler
        val atRest = !gestureActive
        val shade = colourPipeline.shouldShade(activeColour, activeUpscaler, atRest)

        val bmp = base
        val snap = placeholder?.takeUnless { it.isRecycled }
        val clip = visibleClip
        val drawBandsReady = clip != null && page is PdfPageImage && crop == null && s <= ZOOM_LOCK_THRESHOLD
        if (bmp == null && snap == null && !drawBandsReady) return@Canvas
        if (contentW() <= 0 || contentH() <= 0) return@Canvas
        // Crop origin and size, read once: every rect below derives from these locals.
        val cox = cropOx()
        val coy = cropOy()
        val cw = contentW()
        val ch = contentH()

        val fit = FitGeometry.baseScale(fitMode, vw, vh, cw, ch)
        val effective = fit * s
        val drawW = cw * effective
        val drawH = ch * effective
        // A page narrower than its half of a spread moves its spare width to the outside edge, so
        // facing pages meet at the gutter. An overflowing page has none and stays centred.
        val originX = (vw - drawW) / 2f + ox + spreadSide.gutter * max(0f, (vw - drawW) / 2f)
        val originY = (vh - drawH) / 2f + oy

        val traceFirstDraw = bmp != null && firstDraw[0]
        if (traceFirstDraw) Trace.beginSection("absx.firstDraw")
        try {
        drawIntoCanvas { canvas ->
            val native = canvas.nativeCanvas
            dst.set(
                originX.toInt(), originY.toInt(),
                (originX + drawW).toInt(), (originY + drawH).toInt(),
            )
            // Instant reopen placeholder (#62): draw cached disk snapshot while live base decodes
            // or during the brief crossfade so reopening a huge SMB PDF never shows a black screen.
            val safeSnap = snap?.takeIf { it.isSafeToDraw() }
            if (safeSnap != null && (bmp == null || baseAlpha < 1f)) {
                src.set(0, 0, safeSnap.width, safeSnap.height)
                paint.alpha = FULL_ALPHA
                native.drawBitmap(safeSnap, src, dst, paint)
            }
            if (bmp != null && bmp.isSafeToDraw()) {
                // Base layer paints before tiles, so a missing tile reveals a lower-res version of
                // the right pixels rather than a hole.
                src.set(
                    cox * bmp.width / page.width, coy * bmp.height / page.height,
                    (cox + cw) * bmp.width / page.width, (coy + ch) * bmp.height / page.height,
                )
                paint.alpha = if (snap != null && baseAlpha < 1f) {
                    (baseAlpha * FULL_ALPHA).toInt().coerceIn(0, FULL_ALPHA)
                } else {
                    FULL_ALPHA
                }
                if (shade) {
                    drawShaded(native, colourPipeline, activeColour, bmp, src, dst, paint, activeUpscaler, atRest)
                } else {
                    native.drawBitmap(bmp, src, dst, paint)
                }
                paint.alpha = FULL_ALPHA
            }

            val clipL = clip?.left ?: 0
            val clipT = clip?.top ?: 0
            val clipR = clip?.right ?: vw
            val clipB = clip?.bottom ?: vh
            if (clipR <= clipL || clipB <= clipT) return@drawIntoCanvas

            val drawWInt = drawW.toInt()
            if (useStripBands(clip != null, page is PdfPageImage, crop != null, s, drawWInt)) {
                val renderH = drawH.toInt().coerceAtLeast(1)
                val bandH = stripBandHeight(drawWInt)
                val maxBand = (renderH - 1) / bandH
                val visTopPx = (clipT - originY).toInt().coerceIn(0, renderH)
                val visBotPx = (clipB - originY).toInt().coerceIn(visTopPx, renderH)
                val b0 = (visTopPx / bandH).coerceIn(0, maxBand)
                val b1 = ((visBotPx - 1).coerceAtLeast(visTopPx) / bandH).coerceIn(b0, maxBand)
                for (band in b0..b1) {
                    val tile = cache[TileKey(pageIndex, STRIP_BAND_COL, band, drawWInt, bookId)] ?: continue
                    if (!tile.isSafeToDraw()) continue
                    val bTop = band * bandH
                    val bBottom = min(bTop + bandH, renderH)
                    src.set(0, 0, tile.width, tile.height)
                    dst.set(
                        originX.toInt(),
                        (originY + bTop).toInt(),
                        (originX + drawW).toInt(),
                        (originY + bBottom).toInt(),
                    )
                    if (shade) {
                        drawShaded(native, colourPipeline, activeColour, tile, src, dst, paint, activeUpscaler, atRest)
                    } else {
                        native.drawBitmap(tile, src, dst, paint)
                    }
                }
                return@drawIntoCanvas
            }

            if (bmp == null || !bmp.isSafeToDraw()) return@drawIntoCanvas
            // The base layer's own resolution decides, read off the bitmap: no allocation here.
            if (bmp.width >= cw) return@drawIntoCanvas
            if (effective < bmp.width.toFloat() / cw * TILE_THRESHOLD) return@drawIntoCanvas

            val tileSize = if (page is PdfPageImage) PDF_TILE_SIZE else TileGrid.TILE_SIZE
            val sample = TileGrid.sampleSizeFor(effective)
            val span = TileGrid.sourceSpan(sample, tileSize)
            val cols = TileGrid.columns(page.width, sample, tileSize)
            val rows = TileGrid.rows(page.height, sample, tileSize)
            if (cols <= 0 || rows <= 0) return@drawIntoCanvas
            val srcLeft = (((clipL - ox) - (vw - drawW) / 2f) / effective).toInt() + cox
            val srcTop = (((clipT - oy) - (vh - drawH) / 2f) / effective).toInt() + coy
            val srcRight = (((clipR - ox) - (vw - drawW) / 2f) / effective).toInt() + cox + 1
            val srcBottom = (((clipB - oy) - (vh - drawH) / 2f) / effective).toInt() + coy + 1
            if (srcRight <= srcLeft || srcBottom <= srcTop) return@drawIntoCanvas
            val c0 = floorDiv(srcLeft, span).coerceIn(0, cols - 1)
            val c1 = floorDiv(srcRight - 1, span).coerceIn(0, cols - 1)
            val r0 = floorDiv(srcTop, span).coerceIn(0, rows - 1)
            val r1 = floorDiv(srcBottom - 1, span).coerceIn(0, rows - 1)
            if (c1 < c0 || r1 < r0) return@drawIntoCanvas
            for (row in r0..r1) {
                for (col in c0..c1) {
                    val tile = cache[TileKey(pageIndex, col, row, sample, bookId)] ?: continue
                    if (!tile.isSafeToDraw()) continue
                    val tileSrcL = col * span
                    val tileSrcT = row * span
                    val tileSrcR = min(tileSrcL + tile.width * sample, page.width)
                    val tileSrcB = min(tileSrcT + tile.height * sample, page.height)
                    val visL = max(tileSrcL, cox)
                    val visT = max(tileSrcT, coy)
                    val visR = min(tileSrcR, cox + cw)
                    val visB = min(tileSrcB, coy + ch)
                    if (visL >= visR || visT >= visB) continue
                    val tl = originX + (visL - cox) * effective
                    val tt = originY + (visT - coy) * effective
                    val tr = tl + (visR - visL) * effective
                    val tb = tt + (visB - visT) * effective
                    // Cull off-screen tiles before touching the canvas.
                    val outX = tr < clipL || tl > clipR
                    val outY = tb < clipT || tt > clipB
                    if (outX || outY) continue
                    src.set(
                        ((visL - tileSrcL) / sample).coerceIn(0, tile.width - 1),
                        ((visT - tileSrcT) / sample).coerceIn(0, tile.height - 1),
                        ((visR - tileSrcL + sample - 1) / sample).coerceIn(1, tile.width),
                        ((visB - tileSrcT + sample - 1) / sample).coerceIn(1, tile.height),
                    )
                    dst.set(tl.toInt(), tt.toInt(), max(tr.toInt(), tl.toInt() + 1), max(tb.toInt(), tt.toInt() + 1))
                    if (shade) {
                        drawShaded(native, colourPipeline, activeColour, tile, src, dst, paint, activeUpscaler, atRest)
                    } else {
                        native.drawBitmap(tile, src, dst, paint)
                    }
                }
            }
        }
        } finally {
            if (traceFirstDraw) {
                firstDraw[0] = false
                Trace.endSection()
            }
        }
    }
    if (showSpinner && base == null && placeholder == null) {
        CircularProgressIndicator(
            strokeWidth = SPINNER_STROKE_DP.dp,
            modifier = Modifier.align(Alignment.Center),
        )
    }
    }
}

private data class VisibleTileWindow(
    val scale: Float,
    val ox: Float,
    val oy: Float,
    val visL: Int,
    val visT: Int,
    val visR: Int,
    val visB: Int,
    val isStrip: Boolean,
)

private data class TileBucketKey(
    val zoomBucket: Int,
    val leftBucket: Int,
    val topBucket: Int,
    val rightBucket: Int,
    val bottomBucket: Int,
)

/**
 * Splits full-width PDF strip bands into (visible bands nearest to viewport centre first) and
 * (lookahead prefetch bands: [STRIP_PREFETCH_SCREENS] full screens below, then half a screen above).
 */
private fun splitStripBands(
    renderH: Int,
    bandH: Int,
    visTopPx: Int,
    visBotPx: Int,
): Pair<List<Int>, List<Int>> {
    if (renderH <= 0 || bandH <= 0 || visBotPx <= visTopPx) return emptyList<Int>() to emptyList()
    val maxBand = (renderH - 1) / bandH
    val v0 = (visTopPx / bandH).coerceIn(0, maxBand)
    val v1 = ((visBotPx - 1) / bandH).coerceIn(v0, maxBand)
    val centerY = (visTopPx + visBotPx) / 2
    val visible = ArrayList<Int>(v1 - v0 + 1)
    for (b in v0..v1) visible.add(b)
    visible.sortBy { b -> abs(b * bandH + bandH / 2 - centerY) }
    val prefetch = ArrayList<Int>(maxBand + 1)
    val viewH = (visBotPx - visTopPx).coerceAtLeast(bandH)
    val belowEnd = ((visBotPx + viewH * STRIP_PREFETCH_SCREENS) / bandH).coerceAtMost(maxBand)
    for (b in (v1 + 1)..belowEnd) prefetch.add(b)
    val aboveStart = ((visTopPx - viewH / 2).coerceAtLeast(0) / bandH).coerceIn(0, v0)
    for (b in (v0 - 1) downTo aboveStart) prefetch.add(b)
    return visible to prefetch
}

/**
 * Orders strictly on-screen tiles first (nearest to viewport centre), followed by lookahead
 * prefetch tiles. In continuous vertical strip mode we prefetch one full viewport height below
 * (and half a viewport above) so downward scrolling lands on already-cached sharp tiles.
 */
@Suppress("LongParameterList")
private fun orderVisibleAndPrefetchTiles(
    pageW: Int,
    pageH: Int,
    left: Int,
    top: Int,
    right: Int,
    bottom: Int,
    effective: Float,
    tileSize: Int,
    isStrip: Boolean,
): List<com.inkvault.core.decode.Tile> {
    val visible = TileGrid.visibleTiles(
        pageW, pageH, left, top, right, bottom, effective, overscan = 0, tileSize = tileSize,
    )
    val cx = (left + right) / 2f
    val cy = (top + bottom) / 2f
    val orderedVisible = visible.sortedBy { t ->
        val tcx = (t.left + t.right) / 2f
        val tcy = (t.top + t.bottom) / 2f
        (tcx - cx) * (tcx - cx) + (tcy - cy) * (tcy - cy)
    }
    if (!isStrip) {
        val withOverscan = TileGrid.visibleTiles(
            pageW, pageH, left, top, right, bottom, effective, overscan = 1, tileSize = tileSize,
        )
        val seen = orderedVisible.toHashSet()
        val ring = withOverscan.filter { it !in seen }.sortedBy { t ->
            val tcx = (t.left + t.right) / 2f
            val tcy = (t.top + t.bottom) / 2f
            (tcx - cx) * (tcx - cx) + (tcy - cy) * (tcy - cy)
        }
        return orderedVisible + ring
    }
    val viewH = (bottom - top).coerceAtLeast(1)
    val seen = orderedVisible.toHashSet()
    val below = TileGrid.visibleTiles(
        pageW, pageH, left, bottom, right, bottom + viewH, effective, overscan = 0, tileSize = tileSize,
    ).filter { it !in seen }.sortedWith(compareBy({ it.row }, { it.col }))
    seen.addAll(below)
    val above = TileGrid.visibleTiles(
        pageW, pageH, left, top - viewH / 2, right, top, effective, overscan = 0, tileSize = tileSize,
    ).filter { it !in seen }.sortedWith(compareByDescending<com.inkvault.core.decode.Tile> { it.row }.thenBy { it.col })
    return orderedVisible + below + above
}

private fun computeVisibleClip(coords: LayoutCoordinates): Rect? {
    if (!coords.isAttached) return null
    val w = coords.size.width
    val h = coords.size.height
    if (w <= 0 || h <= 0) return null
    val winBounds = coords.boundsInWindow()
    val pos = coords.positionInWindow()
    val l = (winBounds.left - pos.x).toInt().coerceIn(0, w)
    val t = (winBounds.top - pos.y).toInt().coerceIn(0, h)
    val r = (winBounds.right - pos.x).toInt().coerceIn(l, w)
    val b = (winBounds.bottom - pos.y).toInt().coerceIn(t, h)
    return Rect(l, t, r, b)
}

/**
 * One bitmap through the draw-time shader (colour grade, kernel upscaler, or both).
 *
 * drawRect, not drawBitmap: Skia replaces a paint's shader with the image shader on bitmap
 * draws, so a RuntimeShader on the paint would silently never run. The child BitmapShader
 * instead carries the dst-to-bitmap matrix (see contentMatrix), which makes this cover exactly
 * the pixels drawBitmap would. When the pipeline declines the draw (neutral colour on a draw
 * that does not magnify), this falls back to the plain draw — same call today's path makes.
 * A top-level function, not a local one: a capturing local would allocate its closure object
 * on every frame.
 */
private fun drawShaded(
    native: android.graphics.Canvas,
    pipeline: ColourPipeline,
    params: ColourParams,
    bitmap: Bitmap,
    src: Rect,
    dst: Rect,
    plain: Paint,
    upscaler: Upscaler,
    atRest: Boolean,
) {
    // src is the crop region in bitmap pixels; passing it through is what makes the shader
    // path crop correctly (the plain path below uses it directly).
    val paint = pipeline.paintFor(
        params, bitmap,
        src.left, src.top, src.right, src.bottom,
        dst.left, dst.top, dst.right, dst.bottom,
        upscaler, atRest,
    )
    if (paint != null) {
        native.drawRect(dst.left.toFloat(), dst.top.toFloat(), dst.right.toFloat(), dst.bottom.toFloat(), paint)
    } else {
        native.drawBitmap(bitmap, src, dst, plain)
    }
}

/**
 * Keeps the drawn page's edges inside the viewport, so a pan cannot strand the page off screen.
 * Returns the offset unchanged when either the viewport or the page has no size yet.
 */
private fun clampOffset(
    offset: Offset,
    viewportW: Int,
    viewportH: Int,
    pageW: Int,
    pageH: Int,
    fitMode: FitMode,
    scale: Float,
): Offset {
    if (viewportW <= 0 || viewportH <= 0) return offset
    if (pageW <= 0 || pageH <= 0) return offset
    val s = FitGeometry.baseScale(fitMode, viewportW, viewportH, pageW, pageH) * scale
    val maxX = FitGeometry.maxOffsetX(viewportW, pageW, s)
    val maxY = FitGeometry.maxOffsetY(viewportH, pageH, s)
    return Offset(offset.x.coerceIn(-maxX, maxX), offset.y.coerceIn(-maxY, maxY))
}

/**
 * Where a page sits in a two-page spread, in screen terms. Each page gets half the screen as its
 * viewport, but its tap zones stay those of the whole screen: the thumb that turns a single page
 * forward must turn a spread forward too.
 */
enum class SpreadSide(internal val gutter: Float) {
    NONE(0f),
    LEFT(1f),
    RIGHT(-1f),
    ;

    internal fun zoneAt(x: Float, y: Float, width: Int, height: Int, mirrored: Boolean): TapZone = when (this) {
        NONE -> TapGrid.zoneAt(x, y, width, height, mirrored)
        LEFT -> TapGrid.zoneAt(x, y, width * 2, height, mirrored)
        RIGHT -> TapGrid.zoneAt(x + width, y, width * 2, height, mirrored)
    }
}
