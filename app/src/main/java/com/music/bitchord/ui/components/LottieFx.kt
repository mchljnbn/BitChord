package com.music.bitchord.ui.components

import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import androidx.annotation.RawRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.airbnb.lottie.LottieProperty
import com.airbnb.lottie.compose.LottieAnimation
import com.airbnb.lottie.compose.LottieCompositionSpec
import com.airbnb.lottie.compose.rememberLottieAnimatable
import com.airbnb.lottie.compose.rememberLottieComposition
import com.airbnb.lottie.compose.rememberLottieDynamicProperties
import com.airbnb.lottie.compose.rememberLottieDynamicProperty
import com.music.bitchord.data.settings.AppSettings
import kotlin.math.abs

/**
 * A one-shot Lottie effect laid over existing UI.
 *
 * Effects only: it never replaces an icon or changes a layout. Each time
 * [trigger] changes to a new non-zero value the animation plays once from the
 * start, tinted to [tint]; between plays it draws nothing at all (not even a
 * transparent layer), so an idle bar pays nothing for it. "Reduce animation"
 * switches it off entirely.
 */
@Composable
fun LottieBurst(
    @RawRes rawRes: Int,
    trigger: Int,
    tint: Color,
    modifier: Modifier = Modifier,
    speed: Float = 1f,
    /** When set, this music-derived colour overrides [tint] so the burst
     *  matches the current song's artwork instead of the theme. */
    musicColor: Color? = null,
) {
    val reduceAnimation by AppSettings.reduceAnimation.collectAsStateWithLifecycle()
    if (reduceAnimation) return
    val burstTint = musicColor ?: tint
    val composition by rememberLottieComposition(LottieCompositionSpec.RawRes(rawRes))
    val animatable = rememberLottieAnimatable()
    LaunchedEffect(trigger, composition) {
        val loaded = composition ?: return@LaunchedEffect
        if (trigger == 0) return@LaunchedEffect
        animatable.animate(
            composition = loaded,
            iterations = 1,
            speed = speed,
            initialProgress = 0f,
            continueFromPreviousAnimate = false,
        )
    }
    if (!animatable.isPlaying) return
    val filter = remember(burstTint) { PorterDuffColorFilter(burstTint.toArgb(), PorterDuff.Mode.SRC_ATOP) }
    val dynamic = rememberLottieDynamicProperties(
        rememberLottieDynamicProperty(
            property = LottieProperty.COLOR_FILTER,
            value = filter,
            keyPath = arrayOf("**"),
        ),
    )
    LottieAnimation(
        composition = composition,
        progress = { animatable.progress },
        dynamicProperties = dynamic,
        modifier = modifier,
    )
}

/** Derives a consistent, vibrant colour from a song's id so Lottie bursts
 *  match the current music without waiting for artwork to load. The same
 *  song always yields the same colour; different songs spread across the
 *  hue wheel. */
fun musicColorFromSong(videoId: String): Color {
    var hash = 0
    for (i in videoId.indices) hash = 31 * hash + videoId.codePointAt(i).toInt()
    val h = (abs(hash) % 360).toFloat()
    val s = 0.85f
    val v = 0.95f
    val c = v * s
    val x = c * (1.0f - abs((h / 60.0f) % 2.0f - 1.0f))
    val m = v - c
    val r: Float
    val g: Float
    val b: Float
    when {
        h < 60 -> { r = c; g = x; b = 0f }
        h < 120 -> { r = x; g = c; b = 0f }
        h < 180 -> { r = 0f; g = c; b = x }
        h < 240 -> { r = 0f; g = x; b = c }
        h < 300 -> { r = x; g = 0f; b = c }
        else -> { r = c; g = 0f; b = x }
    }
    return Color(r + m, g + m, b + m)
}
