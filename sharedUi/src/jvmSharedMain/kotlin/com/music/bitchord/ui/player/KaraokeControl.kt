package com.music.bitchord.ui.player

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.music.bitchord.sharedui.resources.Res
import com.music.bitchord.sharedui.resources.karaoke_basic_mode
import com.music.bitchord.sharedui.resources.karaoke_label
import com.music.bitchord.sharedui.resources.karaoke_vocals
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

/**
 * The player's handle on Karaoke mode, handed down by the host app.
 *
 * The switch and the level live in the app's settings, next to the audio
 * processors that act on them; this holds them as [State] so the control
 * below is the only thing that recomposes when either moves, not the whole
 * player the control sits in.
 *
 * [vocalLevel] is how much of the vocal is left in the mix: 0f is muted, 1f is
 * as recorded. [basicMode] says the processing behind it is the lightweight
 * centre-channel reduction rather than AI separation, and the control says so
 * on its face; it is false only for an engine that really separates stems.
 */
@Immutable
class KaraokeControl(
    val enabled: State<Boolean>,
    val vocalLevel: State<Float>,
    val basicMode: Boolean,
    val onToggle: () -> Unit,
    val onVocalLevelChange: (Float) -> Unit,
)

/** Null where the host has no Karaoke to offer, in which case the control is not drawn. */
val LocalKaraokeControl = staticCompositionLocalOf<KaraokeControl?> { null }

/**
 * The Karaoke control of the Lyrics tab: a disc in the family of the
 * translate and romanize discs either side of it (see [TranslationToggleButton]),
 * with the vocal level opening above it while Karaoke is on.
 *
 * The disc is lit exactly as the other two are when theirs is on, so the state
 * reads the same way across the row. The level control grows out of the disc
 * on the controls' own fade and is gone with Karaoke, leaving the lyrics
 * nothing more over them than the disc.
 *
 * @param enabled false while the controls are on their way out, as for the
 *   other discs: a control at a fifth of its opacity is not a target.
 * @param onInteract told on every touch, so the lyrics' idle timer starts
 *   again and the controls are not taken away from under a moving slider.
 */
@Composable
internal fun KaraokeLyricsControl(
    enabled: Boolean,
    onInteract: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val control = LocalKaraokeControl.current ?: return
    val active by control.enabled
    val level by control.vocalLevel
    val chrome = LocalPlayerChrome.current
    val tint = when {
        !enabled -> chromeWhite(0.42f)
        active -> Color.White.copy(alpha = if (chrome) CHROME_FULL_ALPHA else 1f)
        else -> chromeWhite(0.78f)
    }
    val discAlpha by animateFloatAsState(
        targetValue = if (active) 0.34f else 0.18f,
        label = "karaokeDisc",
    )
    val reveal by animateFloatAsState(
        targetValue = if (active) 1f else 0f,
        animationSpec = tween(if (active) 240 else 160),
        label = "karaokeLevelReveal",
    )
    val label = stringResource(Res.string.karaoke_label)
    Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        if (reveal > 0.01f) {
            Column(
                modifier = Modifier
                    .graphicsLayer {
                        alpha = reveal
                        // Rises out of the disc as it arrives, and sinks back into it.
                        translationY = (1f - reveal) * 10.dp.toPx()
                        val grow = 0.94f + 0.06f * reveal
                        scaleX = grow
                        scaleY = grow
                    }
                    .widthIn(max = 236.dp)
                    .clip(CircleShape)
                    .additiveChrome(chrome)
                    .background(Color.White.copy(alpha = 0.18f))
                    // A tap on the capsule is not a tap on the lyrics beneath it.
                    .pointerInput(Unit) { detectTapGestures { } },
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Row(
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(Res.string.karaoke_vocals),
                        color = tint,
                        fontSize = 12.sp,
                    )
                    Spacer(Modifier.width(10.dp))
                    ThinSlider(
                        value = level,
                        onValueChange = {
                            onInteract()
                            control.onVocalLevelChange(it)
                        },
                        idleHeight = 6.dp,
                        activeHeight = 10.dp,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = "${(level * 100f).roundToInt()}%",
                        color = tint,
                        fontSize = 12.sp,
                        textAlign = TextAlign.End,
                        modifier = Modifier.width(34.dp),
                    )
                }
                if (control.basicMode) {
                    // Said on its face: this is not AI separation, and the
                    // vocal is reduced rather than lifted out.
                    Text(
                        text = stringResource(Res.string.karaoke_basic_mode),
                        color = chromeWhite(0.6f),
                        fontSize = 10.sp,
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
                    )
                } else {
                    Spacer(Modifier.height(8.dp))
                }
            }
            Spacer(Modifier.height(8.dp))
        }
        Column(
            modifier = Modifier
                .size(34.dp)
                .clip(CircleShape)
                .additiveChrome(chrome)
                .background(Color.White.copy(alpha = discAlpha))
                .toggleable(
                    value = active,
                    enabled = enabled,
                    role = Role.Switch,
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onValueChange = {
                        onInteract()
                        control.onToggle()
                    },
                ),
            verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                imageVector = Icons.Rounded.Mic,
                contentDescription = label,
                tint = tint,
                modifier = Modifier.size(19.dp),
            )
        }
    }
}
