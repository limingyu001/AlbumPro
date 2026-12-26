package com.storyforge.albumpro

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.storyforge.albumpro.data.PhotoItem
import com.storyforge.albumpro.data.PhotoRepository
import com.storyforge.albumpro.layout.RoomSpec
import com.storyforge.albumpro.render.EnvironmentCache
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var repo: PhotoRepository
    private lateinit var thumbLoader: ThumbnailLoader
    private lateinit var adapter: PhotoAdapter

    private lateinit var tvCount: TextView
    private lateinit var emptyState: View
    private lateinit var btnAdd: Button
    private lateinit var btnCalibrate: Button
    private lateinit var btnEnter: Button

    private var importing = false

    private val pickImages = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (!uris.isNullOrEmpty()) startImport(uris)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        repo = PhotoRepository.get(this)
        thumbLoader = ThumbnailLoader()
        adapter = PhotoAdapter(thumbLoader) { photo -> confirmDelete(photo) }

        tvCount = findViewById(R.id.tvCount)
        emptyState = findViewById(R.id.emptyState)
        btnAdd = findViewById(R.id.btnAdd)
        btnCalibrate = findViewById(R.id.btnCalibrate)
        btnEnter = findViewById(R.id.btnEnter)

        val recycler: RecyclerView = findViewById(R.id.recyclerPhotos)
        recycler.layoutManager = GridLayoutManager(this, 3)
        recycler.adapter = adapter
        recycler.setHasFixedSize(true)

        btnAdd.setOnClickListener {
            if (importing) return@setOnClickListener
            if (repo.photos().size >= RoomSpec.MAX_PHOTOS) {
                Toast.makeText(this, R.string.limit_reached, Toast.LENGTH_SHORT).show()
            } else {
                pickImages.launch(arrayOf("image/*"))
            }
        }
        btnCalibrate.setOnClickListener { if (!importing) showCalibrationDialog() }
        btnEnter.setOnClickListener {
            if (importing) return@setOnClickListener
            startActivity(Intent(this, HeadsetActivity::class.java))
        }

        prewarmEnvironment()
        refresh()
    }

    private fun refresh() {
        val photos = repo.photos()
        adapter.submit(photos)
        tvCount.text = getString(R.string.count_format, photos.size, RoomSpec.MAX_PHOTOS)
        emptyState.visibility = if (photos.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun startImport(uris: List<android.net.Uri>) {
        if (importing) return
        importing = true
        btnAdd.isEnabled = false
        btnCalibrate.isEnabled = false
        btnEnter.isEnabled = false
        btnAdd.text = getString(R.string.btn_importing)
        repo.importPhotos(uris) { result ->
            if (isFinishing || isDestroyed) return@importPhotos
            importing = false
            btnAdd.isEnabled = true
            btnCalibrate.isEnabled = true
            btnEnter.isEnabled = true
            btnAdd.text = getString(R.string.btn_add_photo)
            refresh()
            showImportSummary(result)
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

    private fun confirmDelete(photo: PhotoItem) {
        AlertDialog.Builder(this)
            .setTitle(R.string.delete_dialog_title)
            .setMessage(R.string.delete_dialog_message)
            .setPositiveButton(R.string.delete_confirm) { _, _ ->
                repo.deletePhoto(photo.id) { removed ->
                    if (isFinishing || isDestroyed) return@deletePhoto
                    refresh()
                    Toast.makeText(
                        this,
                        if (removed) R.string.delete_result_removed else R.string.delete_result_missing,
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showCalibrationDialog() {
        val view = layoutInflater.inflate(R.layout.dialog_calibration, null)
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

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.calib_title)
            .setView(view)
            .setPositiveButton(R.string.calib_save, null)
            .setNegativeButton(R.string.cancel, null)
            .setNeutralButton(R.string.calib_reset, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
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
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                applyData(CalibrationData.DEFAULTS)
                Toast.makeText(this, R.string.calib_reset_done, Toast.LENGTH_SHORT).show()
            }
        }
        dialog.show()
    }

    private fun prewarmEnvironment() {
        val appContext = applicationContext
        Thread({
            runCatching { EnvironmentCache.ensureCached(File(appContext.filesDir, "env")) }
        }, "EnvPrewarm").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
            start()
        }
    }
}
