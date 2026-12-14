package com.music.bitchord.ui.player

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.LayoutCoordinates

/**
 * The mini player's pill growing into the player, and the player folding back
 * into the pill.
 *
 * Opening used to move only the artwork: the cover flew up while the bar stayed
 * where it was and the player simply slid over it. Here a rounded card is drawn
 * behind the player's content, in the sheet's own window, that is exactly the
 * bar's rectangle at the start and the whole screen at the end, its corner
 * easing from the pill's full rounding to square, on the same open fraction the
 * artwork flies by. The player's own background fades in over it (see
 * `dockFade` in NowPlayingScreen), so what you see is one surface becoming the
 * other rather than a sheet arriving.
 *
 * The card fades in over the first of the opening, so the real bar underneath
 * is never replaced by a flat colour in one frame, and out again as the player
 * folds home. Read at draw only: a frame of the sheet's travel redraws this and
 * recomposes nothing.
 *
 * @param host the sheet content's own coordinates, to place screen positions in.
 */
internal fun Modifier.playerMorphCard(
    dock: PlayerDock?,
    host: () -> LayoutCoordinates?,
    color: Color,
): Modifier {
    if (dock == null) return this
    return drawBehind {
        val coordinates = host()?.takeIf { it.isAttached } ?: return@drawBehind
        if (!dock.attached) return@drawBehind
        val open = dock.openFraction()
        if (open <= 0f || open >= 1f) return@drawBehind
        val bar = dock.miniBarOnScreen() ?: return@drawBehind
        val pill = Rect(
            coordinates.screenToLocal(bar.topLeft),
            coordinates.screenToLocal(bar.bottomRight),
        )
        val full = Rect(coordinates.screenToLocal(Offset.Zero), Size(size.width, size.height))
        val rect = lerp(pill, full, open)
        // Fully round at the pill, squared off by the time the player is up.
        val corner = (pill.height / 2f) * (1f - open)
        val alpha = (open / CARD_FADE_IN).coerceIn(0f, 1f)
        // The whole mini-player bar rectangle participates in the morph. Its
        // body (title, artist, controls) is not a second surface: it is the
        // surface itself easing to the full sheet, so the cover is not the only
        // thing that appears to move while the rest of the UI is left behind.
        drawRoundRect(
            color = color,
            topLeft = rect.topLeft,
            size = rect.size,
            cornerRadius = CornerRadius(corner, corner),
            alpha = alpha,
        )
    }
}

/** The share of the opening the card takes to come up to full strength. */
private const val CARD_FADE_IN = 0.2f
