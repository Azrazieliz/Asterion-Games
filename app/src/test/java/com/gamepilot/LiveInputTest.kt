package com.gamepilot

import com.gamepilot.LiveInput.*
import org.junit.Assert.*
import org.junit.Test

class LiveInputTest {
    private val one = Point(0.14f, 0.62f)
    private val two = Point(0.85f, 0.25f)

    @Test fun timingAndTouchLimitsApplyToWholeGesture() {
        val chord = Gesture(listOf(Contact(one, one, 850), Contact(two, two, 700, 300)))
        assertTrue(chord.fits(2, 1000))
        assertFalse(chord.fits(1, 2000))
        assertFalse(chord.fits(2, 999))
        assertTrue(runCatching { Gesture(listOf(Contact(one, one, 80), Contact(one, two, 500))) }.isFailure)
    }

    @Test fun invalidInputIsRejectedWithoutClampingToAnUnrelatedButton() {
        for (x in listOf(-0.2f, Float.NaN, 1f, 1.5f, Float.POSITIVE_INFINITY)) {
            assertNull(LiveInput.from(GameAction.Tap(x, 0.5f)))
            assertNull(LiveInput.from(GameAction.Swipe(0.1f, 0.2f, 0.6f, x)))
        }
        assertNull(LiveInput.from(GameAction.Wait(15)))
        assertNull(LiveInput.from(GameAction.Tap(0.1f, 0.2f, -1)))
        val gesture = LiveInput.from(GameAction.Swipe(one.x, one.y, two.x, two.y, 881))!!
        assertEquals(Contact(one, two, 881), gesture.contacts.single())
    }

    @Test fun textIsSingleLineAndOnlyAllowedForTextActions() {
        assertTrue(LiveInput.safeText("水晶 shard 42"))
        for (bad in listOf("", " ", "\t!", "name\nconfirm", "hello\u0000", "hello\u2029", "x".repeat(161))) {
            assertTrue(runCatching { Accessible(one, Operation.TEXT, "search", bad) }.isFailure)
        }
        assertTrue(runCatching { Accessible(one, Operation.BACK, "menu", "abc") }.isFailure)
    }
}
