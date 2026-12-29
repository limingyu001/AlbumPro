package com.storyforge.albumpro.gaze

import com.storyforge.albumpro.layout.FocusLayout
import com.storyforge.albumpro.layout.PhotoRect
import com.storyforge.albumpro.layout.RoomSpec
import com.storyforge.albumpro.math.Vec3

enum class PlaqueKind { EXIT, RECENTER }

enum class GazeAction { OPEN_DETAIL, BACK_TO_WALL, RECENTER, EXIT }

sealed class GazeTarget {
    data class Photo(val index: Int, val wall: Int) : GazeTarget()
    data class Plaque(val wall: Int, val kind: PlaqueKind) : GazeTarget()
    object BackButton : GazeTarget()
}

/**
 * 注视选中照片后的“全息展台”平面：
 * 英雄照片居中放大（origin 为其中心，位于触发时视线前 STAGE_DISTANCE 米并上移 HERO_CENTER_UP），
 * 其余照片围绕它排列成环形缩略图，右侧为全息 UI 面板（见 [FocusLayout]），下方为返回按钮。
 */
data class ZoomPanel(
    val photoIndex: Int,
    val origin: Vec3,        // 英雄照片中心 = forward * ZOOM_DISTANCE + up * HERO_CENTER_UP
    val right: Vec3,
    val up: Vec3,
    val normal: Vec3,        // 朝向观察者 = right × up
    val photoWidth: Float,
    val photoHeight: Float,
    val backCenterU: Float,  // 返回按钮中心相对 origin 在 right 上的偏移
    val backCenterV: Float,  // 返回按钮中心相对 origin 在 up 上的偏移（固定为 FocusLayout.BACK_CENTER_V）
    val backWidth: Float,
    val backHeight: Float
)

data class GazeUpdate(
    val target: GazeTarget?,
    val targetPhotoIndex: Int?,  // 墙面状态下当前注视照片的 index，否则 null
    val progress: Float,         // 0..1
    val hitDistance: Float,      // 命中距离；无目标时放大态=ZOOM_DISTANCE，墙面态=2.0
    val firedAction: GazeAction?
)

/**
 * 注视（gaze）命中与停留（dwell）控制器。
 *
 * 射线原点固定为眼位原点 [Vec3.ZERO]；墙面态测试所有照片与四面墙的 EXIT/RECENTER 牌，
 * 取 t>0 且最小的精确射线-矩形命中。放大态只测试当前放大面板上的返回按钮。
 * 纯 Kotlin/JVM，不依赖 Android。
 */
class GazeController(photos: List<PhotoRect> = emptyList(), val dwellSeconds: Float = 1.5f) {
    var photos: List<PhotoRect> = photos.toList()
        private set

    private var zoom: ZoomPanel? = null
    private var dwellTarget: GazeTarget? = null
    private var dwellTime: Float = 0f
    private var rearmAfterZoom = false
    private var blockedPhotoIndex = NO_PHOTO

    val zoomPanel: ZoomPanel?
        get() = zoom

    val isZoomed: Boolean
        get() = zoom != null

    /** 替换照片并清空放大/注视进度。 */
    fun setPhotos(photos: List<PhotoRect>) {
        this.photos = photos.toList()
        zoom = null
        dwellTarget = null
        dwellTime = 0f
        rearmAfterZoom = false
        blockedPhotoIndex = NO_PHOTO
    }

    /**
     * 关闭放大并清空进度；未放大时无副作用。
     * 关闭后需要先移开视线（或改看其他目标），才会重新允许对同一张照片停留放大，
     * 避免系统返回键刚关闭放大、1.5 秒后又被自动放大而无法退出头显。
     */
    fun closeZoom() {
        if (zoom == null) return
        zoom = null
        dwellTarget = null
        dwellTime = 0f
        rearmAfterZoom = true
        blockedPhotoIndex = NO_PHOTO
    }

    /**
     * 校准导致视角跳变时调用：清空当前照片/牌位的停留累计，避免把校准前的注视时间带入新视角。
     * 不影响展台状态与“回到墙面后屏蔽同一照片”的防重复逻辑。
     */
    fun resetDwell() {
        if (zoom == null) {
            dwellTarget = null
            dwellTime = 0f
        }
    }

    /**
     * @param forward/right/up 相机在房间坐标中的单位基向量（右手系：right = forward × up，up = right × forward，forward = right × up）。
     * @param dtSeconds 帧间隔，负数按 0 处理。
     */
    fun update(forward: Vec3, right: Vec3, up: Vec3, dtSeconds: Float): GazeUpdate {
        val dt = if (dtSeconds.isFinite() && dtSeconds > 0f) dtSeconds else 0f
        val dir = forward.normalized()
        val dx = dir.x
        val dy = dir.y
        val dz = dir.z

        val panel = zoom
        val wasZoomed = panel != null
        var target: GazeTarget? = null
        var hitT = 0f

        if (panel != null) {
            val backCenter = panel.origin + panel.right * panel.backCenterU + panel.up * panel.backCenterV
            val t = rayRectDistance(
                dx, dy, dz,
                backCenter, panel.normal, panel.right, panel.up,
                panel.backWidth * 0.5f, panel.backHeight * 0.5f
            )
            if (t > 0f) {
                target = GazeTarget.BackButton
                hitT = t
            }
        } else {
            val list = photos
            var bestT = Float.MAX_VALUE
            var bestTarget: GazeTarget? = null

            for (i in list.indices) {
                val rect = list[i]
                val wall = rect.wall
                if (wall < 0 || wall > 3) continue
                val center = RoomSpec.wallPoint(wall, rect.u, rect.v, RoomSpec.CARD_OFFSET)
                val t = rayRectDistance(
                    dx, dy, dz,
                    center, RoomSpec.wallNormals[wall], RoomSpec.wallRights[wall], RoomSpec.wallUps[wall],
                    rect.width * 0.5f, rect.height * 0.5f
                )
                if (t > 0f && t < bestT) {
                    bestT = t
                    bestTarget = GazeTarget.Photo(i, wall)
                }
            }
            for (p in PLAQUE_CENTERS.indices) {
                val wall = p / 2
                val t = rayRectDistance(
                    dx, dy, dz,
                    PLAQUE_CENTERS[p], RoomSpec.wallNormals[wall], RoomSpec.wallRights[wall], RoomSpec.wallUps[wall],
                    RoomSpec.PLAQUE_HALF_W, RoomSpec.PLAQUE_HALF_H
                )
                if (t > 0f && t < bestT) {
                    bestT = t
                    bestTarget = if (p % 2 == 0) {
                        GazeTarget.Plaque(wall, PlaqueKind.EXIT)
                    } else {
                        GazeTarget.Plaque(wall, PlaqueKind.RECENTER)
                    }
                }
            }
            if (bestTarget != null) {
                target = bestTarget
                hitT = bestT
            }
        }

        // 刚从放大态回到墙面：屏蔽"回到墙面后第一眼仍停留的那张照片"的停留累计；
        // 必须移开视线或改看其他目标后，才能再次触发同一张照片的放大。
        var blockDwell = false
        if (!wasZoomed && rearmAfterZoom) {
            val photoTarget = target as? GazeTarget.Photo
            if (photoTarget == null) {
                rearmAfterZoom = false
                blockedPhotoIndex = NO_PHOTO
            } else {
                if (blockedPhotoIndex == NO_PHOTO) blockedPhotoIndex = photoTarget.index
                if (blockedPhotoIndex == photoTarget.index) {
                    blockDwell = true
                } else {
                    rearmAfterZoom = false
                    blockedPhotoIndex = NO_PHOTO
                }
            }
        }

        var fired: GazeAction? = null
        var progress: Float
        if (blockDwell) {
            // 仍显示高亮与命中距离，但不累计停留进度。
            dwellTarget = null
            dwellTime = 0f
            progress = 0f
        } else if (target != null) {
            if (target == dwellTarget) {
                dwellTime += dt
            } else {
                dwellTarget = target
                dwellTime = dt
            }
            if (dwellTime >= dwellSeconds - FIRE_EPS) {
                fired = fire(target, dir, right, up)
                progress = 1f
                dwellTime = 0f
                dwellTarget = null
            } else {
                progress = if (dwellSeconds > 0f) (dwellTime / dwellSeconds).coerceIn(0f, 1f) else 1f
            }
        } else {
            dwellTarget = null
            dwellTime = 0f
            progress = 0f
        }

        val targetPhotoIndex = if (!wasZoomed) (target as? GazeTarget.Photo)?.index else null
        val hitDistance = when {
            target != null -> hitT
            wasZoomed -> ZOOM_DISTANCE
            else -> NO_TARGET_DISTANCE_WALL
        }
        return GazeUpdate(target, targetPhotoIndex, progress, hitDistance, fired)
    }

    private fun fire(target: GazeTarget, dir: Vec3, right: Vec3, up: Vec3): GazeAction = when (target) {
        is GazeTarget.Photo -> {
            zoom = createZoomPanel(target.index, photos[target.index], dir, right, up)
            rearmAfterZoom = false
            blockedPhotoIndex = NO_PHOTO
            GazeAction.OPEN_DETAIL
        }
        GazeTarget.BackButton -> {
            zoom = null
            rearmAfterZoom = true
            blockedPhotoIndex = NO_PHOTO
            GazeAction.BACK_TO_WALL
        }
        is GazeTarget.Plaque ->
            if (target.kind == PlaqueKind.EXIT) GazeAction.EXIT else GazeAction.RECENTER
    }

    private fun createZoomPanel(index: Int, rect: PhotoRect, dir: Vec3, right: Vec3, up: Vec3): ZoomPanel {
        val aspect = if (rect.width.isFinite() && rect.height.isFinite() && rect.width > 0f && rect.height > 0f) {
            rect.width / rect.height
        } else {
            1f
        }
        val hero = FocusLayout.heroSize(aspect)
        val panelRight = right.normalized()
        val panelUp = up.normalized()
        val panelNormal = (panelRight cross panelUp).normalized()
        // 英雄照片中心：触发时视线前 STAGE_DISTANCE 米，整体上移 HERO_CENTER_UP。
        val origin = dir * ZOOM_DISTANCE + panelUp * FocusLayout.HERO_CENTER_UP
        return ZoomPanel(
            photoIndex = index,
            origin = origin,
            right = panelRight,
            up = panelUp,
            normal = panelNormal,
            photoWidth = hero[0],
            photoHeight = hero[1],
            backCenterU = 0f,
            backCenterV = FocusLayout.BACK_CENTER_V,
            backWidth = BACK_BUTTON_WIDTH,
            backHeight = BACK_BUTTON_HEIGHT
        )
    }

    companion object {
        const val ZOOM_DISTANCE = FocusLayout.STAGE_DISTANCE
        const val ZOOM_MAX_PHOTO_WIDTH = FocusLayout.HERO_MAX_WIDTH
        const val ZOOM_MAX_PHOTO_HEIGHT = FocusLayout.HERO_MAX_HEIGHT
        const val BACK_BUTTON_WIDTH = FocusLayout.BACK_BUTTON_WIDTH
        const val BACK_BUTTON_HEIGHT = FocusLayout.BACK_BUTTON_HEIGHT
        const val NO_TARGET_DISTANCE_WALL = 2.0f

        private const val FIRE_EPS = 1e-5f
        private const val PARALLEL_EPS = 1e-7f
        private const val NO_PHOTO = -1

        /** 8 块牌的世界中心：index = wall*2 + (EXIT?0:1)。静态几何只算一次。 */
        private val PLAQUE_CENTERS: Array<Vec3> = Array(8) { p ->
            val wall = p / 2
            val uCoord = if (p % 2 == 0) RoomSpec.EXIT_U else RoomSpec.RECENTER_U
            RoomSpec.wallPoint(wall, uCoord, RoomSpec.PLAQUE_CENTER_V, RoomSpec.PLAQUE_OFFSET)
        }

        /**
         * 射线（原点 Vec3.ZERO，方向 (dx,dy,dz)）与矩形平面的精确相交。
         * 矩形由 center、法线 normal、平面内轴 axisU/axisV 与半宽/半高定义。
         * 命中返回 t>0；未命中返回 -1。
         */
        private fun rayRectDistance(
            dx: Float, dy: Float, dz: Float,
            center: Vec3, normal: Vec3, axisU: Vec3, axisV: Vec3,
            halfW: Float, halfH: Float
        ): Float {
            val denom = dx * normal.x + dy * normal.y + dz * normal.z
            if (denom > -PARALLEL_EPS && denom < PARALLEL_EPS) return -1f
            // 原点为 ZERO：(center - 0)·normal / (dir·normal)
            val t = (center.x * normal.x + center.y * normal.y + center.z * normal.z) / denom
            if (t <= 0f) return -1f
            val px = dx * t - center.x
            val py = dy * t - center.y
            val pz = dz * t - center.z
            val localU = px * axisU.x + py * axisU.y + pz * axisU.z
            if (localU < -halfW || localU > halfW) return -1f
            val localV = px * axisV.x + py * axisV.y + pz * axisV.z
            if (localV < -halfH || localV > halfH) return -1f
            return t
        }
    }
}
