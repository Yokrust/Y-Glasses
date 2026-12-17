package dev.yglasses.app

import android.view.KeyEvent
import dev.yglasses.app.gesture.GlassGestureDetector.Gesture
import dev.yglasses.app.gesture.HudAction
import dev.yglasses.app.gesture.HudInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HudInputTest {
    @Test fun teclas() {
        for (k in listOf(KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_CAMERA)) {
            assertEquals(HudAction.TAP, HudInput.fromKeyCode(k))
        }
        assertEquals(HudAction.DOWN, HudInput.fromKeyCode(KeyEvent.KEYCODE_ESCAPE))
        assertEquals(HudAction.DOWN, HudInput.fromKeyCode(KeyEvent.KEYCODE_BACK))
        assertEquals(HudAction.BACKWARD, HudInput.fromKeyCode(KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals(HudAction.FORWARD, HudInput.fromKeyCode(KeyEvent.KEYCODE_DPAD_RIGHT))
        assertEquals(HudAction.SCAN, HudInput.fromKeyCode(KeyEvent.KEYCODE_S))
        assertEquals(HudAction.TELEPROMPTER, HudInput.fromKeyCode(KeyEvent.KEYCODE_T))
        assertNull(HudInput.fromKeyCode(KeyEvent.KEYCODE_A))
    }

    @Test fun gestos() {
        assertEquals(HudAction.TAP, HudInput.fromGesture(Gesture.TAP))
        assertEquals(HudAction.DOWN, HudInput.fromGesture(Gesture.SWIPE_DOWN))
        assertEquals(HudAction.FORWARD, HudInput.fromGesture(Gesture.SWIPE_FORWARD))
        assertEquals(HudAction.BACKWARD, HudInput.fromGesture(Gesture.SWIPE_BACKWARD))
        assertEquals(HudAction.SCAN, HudInput.fromGesture(Gesture.TWO_FINGER_TAP))
        assertNull(HudInput.fromGesture(Gesture.TAP_AND_HOLD))
        assertEquals(HudAction.TELEPROMPTER, HudInput.fromGesture(Gesture.SWIPE_UP))
    }
}
