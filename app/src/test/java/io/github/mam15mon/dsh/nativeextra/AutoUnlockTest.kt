package io.github.mam15mon.dsh.nativeextra

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoUnlockTest {
    @Test fun validatesNumericPinLengthAndDigits() {
        assertTrue(AutoUnlock.isValidPin("1234"))
        assertTrue(AutoUnlock.isValidPin("000000"))
        assertTrue(AutoUnlock.isValidPin("1234567890123456"))
        assertFalse(AutoUnlock.isValidPin(""))
        assertFalse(AutoUnlock.isValidPin("123"))
        assertFalse(AutoUnlock.isValidPin("12345678901234567"))
        assertFalse(AutoUnlock.isValidPin("12a4"))
        assertFalse(AutoUnlock.isValidPin("12 4"))
    }

    @Test fun mapsDigitsToAndroidKeycodes() {
        assertEquals(
            listOf(7, 8, 9, 10, 11, 12, 13, 14, 15, 16),
            AutoUnlock.pinKeyEvents("0123456789"),
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsInvalidPinForKeyEvents() {
        AutoUnlock.pinKeyEvents("12ab")
    }
}
