package com.storyforge.albumpro.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import com.storyforge.albumpro.data.PhotoItem
import com.storyforge.albumpro.layout.PhotoRect
import com.storyforge.albumpro.layout.RoomSpec
import com.storyforge.albumpro.layout.WallLayout
import java.util.Random
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * 软木房间微缩实时预览。
 *
 * 静态房间（软木三面墙、地板、灯串、颗粒质感）在 onSizeChanged 里绘制并缓存为 Bitmap；
 * onDraw 只做 blit + 动态层：照片卡、呼吸暖光、尘埃、游走注视光标与环形进度弧。
 * 所有 Paint / Path / RectF / Matrix 均为成员复用，onDraw 不分配对象。
 */
class RoomPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : TickerView(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private fun dp(value: Float): Float = value * density

    private var viewW = 0f
    private var viewH = 0f
    private var phase = 0f

    // ---- 房间几何（px）----
    private var backLeft = 0f
    private var backTop = 0f
    private var backRight = 0f
    private var backBottom = 0f
    private var safeCx = 0f
    private var safeCy = 0f
    private var safeW = 0f
    private var safeH = 0f

    // ---- 数据 ----
    private var layoutRects: List<PhotoRect> = emptyList()

    // ---- 画笔（全部复用）----
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val staticPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val staticStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val backBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFFBF1E0.toInt()
    }
    private val sideBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        strokeWidth = dp(1.8f)
        color = 0xFFF6E8D2.toInt()
    }
    private val emptyFramePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.2f)
        color = 0xB3FFDDA6.toInt()
        pathEffect = DashPathEffect(floatArrayOf(dp(3.2f), dp(2.6f)), 0f)
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dustPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val gazeGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val gazeTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.1f)
        color = 0x66FFE2B0
    }
    private val gazeRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2.4f)
        strokeCap = Paint.Cap.ROUND
        color = 0xFFFFD27A.toInt()
    }
    private val gazeDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }

    // ---- 复用对象 ----
    private val pathTmp = Path()
    private val rectTmp = RectF()
    private val arcRect = RectF()
    private val glowMatrix = Matrix()
    private val gazeMatrix = Matrix()
    private val bulbMatrix = Matrix()

    // ---- 缓存 ----
    private var roomLayer: Bitmap? = null
    private var glowShader: RadialGradient? = null
    private var glowRadius = 0f
    private val gazeRadius = dp(12f)
    private val gazeGlowShader: RadialGradient = RadialGradient(
        0f, 0f, dp(22f), 0x80FFD27A.toInt(), 0x00FFD27A, Shader.TileMode.CLAMP
    )
    private val bulbGlowShader: RadialGradient = RadialGradient(
        0f, 0f, dp(11f), 0x99FFC46B.toInt(), 0x00FFC46B, Shader.TileMode.CLAMP
    )

    // 空状态虚线相框（只画在正面 0 号墙上）
    private val emptyBackRects = Array(4) { RectF() }

    // 照片卡
    private class PhotoQuad {
        val path = Path()
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        var isBack = false
        var left = 0f
        var top = 0f
        var right = 0f
        var bottom = 0f
        var radius = 0f
    }
    private val quads = ArrayList<PhotoQuad>()
    private val palette = arrayOf(
        intArrayOf(0xFFFFD9A0.toInt(), 0xFFE8A25E.toInt()),
        intArrayOf(0xFFF9C6B0.toInt(), 0xFFE0846E.toInt()),
        intArrayOf(0xFFF4E3B8.toInt(), 0xFFCDA867.toInt()),
        intArrayOf(0xFFC9DCCB.toInt(), 0xFF8FAE97.toInt()),
        intArrayOf(0xFFF6D2A0.toInt(), 0xFFC98756.toInt()),
        intArrayOf(0xFFF2B6A0.toInt(), 0xFFC96A55.toInt())
    )

    // 尘埃
    private val dustCount = 16
    private val dustX0: FloatArray
    private val dustY0: FloatArray
    private val dustSpeed: FloatArray
    private val dustSize: FloatArray
    private val dustAmp: FloatArray
    private val dustPhase: FloatArray
    private val dustTwinkle: FloatArray

    init {
        val rnd = Random(20240607L)
        dustX0 = FloatArray(dustCount) { 0.04f + rnd.nextFloat() * 0.92f }
        dustY0 = FloatArray(dustCount) { rnd.nextFloat() }
        dustSpeed = FloatArray(dustCount) { 0.010f + rnd.nextFloat() * 0.024f }
        dustSize = FloatArray(dustCount) { dp(0.7f + rnd.nextFloat() * 1.2f) }
        dustAmp = FloatArray(dustCount) { 0.015f + rnd.nextFloat() * 0.04f }
        dustPhase = FloatArray(dustCount) { rnd.nextFloat() * 6.2832f }
        dustTwinkle = FloatArray(dustCount) { 0.5f + rnd.nextFloat() * 1.1f }
    }

    /** 更新要预览的照片列表（为空时绘制虚线空相框）。 */
    fun setPhotos(photos: List<PhotoItem>) {
        val aspects = photos.map { it.aspect }
        layoutRects = runCatching { WallLayout.layoutSingleWall(aspects) }.getOrDefault(emptyList())
        rebuildQuads()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        viewW = w.toFloat()
        viewH = h.toFloat()
        if (viewW <= 0f || viewH <= 0f) return
        backLeft = viewW * 0.30f
        backRight = viewW * 0.70f
        backTop = viewH * 0.20f
        backBottom = viewH * 0.80f
        val bw = backRight - backLeft
        val bh = backBottom - backTop
        safeW = bw * 0.88f
        safeH = bh * 0.62f
        safeCx = (backLeft + backRight) * 0.5f
        safeCy = backBottom - bh * 0.22f - safeH * 0.5f
        glowRadius = viewW * 0.62f
        glowShader = if (glowRadius > 0f) {
            RadialGradient(0f, 0f, glowRadius, 0xFFFFC97A.toInt(), 0x00FFC97A, Shader.TileMode.CLAMP)
        } else {
            null
        }
        rebuildRoomLayer()
        rebuildEmptyFrames()
        rebuildQuads()
    }

    override fun onTick(dt: Float) {
        phase += dt
        if (phase > 4096f) phase -= 4096f
    }

    // ---------------------------------------------------------------- 坐标映射

    private fun backX(u: Float): Float = safeCx + (u / RoomSpec.GALLERY_SAFE_WIDTH) * safeW

    private fun backY(v: Float): Float =
        safeCy + ((RoomSpec.GALLERY_SAFE_CENTER_V - v) / RoomSpec.GALLERY_SAFE_HEIGHT) * safeH

    /** beta: 0 = 屏幕外侧前缘，1 = 靠近后墙 */
    private fun sideX(isLeftWall: Boolean, beta: Float): Float =
        if (isLeftWall) backLeft * beta else viewW + (backRight - viewW) * beta

    private fun sideTopY(beta: Float): Float =
        (viewH * OUTER_TOP) + (backTop - viewH * OUTER_TOP) * beta

    private fun sideBottomY(beta: Float): Float =
        (viewH * OUTER_BOTTOM) + (backBottom - viewH * OUTER_BOTTOM) * beta

    private fun sideY(beta: Float, v: Float): Float {
        val top = sideTopY(beta)
        val bottom = sideBottomY(beta)
        val t = ((v + RoomSpec.EYE_HEIGHT) / RoomSpec.ROOM_HEIGHT).coerceIn(0f, 1f)
        return bottom + (top - bottom) * t
    }

    private fun sideBeta(isLeftWall: Boolean, u: Float): Float {
        val half = 2f * RoomSpec.WALL_HALF
        val raw = if (isLeftWall) (u + RoomSpec.WALL_HALF) / half else (RoomSpec.WALL_HALF - u) / half
        return raw.coerceIn(0f, 1f)
    }

    // ---------------------------------------------------------------- 照片卡

    private fun rebuildQuads() {
        quads.clear()
        if (viewW <= 0f || viewH <= 0f || layoutRects.isEmpty()) return
        for (r in layoutRects) {
            // 全部照片都排布在正面 0 号墙，左右墙保持空白软木。
            val quad = if (r.wall == 0) buildBackQuad(r, quads.size) else null
            if (quad != null) quads.add(quad)
        }
    }

    private fun buildBackQuad(r: PhotoRect, paletteIndex: Int): PhotoQuad? {
        val l = max(backLeft + dp(1.5f), backX(r.u - r.width * 0.5f))
        val rr = min(backRight - dp(1.5f), backX(r.u + r.width * 0.5f))
        val t = max(backTop + dp(1.5f), backY(r.v + r.height * 0.5f))
        val b = min(backBottom - dp(3f), backY(r.v - r.height * 0.5f))
        if (rr - l < dp(2f) || b - t < dp(2f)) return null
        val q = PhotoQuad()
        q.isBack = true
        q.left = l
        q.top = t
        q.right = rr
        q.bottom = b
        q.radius = dp(2.4f)
        val colors = palette[paletteIndex % palette.size]
        q.fillPaint.shader = LinearGradient(0f, t, 0f, b, colors[0], colors[1], Shader.TileMode.CLAMP)
        return q
    }

    private fun buildSideQuad(r: PhotoRect, paletteIndex: Int, isLeftWall: Boolean): PhotoQuad? {
        val u0 = r.u - r.width * 0.5f
        val u1 = r.u + r.width * 0.5f
        val v0 = r.v - r.height * 0.5f
        val v1 = r.v + r.height * 0.5f
        val b0 = sideBeta(isLeftWall, u0)
        val b1 = sideBeta(isLeftWall, u1)
        if (abs(b1 - b0) < 0.0015f) return null
        val x0 = sideX(isLeftWall, b0)
        val x1 = sideX(isLeftWall, b1)
        if (abs(x1 - x0) < dp(1.2f)) return null
        val yTop0 = sideY(b0, v1)
        val yBot0 = sideY(b0, v0)
        val yTop1 = sideY(b1, v1)
        val yBot1 = sideY(b1, v0)
        val q = PhotoQuad()
        q.isBack = false
        q.path.reset()
        q.path.moveTo(x0, yTop0)
        q.path.lineTo(x1, yTop1)
        q.path.lineTo(x1, yBot1)
        q.path.lineTo(x0, yBot0)
        q.path.close()
        val topMin = min(yTop0, yTop1)
        val botMax = max(yBot0, yBot1)
        val colors = palette[(paletteIndex + 2) % palette.size]
        q.fillPaint.shader = LinearGradient(
            0f, topMin, 0f, max(botMax, topMin + 1f), colors[0], colors[1], Shader.TileMode.CLAMP
        )
        return q
    }

    // ---------------------------------------------------------------- 空状态相框

    private fun rebuildEmptyFrames() {
        if (viewW <= 0f || viewH <= 0f) return
        val count = emptyBackRects.size
        val gap = safeW * 0.035f
        val fw = (safeW - gap * (count - 1)) / count * 0.86f
        val fh = safeH * 0.56f
        val total = fw * count + gap * (count - 1)
        val start = safeCx - total * 0.5f
        for (i in 0 until count) {
            val l = start + i * (fw + gap)
            emptyBackRects[i].set(l, safeCy - fh * 0.5f, l + fw, safeCy + fh * 0.5f)
        }
    }

    // ---------------------------------------------------------------- 静态房间层

    private fun rebuildRoomLayer() {
        roomLayer?.let { if (!it.isRecycled) it.recycle() }
        roomLayer = null
        if (viewW <= 0f || viewH <= 0f) return
        val w = viewW.toInt().coerceAtLeast(1)
        val h = viewH.toInt().coerceAtLeast(1)
        val bmp = try {
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        } catch (e: OutOfMemoryError) {
            return
        }
        val c = Canvas(bmp)
        val p = staticPaint
        val s = staticStroke

        // 基础暗底
        p.shader = LinearGradient(
            0f, 0f, 0f, viewH, 0xFF2A1A12.toInt(), 0xFF452B1B.toInt(), Shader.TileMode.CLAMP
        )
        c.drawRect(0f, 0f, viewW, viewH, p)

        // 天花板
        pathTmp.reset()
        pathTmp.moveTo(0f, 0f)
        pathTmp.lineTo(backLeft, backTop)
        pathTmp.lineTo(backRight, backTop)
        pathTmp.lineTo(viewW, 0f)
        pathTmp.close()
        p.shader = null
        p.color = 0xFF1C110C.toInt()
        c.drawPath(pathTmp, p)

        // 地板
        pathTmp.reset()
        pathTmp.moveTo(0f, viewH)
        pathTmp.lineTo(backLeft, backBottom)
        pathTmp.lineTo(backRight, backBottom)
        pathTmp.lineTo(viewW, viewH)
        pathTmp.close()
        p.shader = LinearGradient(
            0f, backBottom, 0f, viewH, 0xFF4E321F.toInt(), 0xFF281810.toInt(), Shader.TileMode.CLAMP
        )
        c.drawPath(pathTmp, p)

        // 左侧墙（3 号墙）
        pathTmp.reset()
        pathTmp.moveTo(0f, 0f)
        pathTmp.lineTo(backLeft, backTop)
        pathTmp.lineTo(backLeft, backBottom)
        pathTmp.lineTo(0f, viewH)
        pathTmp.close()
        p.shader = LinearGradient(
            0f, 0f, backLeft, 0f, 0xFF3A2315.toInt(), 0xFF5C3921.toInt(), Shader.TileMode.CLAMP
        )
        c.drawPath(pathTmp, p)

        // 右侧墙（1 号墙）
        pathTmp.reset()
        pathTmp.moveTo(viewW, 0f)
        pathTmp.lineTo(backRight, backTop)
        pathTmp.lineTo(backRight, backBottom)
        pathTmp.lineTo(viewW, viewH)
        pathTmp.close()
        p.shader = LinearGradient(
            viewW, 0f, backRight, 0f, 0xFF3A2315.toInt(), 0xFF5C3921.toInt(), Shader.TileMode.CLAMP
        )
        c.drawPath(pathTmp, p)

        // 后墙（0 号墙）
        rectTmp.set(backLeft, backTop, backRight, backBottom)
        p.shader = LinearGradient(
            0f, backTop, 0f, backBottom, 0xFF80522E.toInt(), 0xFF5A3822.toInt(), Shader.TileMode.CLAMP
        )
        c.drawRect(rectTmp, p)
        p.shader = RadialGradient(
            safeCx, backTop + (backBottom - backTop) * 0.42f, (backRight - backLeft) * 0.80f,
            0x66FFD08A.toInt(), 0x00FFD08A, Shader.TileMode.CLAMP
        )
        c.drawRect(rectTmp, p)
        p.shader = null

        // 软木颗粒质感
        val rnd = Random(90125L)
        val speckleLight = 0x2EFFE0B0
        val speckleDark = 0x3A3A2112
        for (i in 0 until 130) {
            val x = backLeft + dp(2f) + rnd.nextFloat() * ((backRight - backLeft) - dp(4f))
            val y = backTop + dp(2f) + rnd.nextFloat() * ((backBottom - backTop) - dp(8f))
            p.color = if (i % 2 == 0) speckleLight else speckleDark
            c.drawCircle(x, y, dp(0.45f + rnd.nextFloat() * 0.95f), p)
        }
        for (side in 0 until 2) {
            val isLeftWall = side == 0
            for (i in 0 until 60) {
                val beta = 0.03f + rnd.nextFloat() * 0.94f
                val v = -RoomSpec.EYE_HEIGHT + rnd.nextFloat() * RoomSpec.ROOM_HEIGHT
                val x = sideX(isLeftWall, beta) + (rnd.nextFloat() - 0.5f) * dp(3f)
                val y = sideY(beta, v)
                p.color = if (i % 2 == 0) speckleLight else speckleDark
                c.drawCircle(x, y, dp(0.4f + rnd.nextFloat() * 0.85f), p)
            }
        }
        // 地板散点
        val backW = backRight - backLeft
        for (i in 0 until 26) {
            val fy = rnd.nextFloat()
            val halfW = (backW + (viewW - backW) * fy) * 0.5f
            val cx = viewW * 0.5f
            val x = cx + (rnd.nextFloat() * 2f - 1f) * halfW * 0.96f
            val y = backBottom + (viewH - backBottom) * fy
            p.color = 0x26FFD9A0
            c.drawCircle(x, y, dp(0.5f + rnd.nextFloat() * 0.8f), p)
        }

        // 踢脚线
        val skirtH = (backBottom - backTop) * 0.055f
        p.color = 0xFF2C1A10.toInt()
        c.drawRect(backLeft, backBottom - skirtH, backRight, backBottom, p)
        s.shader = null
        s.color = 0x40FFDCA8
        s.strokeWidth = dp(1f)
        c.drawLine(backLeft, backBottom - skirtH, backRight, backBottom - skirtH, s)

        // 墙角高光棱线
        s.color = 0x38FFE0B6
        s.strokeWidth = dp(1.1f)
        c.drawLine(backLeft, backTop, backLeft, backBottom, s)
        c.drawLine(backRight, backTop, backRight, backBottom, s)
        c.drawLine(0f, 0f, backLeft, backTop, s)
        c.drawLine(viewW, 0f, backRight, backTop, s)
        c.drawLine(0f, viewH, backLeft, backBottom, s)
        c.drawLine(viewW, viewH, backRight, backBottom, s)

        // 顶部暖色灯串
        drawStringLights(c, p, s)

        roomLayer = bmp
    }

    private fun drawStringLights(c: Canvas, p: Paint, s: Paint) {
        val x0 = viewW * 0.03f
        val y0 = viewH * 0.035f
        val x2 = viewW * 0.97f
        val y2 = viewH * 0.035f
        val cx = viewW * 0.50f
        val cy = viewH * 0.215f
        pathTmp.reset()
        pathTmp.moveTo(x0, y0)
        pathTmp.quadTo(cx, cy, x2, y2)
        s.color = 0xB3140C08.toInt()
        s.strokeWidth = dp(1.2f)
        c.drawPath(pathTmp, s)

        val bulbs = 9
        s.color = 0xCC1C110C.toInt()
        s.strokeWidth = dp(1f)
        for (i in 0 until bulbs) {
            val t = (i + 0.5f) / bulbs
            val mt = 1f - t
            val bx = mt * mt * x0 + 2f * mt * t * cx + t * t * x2
            val by = mt * mt * y0 + 2f * mt * t * cy + t * t * y2
            c.drawLine(bx, by - dp(1.2f), bx, by + dp(1.2f), s)
            bulbMatrix.setTranslate(bx, by + dp(1.5f))
            bulbGlowShader.setLocalMatrix(bulbMatrix)
            p.shader = bulbGlowShader
            p.alpha = 255
            c.drawCircle(bx, by + dp(1.5f), dp(11f), p)
            p.shader = null
            p.alpha = 255
            p.color = 0xFFFFE9BE.toInt()
            c.drawCircle(bx, by + dp(1.5f), dp(1.6f), p)
        }
        p.alpha = 255
        p.shader = null
        s.alpha = 255
        s.shader = null
    }

    // ---------------------------------------------------------------- 绘制

    override fun onDraw(canvas: Canvas) {
        if (viewW <= 0f || viewH <= 0f) return
        val layer = roomLayer
        if (layer != null && !layer.isRecycled) {
            canvas.drawBitmap(layer, 0f, 0f, bitmapPaint)
        } else {
            canvas.drawColor(0xFF2A1A12.toInt())
        }
        drawBreathingGlow(canvas)
        if (layoutRects.isEmpty()) drawEmptyFrames(canvas) else drawPhotos(canvas)
        drawDust(canvas)
        drawGaze(canvas)
    }

    private fun drawBreathingGlow(canvas: Canvas) {
        val shader = glowShader ?: return
        val cx = viewW * 0.5f
        val cy = viewH * 0.88f
        glowMatrix.setTranslate(cx, cy)
        shader.setLocalMatrix(glowMatrix)
        glowPaint.shader = shader
        val pulse = 0.5f + 0.5f * sin(phase * 0.85f)
        glowPaint.alpha = (30 + 34 * pulse).toInt().coerceIn(0, 255)
        canvas.drawCircle(cx, cy, glowRadius, glowPaint)
    }

    private fun drawEmptyFrames(canvas: Canvas) {
        val r = dp(3f)
        for (i in emptyBackRects.indices) {
            canvas.drawRoundRect(emptyBackRects[i], r, r, emptyFramePaint)
        }
    }

    private fun drawPhotos(canvas: Canvas) {
        val border = dp(1.9f)
        for (q in quads) {
            if (q.isBack) {
                val r = q.radius
                canvas.drawRoundRect(
                    q.left - border, q.top - border, q.right + border, q.bottom + border,
                    r + border, r + border, backBorderPaint
                )
                canvas.drawRoundRect(q.left, q.top, q.right, q.bottom, r, r, q.fillPaint)
            } else {
                canvas.drawPath(q.path, sideBorderPaint)
                canvas.drawPath(q.path, q.fillPaint)
            }
        }
    }

    private fun drawDust(canvas: Canvas) {
        val t = phase
        for (i in 0 until dustCount) {
            var fy = dustY0[i] - t * dustSpeed[i]
            fy -= floor(fy)
            val fx = dustX0[i] + dustAmp[i] * sin(t * 0.55f + dustPhase[i])
            val twinkle = 0.5f + 0.5f * sin(t * dustTwinkle[i] + dustPhase[i] * 1.7f)
            val alpha = (0.16f + 0.42f * twinkle).coerceIn(0f, 1f)
            dustPaint.color = Color.argb((alpha * 255f).toInt(), 255, 225, 165)
            canvas.drawCircle(fx * viewW, fy * viewH, dustSize[i], dustPaint)
        }
    }

    private fun drawGaze(canvas: Canvas) {
        val gx = viewW * (0.5f + 0.23f * cos(phase * 0.21f))
        val gy = viewH * (0.43f + 0.15f * sin(phase * 0.29f + 0.8f))

        gazeMatrix.setTranslate(gx, gy)
        gazeGlowShader.setLocalMatrix(gazeMatrix)
        gazeGlowPaint.shader = gazeGlowShader
        canvas.drawCircle(gx, gy, dp(22f), gazeGlowPaint)

        canvas.drawCircle(gx, gy, gazeRadius, gazeTrackPaint)
        arcRect.set(gx - gazeRadius, gy - gazeRadius, gx + gazeRadius, gy + gazeRadius)
        val sweep = ((phase * 0.17f) % 1f) * 360f
        canvas.drawArc(arcRect, -90f, sweep.coerceAtLeast(6f), false, gazeRingPaint)
        canvas.drawCircle(gx, gy, dp(2.6f), gazeDotPaint)
    }

    companion object {
        private const val OUTER_TOP = 0.05f
        private const val OUTER_BOTTOM = 0.95f
    }
}
