package io.github.mam15mon.dsh.core.trigger

import android.Manifest
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import androidx.core.content.ContextCompat
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import io.github.mam15mon.dsh.R
import io.github.mam15mon.dsh.core.platform.Notifications

/**
 * Lightweight foreground service that only exists while some rule needs runtime-registered
 * broadcasts (Wi-Fi, Bluetooth, power, battery, headset, screen). It never loads the engine.
 */
class RuleMonitorService : Service() {
    private var lastBattery: Int? = null
    // Deliver callbacks on the service thread so a mask change and a callback cannot interleave.
    private val callbackHandler = Handler(Looper.getMainLooper())
    private var wifiCallback: ConnectivityManager.NetworkCallback? = null
    private var wifiMode = 0
    private var activeMask = 0
    private var stdMask = 0
    private var btRegistered = false
    private val wifiNetworks = linkedMapOf<Network, String?>()
    private var wifiSeeded = false
    private var wifiConnected = false
    private var lastSsid: String? = null
    private var defaultNetCallback: ConnectivityManager.NetworkCallback? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            // Sticky broadcasts (headset, battery) replay the current state on registration: that is the
            // baseline, not a transition (otherwise every monitor start fires "unplugged"/"battery" rules).
            val sticky = isInitialStickyBroadcast
            val ev = when (i.action) {
                Intent.ACTION_POWER_CONNECTED -> DeviceEvent.Power(true)
                Intent.ACTION_POWER_DISCONNECTED -> DeviceEvent.Power(false)
                Intent.ACTION_HEADSET_PLUG -> if (sticky) return else DeviceEvent.Headset(i.getIntExtra("state", 0) == 1)
                Intent.ACTION_AIRPLANE_MODE_CHANGED -> if (sticky) return else DeviceEvent.AirplaneMode(i.getBooleanExtra("state", false))
                Intent.ACTION_SCREEN_ON -> DeviceEvent.Screen("on")
                Intent.ACTION_SCREEN_OFF -> DeviceEvent.Screen("off")
                Intent.ACTION_USER_PRESENT -> DeviceEvent.Screen("unlock")
                Intent.ACTION_BATTERY_CHANGED -> {
                    val pct = i.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) * 100 / i.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
                    val charging = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
                    val previous = lastBattery
                    if (pct == previous) return
                    lastBattery = pct
                    if (sticky || previous == null) return
                    DeviceEvent.Battery(pct, previous, charging)
                }
                else -> return
            }
            TriggerEvents.emit(ev)
        }
    }

    private fun netType(caps: NetworkCapabilities?): String = when {
        caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "wifi"
        caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "cellular"
        else -> "offline"
    }

    private fun currentNetType(cm: ConnectivityManager): String =
        netType(cm.activeNetwork?.let(cm::getNetworkCapabilities))

    private fun defaultNetCallback(cm: ConnectivityManager) = object : ConnectivityManager.NetworkCallback() {
        private var lastType = currentNetType(cm)
        private var currentNetwork: Network? = null

        override fun onAvailable(network: Network) {
            if (this !== defaultNetCallback) return
            currentNetwork = network
            // Android follows onAvailable with onCapabilitiesChanged for this network.
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (this === defaultNetCallback && network == currentNetwork) emitChange(netType(caps))
        }

        override fun onLost(network: Network) {
            if (this !== defaultNetCallback || network != currentNetwork) return
            currentNetwork = null
            emitChange(currentNetType(cm))
        }

        private fun emitChange(type: String) {
            if (type == lastType) return
            lastType = type
            TriggerEvents.emit(DeviceEvent.Network(type))
        }
    }

    /**
     * Bluetooth ACL broadcasts come from the Bluetooth process (its own uid), which a NOT_EXPORTED
     * receiver refuses; they are also protected by BLUETOOTH_CONNECT on Android 12+, so only the
     * system can send them to us. Hence a separate, exported receiver.
     */
    private val btReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.action != BluetoothDevice.ACTION_ACL_CONNECTED && i.action != BluetoothDevice.ACTION_ACL_DISCONNECTED) return
            @Suppress("DEPRECATION") val d = i.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
            val canName = Build.VERSION.SDK_INT < 31 || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
            val name = if (canName) runCatching { d?.name }.getOrNull() else null
            TriggerEvents.emit(DeviceEvent.Bluetooth(i.action == BluetoothDevice.ACTION_ACL_CONNECTED, name))
        }
    }

    private fun wifiSsid(caps: NetworkCapabilities): String? {
        val info = if (Build.VERSION.SDK_INT >= 31) caps.transportInfo as? WifiInfo
            else legacyWifiInfo()
        return info?.ssid?.trim('"')?.takeIf { it != "<unknown ssid>" && it.isNotEmpty() }
    }

    @Suppress("DEPRECATION")
    private fun legacyWifiInfo(): WifiInfo? =
        runCatching { getSystemService(WifiManager::class.java).connectionInfo }.getOrNull()

    private fun onWifiConnected(ssid: String?) {
        if (!wifiSeeded) {
            wifiSeeded = true
            wifiConnected = true
            lastSsid = ssid
            return
        }
        if (wifiConnected && (ssid == null || ssid == lastSsid)) return
        wifiConnected = true
        lastSsid = ssid
        TriggerEvents.emit(DeviceEvent.Wifi(true, ssid))
    }

    private fun connectionOnlyCallback() = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (this !== wifiCallback) return
            wifiNetworks.putIfAbsent(network, null)
            onWifiConnected(null)
        }

        override fun onLost(network: Network) {
            if (this === wifiCallback) onWifiLost(network)
        }
    }

    private inner class SsidCallback : ConnectivityManager.NetworkCallback {
        constructor() : super()

        @RequiresApi(31)
        constructor(flags: Int) : super(flags)

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (this !== wifiCallback) return
            val ssid = wifiSsid(caps)
            wifiNetworks[network] = ssid ?: wifiNetworks[network]
            // With overlapping Wi-Fi networks, updates from the older one do not change the current SSID.
            if (wifiNetworks.keys.last() == network) onWifiConnected(wifiNetworks[network])
        }

        override fun onLost(network: Network) {
            if (this === wifiCallback) onWifiLost(network)
        }
    }

    private fun onWifiLost(network: Network) {
        if (!wifiNetworks.containsKey(network)) return
        val current = wifiNetworks.keys.last() == network
        wifiNetworks.remove(network)
        if (wifiNetworks.isNotEmpty()) {
            if (current) onWifiConnected(wifiNetworks.values.last())
            return
        }
        if (!wifiSeeded || wifiConnected) {
            wifiSeeded = true
            wifiConnected = false
            val prev = lastSsid
            lastSsid = null
            TriggerEvents.emit(DeviceEvent.Wifi(false, prev))
        }
    }

    override fun onCreate() {
        super.onCreate()
        running = true
        runCatching {
            startForeground(Notifications.ID_MONITOR, NotificationCompat.Builder(this, Notifications.CHANNEL_MONITOR)
                .setSmallIcon(R.drawable.ic_stat_dsh).setContentTitle(getString(R.string.monitor_running)).setOngoing(true).setSilent(true)
                .setShowWhen(false).setPriority(NotificationCompat.PRIORITY_MIN)
                .setContentIntent(Notifications.openAutomations(this))
                .addAction(0, getString(R.string.notif_hide_channel), Notifications.openChannelSettings(this, Notifications.CHANNEL_MONITOR))
                .build(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        }.onFailure { android.util.Log.w("RuleMonitorService", "startForeground refused", it); lastStartRefused = true; running = false; stopSelf(); return }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!running) return START_NOT_STICKY
        val mask = intent?.getIntExtra(EXTRA_MASK, currentMask) ?: currentMask
        if (mask == 0) {
            stopSelf()
            return START_NOT_STICKY
        }
        applyMask(mask)
        return START_STICKY
    }

    private fun applyMask(mask: Int) {
        if (mask == activeMask) return
        val nextStd = mask and (
            RuleMatcher.FLAG_POWER or RuleMatcher.FLAG_BATTERY or RuleMatcher.FLAG_HEADSET or
                RuleMatcher.FLAG_SCREEN or RuleMatcher.FLAG_AIRPLANE
            )
        if (nextStd != stdMask) {
            if (stdMask != 0) runCatching { unregisterReceiver(receiver) }
            if ((nextStd and RuleMatcher.FLAG_BATTERY) == 0) lastBattery = null
            if (nextStd != 0) {
                val filter = IntentFilter().apply {
                    if ((nextStd and RuleMatcher.FLAG_POWER) != 0) {
                        addAction(Intent.ACTION_POWER_CONNECTED)
                        addAction(Intent.ACTION_POWER_DISCONNECTED)
                    }
                    if ((nextStd and RuleMatcher.FLAG_HEADSET) != 0) addAction(Intent.ACTION_HEADSET_PLUG)
                    if ((nextStd and RuleMatcher.FLAG_AIRPLANE) != 0) addAction(Intent.ACTION_AIRPLANE_MODE_CHANGED)
                    if ((nextStd and RuleMatcher.FLAG_SCREEN) != 0) {
                        addAction(Intent.ACTION_SCREEN_ON)
                        addAction(Intent.ACTION_SCREEN_OFF)
                        addAction(Intent.ACTION_USER_PRESENT)
                    }
                    if ((nextStd and RuleMatcher.FLAG_BATTERY) != 0) addAction(Intent.ACTION_BATTERY_CHANGED)
                }
                ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            }
            stdMask = nextStd
        }

        val wantBt = (mask and RuleMatcher.FLAG_BLUETOOTH) != 0
        if (wantBt != btRegistered) {
            if (wantBt) {
                ContextCompat.registerReceiver(this, btReceiver, IntentFilter().apply {
                    addAction(BluetoothDevice.ACTION_ACL_CONNECTED); addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
                }, ContextCompat.RECEIVER_EXPORTED)
                btRegistered = true
            } else {
                runCatching { unregisterReceiver(btReceiver) }
                btRegistered = false
            }
        }

        val cm = getSystemService(ConnectivityManager::class.java)
        val nextWifiMode = mask and (RuleMatcher.FLAG_WIFI or RuleMatcher.FLAG_WIFI_SSID)
        if (nextWifiMode != wifiMode) {
            stopWifiCallback(cm)
            if ((nextWifiMode and RuleMatcher.FLAG_WIFI) != 0) {
                runCatching {
                    startWifiCallback(cm, includeSsid = (nextWifiMode and RuleMatcher.FLAG_WIFI_SSID) != 0)
                    wifiMode = nextWifiMode
                }.onFailure { android.util.Log.w("RuleMonitorService", "network callback", it) }
            }
        }

        val wantNet = (mask and RuleMatcher.FLAG_NETWORK) != 0
        if (wantNet != (defaultNetCallback != null)) {
            if (wantNet) {
                runCatching {
                    val callback = defaultNetCallback(cm)
                    cm.registerDefaultNetworkCallback(callback, callbackHandler)
                    defaultNetCallback = callback
                }.onFailure { android.util.Log.w("RuleMonitorService", "default network callback", it) }
            } else {
                stopDefaultNetCallback(cm)
            }
        }
        if (wifiMode == nextWifiMode && wantNet == (defaultNetCallback != null)) activeMask = mask
        else activeMask = 0
    }

    private fun startWifiCallback(cm: ConnectivityManager, includeSsid: Boolean) {
        @Suppress("DEPRECATION")
        val connected = cm.allNetworks.any {
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
        wifiSeeded = !connected
        wifiConnected = connected
        val callback = when {
            !includeSsid -> connectionOnlyCallback()
            Build.VERSION.SDK_INT >= 31 -> SsidCallback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO)
            else -> SsidCallback()
        }
        cm.registerNetworkCallback(
            NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
            callback, callbackHandler,
        )
        wifiCallback = callback
    }

    private fun stopWifiCallback(cm: ConnectivityManager) {
        wifiCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        wifiCallback = null
        wifiMode = 0
        wifiNetworks.clear()
        lastSsid = null
    }

    private fun stopDefaultNetCallback(cm: ConnectivityManager) {
        defaultNetCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        defaultNetCallback = null
    }

    override fun onDestroy() {
        running = false
        if (stdMask != 0) runCatching { unregisterReceiver(receiver) }
        if (btRegistered) runCatching { unregisterReceiver(btReceiver) }
        val cm = getSystemService(ConnectivityManager::class.java)
        stopWifiCallback(cm)
        stopDefaultNetCallback(cm)
        stdMask = 0
        btRegistered = false
        activeMask = 0
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val EXTRA_MASK = "monitor_mask"
        @Volatile private var currentMask = 0
        /** Whether the monitor is up (Doctor). */
        @Volatile var running = false
            private set
        /** Set when Android refused to start it from the background (Doctor explains the battery exemption). */
        @Volatile var lastStartRefused = false
            private set

        fun setRunning(context: Context, mask: Int) {
            currentMask = mask
            val i = Intent(context, RuleMonitorService::class.java).putExtra(EXTRA_MASK, mask)
            if (mask != 0) {
                lastStartRefused = runCatching { context.startForegroundService(i) }
                    .onFailure { android.util.Log.w("RuleMonitorService", "start refused", it) }.isFailure
            } else context.stopService(i)
        }
    }
}
