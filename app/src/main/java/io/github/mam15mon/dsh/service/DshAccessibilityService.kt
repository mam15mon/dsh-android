package io.github.mam15mon.dsh.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.annotation.RequiresApi
import dagger.hilt.android.AndroidEntryPoint
import io.github.mam15mon.dsh.core.capability.AgentScreen
import io.github.mam15mon.dsh.core.capability.Frame
import io.github.mam15mon.dsh.core.capability.UiElement
import io.github.mam15mon.dsh.core.capability.WheelItem
import io.github.mam15mon.dsh.core.capability.WheelPlan
import io.github.mam15mon.dsh.core.capability.withNodeContent
import io.github.mam15mon.dsh.core.diagnostics.ScreenTraceLog
import io.github.mam15mon.dsh.core.diagnostics.screenTraceLabel
import io.github.mam15mon.dsh.core.trigger.TriggerEvents
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.Executors
import javax.inject.Inject
import kotlin.coroutines.resume

/**
 * Screen reading and input. Also reports foreground-app changes for "app opened" automations
 * and for the quick panel's "current page" context.
 */
@AndroidEntryPoint
class DshAccessibilityService : AccessibilityService() {
    @Inject lateinit var agentScreen: dagger.Lazy<AgentScreen>
    @Inject lateinit var screenTrace: ScreenTraceLog

    private var cachedImePackages = emptySet<String>()
    private var imePackagesExpireAt = 0L

    /** One shared thread for screenshot callbacks (a new executor per capture leaked a thread each time). */
    private val shotExecutor = Executors.newSingleThreadExecutor()

    override fun onServiceConnected() {
        cachedImePackages = emptySet()
        imePackagesExpireAt = 0L
        instance = this
    }
    override fun onUnbind(intent: android.content.Intent?): Boolean { instance = null; return super.onUnbind(intent) }
    override fun onDestroy() { if (instance === this) instance = null; shotExecutor.shutdown(); super.onDestroy() }
    override fun onInterrupt() {}

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        // A click on the user's own screen: what opens there next is the user's doing (AgentScreen.pullBack).
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            if (Build.VERSION.SDK_INT >= 33 && event.displayId == Display.DEFAULT_DISPLAY &&
                event.packageName?.toString() != packageName && agentScreen.get().hasActiveDisplays
            ) {
                lastMainClickAt = android.os.SystemClock.elapsedRealtime()
            }
            return
        }
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        if (Build.VERSION.SDK_INT >= 33 && event.displayId != Display.DEFAULT_DISPLAY) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg == packageName || pkg == _foreground.value || pkg == SYSTEM_UI || pkg in imePackages()) return
        // Only a real app window counts as "opened": dialogs, the shade, keyboards and overlays from
        // other packages also send state changes.
        val active = runCatching { windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && (it.isActive || it.isFocused) } }.getOrNull()
        val activePkg = active?.root?.packageName?.toString()
        if (activePkg != null && activePkg != pkg) return
        val prev = _foreground.value
        _foreground.value = pkg
        if (::screenTrace.isInitialized) {
            val pm = packageManager
            screenTrace.recordAppSwitch(prev, pkg, prev?.let(pm::screenTraceLabel), pm.screenTraceLabel(pkg), source = "accessibility")
        }
        if (TriggerEvents.needsAppEvents) {
            if (prev != null) TriggerEvents.appClosed(prev)
            TriggerEvents.appOpened(pkg)
        }
    }

    private fun imePackages(): Set<String> {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now >= imePackagesExpireAt) {
            cachedImePackages = runCatching {
                getSystemService(InputMethodManager::class.java).enabledInputMethodList.map { it.packageName }.toSet()
            }.getOrDefault(cachedImePackages)
            imePackagesExpireAt = now + IME_CACHE_MS
        }
        return cachedImePackages
    }

    /**
     * Snapshot of a screen as a flat element list (parallel to the live nodes). App windows come first
     * (the focused one names the package); system UI (status bar, shade) follows, marked as such;
     * keyboards, accessibility overlays and DSH's own windows (floating ball, quick panel) are left out
     * unless DSH is the only app on screen.
     */
    fun snapshot(displayId: Int = Display.DEFAULT_DISPLAY): ScreenSnapshot {
        if (Build.VERSION.SDK_INT >= 33) runCatching { clearCache() }
        val nodes = ArrayList<AccessibilityNodeInfo>()
        val elements = ArrayList<UiElement>()
        if (Build.VERSION.SDK_INT < 30) {
            require(displayId == Display.DEFAULT_DISPLAY)
            val root = rootInActiveWindow
            val truncated = root != null && walk(root, 0, false, nodes, elements)
            return ScreenSnapshot(displayId, root?.packageName?.toString(), elements, nodes, truncated, false)
        }
        val wins = windowsOnAllDisplays.get(displayId).orEmpty().mapNotNull { w -> w.root?.let { w to it } }
        val apps = wins.filter { it.first.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        val others = apps.filter { it.second.packageName?.toString() != packageName }
        val shownApps = (others.ifEmpty { apps }).sortedByDescending { it.first.isActive || it.first.isFocused }
        val system = wins.filter { it.first.type == AccessibilityWindowInfo.TYPE_SYSTEM && it.second.packageName?.toString() != packageName }
        val activeRoot = if (displayId == Display.DEFAULT_DISPLAY && shownApps.isEmpty()) rootInActiveWindow else null
        var appTruncated = false
        var systemTruncated = false
        shownApps.forEach { (_, root) -> if (walk(root, 0, false, nodes, elements)) appTruncated = true }
        activeRoot?.let { appTruncated = walk(it, 0, false, nodes, elements) }
        system.forEach { (_, root) -> if (walk(root, 0, true, nodes, elements)) systemTruncated = true }
        val pkg = (shownApps.firstOrNull()?.second ?: activeRoot)?.packageName?.toString()
            ?: wins.firstOrNull()?.second?.packageName?.toString()
        return ScreenSnapshot(displayId, pkg, elements, nodes, appTruncated, systemTruncated)
    }

    /**
     * Presses the keyboard's action key (Enter / Search / Go / Send) in the focused field: the
     * accessibility IME-enter action (API 30+), then the accessibility service's own input connection
     * (API 33+), then DSH 输入法 when it is the current keyboard. False when none applied.
     */
    fun pressImeAction(search: Boolean): Boolean {
        val focused = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (Build.VERSION.SDK_INT >= 30 && focused != null &&
            focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) return true
        if (Build.VERSION.SDK_INT >= 33) inputMethod?.let { im ->
            val ic = im.currentInputConnection
            if (ic != null) {
                val declared = (im.currentInputEditorInfo?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION
                val action = when {
                    search -> EditorInfo.IME_ACTION_SEARCH
                    declared != EditorInfo.IME_ACTION_NONE && declared != EditorInfo.IME_ACTION_UNSPECIFIED -> declared
                    else -> EditorInfo.IME_ACTION_DONE
                }
                ic.performEditorAction(action); return true // void: the editor gets it if a field is connected
            }
        }
        return DshInputMethodService.instance?.editorAction(search) == true
    }

    /** Deletes the character before the cursor in the focused field (API 33+ input connection, else set text). */
    fun deleteBackward(): Boolean {
        if (Build.VERSION.SDK_INT >= 33) inputMethod?.currentInputConnection?.let { it.deleteSurroundingText(1, 0); return true }
        val n = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        val t = n.text?.toString() ?: return false
        if (t.isEmpty() || n.isPassword) return false
        return n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, android.os.Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, t.dropLast(1))
        })
    }

    private fun walk(n: AccessibilityNodeInfo, depth: Int, system: Boolean, out: MutableList<AccessibilityNodeInfo>, els: MutableList<UiElement>): Boolean {
        if (!n.isVisibleToUser) return false
        val interesting = n.isPassword || !n.text.isNullOrBlank() || !n.contentDescription.isNullOrBlank() || n.isClickable || n.isEditable || n.isScrollable || n.isCheckable
        var d = depth
        if (interesting) {
            if (depth >= 40) return true
            out += n
            val r = Rect().also(n::getBoundsInScreen)
            val flags = buildList {
                if (n.isClickable) add("click"); if (n.isLongClickable) add("long"); if (n.isEditable) add("edit")
                if (n.isScrollable) add("scroll"); if (n.isCheckable) {
                    val checked = if (Build.VERSION.SDK_INT >= 36) n.checked == AccessibilityNodeInfo.CHECKED_STATE_TRUE else @Suppress("DEPRECATION") n.isChecked
                    add(if (checked) "checked" else "unchecked")
                }
                if (!n.isEnabled) add("disabled"); if (n.isFocused) add("focused")
                if (isWheel(n)) add("wheel")
            }
            els += UiElement(n.className?.toString()?.substringAfterLast('.') ?: "View", null, null, n.viewIdResourceName?.substringAfter(":id/"),
                r.centerX(), r.centerY(), depth, flags, n.isEditable, system).withNodeContent(n, r)
            d = depth + 1
        }
        var truncated = false
        for (i in 0 until n.childCount) n.getChild(i)?.let { if (walk(it, d, system, out, els)) truncated = true }
        return truncated
    }

    /** A picker wheel (screen_set_wheel sets it): only checked for scrollable nodes and picker/wheel classes. */
    private fun isWheel(n: AccessibilityNodeInfo): Boolean {
        val cls = n.className?.toString() ?: return false
        if (!n.isScrollable && !cls.contains("Picker") && !cls.contains("Wheel", ignoreCase = true) && !cls.contains("LoopView")) return false
        return runCatching { WheelPlan.looksLikeWheel(cls, n.isScrollable, textItems(n, maxDepth = 3, limit = 20).map { it.first }) }.getOrDefault(false)
    }

    /** Whether a keyboard is showing on [displayId] (something there takes text input). */
    fun imeShown(displayId: Int = Display.DEFAULT_DISPLAY): Boolean = runCatching {
        val wins = if (Build.VERSION.SDK_INT >= 30) windowsOnAllDisplays.get(displayId).orEmpty() else windows
        wins.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
    }.getOrDefault(false)

    suspend fun tap(x: Float, y: Float, durationMs: Long = 60, displayId: Int = Display.DEFAULT_DISPLAY) =
        gesture(Path().apply { moveTo(x, y) }, durationMs, displayId)

    suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long, displayId: Int = Display.DEFAULT_DISPLAY) =
        gesture(Path().apply { moveTo(x1, y1); lineTo(x2, y2) }, durationMs, displayId)

    /**
     * A slow vertical drag that rests [holdMs] at the end before lifting, so the view sees no
     * velocity and does not fling (wheels then move by exactly the dragged distance and snap).
     */
    suspend fun drag(x: Float, y1: Float, y2: Float, durationMs: Long, holdMs: Long, displayId: Int = Display.DEFAULT_DISPLAY): Boolean {
        val move = GestureDescription.StrokeDescription(Path().apply { moveTo(x, y1); lineTo(x, y2) }, 0, durationMs, true)
        if (!dispatch(GestureDescription.Builder().addStroke(move), displayId)) return false
        val rest = move.continueStroke(Path().apply { moveTo(x, y2); lineTo(x, y2) }, 0, holdMs, false)
        return dispatch(GestureDescription.Builder().addStroke(rest), displayId)
    }

    private suspend fun gesture(path: Path, durationMs: Long, displayId: Int): Boolean =
        dispatch(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, durationMs)), displayId)

    private suspend fun dispatch(builder: GestureDescription.Builder, displayId: Int): Boolean = suspendCancellableCoroutine { cont ->
        if (Build.VERSION.SDK_INT >= 30) builder.setDisplayId(displayId)
        val ok = dispatchGesture(builder.build(), object : GestureResultCallback() {
            override fun onCompleted(g: GestureDescription?) { if (cont.isActive) cont.resume(true) }
            override fun onCancelled(g: GestureDescription?) { if (cont.isActive) cont.resume(false) }
        }, null)
        if (!ok && cont.isActive) cont.resume(false)
    }

    suspend fun screenshot(displayId: Int = Display.DEFAULT_DISPLAY): Bitmap? = capture(displayId).bitmap

    /** Screenshot plus the failure code (ERROR_TAKE_SCREENSHOT_SECURE_WINDOW = FLAG_SECURE on Android 14+). */
    class Capture(val bitmap: Bitmap?, val errorCode: Int?)

    suspend fun capture(displayId: Int = Display.DEFAULT_DISPLAY): Capture {
        if (Build.VERSION.SDK_INT < 30) return Capture(null, null)
        // DSH's own overlays (ball, status capsule, control border) never end up in a picture of the user's screen.
        if (displayId == Display.DEFAULT_DISPLAY) return FloatingBallService.withoutOverlays { shot(displayId) }
        return shot(displayId)
    }

    @RequiresApi(30)
    private suspend fun shot(displayId: Int): Capture =
        suspendCancellableCoroutine { cont ->
            takeScreenshot(displayId, shotExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    val hw = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                    val bmp = hw?.copy(Bitmap.Config.ARGB_8888, false)
                    result.hardwareBuffer.close()
                    if (cont.isActive) cont.resume(Capture(bmp, null))
                }
                override fun onFailure(errorCode: Int) { if (cont.isActive) cont.resume(Capture(null, errorCode)) }
            })
        }

    /** The app in front of [displayId], from its window list only (no tree walk). */
    fun packageOn(displayId: Int): String? {
        if (Build.VERSION.SDK_INT < 30) return null
        val apps = runCatching { windowsOnAllDisplays.get(displayId).orEmpty() }.getOrDefault(emptyList()).filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        return (apps.firstOrNull { it.isActive || it.isFocused } ?: apps.firstOrNull())?.root?.packageName?.toString()
    }

    /**
     * Android 13+: commit text through the accessibility service's own input connection
     * (flagInputMethodEditor) — works in most editors without switching keyboards.
     */
    fun commitViaA11yInput(text: String, replace: Boolean): Boolean {
        if (Build.VERSION.SDK_INT < 33) return false
        val ic = inputMethod?.currentInputConnection ?: return false
        if (replace) { ic.performContextMenuAction(android.R.id.selectAll); ic.commitText("", 1, null) }
        ic.commitText(text, 1, null)
        return true
    }

    companion object {
        /**
         * Visible descendants of [root] (itself included) that show text, with their bounds, top to
         * bottom: the items of a wheel. Content descriptions count when there is no text.
         */
        fun textItems(root: AccessibilityNodeInfo, maxDepth: Int = 4, limit: Int = 40): List<Pair<WheelItem, AccessibilityNodeInfo>> {
            val out = ArrayList<Pair<WheelItem, AccessibilityNodeInfo>>()
            fun visit(n: AccessibilityNodeInfo, depth: Int) {
                if (out.size >= limit || !n.isVisibleToUser) return
                val label = n.text?.toString()?.takeIf { it.isNotBlank() } ?: n.contentDescription?.toString()?.takeIf { it.isNotBlank() }
                if (label != null && (n !== root || n.childCount == 0)) {
                    val r = Rect().also(n::getBoundsInScreen)
                    if (!r.isEmpty) out += WheelItem(label.take(40), r.left, r.top, r.right, r.bottom) to n
                }
                if (depth < maxDepth) for (i in 0 until n.childCount) n.getChild(i)?.let { visit(it, depth + 1) }
            }
            visit(root, 0)
            return out.sortedBy { it.first.cy }
        }

        @Volatile var instance: DshAccessibilityService? = null
            private set
        private const val SYSTEM_UI = "com.android.systemui"
        private const val IME_CACHE_MS = 60_000L
        private val _foreground = MutableStateFlow<String?>(null)
        /** elapsedRealtime of the user's last click on the main screen while an agent display exists (Android 13+). */
        @Volatile var lastMainClickAt = 0L
            private set
        val foregroundPackage: StateFlow<String?> = _foreground
    }
}

class ScreenSnapshot(
    val displayId: Int, val packageName: String?, val elements: List<UiElement>, val nodes: List<AccessibilityNodeInfo>,
    val appTruncated: Boolean, val systemTruncated: Boolean,
) {
    /** Plain numbered listing (no stable ids), e.g. for the quick panel's "current page" context. */
    val text: String by lazy { Frame(0, packageName, elements, elements.indices.map { it.toString() },
        appTruncated = appTruncated, systemTruncated = systemTruncated).render() }
}
