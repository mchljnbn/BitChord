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
) {
    val reduceAnimation by AppSettings.reduceAnimation.collectAsStateWithLifecycle()
    if (reduceAnimation) return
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
    val filter = remember(tint) { PorterDuffColorFilter(tint.toArgb(), PorterDuff.Mode.SRC_ATOP) }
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
