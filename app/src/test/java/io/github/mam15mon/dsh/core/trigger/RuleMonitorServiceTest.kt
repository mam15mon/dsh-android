package io.github.mam15mon.dsh.core.trigger

import android.app.Application
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [36])
class RuleMonitorServiceTest {
    @Test fun wifiModeChangesReplaceCallbacksAndDestroyUnregistersThem() {
        val controller = Robolectric.buildService(RuleMonitorService::class.java).create()
        val service = controller.get()
        val networks = shadowOf(service.getSystemService(ConnectivityManager::class.java))
        networks.setStrictUnregistration(true)
        fun startMask(mask: Int) {
            service.onStartCommand(Intent().putExtra("monitor_mask", mask), 0, 1)
        }
        fun overridesCapabilities(callback: ConnectivityManager.NetworkCallback): Boolean =
            callback.javaClass.getMethod("onCapabilitiesChanged", Network::class.java, NetworkCapabilities::class.java)
                .declaringClass != ConnectivityManager.NetworkCallback::class.java

        val callbackFlags = ConnectivityManager.NetworkCallback::class.java.getDeclaredField("mFlags")
            .apply { isAccessible = true }

        try {
            startMask(RuleMatcher.FLAG_WIFI)
            val plain = networks.networkCallbacks.single()
            assertFalse(overridesCapabilities(plain))
            assertEquals(0, callbackFlags.getInt(plain))

            startMask(RuleMatcher.FLAG_WIFI or RuleMatcher.FLAG_WIFI_SSID)
            val withSsid = networks.networkCallbacks.single()
            assertNotSame(plain, withSsid)
            assertTrue(overridesCapabilities(withSsid))
            assertEquals(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO, callbackFlags.getInt(withSsid))

            startMask(RuleMatcher.FLAG_WIFI)
            val plainAgain = networks.networkCallbacks.single()
            assertNotSame(withSsid, plainAgain)
            assertFalse(overridesCapabilities(plainAgain))
            assertEquals(0, callbackFlags.getInt(plainAgain))
        } finally {
            controller.destroy()
        }
        assertTrue(networks.networkCallbacks.isEmpty())
    }
}
