package io.github.mam15mon.dsh.feature.automation

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import io.github.mam15mon.dsh.R
import io.github.mam15mon.dsh.core.designsystem.BtnSize
import io.github.mam15mon.dsh.core.designsystem.BtnVariant
import io.github.mam15mon.dsh.core.designsystem.DButton
import io.github.mam15mon.dsh.core.designsystem.DDialog
import io.github.mam15mon.dsh.core.designsystem.DIcon
import io.github.mam15mon.dsh.core.designsystem.DInput
import io.github.mam15mon.dsh.core.designsystem.Dsh
import io.github.mam15mon.dsh.core.designsystem.DshType
import io.github.mam15mon.dsh.core.designsystem.EmptyNote
import io.github.mam15mon.dsh.core.designsystem.Radius
import io.github.mam15mon.dsh.core.designsystem.Segmented
import io.github.mam15mon.dsh.core.designsystem.SettingsRow
import io.github.mam15mon.dsh.core.designsystem.Spinner
import io.github.mam15mon.dsh.core.platform.Locator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.Collator

private data class InstalledAppEntry(
    val info: ApplicationInfo,
    val label: String,
    val packageName: String,
) {
    val isSystem: Boolean get() = info.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
}

private val RuleAppIconCache = LruCache<String, ImageBitmap>(128)

@Composable
internal fun RuleAppPickerDialog(
    zh: Boolean,
    onDismiss: () -> Unit,
    onSelect: (packageName: String, label: String) -> Unit,
) {
    val c = Dsh.colors
    val context = LocalContext.current
    var apps by remember { mutableStateOf<List<InstalledAppEntry>?>(null) }
    var query by remember { mutableStateOf("") }
    var tab by remember { mutableIntStateOf(0) }
    val tabs = if (zh) listOf("用户应用", "全部", "系统应用") else listOf("User", "All", "System")

    LaunchedEffect(Unit) {
        apps = withContext(Dispatchers.IO) {
            val pm = context.packageManager
            val collator = Collator.getInstance()
            pm.getInstalledApplications(0)
                .map { InstalledAppEntry(it, it.loadLabel(pm).toString(), it.packageName) }
                .sortedWith { a, b ->
                    collator.compare(a.label, b.label).takeIf { it != 0 }
                        ?: a.packageName.compareTo(b.packageName)
                }
        }
    }

    val filtered = remember(apps, query, tab) {
        val text = query.trim()
        apps.orEmpty().filter { app ->
            val tabOk = when (tab) {
                0 -> !app.isSystem
                2 -> app.isSystem
                else -> true
            }
            tabOk && (text.isEmpty() || app.label.contains(text, true) || app.packageName.contains(text, true))
        }
    }

    DDialog(
        onDismiss = onDismiss,
        title = if (zh) "选择应用" else "Select app",
        buttons = {
            DButton(stringResource(R.string.cancel), onDismiss, variant = BtnVariant.Outline, size = BtnSize.Sm)
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            DInput(
                query,
                { query = it },
                placeholder = if (zh) "搜索应用名称或包名" else "Search app or package",
                minHeight = 36.dp,
            )
            Segmented(tabs, tab, { tab = it }, Modifier.fillMaxWidth())
            when {
                apps == null -> Box(
                    Modifier.fillMaxWidth().padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Spinner(20.dp)
                }
                filtered.isEmpty() -> EmptyNote(if (zh) "没有匹配的应用" else "No matching apps")
                else -> LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp)) {
                    itemsIndexed(filtered, key = { _, app -> app.packageName }) { idx, app ->
                        val icon by produceState<ImageBitmap?>(RuleAppIconCache.get(app.packageName), app.packageName) {
                            if (value != null) return@produceState
                            value = withContext(Dispatchers.IO) {
                                runCatching { app.info.loadIcon(context.packageManager).toBitmap(96, 96).asImageBitmap() }.getOrNull()
                                    ?.also { RuleAppIconCache.put(app.packageName, it) }
                            }
                        }
                        SettingsRow(
                            title = app.label,
                            description = app.packageName,
                            divider = idx > 0,
                            onClick = { onSelect(app.packageName, app.label) },
                            leading = {
                                val bmp = icon
                                if (bmp != null) {
                                    Image(bmp, null, Modifier.size(28.dp).clip(Radius.sm))
                                } else {
                                    DIcon(R.drawable.dsw_apps_add_outline, size = 18.dp, tint = c.labelSecondary)
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

internal sealed interface WifiReadResult {
    data class Connected(val ssid: String) : WifiReadResult
    data object ConnectedHidden : WifiReadResult
    data object NotConnected : WifiReadResult
}

internal sealed interface BtReadResult {
    data class Ok(val names: List<String>) : BtReadResult
    data object PermissionMissing : BtReadResult
    data object Unavailable : BtReadResult
}

internal data class LocationFixResult(
    val lat: Double,
    val lng: Double,
    val address: String?,
)

internal object RuleDevicePickers {
    @Suppress("DEPRECATION")
    fun readCurrentWifi(context: Context): WifiReadResult = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
            ?.takeIf { it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) }
            ?: return WifiReadResult.NotConnected
        val info = if (Build.VERSION.SDK_INT >= 31) caps.transportInfo as? WifiInfo
        else context.getSystemService(WifiManager::class.java).connectionInfo
        val ssid = info?.ssid?.trim('"')?.takeIf { it.isNotEmpty() && it != "<unknown ssid>" }
        if (ssid != null) WifiReadResult.Connected(ssid) else WifiReadResult.ConnectedHidden
    }.getOrDefault(WifiReadResult.NotConnected)

    @SuppressLint("MissingPermission")
    fun readPairedBluetooth(context: Context): BtReadResult {
        if (Build.VERSION.SDK_INT >= 31 &&
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            return BtReadResult.PermissionMissing
        }
        val adapter = runCatching { context.getSystemService(BluetoothManager::class.java)?.adapter }.getOrNull()
            ?: return BtReadResult.Unavailable
        val names = runCatching {
            adapter.bondedDevices.orEmpty()
                .mapNotNull { it.name?.trim()?.takeIf { n -> n.isNotEmpty() } }
                .distinct()
                .sortedBy { it.lowercase() }
        }.getOrElse { return BtReadResult.Unavailable }
        return BtReadResult.Ok(names)
    }

    fun hasLocationPermission(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    suspend fun fetchCurrentLocation(context: Context): LocationFixResult? {
        if (!hasLocationPermission(context)) return null
        val loc = Locator.current(context, precise = true) ?: return null
        val addr = runCatching { Locator.address(context, loc.latitude, loc.longitude) }.getOrNull()
        return LocationFixResult(loc.latitude, loc.longitude, addr)
    }
}
