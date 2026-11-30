package io.github.mam15mon.dsh.nativeextra

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.view.View
import androidx.core.content.ContextCompat
import io.github.mam15mon.dsh.R
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

enum class BallVisualState {
    IDLE,
    WORKING,
    WAITING,
    DONE,
    ERROR,
}

/**
 * Custom Canvas-rendered floating ball / desktop pet view.
 *
 * - [BallSkin.DEFAULT]: draws upstream ic_ball / ic_ball_working / ic_ball_attention drawables.
 * - [BallSkin.PET]: draws transparent WebP pet stickers (`dsh_pet_*`) with contain scaling and
 *   subtle pose animations ported from main's BallView.
 */
class PetBallView(context: Context, private val onOverlayVisibilityChanged: () -> Unit = {}) : View(context) {
    internal var overlayVisible = false
        private set
    internal val isWorking: Boolean get() = visualState == BallVisualState.WORKING

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val box = RectF()
    private val bitmaps = HashMap<String, Bitmap?>()

    private var skin: BallSkin = BallSkin.DEFAULT
    private var visualState: BallVisualState = BallVisualState.IDLE
    private var poseStartedAt: Long = SystemClock.elapsedRealtime()

    private var screenInteractive = false
    private val redraw = Runnable { if (canAnimate()) invalidate() }

    fun setScreenInteractive(interactive: Boolean) {
        if (screenInteractive == interactive) return
        screenInteractive = interactive
        refreshAnimation()
    }

    private fun canAnimate(): Boolean =
        isAttachedToWindow && isShown && windowVisibility == VISIBLE && screenInteractive

    private fun refreshAnimation() {
        removeCallbacks(redraw)
        if (canAnimate() && skin == BallSkin.PET && petFrameDelayMs(visualState, 0L) != null) {
            // DONE may have expired while hidden; draw its resting pose on return.
            invalidate()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        refreshAnimation()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        overlayVisible = isVisible
        onOverlayVisibilityChanged()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(redraw)
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        refreshAnimation()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        refreshAnimation()
    }

    fun setSkin(newSkin: BallSkin) {
        if (skin == newSkin) return
        skin = newSkin
        restartPose()
    }

    fun setVisualState(newState: BallVisualState) {
        if (visualState == newState) return
        visualState = newState
        restartPose()
    }

    private fun restartPose() {
        removeCallbacks(redraw)
        poseStartedAt = SystemClock.elapsedRealtime()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return

        if (skin == BallSkin.PET) {
            val pose = petPoseName(visualState)
            val bmp = loadPetBitmap(pose)
            if (bmp != null && !bmp.isRecycled) {
                val scale = min(w.toFloat() / bmp.width, h.toFloat() / bmp.height)
                val dw = bmp.width * scale
                val dh = bmp.height * scale
                box.set((w - dw) / 2f, (h - dh) / 2f, (w + dw) / 2f, (h + dh) / 2f)
                drawPetSticker(canvas, bmp, w, h)
                return
            }
        }

        val drawableRes = when (visualState) {
            BallVisualState.WAITING -> R.drawable.ic_ball_attention
            BallVisualState.WORKING -> R.drawable.ic_ball_working
            else -> R.drawable.ic_ball
        }
        ContextCompat.getDrawable(context, drawableRes)?.let { d ->
            d.setBounds(0, 0, w, h)
            d.draw(canvas)
        }
    }

    private fun drawPetSticker(canvas: Canvas, bmp: Bitmap, w: Int, h: Int) {
        val age = SystemClock.elapsedRealtime() - poseStartedAt
        var lift = 0f
        var tilt = 0f
        val frameDelay = petFrameDelayMs(visualState, age)
        if (frameDelay != null && canAnimate()) {
            if (visualState == BallVisualState.DONE) {
                val t = age / DONE_DURATION_MS.toFloat()
                val ease = 1f - (1f - t) * (1f - t)
                lift = -sin(PI * ease).toFloat() * h * 0.055f
            } else {
                val waiting = visualState == BallVisualState.WAITING
                val period = if (waiting) 1300L else 420L
                val phase = 2.0 * PI * (age % period) / period
                lift = (cos(phase) - 1.0).toFloat() * h * 0.012f
                tilt = sin(phase).toFloat() * if (waiting) 2f else 0.8f
            }
            removeCallbacks(redraw)
            postDelayed(redraw, frameDelay)
        }
        canvas.save()
        canvas.translate(0f, lift)
        canvas.rotate(tilt, w / 2f, h * 0.9f)
        canvas.drawBitmap(bmp, null, box, bitmapPaint)
        canvas.restore()
    }

    private fun petPoseName(state: BallVisualState): String = when (state) {
        BallVisualState.WORKING -> "dsh_pet_work"
        BallVisualState.WAITING -> "dsh_pet_wait"
        BallVisualState.DONE -> "dsh_pet_done"
        BallVisualState.ERROR -> "dsh_pet_error"
        BallVisualState.IDLE -> "dsh_pet_idle"
    }

    private fun loadPetBitmap(name: String): Bitmap? = bitmaps.getOrPut(name) {
        val resId = resources.getIdentifier(name, "drawable", context.packageName)
        if (resId == 0) return@getOrPut null
        runCatching {
            resources.openRawResource(resId).use { BitmapFactory.decodeStream(it) }
        }.getOrNull()
    }
}

private const val PET_FRAME_MS = 66L
private const val DONE_DURATION_MS = 650L

internal fun petFrameDelayMs(state: BallVisualState, ageMs: Long): Long? = when (state) {
    BallVisualState.IDLE, BallVisualState.ERROR -> null
    BallVisualState.WORKING, BallVisualState.WAITING -> PET_FRAME_MS
    BallVisualState.DONE -> (DONE_DURATION_MS - ageMs).takeIf { it > 0 }?.coerceAtMost(PET_FRAME_MS)
}
