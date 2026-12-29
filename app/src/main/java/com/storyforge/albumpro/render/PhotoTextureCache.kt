package com.storyforge.albumpro.render

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.opengl.GLES30
import com.storyforge.albumpro.data.ImageDecodeUtil
import com.storyforge.albumpro.data.PhotoItem
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors

/**
 * 照片纹理管理（只在 GL 线程调用公开方法）：
 * - 墙面纹理：自适应分辨率——照片 ≤12 张时长边 1024（单面墙卡片很大，避免放大发糊），
 *   其余长边 512；带 mipmap、各向异性过滤，LRU 预算 96MiB（48 张 × 512px 也不抖动淘汰）。
 * - 英雄高清纹理：只在展台打开时为当前英雄照片加载长边 2048，展台完全关闭立即释放。
 * - 解码在后台单线程执行，GL 线程每帧至多上传 4 张，上传后立即回收 Bitmap。
 */
class PhotoTextureCache(private val photos: List<PhotoItem>) {
    private data class Entry(val textureId: Int, val bytes: Long)
    private data class Completed(val key: String, val bitmap: Bitmap?, val detail: Boolean, val session: Int)

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "PhotoTexLoad").apply { isDaemon = true }
    }
    private val completed = ConcurrentLinkedQueue<Completed>()
    private val photoById: Map<String, PhotoItem> = photos.associateBy { it.id }
    // 单面照片墙下，照片越少每张卡片在视野中越大：少量照片用 1024px 墙面纹理保证清晰，多张用 512px 控制内存。
    private val wallMaxSide: Int = if (photos.size <= LARGE_WALL_THRESHOLD) WALL_MAX_SIDE_LARGE else WALL_MAX_SIDE_SMALL

    // accessOrder = true：get 会把条目移到末尾，最前面的是最久未用的。
    private val wallEntries = LinkedHashMap<String, Entry>(16, 0.75f, true)
    private var wallBytes = 0L
    private val pendingWall = HashSet<String>()
    private val failedWall = HashSet<String>()

    private var detailKey: String? = null
    private var detailEntry: Entry? = null
    private var pendingDetailKey: String? = null
    private var detailFailedKey: String? = null

    private var placeholderTex = 0
    private var glReady = false
    private var session = 0

    fun onSurfaceCreated() {
        // 新 GL 上下文：旧纹理 id 全部失效；作废旧的异步结果。
        session++
        if (glReady || placeholderTex != 0) {
            drainCompletedRecycleAll()
        }
        wallEntries.clear()
        wallBytes = 0L
        pendingWall.clear()
        failedWall.clear()
        detailKey = null
        detailEntry = null
        pendingDetailKey = null
        detailFailedKey = null
        placeholderTex = createPlaceholderTexture()
        glReady = true
    }

    private fun drainCompletedRecycleAll() {
        while (true) {
            val c = completed.poll() ?: break
            recycle(c.bitmap)
        }
    }

    private fun createPlaceholderTexture(): Int {
        val size = 256
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.rgb(202, 167, 126))
        val frame = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 10f
            color = Color.rgb(120, 84, 55)
        }
        canvas.drawRect(18f, 18f, size - 18f, size - 18f, frame)
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(255, 248, 236)
            textSize = 46f
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        canvas.drawText("照片", size / 2f, size / 2f + 16f, text)
        val tex = GlUtil.createTextureFromBitmap(bmp, mipmaps = true, anisotropy = false)
        bmp.recycle()
        return tex
    }

    fun requestWallIfNeeded(photoId: String) {
        if (!glReady) return
        val item = photoById[photoId] ?: return
        if (wallEntries.containsKey(photoId) || pendingWall.contains(photoId) || failedWall.contains(photoId)) return
        pendingWall.add(photoId)
        val sess = session
        executor.execute {
            val bmp = runCatching {
                ImageDecodeUtil.decodeScaled(File(item.originalPath), wallMaxSide)
            }.getOrNull()
            completed.add(Completed(photoId, bmp, false, sess))
        }
    }

    /** 传入 null 等同于 releaseDetail()。 */
    fun requestDetail(photo: PhotoItem?) {
        if (!glReady) return
        if (photo == null) {
            releaseDetail()
            return
        }
        if (detailKey == photo.id) return
        releaseDetail()
        detailKey = photo.id
        pendingDetailKey = photo.id
        val sess = session
        executor.execute {
            val bmp = runCatching {
                ImageDecodeUtil.decodeScaled(File(photo.originalPath), DETAIL_MAX_SIDE)
            }.getOrNull()
            completed.add(Completed(photo.id, bmp, true, sess))
        }
    }

    fun releaseDetail() {
        val e = detailEntry
        if (e != null) {
            GlUtil.deleteTexture(e.textureId)
            detailEntry = null
        }
        detailKey = null
        pendingDetailKey = null
        detailFailedKey = null
    }

    fun drainAndUpload(maxUploads: Int = 4) {
        if (!glReady) return
        var uploads = 0
        while (uploads < maxUploads) {
            val c = completed.poll() ?: break
            if (c.session != session) {
                recycle(c.bitmap)
                continue
            }
            val bmp = c.bitmap
            if (c.detail) {
                if (detailKey != c.key) {
                    recycle(bmp)
                    continue
                }
                pendingDetailKey = null
                if (bmp == null) {
                    detailFailedKey = c.key
                    continue
                }
                val texId = GlUtil.createTextureFromBitmap(bmp, mipmaps = true, anisotropy = true)
                val bytes = estimateBytes(bmp)
                recycle(bmp)
                detailEntry?.let { GlUtil.deleteTexture(it.textureId) }
                detailEntry = Entry(texId, bytes)
                uploads++
            } else {
                pendingWall.remove(c.key)
                if (photoById[c.key] == null) {
                    recycle(bmp)
                    continue
                }
                if (bmp == null) {
                    failedWall.add(c.key)
                    continue
                }
                if (wallEntries.containsKey(c.key)) {
                    recycle(bmp)
                    continue
                }
                val texId = GlUtil.createTextureFromBitmap(bmp, mipmaps = true, anisotropy = true)
                val bytes = estimateBytes(bmp)
                recycle(bmp)
                wallEntries[c.key] = Entry(texId, bytes)
                wallBytes += bytes
                uploads++
            }
        }
        trimWallBudget()
    }

    private fun trimWallBudget() {
        while (wallBytes > WALL_BUDGET_BYTES && wallEntries.size > 1) {
            val eldest = wallEntries.entries.iterator().next()
            wallBytes -= eldest.value.bytes
            GlUtil.deleteTexture(eldest.value.textureId)
            wallEntries.remove(eldest.key)
        }
    }

    /** 取墙面纹理；没有则返回占位纹理（0 仅在 GL 尚未初始化时可能返回）。 */
    fun wallTextureId(photoId: String): Int {
        val e = wallEntries[photoId]
        return e?.textureId ?: placeholderTex
    }

    fun wallTextureIdOrNull(photoId: String): Int = wallEntries[photoId]?.textureId ?: 0

    fun detailTextureId(): Int = detailEntry?.textureId ?: 0

    fun placeholderTextureId(): Int = placeholderTex

    fun releaseGl() {
        glReady = false
        session++
        for (e in wallEntries.values) GlUtil.deleteTexture(e.textureId)
        wallEntries.clear()
        wallBytes = 0L
        pendingWall.clear()
        failedWall.clear()
        detailEntry?.let { GlUtil.deleteTexture(it.textureId) }
        detailEntry = null
        detailKey = null
        pendingDetailKey = null
        detailFailedKey = null
        if (placeholderTex != 0) {
            GlUtil.deleteTexture(placeholderTex)
            placeholderTex = 0
        }
        drainCompletedRecycleAll()
    }

    private fun estimateBytes(bmp: Bitmap): Long {
        // RGBA8888 加约 1/3 的 mipmap 开销。
        return bmp.width.toLong() * bmp.height.toLong() * 4L * 4L / 3L
    }

    private fun recycle(bmp: Bitmap?) {
        if (bmp != null && !bmp.isRecycled) {
            runCatching { bmp.recycle() }
        }
    }

    companion object {
        const val LARGE_WALL_THRESHOLD = 12
        const val WALL_MAX_SIDE_LARGE = 1024
        const val WALL_MAX_SIDE_SMALL = 512
        const val DETAIL_MAX_SIDE = 2048
        /** 96MiB：12 张 ×1024px 约 67MB、48 张 ×512px 约 67MB，整面墙同时可见时不会 LRU 抖动。 */
        const val WALL_BUDGET_BYTES = 96L * 1024L * 1024L
    }
}
