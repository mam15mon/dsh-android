package io.github.mam15mon.dsh.feature.conversation

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mam15mon.dsh.R
import io.github.mam15mon.dsh.core.designsystem.BtnSize
import io.github.mam15mon.dsh.core.designsystem.BtnVariant
import io.github.mam15mon.dsh.core.designsystem.DButton
import io.github.mam15mon.dsh.core.designsystem.Dsh
import io.github.mam15mon.dsh.core.designsystem.DshType
import io.github.mam15mon.dsh.core.designsystem.Fmt
import io.github.mam15mon.dsh.core.session.BatchStop
import io.github.mam15mon.dsh.core.session.RunHold
import io.github.mam15mon.dsh.core.session.ScreenProgress
import io.github.mam15mon.dsh.core.session.SessionLive
import io.github.mam15mon.dsh.core.session.WaitKind

internal fun WaitKind.label() = when (this) {
    WaitKind.Approval -> R.string.notif_approval_title
    WaitKind.Question -> R.string.waiting_answer_inline
    WaitKind.Permission -> R.string.perm_card_strip
    WaitKind.Takeover -> R.string.takeover_title
}

internal fun ScreenProgress.summary(context: Context): String = buildList {
    if (completed != null) add(if (remaining != null) context.getString(R.string.watch_progress, completed, total, percent, remaining)
        else context.getString(R.string.watch_completed, completed))
    displayId?.let { add(context.getString(if (it == 0) R.string.watch_bound_main else R.string.watch_bound_agent, it)) }
    if (focusChanged) add(context.getString(R.string.watch_focus_changed))
    lastSuccessAt?.let { add(context.getString(R.string.watch_last_success, Fmt.clock(it).substringBefore('.'))) }
    sent?.let { add(context.getString(if (it) R.string.watch_sent else R.string.watch_unsent)) }
    if (sent != null || achieved != null) add(context.getString(when (achieved) {
        true -> R.string.watch_achieved
        false -> R.string.watch_unmet
        null -> R.string.watch_unknown
    }))
    stop?.let { add(context.getString(when (it) {
        BatchStop.Timeout -> R.string.watch_timed_out
        BatchStop.Denied -> R.string.watch_denied
        BatchStop.NotFound -> R.string.watch_not_found
        BatchStop.Unverified -> R.string.watch_unknown
        BatchStop.Cancelled -> R.string.watch_cancelled
        BatchStop.Failed -> R.string.watch_failed
    })) }
    app?.let(::add)
    page?.let(::add)
}.joinToString(" · ")

@Composable
internal fun RunDock(vm: ConversationController, live: SessionLive) {
    val verify = live.watch.unverified && !live.running
    if (!live.running && !live.blocked && !live.hasPendingRequest && !verify) return
    val local = live.hostId == null
    if (!local && !live.blocked) return
    val c = Dsh.colors
    val hold = live.watch.hold
    val id = live.sessionId
    val title = when (hold) {
        RunHold.Manual -> R.string.watch_paused
        RunHold.Timeout -> R.string.watch_timeout
        RunHold.Cancelling -> R.string.watch_cancel_pending
        RunHold.Disconnected -> R.string.watch_lost
        RunHold.Expired -> R.string.watch_expired
        RunHold.Batch -> R.string.watch_batch
        null -> if (verify) R.string.watch_unknown else R.string.watch_task
    }
    val needsReview = hold == RunHold.Expired || hold == RunHold.Disconnected || hold == RunHold.Batch
    val color = when {
        needsReview -> c.warnLabel
        hold != null || live.hasPendingRequest || verify -> c.amber
        else -> c.labelPrimary
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(title), Modifier.weight(1f), style = DshType.s14m, color = color)
            if (local && hold == null && (live.running || live.hasPendingRequest)) DButton(stringResource(R.string.watch_pause), { vm.pauseRun(id) }, size = BtnSize.Sm, variant = BtnVariant.Outline)
            if (hold?.resumable == true) DButton(stringResource(if (local) R.string.continue_ else R.string.watch_return_request), { vm.resumeRun(id) }, size = BtnSize.Sm)
            if (needsReview && !live.running) DButton(stringResource(R.string.watch_review), { vm.reviewRun(id) }, size = BtnSize.Sm)
            if (local && hold != RunHold.Cancelling && (live.running || hold?.resumable == true))
                DButton(stringResource(R.string.cancel), { vm.cancelRun(id) }, size = BtnSize.Sm, variant = BtnVariant.Ghost)
        }
        if (verify && !live.blocked)
            Text(stringResource(R.string.watch_verify_read), style = DshType.xs13, color = c.labelSecondary)
        live.watch.blockedOn?.let { Text(stringResource(it.label()), style = DshType.xs13, color = c.amber) }
        live.watch.batch?.let { Text(it.summary(LocalContext.current), style = DshType.xs13, color = c.warnLabel) }
        if (needsReview || hold == RunHold.Manual || hold == RunHold.Cancelling)
            Text(stringResource(if (needsReview) R.string.watch_review_hint else R.string.watch_hold_hint), style = DshType.xs13, color = c.labelSecondary)
    }
}
