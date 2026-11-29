package io.github.mam15mon.dsh.feature.automation

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import io.github.mam15mon.dsh.R
import io.github.mam15mon.dsh.core.trigger.AppShortcuts
import io.github.mam15mon.dsh.core.trigger.TriggerHub
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Translucent trampoline invoked from desktop pinned shortcuts or app-icon long-press shortcuts.
 * Validates the per-install shortcut token, runs the rule without stealing focus, shows a brief
 * Toast, and exits immediately.
 */
@AndroidEntryPoint
class ShortcutRunActivity : ComponentActivity() {
    @Inject lateinit var hub: TriggerHub

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!AppShortcuts.isValidToken(this, intent)) {
            finish()
            return
        }
        val ruleId = intent?.getLongExtra(EXTRA_RULE_ID, -1L) ?: -1L
        if (ruleId <= 0L) {
            finish()
            return
        }
        lifecycleScope.launch {
            try {
                val (name, res) = hub.runFromShortcut(ruleId)
                val display = name.ifBlank { getString(R.string.automation) }
                val msg = if (res.ok) getString(R.string.rule_shortcut_started, display)
                else getString(R.string.rule_run_steps_fail, display, res.message)
                Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
            } finally {
                finish()
            }
        }
    }

    companion object {
        const val ACTION_RUN_RULE = "io.github.mam15mon.dsh.RUN_RULE_SHORTCUT"
        const val EXTRA_RULE_ID = "rule_id"
        const val EXTRA_TOKEN = "shortcut_token"
    }
}
