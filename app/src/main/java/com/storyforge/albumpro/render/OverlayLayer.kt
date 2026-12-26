package com.storyforge.albumpro.render

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.opengl.GLES30
import com.storyforge.albumpro.gaze.ZoomPanel
import com.storyforge.albumpro.layout.RoomSpec
import com.storyforge.albumpro.math.Vec3

/**
 * 跟随视野的界面层：
 * - 四面墙顶部各有一块「视角回正」和「退出头显」牌（世界锚定，任意朝向都能在当前面对的墙上找到）；
 * - 放大时在照片下方绘制「返回墙面」按钮；
 * - 视野中心绘制注视光标与 1.5 秒进度环（3D 公告板，双眼正确融合）。
 */
class OverlayLayer(private val res: GlResources) {
    private var exitTex = 0
    private var recenterTex = 0
    private var backTex = 0
    private var calibHintTex = 0
    private val model = FloatArray(16)

    fun onSurfaceCreated() {
        exitTex = createPlaqueTexture(
            title = "退出头显",
            subtitle = "注视 1.5 秒",
            accent = Color.rgb(224, 100, 79),
            height = 228,
            titleSize = 72f,
            titleBaseline = 108f,
            subtitleSize = 32f,
            subtitleBaseline = 170f
        )
        recenterTex = createPlaqueTexture(
            title = "视角回正",
            subtitle = "注视 1.5 秒 · 音量键长按",
            accent = Color.rgb(234, 178, 79),
            height = 228,
            titleSize = 72f,
            titleBaseline = 108f,
            subtitleSize = 32f,
            subtitleBaseline = 170f
        )
        backTex = createPlaqueTexture(
            title = "返回墙面",
            subtitle = "注视 1.5 秒",
            accent = Color.rgb(234, 178, 79),
            height = 172,
            titleSize = 62f,
            titleBaseline = 82f,
            subtitleSize = 30f,
            subtitleBaseline = 132f
        )
        calibHintTex = createHintTexture("自动校准中：请正视前方并保持不动")
        GlUtil.requireNoError("OverlayLayer.onSurfaceCreated")
    }

    /** 头显内顶部/下方的自动校准提示条（单行深色不透明牌）。 */
    private fun createHintTexture(text: String): Int {
        val width = 800
        val height = 112
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.rgb(39, 28, 21))
        val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 6f
            color = Color.rgb(234, 178, 79)
        }
        canvas.drawRoundRect(8f, 8f, width - 8f, height - 8f, 22f, 22f, border)
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 40f
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val baseline = height * 0.5f - (textPaint.descent() + textPaint.ascent()) * 0.5f
        canvas.drawText(text, width * 0.5f, baseline, textPaint)
        val tex = GlUtil.createTextureFromBitmap(bmp, mipmaps = true, anisotropy = true)
        bmp.recycle()
        return tex
    }

    private fun createPlaqueTexture(
        title: String,
        subtitle: String,
        accent: Int,
        height: Int,
        titleSize: Float,
        titleBaseline: Float,
        subtitleSize: Float,
        subtitleBaseline: Float
    ): Int {
        val width = 640
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        // 整张位图不透明，避免透明纹理预乘/混合造成的边缘问题。
        canvas.drawColor(Color.rgb(39, 28, 21))
        val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 8f
            color = accent
        }
        canvas.drawRoundRect(12f, 12f, width - 12f, height - 12f, 26f, 26f, border)

        val bar = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = accent
        }
        canvas.drawRoundRect(30f, 28f, 42f, height - 28f, 6f, 6f, bar)

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = titleSize
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val subtitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(226, 207, 187)
            textSize = subtitleSize
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT
        }
        val cx = width * 0.5f + 12f
        canvas.drawText(title, cx, titleBaseline, titlePaint)
        canvas.drawText(subtitle, cx, subtitleBaseline, subtitlePaint)

        val tex = GlUtil.createTextureFromBitmap(bmp, mipmaps = true, anisotropy = true)
        bmp.recycle()
        return tex
    }

    private fun beginOverlayBatch(viewProj: FloatArray) {
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthFunc(GLES30.GL_LEQUAL)
        GLES30.glDepthMask(true)
        GLES30.glUseProgram(res.overlayProgram)
        GLES30.glUniformMatrix4fv(res.overlayViewProjLoc, 1, false, viewProj, 0)
        GLES30.glUniform1i(res.overlayTexLoc, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
    }

    private fun drawOverlayQuad(
        textureId: Int,
        origin: Vec3,
        right: Vec3,
        up: Vec3,
        normal: Vec3,
        width: Float,
        height: Float
    ) {
        Mat4.modelFromBasis(origin, right, up, normal, width * 0.5f, height * 0.5f, model)
        GLES30.glUniformMatrix4fv(res.overlayModelLoc, 1, false, model, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textureId)
        res.quad.draw()
    }

    /** 每面墙顶部：左「视角回正」，右「退出头显」。 */
    fun drawPlaques(viewProj: FloatArray) {
        beginOverlayBatch(viewProj)
        val width = RoomSpec.PLAQUE_HALF_W * 2f
        val height = RoomSpec.PLAQUE_HALF_H * 2f
        for (wall in 0 until 4) {
            val right = RoomSpec.wallRights[wall]
            val up = RoomSpec.wallUps[wall]
            val normal = RoomSpec.wallNormals[wall]
            drawOverlayQuad(recenterTex, RECENTER_CENTERS[wall], right, up, normal, width, height)
            drawOverlayQuad(exitTex, EXIT_CENTERS[wall], right, up, normal, width, height)
        }
    }

    /**
     * 跟随视野的自动校准提示条：位于视野中心下方约 12°，
     * 使用各眼 viewProj 绘制在相机前 1.6m 处，左右眼自然融合。
     */
    fun drawCalibrationHint(viewProj: FloatArray, forward: Vec3, right: Vec3, up: Vec3) {
        if (calibHintTex == 0) return
        val f = forward.normalized()
        val r = right.normalized()
        val u = up.normalized()
        val center = f * 1.6f - u * 0.34f
        val width = 1.14f
        val height = width * 112f / 800f
        Mat4.modelFromBasis(center, r, u, -f, width * 0.5f, height * 0.5f, model)

        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthMask(false)
        GLES30.glUseProgram(res.overlayProgram)
        GLES30.glUniformMatrix4fv(res.overlayViewProjLoc, 1, false, viewProj, 0)
        GLES30.glUniform1i(res.overlayTexLoc, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glUniformMatrix4fv(res.overlayModelLoc, 1, false, model, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, calibHintTex)
        res.quad.draw()
        GLES30.glDepthMask(true)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
    }

    /** 放大面板下方的「返回墙面」按钮。 */
    fun drawBackButton(viewProj: FloatArray, zoom: ZoomPanel) {
        beginOverlayBatch(viewProj)
        val center = zoom.origin + zoom.right * zoom.backCenterU + zoom.up * zoom.backCenterV + zoom.normal * 0.012f
        drawOverlayQuad(backTex, center, zoom.right, zoom.up, zoom.normal, zoom.backWidth, zoom.backHeight)
    }

    /** 视野中心注视光标 + 进度环，3D 公告板，双眼按真实深度融合。 */
    fun drawCursor(
        viewProj: FloatArray,
        forward: Vec3,
        right: Vec3,
        up: Vec3,
        hitDistance: Float,
        progress: Float,
        active: Boolean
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
        res.quad.draw()
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDepthMask(true)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
    }

    fun release() {
        if (exitTex != 0) { GlUtil.deleteTexture(exitTex); exitTex = 0 }
        if (recenterTex != 0) { GlUtil.deleteTexture(recenterTex); recenterTex = 0 }
        if (backTex != 0) { GlUtil.deleteTexture(backTex); backTex = 0 }
        if (calibHintTex != 0) { GlUtil.deleteTexture(calibHintTex); calibHintTex = 0 }
    }

    companion object {
        /** 光标四边形的半张角正切：约 1.6°，整体直径约 3.2°，1080p 双眼下约 40px。 */
        private const val CURSOR_TAN_HALF = 0.028f

        /** 每面墙两块牌的固定世界坐标，避免每帧分配。 */
        private val RECENTER_CENTERS: Array<Vec3> = Array(4) { wall ->
            RoomSpec.wallPoint(wall, RoomSpec.RECENTER_U, RoomSpec.PLAQUE_CENTER_V, RoomSpec.PLAQUE_OFFSET)
        }
        private val EXIT_CENTERS: Array<Vec3> = Array(4) { wall ->
            RoomSpec.wallPoint(wall, RoomSpec.EXIT_U, RoomSpec.PLAQUE_CENTER_V, RoomSpec.PLAQUE_OFFSET)
        }
    }
}
