package io.github.mam15mon.dsh.feature.settings

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import io.github.mam15mon.dsh.R
import io.github.mam15mon.dsh.core.data.SettingsRepository
import io.github.mam15mon.dsh.core.trigger.AppShortcuts
import io.github.mam15mon.dsh.service.FloatingBallService
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Translucent trampoline behind the app-icon long-press 开启/关闭悬浮球 shortcut: turns the ball
 * off when it is on, otherwise asks for "display over other apps" first and turns it on, then exits.
 */
@AndroidEntryPoint
class BallToggleActivity : ComponentActivity() {
    @Inject lateinit var settings: SettingsRepository

    private val overlayPermission =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { enableAfterGrant() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lifecycleScope.launch {
            when {
                settings.current().floatingBall -> setBall(false)
                Settings.canDrawOverlays(this@BallToggleActivity) -> setBall(true)
                else -> {
                    Toast.makeText(this@BallToggleActivity, R.string.overlay_needed, Toast.LENGTH_LONG).show()
                    runCatching {
                        overlayPermission.launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                    }.onFailure {
                        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                    }
                }
            }
        }
    }

    private fun enableAfterGrant() {
        lifecycleScope.launch {
            if (Settings.canDrawOverlays(this@BallToggleActivity)) setBall(true) else finish()
        }
    }

    private suspend fun setBall(on: Boolean) {
        settings.setFloatingBall(on)
        FloatingBallService.setEnabled(this, on)
        AppShortcuts.syncBallShortcut(this, on)
        Toast.makeText(this, if (on) R.string.ball_shortcut_on else R.string.ball_shortcut_off, Toast.LENGTH_SHORT).show()
        finish()
    }
}