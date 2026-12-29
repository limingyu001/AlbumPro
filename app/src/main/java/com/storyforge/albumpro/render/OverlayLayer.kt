package com.storyforge.albumpro.render

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.opengl.GLES30
import android.text.TextPaint
import com.storyforge.albumpro.data.PhotoItem
import com.storyforge.albumpro.gaze.GazeTarget
import com.storyforge.albumpro.gaze.PlaqueKind
import com.storyforge.albumpro.gaze.ZoomPanel
import com.storyforge.albumpro.layout.FocusLayout
import com.storyforge.albumpro.layout.RoomSpec
import com.storyforge.albumpro.math.Vec3
import java.util.Locale
import kotlin.math.cos
import kotlin.math.sin

/**
 * 跟随视野的界面层：
 * - 四面墙顶部各有一块「视角回正」和「退出头显」牌（世界锚定，任意朝向都能在当前面对的墙上找到）；
 * - 被注视的牌/按钮会平滑放大、提亮、扫光并带暖色柔光；
 * - 展台态在视野左右两侧绘制镜像头锁定全息信息面板（左栏档案题记、右栏照片元数据），下方绘制「返回墙面」按钮；
 * - 自动校准提示条带实时保持进度条；回正成功时在视野下方弹出淡入淡出 Toast；
 * - 视野中心绘制发光注视光标、进度环与触发脉冲。
 */
class OverlayLayer(private val res: GlResources, private val photos: List<PhotoItem>) {
    private var exitTex = 0
    private var recenterTex = 0
    private var backTex = 0
    private var calibHintTex = 0
    private var toastAutoTex = 0
    private var toastManualTex = 0
    private var holoLeftTex = 0
    private var holoRightTex = 0
    private var holoBuiltIndex = -1
    private val model = FloatArray(16)

    // 牌位/按钮悬停动画状态
    private var hoverPlaqueWall = -1
    private var hoverPlaqueKind: PlaqueKind? = null
    private var plaqueHover = 0f
    private var backHover = 0f

    fun onSurfaceCreated() {
        release()
        exitTex = createPlaqueTexture(
            title = "退出头显",
            subtitle = "注视 1.5 秒",
            accent = Color.rgb(232, 116, 92),
            accentLight = Color.rgb(255, 186, 156),
            width = 768, height = 272,
            titleSize = 84f, subtitleSize = 33f,
            titleBaseline = 124f, subtitleBaseline = 192f,
            badgeCx = 98f, badgeCy = 136f, badgeR = 54f, textX = 186f,
            icon = ICON_POWER
        )
        recenterTex = createPlaqueTexture(
            title = "视角回正",
            subtitle = "注视 1.5 秒 · 音量键长按",
            accent = Color.rgb(236, 178, 78),
            accentLight = Color.rgb(255, 226, 150),
            width = 768, height = 272,
            titleSize = 84f, subtitleSize = 33f,
            titleBaseline = 124f, subtitleBaseline = 192f,
            badgeCx = 98f, badgeCy = 136f, badgeR = 54f, textX = 186f,
            icon = ICON_ROTATE
        )
        backTex = createPlaqueTexture(
            title = "返回墙面",
            subtitle = "注视 1.5 秒",
            accent = Color.rgb(236, 178, 78),
            accentLight = Color.rgb(255, 226, 150),
            width = 640, height = 172,
            titleSize = 62f, subtitleSize = 29f,
            titleBaseline = 82f, subtitleBaseline = 130f,
            badgeCx = 72f, badgeCy = 86f, badgeR = 35f, textX = 130f,
            icon = ICON_BACK
        )
        calibHintTex = createHintTexture()
        toastAutoTex = createToastTexture("视角已自动校准", Color.rgb(255, 226, 150), Color.rgb(236, 178, 78))
        toastManualTex = createToastTexture("视角已回正", Color.rgb(255, 210, 170), Color.rgb(236, 160, 84))
        hoverPlaqueWall = -1
        hoverPlaqueKind = null
        plaqueHover = 0f
        backHover = 0f
        GlUtil.requireNoError("OverlayLayer.onSurfaceCreated")
    }

    // ---------------------------------------------------------------------
    // 纹理生成（Canvas 绘制）
    // ---------------------------------------------------------------------

    private fun createPlaqueTexture(
        title: String,
        subtitle: String,
        accent: Int,
        accentLight: Int,
        width: Int,
        height: Int,
        titleSize: Float,
        subtitleSize: Float,
        titleBaseline: Float,
        subtitleBaseline: Float,
        badgeCx: Float,
        badgeCy: Float,
        badgeR: Float,
        textX: Float,
        icon: Int
    ): Int {
        val w = width.toFloat()
        val h = height.toFloat()
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        // 整张位图不透明，避免透明纹理预乘/混合造成的边缘问题；圆角面板之外用同色系深咖。
        canvas.drawColor(Color.rgb(21, 14, 10))
        val inset = 5f
        val rect = RectF(inset, inset, w - inset, h - inset)
        val radius = h * 0.17f
        val panel = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                inset, inset, w - inset, h - inset,
                intArrayOf(Color.rgb(66, 46, 35), Color.rgb(43, 29, 21), Color.rgb(29, 19, 13)),
                floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
            )
        }
        canvas.drawRoundRect(rect, radius, radius, panel)

        // 顶部柔光
        val sheen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 4f
            shader = LinearGradient(
                0f, 0f, w, h * 0.75f,
                Color.argb(96, 255, 238, 208), Color.argb(0, 255, 238, 208), Shader.TileMode.CLAMP
            )
        }
        canvas.drawRoundRect(RectF(inset + 5f, inset + 5f, w - inset - 5f, h - inset - 5f), radius - 4f, radius - 4f, sheen)

        // 强调色描边
        val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 5f
            color = accent
            alpha = 205
        }
        canvas.drawRoundRect(RectF(inset + 4f, inset + 4f, w - inset - 4f, h - inset - 4f), radius - 3f, radius - 3f, border)

        // 左侧徽章：外圈柔光 + 渐变圆 + 深色图标
        val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = accent
            alpha = 36
        }
        canvas.drawCircle(badgeCx, badgeCy, badgeR + 13f, halo)
        val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 5f
            color = accentLight
            alpha = 130
        }
        canvas.drawCircle(badgeCx, badgeCy, badgeR + 9f, ring)
        val badge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                badgeCx - badgeR * 0.32f, badgeCy - badgeR * 0.36f, badgeR * 1.9f,
                intArrayOf(accentLight, accent, darken(accent, 0.70f)),
                floatArrayOf(0f, 0.62f, 1f), Shader.TileMode.CLAMP
            )
        }
        canvas.drawCircle(badgeCx, badgeCy, badgeR, badge)
        val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = badgeR * 0.17f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = Color.rgb(40, 24, 15)
        }
        drawIcon(canvas, icon, badgeCx, badgeCy, badgeR, iconPaint)

        // 标题与副标题（带轻微阴影增强在虚化背景上的可读性）
        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = titleSize
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setShadowLayer(6f, 0f, 3f, Color.argb(130, 0, 0, 0))
        }
        canvas.drawText(title, textX, titleBaseline, titlePaint)
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(231, 210, 187)
            textSize = subtitleSize
            typeface = Typeface.DEFAULT
        }
        canvas.drawText(subtitle, textX + 2f, subtitleBaseline, subPaint)

        // 右侧三个装饰圆点
        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }
        val dotY = h - 26f
        val dotR = height * 0.016f + 2.4f
        val dots = floatArrayOf(1f, 0.55f, 0.28f)
        for (i in 0 until 3) {
            dotPaint.alpha = (255f * dots[i]).toInt()
            canvas.drawCircle(w - 34f - i * (dotR * 3.0f), dotY, dotR, dotPaint)
        }

        val tex = GlUtil.createTextureFromBitmap(bmp, mipmaps = true, anisotropy = true)
        bmp.recycle()
        return tex
    }

    private fun drawIcon(canvas: Canvas, icon: Int, cx: Float, cy: Float, r: Float, paint: Paint) {
        when (icon) {
            ICON_POWER -> {
                val rr = r * 0.60f
                val rect = RectF(cx - rr, cy - rr, cx + rr, cy + rr)
                canvas.drawArc(rect, -55f, 290f, false, paint)
                canvas.drawLine(cx, cy - r * 0.78f, cx, cy - r * 0.14f, paint)
            }
            ICON_ROTATE -> {
                val rr = r * 0.60f
                val rect = RectF(cx - rr, cy - rr, cx + rr, cy + rr)
                canvas.drawArc(rect, 35f, 285f, false, paint)
                val theta = Math.toRadians(35.0)
                val ct = cos(theta).toFloat()
                val st = sin(theta).toFloat()
                val px = cx + rr * ct
                val py = cy + rr * st
                // 逆时针切线方向（朝上右），形成回正箭头
                val tx = st
                val ty = -ct
                val rx = ct
                val ry = st
                val path = Path()
                path.moveTo(px + tx * r * 0.42f, py + ty * r * 0.42f)
                path.lineTo(px - tx * r * 0.12f + rx * r * 0.27f, py - ty * r * 0.12f + ry * r * 0.27f)
                path.lineTo(px - tx * r * 0.12f - rx * r * 0.27f, py - ty * r * 0.12f - ry * r * 0.27f)
                path.close()
                val fill = Paint(paint).apply { style = Paint.Style.FILL }
                canvas.drawPath(path, fill)
            }
            ICON_BACK -> {
                val l = r * 0.58f
                canvas.drawLine(cx - l * 0.85f, cy, cx + l * 0.95f, cy, paint)
                canvas.drawLine(cx - l * 0.85f, cy, cx - l * 0.10f, cy - l * 0.62f, paint)
                canvas.drawLine(cx - l * 0.85f, cy, cx - l * 0.10f, cy + l * 0.62f, paint)
            }
        }
    }

    private fun createHintTexture(): Int {
        val width = 840
        val height = 176
        val w = width.toFloat()
        val h = height.toFloat()
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.rgb(21, 14, 10))
        val rect = RectF(4f, 4f, w - 4f, h - 4f)
        val radius = 34f
        val gold = Color.rgb(236, 178, 78)
        val goldLight = Color.rgb(255, 226, 150)
        val panel = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                4f, 4f, w - 4f, h - 4f,
                intArrayOf(Color.rgb(60, 42, 31), Color.rgb(40, 27, 19), Color.rgb(29, 19, 13)),
                floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
            )
        }
        canvas.drawRoundRect(rect, radius, radius, panel)
        val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 4f
            color = gold
            alpha = 170
        }
        canvas.drawRoundRect(RectF(7f, 7f, w - 7f, h - 7f), radius - 3f, radius - 3f, border)

        // 左侧准星徽章
        val cx = 80f
        val cy = 68f
        val r = 30f
        val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = gold; alpha = 34 }
        canvas.drawCircle(cx, cy, r + 12f, halo)
        val badge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                cx - r * 0.3f, cy - r * 0.35f, r * 1.9f,
                intArrayOf(goldLight, gold, darken(gold, 0.70f)),
                floatArrayOf(0f, 0.62f, 1f), Shader.TileMode.CLAMP
            )
        }
        canvas.drawCircle(cx, cy, r, badge)
        val icon = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 5.5f
            strokeCap = Paint.Cap.ROUND
            color = Color.rgb(40, 24, 15)
        }
        canvas.drawCircle(cx, cy, r * 0.42f, icon)
        val dot = Paint(icon).apply { style = Paint.Style.FILL }
        canvas.drawCircle(cx, cy, r * 0.12f, dot)
        val tick = r * 0.60f
        val tickEnd = r * 0.82f
        canvas.drawLine(cx, cy - tick, cx, cy - tickEnd, icon)
        canvas.drawLine(cx, cy + tick, cx, cy + tickEnd, icon)
        canvas.drawLine(cx - tick, cy, cx - tickEnd, cy, icon)
        canvas.drawLine(cx + tick, cy, cx + tickEnd, cy, icon)

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 40f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        canvas.drawText("正在校准视角", 136f, 64f, titlePaint)
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(231, 210, 187)
            textSize = 26f
            typeface = Typeface.DEFAULT
        }
        canvas.drawText("请正视前方并保持不动，约 1 秒完成", 138f, 108f, subPaint)

        // 右侧装饰星芒
        val spark = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = goldLight; alpha = 120 }
        canvas.drawCircle(w - 52f, 52f, 4f, spark)
        canvas.drawCircle(w - 72f, 82f, 2.5f, Paint(spark).apply { alpha = 70 })
        canvas.drawCircle(w - 40f, 96f, 2f, Paint(spark).apply { alpha = 55 })
        // 注：底部进度条由着色器按 uProgress 绘制（y 约 154~163px），此处不画静态轨道。

        val tex = GlUtil.createTextureFromBitmap(bmp, mipmaps = true, anisotropy = true)
        bmp.recycle()
        return tex
    }

    private fun createToastTexture(text: String, accentLight: Int, accent: Int): Int {
        val width = 760
        val height = 150
        val w = width.toFloat()
        val h = height.toFloat()
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.rgb(21, 14, 10))
        val rect = RectF(4f, 4f, w - 4f, h - 4f)
        val radius = 42f
        val panel = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                4f, 4f, w - 4f, h - 4f,
                intArrayOf(Color.rgb(62, 44, 32), Color.rgb(41, 28, 20), Color.rgb(29, 19, 13)),
                floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
            )
        }
        canvas.drawRoundRect(rect, radius, radius, panel)
        val sheen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 4f
            shader = LinearGradient(
                0f, 0f, w, h,
                Color.argb(96, 255, 238, 208), Color.argb(0, 255, 238, 208), Shader.TileMode.CLAMP
            )
        }
        canvas.drawRoundRect(RectF(10f, 10f, w - 10f, h - 10f), radius - 6f, radius - 6f, sheen)
        val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 5f
            color = accent
            alpha = 210
        }
        canvas.drawRoundRect(RectF(7f, 7f, w - 7f, h - 7f), radius - 3f, radius - 3f, border)

        val cx = 76f
        val cy = h * 0.5f
        val r = 34f
        val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent; alpha = 40 }
        canvas.drawCircle(cx, cy, r + 11f, halo)
        val badge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                cx - r * 0.3f, cy - r * 0.35f, r * 1.9f,
                intArrayOf(accentLight, accent, darken(accent, 0.68f)),
                floatArrayOf(0f, 0.62f, 1f), Shader.TileMode.CLAMP
            )
        }
        canvas.drawCircle(cx, cy, r, badge)
        val check = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 9f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = Color.rgb(40, 24, 15)
        }
        val path = Path()
        path.moveTo(cx - 15f, cy + 1f)
        path.lineTo(cx - 4f, cy + 12f)
        path.lineTo(cx + 17f, cy - 11f)
        canvas.drawPath(path, check)

        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 44f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val baseline = h * 0.5f - (textPaint.descent() + textPaint.ascent()) * 0.5f
        canvas.drawText(text, 138f, baseline, textPaint)

        val tex = GlUtil.createTextureFromBitmap(bmp, mipmaps = true, anisotropy = true)
        bmp.recycle()
        return tex
    }

    private fun darken(color: Int, factor: Float): Int = Color.rgb(
        (Color.red(color) * factor).toInt().coerceIn(0, 255),
        (Color.green(color) * factor).toInt().coerceIn(0, 255),
        (Color.blue(color) * factor).toInt().coerceIn(0, 255)
    )

    // ---------------------------------------------------------------------
    // 绘制
    // ---------------------------------------------------------------------

    private fun beginOverlayBatch(viewProj: FloatArray, time: Float) {
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthFunc(GLES30.GL_LEQUAL)
        GLES30.glDepthMask(true)
        GLES30.glUseProgram(res.overlayProgram)
        GLES30.glUniformMatrix4fv(res.overlayViewProjLoc, 1, false, viewProj, 0)
        GLES30.glUniform1i(res.overlayTexLoc, 0)
        GLES30.glUniform1f(res.overlayTimeLoc, time)
        GLES30.glUniform1f(res.overlayProgressLoc, -1f)
        GLES30.glUniform1f(res.overlayOpacityLoc, 1f)
        GLES30.glUniform1f(res.overlayHighlightLoc, 0f)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
    }

    private fun drawOverlayQuad(
        textureId: Int,
        origin: Vec3,
        right: Vec3,
        up: Vec3,
        normal: Vec3,
        halfWidth: Float,
        halfHeight: Float,
        highlight: Float = 0f,
        progress: Float = -1f,
        opacity: Float = 1f
    ) {
        Mat4.modelFromBasis(origin, right, up, normal, halfWidth, halfHeight, model)
        GLES30.glUniformMatrix4fv(res.overlayModelLoc, 1, false, model, 0)
        GLES30.glUniform1f(res.overlayHighlightLoc, highlight)
        GLES30.glUniform1f(res.overlayProgressLoc, progress)
        GLES30.glUniform1f(res.overlayOpacityLoc, opacity)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textureId)
        res.quad.draw()
    }

    /** 牌位/按钮背后的加法柔光。 */
    private fun drawAura(
        viewProj: FloatArray,
        center: Vec3,
        right: Vec3,
        up: Vec3,
        normal: Vec3,
        halfWidth: Float,
        halfHeight: Float,
        r: Float,
        g: Float,
        b: Float,
        intensity: Float,
        falloff: Float
    ) {
        Mat4.modelFromBasis(center, right, up, normal, halfWidth, halfHeight, model)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glDepthMask(false)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE)
        GLES30.glUseProgram(res.auraProgram)
        GLES30.glUniformMatrix4fv(res.auraViewProjLoc, 1, false, viewProj, 0)
        GLES30.glUniformMatrix4fv(res.auraModelLoc, 1, false, model, 0)
        GLES30.glUniform4f(res.auraColorLoc, r, g, b, intensity)
        GLES30.glUniform1f(res.auraFalloffLoc, falloff)
        res.quad.draw()
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDepthMask(true)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
    }

    /**
     * 每面墙顶部：左「视角回正」，右「退出头显」。
     * @param target 当前注视目标（用于牌位悬停放大/提亮/柔光）
     */
    fun drawPlaques(viewProj: FloatArray, target: GazeTarget?, dt: Float, time: Float) {
        val plaque = target as? GazeTarget.Plaque
        if (plaque != null) {
            if (plaque.wall != hoverPlaqueWall || plaque.kind != hoverPlaqueKind) {
                hoverPlaqueWall = plaque.wall
                hoverPlaqueKind = plaque.kind
                plaqueHover = 0f
            }
            plaqueHover = Fx.approach(plaqueHover, 1f, 12f, dt)
        } else {
            plaqueHover = Fx.approach(plaqueHover, 0f, 12f, dt)
        }

        val hoverKind = hoverPlaqueKind
        val hoverWall = hoverPlaqueWall
        if (hoverKind != null && hoverWall in 0 until 4 && plaqueHover > 0.01f) {
            val isExit = hoverKind == PlaqueKind.EXIT
            val base = if (isExit) EXIT_CENTERS[hoverWall] else RECENTER_CENTERS[hoverWall]
            val normal = RoomSpec.wallNormals[hoverWall]
            drawAura(
                viewProj,
                base + normal * 0.004f,
                RoomSpec.wallRights[hoverWall], RoomSpec.wallUps[hoverWall], normal,
                RoomSpec.PLAQUE_HALF_W * 1.75f, RoomSpec.PLAQUE_HALF_H * 2.1f,
                if (isExit) 1.0f else 1.0f, if (isExit) 0.48f else 0.72f, if (isExit) 0.34f else 0.32f,
                (if (isExit) 0.46f else 0.42f) * plaqueHover, 1.7f
            )
        }

        beginOverlayBatch(viewProj, time)
        // 先画未悬停的牌，最后画被注视的牌，避免放大时被相邻牌遮住。
        for (pass in 0..1) {
            for (wall in 0 until 4) {
                val right = RoomSpec.wallRights[wall]
                val up = RoomSpec.wallUps[wall]
                val normal = RoomSpec.wallNormals[wall]
                for (kind in 0..1) {
                    val isExit = kind == 0
                    val hovered = hoverKind != null && hoverWall == wall &&
                        ((isExit && hoverKind == PlaqueKind.EXIT) || (!isExit && hoverKind == PlaqueKind.RECENTER))
                    if (hovered != (pass == 1)) continue
                    val amount = if (hovered) plaqueHover else 0f
                    val s = 1f + 0.055f * amount
                    val base = if (isExit) EXIT_CENTERS[wall] else RECENTER_CENTERS[wall]
                    val center = base + normal * (0.014f * amount)
                    drawOverlayQuad(
                        if (isExit) exitTex else recenterTex,
                        center, right, up, normal,
                        RoomSpec.PLAQUE_HALF_W * s, RoomSpec.PLAQUE_HALF_H * s,
                        highlight = amount
                    )
                }
            }
        }
    }

    /**
     * 自动校准提示条：位于视野中心下方约 12°，跟随视野；底部进度条显示保持进度。
     */
    fun drawCalibrationHint(
        viewProj: FloatArray,
        forward: Vec3,
        right: Vec3,
        up: Vec3,
        holdProgress: Float,
        time: Float
    ) {
        if (calibHintTex == 0) return
        val f = forward.normalized()
        val r = right.normalized()
        val u = up.normalized()
        val width = 1.22f
        val height = width * 176f / 840f
        val center = f * 1.6f - u * 0.345f
        Mat4.modelFromBasis(center, r, u, -f, width * 0.5f, height * 0.5f, model)

        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthMask(false)
        GLES30.glUseProgram(res.overlayProgram)
        GLES30.glUniformMatrix4fv(res.overlayViewProjLoc, 1, false, viewProj, 0)
        GLES30.glUniform1i(res.overlayTexLoc, 0)
        GLES30.glUniformMatrix4fv(res.overlayModelLoc, 1, false, model, 0)
        GLES30.glUniform1f(res.overlayTimeLoc, time)
        GLES30.glUniform1f(res.overlayHighlightLoc, 0.16f + 0.10f * sin(time * 2.6f))
        GLES30.glUniform1f(res.overlayProgressLoc, holdProgress.coerceIn(0f, 1f))
        GLES30.glUniform1f(res.overlayOpacityLoc, 1f)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, calibHintTex)
        res.quad.draw()
        GLES30.glDepthMask(true)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
    }

    /**
     * 回正成功后的 Toast：位于视野下方，淡入淡出并伴随轻微回弹放大。
     * @param auto true 显示“视角已自动校准”，false 显示“视角已回正”
     */
    fun drawToast(
        viewProj: FloatArray,
        forward: Vec3,
        right: Vec3,
        up: Vec3,
        auto: Boolean,
        opacity: Float,
        scale: Float,
        time: Float
    ) {
        val tex = if (auto) toastAutoTex else toastManualTex
        if (tex == 0 || opacity <= 0.002f) return
        val f = forward.normalized()
        val r = right.normalized()
        val u = up.normalized()
        val s = scale.coerceIn(0.6f, 1.25f)
        val width = 0.98f * s
        val height = width * 150f / 760f
        val center = f * 1.5f - u * 0.315f
        Mat4.modelFromBasis(center, r, u, -f, width * 0.5f, height * 0.5f, model)

        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthMask(false)
        GLES30.glUseProgram(res.overlayProgram)
        GLES30.glUniformMatrix4fv(res.overlayViewProjLoc, 1, false, viewProj, 0)
        GLES30.glUniform1i(res.overlayTexLoc, 0)
        GLES30.glUniformMatrix4fv(res.overlayModelLoc, 1, false, model, 0)
        GLES30.glUniform1f(res.overlayTimeLoc, time)
        GLES30.glUniform1f(res.overlayHighlightLoc, 0f)
        GLES30.glUniform1f(res.overlayProgressLoc, -1f)
        GLES30.glUniform1f(res.overlayOpacityLoc, opacity.coerceIn(0f, 1f))
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        res.quad.draw()
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDepthMask(true)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
    }

    /** 展台下方的「返回墙面」按钮（带悬停柔光/放大/扫光，并随展台一起入场/淡出）。 */
    fun drawBackButton(
        viewProj: FloatArray,
        zoom: ZoomPanel,
        target: GazeTarget?,
        dt: Float,
        time: Float,
        appear: Float = 1f,
        opacity: Float = 1f
    ) {
        val op = opacity.coerceIn(0f, 1f)
        if (op <= 0.002f) return
        backHover = Fx.approach(backHover, if (target == GazeTarget.BackButton) 1f else 0f, 12f, dt)
        val centerBase = zoom.origin + zoom.right * zoom.backCenterU + zoom.up * zoom.backCenterV + zoom.normal * 0.012f
        if (backHover > 0.01f) {
            drawAura(
                viewProj,
                centerBase + zoom.normal * 0.002f,
                zoom.right, zoom.up, zoom.normal,
                zoom.backWidth * 0.5f * 1.55f, zoom.backHeight * 0.5f * 1.75f,
                1.0f, 0.72f, 0.34f, 0.42f * backHover * op, 1.8f
            )
        }
        beginOverlayBatch(viewProj, time)
        val s = (1f + 0.06f * backHover) * (0.86f + 0.14f * appear.coerceIn(0f, 1f))
        val center = centerBase + zoom.normal * (0.014f * backHover)
        drawOverlayQuad(
            backTex, center, zoom.right, zoom.up, zoom.normal,
            zoom.backWidth * 0.5f * s, zoom.backHeight * 0.5f * s,
            highlight = backHover, opacity = op
        )
    }

    /** 视野中心注视光标 + 进度环 + 触发脉冲，3D 公告板，双眼按真实深度融合。 */
    fun drawCursor(
        viewProj: FloatArray,
        forward: Vec3,
        right: Vec3,
        up: Vec3,
        hitDistance: Float,
        progress: Float,
        active: Boolean,
        time: Float,
        pulse: Float
    ) {
        val f = forward.normalized()
        val center = f * hitDistance
        val half = hitDistance * CURSOR_TAN_HALF
        Mat4.modelFromBasis(center, right, up, -f, half, half, model)

        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthMask(false)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glUseProgram(res.cursorProgram)
        GLES30.glUniformMatrix4fv(res.cursorViewProjLoc, 1, false, viewProj, 0)
        GLES30.glUniformMatrix4fv(res.cursorModelLoc, 1, false, model, 0)
        GLES30.glUniform1f(res.cursorProgressLoc, progress.coerceIn(0f, 1f))
        GLES30.glUniform1f(res.cursorActiveLoc, if (active) 1f else 0f)
        GLES30.glUniform1f(res.cursorTimeLoc, time)
        GLES30.glUniform1f(res.cursorPulseLoc, pulse.coerceIn(0f, 1f))
        res.quad.draw()
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDepthMask(true)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
    }

    // ---------------------------------------------------------------------
    // 全息信息层（头锁定左右双面板：左栏档案题记，右栏照片元数据）
    // ---------------------------------------------------------------------

    private fun aspectLabel(w: Int, h: Int): String {
        if (w <= 0 || h <= 0) return "1 : 1"
        var a = w
        var b = h
        while (b != 0) {
            val t = a % b
            a = b
            b = t
        }
        val g = if (a == 0) 1 else a
        val rw = w / g
        val rh = h / g
        return if (rw <= 32 && rh <= 32) "$rw : $rh"
        else String.format(Locale.US, "%.2f : 1", w.toFloat() / h.toFloat())
    }

    /**
     * 双面板共用的青色全息玻璃底板（设计坐标 640×800，按 1.6× 放大绘制到 1024×1280 位图）：
     * 深海军蓝渐变、横向扫描纹、外/内描边、四角高亮括号、顶部菱形标识、分隔线与强调短条，
     * 以及朝向画面中央一侧的边缘“对接脊线”（左栏在右缘、右栏在左缘，镜像对称）。
     */
    private fun createHoloCanvas(side: Int): Pair<Bitmap, Canvas> {
        val w = HOLO_PANEL_W
        val h = HOLO_PANEL_H
        val bmp = Bitmap.createBitmap(HOLO_TEX_W, HOLO_TEX_H, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        // 深海军蓝底（先铺满整张位图，再切到 640×800 设计坐标按 1.6× 放大绘制全部内容）
        canvas.drawColor(Color.rgb(3, 13, 19))
        canvas.scale(HOLO_TEX_W / HOLO_PANEL_W, HOLO_TEX_H / HOLO_PANEL_H)

        val cyan = Color.rgb(89, 232, 255)
        val cyanLight = Color.rgb(190, 248, 255)
        val panelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                4f, 4f, w - 4f, h - 4f,
                intArrayOf(Color.rgb(10, 52, 72), Color.rgb(6, 33, 48), Color.rgb(3, 20, 30)),
                floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
            )
        }
        canvas.drawRoundRect(RectF(6f, 6f, w - 6f, h - 6f), 44f, 44f, panelPaint)

        // 横向扫描纹理
        val scanPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.2f
            color = Color.argb(13, 130, 235, 255)
        }
        var sy = 26f
        while (sy < h - 22f) {
            canvas.drawLine(30f, sy, w - 30f, sy, scanPaint)
            sy += 9f
        }

        // 外/内描边
        val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 4.5f
            color = cyan
            alpha = 225
        }
        canvas.drawRoundRect(RectF(11f, 11f, w - 11f, h - 11f), 42f, 42f, border)
        val inner = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.8f
            color = cyan
            alpha = 72
        }
        canvas.drawRoundRect(RectF(23f, 23f, w - 23f, h - 23f), 32f, 32f, inner)

        // 四角高亮括号
        val corner = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 6.5f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = cyanLight
            alpha = 235
        }
        val m = 34f
        val arm = 40f
        val bracket = Path()
        bracket.moveTo(m, m + arm); bracket.lineTo(m, m); bracket.lineTo(m + arm, m)
        bracket.moveTo(w - m - arm, m); bracket.lineTo(w - m, m); bracket.lineTo(w - m, m + arm)
        bracket.moveTo(m, h - m - arm); bracket.lineTo(m, h - m); bracket.lineTo(m + arm, h - m)
        bracket.moveTo(w - m - arm, h - m); bracket.lineTo(w - m, h - m); bracket.lineTo(w - m, h - m - arm)
        canvas.drawPath(bracket, corner)

        // 朝向画面中央一侧的“对接脊线”与三个节点（左栏在右缘，右栏在左缘）
        val spineX = if (side < 0) w - 25f else 25f
        val spinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 4.5f
            strokeCap = Paint.Cap.ROUND
            shader = LinearGradient(
                0f, 230f, 0f, 570f,
                intArrayOf(
                    Color.argb(0, 110, 235, 255),
                    Color.argb(150, 110, 235, 255),
                    Color.argb(0, 110, 235, 255)
                ),
                floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP
            )
        }
        canvas.drawLine(spineX, 240f, spineX, 560f, spinePaint)
        val nodePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = cyanLight
            alpha = 215
        }
        for (ny in floatArrayOf(330f, 400f, 470f)) {
            canvas.drawCircle(spineX, ny, 4f, nodePaint)
        }

        // 顶部菱形标识
        val diamond = Path()
        diamond.moveTo(64f, 53f); diamond.lineTo(77f, 66f); diamond.lineTo(64f, 79f); diamond.lineTo(51f, 66f); diamond.close()
        canvas.drawPath(diamond, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = cyan; alpha = 230 })
        val core = Path()
        core.moveTo(64f, 60f); core.lineTo(70f, 66f); core.lineTo(64f, 72f); core.lineTo(58f, 66f); core.close()
        canvas.drawPath(core, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(5, 30, 42) })

        // 居中渐变分隔线
        val divider = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.5f
            shader = LinearGradient(
                42f, 0f, w - 42f, 0f,
                intArrayOf(
                    Color.argb(0, 110, 235, 255),
                    Color.argb(220, 110, 235, 255),
                    Color.argb(220, 110, 235, 255),
                    Color.argb(0, 110, 235, 255)
                ),
                floatArrayOf(0f, 0.3f, 0.7f, 1f), Shader.TileMode.CLAMP
            )
        }
        canvas.drawLine(42f, 100f, w - 42f, 100f, divider)

        // 强调短条
        val accent = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(48f, 0f, 142f, 0f, cyanLight, cyan, Shader.TileMode.CLAMP)
        }
        canvas.drawRoundRect(RectF(48f, 244f, 142f, 251f), 3.5f, 3.5f, accent)

        return Pair(bmp, canvas)
    }

    /** 面板顶部眉题（HOLO ARCHIVE / PHOTO DATA）与右上角 SIDE A / SIDE B 标记。 */
    private fun drawHoloHeader(canvas: Canvas, eyebrow: String, sideLabel: String, w: Float, cyanSoft: Int) {
        val eyebrowPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = cyanSoft
            textSize = 29f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            letterSpacing = 0.08f
        }
        canvas.drawText(eyebrow, 94f, 77f, eyebrowPaint)
        val sidePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = cyanSoft
            alpha = 205
            textSize = 23f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            letterSpacing = 0.08f
            textAlign = Paint.Align.RIGHT
        }
        canvas.drawText(sideLabel, w - 54f, 76f, sidePaint)
    }

    /** 面板主标题 + 副标题（两栏共用同一基线，保持左右对称）。 */
    private fun drawHoloHeading(canvas: Canvas, title: String, subtitle: String, cyanSoft: Int, ink: Int) {
        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ink
            textSize = 76f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setShadowLayer(12f, 0f, 0f, Color.argb(190, 70, 220, 255))
        }
        canvas.drawText(title, 48f, 184f, titlePaint)
        val subPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = cyanSoft
            textSize = 30f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            letterSpacing = 0.05f
        }
        canvas.drawText(subtitle, 50f, 230f, subPaint)
    }

    /** 左栏：全息影像档案标题 + 四行 72 号大字示例文本（角高约为旧版的 2 倍）。 */
    private fun createHoloLeftTexture(): Int {
        val w = HOLO_PANEL_W
        val cyanSoft = Color.rgb(143, 234, 255)
        val ink = Color.rgb(242, 253, 255)
        val (bmp, canvas) = createHoloCanvas(-1)
        drawHoloHeader(canvas, "HOLO ARCHIVE", "SIDE A", w, cyanSoft)
        drawHoloHeading(canvas, "全息影像档案", "MEMORY SAMPLE · 示例文本", cyanSoft, ink)

        val bodyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(230, 250, 255)
            textSize = 72f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            letterSpacing = 0.01f
            setShadowLayer(8f, 0f, 0f, Color.argb(140, 70, 220, 255))
        }
        val bodyLines = arrayOf("光线落在", "软木墙上，", "这一刻被安静地", "收藏。")
        for (i in bodyLines.indices) {
            canvas.drawText(bodyLines[i], 48f, 328f + i * 92f, bodyPaint)
        }

        val samplePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = cyanSoft
            alpha = 210
            textSize = 27f
            letterSpacing = 0.04f
        }
        canvas.drawText("— 示例文本 · SAMPLE TEXT —", 50f, 692f, samplePaint)

        val footerPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = cyanSoft
            alpha = 128
            textSize = 21f
            letterSpacing = 0.12f
        }
        canvas.drawText("ALBUMPRO // SPATIAL GALLERY", 50f, 746f, footerPaint)

        val tex = GlUtil.createTextureFromBitmap(bmp, mipmaps = true, anisotropy = true)
        bmp.recycle()
        return tex
    }

    /** 右栏：三组大字号真实照片元数据（标签 42 号、数值 76 号并自动适配超长分辨率），不再用装饰性状态条挤占空间。 */
    private fun createHoloRightTexture(photo: PhotoItem, index: Int, total: Int): Int {
        val w = HOLO_PANEL_W
        val cyanSoft = Color.rgb(143, 234, 255)
        val ink = Color.rgb(242, 253, 255)
        val (bmp, canvas) = createHoloCanvas(1)
        drawHoloHeader(canvas, "PHOTO DATA", "SIDE B", w, cyanSoft)
        drawHoloHeading(canvas, "影像信息", "PHOTO METADATA · 照片信息", cyanSoft, ink)

        val labelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(159, 239, 255)
            textSize = 42f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            letterSpacing = 0.03f
        }
        val subLabelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = cyanSoft
            alpha = 165
            textSize = 22f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            letterSpacing = 0.10f
            textAlign = Paint.Align.RIGHT
        }
        val valuePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ink
            textSize = 76f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            letterSpacing = 0.01f
            setShadowLayer(8f, 0f, 0f, Color.argb(140, 70, 220, 255))
        }
        val rows = arrayOf(
            arrayOf("分辨率", "RESOLUTION", String.format(Locale.US, "%d × %d px", photo.width, photo.height)),
            arrayOf("画幅比例", "ASPECT RATIO", aspectLabel(photo.width, photo.height)),
            arrayOf("展台序号", "INDEX", String.format(Locale.US, "%02d / %02d", index + 1, total))
        )
        val labelBase = floatArrayOf(304f, 472f, 640f)
        val valueBase = floatArrayOf(390f, 558f, 726f)
        val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.8f
            shader = LinearGradient(
                48f, 0f, w - 48f, 0f,
                intArrayOf(
                    Color.argb(110, 89, 232, 255),
                    Color.argb(62, 89, 232, 255),
                    Color.argb(14, 89, 232, 255)
                ),
                floatArrayOf(0f, 0.65f, 1f), Shader.TileMode.CLAMP
            )
        }
        val maxTextWidth = w - 96f
        for (i in rows.indices) {
            val row = rows[i]
            canvas.drawText(row[0], 48f, labelBase[i], labelPaint)
            canvas.drawText(row[1], w - 48f, labelBase[i] - 2f, subLabelPaint)
            fitTextSize(valuePaint, row[2], maxTextWidth, 76f, 44f)
            canvas.drawText(row[2], 48f, valueBase[i], valuePaint)
            if (i < rows.size - 1) {
                val dy = labelBase[i] + 112f
                canvas.drawLine(48f, dy, w - 48f, dy, dividerPaint)
            }
        }

        val tex = GlUtil.createTextureFromBitmap(bmp, mipmaps = true, anisotropy = true)
        bmp.recycle()
        return tex
    }

    /** 按最大宽度自动收缩字号（优先 76 号，超长分辨率时等比缩小，避免溢出面板）。 */
    private fun fitTextSize(paint: TextPaint, text: String, maxWidth: Float, preferred: Float, minSize: Float) {
        paint.textSize = preferred
        val measured = paint.measureText(text)
        if (measured > maxWidth && measured > 0f) {
            paint.textSize = (preferred * maxWidth / measured).coerceAtLeast(minSize)
        }
    }

    private fun releaseHoloTextures() {
        if (holoLeftTex != 0) { GlUtil.deleteTexture(holoLeftTex); holoLeftTex = 0 }
        if (holoRightTex != 0) { GlUtil.deleteTexture(holoRightTex); holoRightTex = 0 }
        holoBuiltIndex = -1
    }

    /**
     * 预先构建左右两块全息面板纹理（必须在 GL 线程调用）。由展台形变开始时调用一次，
     * 避免面板在淡入途中才首次建纹理造成开启动画掉帧；同一照片重复调用直接返回。
     */
    fun prepareHolo(photoIndex: Int) {
        if (holoBuiltIndex == photoIndex && holoLeftTex != 0 && holoRightTex != 0) return
        val photo = photos.getOrNull(photoIndex)
        if (photo == null) {
            releaseHoloTextures()
            return
        }
        releaseHoloTextures()
        holoLeftTex = createHoloLeftTexture()
        holoRightTex = createHoloRightTexture(photo, photoIndex, photos.size)
        holoBuiltIndex = photoIndex
    }

    /**
     * 左右镜像头锁定 HUD 面板：每帧按当前相机朝向（[forward]/[right]/[up]）分别放在视角两侧的固定位置
     * （前方 [FocusLayout.HOLO_LOCK_DISTANCE] 米、左右各 [FocusLayout.HOLO_LOCK_U] 米、上移 [FocusLayout.HOLO_LOCK_V] 米），
     * 面板平面始终与视平面平行、正对观察者——转头时两栏始终跟随并保持正面，阅读没有透视倾斜。
     * 左栏显示全息档案标题 + 四行大字号示例文本，右栏显示大字号分辨率 / 画幅比例 / 展台序号。
     * 随形变进度 [appear] 从两侧滑入淡入，带青色柔光、周期性扫光与同步上下扫描亮线。
     */
    fun drawHoloPanels(
        viewProj: FloatArray,
        photoIndex: Int,
        appear: Float,
        time: Float,
        forward: Vec3,
        right: Vec3,
        up: Vec3
    ) {
        val ap = appear.coerceIn(0f, 1f)
        if (ap <= 0.002f) return
        if (holoBuiltIndex != photoIndex || holoLeftTex == 0 || holoRightTex == 0) {
            prepareHolo(photoIndex)
        }
        if (holoBuiltIndex != photoIndex || holoLeftTex == 0 || holoRightTex == 0) return

        val f = forward.normalized()
        val r = right.normalized()
        val u = up.normalized()
        val normal = -f
        val ease = Fx.easeOutCubic(ap)
        val slide = 0.07f * (1f - ease)
        val s = 0.86f + 0.14f * ease
        val distance = FocusLayout.HOLO_LOCK_DISTANCE
        val offsetU = FocusLayout.HOLO_LOCK_U + slide
        val centerV = FocusLayout.HOLO_LOCK_V
        val halfW = FocusLayout.HOLO_LOCK_HALF_W * s
        val halfH = FocusLayout.HOLO_LOCK_HALF_H * s

        // 两侧青色全息柔光
        for (side in -1..1 step 2) {
            val center = f * distance + r * (side * offsetU) + u * centerV
            drawAura(
                viewProj, center, r, u, normal,
                halfW * 1.55f, halfH * 1.35f,
                0.24f, 0.80f, 1.0f, 0.30f * ease, 1.9f
            )
        }

        // 两块面板本体：关闭深度测试，始终叠在展台照片之上；基向量取自视角，永远正对观察者。
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthMask(false)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glUseProgram(res.overlayProgram)
        GLES30.glUniformMatrix4fv(res.overlayViewProjLoc, 1, false, viewProj, 0)
        GLES30.glUniform1i(res.overlayTexLoc, 0)
        GLES30.glUniform1f(res.overlayTimeLoc, time)
        GLES30.glUniform1f(res.overlayHighlightLoc, 0.42f + 0.10f * sin(time * 2.2f))
        GLES30.glUniform1f(res.overlayProgressLoc, -1f)
        GLES30.glUniform1f(res.overlayOpacityLoc, ap)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        for (side in -1..1 step 2) {
            val center = f * distance + r * (side * offsetU) + u * centerV
            Mat4.modelFromBasis(center, r, u, normal, halfW, halfH, model)
            GLES30.glUniformMatrix4fv(res.overlayModelLoc, 1, false, model, 0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, if (side < 0) holoLeftTex else holoRightTex)
            res.quad.draw()
        }
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDepthMask(true)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)

        // 同步上下缓慢移动的扫描亮线（加法柔光）
        val scanV = halfH * 0.78f * sin(time * 0.85f + 0.4f)
        for (side in -1..1 step 2) {
            val center = f * distance + r * (side * offsetU) + u * (centerV + scanV) + normal * 0.003f
            drawAura(
                viewProj, center, r, u, normal,
                halfW * 0.80f, 0.009f * s + 0.004f,
                0.55f, 0.95f, 1.0f, 0.36f * ease, 4.2f
            )
        }
    }

    fun release() {
        if (exitTex != 0) { GlUtil.deleteTexture(exitTex); exitTex = 0 }
        if (recenterTex != 0) { GlUtil.deleteTexture(recenterTex); recenterTex = 0 }
        if (backTex != 0) { GlUtil.deleteTexture(backTex); backTex = 0 }
        if (calibHintTex != 0) { GlUtil.deleteTexture(calibHintTex); calibHintTex = 0 }
        if (toastAutoTex != 0) { GlUtil.deleteTexture(toastAutoTex); toastAutoTex = 0 }
        if (toastManualTex != 0) { GlUtil.deleteTexture(toastManualTex); toastManualTex = 0 }
        releaseHoloTextures()
    }

    companion object {
        /** 左右全息面板的设计坐标（宽 640 × 高 800，宽高比 0.8 与 FocusLayout 的 0.450m × 0.5625m 一致）与位图尺寸。 */
        private const val HOLO_PANEL_W = 640f
        private const val HOLO_PANEL_H = 800f
        private const val HOLO_TEX_W = 1024
        private const val HOLO_TEX_H = 1280

        /** 光标四边形的半张角正切：约 1.6°，整体直径约 3.2°，1080p 双眼下约 40px。 */
        private const val CURSOR_TAN_HALF = 0.036f

        private const val ICON_POWER = 0
        private const val ICON_ROTATE = 1
        private const val ICON_BACK = 2

        /** 每面墙两块牌的固定世界坐标，避免每帧分配。 */
        private val RECENTER_CENTERS: Array<Vec3> = Array(4) { wall ->
            RoomSpec.wallPoint(wall, RoomSpec.RECENTER_U, RoomSpec.PLAQUE_CENTER_V, RoomSpec.PLAQUE_OFFSET)
        }
        private val EXIT_CENTERS: Array<Vec3> = Array(4) { wall ->
            RoomSpec.wallPoint(wall, RoomSpec.EXIT_U, RoomSpec.PLAQUE_CENTER_V, RoomSpec.PLAQUE_OFFSET)
        }
    }
}
