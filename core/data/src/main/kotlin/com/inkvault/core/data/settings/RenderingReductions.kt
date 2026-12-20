package com.inkvault.core.data.settings

import com.inkvault.core.gpu.ColourParams
import com.inkvault.core.gpu.Upscaler

/** An advanced edit updates the saved custom choice and turns the preset off in the same edit. */
fun RenderingPrefs.withColour(colour: ColourParams): RenderingPrefs =
    copy(colour = colour.clamped(), enhanceEnabled = false)

fun RenderingPrefs.withUpscaler(upscaler: Upscaler): RenderingPrefs = copy(upscaler = upscaler, enhanceEnabled = false)
