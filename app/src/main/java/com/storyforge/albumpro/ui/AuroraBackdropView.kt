package com.storyforge.albumpro.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * 主页面动态背景：垂直暖色渐变 + 4 个缓慢漂移的柔和径向光斑（桃 / 玫瑰 / 琥珀 / 珊瑚）。
 * 所有 Shader 与 Matrix 成员复用，onDraw 不分配对象。
 */
class AuroraBackdropView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : TickerView(context, attrs, defStyleAttr) {

    private class Blob(
        val color: Int,
        val alpha: Float,
        val radiusFactor: Float,
        val cx: Float,
        val cy: Float,
        val driftX: Float,
        val driftY: Float,
        val speed: Float,
        val phase: Float
    )

    private val blobs = arrayOf(
        Blob(0xFFFFB88A.toInt(), 0.42f, 0.62f, 0.10f, 0.06f, 0.10f, 0.05f, 0.11f, 0.0f),
        Blob(0xFFF29FA0.toInt(), 0.30f, 0.56f, 0.94f, 0.16f, 0.08f, 0.06f, 0.09f, 1.9f),
        Blob(0xFFFFD27A.toInt(), 0.38f, 0.58f, 0.12f, 0.62f, 0.09f, 0.07f, 0.13f, 3.7f),
        Blob(0xFFFFAF8C.toInt(), 0.26f, 0.54f, 0.86f, 0.86f, 0.10f, 0.05f, 0.10f, 5.1f)
    )

    private val bgPaint = Paint(Paint.DITHER_FLAG)
    private val blobPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shaders = arrayOfNulls<RadialGradient>(blobs.size)
    private val radii = FloatArray(blobs.size)
    private val matrix = Matrix()
    private var viewW = 0f
    private var viewH = 0f
    private var phase = 0f

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        viewW = w.toFloat()
        viewH = h.toFloat()
        if (viewW <= 0f || viewH <= 0f) return
        bgPaint.shader = LinearGradient(
            0f, 0f, 0f, viewH,
            0xFFFBF6EC.toInt(), 0xFFEFDFC8.toInt(), Shader.TileMode.CLAMP
        )
        val maxDim = max(viewW, viewH)
        for (i in blobs.indices) {
            val b = blobs[i]
            val radius = maxDim * b.radiusFactor
            radii[i] = radius
            val a = (b.alpha.coerceIn(0f, 1f) * 255f).toInt()
            val centerColor = (a shl 24) or (b.color and 0x00FFFFFF)
            shaders[i] = RadialGradient(
                0f, 0f, radius,
                centerColor, centerColor and 0x00FFFFFF,
                Shader.TileMode.CLAMP
            )
        }
    }

    override fun onTick(dt: Float) {
        phase += dt
        if (phase > 4096f) phase -= 4096f
    }

    override fun onDraw(canvas: Canvas) {
        if (viewW <= 0f || viewH <= 0f) return
        canvas.drawRect(0f, 0f, viewW, viewH, bgPaint)
        for (i in blobs.indices) {
            val shader = shaders[i] ?: continue
            val b = blobs[i]
            val t = phase * b.speed + b.phase
            val cx = viewW * (b.cx + b.driftX * sin(t))
            val cy = viewH * (b.cy + b.driftY * cos(t * 0.83f + b.phase))
            matrix.setTranslate(cx, cy)
            shader.setLocalMatrix(matrix)
            blobPaint.shader = shader
            canvas.drawCircle(cx, cy, radii[i], blobPaint)
        }
    }
}
