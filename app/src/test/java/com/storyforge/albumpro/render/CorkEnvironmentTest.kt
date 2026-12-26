package com.storyforge.albumpro.render

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * [CorkEnvironment] 的纯 JVM 单元测试：验证 cubemap 布局、GL 方向映射、墙面/地板/天花板材质、
 * 交界连续性、确定性、统计特征与性能冒烟。
 */
class CorkEnvironmentTest {

    private fun luminance(c: IntArray): Float = 0.299f * c[0] + 0.587f * c[1] + 0.114f * c[2]

    private fun pixel(f: Array<ByteArray>, size: Int, face: Int, col: Int, row: Int): IntArray {
        val idx = (row * size + col) * 4
        val d = f[face]
        return intArrayOf(
            d[idx].toInt() and 0xFF,
            d[idx + 1].toInt() and 0xFF,
            d[idx + 2].toInt() and 0xFF,
            d[idx + 3].toInt() and 0xFF
        )
    }

    private fun sample(f: Array<ByteArray>, size: Int, dx: Float, dy: Float, dz: Float, label: String): IntArray {
        val c = CorkEnvironment.sample(f, size, dx, dy, dz)
        assertNotNull("$label ($dx, $dy, $dz) 不应返回 null", c)
        return c!!
    }

    private fun maxChannel(c: IntArray): Int = maxOf(c[0], c[1], c[2])
    private fun minChannel(c: IntArray): Int = minOf(c[0], c[1], c[2])

    @Test
    fun constantsMatchCacheContract() {
        assertEquals(1024, CorkEnvironment.SIZE)
        assertEquals(6, CorkEnvironment.FACE_COUNT)
        assertEquals(1, CorkEnvironment.VERSION)
        assertEquals("cork_room_v1_1024.rgba", CorkEnvironment.CACHE_FILE_NAME)
    }

    @Test
    fun generateReturnsSixOpaqueRgbaFaces() {
        val sets = listOf(64 to faces64, SIZE to faces)
        for ((size, fs) in sets) {
            assertEquals("size=$size 应返回 6 面", 6, fs.size)
            for (face in 0 until 6) {
                val d = fs[face]
                assertEquals("size=$size face=$face 字节数应为 size*size*4", size * size * 4, d.size)
                var nonOpaque = 0
                var i = 3
                while (i < d.size) {
                    if ((d[i].toInt() and 0xFF) != 255) nonOpaque++
                    i += 4
                }
                assertEquals("size=$size face=$face 所有 alpha 应为 255", 0, nonOpaque)
            }
        }
    }

    @Test
    fun generateFaceMatchesGenerateOutput() {
        for (face in 0 until 6) {
            assertArrayEquals(
                "generateFace($face, 64) 应与 generate(64)[$face] 完全一致",
                faces64[face],
                CorkEnvironment.generateFace(face, 64)
            )
        }
        assertArrayEquals(
            "默认房间参数应与显式 2.5 / -1.6 / 1.2 一致",
            CorkEnvironment.generateFace(0, 32),
            CorkEnvironment.generateFace(0, 32, 2.5f, -1.6f, 1.2f)
        )
        assertThrows(IllegalArgumentException::class.java) { CorkEnvironment.generateFace(6, 8) }
        assertThrows(IllegalArgumentException::class.java) { CorkEnvironment.generateFace(-1, 8) }
        assertThrows(IllegalArgumentException::class.java) { CorkEnvironment.generate(0) }
    }

    @Test
    fun generateIsDeterministic() {
        val a = CorkEnvironment.generate(64)
        val b = CorkEnvironment.generate(64)
        for (face in 0 until 6) {
            assertArrayEquals("face=$face 两次 generate(64) 应完全一致", a[face], b[face])
        }
        for (face in 0 until 6) {
            assertArrayEquals(
                "face=$face 重复 generateFace(128) 应一致",
                faces[face],
                CorkEnvironment.generateFace(face, SIZE)
            )
        }
    }

    @Test
    fun sampleCenterDirectionsSelectExpectedFaces() {
        val size = SIZE
        val c = size / 2
        val cases = listOf(
            listOf(0f, 0f, -1f, 5, "-Z 墙中心 -> -Z 面"),
            listOf(0f, 0f, 1f, 4, "+Z 墙中心 -> +Z 面"),
            listOf(1f, 0f, 0f, 0, "+X 墙中心 -> +X 面"),
            listOf(-1f, 0f, 0f, 1, "-X 墙中心 -> -X 面"),
            listOf(0f, 1f, 0f, 2, "天花板中心 -> +Y 面"),
            listOf(0f, -1f, 0f, 3, "地板中心 -> -Y 面")
        )
        for (case in cases) {
            val dx = case[0] as Float
            val dy = case[1] as Float
            val dz = case[2] as Float
            val face = case[3] as Int
            val label = case[4] as String
            val sampled = sample(faces, size, dx, dy, dz, label)
            assertArrayEquals(label, pixel(faces, size, face, c, c), sampled)
            assertEquals("$label alpha 应为 255", 255, sampled[3])
        }
    }

    @Test
    fun sampleFollowsGlCubemapMappingForAllFaces() {
        val size = SIZE
        val probes = arrayOf(
            intArrayOf(17, 45),
            intArrayOf(100, 80),
            intArrayOf(64, 64),
            intArrayOf(5, 120),
            intArrayOf(122, 7)
        )
        for (face in 0 until 6) {
            for ((col, row) in probes) {
                val u = 2f * ((col + 0.5f) / size) - 1f
                val v = 2f * ((row + 0.5f) / size) - 1f
                val dx: Float
                val dy: Float
                val dz: Float
                when (face) {
                    0 -> { dx = 1f; dy = -v; dz = -u }
                    1 -> { dx = -1f; dy = -v; dz = u }
                    2 -> { dx = u; dy = 1f; dz = v }
                    3 -> { dx = u; dy = -1f; dz = -v }
                    4 -> { dx = u; dy = -v; dz = 1f }
                    else -> { dx = -u; dy = -v; dz = -1f }
                }
                val sampled = sample(faces, size, dx, dy, dz, "face=$face col=$col row=$row")
                assertArrayEquals(
                    "GL 方向映射往返：face=$face col=$col row=$row 应回采同一 texel",
                    pixel(faces, size, face, col, row),
                    sampled
                )
            }
        }
    }

    @Test
    fun rowZeroIsBottomOfCubemap() {
        // -Z 面：行 0（t=0，底行）的 v=-1 -> dir=(-u, +1, -1) 向上命中天花板；
        // 最后一行 v≈+1 -> dir=(-u, -1, -1) 向下命中地板。若行序颠倒该测试会失败。
        val wall = sample(faces, SIZE, 0f, 0f, -1f, "墙面参考")
        val bottomRow = pixel(faces, SIZE, 5, SIZE / 2, 0)
        val topRow = pixel(faces, SIZE, 5, SIZE / 2, SIZE - 1)
        val wallLum = luminance(wall)
        assertTrue(
            "第 0 行(t=0)应命中较亮的天花板，实际 ${bottomRow.contentToString()} lum=${luminance(bottomRow)}",
            luminance(bottomRow) > wallLum * 1.15f
        )
        assertTrue(
            "最后一行(t=1)应命中较暗的地板，实际 ${topRow.contentToString()} lum=${luminance(topRow)}",
            luminance(topRow) < wallLum * 0.85f
        )
        // +Y 面：行 0 的 v=-1 -> dir=(u, 1, -1) 在 -Z 墙上方；列 0 的 u=-1 -> dir=(-1, 1, v) 在 -X 墙上方。
        val ceilingFaceBottom = pixel(faces, SIZE, 2, SIZE / 2, 0)
        assertTrue(
            "+Y 面第 0 行应朝向 -Z 方向的天花板，亮度应接近天花板中心: ${ceilingFaceBottom.contentToString()}",
            luminance(ceilingFaceBottom) > wallLum * 1.10f
        )
    }

    @Test
    fun cardinalDirectionsShowCorkWallsFloorAndCeiling() {
        val negZ = sample(faces, SIZE, 0f, 0f, -1f, "0 号墙")
        val posZ = sample(faces, SIZE, 0f, 0f, 1f, "2 号墙")
        val posX = sample(faces, SIZE, 1f, 0f, 0f, "1 号墙")
        val negX = sample(faces, SIZE, -1f, 0f, 0f, "3 号墙")
        val up = sample(faces, SIZE, 0f, 1f, 0f, "天花板")
        val down = sample(faces, SIZE, 0f, -1f, 0f, "地板")

        val walls = listOf(
            "0 号墙(-Z)" to negZ,
            "1 号墙(+X)" to posX,
            "2 号墙(+Z)" to posZ,
            "3 号墙(-X)" to negX
        )
        val wallLums = mutableListOf<Float>()
        for ((name, c) in walls) {
            assertEquals("$name alpha 应为 255", 255, c[3])
            assertTrue("$name 应为暖棕褐软木 R>G>B，实际 ${c.contentToString()}", c[0] > c[1] && c[1] > c[2])
            val lum = luminance(c)
            wallLums += lum
            assertTrue("$name 亮度 $lum 应在 125..195（墙面合理范围）", lum in 125f..195f)
            assertTrue("$name 不应死黑，实际 ${c.contentToString()}", minChannel(c) > 70)
            assertTrue("$name 不应过曝，实际 ${c.contentToString()}", maxChannel(c) < 230)
        }
        val meanWallLum = wallLums.average().toFloat()

        // 天花板：明显比墙面亮，但中心不过曝成纯白
        assertEquals("天花板 alpha", 255, up[3])
        assertTrue(
            "天花板亮度 ${luminance(up)} 应明显高于墙面均值 $meanWallLum",
            luminance(up) > meanWallLum * 1.20f
        )
        assertTrue("天花板应偏暖白 R>=G>=B，实际 ${up.contentToString()}", up[0] >= up[1] && up[1] >= up[2])
        assertTrue("天花板中心不应过曝成纯白，实际 ${up.contentToString()}", maxChannel(up) in 235..253)
        assertTrue("天花板中心不应为纯白 (255,255,255)，实际 ${up.contentToString()}", up[0] < 255 && up[1] < 255)

        // 地板：明显比墙面暗（约 25–35%），且为深暖色
        assertEquals("地板 alpha", 255, down[3])
        assertTrue(
            "地板亮度 ${luminance(down)} 应明显低于墙面均值 $meanWallLum",
            luminance(down) < meanWallLum * 0.85f
        )
        assertTrue(
            "地板亮度 ${luminance(down)} 不应暗到死黑（应 >= 墙面 * 0.6）",
            luminance(down) > meanWallLum * 0.60f
        )
        assertTrue("地板应为暖深色 R>G>B，实际 ${down.contentToString()}", down[0] > down[1] && down[1] > down[2])
        assertTrue("地板不应死黑，实际 ${down.contentToString()}", minChannel(down) > 40)

        // 六个方向颜色两两不同
        val all = listOf(
            "0 号墙" to negZ,
            "1 号墙" to posX,
            "2 号墙" to posZ,
            "3 号墙" to negX,
            "天花板" to up,
            "地板" to down
        )
        for (i in all.indices) {
            for (j in i + 1 until all.size) {
                val a = all[i].second
                val b = all[j].second
                val diff = abs(a[0] - b[0]) + abs(a[1] - b[1]) + abs(a[2] - b[2])
                assertTrue(
                    "${all[i].first} ${a.contentToString()} 与 ${all[j].first} ${b.contentToString()} 颜色应明显不同",
                    diff >= 6
                )
            }
        }
        // 四面墙之间也应各自有可辨识的差异（无缝 3D 噪声在不同墙面取到不同值）
        for (i in 0 until walls.size) {
            for (j in i + 1 until walls.size) {
                assertFalse(
                    "${walls[i].first} 与 ${walls[j].first} 不应完全相同",
                    walls[i].second.contentEquals(walls[j].second)
                )
            }
        }
    }

    @Test
    fun wallRegionHasCorkDetailWithinReasonableBrightness() {
        // -Z 面中心区域（避开踢脚线、顶角线和墙角 AO）：列 20..107、行 44..95 全部落在软木墙面
        var n = 0
        var sumR = 0.0
        var sumG = 0.0
        var sumB = 0.0
        var sumLum = 0.0
        var sumLum2 = 0.0
        var minLum = Float.MAX_VALUE
        var maxLum = -Float.MAX_VALUE
        for (row in 44..95) {
            for (col in 20..107) {
                val p = pixel(faces, SIZE, 5, col, row)
                val lum = luminance(p)
                sumR += p[0]
                sumG += p[1]
                sumB += p[2]
                sumLum += lum
                sumLum2 += lum * lum
                if (lum < minLum) minLum = lum
                if (lum > maxLum) maxLum = lum
                n++
            }
        }
        val meanR = sumR / n
        val meanG = sumG / n
        val meanB = sumB / n
        val meanLum = sumLum / n
        val variance = sumLum2 / n - meanLum * meanLum
        val std = sqrt(if (variance < 0.0) 0.0 else variance)

        assertTrue("墙面均值应为暖棕褐色 R>G>B，实际 ($meanR, $meanG, $meanB)", meanR > meanG && meanG > meanB)
        assertTrue("墙面均值 R 应在 175..210 附近，实际 $meanR", meanR in 175.0..212.0)
        assertTrue("墙面均值 G 应在 135..170 附近，实际 $meanG", meanG in 135.0..172.0)
        assertTrue("墙面均值 B 应在 90..125 附近，实际 $meanB", meanB in 88.0..128.0)
        assertTrue("墙面平均亮度 $meanLum 应在 90..190", meanLum in 90.0..190.0)
        assertTrue("墙面亮度方差 $variance 应 > 0（存在软木颗粒细节）", variance > 1.0)
        assertTrue("墙面亮度标准差 $std 应 > 1.0 且不过度（< 30），实际 $std", std > 1.0 && std < 30.0)
        assertTrue("墙面最暗像素 $minLum 不应死黑", minLum > 60f)
        assertTrue("墙面最亮像素 $maxLum 不应过曝", maxLum < 235f)
        assertTrue("墙面应存在可见的颗粒明暗对比，实际 ${maxLum - minLum}", maxLum - minLum > 20f)
    }

    @Test
    fun floorAndCeilingRegionsMatchExpectedMaterialStats() {
        // 地板中心区域（-Y 面中心，避开拼缝）：平均亮度应比墙面暗约 25–35%
        val wallCenter = sample(faces, SIZE, 0f, 0f, -1f, "墙面参考")
        val wallLum = luminance(wallCenter)
        var floorSum = 0.0
        var floorN = 0
        for (row in 56..72) {
            for (col in 56..72) {
                val p = pixel(faces, SIZE, 3, col, row)
                floorSum += luminance(p)
                floorN++
            }
        }
        val floorMean = floorSum / floorN
        assertTrue(
            "地板中心平均亮度 $floorMean 应比墙面 $wallLum 暗，且比值约 0.65–0.80，实际 ${floorMean / wallLum}",
            floorMean < wallLum * 0.85f && floorMean > wallLum * 0.62f
        )

        // 天花板：中心光晕应比边缘亮，边缘也不应发黑
        val ceilCenter = sample(faces, SIZE, 0f, 1f, 0f, "天花板中心")
        val ceilEdge = sample(faces, SIZE, 2.3f, 1.2f, 2.3f, "天花板角落")
        assertEquals("天花板角落应为天花板材质（+Y 命中）", 255, ceilEdge[3])
        assertTrue(
            "天花板中心亮度 ${luminance(ceilCenter)} 应高于角落 ${luminance(ceilEdge)}",
            luminance(ceilCenter) > luminance(ceilEdge) * 1.15f
        )
        assertTrue(
            "天花板角落亮度 ${luminance(ceilEdge)} 不应偏暗（应 > 150）",
            luminance(ceilEdge) > 150f
        )
        assertTrue(
            "天花板角落应比墙面亮，实际 ${luminance(ceilEdge)} vs $wallLum",
            luminance(ceilEdge) > wallLum * 1.02f
        )
    }

    @Test
    fun skirtingAndCrownMoldingsAreDistinctFromCorkWall() {
        // 用 512 面扫描 -Z 墙中央列的行带：5m / 512 ≈ 9.8mm/像素，踢脚线（0.14m）约 14 行，
        // 高光与凹槽各约 1–2 行，避免在 128 面（约 39mm/像素）上因方向取整而错过细窄线脚。
        val size = 512
        val f = faces512
        val col = size / 2

        // -Z 面：dir=(-u,-v,-1) 命中 z=-2.5 时 py = -v * 2.5（默认 roomHalf=2.5）
        fun rowAtHeightAboveFloor(hAbove: Float): Int {
            val py = hAbove - 1.6f
            val v = -py / 2.5f
            return Math.round(((v + 1f) * 0.5f * size - 0.5f)).toInt().coerceIn(0, size - 1)
        }

        fun rowAtDistBelowCeiling(dCeil: Float): Int {
            val py = 1.2f - dCeil
            val v = -py / 2.5f
            return Math.round(((v + 1f) * 0.5f * size - 0.5f)).toInt().coerceIn(0, size - 1)
        }

        val wall = pixel(f, size, 5, col, rowAtHeightAboveFloor(0.9f))
        val wallLum = luminance(wall)
        assertTrue("参考点应为软木墙面暖色，实际 ${wall.contentToString()}", wall[0] > wall[1] && wall[1] > wall[2] && wallLum in 125f..185f)

        // 扫描踢脚线行带（距地板约 0.135m 到 0.005m）
        val skirtTopRow = rowAtHeightAboveFloor(0.135f)
        val skirtBottomRow = rowAtHeightAboveFloor(0.005f)
        var skirtMaxLum = -Float.MAX_VALUE
        var skirtMinLum = Float.MAX_VALUE
        var skirtMaxColor = IntArray(4)
        var skirtMinColor = IntArray(4)
        var skirtSum = 0f
        var skirtSumR = 0
        var skirtSumG = 0
        var skirtSumB = 0
        var skirtCount = 0
        for (row in skirtTopRow..skirtBottomRow) {
            val p = pixel(f, size, 5, col, row)
            assertEquals("踢脚线 row=$row alpha 应为 255", 255, p[3])
            assertTrue(
                "踢脚线 row=$row 应为暖深棕 R>G>B，实际 ${p.contentToString()}",
                p[0] > p[1] && p[1] > p[2]
            )
            val lum = luminance(p)
            if (lum > skirtMaxLum) { skirtMaxLum = lum; skirtMaxColor = p }
            if (lum < skirtMinLum) { skirtMinLum = lum; skirtMinColor = p }
            skirtSum += lum
            skirtSumR += p[0]
            skirtSumG += p[1]
            skirtSumB += p[2]
            skirtCount++
        }
        val skirtMean = skirtSum / skirtCount
        val skirtMeanColor = intArrayOf(skirtSumR / skirtCount, skirtSumG / skirtCount, skirtSumB / skirtCount)
        assertTrue("踢脚线行带应至少 10 行，实际 $skirtCount", skirtCount >= 10)
        assertTrue(
            "踢脚线平均颜色 ${skirtMeanColor.contentToString()} 应为暖深棕且 R>G>B",
            skirtMeanColor[0] > skirtMeanColor[1] && skirtMeanColor[1] > skirtMeanColor[2] && skirtMeanColor[0] < wall[0]
        )
        assertTrue(
            "踢脚线平均亮度 $skirtMean 应明显低于软木墙面 $wallLum（< 0.65x）",
            skirtMean < wallLum * 0.65f
        )
        assertTrue("踢脚线平均亮度 $skirtMean 不应死黑（> 35）", skirtMean > 35f)
        assertTrue(
            "踢脚线顶部倒角高光亮度 $skirtMaxLum（${skirtMaxColor.contentToString()}）应明显高于凹槽 $skirtMinLum（${skirtMinColor.contentToString()}）",
            skirtMaxLum > skirtMinLum + 25f
        )
        assertTrue("踢脚线高光不应过曝，实际 $skirtMaxLum", skirtMaxLum < 135f)
        assertTrue("踢脚线凹槽不应死黑，实际 $skirtMinLum", skirtMinLum > 25f)

        // 踢脚线上方（距地板约 0.22m）应回到软木墙面
        val aboveSkirt = pixel(f, size, 5, col, rowAtHeightAboveFloor(0.22f))
        assertTrue(
            "踢脚线上方应回到软木墙面暖色：${aboveSkirt.contentToString()} vs ${wall.contentToString()}",
            aboveSkirt[0] > aboveSkirt[1] && aboveSkirt[1] > aboveSkirt[2]
        )
        assertTrue(
            "踢脚线上方亮度 ${luminance(aboveSkirt)} 应接近软木墙面 $wallLum",
            luminance(aboveSkirt) > wallLum * 0.80f && luminance(aboveSkirt) < wallLum * 1.20f
        )

        // 扫描顶角线行带（距天花板约 0.085m 到 0.005m）；-Z 面上行号越小越靠近天花板
        val crownTopRow = rowAtDistBelowCeiling(0.005f)
        val crownBottomRow = rowAtDistBelowCeiling(0.085f)
        var crownMaxLum = -Float.MAX_VALUE
        var crownMinLum = Float.MAX_VALUE
        var crownMaxColor = IntArray(4)
        var crownMinColor = IntArray(4)
        var crownSum = 0f
        var crownCount = 0
        for (row in crownTopRow..crownBottomRow) {
            val p = pixel(f, size, 5, col, row)
            assertEquals("顶角线 row=$row alpha 应为 255", 255, p[3])
            assertTrue(
                "顶角线 row=$row 应为暖浅色 R>G>B，实际 ${p.contentToString()}",
                p[0] > p[1] && p[1] > p[2]
            )
            val lum = luminance(p)
            if (lum > crownMaxLum) { crownMaxLum = lum; crownMaxColor = p }
            if (lum < crownMinLum) { crownMinLum = lum; crownMinColor = p }
            crownSum += lum
            crownCount++
        }
        val crownMean = crownSum / crownCount
        assertTrue("顶角线行带应至少 7 行，实际 $crownCount", crownCount >= 7)
        assertTrue(
            "顶角线平均亮度 $crownMean 应明显高于软木墙面 $wallLum（> 1.08x）",
            crownMean > wallLum * 1.08f
        )
        assertTrue(
            "顶角线最亮处 $crownMaxLum（${crownMaxColor.contentToString()}）应亮于墙面，且不过曝（< 245）",
            crownMaxLum > wallLum * 1.10f && crownMaxLum < 245f
        )
        assertTrue(
            "顶角线最暗处 ${crownMinColor.contentToString()} 不应发黑（亮度 > 140），实际 $crownMinLum",
            crownMinLum > 140f
        )
        assertTrue("顶角线最亮像素不应有通道达到 255，实际 ${crownMaxColor.contentToString()}", maxChannel(crownMaxColor) < 255)
    }

    @Test
    fun boundaryDirectionsStayValidAndReasonable() {
        // 踢脚线 / 地板交界、墙角、顶角线 / 天花板交界等方向
        val dirs = listOf(
            Triple(0f, -1.65f, -2.5f),   // 斜向下前方，命中墙脚附近地板
            Triple(0f, -1.60f, -2.5f),   // 精确地板边缘方向
            Triple(0f, -1.50f, -2.5f),   // 踢脚线中部
            Triple(0f, -1.45f, -2.5f),   // 踢脚线顶部附近
            Triple(0f, 1.25f, -2.5f),    // 顶角线 / 天花板交界
            Triple(2.5f, -1.6f, 2.5f),   // 地板墙角
            Triple(2.5f, 1.2f, 2.5f),    // 天花板墙角
            Triple(-2.5f, 1.2f, -2.5f),  // 另一天花板墙角
            Triple(1.7f, 0.35f, 2.5f),   // +Z 墙中部
            Triple(2.5f, 0f, -1.2f),     // +X 墙中部
            Triple(-2.5f, -0.8f, 2.1f),  // -X 墙偏下
            Triple(0.001f, 0.001f, -1f)  // 极近中心
        )
        for ((dx, dy, dz) in dirs) {
            val c = sample(faces, SIZE, dx, dy, dz, "边界方向")
            assertEquals("($dx,$dy,$dz) alpha 应为 255", 255, c[3])
            for (ch in c) assertTrue("($dx,$dy,$dz) 通道 $ch 应在 0..255", ch in 0..255)
            val lum = luminance(c)
            assertTrue("($dx,$dy,$dz) 颜色 ${c.contentToString()} 不应死黑/过曝（lum=$lum）", lum in 25f..252f)
            assertFalse("($dx,$dy,$dz) 不应为纯黑", c[0] + c[1] + c[2] < 20)
            assertFalse("($dx,$dy,$dz) 不应为纯白", c[0] == 255 && c[1] == 255 && c[2] == 255)
        }

        // 地板 -> 墙脚边界的相邻方向：颜色可以有材质差异，但不应剧烈跳变（无 NaN/死黑）
        val floorNearWall = sample(faces, SIZE, 0f, -1.65f, -2.5f, "墙脚内侧地板")
        val skirt = sample(faces, SIZE, 0f, -1.55f, -2.5f, "墙脚踢脚线")
        val jump = abs(luminance(floorNearWall) - luminance(skirt))
        assertTrue(
            "墙脚处地板 ${floorNearWall.contentToString()} 与踢脚线 ${skirt.contentToString()} 亮度差 $jump 应合理（< 110）",
            jump < 110f
        )

        // 斜向下前方 (0,-1.65,-2.5) 与附近更靠地板 / 更靠墙的方向应平滑变化
        val near1 = sample(faces, SIZE, 0f, -1.66f, -2.5f, "地板-墙脚附近 1")
        val near2 = sample(faces, SIZE, 0f, -1.70f, -2.5f, "地板-墙脚附近 2")
        val diff = abs(luminance(near1) - luminance(near2))
        assertTrue("邻近地板方向亮度差 $diff 应平滑（< 25）", diff < 25f)
    }

    @Test
    fun sampleRejectsInvalidDirectionsAndInputs() {
        assertNull("零向量应返回 null", CorkEnvironment.sample(faces, SIZE, 0f, 0f, 0f))
        assertNull("NaN 分量应返回 null", CorkEnvironment.sample(faces, SIZE, Float.NaN, 0f, -1f))
        assertNull("+Infinity 应返回 null", CorkEnvironment.sample(faces, SIZE, Float.POSITIVE_INFINITY, 0f, 0f))
        assertNull("0,-Inf,0 应返回 null", CorkEnvironment.sample(faces, SIZE, 0f, Float.NEGATIVE_INFINITY, 0f))
        assertNull("面数不足应返回 null", CorkEnvironment.sample(Array(5) { faces[it] }, SIZE, 0f, 0f, -1f))
        assertNull("size<=0 应返回 null", CorkEnvironment.sample(faces, 0, 0f, 0f, -1f))
        assertNull("数据长度不足应返回 null", CorkEnvironment.sample(Array(6) { ByteArray(4) }, SIZE, 0f, 0f, -1f))
        // -0f 不等于零向量，方向有效
        assertNotNull("(-0f,-0f,-1f) 应有效", CorkEnvironment.sample(faces, SIZE, -0f, -0f, -1f))
    }

    @Test
    fun sampleTieBreaksTowardXThenYThenZ() {
        val size = SIZE
        // |x| == |y| == |z|：+X/-X 优先
        assertArrayEquals(
            "(1,1,1) 应选 +X 面并映射到 (row=0,col=0)",
            pixel(faces, size, 0, 0, 0),
            sample(faces, size, 1f, 1f, 1f, "对角 +X 优先")
        )
        assertArrayEquals(
            "(-1,1,1) 应选 -X 面并映射到 (row=0,col=size-1)",
            pixel(faces, size, 1, size - 1, 0),
            sample(faces, size, -1f, 1f, 1f, "对角 -X 优先")
        )
        // |y| == |z| > |x|：Y 优先
        assertArrayEquals(
            "(0,1,1) 应选 +Y 面并映射到 (row=size-1,col=size/2)",
            pixel(faces, size, 2, size / 2, size - 1),
            sample(faces, size, 0f, 1f, 1f, "对角 +Y 优先")
        )
        assertArrayEquals(
            "(0,-1,-1) 应选 -Y 面并映射到 (row=size-1,col=size/2)",
            pixel(faces, size, 3, size / 2, size - 1),
            sample(faces, size, 0f, -1f, -1f, "对角 -Y 优先")
        )
        // |x| == |z| > |y|：X 优先于 Z
        assertArrayEquals(
            "(1,0,-1) 应选 +X 面并映射到 (row=size/2,col=size-1)",
            pixel(faces, size, 0, size - 1, size / 2),
            sample(faces, size, 1f, 0f, -1f, "X 优先于 Z")
        )
    }

    @Test
    fun sizeScalingKeepsLayoutAndOppositeFacesConsistent() {
        // 非正方形不支持；不同分辨率下常量方向仍应落在对应材质上
        val small = CorkEnvironment.generate(64)
        for (fs in listOf(small, faces)) {
            val size = if (fs === small) 64 else SIZE
            val wall = sample(fs, size, 0f, 0f, -1f, "size=$size -Z 墙")
            val ceil = sample(fs, size, 0f, 1f, 0f, "size=$size 天花板")
            val floor = sample(fs, size, 0f, -1f, 0f, "size=$size 地板")
            assertTrue("size=$size 墙面应为暖色", wall[0] > wall[1] && wall[1] > wall[2])
            assertTrue("size=$size 天花板应比墙亮", luminance(ceil) > luminance(wall) * 1.15f)
            assertTrue("size=$size 地板应比墙暗", luminance(floor) < luminance(wall) * 0.85f)
        }
    }

    @Test
    fun generate128And1024PerformanceSmoke() {
        // 预热，排除类加载与解释执行阶段对冒烟的干扰
        CorkEnvironment.generate(32)
        val t0 = System.nanoTime()
        CorkEnvironment.generate(128)
        val ms = (System.nanoTime() - t0) / 1_000_000.0
        println("CorkEnvironment generate(128) took %.2f ms".format(ms))
        assertTrue("generate(128) 耗时 %.1f ms，应远小于 1 秒".format(ms), ms < 800.0)
    }

    @Test
    fun generate1024OptionalBenchmark() {
        // 仅观察 1024 耗时，不设硬断言（由 -Dcork.bench=true 启用，避免拖慢常规单测）
        if (System.getProperty("cork.bench") != "true") return
        CorkEnvironment.generate(64)
        val t0 = System.nanoTime()
        val big = CorkEnvironment.generate()
        val ms = (System.nanoTime() - t0) / 1_000_000.0
        println("CorkEnvironment generate(1024) took %.1f ms (%.2f s)".format(ms, ms / 1000.0))
        assertEquals(6, big.size)
        assertEquals(1024 * 1024 * 4, big[0].size)
    }

    companion object {
        private const val SIZE = 128
        private val faces: Array<ByteArray> by lazy { CorkEnvironment.generate(SIZE) }
        private val faces64: Array<ByteArray> by lazy { CorkEnvironment.generate(64) }
        /** 512 面用于检查踢脚线 / 顶角线等细窄线脚（5m / 512 ≈ 9.8mm 每像素）。 */
        private val faces512: Array<ByteArray> by lazy { CorkEnvironment.generate(512) }
    }
}
