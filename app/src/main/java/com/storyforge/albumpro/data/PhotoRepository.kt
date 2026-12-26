package com.storyforge.albumpro.data

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import com.storyforge.albumpro.layout.RoomSpec
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.Executors

data class PhotoItem(
    val id: String,
    val originalPath: String,
    val thumbPath: String,
    val width: Int,
    val height: Int,
    val addedAt: Long
) {
    val aspect: Float
        get() = if (width > 0 && height > 0) width.toFloat() / height.toFloat() else 1f
}

/**
 * 照片仅存在应用私有目录：photos/<id>.orig 为原图副本，<id>.thumb.jpg 为列表缩略图，
 * index.json 为顺序索引。所有写操作串行在单线程 executor 上，结果回调到主线程。
 */
class PhotoRepository private constructor(context: Context) {
    data class ImportResult(
        val photos: List<PhotoItem>,
        val added: Int,
        val skippedLimit: Int,
        val failed: Int
    )

    private val appContext = context.applicationContext
    private val photosDir = File(appContext.filesDir, "photos").apply { mkdirs() }
    private val indexFile = File(photosDir, "index.json")
    private val lock = Any()
    private val items = ArrayList<PhotoItem>()
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "PhotoRepo-IO").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    init {
        val loaded = loadIndex()
        synchronized(lock) { items.addAll(loaded) }
    }

    fun photos(): List<PhotoItem> = synchronized(lock) { items.toList() }

    fun importPhotos(uris: List<Uri>, callback: (ImportResult) -> Unit) {
        ioExecutor.execute {
            var addedCount = 0
            var skippedLimit = 0
            var failedCount = 0
            for ((index, uri) in uris.withIndex()) {
                if (currentSize() >= RoomSpec.MAX_PHOTOS) {
                    skippedLimit = uris.size - index
                    break
                }
                val item = try {
                    importOne(uri)
                } catch (e: Exception) {
                    null
                } catch (e: OutOfMemoryError) {
                    null
                }
                if (item != null) {
                    synchronized(lock) { items.add(item) }
                    addedCount++
                } else {
                    failedCount++
                }
            }
            if (addedCount > 0) saveIndex()
            val snapshot = photos()
            mainHandler.post { callback(ImportResult(snapshot, addedCount, skippedLimit, failedCount)) }
        }
    }

    fun deletePhoto(id: String, callback: (Boolean) -> Unit) {
        ioExecutor.execute {
            var removed: PhotoItem? = null
            synchronized(lock) {
                val idx = items.indexOfFirst { it.id == id }
                if (idx >= 0) removed = items.removeAt(idx)
            }
            val item = removed
            if (item != null) {
                runCatching { File(item.originalPath).delete() }
                runCatching { File(item.thumbPath).delete() }
                saveIndex()
            }
            mainHandler.post { callback(item != null) }
        }
    }

    private fun currentSize(): Int = synchronized(lock) { items.size }

    private fun importOne(uri: Uri): PhotoItem? {
        val id = UUID.randomUUID().toString()
        val origFile = File(photosDir, "$id.orig")
        val thumbFile = File(photosDir, "$id.thumb.jpg")
        var thumb: Bitmap? = null
        try {
            val input = appContext.contentResolver.openInputStream(uri) ?: return null
            input.use { ins ->
                FileOutputStream(origFile).use { outs -> ins.copyTo(outs, 64 * 1024) }
            }
            if (origFile.length() <= 0L) return null
            thumb = ImageDecodeUtil.decodeScaled(origFile, THUMB_MAX_SIDE) ?: return null
            FileOutputStream(thumbFile).use { outs ->
                if (!thumb.compress(Bitmap.CompressFormat.JPEG, 86, outs)) return null
            }
            return PhotoItem(
                id = id,
                originalPath = origFile.absolutePath,
                thumbPath = thumbFile.absolutePath,
                width = thumb.width,
                height = thumb.height,
                addedAt = System.currentTimeMillis()
            )
        } catch (e: Exception) {
            origFile.delete()
            thumbFile.delete()
            throw e
        } finally {
            thumb?.recycle()
        }
    }

    private fun loadIndex(): List<PhotoItem> {
        if (!indexFile.exists()) return emptyList()
        return try {
            val arr = JSONArray(indexFile.readText(Charsets.UTF_8))
            val out = ArrayList<PhotoItem>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id")
                val orig = o.optString("originalPath")
                val thumb = o.optString("thumbPath")
                if (id.isEmpty() || orig.isEmpty() || thumb.isEmpty()) continue
                if (!File(orig).exists() || !File(thumb).exists()) continue
                out.add(
                    PhotoItem(
                        id = id,
                        originalPath = orig,
                        thumbPath = thumb,
                        width = o.optInt("width", 1).coerceAtLeast(1),
                        height = o.optInt("height", 1).coerceAtLeast(1),
                        addedAt = o.optLong("addedAt", 0L)
                    )
                )
            }
            out
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun saveIndex() {
        val snapshot = synchronized(lock) { items.toList() }
        val arr = JSONArray()
        for (p in snapshot) {
            arr.put(JSONObject().apply {
                put("id", p.id)
                put("originalPath", p.originalPath)
                put("thumbPath", p.thumbPath)
                put("width", p.width)
                put("height", p.height)
                put("addedAt", p.addedAt)
            })
        }
        val tmp = File(photosDir, "index.json.tmp")
        runCatching {
            tmp.writeText(arr.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(indexFile)) {
                indexFile.writeText(arr.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        }.onFailure { tmp.delete() }
    }

    companion object {
        const val THUMB_MAX_SIDE = 360

        @Volatile
        private var instance: PhotoRepository? = null

        fun get(context: Context): PhotoRepository {
            return instance ?: synchronized(this) {
                instance ?: PhotoRepository(context.applicationContext).also { instance = it }
            }
        }
    }
}
