package io.github.mam15mon.dsh.core.trigger

import android.content.Context
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent

/** Raw device events, as seen by receivers/services. */
sealed interface DeviceEvent {
    data class Manual(val ruleId: Long) : DeviceEvent
    data class Time(val ruleId: Long, val triggerIndex: Int = 0, val isEnd: Boolean = false) : DeviceEvent
    data class Wifi(val connected: Boolean, val ssid: String?) : DeviceEvent
    data class Bluetooth(val connected: Boolean, val deviceName: String?) : DeviceEvent
    data class Power(val connected: Boolean) : DeviceEvent
    /** [previous] is the last level the monitor saw (null right after it started). */
    data class Battery(val percent: Int, val previous: Int?, val charging: Boolean) : DeviceEvent
    data class Headset(val plugged: Boolean) : DeviceEvent
    data class Screen(val event: String) : DeviceEvent
    data class Notification(val packageName: String, val title: String, val text: String) : DeviceEvent
    data class AppOpened(val packageName: String) : DeviceEvent
    data class AppClosed(val packageName: String) : DeviceEvent
    data class Geofence(val ruleId: Long, val entering: Boolean, val triggerIndex: Int = 0) : DeviceEvent
    data class Call(val event: String, val number: String?) : DeviceEvent
    data class Sms(val sender: String, val body: String) : DeviceEvent
    data class Network(val type: String) : DeviceEvent
    data class AirplaneMode(val enabled: Boolean) : DeviceEvent
    data object Boot : DeviceEvent
}

@EntryPoint
@InstallIn(SingletonComponent::class)
interface TriggerEntryPoint { fun triggerHub(): TriggerHub }

/** Static funnel from Android components (which are not Hilt-injected everywhere) into [TriggerHub]. */
object TriggerEvents {
    @Volatile private var hub: TriggerHub? = null

    fun init(context: Context) { hub = EntryPointAccessors.fromApplication(context, TriggerEntryPoint::class.java).triggerHub() }

    val needsNotificationEvents: Boolean get() = hub?.needsNotificationEvents == true
    val needsAppEvents: Boolean get() = hub?.needsAppEvents == true

    fun emit(event: DeviceEvent) { runCatching { hub?.onEvent(event) } }
    fun appOpened(pkg: String) = emit(DeviceEvent.AppOpened(pkg))
    fun appClosed(pkg: String) = emit(DeviceEvent.AppClosed(pkg))
    fun notificationPosted(pkg: String, title: String, text: String) = emit(DeviceEvent.Notification(pkg, title, text))
}
