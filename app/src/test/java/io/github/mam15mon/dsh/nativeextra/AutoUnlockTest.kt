package io.github.mam15mon.dsh.nativeextra

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoUnlockTest {
    @Test fun layoutSerializationRoundTripsWithAndWithoutSwitch() {
        val keys = mapOf('0' to (10 to 20), '9' to (30 to 40))
        for (target in listOf(null, 100 to 200)) {
            val layout = KeyguardLayout("1256x2808", target, keys)
            assertEquals(layout, AutoUnlock.parseLayout(AutoUnlock.serializeLayout(layout)))
        }
        val empty = KeyguardLayout("1256x2808", null, emptyMap())
        assertEquals(empty, AutoUnlock.parseLayout(AutoUnlock.serializeLayout(empty)))
    }

    @Test fun rejectsInvalidLayouts() {
        for (raw in listOf(null, "", "1256x2808|-", "bad|-|0,1,2", "1256x2808|bad|0,1,2",
            "1256x2808|-|a,1,2", "1256x2808|-|0,-1,2", "1256x2808|-|0,1,2;0,3,4",
            "1256x2808|-|0,2147483648,2")) {
            assertNull(AutoUnlock.parseLayout(raw))
        }
    }

    @Test fun findsPinSwitchOnHonorAndByLabel() {
        val honor = """<hierarchy><node index="0" text="密码解锁" resource-id="com.android.systemui:id/pin_button" content-desc="密码解锁" bounds="[120,1800][360,1900]" /></hierarchy>"""
        assertEquals(240 to 1850, AutoUnlock.findPinSwitchTarget(honor))
        for (label in listOf("密码解锁", "使用密码", "Use PIN", "Use password")) {
            assertEquals(20 to 30, AutoUnlock.findPinSwitchTarget("""<node content-desc="$label" bounds="[10,20][30,40]" />"""))
            assertEquals(20 to 30, AutoUnlock.findPinSwitchTarget("""<node text="$label" bounds="[10,20][30,40]" />"""))
        }
        assertEquals(20 to 30, AutoUnlock.findPinSwitchTarget("""<node resource-id="com.android.systemui:id/pin_button" bounds="[10,20][30,40]" />"""))
        assertNull(AutoUnlock.findPinSwitchTarget("""<node resource-id="com.android.systemui:id/pin_button_extra" bounds="[10,20][30,40]" />"""))
        assertNull(AutoUnlock.findPinSwitchTarget("""<node text="使用密码" bounds="invalid" />"""))
    }

    @Test fun findsHonorPinKeysAndIgnoresInvalidNodes() {
        val nodes = (0..9).joinToString("") { digit ->
            """<node index="$digit" text="$digit" resource-id="com.android.systemui:id/key$digit" content-desc="$digit" bounds="[${digit * 100},100][${digit * 100 + 80},200]" />"""
        }
        val xml = """<hierarchy><node resource-id="com.android.systemui:id/pinEntry" bounds="[0,0][100,100]">$nodes<node resource-id="com.android.systemui:id/key10" bounds="[0,0][1,1]" /><node resource-id="com.android.systemui:id/key2" bounds="bad" /></node></hierarchy>"""
        assertEquals((0..9).associate { ('0' + it) to (it * 100 + 40 to 150) }, AutoUnlock.findPinKeyCoords(xml))
        assertTrue(AutoUnlock.findPinKeyCoords("<hierarchy />").isEmpty())
    }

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
