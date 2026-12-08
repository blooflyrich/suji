package com.suji.notes

import android.os.Build
import android.view.HapticFeedbackConstants
import com.suji.notes.ui.design.SujiHapticKind
import com.suji.notes.ui.design.resolveHapticConstant
import org.junit.Assert.assertEquals
import org.junit.Test

class SujiHapticsTest {

    @Test
    fun tickUsesFrequentTickOnAndroid14PlusAndClockTickBefore() {
        assertEquals(
            HapticFeedbackConstants.CLOCK_TICK,
            resolveHapticConstant(SujiHapticKind.TICK, Build.VERSION_CODES.N)
        )
        assertEquals(
            HapticFeedbackConstants.CLOCK_TICK,
            resolveHapticConstant(SujiHapticKind.TICK, Build.VERSION_CODES.TIRAMISU)
        )
        assertEquals(
            HapticFeedbackConstants.SEGMENT_FREQUENT_TICK,
            resolveHapticConstant(SujiHapticKind.TICK, Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
        )
        assertEquals(
            HapticFeedbackConstants.SEGMENT_FREQUENT_TICK,
            resolveHapticConstant(SujiHapticKind.TICK, 36)
        )
    }

    @Test
    fun confirmAndDestructiveUseApi30SemanticsAndFallbackCleanly() {
        assertEquals(
            HapticFeedbackConstants.KEYBOARD_TAP,
            resolveHapticConstant(SujiHapticKind.CONFIRM, Build.VERSION_CODES.Q)
        )
        assertEquals(
            HapticFeedbackConstants.CONFIRM,
            resolveHapticConstant(SujiHapticKind.CONFIRM, Build.VERSION_CODES.R)
        )
        assertEquals(
            HapticFeedbackConstants.LONG_PRESS,
            resolveHapticConstant(SujiHapticKind.DESTRUCTIVE, Build.VERSION_CODES.Q)
        )
        assertEquals(
            HapticFeedbackConstants.REJECT,
            resolveHapticConstant(SujiHapticKind.DESTRUCTIVE, Build.VERSION_CODES.R)
        )
    }
}
