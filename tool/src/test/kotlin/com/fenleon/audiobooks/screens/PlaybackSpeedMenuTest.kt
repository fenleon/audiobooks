package com.fenleon.audiobooks.screens

import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import com.fenleon.audiobooks.formatSpeed
import kotlin.test.Test
import kotlin.test.assertEquals

class PlaybackSpeedMenuTest {
    @Test fun speedChoicesIncludeOnePointSevenFiveInOrder() {
        assertEquals(listOf(0.5f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f),
            playbackSpeedOptions)
    }

    @Test fun speedLabelIsAccurate() {
        assertEquals("1.75x", formatSpeed(1.75f))
    }

    @Test fun speedDropdownCentersAboveTriggerNearBottom() {
        val anchor = IntRect(144, 352, 216, 376)
        val result = LightAnchoredMenuPositionProvider(anchor, alignCenter = true)
            .calculatePosition(anchor, IntSize(360, 414), LayoutDirection.Ltr, IntSize(160, 264))
        assertEquals(IntOffset(100, 82), result)
    }

    @Test fun speedDropdownDoesNotCrossScreenEdges() {
        val anchor = IntRect(10, 310, 42, 336)
        val result = LightAnchoredMenuPositionProvider(anchor, alignCenter = true)
            .calculatePosition(anchor, IntSize(360, 414), LayoutDirection.Ltr, IntSize(180, 200))
        assertEquals(8, result.x)
    }

    @Test fun sixSpeedRowsFitAboveFooterOnStandardViewport() {
        val anchor = IntRect(457, 1131, 624, 1190)
        val provider = LightAnchoredMenuPositionProvider(anchor, alignCenter = true, gapPx = 10, preferAbove = true)
        val column = IntSize(7 * 40, playbackSpeedOptions.size * 48 * 3 + 20)
        assertEquals(IntOffset(401, 237),
            provider.calculatePosition(anchor, IntSize(1080, 1240), LayoutDirection.Ltr, column))
    }

    @Test fun speedPopupPrefersAboveWithClearanceEvenWhenBothSidesFit() {
        val anchor = IntRect(450, 540, 630, 600)
        val provider = LightAnchoredMenuPositionProvider(anchor, alignCenter = true, gapPx = 10, preferAbove = true)
        assertEquals(IntOffset(400, 202),
            provider.calculatePosition(anchor, IntSize(1080, 1240), LayoutDirection.Ltr, IntSize(280, 328)))
    }

    @Test fun shortViewportFallsBackBelowAndClampsToRightEdge() {
        val anchor = IntRect(320, 20, 360, 60)
        val provider = LightAnchoredMenuPositionProvider(anchor, alignCenter = true, gapPx = 4, preferAbove = true)
        assertEquals(IntOffset(72, 64),
            provider.calculatePosition(anchor, IntSize(360, 200), LayoutDirection.Ltr, IntSize(280, 120)))
    }
}
