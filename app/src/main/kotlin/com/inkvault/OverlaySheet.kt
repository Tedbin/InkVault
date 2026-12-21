package com.inkvault

import androidx.activity.BackEventCompat
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.unit.dp
import com.inkvault.core.ui.Motion
import kotlin.coroutines.cancellation.CancellationException

/**
 * A screen shown as a sheet over the active destination (Library or Remote Browse) rather than a
 * destination that replaces it: an open book (local or SMB) or settings sliding in from the end.
 *
 * Issue #25:
 * - Passes `isExiting` into [content] so [com.inkvault.feature.reader.ReaderScreen] restores system
 *   bars immediately when exit starts instead of flashing after the sheet is gone.
 * - Respects `event.swipeEdge` (`EDGE_LEFT` vs `EDGE_RIGHT`) during Predictive Back, combining
 *   horizontal follow-through, `0.92f` scale-down, `28.dp` rounded corners, and a fading scrim.
 */
@Composable
internal fun <T : Any> OverlaySheet(
    value: T?,
    onClose: () -> Unit,
    onGone: () -> Unit = {},
    fromEnd: Boolean = false,
    backEnabled: Boolean = true,
    content: @Composable (value: T, isExiting: Boolean) -> Unit,
) {
    var shown by remember { mutableStateOf(value) }
    val offset = remember { Animatable(if (value == null) 1f else 0f) }
    var backProgress by remember { mutableFloatStateOf(0f) }
    var swipeDirection by remember { mutableFloatStateOf(1f) }

    LaunchedEffect(value) {
        if (value != null) {
            shown = value
            backProgress = 0f
            offset.animateTo(0f, tween(Motion.SHARED_AXIS_MS, easing = Motion.Emphasized))
        } else if (shown != null) {
            offset.animateTo(1f, tween(Motion.MEDIUM_MS, easing = Motion.EmphasizedAccelerate))
            backProgress = 0f
            shown = null
            onGone()
        }
    }

    PredictiveBackHandler(enabled = value != null && backEnabled) { gesture ->
        try {
            gesture.collect { event ->
                swipeDirection = if (event.swipeEdge == BackEventCompat.EDGE_RIGHT) -1f else 1f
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

    val current = shown ?: return
    val isExiting = (value == null && shown != null) || backProgress > EXIT_THRESHOLD
    val progress = offset.value.coerceIn(0f, 1f)
    OverlaySheetFrame(
        progress = progress,
        backProgress = backProgress,
        swipeDirection = swipeDirection,
        isDraggingBack = backProgress > 0f && value != null,
        fromEnd = fromEnd,
    ) {
        content(current, isExiting)
    }
}

@Composable
private fun OverlaySheetFrame(
    progress: Float,
    backProgress: Float,
    swipeDirection: Float,
    isDraggingBack: Boolean,
    fromEnd: Boolean,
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
                    applySheetLayer(progress, backProgress, swipeDirection, isDraggingBack, fromEnd)
                },
        ) {
            content()
        }
    }
}

private fun GraphicsLayerScope.applySheetLayer(
    progress: Float,
    backProgress: Float,
    swipeDirection: Float,
    isDraggingBack: Boolean,
    fromEnd: Boolean,
) {
    val lifted = progress > 0f || backProgress > 0f
    when {
        fromEnd -> translationX = size.width * progress
        isDraggingBack -> {
            val scale = 1f - (1f - Motion.OVERLAY_BACK_SCALE) * backProgress
            scaleX = scale
            scaleY = scale
            translationX = swipeDirection * size.width * BACK_SHIFT_FRACTION * backProgress
            translationY = size.height * BACK_DROP_FRACTION * backProgress
        }
        else -> {
            val scale = 1f - (1f - Motion.OVERLAY_BACK_SCALE) * progress
            scaleX = scale
            scaleY = scale
            translationY = size.height * progress * DISMISS_DROP_FRACTION
            alpha = (1f - progress * DISMISS_FADE_RATE).coerceIn(0f, 1f)
        }
    }
    shape = RoundedCornerShape(if (lifted) CORNER else 0.dp)
    clip = lifted
}

/** How far the sheet follows a back swipe before release decides. */
private const val PEEK = 0.30f
private const val EXIT_THRESHOLD = 0.01f
private const val BACK_SHIFT_FRACTION = 0.08f
private const val BACK_DROP_FRACTION = 0.04f
private const val DISMISS_DROP_FRACTION = 0.28f
private const val DISMISS_FADE_RATE = 1.15f
private const val MAX_SCRIM_ALPHA = 0.36f
private val CORNER = 28.dp
