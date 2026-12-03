package io.github.mam15mon.dsh.core.trigger

import android.app.Application
import android.content.Intent
import android.provider.Settings
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.test.core.app.ApplicationProvider
import io.github.mam15mon.dsh.R
import io.github.mam15mon.dsh.core.data.RuleEntity
import io.github.mam15mon.dsh.core.model.RuleAction
import io.github.mam15mon.dsh.core.model.RuleSpec
import io.github.mam15mon.dsh.core.model.Step
import io.github.mam15mon.dsh.core.model.Trigger
import io.github.mam15mon.dsh.core.platform.Notifications
import io.github.mam15mon.dsh.feature.automation.RuleDevicePickers
import io.github.mam15mon.dsh.feature.automation.WifiReadResult
import io.github.mam15mon.dsh.feature.automation.ShortcutRunActivity
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [36])
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@Suppress("DEPRECATION") @SQLiteMode(SQLiteMode.Mode.LEGACY)
class AppShortcutsAndNotificationsTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    private fun dummyAction() = RuleAction.Steps(
        listOf(Step("sound_mode", buildJsonObject { put("mode", "silent") })),
    )

    @Test fun shortcutIntentCarriesValidPerInstallTokenAndRejectsForgedTokens() {
        val intent = AppShortcuts.buildRuleRunIntent(app, 42L)
        assertEquals(ShortcutRunActivity.ACTION_RUN_RULE, intent.action)
        assertEquals(42L, intent.getLongExtra(ShortcutRunActivity.EXTRA_RULE_ID, -1L))
        assertTrue(AppShortcuts.isValidToken(app, intent))

        val forged = Intent(intent).putExtra(ShortcutRunActivity.EXTRA_TOKEN, "forged-token")
        assertFalse(AppShortcuts.isValidToken(app, forged))
        assertFalse(AppShortcuts.isValidToken(app, null))
    }

    @Test fun dynamicShortcutsPrioritizePinnedManualAndLimitToTwo() {
        val candidates = listOf(
            RuleEntity(id = 1, enabled = true, specJson = "{}") to RuleSpec(
                name = "Boot check",
                trigger = Trigger.Boot,
                pinned = true,
                action = dummyAction(),
            ),
            RuleEntity(id = 2, enabled = true, specJson = "{}") to RuleSpec(
                name = "Manual normal",
                trigger = Trigger.Manual,
                pinned = false,
                action = dummyAction(),
            ),
            RuleEntity(id = 3, enabled = false, specJson = "{}") to RuleSpec(
                name = "Pinned manual",
                trigger = Trigger.Manual,
                pinned = true,
                action = dummyAction(),
            ),
        )

        AppShortcuts.syncDynamicShortcuts(app, candidates)
        val published = ShortcutManagerCompat.getDynamicShortcuts(app).sortedBy { it.rank }
        assertEquals(listOf("toggle_ball", "dyn_rule_3", "dyn_rule_2"), published.map { it.id })
        assertEquals(listOf(0, 1, 2), published.map { it.rank })
    }

    @Test fun ballShortcutLabelOffersTheOppositeAction() {
        val ball = { ShortcutManagerCompat.getDynamicShortcuts(app).single { it.id == "toggle_ball" }.shortLabel.toString() }
        AppShortcuts.syncBallShortcut(app, false)
        assertEquals(app.getString(R.string.shortcut_ball_on), ball())
        AppShortcuts.syncBallShortcut(app, true)
        assertEquals(app.getString(R.string.shortcut_ball_off), ball())
    }

    @Test fun channelSettingsIntentTargetsRequestedNotificationChannel() {
        val intent = Notifications.channelSettingsIntent(app, Notifications.CHANNEL_MONITOR)
        assertEquals(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS, intent.action)
        assertEquals(app.packageName, intent.getStringExtra(Settings.EXTRA_APP_PACKAGE))
        assertEquals(Notifications.CHANNEL_MONITOR, intent.getStringExtra(Settings.EXTRA_CHANNEL_ID))
    }

    @Test fun readCurrentWifiReturnsNotConnectedWithoutWifiTransport() {
        assertEquals(WifiReadResult.NotConnected, RuleDevicePickers.readCurrentWifi(app))
    }
}
