package com.inkvault.core.ui

import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith

/**
 * One motion vocabulary, so every moving thing in the app agrees on how things move
 * (UI_DESIGN_SPEC §5.1, 120Hz layout-stable motion).
 *
 * Everything here answers a touch — nothing animates on its own. Compose scales every duration by
 * the system animator setting, so "Remove animations" in accessibility settings is respected
 * without a branch here.
 */
object Motion {
    /** Material's emphasized decelerate curve: fast out, smooth settle. For things entering. */
    val Emphasized = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)

    /** For things leaving: accelerate away, no settle to wait for. */
    val EmphasizedAccelerate = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)

    const val SHORT_MS = 100
    const val TAB_CROSSFADE_MS = 120
    const val CHROME_MS = 180
    const val MEDIUM_MS = 200
    const val SHARED_AXIS_MS = 260
    const val SHARED_AXIS_EXIT_FADE_MS = 80
    const val SHARED_AXIS_ENTER_DELAY_MS = 80
    const val SHARED_AXIS_ENTER_FADE_MS = 180
    const val LONG_MS = 320

    /** How far an underlying screen shifts during a slide-over transition (1/4 of screen width). */
    const val PARALLAX_DIVISOR = 4

    /** How far a screen travels on a shared-axis transition, as a fraction of its width. */
    const val SHARED_AXIS_FRACTION = 10

    /** Unified scale target for all screen & overlay exit animations (including predictive back). */
    const val SCREEN_EXIT_SCALE = 0.92f
    const val PREDICTIVE_BACK_SCALE = SCREEN_EXIT_SCALE
    const val OVERLAY_BACK_SCALE = SCREEN_EXIT_SCALE

    /** How much a pressed control gives: enough to feel, not enough to read as a layout jump. */
    const val PRESS_SCALE = 0.96f

    fun <T> enter() = tween<T>(MEDIUM_MS, easing = Emphasized)
    fun <T> exit() = tween<T>(SHORT_MS, easing = EmphasizedAccelerate)
    fun <T> tabCrossfade() = tween<T>(TAB_CROSSFADE_MS, easing = LinearOutSlowInEasing)
    fun <T> chrome() = tween<T>(CHROME_MS, easing = Emphasized)
    fun <T> sharedAxisSlide() = tween<T>(SHARED_AXIS_MS, easing = Emphasized)
    fun <T> sharedAxisFadeOut() = tween<T>(SHARED_AXIS_EXIT_FADE_MS, easing = EmphasizedAccelerate)
    fun <T> sharedAxisFadeIn() = tween<T>(
        durationMillis = SHARED_AXIS_ENTER_FADE_MS,
        delayMillis = SHARED_AXIS_ENTER_DELAY_MS,
        easing = Emphasized,
    )

    /**
     * Canonical opaque horizontal slide-over enter transition shared by NavHost destinations
     * and in-screen drill-down (e.g. SMB subdirectories). No semi-transparent crossfade, so
     * two text lists never ghost or overlap mid-transition.
     */
    fun screenEnter(forward: Boolean = true): EnterTransition = if (forward) {
        slideInHorizontally(sharedAxisSlide()) { w -> w }
    } else {
        slideInHorizontally(sharedAxisSlide()) { w -> -w / PARALLAX_DIVISOR }
    }

    /**
     * Canonical opaque horizontal slide-over exit transition shared by NavHost destinations,
     * OverlaySheet, and in-screen drill-down so every exit in the app looks and feels identical.
     */
    fun screenExit(forward: Boolean = true): ExitTransition = if (forward) {
        slideOutHorizontally(sharedAxisSlide()) { w -> -w / PARALLAX_DIVISOR }
    } else {
        slideOutHorizontally(sharedAxisSlide()) { w -> w }
    }

    /**
     * Non-overlapping Shared-Axis X transition for transparent in-screen drill-down
     * (SMB subdirectories & Settings categories): exiting list fades completely out in 80 ms
     * before entering list fades in, preventing any text/card ghosting over [InkBackdrop].
     */
    fun directoryTransition(forward: Boolean = true): ContentTransform {
        val enter = fadeIn(sharedAxisFadeIn()) + slideInHorizontally(
            tween(
                durationMillis = SHARED_AXIS_ENTER_FADE_MS,
                delayMillis = SHARED_AXIS_ENTER_DELAY_MS,
                easing = Emphasized,
            ),
        ) { w -> if (forward) w / DIRECTORY_SHIFT_DIVISOR else -w / DIRECTORY_SHIFT_DIVISOR }
        val exit = fadeOut(sharedAxisFadeOut()) + slideOutHorizontally(
            tween(durationMillis = SHARED_AXIS_EXIT_FADE_MS, easing = EmphasizedAccelerate),
        ) { w -> if (forward) -w / DIRECTORY_SHIFT_DIVISOR else w / DIRECTORY_SHIFT_DIVISOR }
        return enter togetherWith exit
    }

    /** Critically damped and stiff: a control settles at once, with no wobble to wait out. */
    fun <T> press() = spring<T>(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessHigh)

    private const val DIRECTORY_SHIFT_DIVISOR = 16
}
