package com.suji.notes

import com.suji.notes.ui.editor.EditorBackToTopTracker
import com.suji.notes.ui.editor.PreviewCapsuleScrollTracker
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StageE2BackToTopTests {

    @Test
    fun guardsUnmeasuredMaxValueAndShortNotes() {
        val tracker = EditorBackToTopTracker(
            showThresholdPx = 420,
            hideThresholdPx = 260,
            minScrollRangePx = 560
        )

        // Compose ScrollState.maxValue starts at Int.MAX_VALUE before initial measure
        assertFalse(tracker.onScrollSample(scrollValue = 900, maxValue = Int.MAX_VALUE))
        assertFalse(tracker.isVisible)

        // Short note never shows even if scrollValue somehow exceeds show threshold
        assertFalse(tracker.onScrollSample(scrollValue = 500, maxValue = 559))
        assertFalse(tracker.isVisible)
    }

    @Test
    fun appliesHysteresisAndHidesOnScrollToTopOrContentShrink() {
        val tracker = EditorBackToTopTracker(
            showThresholdPx = 420,
            hideThresholdPx = 260,
            minScrollRangePx = 560
        )

        assertFalse(tracker.onScrollSample(scrollValue = 420, maxValue = 1600))
        assertTrue(tracker.onScrollSample(scrollValue = 421, maxValue = 1600))

        // Inside hysteresis band (261..420): stays visible
        assertTrue(tracker.onScrollSample(scrollValue = 360, maxValue = 1600))
        assertTrue(tracker.onScrollSample(scrollValue = 261, maxValue = 1600))

        // Smooth scroll back to top crosses hide threshold
        assertFalse(tracker.onScrollSample(scrollValue = 260, maxValue = 1600))
        assertFalse(tracker.onScrollSample(scrollValue = 0, maxValue = 1600))

        // Content shrink drops maxValue below minimum scrollable range
        assertTrue(tracker.onScrollSample(scrollValue = 680, maxValue = 1600))
        assertFalse(tracker.onScrollSample(scrollValue = 500, maxValue = 500))
    }

    @Test
    fun previewCapsuleGuardsUnmeasuredAndShortNotes() {
        val tracker = PreviewCapsuleScrollTracker(
            topShowThresholdPx = 16,
            topHideThresholdPx = 44,
            bottomShowThresholdPx = 20,
            bottomHideThresholdPx = 40,
            downHideDeltaPx = 20,
            upShowDeltaPx = 16,
            minScrollRangePx = 160
        )

        assertFalse(tracker.onScrollSample(scrollValue = 800, maxValue = Int.MAX_VALUE))
        assertFalse(tracker.isHidden)

        assertFalse(tracker.onScrollSample(scrollValue = 80, maxValue = 159))
        assertFalse(tracker.onScrollSample(scrollValue = 159, maxValue = 159))
        assertFalse(tracker.isHidden)
    }

    @Test
    fun previewCapsuleRevealsOnMidUpScrollAndAutoHidesWhenLeavingBottom() {
        val tracker = PreviewCapsuleScrollTracker(
            topShowThresholdPx = 16,
            topHideThresholdPx = 44,
            bottomShowThresholdPx = 20,
            bottomHideThresholdPx = 40,
            downHideDeltaPx = 20,
            upShowDeltaPx = 16,
            minScrollRangePx = 160
        )
        val maxVal = 2000

        // Initial at top stays visible
        assertFalse(tracker.onScrollSample(scrollValue = 0, maxValue = maxVal))

        // Gentle 1px/frame downward scroll (120Hz safe): hides after crossing topHide (44) & accumulating down >= 20
        var lastState = false
        for (y in 1..70) {
            lastState = tracker.onScrollSample(scrollValue = y, maxValue = maxVal, isScrollInProgress = true)
        }
        assertTrue(lastState)

        // Mid-page upward scroll (>= 16px) REVEALS capsule
        assertTrue(tracker.onScrollSample(scrollValue = 500, maxValue = maxVal, isScrollInProgress = true))
        assertTrue(tracker.onScrollSample(scrollValue = 485, maxValue = maxVal, isScrollInProgress = true))
        assertFalse(tracker.onScrollSample(scrollValue = 484, maxValue = maxVal, isScrollInProgress = true))

        // Mid-page downward scroll (>= 20px) HIDES capsule again
        assertFalse(tracker.onScrollSample(scrollValue = 503, maxValue = maxVal, isScrollInProgress = true))
        assertTrue(tracker.onScrollSample(scrollValue = 504, maxValue = maxVal, isScrollInProgress = true))

        // Reach bottom (distToBottom <= 20): APPEARS
        assertTrue(tracker.onScrollSample(scrollValue = 1979, maxValue = maxVal, isScrollInProgress = true))
        assertFalse(tracker.onScrollSample(scrollValue = 1980, maxValue = maxVal, isScrollInProgress = true))
        assertFalse(tracker.onScrollSample(scrollValue = 2000, maxValue = maxVal, isScrollInProgress = true))

        // Scroll UP from bottom: stays visible inside bottom hysteresis (<= 40)
        assertFalse(tracker.onScrollSample(scrollValue = 1965, maxValue = maxVal, isScrollInProgress = true))
        // Simulate EditorMetaHeader expanding (maxValue changes) while leaving bottom: still hides past bottomHide (40)
        assertTrue(tracker.onScrollSample(scrollValue = 1959, maxValue = 2040, isScrollInProgress = true))
        // Same continuous upward drag/fling stays cleanly hidden (no bounce-back reveal)
        assertTrue(tracker.onScrollSample(scrollValue = 1800, maxValue = 2040, isScrollInProgress = true))
        assertTrue(tracker.onScrollSample(scrollValue = 1400, maxValue = 2040, isScrollInProgress = true))

        // Once scroll settles (idle), a NEW mid-page upward scroll reveals capsule normally
        assertTrue(tracker.onScrollSample(scrollValue = 1400, maxValue = 2040, isScrollInProgress = false))
        assertTrue(tracker.onScrollSample(scrollValue = 1385, maxValue = 2040, isScrollInProgress = true))
        assertFalse(tracker.onScrollSample(scrollValue = 1384, maxValue = 2040, isScrollInProgress = true))

        // Scrolling down again hides, and reaching top always reveals
        assertTrue(tracker.onScrollSample(scrollValue = 1420, maxValue = 2040, isScrollInProgress = true))
        assertFalse(tracker.onScrollSample(scrollValue = 16, maxValue = 2040, isScrollInProgress = true))
    }
}
