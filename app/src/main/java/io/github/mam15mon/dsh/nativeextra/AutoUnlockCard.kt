package io.github.mam15mon.dsh.nativeextra

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import io.github.mam15mon.dsh.core.designsystem.BtnSize
import io.github.mam15mon.dsh.core.designsystem.BtnVariant
import io.github.mam15mon.dsh.core.designsystem.DButton
import io.github.mam15mon.dsh.core.designsystem.DSwitch
import io.github.mam15mon.dsh.core.designsystem.DotKind
import io.github.mam15mon.dsh.core.designsystem.Dsh
import io.github.mam15mon.dsh.core.designsystem.DshType
import io.github.mam15mon.dsh.core.designsystem.HDivider
import io.github.mam15mon.dsh.core.designsystem.SettingsCard
import io.github.mam15mon.dsh.core.designsystem.SettingsRow
import io.github.mam15mon.dsh.core.designsystem.StateDot
import io.github.mam15mon.dsh.core.designsystem.Tag
import io.github.mam15mon.dsh.core.designsystem.Tone
import kotlinx.coroutines.launch

@EntryPoint
@InstallIn(SingletonComponent::class)
interface AutoUnlockEntryPoint {
    fun autoUnlock(): AutoUnlock
    fun phoneShell(): PhoneShell
}

@Composable
fun AutoUnlockCard() {
    val c = Dsh.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val entry = remember { EntryPointAccessors.fromApplication(context.applicationContext, AutoUnlockEntryPoint::class.java) }
    val autoUnlock = remember { entry.autoUnlock() }
    val shell = remember { entry.phoneShell() }
    val cfg by autoUnlock.config.collectAsStateWithLifecycle()

    var showDialog by remember { mutableStateOf(false) }
    var pinInput by remember { mutableStateOf("") }
    var pinError by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    var statusMsg by remember { mutableStateOf<String?>(null) }

    val shellReady = shell.available
    val active = cfg.enabled && cfg.hasPin && shellReady

    SettingsCard(Modifier.padding(top = 8.dp)) {
        SettingsRow(
            title = "锁屏自动解锁",
            description = "锁屏运行任务时自动输入纯数字 PIN 解锁（Keystore 加密，仅存本机）。",
            divider = false,
            leading = { StateDot(if (active) DotKind.Done else if (cfg.enabled && !shellReady) DotKind.Warn else DotKind.Idle) },
            trailing = {
                DSwitch(
                    checked = cfg.enabled && cfg.hasPin,
                    onChange = { want ->
                        if (want && !cfg.hasPin) {
                            pinInput = ""
                            pinError = null
                            showDialog = true
                        } else {
                            autoUnlock.setEnabled(want)
                        }
                    },
                    enabled = shellReady || cfg.enabled,
                )
            },
        )
        if (cfg.hasPin) {
            SettingsRow(
                title = "完成后自动锁屏",
                description = "仅在本次由自动解锁唤醒时，任务全部结束后自动息屏锁屏。",
                divider = true,
                trailing = {
                    DSwitch(
                        checked = cfg.autoRelock,
                        onChange = autoUnlock::setAutoRelock,
                    )
                },
            )
        }
        HDivider(Modifier.padding(horizontal = 16.dp))
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Tag(
                    text = when {
                        active -> "已启用"
                        cfg.hasPin && !shellReady -> "缺少授权"
                        cfg.hasPin -> "已保存 PIN"
                        else -> "未设置"
                    },
                    tone = when {
                        active -> Tone.Success
                        cfg.hasPin && !shellReady -> Tone.Warn
                        else -> Tone.Neutral
                    },
                )
                Text(
                    text = statusMsg ?: when {
                        !shellReady -> "需要 Root 或 Shizuku 才能发送解锁按键"
                        cfg.hasPin -> "已加密保存纯数字 PIN，重启后解锁过一次即可自动使用"
                        else -> "支持 4–16 位纯数字锁屏 PIN"
                    },
                    modifier = Modifier.weight(1f),
                    style = DshType.xxs12,
                    color = c.labelTertiary,
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                if (cfg.hasPin) {
                    DButton("清除", {
                        autoUnlock.clearPin()
                        statusMsg = "已清除保存的 PIN"
                    }, variant = BtnVariant.Outline, size = BtnSize.Sm)
                    DButton(
                        if (testing) "测试中…" else "测试解锁",
                        {
                            if (testing) return@DButton
                            testing = true
                            statusMsg = "正在息屏并测试自动解锁…"
                            scope.launch {
                                val res = autoUnlock.testUnlockRoundTrip()
                                testing = false
                                statusMsg = res.fold(
                                    onSuccess = { ok -> if (ok) "测试成功：已自动解锁" else "测试失败：锁屏未解除，请确认 PIN 正确或系统未拦截模拟按键" },
                                    onFailure = { e -> "测试失败：${e.message}" },
                                )
                            }
                        },
                        variant = BtnVariant.Outline,
                        size = BtnSize.Sm,
                        enabled = !testing && shellReady && cfg.enabled,
                    )
                }
                DButton(
                    if (cfg.hasPin) "修改 PIN" else "设置 PIN",
                    {
                        pinInput = ""
                        pinError = null
                        showDialog = true
                    },
                    variant = BtnVariant.Outline,
                    size = BtnSize.Sm,
                )
            }
        }
    }

    if (showDialog) {
        AlertDialog(
            onDismissRequest = { showDialog = false },
            title = { Text(if (cfg.hasPin) "修改锁屏 PIN" else "设置锁屏 PIN") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("请输入手机的纯数字锁屏 PIN（4–16 位）。密码会使用 Android Keystore 加密保存，不会上传或写入日志。", style = DshType.xs13, color = c.labelSecondary)
                    OutlinedTextField(
                        value = pinInput,
                        onValueChange = { raw ->
                            pinInput = raw.filter { it in '0'..'9' }.take(16)
                            pinError = null
                        },
                        singleLine = true,
                        label = { Text("数字 PIN") },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                        isError = pinError != null,
                        supportingText = pinError?.let { msg -> { Text(msg) } },
                    )
                }
            },
            confirmButton = {
                DButton("保存", {
                    if (!AutoUnlock.isValidPin(pinInput)) {
                        pinError = "请输入 4–16 位纯数字 PIN"
                        return@DButton
                    }
                    if (autoUnlock.savePin(pinInput)) {
                        pinInput = ""
                        statusMsg = "PIN 已加密保存并开启自动解锁"
                        showDialog = false
                    } else {
                        pinError = "加密保存失败，请重试"
                    }
                }, size = BtnSize.Sm)
            },
            dismissButton = {
                DButton("取消", {
                    pinInput = ""
                    showDialog = false
                }, variant = BtnVariant.Outline, size = BtnSize.Sm)
            },
        )
    }
}
