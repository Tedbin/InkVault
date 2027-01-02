package com.inkvault

import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.graphicsLayer
import com.inkvault.core.ui.Motion
import kotlin.coroutines.cancellation.CancellationException

/**
 * A screen shown as a sheet over the active destination (Library or Remote Browse) rather than a
 * destination that replaces it: an open book (local or SMB) or settings sliding in from the end.
 *
 * Issue #25:
 * - Passes `isExiting` into [content] so [com.inkvault.feature.reader.ReaderScreen] restores system
 *   bars immediately when exit starts instead of flashing after the sheet is gone.
 * - Uses the same right-edge horizontal slide-in/slide-out as [Motion.screenEnter]/[Motion.screenExit]
 *   regardless of left/right back gesture edge, so every page exit in the app agrees.
 */
@Composable
internal fun <T : Any> OverlaySheet(
    value: T?,
    onClose: () -> Unit,
    onGone: () -> Unit = {},
    backEnabled: Boolean = true,
    content: @Composable (value: T, isExiting: Boolean) -> Unit,
) {
    var shown by remember { mutableStateOf(value) }
    val offset = remember { Animatable(if (value == null) 1f else 0f) }
    var backProgress by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(value) {
        if (value != null) {
            shown = value
            backProgress = 0f
            offset.animateTo(0f, Motion.sharedAxisSlide())
        } else if (shown != null) {
            offset.animateTo(1f, Motion.sharedAxisSlide())
            backProgress = 0f
            shown = null
            onGone()
        }
    }

    val current = shown ?: return
    PredictiveBackHandler(enabled = value != null && backEnabled) { gesture ->
        try {
            gesture.collect { event ->
                backProgress = event.progress.coerceIn(0f, 1f)
                offset.snapTo(backProgress * PEEK)
            }
            onClose()
        } catch (e: CancellationException) {
            backProgress = 0f
            offset.animateTo(0f, tween(Motion.TAB_CROSSFADE_MS))
            throw e
        }
    }

    val isExiting = (value == null && shown != null) || backProgress > EXIT_THRESHOLD
    val progress = offset.value.coerceIn(0f, 1f)
    OverlaySheetFrame(progress = progress) {
        content(current, isExiting)
    }
}

@Composable
private fun OverlaySheetFrame(
    progress: Float,
    content: @Composable () -> Unit,
) {
    val scrimAlpha = ((1f - progress) * MAX_SCRIM_ALPHA).coerceIn(0f, MAX_SCRIM_ALPHA)
    Box(Modifier.fillMaxSize()) {
        if (progress > 0f) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = scrimAlpha)))
        }
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer {
                    applySheetLayer(progress)
                },
        ) {
            content()
        }
    }
}

/**
 * Mirrors [Motion.screenEnter] on entry (+width -> 0) and [Motion.screenExit] (forward = false)
 * on back/exit (0 -> +width), always sliding out to the right so Reader, Settings, and all
 * NavHost / SMB transitions share one unified exit direction and curve.
 */
private fun GraphicsLayerScope.applySheetLayer(progress: Float) {
    translationX = size.width * progress
}

/** How far the sheet follows a back swipe before release decides. */
private const val PEEK = 0.30f
private const val EXIT_THRESHOLD = 0.01f
private const val MAX_SCRIM_ALPHA = 0.05f
