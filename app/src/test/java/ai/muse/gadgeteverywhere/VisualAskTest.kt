package ai.muse.gadgeteverywhere

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VisualAskTest {
    @Test fun theAskWordsMatch() {
        assertTrue(VisualAsk.wantsPhoto("幫我看這是什麼"))
        assertTrue(VisualAsk.wantsPhoto("看看窗外"))
        assertTrue(VisualAsk.wantsPhoto("這是什麼東西"))
        assertTrue(VisualAsk.wantsPhoto("你看一下這個"))
    }

    @Test fun plainTalkDoesNotMatch() {
        assertFalse(VisualAsk.wantsPhoto("今天天氣如何"))
        assertFalse(VisualAsk.wantsPhoto("提醒我明天買牛奶"))
        assertFalse(VisualAsk.wantsPhoto(""))
    }

    /** The camera screen's still arithmetic: back turns against the display, front with it. */
    @Test fun jpegOrientationFollowsTheLens() {
        assertEquals(90, StandbyCamera.jpegOrientation(sensor = 90, displayDegrees = 0, front = false))
        assertEquals(0, StandbyCamera.jpegOrientation(sensor = 90, displayDegrees = 90, front = false))
        assertEquals(270, StandbyCamera.jpegOrientation(sensor = 270, displayDegrees = 0, front = true))
        assertEquals(0, StandbyCamera.jpegOrientation(sensor = 270, displayDegrees = 90, front = true))
    }
}
