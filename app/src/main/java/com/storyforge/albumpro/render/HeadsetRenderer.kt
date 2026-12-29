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
import com.storyforge.albumpro.gaze.ZoomPanel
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
 * 2. 对左右眼分别渲染到离屏纹理：软木环境 → 氛围层（串灯/洗墙光）→ 照片层（圆角相纸卡、悬停动效、
 *    放大聚焦幕布与淡入面板）→ 界面层（牌位/按钮悬停、提示条进度、回正 Toast、注视光标与脉冲）→ 光尘；
 * 3. 将眼睛纹理经桶形畸变/色差预校正 + 暖调/暗角/去色带/入眼淡入通道输出到屏幕左右半屏；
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
    // 全部照片排布在正面 0 号墙（单面照片墙）；其他墙面不显示照片。
    private val gaze = GazeController(WallLayout.layoutSingleWall(photos.map { it.aspect }))

    private var res: GlResources? = null
    private var envLayer: EnvironmentLayer? = null
    private var photoLayer: PhotoLayer? = null
    private var overlayLayer: OverlayLayer? = null
    private var atmosphere: AtmosphereLayer? = null

    @Volatile
    private var pendingRecenter = false

    @Volatile
    private var pendingCloseZoom = false

    @Volatile
    private var isZoomedFlag = false

    private var exitRequested = false
    private var exitFadeStartNs = 0L
    private var exitNotified = false

    private var viewportW = 0
    private var viewportH = 0

    private var fboId = 0
    private var fboTexId = 0
    private var depthRboId = 0
    private var fboW = 0
    private var fboH = 0
    private var fboReady = false

    private var lastFrameNs = 0L
    private var sceneStartNs = 0L
    private var fadeStartNs = 0L
    private var fpsWindowStartNs = 0L
    private var fpsFrames = 0

    // ---- 视觉动效状态（仅 GL 线程）----
    // 全息展台形变状态：morphPanel 在展台激活或退场动画期间保持非空；morphLinear 0（墙面）→1（完整展台）。
    private var morphPanel: ZoomPanel? = null
    private var morphLinear = 0f
    private var morphTarget = 0f
    private var firePulseStartNs = 0L
    private var toastStartNs = 0L
    private var toastActive = false
    private var toastAuto = false
    private var lastCalibrationSerial = -1

    // GL 线程复用缓冲
    private val viewRot9 = FloatArray(9)
    private val headView = FloatArray(16)
    private val eyeView = FloatArray(16)
    private val proj = FloatArray(16)
    private val viewProj = FloatArray(16)

    /** 系统音量键长按触发；下一帧关闭放大并重新对准最近一面墙中心。 */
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
        sceneStartNs = 0L
        fadeStartNs = 0L
        fpsWindowStartNs = 0L
        fpsFrames = 0

        morphPanel = null
        morphLinear = 0f
        morphTarget = 0f
        firePulseStartNs = 0L
        toastStartNs = 0L
        toastActive = false
        lastCalibrationSerial = headTracker.calibrationCount
        exitRequested = false
        exitFadeStartNs = 0L
        exitNotified = false
        isZoomedFlag = gaze.isZoomed

        val r = GlResources()
        r.init()
        res = r
        envLayer = EnvironmentLayer().also {
            it.onSurfaceCreated(File(appContext.filesDir, EnvironmentCache.DIR_NAME))
        }
        atmosphere = AtmosphereLayer().also { it.onSurfaceCreated() }
        overlayLayer = OverlayLayer(r, photos).also { it.onSurfaceCreated() }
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
        // 源纹理需要覆盖畸变通道的 overscan 采样：按“源视场 / 屏幕视场”比例放大单眼 FBO，
        // 否则（旧版 1280 上限）屏幕中心实际只用到约 950px 再放大回 1600px，会明显发糊。
        val cal = calibration
        val eyeAspect = halfW / height.toFloat()
        val k1f = CalibrationData.BASE_K1 * cal.distortionScale
        val k2f = CalibrationData.BASE_K2 * cal.distortionScale
        val chromaF = CalibrationData.BASE_CHROMA * cal.distortionScale
        val hShiftF = cal.horizontalShiftNdc
        val vShiftF = cal.verticalShiftNdc
        val overL = StereoWarpMath.computeOverscan(-hShiftF, vShiftF, eyeAspect, k1f, k2f, chromaF)
        val overR = StereoWarpMath.computeOverscan(hShiftF, vShiftF, eyeAspect, k1f, k2f, chromaF)
        val overscan = max(overL, overR) * StereoWarpMath.SOURCE_SAFETY
        val target = StereoWarpMath.eyeTargetSize(halfW.roundToInt(), height, overscan, MAX_EYE_TEX_DIM)
        val texW = target[0]
        val texH = target[1]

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
        val atm = atmosphere ?: return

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
        if (sceneStartNs == 0L) sceneStartNs = now
        val dt = if (lastFrameNs == 0L) 0f else ((now - lastFrameNs) * 1e-9f).coerceIn(0f, 0.10f)
        lastFrameNs = now
        val sceneTime = ((now - sceneStartNs) * 1e-9f).coerceAtLeast(0f)

        // 入眼淡入：每次新建 EGL 上下文后从黑场平滑亮起，避免画面突跳。
        if (fadeStartNs == 0L) fadeStartNs = now
        val fadeT = ((now - fadeStartNs) * 1e-6f / FADE_MS).coerceIn(0f, 1f)
        val fade = Fx.easeOutCubic(fadeT)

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

        // 校准事件 → 视野下方回正 Toast
        val calSerial = headTracker.calibrationCount
        if (calSerial != lastCalibrationSerial) {
            lastCalibrationSerial = calSerial
            toastStartNs = now
            toastAuto = headTracker.lastCalibrationWasAuto
            toastActive = true
            // 校准瞬间视角会跳变：清空校准前累计的注视进度，避免“刚校准完就自动进入展台”。
            gaze.resetDwell()
        }

        // 2. 注视状态机：高亮、1.5s 停留、放大、返回、退出、回正
        val gazeUpdate = gaze.update(camForward, camRight, camUp, dt)
        isZoomedFlag = gaze.isZoomed

        if (gazeUpdate.firedAction != null) {
            firePulseStartNs = now
        }
        when (gazeUpdate.firedAction) {
            GazeAction.OPEN_DETAIL -> {
                // 用户已开始交互，取消尚未完成的自动校准，避免放大过程中画面突然跳转。
                headTracker.cancelAutoCalibration()
                // 进入全息展台时立即收起校准 Toast，避免它遮挡展台主图与返回按钮。
                toastActive = false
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
                    // 先让画面在约 0.36 秒内平滑淡出，再通知 Activity 结束，避免突然切回普通页面。
                    exitRequested = true
                    exitFadeStartNs = now
                }
            }
            null -> {}
        }

        // 退出淡出（注视退出牌触发后逐帧压黑，淡出结束再真正结束 Activity）
        var fadeAll = fade
        if (exitFadeStartNs != 0L) {
            val t = ((now - exitFadeStartNs) * 1e-6f / EXIT_FADE_MS).coerceIn(0f, 1f)
            fadeAll *= 1f - Fx.easeInOutCubic(t)
            if (t >= 1f && !exitNotified) {
                exitNotified = true
                onExitRequested()
            }
        }

        // 3. 全息展台形变状态机：墙面网格 ⇄ 展台目标之间做连续几何过渡（照片自然飞行/飞回，不再淡入硬切）
        val activePanel = gaze.zoomPanel
        if (activePanel != null) {
            if (morphPanel == null || morphPanel!!.photoIndex != activePanel.photoIndex) {
                morphPanel = activePanel
                morphLinear = 0f
                // 在形变开始前一次性构建左右全息面板纹理，避免面板淡入途中才建纹理造成掉帧。
                overlay.prepareHolo(activePanel.photoIndex)
            }
            morphTarget = 1f
        } else if (morphPanel != null) {
            morphTarget = 0f
        }
        if (morphPanel != null) {
            val opening = morphTarget > 0.5f
            val speed = if (opening) 1f / MORPH_OPEN_SECONDS else 1f / MORPH_CLOSE_SECONDS
            morphLinear = (morphLinear + (if (opening) 1f else -1f) * speed * dt).coerceIn(0f, 1f)
            if (!opening && morphLinear <= 0f) {
                morphPanel = null
                morphTarget = 0f
            }
        }
        val morphActive = morphPanel != null && morphLinear > 0.0005f
        if (!morphActive) {
            photosLayer.releaseDetailIfClosed()
        }
        val morphT = Fx.easeInOutCubic(morphLinear)
        // 背景压暗 / 全息面板 / 返回按钮 / 光尘都随形变进度平滑升降，不出现硬切：
        val dimAlpha = 0.62f * Fx.smoothstep(0.06f, 0.92f, morphT)
        val holoAppear = Fx.smoothstep(0.24f, 0.92f, morphT)
        val backAppear = Fx.smoothstep(0.36f, 0.96f, morphT)
        val dustOpacity = 1f - 0.75f * Fx.smoothstep(0.15f, 0.95f, morphT)

        // 注视触发脉冲（0.5 秒内扩散消散）
        val pulse = if (firePulseStartNs == 0L) 0f else Fx.pulse(((now - firePulseStartNs) * 1e-9f).coerceAtLeast(0f), PULSE_SECONDS)

        // 回正 Toast 的透明度与回弹缩放
        var toastOpacity = 0f
        var toastScale = 1f
        if (toastActive) {
            val elapsed = ((now - toastStartNs) * 1e-9f).coerceAtLeast(0f)
            toastOpacity = Fx.fadeInOut(elapsed, TOAST_SECONDS, 0.16f, 0.45f)
            val inT = (elapsed / 0.26f).coerceIn(0f, 1f)
            toastScale = 0.90f + 0.10f * Fx.easeOutBack(inT)
            if (elapsed >= TOAST_SECONDS) {
                toastActive = false
                toastOpacity = 0f
            }
        }

        // 4. 畸变参数（屏幕空间注视场角 + 多项式系数 + 校准偏移）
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

        // 5. 先整体清黑默认帧缓冲，然后逐眼：离屏渲染 → 畸变通道贴回对应半屏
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

            // 带 IPD 眼位偏移的源投影（环境 cubemap 在无穷远，只用头部旋转）。
            val eyeOffsetX = if (isLeft) -ipdHalf else ipdHalf
            Mat4.eyeView(headView, eyeOffsetX, eyeView)
            Mat4.perspective(srcFovY, aspect, near, far, proj)
            Mat4.multiply(proj, eyeView, viewProj)
            // 悬停/缩放等动画状态每帧只推进一次（左眼），右眼复用同一状态，避免双眼动效不同步。
            val eyeDt = if (isLeft) dt else 0f

            // ---- 5a. 渲染眼睛纹理 ----
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboId)
            GLES30.glViewport(0, 0, fboW, fboH)
            GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
            GLES30.glColorMask(true, true, true, true)
            GLES30.glDepthMask(true)
            GLES30.glClearColor(0.06f, 0.045f, 0.035f, 1f)
            GLES30.glClearDepthf(1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)

            // 环境层：只采样已烘焙 cubemap；源纹理 FOV 含畸变 overscan。
            env.draw(r, viewRot9, aspect * srcTanHalfY, srcTanHalfY)

            // 氛围层：墙顶串灯 + 柔和洗墙光（加法混合，不写深度）。
            atm.drawFairyLights(r, viewProj, camRight, camUp, camForward, sceneTime)

            // 照片层：
            // - 墙面态：正面 0 号墙上的相纸卡（圆角、悬停暖金边/柔光/抬起）；
            // - 展台形变态：同一批照片在墙面与展台目标之间连续飞行（压暗幕布先画，只压暗房间不压暗照片）。
            if (morphActive) {
                photosLayer.drawFocusBackdrop(dimAlpha)
                photosLayer.drawMorph(
                    viewProj, morphPanel!!, morphLinear, sceneTime,
                    requestDetail = activePanel != null, dt = eyeDt
                )
            } else {
                photosLayer.drawWall(viewProj, camForward, gazeUpdate.targetPhotoIndex, sceneTime, eyeDt)
            }

            // 光尘：世界锚定、被照片卡片遮挡；先于界面层绘制，避免光点落在牌位/提示条上；展台时平滑变淡。
            atm.drawDust(r, viewProj, camRight, camUp, sceneTime, dustOpacity)

            // 界面层：牌位（仅墙面态）、头锁定全息 UI 面板 + 返回按钮（随形变进度出现/收起）、
            // 自动校准提示条（带进度条）、回正 Toast。
            if (!morphActive) {
                overlay.drawPlaques(viewProj, gazeUpdate.target, eyeDt, sceneTime)
            }
            if (morphActive) {
                val mp = morphPanel!!
                // 全息信息层为左右镜像头锁定 HUD：固定在视角两侧、始终面向观察者，无透视倾斜。
                overlay.drawHoloPanels(
                    viewProj, mp.photoIndex, holoAppear, sceneTime,
                    camForward, camRight, camUp
                )
                overlay.drawBackButton(
                    viewProj, mp,
                    if (activePanel != null) gazeUpdate.target else null,
                    eyeDt, sceneTime, backAppear, backAppear
                )
            }
            if (headTracker.shouldShowCalibrationHint && !morphActive) {
                overlay.drawCalibrationHint(
                    viewProj, camForward, camRight, camUp, headTracker.calibrationHintProgress, sceneTime
                )
            }
            if (toastOpacity > 0.002f && !morphActive) {
                overlay.drawToast(viewProj, camForward, camRight, camUp, toastAuto, toastOpacity, toastScale, sceneTime)
            }

            // 注视光标 + 进度环 + 触发脉冲（永远最上层，双眼按命中的真实距离融合）。
            overlay.drawCursor(
                viewProj, camForward, camRight, camUp,
                gazeUpdate.hitDistance, gazeUpdate.progress, gazeUpdate.target != null,
                sceneTime, pulse
            )

            // ---- 5b. 畸变预校正通道 -> 屏幕左/右半屏 ----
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
            GLES30.glUniform1f(r.distFadeLoc, fadeAll)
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
        private const val MAX_EYE_TEX_DIM = 2048f
        private const val FADE_MS = 800f
        private const val PULSE_SECONDS = 0.5f
        private const val TOAST_SECONDS = 1.8f
        private const val EXIT_FADE_MS = 360f
        private const val MORPH_OPEN_SECONDS = 0.72f
        private const val MORPH_CLOSE_SECONDS = 0.55f
    }
}
