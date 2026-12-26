package com.storyforge.albumpro.render

import android.opengl.GLES30
import com.storyforge.albumpro.data.PhotoItem
import com.storyforge.albumpro.gaze.ZoomPanel
import com.storyforge.albumpro.layout.PhotoRect
import com.storyforge.albumpro.layout.RoomSpec
import com.storyforge.albumpro.layout.WallLayout
import com.storyforge.albumpro.math.Vec3

/**
 * 照片层：墙面相片卡片（随增删重排）、注视高亮描边、放大高清卡片。
 * 与 [PhotoTextureCache] 配合，环境层不会被触碰。
 */
class PhotoLayer(private val photos: List<PhotoItem>, private val res: GlResources) {
    private var rects: List<PhotoRect> = emptyList()
    private var cardCenters: Array<Vec3> = emptyArray()
    private var cardDirections: Array<Vec3> = emptyArray()
    private var cache: PhotoTextureCache? = null
    private val model = FloatArray(16)
    private val highlightColor = floatArrayOf(1.0f, 0.76f, 0.25f, 0.95f)

    fun onSurfaceCreated() {
        rects = WallLayout.layout(photos.map { it.aspect })
        cardCenters = Array(rects.size) { i ->
            val r = rects[i]
            RoomSpec.wallPoint(r.wall, r.u, r.v, RoomSpec.CARD_OFFSET)
        }
        cardDirections = Array(rects.size) { i -> cardCenters[i].normalized() }
        val c = cache ?: PhotoTextureCache(photos).also { cache = it }
        c.onSurfaceCreated()
        // 初始加载顺序：先 0 号墙（初始视野），再相邻与背后的墙。
        for (wall in intArrayOf(0, 1, 3, 2)) {
            for (i in photos.indices) {
                if (i < rects.size && rects[i].wall == wall) c.requestWallIfNeeded(photos[i].id)
            }
        }
    }

    fun draw(viewProj: FloatArray, forward: Vec3, highlightIndex: Int?, zoomPanel: ZoomPanel?) {
        val c = cache ?: return
        c.drainAndUpload(4)

        // 视野附近缺纹理时补请求（例如 LRU 淘汰后再次转回来）。
        for (i in photos.indices) {
            if (i < cardDirections.size && (forward dot cardDirections[i]) > 0.15f) {
                c.requestWallIfNeeded(photos[i].id)
            }
        }

        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthFunc(GLES30.GL_LEQUAL)
        GLES30.glDepthMask(true)
        GLES30.glUseProgram(res.photoProgram)
        GLES30.glUniformMatrix4fv(res.photoViewProjLoc, 1, false, viewProj, 0)
        GLES30.glUniform1i(res.photoTexLoc, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)

        for (i in photos.indices) {
            if (i >= rects.size) break
            val r = rects[i]
            val wall = r.wall
            Mat4.modelFromBasis(
                cardCenters[i], RoomSpec.wallRights[wall], RoomSpec.wallUps[wall], RoomSpec.wallNormals[wall],
                r.width * 0.5f, r.height * 0.5f, model
            )
            GLES30.glUniformMatrix4fv(res.photoModelLoc, 1, false, model, 0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, c.wallTextureId(photos[i].id))
            GLES30.glUniform1f(res.photoHighlightLoc, if (highlightIndex == i && zoomPanel == null) 1f else 0f)
            res.quad.draw()
        }

        // 注视照片高亮描边（略大一圈的暖金色半透明边框）。
        if (zoomPanel == null && highlightIndex != null && highlightIndex in rects.indices) {
            val r = rects[highlightIndex]
            val wall = r.wall
            val origin = cardCenters[highlightIndex] + RoomSpec.wallNormals[wall] * 0.008f
            Mat4.modelFromBasis(
                origin, RoomSpec.wallRights[wall], RoomSpec.wallUps[wall], RoomSpec.wallNormals[wall],
                r.width * 0.5f * 1.08f, r.height * 0.5f * 1.08f, model
            )
            GLES30.glUseProgram(res.outlineProgram)
            GLES30.glUniformMatrix4fv(res.outlineViewProjLoc, 1, false, viewProj, 0)
            GLES30.glUniformMatrix4fv(res.outlineModelLoc, 1, false, model, 0)
            GLES30.glUniform4fv(res.outlineColorLoc, 1, highlightColor, 0)
            GLES30.glEnable(GLES30.GL_BLEND)
            GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
            GLES30.glDepthMask(false)
            res.quad.draw()
            GLES30.glDepthMask(true)
            GLES30.glDisable(GLES30.GL_BLEND)
        }

        // 放大照片：优先高清纹理，未就绪时先用墙面纹理/占位图顶着。
        if (zoomPanel != null) {
            val photo = photos.getOrNull(zoomPanel.photoIndex)
            if (photo != null) {
                c.requestDetail(photo)
                var texId = c.detailTextureId()
                if (texId == 0) texId = c.wallTextureIdOrNull(photo.id)
                if (texId == 0) texId = c.placeholderTextureId()
                val center = zoomPanel.origin + zoomPanel.normal * 0.002f
                Mat4.modelFromBasis(
                    center, zoomPanel.right, zoomPanel.up, zoomPanel.normal,
                    zoomPanel.photoWidth * 0.5f, zoomPanel.photoHeight * 0.5f, model
                )
                GLES30.glUseProgram(res.photoProgram)
                GLES30.glUniformMatrix4fv(res.photoViewProjLoc, 1, false, viewProj, 0)
                GLES30.glUniformMatrix4fv(res.photoModelLoc, 1, false, model, 0)
                GLES30.glUniform1f(res.photoHighlightLoc, 0f)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
                GLES30.glEnable(GLES30.GL_DEPTH_TEST)
                GLES30.glDepthMask(true)
                res.quad.draw()
            } else {
                c.requestDetail(null)
            }
        } else {
            c.requestDetail(null)
        }
    }

    fun releaseGl() {
        cache?.releaseGl()
    }
}
