package com.music.bitchord.ui.player

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlin.math.abs

@Immutable
class KaraokeControl(
    val enabled: State<Boolean>,
    val vocalLevel: State<Float>,
    val basicMode: Boolean,
    val onToggle: () -> Unit,
    val onVocalLevelChange: (Float) -> Unit,
)

val LocalKaraokeControl = staticCompositionLocalOf<KaraokeControl?> { null }

/** Square-style vertical microphone dial, adapted to BitChord's vocal-level semantics. */
@Composable
internal fun KaraokeLyricsControl(
    enabled: Boolean,
    onInteract: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val control = LocalKaraokeControl.current ?: return
    val active by control.enabled
    val vocalLevel by control.vocalLevel
    var open by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf(false) }
    var pressed by remember { mutableStateOf(false) }
    var lastTouch by remember { mutableStateOf(0L) }
    val latestLevel = rememberUpdatedState(vocalLevel)
    val latestOpen = rememberUpdatedState(open)
    val latestActive = rememberUpdatedState(active)
    val change = rememberUpdatedState(control.onVocalLevelChange)
    val toggle = rememberUpdatedState(control.onToggle)
    val density = LocalDensity.current

    LaunchedEffect(open, lastTouch) {
        if (!open) return@LaunchedEffect
        delay(IDLE_MS)
        open = false
    }
    LaunchedEffect(enabled) {
        if (!enabled) open = false
    }

    val height by animateDpAsState(
        targetValue = if (open) OPEN_HEIGHT else CLOSED_SIZE,
        animationSpec = tween(220),
        label = "karaokeDialHeight",
    )
    val grip by animateFloatAsState(
        targetValue = when {
            dragging -> 1.08f
            pressed -> 0.94f
            else -> 1f
        },
        animationSpec = tween(140),
        label = "karaokeDialGrip",
    )
    val fill by animateFloatAsState(
        targetValue = if (open) 1f - vocalLevel else 0f,
        animationSpec = tween(160),
        label = "karaokeDialFill",
    )
    val travelPx = with(density) { OPEN_HEIGHT.toPx() } * 1.25f

    Box(
        modifier
            .width(CLOSED_SIZE)
            .height(height)
            .graphicsLayer { scaleX = grip; scaleY = grip }
            .clip(RoundedCornerShape(percent = 50))
            .background(Color.White.copy(alpha = if (active) 0.22f else 0.12f))
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val first = awaitFirstDown(
                        requireUnconsumed = false,
                        pass = PointerEventPass.Initial,
                    )
                    first.consume()
                    pressed = true
                    lastTouch = System.currentTimeMillis()
                    onInteract()
                    var moved = 0f
                    var level = latestLevel.value
                    var opened = latestOpen.value

                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val pointer = event.changes.firstOrNull { it.id == first.id } ?: break
                        if (!pointer.pressed) break
                        val step = pointer.positionChange().y
                        pointer.consume()
                        if (step != 0f) {
                            moved += abs(step)
                            if (!opened && moved >= viewConfiguration.touchSlop) {
                                opened = true
                                open = true
                                if (!latestActive.value) toggle.value()
                                level = latestLevel.value
                            }
                            if (opened) {
                                dragging = true
                                level = (level + step / travelPx).coerceIn(0f, 1f)
                                if (level > 1f - OFF_BELOW) level = 1f
                                change.value(level)
                                lastTouch = System.currentTimeMillis()
                            }
                        }
                    }

                    dragging = false
                    pressed = false
                    if (moved < viewConfiguration.touchSlop) {
                        if (opened) {
                            toggle.value()
                            open = false
                        } else {
                            if (!latestActive.value) toggle.value()
                            open = true
                        }
                        lastTouch = System.currentTimeMillis()
                    }
                }
            },
        contentAlignment = Alignment.BottomCenter,
    ) {
        if (fill > 0f) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(height * fill)
                    .background(Color.White.copy(alpha = 0.24f)),
            )
        }
        Icon(
            imageVector = Icons.Rounded.Mic,
            contentDescription = "Karaoke vocal removal",
            tint = if (active) Color.White else Color.White.copy(alpha = 0.76f),
            modifier = Modifier
                .align(if (open) Alignment.BottomCenter else Alignment.Center)
                .padding(bottom = if (open) 11.dp else 0.dp)
                .size(20.dp),
        )
    }
}

private val CLOSED_SIZE = 44.dp
private val OPEN_HEIGHT = 136.dp
private const val IDLE_MS = 2_600L
private const val OFF_BELOW = 0.04f
