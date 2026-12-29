package com.storyforge.albumpro.ui

import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator

/**
 * 通用按压缩放反馈：按下 0.96，抬起 / 取消回弹到 1。
 * OnTouchListener 不消费事件，不影响原有 OnClickListener；禁用状态不缩放。
 */
object PressScale {
    private const val PRESSED_SCALE = 0.96f
    private val downInterpolator = DecelerateInterpolator()
    private val upInterpolator = OvershootInterpolator(1.6f)

    fun attach(view: View) = attach(view, PRESSED_SCALE)

    fun attach(view: View, pressedScale: Float) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (v.isEnabled) {
                        v.animate().cancel()
                        v.animate()
                            .scaleX(pressedScale)
                            .scaleY(pressedScale)
                            .setDuration(120L)
                            .setInterpolator(downInterpolator)
                            .start()
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().cancel()
                    v.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(170L)
                        .setInterpolator(upInterpolator)
                        .start()
                }
            }
            false
        }
    }
}
