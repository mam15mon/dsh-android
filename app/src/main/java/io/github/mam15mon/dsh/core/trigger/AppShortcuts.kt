package io.github.mam15mon.dsh.core.trigger

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import io.github.mam15mon.dsh.R
import io.github.mam15mon.dsh.core.data.RuleEntity
import io.github.mam15mon.dsh.core.model.RuleSpec
import io.github.mam15mon.dsh.core.model.Trigger
import io.github.mam15mon.dsh.feature.automation.ShortcutRunActivity
import io.github.mam15mon.dsh.feature.settings.BallToggleActivity
import java.util.UUID

/**
 * Manages Android launcher long-press dynamic shortcuts (quick/pinned automations) and pinned
 * desktop shortcuts for one-tap rule execution without opening a full conversation UI.
 */
object AppShortcuts {
    private const val PREFS_NAME = "dsh_shortcut_auth"
    private const val KEY_TOKEN = "token"
    private const val KEY_BALL_ENABLED = "ball_enabled"
    private const val MAX_DYNAMIC = 2
    private const val BALL_SHORTCUT_ID = "toggle_ball"
    private const val ACTION_TOGGLE_BALL = "io.github.mam15mon.dsh.TOGGLE_BALL_SHORTCUT"

    fun isValidToken(context: Context, intent: Intent?): Boolean {
        val provided = intent?.getStringExtra(ShortcutRunActivity.EXTRA_TOKEN) ?: return false
        return provided == token(context)
    }

    internal fun buildRuleRunIntent(context: Context, ruleId: Long): Intent =
        Intent(context, ShortcutRunActivity::class.java)
            .setAction(ShortcutRunActivity.ACTION_RUN_RULE)
            .setData(Uri.parse("dsh-rule://run/$ruleId"))
            .putExtra(ShortcutRunActivity.EXTRA_RULE_ID, ruleId)
            .putExtra(ShortcutRunActivity.EXTRA_TOKEN, token(context))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)

    /**
     * The long-press 开启/关闭悬浮球 entry. Its label always offers the opposite of the current
     * state, so [syncBallShortcut] must republish it whenever the setting changes.
     */
    fun syncBallShortcut(context: Context, enabled: Boolean) {
        runCatching {
            rememberBallState(context, enabled)
            val others = ShortcutManagerCompat.getDynamicShortcuts(context).filter { it.id != BALL_SHORTCUT_ID }
            ShortcutManagerCompat.setDynamicShortcuts(context, listOf(ballShortcut(context, enabled)) + others)
        }
    }

    /**
     * Seeds the label state for the next [syncDynamicShortcuts] publish. Startup uses this instead of
     * [syncBallShortcut] so the rule sync publishes the ball shortcut once, with the stored setting.
     */
    fun rememberBallState(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_BALL_ENABLED, enabled).apply()
    }

    private fun ballShortcut(context: Context, enabled: Boolean): ShortcutInfoCompat {
        val label = context.getString(if (enabled) R.string.shortcut_ball_off else R.string.shortcut_ball_on)
        return ShortcutInfoCompat.Builder(context, BALL_SHORTCUT_ID)
            .setShortLabel(label)
            .setLongLabel(label)
            .setIcon(IconCompat.createWithResource(context, R.mipmap.ic_launcher))
            .setIntent(
                Intent(context, BallToggleActivity::class.java)
                    .setAction(ACTION_TOGGLE_BALL)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            .setRank(0)
            .build()
    }

    /**
     * Publishes the 悬浮球 toggle plus up to [MAX_DYNAMIC] manual or pinned rules alongside the 3
     * static shortcuts in `res/xml/shortcuts.xml` so long-pressing the app icon offers one-tap
     * automation runs.
     */
    fun syncDynamicShortcuts(context: Context, candidates: List<Pair<RuleEntity, RuleSpec>>) {
        runCatching {
            val ranked = candidates
                .filter { (e, s) -> e.enabled || s.allTriggers.all { it is Trigger.Manual } }
                .filter { (_, s) -> s.allTriggers.any { it is Trigger.Manual } || s.pinned }
                .sortedWith(
                    compareByDescending<Pair<RuleEntity, RuleSpec>> { (_, s) -> s.allTriggers.all { it is Trigger.Manual } && s.pinned }
                        .thenByDescending { (_, s) -> s.allTriggers.all { it is Trigger.Manual } }
                        .thenByDescending { (_, s) -> s.pinned }
                        .thenBy { (_, s) -> s.sortOrder ?: Int.MAX_VALUE }
                        .thenByDescending { (e, _) -> e.lastFiredAt ?: 0L }
                        .thenByDescending { (e, _) -> e.createdAt },
                )
                .take(MAX_DYNAMIC)

            val shortcuts = listOf(ballShortcut(context, prefs(context).getBoolean(KEY_BALL_ENABLED, false))) +
                ranked.mapIndexed { idx, (entity, spec) ->
                    val label = spec.name.ifBlank { context.getString(R.string.automation) }
                    ShortcutInfoCompat.Builder(context, "dyn_rule_${entity.id}")
                        .setShortLabel(label.take(24))
                        .setLongLabel(label.take(64))
                        .setIcon(IconCompat.createWithResource(context, R.mipmap.ic_launcher))
                        .setIntent(buildRuleRunIntent(context, entity.id))
                        .setRank(idx + 1)
                        .build()
                }
            ShortcutManagerCompat.setDynamicShortcuts(context, shortcuts)
        }
    }

    fun canPinShortcut(context: Context): Boolean =
        runCatching { ShortcutManagerCompat.isRequestPinShortcutSupported(context) }.getOrDefault(false)

    fun pinRuleShortcut(context: Context, ruleId: Long, name: String): Boolean = runCatching {
        if (!ShortcutManagerCompat.isRequestPinShortcutSupported(context)) return false
        val label = name.trim().ifEmpty { context.getString(R.string.automation) }
        val info = ShortcutInfoCompat.Builder(context, "pinned_rule_$ruleId")
            .setShortLabel(label.take(24))
            .setLongLabel(label.take(64))
            .setIcon(IconCompat.createWithResource(context, R.mipmap.ic_launcher))
            .setIntent(buildRuleRunIntent(context, ruleId))
            .build()
        ShortcutManagerCompat.requestPinShortcut(context, info, null)
    }.getOrDefault(false)

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun token(context: Context): String {
        val prefs = prefs(context)
        prefs.getString(KEY_TOKEN, null)?.let { return it }
        return UUID.randomUUID().toString().also { prefs.edit().putString(KEY_TOKEN, it).apply() }
    }
}
