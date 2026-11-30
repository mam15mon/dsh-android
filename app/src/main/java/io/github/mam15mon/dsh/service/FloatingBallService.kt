package io.github.mam15mon.dsh.service

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.input.InputManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.RoundedCorner
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import io.github.mam15mon.dsh.nativeextra.*
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import dagger.hilt.android.AndroidEntryPoint
import io.github.mam15mon.dsh.MainActivity
import io.github.mam15mon.dsh.R
import io.github.mam15mon.dsh.core.capability.AgentScreen
import io.github.mam15mon.dsh.core.capability.CapabilityHub
import io.github.mam15mon.dsh.core.capability.LiveCall
import io.github.mam15mon.dsh.core.data.SettingsRepository
import io.github.mam15mon.dsh.core.platform.ActivityStarts
import io.github.mam15mon.dsh.core.platform.Notifications
import io.github.mam15mon.dsh.core.session.Block
import io.github.mam15mon.dsh.core.session.RowStatus
import io.github.mam15mon.dsh.core.session.SessionStore
import io.github.mam15mon.dsh.feature.conversation.ToolPresentation
import io.github.mam15mon.dsh.feature.quick.QuickActivity
import io.github.mam15mon.dsh.feature.quick.ScreenContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import kotlin.math.abs

/**
 * Freely positioned floating button or pet that opens the quick panel; in-app visibility follows BallPrefs.
 * Pulses while a turn runs and turns orange when a conversation waits for the user; a tap then opens that
 * conversation (TapTargets), otherwise the quick panel;
 * a double tap sends the current screen to the quick panel.
 *
 * With 操作时显示状态 on, a one-line capsule beside it says what the running turn does (or that it
 * needs the user, or how it ended), and a glowing border frames the screen while the agent
 * operates the user's own screen. None of them shows in DSH's own screenshots ([withoutOverlays]).
 */
@AndroidEntryPoint
class FloatingBallService : Service() {
    @Inject lateinit var store: SessionStore
    @Inject lateinit var settings: SettingsRepository
    @Inject lateinit var hub: CapabilityHub
    @Inject lateinit var agentScreen: AgentScreen
    @Inject lateinit var quickCapture: BallScreenCapture
    private var capturingScreen = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var wm: WindowManager
    private var view: PetBallView? = null
    private var ballConfig = BallConfig()
    private var rowWaiting: String? = null
    private var rowRunning = false
    private var visualStatus: CapsuleStatus? = null
    private var pulse: ObjectAnimator? = null
    private var capsule: TextView? = null
    /** The conversation the capsule speaks for (tap opens it). */
    private var capsuleSession: String? = null
    private var border: ControlBorder? = null
    private var borderPulse: ObjectAnimator? = null
    private var inFront = false
    private var dragging = false
    private var statusOn = true
    private var controlling = false
    /** Captures in progress that asked for the overlays to be hidden, and when the first hid them (0: nothing was shown). */
    private var shotHides = 0
    private var hiddenAt = 0L
    private var destroyed = false
    private var screenOn = false
    private var screenReceiverRegistered = false
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            screenOn = intent.action == Intent.ACTION_SCREEN_ON
            view?.setScreenInteractive(screenOn)
            updateOverlayAnimations()
        }
    }
    private val appInFront = object : DefaultLifecycleObserver {
        override fun onStart(owner: LifecycleOwner) { inFront = true; render() }
        override fun onStop(owner: LifecycleOwner) { inFront = false; render() }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate() {
        super.onCreate()
        startForeground(Notifications.ID_BALL, NotificationCompat.Builder(this, Notifications.CHANNEL_MONITOR)
            .setSmallIcon(R.drawable.ic_stat_dsh).setContentTitle(getString(R.string.ball_running)).setOngoing(true).setSilent(true)
            .setShowWhen(false).setPriority(NotificationCompat.PRIORITY_MIN)
            .setContentIntent(Notifications.openRunning(this))
            .addAction(0, getString(R.string.notif_hide_channel), Notifications.openChannelSettings(this, Notifications.CHANNEL_MONITOR))
            .build(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        if (!Settings.canDrawOverlays(this)) { stopSelf(); return }
        ContextCompat.registerReceiver(this, screenReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        screenReceiverRegistered = true
        screenOn = getSystemService(PowerManager::class.java).isInteractive
        wm = getSystemService(WindowManager::class.java)
        ballConfig = BallPrefs.read(this)
        val size = dp(ballConfig.sizeDp)
        val lp = WindowManager.LayoutParams(size, size, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            if (Build.VERSION.SDK_INT >= 30) fitInsetsTypes = 0
        }
        val v = PetBallView(this, ::updateOverlayAnimations).apply {
            setSkin(ballConfig.skin)
            setScreenInteractive(screenOn)
            alpha = 0.85f
            contentDescription = getString(R.string.app_name)
        }
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0
        var lastTap = 0L
        val singleTap = Runnable { open() }
        val doubleTapMs = ViewConfiguration.getDoubleTapTimeout().toLong()
        // A long press opens the quick panel already listening: speak a task in one step.
        var longPressed = false
        val longPress = Runnable { longPressed = true; v.removeCallbacks(singleTap); lastTap = 0; v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS); openVoice() }
        v.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startX = lp.x; startY = lp.y
                    longPressed = false; v.postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val area = BallGeometry.screen(wm, resources)
                    lp.x = area.x(startX + (e.rawX - downX).toInt(), lp.width)
                    lp.y = area.y(startY + (e.rawY - downY).toInt(), lp.height)
                    wm.updateViewLayout(v, lp); placeCapsule()
                    if (!dragging && (abs(e.rawX - downX) >= 12 || abs(e.rawY - downY) >= 12)) { dragging = true; v.removeCallbacks(longPress); render() }
                    true
                }
                MotionEvent.ACTION_CANCEL -> { v.removeCallbacks(longPress); dragging = false; saveBallPosition(); placeCapsule(); render(); true }
                MotionEvent.ACTION_UP -> {
                    v.removeCallbacks(longPress)
                    dragging = false
                    if (longPressed) Unit
                    else if (abs(e.rawX - downX) < 12 && abs(e.rawY - downY) < 12) {
                        // A single tap waits out the double-tap window; a second tap inside it sends the screen instead.
                        if (e.eventTime - lastTap < doubleTapMs) { v.removeCallbacks(singleTap); lastTap = 0; sendScreen() }
                        else { lastTap = e.eventTime; v.postDelayed(singleTap, doubleTapMs) }
                    }
                    else {
                        saveBallPosition()
                    }
                    placeCapsule(); render()
                    true
                }
                else -> false
            }
        }
        wm.addView(v, lp)
        view = v
        layoutBall()
        addCapsule()
        active = this
        ProcessLifecycleOwner.get().lifecycle.addObserver(appInFront)
        scope.launch {
            store.status.map { st -> st.entries.firstOrNull { it.value == RowStatus.Approval || it.value == RowStatus.Question }?.key to st.values.any { it == RowStatus.Running } }
                .distinctUntilChanged().collect { (waiting, running) -> show(waiting, running) }
        }
        scope.launch { settings.settings.map { it.ballStatus }.distinctUntilChanged().collect { statusOn = it; render() } }
        scope.launch { BallPrefs.flow(this@FloatingBallService).collect { config ->
            ballConfig = config
            if (!dragging) layoutBall()
            updateAppearance(); placeCapsule(); render()
        } }
        scope.launch { followStatus() }
        scope.launch { followControl() }
    }

    /** Ball, capsule and border visibility from the current state; the only place that changes it. */
    private fun render() {
        if (destroyed) return
        val shooting = shotHides > 0
        view?.visibility = when { shooting -> View.INVISIBLE; inFront && !ballConfig.keepInApp -> View.GONE; else -> View.VISIBLE }
        capsule?.visibility = if (statusOn && (!inFront || ballConfig.keepInApp) && !shooting && !dragging && capsuleSession != null) View.VISIBLE else View.GONE
        val showBorder = statusOn && controlling && !shooting && (border != null || addBorder())
        border?.visibility = if (showBorder) View.VISIBLE else View.GONE
        updateOverlayAnimations()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun addCapsule() {
        val c = TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setSingleLine(); ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(12), 0)
            background = GradientDrawable().apply { cornerRadius = dp(16).toFloat(); setColor(CAPSULE_FILL) }
            visibility = View.GONE
            setOnClickListener { capsuleSession?.let { id -> go(TapTargets.capsule(id, QuickActivity.panelSession(this@FloatingBallService))) } }
        }
        val lp = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, dp(32), WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT).apply {
                gravity = Gravity.TOP or Gravity.START
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                if (Build.VERSION.SDK_INT >= 30) fitInsetsTypes = 0
            }
        wm.addView(c, lp)
        capsule = c
        placeCapsule()
    }

    /** Beside the freely positioned ball, choosing the side with more safe space. */
    private fun layoutBall() {
        val v = view ?: return
        val lp = v.layoutParams as WindowManager.LayoutParams
        val area = BallGeometry.screen(wm, resources)
        val size = minOf(dp(ballConfig.sizeDp), (area.right - area.left).coerceAtLeast(1), (area.bottom - area.top).coerceAtLeast(1))
        lp.width = size; lp.height = size
        lp.x = area.fromX(ballConfig.posXRatio, size); lp.y = area.fromY(ballConfig.posYRatio, size)
        wm.updateViewLayout(v, lp)
    }

    private fun saveBallPosition() {
        val lp = view?.layoutParams as? WindowManager.LayoutParams ?: return
        val area = BallGeometry.screen(wm, resources)
        BallPrefs.setPosition(this, area.ratioX(lp.x, lp.width), area.ratioY(lp.y, lp.height))
    }

    private fun placeCapsule() {
        val c = capsule ?: return
        val ball = view?.layoutParams as? WindowManager.LayoutParams ?: return
        val lp = c.layoutParams as WindowManager.LayoutParams
        val area = BallGeometry.screen(wm, resources)
        val gap = dp(6)
        val onRight = ball.x + ball.width / 2 >= (area.left + area.right) / 2
        val room = if (onRight) ball.x - gap - area.left else area.right - ball.x - ball.width - gap
        c.maxWidth = minOf(dp(240), room.coerceAtLeast(1))
        c.measure(View.MeasureSpec.makeMeasureSpec(c.maxWidth, View.MeasureSpec.AT_MOST), View.MeasureSpec.makeMeasureSpec(lp.height, View.MeasureSpec.EXACTLY))
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = area.x(if (onRight) ball.x - gap - c.measuredWidth else ball.x + ball.width + gap, c.measuredWidth)
        lp.y = area.y(ball.y + (ball.height - lp.height) / 2, lp.height)
        wm.updateViewLayout(c, lp)
    }

    /** False when the overlay permission is gone: the service stops (the ball cannot be shown either). */
    private fun addBorder(): Boolean {
        if (!Settings.canDrawOverlays(this)) { stopSelf(); return false }
        val (w, h) = screenSize(wm)
        val lp = WindowManager.LayoutParams(w, h, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            if (Build.VERSION.SDK_INT >= 30) fitInsetsTypes = 0
            // Android 12+ passes touches through another app's overlay only when it is at most this opaque.
            if (Build.VERSION.SDK_INT >= 31) alpha = getSystemService(InputManager::class.java).maximumObscuringOpacityForTouch
        }
        val b = ControlBorder(this, ::updateOverlayAnimations).apply { visibility = View.GONE }
        if (runCatching { wm.addView(b, lp) }.isFailure) { stopSelf(); return false }
        border = b
        return true
    }

    /** The capsule follows one conversation ([AgentStatus.focus]); when it ends, its outcome shows for a moment. */
    private suspend fun followStatus() {
        var focused: String? = null
        store.status.map { AgentStatus.focus(it, focused) }.distinctUntilChanged().collectLatest { id ->
            val prev = focused
            focused = id
            if (id == null) {
                val end = prev?.let { AgentStatus.of(store.state(it).value, false) as? CapsuleStatus.Ended }
                if (prev != null && end != null) { showCapsule(prev, end, null); delay(AgentStatus.ENDED_MS) }
                showCapsule(null, null, null)
                return@collectLatest
            }
            combine(store.state(id), agentScreen.displays.map { id in it }) { live, agent -> AgentStatus.of(live, agent) }
                .distinctUntilChanged()
                .map { st -> st to (st as? CapsuleStatus.Working)?.takeIf { it.background }?.let { backgroundApp(id) } }
                .flowOn(Dispatchers.Default)
                .collect { (st, app) -> showCapsule(id, st, app) }
        }
    }

    private fun backgroundApp(sessionId: String): String? =
        agentScreen.current(sessionId)?.let { d -> runCatching { DshAccessibilityService.instance?.packageOn(d) }.getOrNull() }?.let(agentScreen::label)

    private fun showCapsule(sessionId: String?, status: CapsuleStatus?, app: String?) {
        visualStatus = status
        updateAppearance()
        val c = capsule ?: return
        capsuleSession = sessionId.takeIf { status != null }
        if (status != null) {
            c.text = capsuleText(status, app)
            c.contentDescription = c.text
            (c.background as? GradientDrawable)?.setStroke(dp(1), when (status) {
                is CapsuleStatus.NeedsYou -> COLOR_NEEDS_YOU
                is CapsuleStatus.Working -> COLOR_WORKING
                is CapsuleStatus.Ended -> when (status.end) {
                    CapsuleStatus.End.Done -> COLOR_DONE; CapsuleStatus.End.Stopped -> COLOR_STOPPED; CapsuleStatus.End.Failed -> COLOR_FAILED
                }
            })
            placeCapsule()
        }
        render()
    }

    private fun capsuleText(s: CapsuleStatus, app: String?): String = when (s) {
        is CapsuleStatus.NeedsYou -> when (s.need) {
            CapsuleStatus.Need.Permission -> getString(R.string.status_needs_you, getString(R.string.status_permission))
            CapsuleStatus.Need.Approval -> s.detail?.let { getString(R.string.status_needs_you, getString(R.string.status_approve, getString(ToolPresentation.info(it).title))) }
            else -> s.detail?.takeIf { it.isNotBlank() }?.let { getString(R.string.status_needs_you, it.lineSequence().first()) }
        } ?: getString(R.string.ball_needs_you)
        is CapsuleStatus.Working -> {
            val step = s.step?.let(::stepText)
            when {
                s.background && app != null -> if (step != null) getString(R.string.status_background_step, app, step) else getString(R.string.status_background, app)
                else -> step ?: getString(R.string.status_thinking)
            }
        }
        is CapsuleStatus.Ended -> getString(when (s.end) {
            CapsuleStatus.End.Done -> R.string.turn_done; CapsuleStatus.End.Stopped -> R.string.turn_stopped; CapsuleStatus.End.Failed -> R.string.status_failed
        })
    }

    /** The conversation row's wording: tool title plus its one-line summary (点击 “提交订单”). */
    private fun stepText(t: Block.Tool): String {
        val title = getString(ToolPresentation.info(t.name).title)
        return ToolPresentation.summary(this, t)?.lineSequence()?.firstOrNull()?.takeIf { it.isNotBlank() }?.let { "$title $it" } ?: title
    }

    /** The border shows while a turn operates the user's own screen ([AgentStatus.borderUntil]). */
    private suspend fun followControl() {
        var onMain = emptyMap<Long, LiveCall>()
        val lastActed = HashMap<String, Long>()
        combine(hub.liveCalls, store.status, ::Pair).collectLatest { (calls, status) ->
            val now = SystemClock.elapsedRealtime()
            onMain.filterKeys { it !in calls }.values.filter { it.acts && it.sessionId.isNotEmpty() }
                .forEach { lastActed[it.sessionId.substringBefore('/')] = now }
            onMain = calls.filterValues { it.mainScreen }
            val roots = AgentStatus.roots(status)
            lastActed.keys.retainAll { roots[it] == RowStatus.Running }
            while (true) {
                val until = AgentStatus.borderUntil(calls.values, lastActed, status, SystemClock.elapsedRealtime())
                if (controlling != (until != null)) { controlling = until != null; render() }
                if (until == null || until == Long.MAX_VALUE) break
                delay(until - SystemClock.elapsedRealtime())
            }
        }
    }

    /**
     * Runs [capture] with every overlay hidden; waits until they have been hidden a frame's worth
     * (only when something was on screen; a capture joining one in progress waits out the same moment).
     */
    private suspend fun <T> hidingOverlays(capture: suspend () -> T): T {
        // withContext can be cancelled on its way back after the block ran: the count is undone whenever it was taken.
        var counted = false
        try {
            val wait = withContext(Dispatchers.Main.immediate) {
                if (shotHides++ == 0) hiddenAt = if (listOfNotNull(view, capsule, border).any { it.visibility == View.VISIBLE }) SystemClock.elapsedRealtime() else 0L
                counted = true
                render()
                if (hiddenAt == 0L) 0L else hiddenAt + SHOT_HIDE_MS - SystemClock.elapsedRealtime()
            }
            if (wait > 0) delay(wait)
            return capture()
        } finally {
            if (counted) withContext(NonCancellable + Dispatchers.Main.immediate) { shotHides--; render() }
        }
    }

    private fun show(waiting: String?, running: Boolean) {
        rowWaiting = waiting; rowRunning = running
        updateAppearance()
    }

    private fun updateAppearance() {
        val v = view ?: return
        val state = when {
            rowWaiting != null || visualStatus is CapsuleStatus.NeedsYou -> BallVisualState.WAITING
            rowRunning || visualStatus is CapsuleStatus.Working -> BallVisualState.WORKING
            visualStatus is CapsuleStatus.Ended -> when ((visualStatus as CapsuleStatus.Ended).end) {
                CapsuleStatus.End.Done -> BallVisualState.DONE
                CapsuleStatus.End.Failed -> BallVisualState.ERROR
                CapsuleStatus.End.Stopped -> BallVisualState.IDLE
            }
            else -> BallVisualState.IDLE
        }
        v.setSkin(ballConfig.skin); v.setVisualState(state)
        v.contentDescription = getString(when (state) {
            BallVisualState.WAITING -> R.string.ball_needs_you
            BallVisualState.WORKING -> R.string.ball_working
            else -> R.string.app_name
        })
        updateOverlayAnimations()
    }

    private fun updateOverlayAnimations() {
        if (destroyed) return
        val v = view
        if (screenOn && v != null && v.overlayVisible && v.isWorking && ballConfig.skin == BallSkin.DEFAULT) {
            if (pulse == null) pulse = ObjectAnimator.ofFloat(v, View.ALPHA, 0.85f, 0.45f).apply {
                duration = 900; repeatMode = ValueAnimator.REVERSE; repeatCount = ValueAnimator.INFINITE; start()
            }
        } else {
            pulse?.cancel()
            pulse = null
            v?.alpha = if (ballConfig.skin == BallSkin.PET) 1f else 0.85f
        }
        val b = border
        if (screenOn && b != null && b.overlayVisible) {
            if (borderPulse == null) borderPulse = ObjectAnimator.ofFloat(b, View.ALPHA, 1f, 0.45f).apply {
                duration = 1200; repeatMode = ValueAnimator.REVERSE; repeatCount = ValueAnimator.INFINITE; start()
            }
        } else {
            borderPulse?.cancel()
            borderPulse = null
            b?.alpha = 1f
        }
    }

    /** Captures the main screen (screenshot without the ball, plus its text) and opens the quick panel with it attached. */
    private fun sendScreen() {
        if (view == null || capturingScreen) return
        capturingScreen = true
        scope.launch {
            try {
                quickCapture.prepare()
                ActivityStarts.start(this@FloatingBallService, Intent(this@FloatingBallService, QuickActivity::class.java).putExtra(QuickActivity.EXTRA_SCREEN, true))
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Toast.makeText(this@FloatingBallService, "截图失败：${e.message}", Toast.LENGTH_LONG).show()
            } finally { capturingScreen = false }
        }
    }

    /** Full window size (displayMetrics excludes insets on some devices, which pushed the ball half off-screen). */
    private fun screenSize(wm: WindowManager): Pair<Int, Int> =
        if (android.os.Build.VERSION.SDK_INT >= 30) wm.currentWindowMetrics.bounds.let { it.width() to it.height() }
        else android.util.DisplayMetrics().also { @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(it) }.let { it.widthPixels to it.heightPixels }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (view == null) return
        val wm = getSystemService(WindowManager::class.java)
        val (w, h) = screenSize(wm)
        layoutBall()
        placeCapsule()
        border?.let { b -> (b.layoutParams as? WindowManager.LayoutParams)?.let { blp -> blp.width = w; blp.height = h; runCatching { wm.updateViewLayout(b, blp) } } }
    }

    /** A tap: the conversation waiting for the user or running (never a new one while a task runs, #39), else the quick panel. */
    private fun open() = go(TapTargets.ball(store.status.value, capsuleSession, QuickActivity.panelSession(this)))

    private fun go(target: TapTarget) = ActivityStarts.start(this, when (target) {
        is TapTarget.Conversation -> Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_SESSION, target.sessionId)
        is TapTarget.Panel -> Intent(this, QuickActivity::class.java).apply { target.sessionId?.let { putExtra(QuickActivity.EXTRA_SESSION, it) } }
    })

    private fun openVoice() = ActivityStarts.start(this, Intent(this, QuickActivity::class.java).putExtra(QuickActivity.EXTRA_VOICE, true))

    override fun onDestroy() {
        destroyed = true
        if (active === this) active = null
        scope.cancel()
        if (screenReceiverRegistered) unregisterReceiver(screenReceiver)
        pulse?.cancel(); pulse = null
        borderPulse?.cancel(); borderPulse = null
        ProcessLifecycleOwner.get().lifecycle.removeObserver(appInFront)
        val wm = getSystemService(WindowManager::class.java)
        listOfNotNull(view, capsule, border).forEach { runCatching { wm.removeView(it) } }
        view = null; capsule = null; border = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /** Thin glowing frame along the screen edges; draws only, never takes input or accessibility focus. */
    private class ControlBorder(
        context: Context,
        private val onOverlayVisibilityChanged: () -> Unit,
    ) : View(context) {
        var overlayVisible = false
            private set

        override fun onVisibilityAggregated(isVisible: Boolean) {
            super.onVisibilityAggregated(isVisible)
            overlayVisible = isVisible
            onOverlayVisibilityChanged()
        }

        private val density = resources.displayMetrics.density
        private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 10 * density; color = COLOR_WORKING; alpha = 120
            maskFilter = BlurMaskFilter(6 * density, BlurMaskFilter.Blur.NORMAL)
        }
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3 * density; color = COLOR_WORKING }

        init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS }

        override fun onDraw(canvas: Canvas) {
            // Follow the display's rounded corners where the system reports them (Android 12+).
            val r = (if (Build.VERSION.SDK_INT >= 31) rootWindowInsets?.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)?.radius?.toFloat() else null)
                ?: (16 * density)
            val i = line.strokeWidth / 2
            canvas.drawRoundRect(i, i, width - i, height - i, r, r, glow)
            canvas.drawRoundRect(i, i, width - i, height - i, r, r, line)
        }
    }

    companion object {
        private const val SHOT_HIDE_MS = 120L
        private const val CAPSULE_FILL = 0xE60F1115.toInt()
        private const val COLOR_WORKING = 0xFF4176E6.toInt()
        private const val COLOR_NEEDS_YOU = 0xFFF59E0B.toInt()
        private const val COLOR_DONE = 0xFF22C55E.toInt()
        private const val COLOR_STOPPED = 0xFF9CA3AF.toInt()
        private const val COLOR_FAILED = 0xFFEF4444.toInt()

        /** The running service (cleared in onDestroy). */
        @SuppressLint("StaticFieldLeak")
        @Volatile private var active: FloatingBallService? = null

        /** Runs [capture] (a picture of the user's screen) with the ball, capsule and border hidden. */
        suspend fun <T> withoutOverlays(capture: suspend () -> T): T {
            val s = active ?: return capture()
            return s.hidingOverlays(capture)
        }

        fun setEnabled(context: Context, on: Boolean) {
            val i = Intent(context, FloatingBallService::class.java)
            if (on && Settings.canDrawOverlays(context)) context.startForegroundService(i) else context.stopService(i)
        }
    }
}
