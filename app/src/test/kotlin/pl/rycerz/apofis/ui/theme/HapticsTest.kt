package pl.rycerz.apofis.ui.theme

import android.view.HapticFeedbackConstants
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class HapticsTest {
    @Test
    fun theAppSwitchSilencesEveryVibration() {
        val calls = mutableListOf<Int>()
        var enabled = true
        val haptics = ViewHaptics({ calls += it; true }, { enabled })
        fun buzz() {
            haptics.light()
            haptics.selection()
            haptics.longPress()
        }
        buzz()
        assertEquals(listOf(HapticFeedbackConstants.VIRTUAL_KEY, HapticFeedbackConstants.CLOCK_TICK, HapticFeedbackConstants.LONG_PRESS), calls)
        enabled = false
        buzz()
        assertEquals(3, calls.size)
    }
}
