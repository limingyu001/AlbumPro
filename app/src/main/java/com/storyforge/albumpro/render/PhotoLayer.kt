package com.storyforge.albumpro.render

import android.opengl.GLES30
import com.storyforge.albumpro.data.PhotoItem
import com.storyforge.albumpro.gaze.ZoomPanel
import com.storyforge.albumpro.layout.FocusLayout
import com.storyforge.albumpro.layout.OrbitTile
import com.storyforge.albumpro.layout.PhotoRect
import com.storyforge.albumpro.layout.RoomSpec
import com.storyforge.albumpro.layout.WallLayout
import com.storyforge.albumpro.math.Vec3
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 照片层：
 * - 墙面状态（[drawWall]）：全部照片按 [WallLayout.layoutSingleWall] 排布在正面 0 号墙上，
 *   圆角相纸卡 + 悬停暖金边 / 柔光 / 抬起 / 扫光；
 * - 全息展台（[drawMorph]）：同一批照片网格在“墙面矩形位置”与“展台目标位置”之间做几何形变动画——
 *   被选中的英雄照片飞向视野中央放大（相纸框平滑变薄为放大面板样式、双纹理交叉淡入），
 *   其余照片错峰飞向环绕轨道并缩小；进度回退时沿原路径飞回墙面，不打散、不硬切；
 * - [drawFocusBackdrop]：展台形变过程中的全屏径向聚焦压暗幕布（在照片之前绘制，只压暗房间）。
 */
class PhotoLayer(private val photos: List<PhotoItem>, private val res: GlResources) {
    private val aspects: List<Float> = photos.map { it.aspect }
    private var rects: List<PhotoRect> = emptyList()
    private var cardCenters: Array<Vec3> = emptyArray()
    private var cardDirections: Array<Vec3> = emptyArray()
    private var hoverAnims: FloatArray = FloatArray(0)
    private var cache: PhotoTextureCache? = null
    private val model = FloatArray(16)

    private var detailPhotoIndex = -1
    private var detailBlend = 0f
    private var orbitPhotoIndex = -1
    private var orbitTiles: List<OrbitTile> = emptyList()

    fun onSurfaceCreated() {
        rects = WallLayout.layoutSingleWall(aspects)
        hoverAnims = FloatArray(rects.size)
        cardCenters = Array(rects.size) { i ->
            val r = rects[i]
            RoomSpec.wallPoint(r.wall, r.u, r.v, RoomSpec.CARD_OFFSET)
        }
        cardDirections = Array(rects.size) { i -> cardCenters[i].normalized() }
        val c = cache ?: PhotoTextureCache(photos).also { cache = it }
        c.onSurfaceCreated()
        detailPhotoIndex = -1
        detailBlend = 0f
        orbitPhotoIndex = -1
        orbitTiles = emptyList()
        // 单面照片墙：进入时一次请求所有照片的墙面纹理（由缓存按帧限流上传）。
        for (i in photos.indices) {
            if (i < rects.size) c.requestWallIfNeeded(photos[i].id)
        }
    }

    /** 墙面状态：先画悬停照片背后的柔光，再画所有相纸卡（圆角、轻微抬起、提亮）。 */
    fun drawWall(
        viewProj: FloatArray,
        forward: Vec3,
        highlightIndex: Int?,
        time: Float,
        dt: Float,
        opacity: Float = 1f
    ) {
        val c = cache ?: return
        c.drainAndUpload(4)
        val wallOpacity = opacity.coerceIn(0f, 1f)
        if (wallOpacity <= 0.01f) return

        for (i in photos.indices) {
            if (i < cardDirections.size && (forward dot cardDirections[i]) > 0.15f) {
                c.requestWallIfNeeded(photos[i].id)
            }
        }

        // 平滑悬停量，保证视线扫过时卡片有柔和的抬起/回落。
        for (i in rects.indices) {
            val target = if (highlightIndex == i) 1f else 0f
            hoverAnims[i] = Fx.approach(hoverAnims[i], target, 11f, dt)
        }

        // 悬停卡片背后的暖金柔光（加法混合，不写深度）。
        if (highlightIndex != null && highlightIndex in rects.indices) {
            val hover = hoverAnims[highlightIndex]
            if (hover > 0.01f) {
                val r = rects[highlightIndex]
                val wall = r.wall
                val center = cardCenters[highlightIndex] + RoomSpec.wallNormals[wall] * 0.004f
                Mat4.modelFromBasis(
                    center, RoomSpec.wallRights[wall], RoomSpec.wallUps[wall], RoomSpec.wallNormals[wall],
                    r.width * 0.5f * 1.55f, r.height * 0.5f * 1.55f, model
                )
                GLES30.glDisable(GLES30.GL_DEPTH_TEST)
                GLES30.glDepthMask(false)
                GLES30.glEnable(GLES30.GL_BLEND)
                GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE)
                GLES30.glUseProgram(res.auraProgram)
                GLES30.glUniformMatrix4fv(res.auraViewProjLoc, 1, false, viewProj, 0)
                GLES30.glUniformMatrix4fv(res.auraModelLoc, 1, false, model, 0)
                GLES30.glUniform1f(res.auraFalloffLoc, 1.7f)
                GLES30.glUniform4f(res.auraColorLoc, 1.0f, 0.70f, 0.30f, 0.62f * hover)
                res.quad.draw()
                GLES30.glDisable(GLES30.GL_BLEND)
                GLES30.glDepthMask(true)
                GLES30.glEnable(GLES30.GL_DEPTH_TEST)
            }
        }

        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthFunc(GLES30.GL_LEQUAL)
        GLES30.glDepthMask(true)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glUseProgram(res.photoProgram)
        GLES30.glUniformMatrix4fv(res.photoViewProjLoc, 1, false, viewProj, 0)
        GLES30.glUniform1i(res.photoTexLoc, 0)
        GLES30.glUniform1i(res.photoTexAltLoc, 1)
        GLES30.glUniform1f(res.photoTexMixLoc, 0f)
        GLES30.glUniform1f(res.photoTimeLoc, time)
        GLES30.glUniform1f(res.photoModeLoc, 0f)
        GLES30.glUniform1f(res.photoOpacityLoc, wallOpacity)

        for (i in photos.indices) {
            if (i >= rects.size) break
            val r = rects[i]
            val wall = r.wall
            val hover = hoverAnims[i]
            val lift = 0.032f * hover
            val scale = 1f + 0.065f * hover
            val normal = RoomSpec.wallNormals[wall]
            Mat4.modelFromBasis(
                cardCenters[i], RoomSpec.wallRights[wall], RoomSpec.wallUps[wall], normal,
                r.width * 0.5f * scale, r.height * 0.5f * scale, model
            )
            // 直接平移模型矩阵的原点列，避免每张卡片每帧分配 Vec3。
            if (lift != 0f) {
                model[12] += normal.x * lift
                model[13] += normal.y * lift
                model[14] += normal.z * lift
            }
            val texId = c.wallTextureId(photos[i].id)
            GLES30.glUniformMatrix4fv(res.photoModelLoc, 1, false, model, 0)
            GLES30.glUniform1f(res.photoHighlightLoc, hover)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            res.quad.draw()
        }

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glDisable(GLES30.GL_BLEND)
    }

    /**
     * 展台形变时的全屏径向压暗幕布。注意：它绘制在照片之前（只压暗环境与串灯），
     * 不会压暗正在飞行/已经就位的照片；透明度随形变进度平滑升降。
     */
    fun drawFocusBackdrop(alpha: Float) {
        if (alpha <= 0.001f) return
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glDepthMask(false)
        GLES30.glUseProgram(res.dimProgram)
        GLES30.glUniform1f(res.dimAlphaLoc, alpha.coerceIn(0f, 1f))
        res.quad.draw()
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDepthMask(true)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
    }

    /**
     * 全息展台形变绘制：同一组相纸卡在“墙面网格”与“展台目标”之间连续插值。
     *
     * @param linear 0..1 整段形变线性进度（0 = 完全在墙面，1 = 完整全息展台）。
     *               每张照片按 [FocusLayout.morphProgress] 错峰缓动（英雄照片延迟 0），
     *               位置做直线插值并叠加朝向观察者的小弧线；姿态基向量做正交化插值；
     *               英雄照片的相纸框（uMode 0→1）随进度平滑变薄，高清纹理交叉淡入。
     * @param requestDetail 是否请求当前英雄照片的 2048 高清纹理（退场阶段传 false）
     * @param dt 动画状态推进量（仅左眼传真实 dt，右眼传 0 保证双眼一致）
     */
    fun drawMorph(
        viewProj: FloatArray,
        panel: ZoomPanel,
        linear: Float,
        time: Float,
        requestDetail: Boolean,
        dt: Float
    ) {
        val c = cache ?: return
        c.drainAndUpload(4)
        val heroPhoto = photos.getOrNull(panel.photoIndex) ?: return
        if (requestDetail) c.requestDetail(heroPhoto)
        for (i in photos.indices) c.requestWallIfNeeded(photos[i].id)

        if (orbitPhotoIndex != panel.photoIndex) {
            orbitPhotoIndex = panel.photoIndex
            orbitTiles = FocusLayout.orbitTiles(aspects, panel.photoIndex)
        }

        val lin = if (linear.isFinite()) linear.coerceIn(0f, 1f) else 0f

        // 英雄照片高清纹理与 512 墙面纹理交叉淡入（状态只在左眼推进）。
        if (detailPhotoIndex != panel.photoIndex) {
            detailPhotoIndex = panel.photoIndex
            detailBlend = 0f
        }
        val detail = c.detailTextureId()
        val heroWallTex = c.wallTextureIdOrNull(heroPhoto.id)
        val placeholder = c.placeholderTextureId()
        val heroTexA: Int
        val heroTexB: Int
        val heroMix: Float
        if (detail != 0) {
            detailBlend = Fx.approach(detailBlend, 1f, 9f, dt)
            heroTexA = detail
            heroTexB = if (heroWallTex != 0) heroWallTex else placeholder
            heroMix = 1f - detailBlend
        } else {
            detailBlend = 0f
            heroTexA = if (heroWallTex != 0) heroWallTex else placeholder
            heroTexB = heroTexA
            heroMix = 0f
        }

        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthFunc(GLES30.GL_LEQUAL)
        GLES30.glDepthMask(true)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glUseProgram(res.photoProgram)
        GLES30.glUniformMatrix4fv(res.photoViewProjLoc, 1, false, viewProj, 0)
        GLES30.glUniform1i(res.photoTexLoc, 0)
        GLES30.glUniform1i(res.photoTexAltLoc, 1)
        GLES30.glUniform1f(res.photoTexMixLoc, 0f)
        GLES30.glUniform1f(res.photoHighlightLoc, 0f)
        GLES30.glUniform1f(res.photoTimeLoc, time)
        GLES30.glUniform1f(res.photoModeLoc, 0f)
        GLES30.glUniform1f(res.photoOpacityLoc, 1f)

        // ---- 其余照片：由外圈到内圈，从各自墙面位置飞向/飞离环绕轨道 ----
        for (ring in 2 downTo 0) {
            for (tile in orbitTiles) {
                if (tile.ring != ring) continue
                val idx = tile.photoIndex
                if (idx !in photos.indices) continue
                val rect = rects.getOrNull(idx) ?: continue
                // 延迟期间 local = 0：仍按墙面原位绘制（t = 0），等轮到它再起飞，避免开场闪烁/缺卡。
                val local = FocusLayout.morphProgress(lin, FocusLayout.orbitDelay(tile.ring, idx))
                val t = Fx.easeInOutCubic(local)

                // 目标中心（展台平面内：origin + right*u + up*v - normal*depth）
                val tcx = panel.origin.x + panel.right.x * tile.u + panel.up.x * tile.v - panel.normal.x * tile.depth
                val tcy = panel.origin.y + panel.right.y * tile.u + panel.up.y * tile.v - panel.normal.y * tile.depth
                val tcz = panel.origin.z + panel.right.z * tile.u + panel.up.z * tile.v - panel.normal.z * tile.depth

                // 飞行弧线：朝观察者方向轻微鼓起 + 到位后极缓慢的悬浮呼吸（6mm）。
                val arc = 0.035f * (0.7f + 0.3f * ((idx % 5) / 4f)) * sin(PI.toFloat() * t)
                val bob = Fx.smoothstep(0.90f, 1f, t) * 0.006f * sin(time * 0.8f + idx * 1.3f)
                val ex = panel.normal.x * arc + panel.up.x * bob
                val ey = panel.normal.y * arc + panel.up.y * bob
                val ez = panel.normal.z * arc + panel.up.z * bob

                writeInterpolatedModel(
                    rect, cardCenters[idx],
                    tcx, tcy, tcz,
                    panel.right.x, panel.right.y, panel.right.z,
                    panel.up.x, panel.up.y, panel.up.z,
                    tile.width * 0.5f, tile.height * 0.5f,
                    t, ex, ey, ez, 1f
                )
                val texId = c.wallTextureId(photos[idx].id)
                GLES30.glUniformMatrix4fv(res.photoModelLoc, 1, false, model, 0)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                res.quad.draw()
            }
        }

        // ---- 英雄照片：从墙面位置飞向视野中央放大 ----
        val heroRect = rects.getOrNull(panel.photoIndex)
        if (heroRect != null) {
            // 首帧 localHero = 0 时仍按墙面原位绘制（保留悬停抬起残余），随后立即起飞，保证无闪断。
            val localHero = FocusLayout.morphProgress(lin, FocusLayout.MORPH_HERO_DELAY)
            val tHero = Fx.easeInOutCubic(localHero)
            run {
                val arc = 0.035f * sin(PI.toFloat() * tHero)
                // 出发瞬间保留墙面悬停抬起的 3.2cm / +6.5% 状态并随飞行衰减，避免起始帧跳变。
                val residual = 1f - tHero
                val wall = heroRect.wall
                val wn = RoomSpec.wallNormals[wall]
                val lift = 0.032f * residual
                val ex = panel.normal.x * arc + wn.x * lift
                val ey = panel.normal.y * arc + wn.y * lift
                val ez = panel.normal.z * arc + wn.z * lift
                val scaleMul = 1f + 0.065f * residual
                writeInterpolatedModel(
                    heroRect, cardCenters[panel.photoIndex],
                    panel.origin.x + panel.normal.x * 0.002f,
                    panel.origin.y + panel.normal.y * 0.002f,
                    panel.origin.z + panel.normal.z * 0.002f,
                    panel.right.x, panel.right.y, panel.right.z,
                    panel.up.x, panel.up.y, panel.up.z,
                    panel.photoWidth * 0.5f, panel.photoHeight * 0.5f,
                    tHero, ex, ey, ez, scaleMul
                )
                // 相纸卡相框（0）→ 放大面板细框（1）随进度平滑变化
                GLES30.glUniform1f(res.photoModeLoc, tHero)
                GLES30.glUniform1f(res.photoTexMixLoc, heroMix)
                GLES30.glUniformMatrix4fv(res.photoModelLoc, 1, false, model, 0)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, heroTexA)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, heroTexB)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                res.quad.draw()
            }
        }

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glDisable(GLES30.GL_BLEND)
    }

    /**
     * 把第 idx 张照片（墙面矩形 [rect]）从墙面位置平滑插值到目标（中心 + 展台基向量 + 半宽高）并写入 [model]。
     * 姿态：右/上基向量线性插值后做 Gram-Schmidt 正交化，保证任意进度都是正交旋转、不产生剪切变形。
     * 全程标量计算，不分配额外对象。
     */
    private fun writeInterpolatedModel(
        rect: PhotoRect,
        wallCenter: Vec3,
        tcx: Float, tcy: Float, tcz: Float,
        trx: Float, tryy: Float, trz: Float,
        tux: Float, tuy: Float, tuz: Float,
        targetHalfW: Float, targetHalfH: Float,
        t: Float,
        extraX: Float, extraY: Float, extraZ: Float,
        scaleMul: Float
    ) {
        val wall = rect.wall
        val wr = RoomSpec.wallRights[wall]
        val wu = RoomSpec.wallUps[wall]
        val wHalfW = rect.width * 0.5f
        val wHalfH = rect.height * 0.5f

        // 中心插值 + 附加偏移（弧线/残余抬起/悬浮）
        val cx = wallCenter.x + (tcx - wallCenter.x) * t + extraX
        val cy = wallCenter.y + (tcy - wallCenter.y) * t + extraY
        val cz = wallCenter.z + (tcz - wallCenter.z) * t + extraZ

        // 右向量：插值 + 归一化
        var rx = wr.x + (trx - wr.x) * t
        var ry = wr.y + (tryy - wr.y) * t
        var rz = wr.z + (trz - wr.z) * t
        var rl = sqrt(rx * rx + ry * ry + rz * rz)
        if (rl < 1e-6f) { rx = 1f; ry = 0f; rz = 0f; rl = 1f }
        rx /= rl; ry /= rl; rz /= rl

        // 上向量：插值后与右向量正交化
        var ux = wu.x + (tux - wu.x) * t
        var uy = wu.y + (tuy - wu.y) * t
        var uz = wu.z + (tuz - wu.z) * t
        val dotRU = rx * ux + ry * uy + rz * uz
        ux -= rx * dotRU; uy -= ry * dotRU; uz -= rz * dotRU
        var ul = sqrt(ux * ux + uy * uy + uz * uz)
        if (ul < 1e-6f) { ux = 0f; uy = 1f; uz = 0f; ul = 1f }
        ux /= ul; uy /= ul; uz /= ul

        // 法线 = right × up（右手系，对应 r × u = n）
        val nx = ry * uz - rz * uy
        val ny = rz * ux - rx * uz
        val nz = rx * uy - ry * ux

        val hw = (wHalfW + (targetHalfW - wHalfW) * t) * scaleMul
        val hh = (wHalfH + (targetHalfH - wHalfH) * t) * scaleMul

        model[0] = rx * hw; model[1] = ry * hw; model[2] = rz * hw; model[3] = 0f
        model[4] = ux * hh; model[5] = uy * hh; model[6] = uz * hh; model[7] = 0f
        model[8] = nx; model[9] = ny; model[10] = nz; model[11] = 0f
        model[12] = cx; model[13] = cy; model[14] = cz; model[15] = 1f
    }

    /** 展台完全关闭（形变回到墙面）后释放 2048 高清纹理并复位交叉淡入/环绕布局缓存。 */
    fun releaseDetailIfClosed() {
        if (detailPhotoIndex == -1 && detailBlend == 0f && orbitPhotoIndex == -1) return
        detailPhotoIndex = -1
        detailBlend = 0f
        orbitPhotoIndex = -1
        orbitTiles = emptyList()
        cache?.requestDetail(null)
    }

    fun releaseGl() {
        cache?.releaseGl()
    }
}
