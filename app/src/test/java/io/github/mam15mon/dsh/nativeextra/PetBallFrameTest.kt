package io.github.mam15mon.dsh.nativeextra

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PetBallFrameTest {
    @Test fun idleAndErrorAreStaticAndActivePosesUseReducedFrameRate() {
        assertNull(petFrameDelayMs(BallVisualState.IDLE, 0))
        assertNull(petFrameDelayMs(BallVisualState.ERROR, 0))
        assertEquals(66L, petFrameDelayMs(BallVisualState.WORKING, 60_000))
        assertEquals(66L, petFrameDelayMs(BallVisualState.WAITING, 60_000))
    }

    @Test fun doneDrawsAFinalFrameAndStops() {
        assertEquals(66L, petFrameDelayMs(BallVisualState.DONE, 0))
        assertEquals(1L, petFrameDelayMs(BallVisualState.DONE, 649))
        assertNull(petFrameDelayMs(BallVisualState.DONE, 650))
        assertNull(petFrameDelayMs(BallVisualState.DONE, 651))
    }
}
