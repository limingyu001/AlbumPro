package com.storyforge.albumpro.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.view.ViewOutlineProvider

/**
 * 覆盖在「进入头显」按钮上的斜向高光扫过层：自身不消费触摸，按 18dp 圆角裁剪。
 * 每 3.6 秒扫过一次（1.25 秒扫完，其余时间静默）。
 */
class ShimmerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : TickerView(context, attrs, defStyleAttr) {

    private val radius = 18f * resources.displayMetrics.density
    private val bandPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var bandShader: LinearGradient? = null
    private var bandWidth = 0f
    private var viewW = 0f
    private var viewH = 0f
    private var elapsed = 0f

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                if (view.width > 0 && view.height > 0) {
                    outline.setRoundRect(0, 0, view.width, view.height, radius)
                }
            }
        }
        setClipToOutline(true)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        viewW = w.toFloat()
        viewH = h.toFloat()
        if (viewW <= 0f || viewH <= 0f) return
        bandWidth = viewW * 0.30f
        bandShader = LinearGradient(
            0f, 0f, bandWidth, 0f,
            intArrayOf(0x00FFFFFF, 0x66FFFFFF, 0x00FFFFFF),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    override fun onTick(dt: Float) {
        elapsed += dt
        if (elapsed > 36f) elapsed -= 36f
    }

    override fun onDraw(canvas: Canvas) {
        val shader = bandShader ?: return
        if (viewW <= 0f || viewH <= 0f) return
        val cycle = elapsed % CYCLE_SECONDS
        if (cycle > SWEEP_SECONDS) return
        val progress = cycle / SWEEP_SECONDS
        val x = -bandWidth - viewH * 0.5f + (viewW + bandWidth * 2f + viewH) * progress
        bandPaint.shader = shader
        canvas.save()
        canvas.translate(x, 0f)
        canvas.skew(-0.38f, 0f)
        canvas.drawRect(0f, -viewH, bandWidth, viewH * 2f, bandPaint)
        canvas.restore()
    }

    companion object {
        private const val SWEEP_SECONDS = 1.25f
        private const val CYCLE_SECONDS = 3.6f
    }
}
