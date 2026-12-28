package io.github.gcbond.openhc.projection

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * 占位快照的摆放：普通等比显示按 [VideoViewport] 居中，画布重连过渡期填满裁剪；
 * 两种情况下 Dock 浮层都必须贴着内容区左边缘，和内容区同一缩放、同一高度。
 */
class SnapshotLayoutTest {

    private val fullCanvasCrop = 174f / 1920f
    private val floatingCanvasCrop = 174f / 1766f

    private fun assertBox(expected: SnapshotLayout.Box, actual: SnapshotLayout.Box, tolerance: Float = 0.01f) {
        assertEquals(expected.left, actual.left, tolerance, "left")
        assertEquals(expected.top, actual.top, tolerance, "top")
        assertEquals(expected.right, actual.right, tolerance, "right")
        assertEquals(expected.bottom, actual.bottom, tolerance, "bottom")
    }

    @Test
    fun normalModeCentersContentAndPutsDockOnItsLeftEdge() {
        // 全屏快照 1920x1080（裁掉 174px Dock）放进 1341x909 悬浮框：内容等比居中，上下各 40px 黑边。
        val p = SnapshotLayout.place(
            viewWidth = 1341,
            viewHeight = 909,
            bitmapWidth = 1920,
            bitmapHeight = 1080,
            cropLeftFraction = fullCanvasCrop,
            showDock = true,
            fill = false,
        )
        assertNotNull(p)
        assertBox(SnapshotLayout.Box(174f, 0f, 1920f, 1080f), p.contentSource)
        assertBox(SnapshotLayout.Box(0f, 40f, 1341f, 869f), p.contentDest)
        assertBox(SnapshotLayout.Box(0f, 0f, 174f, 1080f), assertNotNull(p.dockSource))
        assertBox(SnapshotLayout.Box(0f, 40f, 1341f * 174f / 1746f, 869f), assertNotNull(p.dockDest))
    }

    @Test
    fun fillModeKeepsDockGroundedToCropContentLeftEdge() {
        // 首次悬浮过渡期：全屏快照比例 1.617 和悬浮框 1.475 对不上，填满高度、左右各裁约 64px。
        // Dock 浮层必须跟着内容区一起左移（旧实现贴视图左缘画，位置错了）。
        val p = SnapshotLayout.place(
            viewWidth = 1341,
            viewHeight = 909,
            bitmapWidth = 1920,
            bitmapHeight = 1080,
            cropLeftFraction = fullCanvasCrop,
            showDock = true,
            fill = true,
        )
        assertNotNull(p)
        val scale = 909f / 1080f
        val left = (1341f - 1746f * scale) / 2f
        val content = p.contentDest
        val dock = assertNotNull(p.dockDest)
        assertEquals(left, content.left, 0.01f)
        assertEquals(0f, content.top, 0.01f)
        assertEquals(1746f * scale, content.width, 0.01f)
        assertEquals(909f, content.height, 0.01f)
        assertBox(SnapshotLayout.Box(0f, 0f, 174f, 1080f), assertNotNull(p.dockSource))
        assertBox(SnapshotLayout.Box(left, 0f, left + 174f * scale, 909f), dock)
        assertEquals(content.left, dock.left, 0.01f, "浮层左缘和内容区左缘对齐")
        assertEquals(content.top, dock.top, 0.01f, "浮层顶部和内容区顶部对齐")
        assertEquals(content.bottom, dock.bottom, 0.01f, "浮层高度和内容区一致")
    }

    @Test
    fun fillModeWithWidthLimitedContentStillAlignsDockWithContent() {
        // 框比内容更宽扁：宽度占满，上下各裁一截；浮层仍贴着内容区左上角、与内容区同高。
        val p = SnapshotLayout.place(
            viewWidth = 1341,
            viewHeight = 500,
            bitmapWidth = 1920,
            bitmapHeight = 1080,
            cropLeftFraction = fullCanvasCrop,
            showDock = true,
            fill = true,
        )
        assertNotNull(p)
        val scale = 1341f / 1746f
        val top = (500f - 1080f * scale) / 2f
        val content = p.contentDest
        val dock = assertNotNull(p.dockDest)
        assertEquals(0f, content.left, 0.01f)
        assertEquals(top, content.top, 0.01f)
        assertEquals(1341f, content.width, 0.01f)
        assertEquals(1080f * scale, content.height, 0.01f)
        assertBox(SnapshotLayout.Box(0f, top, 174f * scale, top + 1080f * scale), dock)
    }

    @Test
    fun fillModeWithNewFloatingCanvasFillsTheBox() {
        // 重连后的新悬浮画布 1766x1080：比例和框一致，填满裁剪时左右基本不裁、高度占满。
        val p = SnapshotLayout.place(
            viewWidth = 1341,
            viewHeight = 909,
            bitmapWidth = 1766,
            bitmapHeight = 1080,
            cropLeftFraction = floatingCanvasCrop,
            showDock = true,
            fill = true,
        )
        assertNotNull(p)
        val scale = 1341f / 1592f
        val top = (909f - 1080f * scale) / 2f
        val content = p.contentDest
        val dock = assertNotNull(p.dockDest)
        assertEquals(0f, content.left, 0.01f)
        assertEquals(1341f, content.width, 0.01f)
        assertEquals(top, content.top, 0.01f)
        assertBox(SnapshotLayout.Box(0f, top, 174f * scale, top + 1080f * scale), dock)
    }

    @Test
    fun noDockOverlayWhenHiddenOrNoCrop() {
        val hidden = SnapshotLayout.place(1341, 909, 1920, 1080, fullCanvasCrop, showDock = false, fill = true)
        assertNotNull(hidden)
        assertNull(hidden.dockSource)
        assertNull(hidden.dockDest)
        assertNotNull(hidden.contentDest)

        val noCrop = SnapshotLayout.place(1341, 909, 1920, 1080, cropLeftFraction = 0f, showDock = true, fill = false)
        assertNotNull(noCrop)
        assertNull(noCrop.dockSource)
        assertNull(noCrop.dockDest)
        assertEquals(0f, noCrop.contentSource.left, 0.01f)
    }

    @Test
    fun invalidSizesReturnNull() {
        assertNull(SnapshotLayout.place(0, 909, 1920, 1080, fullCanvasCrop))
        assertNull(SnapshotLayout.place(1341, 0, 1920, 1080, fullCanvasCrop))
        assertNull(SnapshotLayout.place(1341, 909, 0, 1080, fullCanvasCrop))
        assertNull(SnapshotLayout.place(1341, 909, 1920, 0, fullCanvasCrop))
    }
}
