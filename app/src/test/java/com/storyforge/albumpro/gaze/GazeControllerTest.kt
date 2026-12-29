package com.storyforge.albumpro.gaze

import com.storyforge.albumpro.layout.FocusLayout
import com.storyforge.albumpro.layout.PhotoRect
import com.storyforge.albumpro.layout.RoomSpec
import com.storyforge.albumpro.layout.WallLayout
import com.storyforge.albumpro.math.Vec3
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GazeControllerTest {
    private val eps = 1e-4f

    private fun assertVec(expected: Vec3, actual: Vec3, msg: String = "", tolerance: Float = 1e-4f) {
        assertEquals(msg + " x", expected.x, actual.x, tolerance)
        assertEquals(msg + " y", expected.y, actual.y, tolerance)
        assertEquals(msg + " z", expected.z, actual.z, tolerance)
    }

    /** 从眼位原点看向房间内 worldPoint 的相机基向量（right = forward × up，up = right × forward）。 */
    private fun cameraLookingAt(worldPoint: Vec3): Triple<Vec3, Vec3, Vec3> {
        val forward = worldPoint.normalized()
        val right = (forward cross Vec3.UP).normalized()
        val up = (right cross forward).normalized()
        return Triple(forward, right, up)
    }

    /** 正对某面墙中心的相机基向量。 */
    private fun facingWall(wall: Int): Triple<Vec3, Vec3, Vec3> =
        Triple(-RoomSpec.wallNormals[wall], RoomSpec.wallRights[wall], RoomSpec.wallUps[wall])

    private fun GazeController.lookAt(worldPoint: Vec3, dt: Float): GazeUpdate {
        val (forward, right, up) = cameraLookingAt(worldPoint)
        return update(forward, right, up, dt)
    }

    private fun cardCenter(rect: PhotoRect): Vec3 =
        RoomSpec.wallPoint(rect.wall, rect.u, rect.v, RoomSpec.CARD_OFFSET)

    private fun plaqueCenter(wall: Int, kind: PlaqueKind): Vec3 {
        val uCoord = if (kind == PlaqueKind.EXIT) RoomSpec.EXIT_U else RoomSpec.RECENTER_U
        return RoomSpec.wallPoint(wall, uCoord, RoomSpec.PLAQUE_CENTER_V, RoomSpec.PLAQUE_OFFSET)
    }

    private fun singlePhotoController(aspect: Float): Pair<GazeController, PhotoRect> {
        val rect = WallLayout.layout(listOf(aspect)).single()
        return GazeController(listOf(rect)) to rect
    }

    private fun backButtonCenter(panel: ZoomPanel): Vec3 =
        panel.origin + panel.right * panel.backCenterU + panel.up * panel.backCenterV

    @Test
    fun photoDwell_firesAtThreshold_andBuildsZoomPanel() {
        val (ctrl, rect) = singlePhotoController(1.5f)
        assertEquals(0, rect.wall)
        val (f, r, u) = facingWall(0)

        // 1.499s：不触发
        val first = ctrl.update(f, r, u, 1.499f)
        assertEquals(GazeTarget.Photo(0, 0), first.target)
        assertEquals(0, first.targetPhotoIndex)
        assertNull(first.firedAction)
        assertEquals(1.499f / 1.5f, first.progress, 1e-4f)
        assertTrue(first.progress < 1f)
        assertEquals(2.46f, first.hitDistance, eps)
        assertFalse(ctrl.isZoomed)
        assertNull(ctrl.zoomPanel)

        // 再 0.001s 恰好 1.5s：触发 OPEN_DETAIL
        val fired = ctrl.update(f, r, u, 0.001f)
        assertEquals(GazeTarget.Photo(0, 0), fired.target)
        assertEquals(0, fired.targetPhotoIndex)
        assertEquals(1f, fired.progress, 1e-5f)
        assertEquals(GazeAction.OPEN_DETAIL, fired.firedAction)
        assertEquals(2.46f, fired.hitDistance, eps)

        assertTrue(ctrl.isZoomed)
        val panel = ctrl.zoomPanel
        assertNotNull(panel)
        panel!!
        assertEquals(0, panel.photoIndex)
        // 全息展台：英雄照片中心 = forward * STAGE_DISTANCE + up * HERO_CENTER_UP
        assertVec(Vec3(0f, FocusLayout.HERO_CENTER_UP, -GazeController.ZOOM_DISTANCE), panel.origin, "origin")
        assertVec(Vec3(1f, 0f, 0f), panel.right, "right")
        assertVec(Vec3(0f, 1f, 0f), panel.up, "up")
        assertVec(Vec3(0f, 0f, 1f), panel.normal, "normal")
        // 1.5 宽高比：宽度顶满 0.86m，高度 = 0.86 / 1.5
        assertEquals(GazeController.ZOOM_MAX_PHOTO_WIDTH, panel.photoWidth, 1e-5f)
        assertEquals(GazeController.ZOOM_MAX_PHOTO_WIDTH / 1.5f, panel.photoHeight, eps)
        assertEquals(1.5f, panel.photoWidth / panel.photoHeight, 1e-4f)
        assertEquals(GazeController.ZOOM_MAX_PHOTO_WIDTH, panel.photoWidth, 1e-5f)
        assertTrue(panel.photoHeight <= GazeController.ZOOM_MAX_PHOTO_HEIGHT + 1e-5f)
        assertEquals(0f, panel.backCenterU, 1e-6f)
        // 返回按钮固定在展台下方 v = BACK_CENTER_V，不随英雄照片高度变化
        assertEquals(FocusLayout.BACK_CENTER_V, panel.backCenterV, eps)
        assertTrue(panel.backCenterV < 0f)
        val buttonTop = panel.backCenterV + panel.backHeight / 2f
        val photoBottom = -panel.photoHeight / 2f
        assertTrue("返回按钮应与英雄照片保持明显间距", photoBottom - buttonTop > 0.15f)
        assertEquals(GazeController.BACK_BUTTON_WIDTH, panel.backWidth, 1e-6f)
        assertEquals(GazeController.BACK_BUTTON_HEIGHT, panel.backHeight, 1e-6f)
    }

    @Test
    fun photoDwell_singleFrameAtThreshold_alsoFires() {
        val (ctrl, _) = singlePhotoController(1.5f)
        val (f, r, u) = facingWall(0)
        val upd = ctrl.update(f, r, u, 1.5f)
        assertEquals(GazeAction.OPEN_DETAIL, upd.firedAction)
        assertEquals(1f, upd.progress, 0f)
        assertTrue(ctrl.isZoomed)
    }

    @Test
    fun zoomState_centerDoesNotTriggerBackButton_andWallTargetsIgnored() {
        val (ctrl, _) = singlePhotoController(1.5f)
        val (f, r, u) = facingWall(0)
        assertEquals(GazeAction.OPEN_DETAIL, ctrl.update(f, r, u, 1.5f).firedAction)
        assertTrue(ctrl.isZoomed)
        val panel = ctrl.zoomPanel!!

        // 继续注视放大面板中心（视线正对 -Z）：不命中返回按钮、不触发、不累计
        for (i in 0 until 3) {
            val upd = ctrl.update(f, r, u, 1.0f)
            assertNull(upd.target)
            assertNull(upd.targetPhotoIndex)
            assertNull(upd.firedAction)
            assertEquals(0f, upd.progress, 1e-6f)
            assertEquals(GazeController.ZOOM_DISTANCE, upd.hitDistance, 1e-5f)
            assertTrue(ctrl.isZoomed)
            assertNotNull(ctrl.zoomPanel)
        }

        // 放大态下看向墙面牌位方向：牌不可命中，仍返回 ZOOM_DISTANCE
        val exitDir = plaqueCenter(0, PlaqueKind.EXIT).normalized()
        val right = (exitDir cross Vec3.UP).normalized()
        val up = (right cross exitDir).normalized()
        val plaqueLook = ctrl.update(exitDir, right, up, 2.0f)
        assertNull(plaqueLook.target)
        assertNull(plaqueLook.targetPhotoIndex)
        assertEquals(GazeController.ZOOM_DISTANCE, plaqueLook.hitDistance, 1e-5f)
        assertNull(plaqueLook.firedAction)
        assertTrue(ctrl.isZoomed)

        // 展台几何未被破坏
        assertEquals(panel, ctrl.zoomPanel)
        assertEquals(FocusLayout.BACK_CENTER_V, panel.backCenterV, eps)
    }

    @Test
    fun zoomBackButton_firesBackToWall_andClearsZoom() {
        val (ctrl, _) = singlePhotoController(1.5f)
        val (f, r, u) = facingWall(0)
        assertEquals(GazeAction.OPEN_DETAIL, ctrl.update(f, r, u, 1.5f).firedAction)
        val panel = ctrl.zoomPanel!!
        val bc = backButtonCenter(panel)
        val expectedDist = bc.length()
        assertTrue(expectedDist > GazeController.ZOOM_DISTANCE + 0.01f)

        // 1.0s：尚未触发
        val first = ctrl.lookAt(bc, 1.0f)
        assertEquals(GazeTarget.BackButton, first.target)
        assertNull(first.targetPhotoIndex)
        assertNull(first.firedAction)
        assertEquals(1.0f / 1.5f, first.progress, eps)
        assertEquals(expectedDist, first.hitDistance, eps)
        assertTrue(abs(first.hitDistance - GazeController.ZOOM_DISTANCE) > 0.01f)
        assertTrue(ctrl.isZoomed)

        // 1.499s：尚未触发
        val second = ctrl.lookAt(bc, 0.499f)
        assertEquals(GazeTarget.BackButton, second.target)
        assertNull(second.firedAction)
        assertEquals(1.499f / 1.5f, second.progress, eps)
        assertEquals(expectedDist, second.hitDistance, eps)

        // 到 1.5s：触发 BACK_TO_WALL 并清空放大状态
        val fired = ctrl.lookAt(bc, 0.001f)
        assertEquals(GazeAction.BACK_TO_WALL, fired.firedAction)
        assertEquals(GazeTarget.BackButton, fired.target)
        assertNull(fired.targetPhotoIndex)
        assertEquals(1f, fired.progress, 1e-5f)
        assertEquals(expectedDist, fired.hitDistance, eps)
        assertFalse(ctrl.isZoomed)
        assertNull(ctrl.zoomPanel)

        // 回到墙面态：先屏蔽回到墙面后第一眼仍停留的同一张照片，不累计进度，避免立刻又被放大
        val blocked = ctrl.update(f, r, u, 2.0f)
        assertEquals(GazeTarget.Photo(0, 0), blocked.target)
        assertEquals(0, blocked.targetPhotoIndex)
        assertEquals(0f, blocked.progress, 0f)
        assertNull(blocked.firedAction)
        assertEquals(2.46f, blocked.hitDistance, eps)
        assertFalse(ctrl.isZoomed)

        // 移开视线再回来看同一张照片：解除屏蔽，重新计时
        val blank = Vec3(0f, 0.6f, -1f).normalized()
        val blankRight = (blank cross Vec3.UP).normalized()
        val blankUp = (blankRight cross blank).normalized()
        val away = ctrl.update(blank, blankRight, blankUp, 0.5f)
        assertNull(away.target)
        val wallAgain = ctrl.update(f, r, u, 1.0f)
        assertEquals(GazeTarget.Photo(0, 0), wallAgain.target)
        assertEquals(0, wallAgain.targetPhotoIndex)
        assertEquals(1.0f / 1.5f, wallAgain.progress, eps)
        assertNull(wallAgain.firedAction)
        val reopened = ctrl.update(f, r, u, 0.5f)
        assertEquals(GazeAction.OPEN_DETAIL, reopened.firedAction)
        assertTrue(ctrl.isZoomed)
    }

    @Test
    fun closeZoom_clearsState_andIsNoOpWhenNotZoomed() {
        val (ctrl, _) = singlePhotoController(1.5f)
        val (f, r, u) = facingWall(0)

        // 未放大时 closeZoom 无副作用（不清墙面注视进度）
        val a1 = ctrl.update(f, r, u, 0.5f)
        assertEquals(0.5f / 1.5f, a1.progress, eps)
        ctrl.closeZoom()
        assertFalse(ctrl.isZoomed)
        assertNull(ctrl.zoomPanel)
        val a2 = ctrl.update(f, r, u, 0.5f)
        assertEquals(GazeTarget.Photo(0, 0), a2.target)
        assertEquals(1.0f / 1.5f, a2.progress, eps)
        assertNull(a2.firedAction)

        // 再 0.5s 触发放大
        val opened = ctrl.update(f, r, u, 0.5f)
        assertEquals(GazeAction.OPEN_DETAIL, opened.firedAction)
        val panel = ctrl.zoomPanel!!
        assertTrue(ctrl.isZoomed)

        // 放大态注视返回按钮 1.0s 后 closeZoom：清空进度与放大状态
        val partial = ctrl.lookAt(backButtonCenter(panel), 1.0f)
        assertEquals(GazeTarget.BackButton, partial.target)
        assertNull(partial.firedAction)
        assertEquals(1.0f / 1.5f, partial.progress, eps)

        ctrl.closeZoom()
        assertFalse(ctrl.isZoomed)
        assertNull(ctrl.zoomPanel)

        // 关闭放大后的第一张照片先被屏蔽，不能因停留原地 1.5s 立刻再次放大
        val afterBlocked = ctrl.update(f, r, u, 2.0f)
        assertEquals(GazeTarget.Photo(0, 0), afterBlocked.target)
        assertEquals(0, afterBlocked.targetPhotoIndex)
        assertEquals(0f, afterBlocked.progress, 0f)
        assertNull(afterBlocked.firedAction)
        assertFalse(ctrl.isZoomed)

        // 移开视线后重新计时
        val blank = Vec3(0f, 0.6f, -1f).normalized()
        val blankRight = (blank cross Vec3.UP).normalized()
        val blankUp = (blankRight cross blank).normalized()
        assertNull(ctrl.update(blank, blankRight, blankUp, 0.5f).target)
        val after = ctrl.update(f, r, u, 1.0f)
        assertEquals(GazeTarget.Photo(0, 0), after.target)
        assertEquals(1.0f / 1.5f, after.progress, eps)
        assertNull(after.firedAction)
        assertFalse(ctrl.isZoomed)
        val openedAgain = ctrl.update(f, r, u, 0.5f)
        assertEquals(GazeAction.OPEN_DETAIL, openedAgain.firedAction)
        assertTrue(ctrl.isZoomed)
    }

    @Test
    fun afterCloseZoom_otherPhotoOrLookingAwayRearmsBlockedPhoto() {
        // 8 张方形照片 → 墙 0 左右各一张
        val photos = WallLayout.layout(List(8) { 1f })
        assertEquals(0, photos[0].wall)
        assertEquals(0, photos[1].wall)
        val ctrl = GazeController(photos)

        // 放大 0 号照片后系统返回关闭（closeZoom）
        assertEquals(GazeAction.OPEN_DETAIL, ctrl.lookAt(cardCenter(photos[0]), 1.5f).firedAction)
        ctrl.closeZoom()

        // 仍看 0 号照片：高亮但不累计，不会被自动再次放大
        val blocked = ctrl.lookAt(cardCenter(photos[0]), 3.0f)
        assertEquals(GazeTarget.Photo(0, 0), blocked.target)
        assertEquals(0, blocked.targetPhotoIndex)
        assertEquals(0f, blocked.progress, 0f)
        assertNull(blocked.firedAction)
        assertFalse(ctrl.isZoomed)

        // 改看 1 号照片：解除屏蔽，1 号照片正常计时
        val other = ctrl.lookAt(cardCenter(photos[1]), 1.0f)
        assertEquals(GazeTarget.Photo(1, 0), other.target)
        assertEquals(1, other.targetPhotoIndex)
        assertEquals(1.0f / 1.5f, other.progress, eps)
        assertNull(other.firedAction)

        // 再回看 0 号照片：已解除屏蔽，从 0 重新计时并可再次放大
        val sameAgain = ctrl.lookAt(cardCenter(photos[0]), 1.0f)
        assertEquals(GazeTarget.Photo(0, 0), sameAgain.target)
        assertEquals(1.0f / 1.5f, sameAgain.progress, eps)
        assertNull(sameAgain.firedAction)
        val reopened = ctrl.lookAt(cardCenter(photos[0]), 0.5f)
        assertEquals(GazeAction.OPEN_DETAIL, reopened.firedAction)
        assertTrue(ctrl.isZoomed)

        // 从放大点返回按钮回到墙面后，同一照片同样先被屏蔽，移开视线后恢复
        val panel = ctrl.zoomPanel!!
        val bc = backButtonCenter(panel)
        assertNull(ctrl.lookAt(bc, 0.5f).firedAction)
        assertEquals(GazeAction.BACK_TO_WALL, ctrl.lookAt(bc, 1.0f).firedAction)
        assertFalse(ctrl.isZoomed)
        val blockedAgain = ctrl.lookAt(cardCenter(photos[0]), 2.0f)
        assertEquals(GazeTarget.Photo(0, 0), blockedAgain.target)
        assertEquals(0f, blockedAgain.progress, 0f)
        assertNull(blockedAgain.firedAction)
        val blank = Vec3(0f, 0.6f, -1f).normalized()
        val blankRight = (blank cross Vec3.UP).normalized()
        val blankUp = (blankRight cross blank).normalized()
        assertNull(ctrl.update(blank, blankRight, blankUp, 0.2f).target)
        val allowed = ctrl.lookAt(cardCenter(photos[0]), 1.0f)
        assertEquals(1.0f / 1.5f, allowed.progress, eps)
        assertNull(allowed.firedAction)
    }

    @Test
    fun lookAway_resetsProgress_andUsesWallNoTargetDistance() {
        val (ctrl, _) = singlePhotoController(1.5f)
        val (f, r, u) = facingWall(0)
        val p1 = ctrl.update(f, r, u, 1.0f)
        assertEquals(GazeTarget.Photo(0, 0), p1.target)
        assertEquals(1.0f / 1.5f, p1.progress, eps)
        assertNull(p1.firedAction)

        // 看向墙面空白处（安全区上方、牌位中间）
        val blank = Vec3(0f, 0.6f, -1f).normalized()
        val blankRight = (blank cross Vec3.UP).normalized()
        val blankUp = (blankRight cross blank).normalized()
        val away = ctrl.update(blank, blankRight, blankUp, 1.0f)
        assertNull(away.target)
        assertNull(away.targetPhotoIndex)
        assertNull(away.firedAction)
        assertEquals(0f, away.progress, 1e-6f)
        assertEquals(GazeController.NO_TARGET_DISTANCE_WALL, away.hitDistance, 1e-6f)
        assertFalse(ctrl.isZoomed)

        // 再看回照片：从 0 重新计时，不沿用之前的 1.0s
        val back = ctrl.update(f, r, u, 1.0f)
        assertEquals(GazeTarget.Photo(0, 0), back.target)
        assertEquals(1.0f / 1.5f, back.progress, eps)
        assertNull(back.firedAction)
        val fired = ctrl.update(f, r, u, 0.5f)
        assertEquals(GazeAction.OPEN_DETAIL, fired.firedAction)
    }

    @Test
    fun switchingTarget_resetsProgressInsteadOfCarryingOver() {
        // 8 张 aspect=1 → 每面墙 2 张：墙 0 的 0、1 号照片分列左右
        val photos = WallLayout.layout(List(8) { 1f })
        assertEquals(8, photos.size)
        assertEquals(0, photos[0].wall)
        assertEquals(0, photos[1].wall)
        assertTrue(abs(photos[0].u - photos[1].u) > 0.5f)
        val ctrl = GazeController(photos)

        val p0 = ctrl.lookAt(cardCenter(photos[0]), 1.0f)
        assertEquals(GazeTarget.Photo(0, 0), p0.target)
        assertEquals(0, p0.targetPhotoIndex)
        assertEquals(1.0f / 1.5f, p0.progress, eps)
        assertNull(p0.firedAction)

        // 换到 1 号照片：只累计本帧 dt，不沿用旧进度
        val p1 = ctrl.lookAt(cardCenter(photos[1]), 0.5f)
        assertEquals(GazeTarget.Photo(1, 0), p1.target)
        assertEquals(1, p1.targetPhotoIndex)
        assertEquals(0.5f / 1.5f, p1.progress, eps)
        assertNull(p1.firedAction)

        // 继续注视 1 号照片到 1.5s：触发第 1 号照片的 OPEN_DETAIL
        val fired = ctrl.lookAt(cardCenter(photos[1]), 1.0f)
        assertEquals(GazeTarget.Photo(1, 0), fired.target)
        assertEquals(1, fired.targetPhotoIndex)
        assertEquals(1f, fired.progress, 1e-5f)
        assertEquals(GazeAction.OPEN_DETAIL, fired.firedAction)
        assertEquals(1, ctrl.zoomPanel!!.photoIndex)

        // 在放大态下切换 target 同样不沿用旧进度（先空看、再看返回按钮）
        val panel = ctrl.zoomPanel!!
        val empty = ctrl.lookAt(panel.origin, 0.8f)
        assertNull(empty.target)
        val back = ctrl.lookAt(backButtonCenter(panel), 0.4f)
        assertEquals(GazeTarget.BackButton, back.target)
        assertEquals(0.4f / 1.5f, back.progress, eps)
        assertNull(back.firedAction)
    }

    @Test
    fun allWalls_plaquesAreHittable_andFireExitOrRecenter() {
        // 墙 0 中间放一张照片，验证牌位在任意朝向下均能正确命中
        val rect = WallLayout.layout(listOf(1.0f)).single()

        for (wall in 0 until 4) {
            for (kind in PlaqueKind.values()) {
                val ctrl = GazeController(listOf(rect))
                val world = plaqueCenter(wall, kind)
                val expectedDist = world.length()
                val expectedAction = if (kind == PlaqueKind.EXIT) GazeAction.EXIT else GazeAction.RECENTER

                val first = ctrl.lookAt(world, 0.2f)
                assertEquals("wall=" + wall + " kind=" + kind, GazeTarget.Plaque(wall, kind), first.target)
                assertNull(first.targetPhotoIndex)
                assertNull(first.firedAction)
                assertEquals(0.2f / 1.5f, first.progress, eps)
                assertEquals(expectedDist, first.hitDistance, eps)
                assertFalse(ctrl.isZoomed)
                assertNull(ctrl.zoomPanel)

                // 累计到 1.5s 触发对应动作，墙面态保持不变
                val fired = ctrl.lookAt(world, 1.3f)
                assertEquals(expectedAction, fired.firedAction)
                assertEquals(GazeTarget.Plaque(wall, kind), fired.target)
                assertNull(fired.targetPhotoIndex)
                assertEquals(1f, fired.progress, 1e-5f)
                assertEquals(expectedDist, fired.hitDistance, eps)
                assertFalse(ctrl.isZoomed)
                assertNull(ctrl.zoomPanel)

                // 触发后清零并重置上一帧 target：下一帧从 0 重新计时
                val again = ctrl.lookAt(world, 0.2f)
                assertEquals(GazeTarget.Plaque(wall, kind), again.target)
                assertNull(again.firedAction)
                assertEquals(0.2f / 1.5f, again.progress, eps)

                // 再次累计到 1.5s 可再次触发（牌不改变墙面状态）
                val refired = ctrl.lookAt(world, 1.3f)
                assertEquals(expectedAction, refired.firedAction)
                assertEquals(GazeTarget.Plaque(wall, kind), refired.target)
                assertNull(ctrl.zoomPanel)
            }
        }

        // 面向墙 0 中心时只命中照片，不会误命中牌
        val ctrl0 = GazeController(listOf(rect))
        val (f, r, u) = facingWall(0)
        val center = ctrl0.update(f, r, u, 0.1f)
        assertEquals(GazeTarget.Photo(0, 0), center.target)
        // 视线正对 -Z，命中照片平面上 (0,0,-2.46) 处，距离 = WALL_HALF - CARD_OFFSET
        assertEquals(RoomSpec.WALL_HALF - RoomSpec.CARD_OFFSET, center.hitDistance, eps)
    }

    @Test
    fun allWalls_facingStraightFindsWallLocalPlaquesWhenNoPhotos() {
        // 无照片时分别面向墙 0..3 的 EXIT 牌方向：精确瞄准该墙 EXIT 牌
        for (wall in 0 until 4) {
            val ctrl = GazeController(emptyList())
            val exitWorld = plaqueCenter(wall, PlaqueKind.EXIT)
            val upd = ctrl.lookAt(exitWorld, 0.1f)
            assertEquals("wall=" + wall, GazeTarget.Plaque(wall, PlaqueKind.EXIT), upd.target)
            assertEquals(exitWorld.length(), upd.hitDistance, eps)
            // 同一朝向的 RECENTER 牌也可命中
            val recenterUpd = GazeController(emptyList()).lookAt(plaqueCenter(wall, PlaqueKind.RECENTER), 0.1f)
            assertEquals(GazeTarget.Plaque(wall, PlaqueKind.RECENTER), recenterUpd.target)
        }
    }

    @Test
    fun hitTest_usesExactRectangleEdges_notJustCone() {
        val rect = WallLayout.layout(listOf(1.5f)).single() // 墙 0：2.25 x 1.5，中心 (0, -0.3)
        assertEquals(2.25f, rect.width, eps)
        assertEquals(1.5f, rect.height, eps)
        val ctrl = GazeController(listOf(rect))
        val halfW = rect.width / 2f
        val halfH = rect.height / 2f

        // 右边缘外 5mm：不命中
        val outsideRight = RoomSpec.wallPoint(0, rect.u + halfW + 0.005f, rect.v, RoomSpec.CARD_OFFSET)
        val miss = ctrl.lookAt(outsideRight, 0.5f)
        assertNull(miss.target)
        assertNull(miss.targetPhotoIndex)
        assertEquals(GazeController.NO_TARGET_DISTANCE_WALL, miss.hitDistance, 1e-6f)
        assertEquals(0f, miss.progress, 1e-6f)

        // 右边缘内 5mm：命中
        val insideRight = RoomSpec.wallPoint(0, rect.u + halfW - 0.005f, rect.v, RoomSpec.CARD_OFFSET)
        val hit = ctrl.lookAt(insideRight, 0.5f)
        assertEquals(GazeTarget.Photo(0, 0), hit.target)
        assertEquals(0, hit.targetPhotoIndex)
        assertEquals(insideRight.length(), hit.hitDistance, eps)

        // 上边缘外 5mm：不命中；上边缘内 5mm：命中
        val outsideTop = RoomSpec.wallPoint(0, rect.u, rect.v + halfH + 0.005f, RoomSpec.CARD_OFFSET)
        assertNull(ctrl.lookAt(outsideTop, 0.1f).target)
        val insideTop = RoomSpec.wallPoint(0, rect.u, rect.v + halfH - 0.005f, RoomSpec.CARD_OFFSET)
        val hitTop = ctrl.lookAt(insideTop, 0.1f)
        assertEquals(GazeTarget.Photo(0, 0), hitTop.target)
        assertEquals(insideTop.length(), hitTop.hitDistance, eps)
        assertNull(hitTop.firedAction)

        // 牌位边缘：EXIT 牌右边缘外 2cm 不命中，内 2cm 命中
        val exitOutside = RoomSpec.wallPoint(
            0, RoomSpec.EXIT_U + RoomSpec.PLAQUE_HALF_W + 0.02f, RoomSpec.PLAQUE_CENTER_V, RoomSpec.PLAQUE_OFFSET
        )
        assertNull(ctrl.lookAt(exitOutside, 0.1f).target)
        val exitInside = RoomSpec.wallPoint(
            0, RoomSpec.EXIT_U + RoomSpec.PLAQUE_HALF_W - 0.02f, RoomSpec.PLAQUE_CENTER_V, RoomSpec.PLAQUE_OFFSET
        )
        val exitHit = ctrl.lookAt(exitInside, 0.1f)
        assertEquals(GazeTarget.Plaque(0, PlaqueKind.EXIT), exitHit.target)
        assertEquals(exitInside.length(), exitHit.hitDistance, eps)
    }

    @Test
    fun emptyPhotos_noTarget_andRobustToDegenerateForward() {
        val ctrl = GazeController()
        assertTrue(ctrl.photos.isEmpty())
        val (f, r, u) = facingWall(0)
        val upd = ctrl.update(f, r, u, 5.0f)
        assertNull(upd.target)
        assertNull(upd.targetPhotoIndex)
        assertNull(upd.firedAction)
        assertEquals(0f, upd.progress, 0f)
        assertEquals(GazeController.NO_TARGET_DISTANCE_WALL, upd.hitDistance, 0f)
        assertFalse(ctrl.isZoomed)
        assertNull(ctrl.zoomPanel)

        // 看向天花板
        val upLook = ctrl.update(Vec3(0f, 1f, 0f), Vec3(1f, 0f, 0f), Vec3(0f, 0f, -1f), 1.0f)
        assertNull(upLook.target)
        assertEquals(GazeController.NO_TARGET_DISTANCE_WALL, upLook.hitDistance, 0f)
        assertEquals(0f, upLook.progress, 0f)

        // 零向量朝向：无目标且不崩溃
        val zero = ctrl.update(Vec3.ZERO, Vec3.ZERO, Vec3.ZERO, 1.0f)
        assertNull(zero.target)
        assertEquals(GazeController.NO_TARGET_DISTANCE_WALL, zero.hitDistance, 0f)
        assertEquals(0f, zero.progress, 0f)
    }

    @Test
    fun negativeDt_isTreatedAsZero() {
        val (ctrl, _) = singlePhotoController(1.5f)
        val (f, r, u) = facingWall(0)
        val first = ctrl.update(f, r, u, -3f)
        assertEquals(GazeTarget.Photo(0, 0), first.target)
        assertEquals(0f, first.progress, 1e-6f)
        assertNull(first.firedAction)

        val second = ctrl.update(f, r, u, 1.49f)
        assertEquals(1.49f / 1.5f, second.progress, eps)
        assertNull(second.firedAction)

        val third = ctrl.update(f, r, u, 0.01f)
        assertEquals(GazeAction.OPEN_DETAIL, third.firedAction)
        assertEquals(1f, third.progress, 1e-5f)
    }

    @Test
    fun setPhotos_clearsZoomAndDwellProgress() {
        val rectA = WallLayout.layout(listOf(1.5f)).single()
        val ctrl = GazeController(listOf(rectA))
        val (f, r, u) = facingWall(0)
        assertEquals(GazeAction.OPEN_DETAIL, ctrl.update(f, r, u, 1.5f).firedAction)
        assertTrue(ctrl.isZoomed)

        // 8 张 aspect=1 → 每面墙 2 张；墙 0 中心为空隙
        val newPhotos = WallLayout.layout(List(8) { 1f })
        assertEquals(8, newPhotos.size)
        ctrl.setPhotos(newPhotos)
        assertFalse(ctrl.isZoomed)
        assertNull(ctrl.zoomPanel)
        assertEquals(newPhotos, ctrl.photos)

        val center = ctrl.update(f, r, u, 1.0f)
        assertNull(center.target)
        assertNull(center.targetPhotoIndex)
        assertEquals(0f, center.progress, 1e-6f)
        assertEquals(GazeController.NO_TARGET_DISTANCE_WALL, center.hitDistance, 1e-6f)
        assertNull(center.firedAction)

        // 注视新照片 0：从 0 开始计时
        val u1 = ctrl.lookAt(cardCenter(newPhotos[0]), 1.0f)
        assertEquals(GazeTarget.Photo(0, 0), u1.target)
        assertEquals(0, u1.targetPhotoIndex)
        assertEquals(1.0f / 1.5f, u1.progress, eps)
        assertNull(u1.firedAction)

        // 墙面态下再次 setPhotos 也清空注视进度
        ctrl.setPhotos(newPhotos)
        val u2 = ctrl.lookAt(cardCenter(newPhotos[0]), 1.0f)
        assertEquals(GazeTarget.Photo(0, 0), u2.target)
        assertEquals(1.0f / 1.5f, u2.progress, eps)
        assertNull(u2.firedAction)

        // 替换为空列表也清空
        ctrl.setPhotos(emptyList())
        assertTrue(ctrl.photos.isEmpty())
        val empty = ctrl.update(f, r, u, 0.1f)
        assertNull(empty.target)
        assertEquals(GazeController.NO_TARGET_DISTANCE_WALL, empty.hitDistance, 1e-6f)
    }

    @Test
    fun zoomPanel_containsPhotoByAspect() {
        for (aspect in listOf(0.5f, 1.0f, 1.5f, 3.0f, 5.0f)) {
            val (ctrl, rect) = singlePhotoController(aspect)
            val (forward, _, _) = cameraLookingAt(cardCenter(rect))
            val opened = ctrl.lookAt(cardCenter(rect), 1.5f)
            assertEquals("aspect=" + aspect, GazeAction.OPEN_DETAIL, opened.firedAction)
            assertTrue(ctrl.isZoomed)
            val p = ctrl.zoomPanel!!
            assertEquals(0, p.photoIndex)
            assertTrue(p.photoWidth <= GazeController.ZOOM_MAX_PHOTO_WIDTH + 1e-5f)
            assertTrue(p.photoHeight <= GazeController.ZOOM_MAX_PHOTO_HEIGHT + 1e-5f)
            assertTrue(p.photoWidth > 0f && p.photoHeight > 0f)
            assertEquals("aspect ratio for " + aspect, aspect, p.photoWidth / p.photoHeight, 1e-3f * aspect)
            val hitsWidth = abs(p.photoWidth - GazeController.ZOOM_MAX_PHOTO_WIDTH) < 1e-5f
            val hitsHeight = abs(p.photoHeight - GazeController.ZOOM_MAX_PHOTO_HEIGHT) < 1e-5f
            assertTrue("one dimension should hit max for " + aspect, hitsWidth || hitsHeight)
            assertEquals(0f, p.backCenterU, 1e-6f)
            assertEquals(FocusLayout.BACK_CENTER_V, p.backCenterV, eps)
            assertEquals(GazeController.BACK_BUTTON_WIDTH, p.backWidth, 1e-6f)
            assertEquals(GazeController.BACK_BUTTON_HEIGHT, p.backHeight, 1e-6f)

            // origin 在视线上距眼位 ZOOM_DISTANCE，并上移 HERO_CENTER_UP；normal 朝向观察者；三轴正交
            assertVec(forward * GazeController.ZOOM_DISTANCE + p.up * FocusLayout.HERO_CENTER_UP, p.origin, "origin " + aspect)
            assertEquals(GazeController.ZOOM_DISTANCE, p.origin dot forward, eps)
            assertEquals(FocusLayout.HERO_CENTER_UP, p.origin dot p.up, eps)
            assertVec(-forward, p.normal, "normal " + aspect, 1e-3f)
            assertEquals(1f, p.right.length(), eps)
            assertEquals(1f, p.up.length(), eps)
            assertEquals(1f, p.normal.length(), eps)
            assertEquals(0f, p.right dot p.up, eps)
            assertEquals(0f, p.right dot p.normal, eps)
            assertEquals(0f, p.up dot p.normal, eps)
            assertVec((p.right cross p.up).normalized(), p.normal, "normal=right×up " + aspect)

            // 放大态继续沿原视线看面板中心：不命中返回按钮，hitDistance 回到 ZOOM_DISTANCE
            val centerAgain = ctrl.update(forward, p.right, p.up, 2.0f)
            assertNull(centerAgain.target)
            assertEquals(GazeController.ZOOM_DISTANCE, centerAgain.hitDistance, 1e-5f)
            assertEquals(0f, centerAgain.progress, 1e-6f)
            assertNull(centerAgain.firedAction)
        }
    }

    @Test
    fun resetDwell_clearsOnlyWallDwell_andKeepsZoomState() {
        val (ctrl, _) = singlePhotoController(1.5f)
        val (f, r, u) = facingWall(0)

        // 累计 1.0s 后重置：进度归零，不会在 0.5s 后就触发
        ctrl.update(f, r, u, 1.0f)
        ctrl.resetDwell()
        val after = ctrl.update(f, r, u, 0.2f)
        assertEquals(GazeTarget.Photo(0, 0), after.target)
        assertEquals(0.2f / 1.5f, after.progress, eps)
        assertNull(after.firedAction)
        assertFalse(ctrl.isZoomed)

        // 继续 1.3s 后触发全息展台
        val fired = ctrl.update(f, r, u, 1.3f)
        assertEquals(GazeAction.OPEN_DETAIL, fired.firedAction)
        assertTrue(ctrl.isZoomed)
        val panel = ctrl.zoomPanel!!

        // 展台态下 resetDwell 不清除展台、也不清除返回按钮的停留进度
        ctrl.lookAt(backButtonCenter(panel), 1.0f)
        ctrl.resetDwell()
        assertTrue(ctrl.isZoomed)
        assertNotNull(ctrl.zoomPanel)
        val partial = ctrl.lookAt(backButtonCenter(panel), 0.4f)
        assertEquals(GazeTarget.BackButton, partial.target)
        assertEquals(1.4f / 1.5f, partial.progress, eps)
        assertNull(partial.firedAction)
        val back = ctrl.lookAt(backButtonCenter(panel), 0.1f)
        assertEquals(GazeAction.BACK_TO_WALL, back.firedAction)
        assertFalse(ctrl.isZoomed)
    }
}
