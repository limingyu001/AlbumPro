package com.storyforge.albumpro

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Toast
import com.storyforge.albumpro.data.PhotoRepository
import com.storyforge.albumpro.render.HeadsetRenderer
import com.storyforge.albumpro.sensor.HeadTracker

/**
 * 头显模式容器：横屏、沉浸式全屏、常亮、GLSurfaceView 连续渲染、低延迟姿态跟踪。
 * 退出方式：注视墙顶「退出头显」牌 1.5 秒；或系统返回键（放大态先回墙面）。
 * 回正方式：注视墙顶「视角回正」牌 1.5 秒；或长按音量加/减键 600ms。
 */
class HeadsetActivity : Activity() {

    private lateinit var glView: GLSurfaceView
    private lateinit var renderer: HeadsetRenderer
    private lateinit var headTracker: HeadTracker
    private val mainHandler = Handler(Looper.getMainLooper())
    private val volumeRunnables = HashMap<Int, Runnable>()
    private val volumeFired = HashSet<Int>()
    private var noGyroToastShown = false
    private var lastDisplayRotation = -1
    private var displayListenerRegistered = false

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            notifyDisplayRotationIfChanged()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val attrs = window.attributes
        attrs.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        window.attributes = attrs

        // 姿态跟踪每帧轮询真实 Display 旋转，避免 sensorLandscape 切换时用到旧映射。
        headTracker = HeadTracker(this) { displayRotation() }
        val photos = PhotoRepository.get(this).photos()
        renderer = HeadsetRenderer(this, photos, headTracker) {
            // 注视退出牌触发：切回主线程结束头显页面。
            mainHandler.post {
                if (!isFinishing && !isDestroyed) finish()
            }
        }

        glView = GLSurfaceView(this).apply {
            setEGLContextClientVersion(3)
            setEGLConfigChooser(8, 8, 8, 0, 16, 0)
            preserveEGLContextOnPause = true
            setRenderer(renderer)
            renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        }
        setContentView(glView)
        // 必须在 setContentView 安装 DecorView 之后再设置沉浸式，否则 Android 16 上
        // window.insetsController 会因 DecorView 为空而抛 NullPointerException。
        enterImmersive()
    }

    @Suppress("DEPRECATION")
    private fun displayRotation(): Int = windowManager.defaultDisplay.rotation

    override fun onResume() {
        super.onResume()
        enterImmersive()
        // 先启动传感器再恢复渲染，避免恢复后的头几帧读到空姿态。
        lastDisplayRotation = displayRotation()
        headTracker.start(lastDisplayRotation)
        registerDisplayListener()
        if (!headTracker.hasSensor && !noGyroToastShown) {
            noGyroToastShown = true
            Toast.makeText(this, R.string.no_gyro_toast, Toast.LENGTH_LONG).show()
        }
        glView.onResume()
    }

    override fun onPause() {
        cancelVolumeLongPress()
        unregisterDisplayListener()
        glView.onPause()
        headTracker.stop()
        super.onPause()
    }

    override fun onDestroy() {
        cancelVolumeLongPress()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enterImmersive()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        notifyDisplayRotationIfChanged()
    }

    private fun registerDisplayListener() {
        if (displayListenerRegistered) return
        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        dm.registerDisplayListener(displayListener, mainHandler)
        displayListenerRegistered = true
    }

    private fun unregisterDisplayListener() {
        if (!displayListenerRegistered) return
        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        dm.unregisterDisplayListener(displayListener)
        displayListenerRegistered = false
    }

    /**
     * sensorLandscape 下手机顶部朝左/朝右放入盒子时，屏幕旋转会在 90 与 270 之间切换。
     * 两种横屏的 Configuration.orientation 都是 LANDSCAPE，不一定触发配置变更，因此用
     * DisplayListener 监听显示旋转，并在真正变化时把新旋转交给姿态跟踪、自动对准 0 号墙。
     */
    private fun notifyDisplayRotationIfChanged() {
        val rotation = displayRotation()
        if (rotation == lastDisplayRotation) return
        lastDisplayRotation = rotation
        if (::headTracker.isInitialized) {
            headTracker.updateDisplayRotation(rotation)
        }
    }

    private fun enterImmersive() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            val controller = window.decorView.windowInsetsController ?: return
            controller.hide(WindowInsets.Type.systemBars())
            controller.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                )
        }
    }

    /**
     * 长按音量加或音量减 600ms 触发回正；短按也不改变系统音量（头显中避免误触）。
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN) {
            when (event.action) {
                KeyEvent.ACTION_DOWN -> {
                    if (event.repeatCount == 0 && !volumeRunnables.containsKey(code)) {
                        Log.d(TAG, "volume key down code=" + code)
                        val runnable = Runnable {
                            if (!volumeFired.contains(code)) {
                                volumeFired.add(code)
                                Log.d(TAG, "volume long-press recenter code=" + code)
                                if (!isFinishing && !isDestroyed) {
                                    renderer.requestRecenter()
                                }
                            }
                        }
                        volumeRunnables[code] = runnable
                        mainHandler.postDelayed(runnable, VOLUME_LONG_PRESS_MS)
                    }
                }

                KeyEvent.ACTION_UP -> {
                    volumeRunnables.remove(code)?.let { mainHandler.removeCallbacks(it) }
                    val fired = volumeFired.remove(code)
                    Log.d(TAG, "volume key up code=" + code + " fired=" + fired)
                }
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun cancelVolumeLongPress() {
        for (r in volumeRunnables.values) mainHandler.removeCallbacks(r)
        volumeRunnables.clear()
        volumeFired.clear()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        // 放大态：先回到墙面；墙面态：退出头显回到普通页面。
        if (renderer.handleBackPressed()) return
        super.onBackPressed()
    }

    companion object {
        private const val TAG = "HeadsetActivity"
        private const val VOLUME_LONG_PRESS_MS = 500L
    }
}
