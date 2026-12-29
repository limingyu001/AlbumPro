package com.storyforge.albumpro

import android.app.Dialog
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.Button
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.storyforge.albumpro.data.PhotoItem
import com.storyforge.albumpro.data.PhotoRepository
import com.storyforge.albumpro.layout.RoomSpec
import com.storyforge.albumpro.render.EnvironmentCache
import com.storyforge.albumpro.ui.PressScale
import com.storyforge.albumpro.ui.RoomPreviewView
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private enum class EnvState(val textRes: Int) {
        PREPARING(R.string.env_status_preparing),
        READY(R.string.env_status_ready),
        DEFERRED(R.string.env_status_deferred)
    }

    private lateinit var repo: PhotoRepository
    private lateinit var thumbLoader: ThumbnailLoader
    private lateinit var itemAnimator: PhotoItemAnimator
    private lateinit var adapter: PhotoAdapter

    private lateinit var tvCount: TextView
    private lateinit var emptyState: View
    private lateinit var btnAdd: Button
    private lateinit var btnCalibrate: Button
    private lateinit var btnEnter: Button
    private lateinit var btnEmptyAdd: Button
    private lateinit var heroCard: View
    private lateinit var roomPreview: RoomPreviewView
    private lateinit var tvEnvStatus: TextView
    private lateinit var tvDockStatus: TextView
    private lateinit var tvPreviewStats: TextView
    private lateinit var importingOverlay: View

    private val mainHandler = Handler(Looper.getMainLooper())
    private var importing = false
    private var envState = EnvState.PREPARING
    @Volatile
    private var destroyed = false

    private val pickImages = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (!uris.isNullOrEmpty()) startImport(uris)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupEdgeToEdge()
        setContentView(R.layout.activity_main)
        applyInsets()

        repo = PhotoRepository.get(this)
        thumbLoader = ThumbnailLoader()
        itemAnimator = PhotoItemAnimator().apply {
            addDuration = 210L
            removeDuration = 200L
            moveDuration = 220L
            changeDuration = 200L
        }
        adapter = PhotoAdapter(thumbLoader, itemAnimator) { photo -> confirmDelete(photo) }

        tvCount = findViewById(R.id.tvCount)
        emptyState = findViewById(R.id.emptyState)
        btnAdd = findViewById(R.id.btnAdd)
        btnCalibrate = findViewById(R.id.btnCalibrate)
        btnEnter = findViewById(R.id.btnEnter)
        btnEmptyAdd = findViewById(R.id.btnEmptyAdd)
        heroCard = findViewById(R.id.heroCard)
        roomPreview = findViewById(R.id.roomPreview)
        tvEnvStatus = findViewById(R.id.tvEnvStatus)
        tvDockStatus = findViewById(R.id.tvDockStatus)
        tvPreviewStats = findViewById(R.id.tvPreviewStats)
        importingOverlay = findViewById(R.id.importingOverlay)

        // clipToOutline 的 XML 属性仅 API 31+ 生效，这里补上代码设置，兼容 API 28–30。
        heroCard.clipToOutline = true
        // 小屏/矮屏自适应预览卡高度，给照片网格留出更多空间（常见 914dp 屏保持 155dp）。
        val screenHeightDp = resources.configuration.screenHeightDp
        val previewHeightDp = (screenHeightDp * 0.17f).coerceIn(120f, 156f).toInt()
        heroCard.layoutParams = heroCard.layoutParams.apply { height = dp(previewHeightDp) }

        val recycler: RecyclerView = findViewById(R.id.recyclerPhotos)
        recycler.layoutManager = GridLayoutManager(this, 3)
        recycler.setHasFixedSize(true)
        recycler.itemAnimator = itemAnimator
        recycler.adapter = adapter

        val onAddClick = View.OnClickListener { _ ->
            if (!importing) {
                if (repo.photos().size >= RoomSpec.MAX_PHOTOS) {
                    Toast.makeText(this, R.string.limit_reached, Toast.LENGTH_SHORT).show()
                } else {
                    pickImages.launch(arrayOf("image/*"))
                }
            }
        }
        btnAdd.setOnClickListener(onAddClick)
        btnEmptyAdd.setOnClickListener(onAddClick)
        btnCalibrate.setOnClickListener { if (!importing) showCalibrationDialog() }
        val onEnterClick = View.OnClickListener { _ ->
            if (!importing) enterHeadset()
        }
        btnEnter.setOnClickListener(onEnterClick)
        heroCard.setOnClickListener(onEnterClick)

        PressScale.attach(btnAdd)
        PressScale.attach(btnCalibrate)
        PressScale.attach(btnEnter)
        PressScale.attach(btnEmptyAdd)
        PressScale.attach(heroCard)

        prewarmEnvironment()
        refresh(animateEntrance = true)
    }

    override fun onDestroy() {
        destroyed = true
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // ------------------------------------------------------------ 沉浸式与 Insets

    private fun setupEdgeToEdge() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.setStatusBarContrastEnforced(false)
            window.setNavigationBarContrastEnforced(false)
        }
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.setAppearanceLightStatusBars(true)
        controller.setAppearanceLightNavigationBars(true)
    }

    private fun applyInsets() {
        val contentRoot: View = findViewById(R.id.contentRoot)
        ViewCompat.setOnApplyWindowInsetsListener(contentRoot) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(contentRoot)
    }

    // ------------------------------------------------------------ 列表刷新

    private fun refresh(animateEntrance: Boolean) {
        val photos = repo.photos()
        adapter.submit(photos, animateEntrance)
        tvCount.text = getString(R.string.count_format, photos.size, RoomSpec.MAX_PHOTOS)
        roomPreview.setPhotos(photos)
        tvPreviewStats.text = getString(R.string.preview_stats_format, photos.size)
        updateEmptyState(photos.isEmpty())
    }

    private fun updateEmptyState(empty: Boolean) {
        if (empty) {
            if (emptyState.visibility != View.VISIBLE) {
                emptyState.visibility = View.VISIBLE
                emptyState.alpha = 0f
                emptyState.animate()
                    .alpha(1f)
                    .setDuration(240L)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
            }
        } else {
            emptyState.animate().cancel()
            emptyState.alpha = 1f
            emptyState.visibility = View.GONE
        }
    }

    // ------------------------------------------------------------ 导入

    private fun startImport(uris: List<Uri>) {
        if (importing) return
        importing = true
        updateImportUi(true)
        repo.importPhotos(uris) { result ->
            if (isFinishing || isDestroyed) return@importPhotos
            importing = false
            updateImportUi(false)
            refresh(animateEntrance = result.added > 0)
            showImportSummary(result)
        }
    }

    private fun updateImportUi(on: Boolean) {
        btnAdd.isEnabled = !on
        btnCalibrate.isEnabled = !on
        btnEnter.isEnabled = !on
        btnEmptyAdd.isEnabled = !on
        btnAdd.text = getString(if (on) R.string.btn_importing else R.string.btn_add_photo)
        btnAdd.setTextColor(ContextCompat.getColor(this, if (on) R.color.btn_text_disabled else R.color.white))
        btnEmptyAdd.setTextColor(ContextCompat.getColor(this, if (on) R.color.btn_text_disabled else R.color.white))
        btnCalibrate.animate().cancel()
        btnCalibrate.scaleX = 1f
        btnCalibrate.scaleY = 1f
        btnCalibrate.animate().alpha(if (on) 0.5f else 1f).setDuration(180L).start()

        val overlay = importingOverlay
        overlay.animate().cancel()
        if (on) {
            overlay.visibility = View.VISIBLE
            overlay.alpha = 0f
            overlay.animate().alpha(1f).setDuration(180L).start()
        } else {
            overlay.animate().alpha(0f).setDuration(160L).withEndAction {
                if (!importing) overlay.visibility = View.GONE
            }.start()
        }
    }

    private fun showImportSummary(result: PhotoRepository.ImportResult) {
        val msg: String = when {
            result.added == 0 && result.skippedLimit > 0 && result.failed == 0 -> getString(R.string.limit_reached)
            result.added == 0 && result.failed > 0 -> getString(R.string.import_result_none)
            else -> buildString {
                if (result.added > 0) append(getString(R.string.import_result_added, result.added))
                if (result.skippedLimit > 0) append(getString(R.string.import_result_skipped_limit, result.skippedLimit))
                if (result.failed > 0) append(getString(R.string.import_result_failed, result.failed))
            }.ifEmpty { getString(R.string.import_result_none) }
        }
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    // ------------------------------------------------------------ 删除确认弹窗

    private fun confirmDelete(photo: PhotoItem) {
        if (isFinishing || isDestroyed) return
        val dialog = Dialog(this)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        val view = layoutInflater.inflate(R.layout.dialog_delete, null)
        dialog.setContentView(view)
        dialog.setCanceledOnTouchOutside(true)

        val btnCancel: Button = view.findViewById(R.id.btnDeleteCancel)
        val btnConfirm: Button = view.findViewById(R.id.btnDeleteConfirm)
        PressScale.attach(btnCancel)
        PressScale.attach(btnConfirm)
        btnCancel.setOnClickListener { dialog.dismiss() }
        btnConfirm.setOnClickListener {
            dialog.dismiss()
            repo.deletePhoto(photo.id) { removed ->
                if (isFinishing || isDestroyed) return@deletePhoto
                refresh(animateEntrance = false)
                Toast.makeText(
                    this,
                    if (removed) R.string.delete_result_removed else R.string.delete_result_missing,
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        dialog.window?.let { w ->
            w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            w.setGravity(Gravity.CENTER)
            w.setWindowAnimations(R.style.AlbumProDialogAnim)
            val attrs = w.attributes
            attrs.dimAmount = 0.42f
            attrs.width = (resources.displayMetrics.widthPixels - dp(48)).coerceAtLeast(dp(240))
            attrs.height = ViewGroup.LayoutParams.WRAP_CONTENT
            w.attributes = attrs
        }
        dialog.setOnShowListener {
            dialog.window?.setLayout(
                (resources.displayMetrics.widthPixels - dp(48)).coerceAtLeast(dp(240)),
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        dialog.show()
    }

    // ------------------------------------------------------------ 校准底部抽屉

    private fun showCalibrationDialog() {
        if (isFinishing || isDestroyed) return
        val dialog = Dialog(this)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        val view = layoutInflater.inflate(R.layout.dialog_calibration, null)
        dialog.setContentView(view)
        dialog.setCanceledOnTouchOutside(true)

        val seekIpd: SeekBar = view.findViewById(R.id.seekIpd)
        val seekH: SeekBar = view.findViewById(R.id.seekHOffset)
        val seekV: SeekBar = view.findViewById(R.id.seekVOffset)
        val seekFov: SeekBar = view.findViewById(R.id.seekFov)
        val seekDistortion: SeekBar = view.findViewById(R.id.seekDistortion)
        val tvIpd: TextView = view.findViewById(R.id.tvIpdValue)
        val tvH: TextView = view.findViewById(R.id.tvHOffsetValue)
        val tvV: TextView = view.findViewById(R.id.tvVOffsetValue)
        val tvFov: TextView = view.findViewById(R.id.tvFovValue)
        val tvDistortion: TextView = view.findViewById(R.id.tvDistortionValue)

        fun ipdFromProgress(p: Int): Float = CalibrationData.MIN_IPD_MM + p * 0.5f
        fun offsetFromProgress(p: Int): Int = p - 12
        fun fovFromProgress(p: Int): Int = CalibrationData.MIN_FOV_Y_DEG.toInt() + p
        fun updateLabels() {
            tvIpd.text = String.format(Locale.US, "%.1f mm", ipdFromProgress(seekIpd.progress))
            tvH.text = String.format(Locale.US, "%+d%%", offsetFromProgress(seekH.progress))
            tvV.text = String.format(Locale.US, "%+d%%", offsetFromProgress(seekV.progress))
            tvFov.text = String.format(Locale.US, "%d°", fovFromProgress(seekFov.progress))
            tvDistortion.text = String.format(Locale.US, "%d%%", seekDistortion.progress)
        }

        fun applyData(d: CalibrationData) {
            val c = d.sanitized()
            seekIpd.progress = ((c.ipdMm - CalibrationData.MIN_IPD_MM) / 0.5f).roundToInt().coerceIn(0, 50)
            seekH.progress = (c.horizontalShiftPercent.roundToInt() - CalibrationData.MIN_OFFSET_PERCENT.toInt()).coerceIn(0, 24)
            seekV.progress = (c.verticalShiftPercent.roundToInt() - CalibrationData.MIN_OFFSET_PERCENT.toInt()).coerceIn(0, 24)
            seekFov.progress = (c.fovYDeg.roundToInt() - CalibrationData.MIN_FOV_Y_DEG.toInt()).coerceIn(0, 40)
            seekDistortion.progress = c.distortionPercent.roundToInt().coerceIn(0, 150)
            updateLabels()
        }

        val listener = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) = updateLabels()
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        }
        seekIpd.setOnSeekBarChangeListener(listener)
        seekH.setOnSeekBarChangeListener(listener)
        seekV.setOnSeekBarChangeListener(listener)
        seekFov.setOnSeekBarChangeListener(listener)
        seekDistortion.setOnSeekBarChangeListener(listener)

        applyData(CalibrationStore.load(this))

        val btnReset: Button = view.findViewById(R.id.btnCalibReset)
        val btnSave: Button = view.findViewById(R.id.btnCalibSave)
        PressScale.attach(btnReset)
        PressScale.attach(btnSave)

        btnSave.setOnClickListener {
            val data = CalibrationData(
                ipdMm = ipdFromProgress(seekIpd.progress),
                horizontalShiftPercent = offsetFromProgress(seekH.progress).toFloat(),
                verticalShiftPercent = offsetFromProgress(seekV.progress).toFloat(),
                fovYDeg = fovFromProgress(seekFov.progress).toFloat(),
                distortionPercent = seekDistortion.progress.toFloat()
            )
            CalibrationStore.save(this, data)
            Toast.makeText(this, R.string.calib_saved, Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        }
        btnReset.setOnClickListener {
            applyData(CalibrationData.DEFAULTS)
            Toast.makeText(this, R.string.calib_reset_done, Toast.LENGTH_SHORT).show()
        }

        val sheetHeight = (resources.displayMetrics.heightPixels * 0.9f).toInt()
        val window = dialog.window
        if (window != null) {
            WindowCompat.setDecorFitsSystemWindows(window, false)
            window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            window.setGravity(Gravity.BOTTOM)
            window.setWindowAnimations(R.style.AlbumProSheetAnim)
            val attrs = window.attributes
            attrs.dimAmount = 0.45f
            attrs.width = ViewGroup.LayoutParams.MATCH_PARENT
            attrs.height = sheetHeight
            window.attributes = attrs
        }

        // 底部操作栏叠加导航栏 inset，让抽屉延伸到屏幕底部
        val actionBar: View = view.findViewById(R.id.calibActionBar)
        val basePadBottom = actionBar.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(actionBar) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, basePadBottom + bars.bottom)
            insets
        }
        dialog.setOnShowListener {
            window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, sheetHeight)
            ViewCompat.requestApplyInsets(actionBar)
        }
        dialog.show()
    }

    // ------------------------------------------------------------ 进入头显

    @Suppress("DEPRECATION")
    private fun enterHeadset() {
        startActivity(Intent(this, HeadsetActivity::class.java))
        overridePendingTransition(R.anim.fade_in, R.anim.fade_out)
    }

    // ------------------------------------------------------------ 场景预热

    private fun prewarmEnvironment() {
        val appContext = applicationContext
        Thread({
            val ok = runCatching { EnvironmentCache.ensureCached(File(appContext.filesDir, "env")) }.isSuccess
            mainHandler.post {
                if (destroyed || isFinishing || isDestroyed) return@post
                applyEnvStatus(if (ok) EnvState.READY else EnvState.DEFERRED)
            }
        }, "EnvPrewarm").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
            start()
        }
    }

    private fun applyEnvStatus(state: EnvState) {
        if (state == envState) return
        envState = state
        val text = getString(state.textRes)
        crossFadeText(tvEnvStatus, text)
        crossFadeText(tvDockStatus, text)
    }

    private fun crossFadeText(view: TextView, text: String) {
        view.animate().cancel()
        view.animate().alpha(0f).setDuration(140L).withEndAction {
            view.text = text
            view.animate().alpha(1f).setDuration(220L).start()
        }.start()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()
}
