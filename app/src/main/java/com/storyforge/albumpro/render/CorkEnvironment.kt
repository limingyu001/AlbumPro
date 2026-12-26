package com.storyforge.albumpro.render

import kotlin.math.abs
import kotlin.math.exp

/**
 * 纯 Kotlin/JVM 的软木墙房间 cubemap 环境生成器。
 *
 * 不依赖任何 Android API，可直接在 GL 线程调用，也可在 JVM 单测中运行。
 * 六个面按 OpenGL cubemap 顺序排列：+X, -X, +Y, -Y, +Z, -Z；
 * 每个 texel 的方向严格遵循 OpenGL 规范：
 * `u = 2 * ((col + 0.5) / size) - 1`，`v = 2 * ((row + 0.5) / size) - 1`，
 * 其中第 0 行对应 `v = -1`（底行 / t = 0），第 0 列对应 `u = -1`（s = 0）。
 *
 * 房间坐标以头显眼位原点为中心：X/Z 位于 [-roomHalf, +roomHalf]，Y 位于 [floorY, ceilY]。
 * 0 号墙在 z = -roomHalf，1 号墙在 x = +roomHalf，2 号墙在 z = +roomHalf，3 号墙在 x = -roomHalf。
 *
 * 所有纹理（云状色差、软木颗粒、木纹、灰泥颗粒）均由命中点的 3D 坐标经整数哈希计算，
 * 跨墙面无缝衔接且完全确定性；生成的 8-bit sRGB 字节可直接上传为 GL_RGBA8 cubemap。
 */
object CorkEnvironment {
    const val SIZE = 1024
    const val FACE_COUNT = 6
    const val VERSION = 1
    const val CACHE_FILE_NAME = "cork_room_v1_1024.rgba"

    // 命中表面编号（仅内部使用）
    private const val SURF_WALL_X = 0
    private const val SURF_WALL_Z = 1
    private const val SURF_FLOOR = 2
    private const val SURF_CEILING = 3

    /** 踢脚线高度（米）。 */
    private const val SKIRT_HEIGHT = 0.14f
    /** 顶角线高度（米）。 */
    private const val CROWN_HEIGHT = 0.09f
    /** 地板拼块边长（米）。 */
    private const val FLOOR_TILE = 0.75f

    private const val INV_24BIT = 1f / 16777216f

    /**
     * 生成完整的 6 面 cubemap。
     *
     * @return 长度为 6 的数组，顺序 +X, -X, +Y, -Y, +Z, -Z；每面为 `size * size * 4` 字节 RGBA，
     *         A 恒为 255，行 0 为 t = 0 的底行。
     */
    fun generate(
        size: Int = SIZE,
        roomHalf: Float = 2.5f,
        floorY: Float = -1.6f,
        ceilY: Float = 1.2f
    ): Array<ByteArray> = Array(FACE_COUNT) { face -> buildFace(face, size, roomHalf, floorY, ceilY) }

    /** 生成单个面（face: 0..5 = +X, -X, +Y, -Y, +Z, -Z）。 */
    fun generateFace(
        face: Int,
        size: Int,
        roomHalf: Float = 2.5f,
        floorY: Float = -1.6f,
        ceilY: Float = 1.2f
    ): ByteArray {
        require(face in 0 until FACE_COUNT) { "face out of range: $face" }
        return buildFace(face, size, roomHalf, floorY, ceilY)
    }

    /**
     * 测试辅助：按 OpenGL cubemap 规则从 faces 中采样方向 (dx, dy, dz)，返回 [r, g, b, a]（0..255）。
     * 非法方向（零向量、NaN/Infinity）或数据结构不合法时返回 null。
     */
    fun sample(faces: Array<ByteArray>, size: Int, dx: Float, dy: Float, dz: Float): IntArray? {
        if (size <= 0 || faces.size != FACE_COUNT) return null
        if (!dx.isFinite() || !dy.isFinite() || !dz.isFinite()) return null
        if (dx == 0f && dy == 0f && dz == 0f) return null

        val ax = abs(dx)
        val ay = abs(dy)
        val az = abs(dz)
        val face: Int
        val sc: Float
        val tc: Float
        if (ax >= ay && ax >= az) {
            // +X / -X 优先于 Y，Y 优先于 Z
            if (dx > 0f) {
                face = 0; sc = -dz; tc = -dy
            } else {
                face = 1; sc = dz; tc = -dy
            }
        } else if (ay >= az) {
            if (dy > 0f) {
                face = 2; sc = dx; tc = dz
            } else {
                face = 3; sc = dx; tc = -dz
            }
        } else {
            if (dz > 0f) {
                face = 4; sc = dx; tc = -dy
            } else {
                face = 5; sc = -dx; tc = -dy
            }
        }
        val data = faces[face]
        if (data.size < size * size * 4) return null

        val invMa = 1f / maxOf(ax, ay, az)
        val s = (sc * invMa + 1f) * 0.5f
        val t = (tc * invMa + 1f) * 0.5f
        var col = fastFloor(s * size)
        var row = fastFloor(t * size)
        if (col < 0) col = 0 else if (col >= size) col = size - 1
        if (row < 0) row = 0 else if (row >= size) row = size - 1

        val idx = (row * size + col) * 4
        return intArrayOf(
            data[idx].toInt() and 0xFF,
            data[idx + 1].toInt() and 0xFF,
            data[idx + 2].toInt() and 0xFF,
            data[idx + 3].toInt() and 0xFF
        )
    }

    // ---------------------------------------------------------------------------------------------
    // 生成循环
    // ---------------------------------------------------------------------------------------------

    private fun buildFace(face: Int, size: Int, roomHalf: Float, floorY: Float, ceilY: Float): ByteArray {
        require(size in 1..8192) { "size out of range: $size" }
        require(roomHalf > 0f && floorY < 0f && ceilY > 0f) {
            "invalid room box: roomHalf=$roomHalf floorY=$floorY ceilY=$ceilY"
        }
        val out = ByteArray(size * size * 4)
        val invSize = 1f / size
        val inf = Float.POSITIVE_INFINITY
        var o = 0

        for (row in 0 until size) {
            val v = 2f * ((row + 0.5f) * invSize) - 1f
            for (col in 0 until size) {
                val u = 2f * ((col + 0.5f) * invSize) - 1f
                val dx: Float
                val dy: Float
                val dz: Float
                when (face) {
                    0 -> { dx = 1f; dy = -v; dz = -u }      // +X
                    1 -> { dx = -1f; dy = -v; dz = u }      // -X
                    2 -> { dx = u; dy = 1f; dz = v }        // +Y
                    3 -> { dx = u; dy = -1f; dz = -v }      // -Y
                    4 -> { dx = u; dy = -v; dz = 1f }       // +Z
                    else -> { dx = -u; dy = -v; dz = -1f }  // -Z
                }

                // 从眼位原点沿 dir 与房间盒子求最近正交点
                var t = inf
                var surf = SURF_WALL_X
                val tx = if (dx > 0f) roomHalf / dx else if (dx < 0f) -roomHalf / dx else inf
                if (tx < t) {
                    t = tx
                    surf = SURF_WALL_X
                }
                val tz = if (dz > 0f) roomHalf / dz else if (dz < 0f) -roomHalf / dz else inf
                if (tz < t) {
                    t = tz
                    surf = SURF_WALL_Z
                }
                val ty = if (dy > 0f) ceilY / dy else if (dy < 0f) floorY / dy else inf
                if (ty < t) {
                    t = ty
                    surf = if (dy < 0f) SURF_FLOOR else SURF_CEILING
                }

                val px = dx * t
                val py = dy * t
                val pz = dz * t
                val rgb = when (surf) {
                    SURF_WALL_Z -> shadeWall(px, py, pz, px, roomHalf - abs(px), floorY, ceilY)
                    SURF_WALL_X -> shadeWall(px, py, pz, pz, roomHalf - abs(pz), floorY, ceilY)
                    SURF_FLOOR -> shadeFloor(px, pz, roomHalf)
                    else -> shadeCeiling(px, pz, roomHalf)
                }

                out[o] = ((rgb shr 16) and 0xFF).toByte()
                out[o + 1] = ((rgb shr 8) and 0xFF).toByte()
                out[o + 2] = (rgb and 0xFF).toByte()
                out[o + 3] = 0xFF.toByte()
                o += 4
            }
        }
        return out
    }

    // ---------------------------------------------------------------------------------------------
    // 材质着色（返回 packed 0xRRGGBB，避免每像素分配）
    // ---------------------------------------------------------------------------------------------

    /** 墙面：软木 / 踢脚线 / 顶角线统一入口。 */
    private fun shadeWall(
        px: Float, py: Float, pz: Float,
        along: Float, cornerDist: Float,
        floorY: Float, ceilY: Float
    ): Int {
        val hAbove = py - floorY
        val dCeil = ceilY - py
        // 墙角与阴角处的轻微 AO，最暗约 0.62，保持整体明亮
        val aoCorner = 0.78f + 0.22f * ramp(cornerDist, 0.42f)
        val aoFloor = 0.80f + 0.20f * ramp(hAbove, 0.34f)
        val aoCeil = 0.86f + 0.14f * ramp(dCeil, 0.26f)
        return when {
            hAbove < SKIRT_HEIGHT -> shadeSkirt(along, hAbove, aoCorner * aoFloor)
            dCeil < CROWN_HEIGHT -> shadeCrown(px, py, pz, dCeil, aoCorner * aoCeil)
            else -> shadeCorkWall(px, py, pz, aoCorner * aoFloor * aoCeil)
        }
    }

    /** 四面墙的暖棕褐色软木：低频云状色差 + 中频斑驳 + 细颗粒 + 深/浅软木碎屑。 */
    private fun shadeCorkWall(px: Float, py: Float, pz: Float, ao: Float): Int {
        // 极低频色温起伏（约 3.7m 波长）+ 云状色差 + 中频斑驳 + 细颗粒；
        // 全部由命中点 3D 坐标计算，跨墙角无缝衔接。
        val wash = noise3(px * 0.27f + 7.8f, py * 0.27f + 31.2f, pz * 0.27f + 28.6f) - 0.5f
        val cloud = noise3(px * 0.55f + 11.3f, py * 0.55f + 5.7f, pz * 0.55f + 17.9f) - 0.5f
        val mottle = noise3(px * 3.1f + 2.3f, py * 3.1f + 9.1f, pz * 3.1f + 4.7f) - 0.5f
        val fine = noise3(px * 18f + 1.7f, py * 18f + 6.1f, pz * 18f + 8.3f) - 0.5f
        var r = 194f + wash * 18f + cloud * 14f + mottle * 12f + fine * 11f
        var g = 152f + wash * 14f + cloud * 12f + mottle * 10f + fine * 9f
        var b = 105f + wash * 9f + cloud * 9f + mottle * 7f + fine * 6f
        // 偏亮的云团略微偏暖，偏暗处略微偏冷，避免单调
        r += cloud * 4f
        b -= cloud * 5f

        // 深色软木斑点：3.2cm 抖动网格，稀疏分布
        val cell = 31.25f // 1 / 0.032m
        val gx = px * cell
        val gy = py * cell
        val gz = pz * cell
        val cx = fastFloor(gx)
        val cy = fastFloor(gy)
        val cz = fastFloor(gz)
        val h = hash3(cx, cy, cz)
        if ((h and 0x3F) < 27) {
            val rad = 0.09f + ((h ushr 6) and 0x0F) * 0.011f
            val fx = gx - cx - (0.30f + ((h ushr 10) and 0xFF) * (0.40f / 255f))
            val fy = gy - cy - (0.30f + ((h ushr 18) and 0xFF) * (0.40f / 255f))
            val fz = gz - cz - (0.30f + ((h ushr 26) and 0x3F) * (0.40f / 63f))
            val d2 = fx * fx + fy * fy + fz * fz
            val r2 = rad * rad
            if (d2 < r2) {
                val s = 1f - d2 / r2
                val s2 = s * s
                r *= 1f - 0.36f * s2
                g *= 1f - 0.40f * s2
                b *= 1f - 0.44f * s2
            }
        }

        // 浅色木屑颗粒：4.65cm 抖动网格，柔和提亮
        val cell2 = 21.5f
        val hx = px * cell2
        val hy = py * cell2
        val hz = pz * cell2
        val c2x = fastFloor(hx)
        val c2y = fastFloor(hy)
        val c2z = fastFloor(hz)
        val h2 = hash3(c2x + 131, c2y + 71, c2z + 197)
        if ((h2 and 0x3F) < 24) {
            val rad = 0.07f + ((h2 ushr 6) and 0x0F) * 0.010f
            val fx = hx - c2x - (0.33f + ((h2 ushr 10) and 0xFF) * (0.34f / 255f))
            val fy = hy - c2y - (0.33f + ((h2 ushr 18) and 0xFF) * (0.34f / 255f))
            val fz = hz - c2z - (0.33f + ((h2 ushr 26) and 0x3F) * (0.34f / 63f))
            val d2 = fx * fx + fy * fy + fz * fz
            val r2 = rad * rad
            if (d2 < r2) {
                val s = 1f - d2 / r2
                val strength = s * s * (0.34f + ((h2 ushr 6) and 0x0F) * 0.02f)
                r += (238f - r) * strength
                g += (210f - g) * strength
                b += (164f - b) * strength
            }
        }

        return pack(r * ao, g * ao, b * ao)
    }

    /** 踢脚线：约 0.14m 高的深胡桃木色条带，带底部接触阴影、凹槽阴影与顶部细高光。 */
    private fun shadeSkirt(along: Float, hAbove: Float, ao: Float): Int {
        val grain = noise2(along * 5.0f + 3.1f, hAbove * 52f + 1.7f) - 0.5f
        val broad = noise2(along * 1.7f + 12.4f, hAbove * 16f + 5.2f) - 0.5f
        var r = 94f + broad * 14f + grain * 12f
        var g = 66f + broad * 9f + grain * 8f
        var b = 45f + broad * 6f + grain * 5f

        val contact = 0.84f + 0.16f * ramp(hAbove, 0.05f)
        val groove = band(hAbove, 0.098f, 0.119f)
        val highlight = band(hAbove, 0.120f, 0.138f)
        val shade = contact * (1f - 0.32f * groove)
        r = r * shade + 46f * highlight
        g = g * shade + 38f * highlight
        b = b * shade + 28f * highlight
        return pack(r * ao, g * ao, b * ao)
    }

    /** 顶角线：约 0.09m 高的浅木 / 米白色线脚，带圆弧高光与下缘阴影线。 */
    private fun shadeCrown(px: Float, py: Float, pz: Float, dCeil: Float, ao: Float): Int {
        val grain = noise3(px * 9f + 1.3f, py * 15f + 4.1f, pz * 9f + 7.7f) - 0.5f
        var r = 224f + grain * 12f
        var g = 211f + grain * 11f
        var b = 186f + grain * 9f

        val s = dCeil / CROWN_HEIGHT // 0 = 紧贴天花板，1 = 下缘与墙相接
        val profile = (0.93f + 0.07f * ramp(s, 0.30f)) *
            (1f - 0.16f * band(s, 0.80f, 1.04f)) *
            (0.93f + 0.07f * ramp(s, 0.18f))
        val ridge = band(s, 0.18f, 0.78f)
        r = (r + 10f * ridge) * profile
        g = (g + 9f * ridge) * profile
        b = (b + 7f * ridge) * profile
        return pack(r * ao, g * ao, b * ao)
    }

    /** 地板：深暖色软木 / 木地板，0.75m 拼块（中心对齐原点），带细微拼缝与木纹。 */
    private fun shadeFloor(hx: Float, hz: Float, roomHalf: Float): Int {
        val tileU = hx * (1f / FLOOR_TILE) + 0.5f
        val tileV = hz * (1f / FLOOR_TILE) + 0.5f
        val ix = fastFloor(tileU)
        val iz = fastFloor(tileV)
        val fx = tileU - ix
        val fz = tileV - iz

        val th = hash2(ix, iz)
        val tone = 0.94f + ((th ushr 8) and 0xFF) * (0.10f / 255f)
        val warm = ((th ushr 16) and 0x3F) * (1f / 63f) - 0.5f

        val edge = minOf(minOf(fx, 1f - fx), minOf(fz, 1f - fz))
        val seam = 0.76f + 0.24f * ramp(edge, 0.008f)

        val cloud = noise2(hx * 0.8f + 4.1f, hz * 0.8f + 8.3f) - 0.5f
        val fine = noise2(hx * 19f + 2.2f, hz * 19f + 6.6f) - 0.5f
        val off = ix * 1.37f + iz * 2.11f
        val grain = if (((ix + iz) and 1) == 0) {
            noise2(hx * 3.2f + off, hz * 24f + off * 0.7f) - 0.5f
        } else {
            noise2(hx * 24f + off * 0.7f, hz * 3.2f + off) - 0.5f
        }

        var r = 146f + cloud * 10f + grain * 16f + fine * 9f
        var g = 109f + cloud * 8f + grain * 12f + fine * 7f
        var b = 73f + cloud * 5f + grain * 8f + fine * 5f
        r *= tone * (1f + warm * 0.03f)
        g *= tone
        b *= tone * (1f - warm * 0.06f)

        // 深色颗粒
        val sc = 23.8f
        val sx = hx * sc
        val sz = hz * sc
        val cix = fastFloor(sx)
        val ciz = fastFloor(sz)
        val sh = hash2(cix + 311, ciz + 157)
        if ((sh and 0x3F) < 22) {
            val rad = 0.09f + ((sh ushr 6) and 0x0F) * 0.012f
            val dx = sx - cix - (0.30f + ((sh ushr 10) and 0xFF) * (0.40f / 255f))
            val dz = sz - ciz - (0.30f + ((sh ushr 18) and 0xFF) * (0.40f / 255f))
            val d2 = dx * dx + dz * dz
            val r2 = rad * rad
            if (d2 < r2) {
                val s = 1f - d2 / r2
                val s2 = s * s
                r *= 1f - 0.27f * s2
                g *= 1f - 0.30f * s2
                b *= 1f - 0.34f * s2
            }
        }

        // 浅色颗粒
        val sc2 = 17.0f
        val sx2 = hx * sc2 + 5.3f
        val sz2 = hz * sc2 + 9.1f
        val cjx = fastFloor(sx2)
        val cjz = fastFloor(sz2)
        val sh2 = hash2(cjx + 73, cjz + 199)
        if ((sh2 and 0x3F) < 20) {
            val rad = 0.08f + ((sh2 ushr 6) and 0x0F) * 0.009f
            val dx = sx2 - cjx - (0.32f + ((sh2 ushr 10) and 0xFF) * (0.36f / 255f))
            val dz = sz2 - cjz - (0.32f + ((sh2 ushr 18) and 0xFF) * (0.36f / 255f))
            val d2 = dx * dx + dz * dz
            val r2 = rad * rad
            if (d2 < r2) {
                val s = 1f - d2 / r2
                val strength = s * s * (0.30f + ((sh2 ushr 6) and 0x0F) * 0.02f)
                r += (214f - r) * strength
                g += (176f - g) * strength
                b += (130f - b) * strength
            }
        }

        // 墙边轻微接触阴影
        val aoX = 0.84f + 0.16f * ramp(roomHalf - abs(hx), 0.5f)
        val aoZ = 0.84f + 0.16f * ramp(roomHalf - abs(hz), 0.5f)
        val k = seam * aoX * aoZ
        return pack(r * k, g * k, b * k)
    }

    /** 天花板：米白 / 暖灰泥，x≈0,z≈0 上方的暖白中心光晕，带细微颗粒与墙边 AO。 */
    private fun shadeCeiling(hx: Float, hz: Float, roomHalf: Float): Int {
        val cloud = noise2(hx * 0.9f + 3.3f, hz * 0.9f + 8.1f) - 0.5f
        val grain = noise2(hx * 13f + 1.1f, hz * 13f + 5.9f) - 0.5f
        val fine = noise2(hx * 37f + 7.1f, hz * 37f + 2.7f) - 0.5f
        var r = 218f + cloud * 8f + grain * 7f + fine * 4f
        var g = 210f + cloud * 7f + grain * 6f + fine * 3.5f
        var b = 196f + cloud * 6f + grain * 5f + fine * 3f

        // 暖白中心光晕：sigma ≈ 1.1m 的高斯衰减，最高不超过 ~250 避免过曝
        val d2 = hx * hx + hz * hz
        val glow = exp(-d2 * 0.41f) * 0.88f
        r += (252f - r) * glow
        g += (243f - g) * glow
        b += (220f - b) * glow

        val aoX = 0.91f + 0.09f * ramp(roomHalf - abs(hx), 0.45f)
        val aoZ = 0.91f + 0.09f * ramp(roomHalf - abs(hz), 0.45f)
        val ao = aoX * aoZ
        return pack(r * ao, g * ao, b * ao)
    }

    // ---------------------------------------------------------------------------------------------
    // 哈希、噪声与数值工具
    // ---------------------------------------------------------------------------------------------

    /** 32-bit 整数混合哈希（3D）。 */
    private fun hash3(x: Int, y: Int, z: Int): Int {
        var h = x * 374761393 + y * 668265263 + z * 1442695041
        h = (h xor (h ushr 13)) * -1640531535
        return h xor (h ushr 16)
    }

    /** 32-bit 整数混合哈希（2D）。 */
    private fun hash2(x: Int, y: Int): Int {
        var h = x * 374761393 + y * 668265263
        h = (h xor (h ushr 13)) * -1640531535
        return h xor (h ushr 16)
    }

    private fun hash01(x: Int, y: Int, z: Int): Float = (hash3(x, y, z) ushr 8) * INV_24BIT

    private fun hash01(x: Int, y: Int): Float = (hash2(x, y) ushr 8) * INV_24BIT

    private fun fastFloor(v: Float): Int {
        val i = v.toInt()
        return if (v < i.toFloat()) i - 1 else i
    }

    /** 3D value noise，返回 [0, 1]。 */
    private fun noise3(x: Float, y: Float, z: Float): Float {
        val ix = fastFloor(x)
        val iy = fastFloor(y)
        val iz = fastFloor(z)
        val fx = x - ix
        val fy = y - iy
        val fz = z - iz
        val ux = fx * fx * (3f - 2f * fx)
        val uy = fy * fy * (3f - 2f * fy)
        val uz = fz * fz * (3f - 2f * fz)
        val n000 = hash01(ix, iy, iz)
        val n100 = hash01(ix + 1, iy, iz)
        val n010 = hash01(ix, iy + 1, iz)
        val n110 = hash01(ix + 1, iy + 1, iz)
        val n001 = hash01(ix, iy, iz + 1)
        val n101 = hash01(ix + 1, iy, iz + 1)
        val n011 = hash01(ix, iy + 1, iz + 1)
        val n111 = hash01(ix + 1, iy + 1, iz + 1)
        val a0 = n000 + (n100 - n000) * ux
        val a1 = n010 + (n110 - n010) * ux
        val b0 = n001 + (n101 - n001) * ux
        val b1 = n011 + (n111 - n011) * ux
        val c0 = a0 + (a1 - a0) * uy
        val c1 = b0 + (b1 - b0) * uy
        return c0 + (c1 - c0) * uz
    }

    /** 2D value noise，返回 [0, 1]。 */
    private fun noise2(x: Float, y: Float): Float {
        val ix = fastFloor(x)
        val iy = fastFloor(y)
        val fx = x - ix
        val fy = y - iy
        val ux = fx * fx * (3f - 2f * fx)
        val uy = fy * fy * (3f - 2f * fy)
        val n00 = hash01(ix, iy)
        val n10 = hash01(ix + 1, iy)
        val n01 = hash01(ix, iy + 1)
        val n11 = hash01(ix + 1, iy + 1)
        val a = n00 + (n10 - n00) * ux
        val b = n01 + (n11 - n01) * ux
        return a + (b - a) * uy
    }

    /** 0→1 的平滑阶跃（x <= 0 为 0，x >= width 为 1）。 */
    private fun ramp(x: Float, width: Float): Float {
        if (x <= 0f) return 0f
        if (x >= width) return 1f
        val t = x / width
        return t * t * (3f - 2f * t)
    }

    /** 区间 [e0, e1] 内的平滑钟形包络，区间外为 0。 */
    private fun band(x: Float, e0: Float, e1: Float): Float {
        if (x <= e0 || x >= e1) return 0f
        val mid = (e0 + e1) * 0.5f
        return if (x < mid) {
            val t = (x - e0) / (mid - e0)
            t * t * (3f - 2f * t)
        } else {
            val t = (e1 - x) / (e1 - mid)
            t * t * (3f - 2f * t)
        }
    }

    private fun clampByte(v: Float): Int {
        val i = (v + 0.5f).toInt()
        return if (i < 0) 0 else if (i > 255) 255 else i
    }

    private fun pack(r: Float, g: Float, b: Float): Int =
        (clampByte(r) shl 16) or (clampByte(g) shl 8) or clampByte(b)
}
