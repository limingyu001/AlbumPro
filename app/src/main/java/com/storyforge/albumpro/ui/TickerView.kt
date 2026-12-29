package com.storyforge.albumpro.ui

import android.content.Context
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View

/**
 * 约 30fps 的轻量帧驱动 View：仅在 attached、可见且窗口可见时运行，
 * 子类在 [onTick] 中推进动画状态，基类负责节流重绘。
 */
abstract class TickerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var initialized = false
    private var lastTickUptime = 0L
    private val frame = Runnable { onFrame() }

    init {
        initialized = true
        if (isAttachedToWindow) startTicker()
    }

    protected open fun onTick(dt: Float) {}

    private fun onFrame() {
        if (!initialized) return
        if (!isAttachedToWindow || visibility != View.VISIBLE || windowVisibility != View.VISIBLE) return
        val now = SystemClock.uptimeMillis()
        if (lastTickUptime == 0L) lastTickUptime = now
        val elapsed = now - lastTickUptime
        if (elapsed >= FRAME_INTERVAL_MS) {
            lastTickUptime = now
            onTick(elapsed.coerceAtMost(MAX_STEP_MS) / 1000f)
            invalidate()
        }
        postOnAnimation(frame)
    }

    private fun startTicker() {
        if (!initialized) return
        if (!isAttachedToWindow || visibility != View.VISIBLE || windowVisibility != View.VISIBLE) return
        removeCallbacks(frame)
        lastTickUptime = 0L
        postOnAnimation(frame)
    }

    private fun stopTicker() {
        if (!initialized) return
        removeCallbacks(frame)
        lastTickUptime = 0L
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startTicker()
    }

    override fun onDetachedFromWindow() {
        stopTicker()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == View.VISIBLE) startTicker() else stopTicker()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == View.VISIBLE) startTicker() else stopTicker()
    }

    companion object {
        private const val FRAME_INTERVAL_MS = 32L
        private const val MAX_STEP_MS = 120L
    }
}
