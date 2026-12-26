package com.storyforge.albumpro.render

import android.content.Context
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.util.Log
import com.storyforge.albumpro.CalibrationData
import com.storyforge.albumpro.CalibrationStore
import com.storyforge.albumpro.data.PhotoItem
import com.storyforge.albumpro.gaze.GazeAction
import com.storyforge.albumpro.gaze.GazeController
import com.storyforge.albumpro.gaze.GazeTarget
import com.storyforge.albumpro.layout.RoomSpec
import com.storyforge.albumpro.layout.WallLayout
import com.storyforge.albumpro.math.Vec3
import com.storyforge.albumpro.sensor.HeadTracker
import java.io.File
import java.util.Locale
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.atan
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.tan

/**
 * 头显渲染器（运行在 GLSurfaceView 的 GL 线程）：
 * 1. 读取头部姿态与注视状态；
 * 2. 对左右眼分别渲染到离屏纹理（软木环境层 → 照片层 → 界面层）；
 * 3. 将眼睛纹理经桶形畸变/色差预校正通道输出到屏幕左右半屏；
 * 4. 每帧提交，由 GLSurfaceView 垂直同步控制在 60fps。
 */
class HeadsetRenderer(
    context: Context,
    private val photos: List<PhotoItem>,
    private val headTracker: HeadTracker,
    private val onExitRequested: () -> Unit
) : GLSurfaceView.Renderer {

    private val appContext = context.applicationContext
    private val calibration: CalibrationData = CalibrationStore.load(appContext)
    private val gaze = GazeController(WallLayout.layout(photos.map { it.aspect }))

    private var res: GlResources? = null
    private var envLayer: EnvironmentLayer? = null
    private var photoLayer: PhotoLayer? = null
    private var overlayLayer: OverlayLayer? = null

    @Volatile
    private var pendingRecenter = false

    @Volatile
    private var pendingCloseZoom = false

    @Volatile
    private var isZoomedFlag = false

    private var exitRequested = false

    private var viewportW = 0
    private var viewportH = 0

    private var fboId = 0
    private var fboTexId = 0
    private var depthRboId = 0
    private var fboW = 0
    private var fboH = 0
    private var fboReady = false

    private var lastFrameNs = 0L
    private var fpsWindowStartNs = 0L
    private var fpsFrames = 0

    // GL 线程复用缓冲
    private val viewRot9 = FloatArray(9)
    private val headView = FloatArray(16)
    private val eyeView = FloatArray(16)
    private val proj = FloatArray(16)
    private val viewProj = FloatArray(16)

    /** 系统音量键长按触发；下一帧关闭放大并重新对准 0 号墙。 */
    fun requestRecenter() {
        pendingRecenter = true
    }

    /**
     * 返回键：放大态下只关闭放大并返回 true；墙面态返回 false，由 Activity 退出头显。
     * 在 UI 线程调用。
     */
    fun handleBackPressed(): Boolean {
        if (isZoomedFlag) {
            pendingCloseZoom = true
            isZoomedFlag = false
            return true
        }
        return false
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        // 新 EGL 上下文：重建全部 GL 资源（旧 id 不再有效）。
        fboId = 0; fboTexId = 0; depthRboId = 0; fboReady = false
        fboW = 0; fboH = 0
        lastFrameNs = 0L
        fpsWindowStartNs = 0L
        fpsFrames = 0

        val r = GlResources()
        r.init()
        res = r
        envLayer = EnvironmentLayer().also {
            it.onSurfaceCreated(File(appContext.filesDir, EnvironmentCache.DIR_NAME))
        }
        overlayLayer = OverlayLayer(r).also { it.onSurfaceCreated() }
        photoLayer = PhotoLayer(photos, r).also { it.onSurfaceCreated() }
        GlUtil.requireNoError("HeadsetRenderer.onSurfaceCreated")
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewportW = width
        viewportH = height
        if (width <= 0 || height <= 0) {
            fboReady = false
            return
        }
        if (res == null) return
        deleteFbo()
        if (!createFbo(width, height)) {
            fboReady = false
            Log.e(TAG, "Eye FBO incomplete; aborting surface setup")
            return
        }
        fboReady = true
        GlUtil.requireNoError("HeadsetRenderer.onSurfaceChanged")
        Log.d(TAG, "surface=" + width + "x" + height + " eyeFBO=" + fboW + "x" + fboH)
    }

    private fun deleteFbo() {
        if (fboId != 0) {
            GLES30.glDeleteFramebuffers(1, intArrayOf(fboId), 0)
            fboId = 0
        }
        if (fboTexId != 0) {
            GLES30.glDeleteTextures(1, intArrayOf(fboTexId), 0)
            fboTexId = 0
        }
        if (depthRboId != 0) {
            GLES30.glDeleteRenderbuffers(1, intArrayOf(depthRboId), 0)
            depthRboId = 0
        }
        fboReady = false
    }

    private fun createFbo(width: Int, height: Int): Boolean {
        val halfW = width * 0.5f
        val maxDim = max(halfW, height.toFloat())
        val scale = if (maxDim > MAX_EYE_TEX_DIM) MAX_EYE_TEX_DIM / maxDim else 1f
        val texW = max(1, (halfW * scale).roundToInt())
        val texH = max(1, (height * scale).roundToInt())

        val ids = IntArray(1)
        GLES30.glGenFramebuffers(1, ids, 0)
        fboId = ids[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboId)

        GLES30.glGenTextures(1, ids, 0)
        fboTexId = ids[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, fboTexId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, GLES30.GL_RGBA8, texW, texH)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, fboTexId, 0)

        GLES30.glGenRenderbuffers(1, ids, 0)
        depthRboId = ids[0]
        GLES30.glBindRenderbuffer(GLES30.GL_RENDERBUFFER, depthRboId)
        GLES30.glRenderbufferStorage(GLES30.GL_RENDERBUFFER, GLES30.GL_DEPTH_COMPONENT24, texW, texH)
        GLES30.glFramebufferRenderbuffer(
            GLES30.GL_FRAMEBUFFER, GLES30.GL_DEPTH_ATTACHMENT, GLES30.GL_RENDERBUFFER, depthRboId
        )

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        GLES30.glBindRenderbuffer(GLES30.GL_RENDERBUFFER, 0)

        // glCheckFramebufferStatus 需要先重新绑定
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboId)
        val fbStatus = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        if (fbStatus != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            Log.e(TAG, "glCheckFramebufferStatus = 0x" + Integer.toHexString(fbStatus))
            return false
        }

        fboW = texW
        fboH = texH
        return true
    }

    override fun onDrawFrame(gl: GL10?) {
        val r = res ?: return
        val env = envLayer ?: return
        val photosLayer = photoLayer ?: return
        val overlay = overlayLayer ?: return

        // 处理来自 UI 线程的返回/回正请求。
        if (pendingRecenter) {
            pendingRecenter = false
            gaze.closeZoom()
            // 完整姿态校准：把当前正前方对准最近一面墙的中心并调平水平线。
            headTracker.requestRecenterToNearestWall()
            isZoomedFlag = false
        }
        if (pendingCloseZoom) {
            pendingCloseZoom = false
            gaze.closeZoom()
            isZoomedFlag = false
        }

        if (!fboReady || viewportW <= 0 || viewportH <= 0) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
            GLES30.glViewport(0, 0, max(1, viewportW), max(1, viewportH))
            GLES30.glDisable(GLES30.GL_DEPTH_TEST)
            GLES30.glClearColor(0f, 0f, 0f, 1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            return
        }

        val now = System.nanoTime()
        val dt = if (lastFrameNs == 0L) 0f else ((now - lastFrameNs) * 1e-9f).coerceIn(0f, 0.10f)
        lastFrameNs = now

        // 每约 2 秒输出一次实际渲染帧率，便于 adb logcat -s HeadsetRenderer 验收。
        if (fpsWindowStartNs == 0L) fpsWindowStartNs = now
        fpsFrames++
        val fpsElapsed = now - fpsWindowStartNs
        if (fpsElapsed >= 2_000_000_000L) {
            val fps = fpsFrames * 1_000_000_000.0 / fpsElapsed.toDouble()
            Log.d(
                TAG,
                String.format(
                    Locale.US, "fps=%.1f eyeFBO=%dx%d surface=%dx%d zoom=%s",
                    fps, fboW, fboH, viewportW, viewportH, if (gaze.isZoomed) "on" else "off"
                )
            )
            fpsFrames = 0
            fpsWindowStartNs = now
        }

        // 1. 最新头部姿态与相机基向量（同时处理自动/手动完整姿态校准）
        headTracker.getViewRotation(viewRot9, now)
        Mat4.viewFromRotationRowMajor(viewRot9, headView)
        val camRight = Vec3(viewRot9[0], viewRot9[1], viewRot9[2]).normalized()
        val camUp = Vec3(viewRot9[3], viewRot9[4], viewRot9[5]).normalized()
        val camForward = Vec3(-viewRot9[6], -viewRot9[7], -viewRot9[8]).normalized()

        // 2. 注视状态机：高亮、1.5s 停留、放大、返回、退出、回正
        val gazeUpdate = gaze.update(camForward, camRight, camUp, dt)
        isZoomedFlag = gaze.isZoomed

        when (gazeUpdate.firedAction) {
            GazeAction.OPEN_DETAIL -> {
                // 用户已开始交互，取消尚未完成的自动校准，避免放大过程中画面突然跳转。
                headTracker.cancelAutoCalibration()
            }
            GazeAction.BACK_TO_WALL -> { /* gaze 已清除放大 */ }
            GazeAction.RECENTER -> {
                // 以被注视的回正牌中心方向为参考做完整姿态校准：
                // 之后视线回到自然水平位置时，正好面对该牌所在墙的中心且画面水平。
                val target = gazeUpdate.target
                if (target is GazeTarget.Plaque) {
                    val dir = RoomSpec.wallPoint(
                        target.wall, RoomSpec.RECENTER_U, RoomSpec.PLAQUE_CENTER_V, RoomSpec.PLAQUE_OFFSET
                    )
                    headTracker.requestCalibrationToPlaqueDirection(dir)
                }
            }
            GazeAction.EXIT -> {
                headTracker.cancelAutoCalibration()
                if (!exitRequested) {
                    exitRequested = true
                    onExitRequested()
                }
            }
            null -> {}
        }
        val zoomPanel = gaze.zoomPanel

        // 3. 畸变参数（屏幕空间注视场角 + 多项式系数 + 校准偏移）
        val cal = calibration
        val fovYRad = Math.toRadians(cal.fovYDeg.toDouble()).toFloat()
        val tanHalfScreen = tan(fovYRad * 0.5f)
        val k1 = CalibrationData.BASE_K1 * cal.distortionScale
        val k2 = CalibrationData.BASE_K2 * cal.distortionScale
        val chroma = CalibrationData.BASE_CHROMA * cal.distortionScale
        val hShift = cal.horizontalShiftNdc
        val vShift = cal.verticalShiftNdc
        val aspect = (viewportW * 0.5f) / viewportH.toFloat()
        val ipdHalf = cal.ipdMm * 0.001f * 0.5f
        val near = 0.05f
        val far = 50f

        // 4. 先整体清黑默认帧缓冲，然后逐眼：离屏渲染 → 畸变通道贴回对应半屏
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
        GLES30.glViewport(0, 0, viewportW, viewportH)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDepthMask(true)
        GLES30.glColorMask(true, true, true, true)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)

        for (eye in 0 until 2) {
            val isLeft = eye == 0
            val shiftX = if (isLeft) -hShift else hShift
            val shiftY = vShift
            val srcTanHalfY = StereoWarpMath.srcTanHalfY(
                tanHalfScreen, shiftX, shiftY, aspect, k1, k2, chroma
            )
            val srcFovY = 2f * atan(srcTanHalfY)

            // ---- 4a. 渲染眼睛纹理 ----
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboId)
            GLES30.glViewport(0, 0, fboW, fboH)
            GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
            GLES30.glColorMask(true, true, true, true)
            GLES30.glDepthMask(true)
            GLES30.glClearColor(0.08f, 0.06f, 0.04f, 1f)
            GLES30.glClearDepthf(1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)

            // 环境层：只采样已烘焙 cubemap；源纹理 FOV 含畸变 overscan。
            env.draw(r, viewRot9, aspect * srcTanHalfY, srcTanHalfY)

            // 照片层（墙面 + 放大卡片），使用带 IPD 眼位偏移的源投影。
            val eyeOffsetX = if (isLeft) -ipdHalf else ipdHalf
            Mat4.eyeView(headView, eyeOffsetX, eyeView)
            Mat4.perspective(srcFovY, aspect, near, far, proj)
            Mat4.multiply(proj, eyeView, viewProj)
            photosLayer.draw(viewProj, camForward, gazeUpdate.targetPhotoIndex, zoomPanel)

            // 界面层：四面墙的退出/回正牌 + 放大时的返回按钮 + 注视光标/进度环。
            overlay.drawPlaques(viewProj)
            if (zoomPanel != null) overlay.drawBackButton(viewProj, zoomPanel)
            if (headTracker.shouldShowCalibrationHint) {
                overlay.drawCalibrationHint(viewProj, camForward, camRight, camUp)
            }
            overlay.drawCursor(
                viewProj, camForward, camRight, camUp,
                gazeUpdate.hitDistance, gazeUpdate.progress, gazeUpdate.target != null
            )

            // ---- 4b. 畸变预校正通道 -> 屏幕左/右半屏 ----
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            val regionX = if (isLeft) 0 else viewportW / 2
            val regionW = if (isLeft) viewportW / 2 else viewportW - viewportW / 2
            GLES30.glViewport(regionX, 0, regionW, viewportH)
            GLES30.glEnable(GLES30.GL_SCISSOR_TEST)
            GLES30.glScissor(regionX, 0, regionW, viewportH)
            GLES30.glDisable(GLES30.GL_DEPTH_TEST)
            GLES30.glDisable(GLES30.GL_BLEND)
            GLES30.glDepthMask(false)

            GLES30.glUseProgram(r.distortionProgram)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, fboTexId)
            GLES30.glUniform1i(r.distEyeTexLoc, 0)
            GLES30.glUniform1f(r.distAspectLoc, aspect)
            GLES30.glUniform2f(r.distShiftLoc, shiftX, shiftY)
            GLES30.glUniform1f(r.distTanHalfLoc, tanHalfScreen)
            GLES30.glUniform1f(r.distSrcTanHalfLoc, srcTanHalfY)
            GLES30.glUniform1f(r.distK1Loc, k1)
            GLES30.glUniform1f(r.distK2Loc, k2)
            GLES30.glUniform1f(r.distChromaLoc, chroma)
            r.quad.draw()
            // 解绑颜色附件纹理，避免下一只眼渲染进 FBO 时它仍绑定在纹理单元上。
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
            GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
        }

        // 恢复对默认帧缓冲有意义的 GL 状态
        GLES30.glUseProgram(0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glDepthMask(true)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
    }

    companion object {
        private const val TAG = "HeadsetRenderer"
        private const val MAX_EYE_TEX_DIM = 1280f
    }
}
