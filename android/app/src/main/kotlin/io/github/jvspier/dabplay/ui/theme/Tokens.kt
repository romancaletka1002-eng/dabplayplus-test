package io.github.jvspier.dabplay.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import io.github.jvspier.dabplay.data.BackgroundStyle

@Immutable
data class DabColors(
    val bg: Color, val surface: Color, val text: Color, val rail: Color,
    val neutral200: Color, val neutral300: Color, val neutral400: Color, val neutral500: Color, val neutral800: Color,
    val glow1: Color, val glow2: Color, val npGlow: Color,
    val liveSub: Color, val az: Color,
    val liveTileFrom: Color, val liveTileTo: Color, val sticky: Color, val neutral700: Color,
    val panelFrom: Color, val panelMid: Color, val panelTo: Color,
    val warn: Color = Color(0xFFFFFFFF), val error: Color = Color(0xFFFFFFFF),
    val orangeInk: Color = Color(0xFFFFFFFF), val pinkInk: Color = Color(0xFFFFFFFF),
    val switchOff: Color = Color(0xFF3A3A3A),
)

/** Monochromatic white & neutral palette. */
object Accent {
    val orange = Color(0xFFFFFFFF)
    val pink = Color(0xFFFFFFFF)
    val amber = Color(0xFFFFFFFF)
    val green = Color(0xFFFFFFFF)
    val blue = Color(0xFFFFFFFF)
    val lavender = Color(0xFFFFFFFF)
    val playFrom = Color(0xFFFFFFFF)
    val playTo = Color(0xFFD9D9D9)
    val onAccent = Color(0xFF000000)
    val liveRed = Color(0xFFFFFFFF)
    val playIcon = Color(0xFF000000)
}

val NightColors = DabColors(
    bg = Color(0xFF0D0D0F), surface = Color(0xFF1A1A1E), text = Color(0xFFFFFFFF), rail = Color(0xFF08080A),
    neutral200 = Color(0xFFFFFFFF), neutral300 = Color(0xFFFFFFFF), neutral400 = Color(0xFFCCCCCC),
    neutral500 = Color(0xFF999999), neutral800 = Color(0xFF333338),
    glow1 = Color.Transparent, glow2 = Color.Transparent, npGlow = Color.Transparent,
    liveSub = Color(0xFFFFFFFF), az = Color(0xFFFFFFFF),
    liveTileFrom = Color(0xFF2E2E34), liveTileTo = Color(0xFF222226), sticky = Color(0xE60D0D0F), neutral700 = Color(0xFF55555C),
    panelFrom = Color(0xFF18181C), panelMid = Color(0xFF121215), panelTo = Color(0xFF0D0D0F),
)

val DayColors = DabColors(
    bg = Color(0xFF121215), surface = Color(0xFF1E1E22), text = Color(0xFFFFFFFF), rail = Color(0xFF0C0C0E),
    neutral200 = Color(0xFFFFFFFF), neutral300 = Color(0xFFFFFFFF), neutral400 = Color(0xFFCCCCCC),
    neutral500 = Color(0xFF999999), neutral800 = Color(0xFF38383E),
    glow1 = Color.Transparent, glow2 = Color.Transparent, npGlow = Color.Transparent,
    liveSub = Color(0xFFFFFFFF), az = Color(0xFFFFFFFF),
    liveTileFrom = Color(0xFF323238), liveTileTo = Color(0xFF26262B), sticky = Color(0xE6121215), neutral700 = Color(0xFF5A5A62),
    panelFrom = Color(0xFF1C1C20), panelMid = Color(0xFF161619), panelTo = Color(0xFF121215),
    warn = Color(0xFFFFFFFF), error = Color(0xFFFFFFFF),
    orangeInk = Color(0xFFFFFFFF), pinkInk = Color(0xFFFFFFFF), switchOff = Color(0xFF3A3A3A),
)

val LocalDabColors = staticCompositionLocalOf { NightColors }
val LocalNight = staticCompositionLocalOf { true }

fun dabColors(night: Boolean, style: BackgroundStyle, pureBlackAtNight: Boolean): DabColors {
    val base = if (night) NightColors else DayColors
    if (night && pureBlackAtNight) {
        return base.copy(
            bg = Color.Black,
            surface = Color(0xFF141416),
            glow1 = Color.Transparent,
            glow2 = Color.Transparent,
            npGlow = Color.Transparent,
            panelFrom = Color(0xFF141416),
            panelMid = Color(0xFF0C0C0E),
            panelTo = Color.Black,
            sticky = Color.Black.copy(alpha = 0.9f),
        )
    }
    return base
}
