package com.storyforge.albumpro.layout

import com.storyforge.albumpro.math.Vec3

/**
 * 头显房间与墙面布局共用的几何常量。
 *
 * 坐标系原点位于头显初始眼位（双眼中心）；+X 为初始观察方向的右侧，+Y 向上，
 * 初始观察方向为 -Z，正对 0 号墙（入口墙）。墙上的局部坐标 (u, v) 均相对于眼高处的墙面中心：
 * u 沿观察者面向该墙时的右方向，v 向上，单位米。
 *
 * 墙序（绕房间逆时针）：0 = -Z 墙，1 = +X 墙，2 = +Z 墙，3 = -X 墙。
 */
object RoomSpec {
    const val WALL_HALF = 2.5f
    const val ROOM_HEIGHT = 2.8f
    const val EYE_HEIGHT = 1.6f

    /** 相对眼位的地板与天花板高度。 */
    const val FLOOR_Y = -EYE_HEIGHT
    const val CEIL_Y = ROOM_HEIGHT - EYE_HEIGHT

    const val MAX_PHOTOS = 48

    /** 每面墙的照片安全区（相对眼高处的墙面中心）。 */
    const val SAFE_WIDTH = 4.30f
    const val SAFE_HEIGHT = 1.50f
    const val SAFE_CENTER_V = -0.30f
    const val CARD_GAP = 0.08f
    const val CARD_OFFSET = 0.04f

    /** 单面照片墙（0 号墙）的相片安全区：比四面墙模式更大，充分利用正面软木墙。 */
    const val GALLERY_SAFE_WIDTH = 4.50f
    const val GALLERY_SAFE_HEIGHT = 1.80f
    const val GALLERY_SAFE_CENTER_V = -0.42f

    /** 每面墙顶部的"视角回正"与"退出头显"牌位，固定在照片安全区上方。 */
    const val PLAQUE_CENTER_V = 0.70f
    const val PLAQUE_HALF_W = 0.31f
    const val PLAQUE_HALF_H = 0.11f
    const val PLAQUE_OFFSET = 0.05f
    const val RECENTER_U = -1.0f
    const val EXIT_U = 1.0f

    /** 头显内手动回正默认朝 0 号墙中心，水平朝向 (0,0,-1)。 */
    val INITIAL_FORWARD: Vec3 = Vec3(0f, 0f, -1f)

    val wallCenters: Array<Vec3> = arrayOf(
        Vec3(0f, 0f, -WALL_HALF),
        Vec3(WALL_HALF, 0f, 0f),
        Vec3(0f, 0f, WALL_HALF),
        Vec3(-WALL_HALF, 0f, 0f)
    )

    /** 观察者面向该墙时的屏幕右方向。 */
    val wallRights: Array<Vec3> = arrayOf(
        Vec3(1f, 0f, 0f),
        Vec3(0f, 0f, 1f),
        Vec3(-1f, 0f, 0f),
        Vec3(0f, 0f, -1f)
    )

    val wallUps: Array<Vec3> = arrayOf(
        Vec3(0f, 1f, 0f),
        Vec3(0f, 1f, 0f),
        Vec3(0f, 1f, 0f),
        Vec3(0f, 1f, 0f)
    )

    /** 指向房间内部的墙面法线，满足 right × up = normal。 */
    val wallNormals: Array<Vec3> = arrayOf(
        Vec3(0f, 0f, 1f),
        Vec3(-1f, 0f, 0f),
        Vec3(0f, 0f, -1f),
        Vec3(1f, 0f, 0f)
    )

    /** 把墙面局部坐标 (u, v) 转为世界坐标；offset 为离墙面向房间内的距离。 */
    fun wallPoint(wall: Int, u: Float, v: Float, offset: Float): Vec3 =
        wallCenters[wall] + wallRights[wall] * u + wallUps[wall] * v + wallNormals[wall] * offset
}
