package io.github.gcbond.openhc.platform.media

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class VideoViewportTest {

    @Test
    fun exactFitHasNoBars() {
        val vp = VideoViewport(1920, 1080, 1920, 1080)
        assertEquals(listOf(0, 0, 1920, 1080), listOf(vp.left, vp.top, vp.width, vp.height))
        assertEquals(0, vp.videoX(0f))
        assertEquals(1919, vp.videoX(1919.9f))
        assertEquals(540, vp.videoY(540.5f))
    }

    @Test
    fun widerVideoGetsBarsTopAndBottom() {
        // 1920×720 的宽屏画面放进 1920×1080：上下各 180 像素黑边。
        val vp = VideoViewport(1920, 1080, 1920, 720)
        assertEquals(listOf(0, 180, 1920, 720), listOf(vp.left, vp.top, vp.width, vp.height))
        assertEquals(0, vp.videoY(180f))
        assertEquals(719, vp.videoY(899.9f))
        assertEquals(0f, vp.distanceOutside(960f, 500f))
        assertEquals(30f, vp.distanceOutside(960f, 150f))
        assertEquals(20f, vp.distanceOutside(960f, 920f))
    }

    @Test
    fun tallerVideoGetsBarsLeftAndRight() {
        // 竖屏 1080×2340 放进 1920×1080：高度占满，宽度按比例四舍五入成 498。
        val vp = VideoViewport(1920, 1080, 1080, 2340)
        assertEquals(1080, vp.height)
        assertEquals(498, vp.width)
        assertEquals((1920 - 498) / 2, vp.left)
        assertEquals(0, vp.top)
        assertEquals(0, vp.videoX(vp.left.toFloat()))
        assertEquals(1079, vp.videoX(vp.right - 0.01f))
        assertEquals(2339, vp.videoY(1079.99f))
    }

    @Test
    fun scalesUpSmallVideoAndMapsBackToPixels() {
        // 320×180 放大 6 倍铺满 1920×1080：视图上 6 个像素对应视频 1 个像素。
        val vp = VideoViewport(1920, 1080, 320, 180)
        assertEquals(listOf(0, 0, 1920, 1080), listOf(vp.left, vp.top, vp.width, vp.height))
        assertEquals(0, vp.videoX(5.99f))
        assertEquals(1, vp.videoX(6f))
        assertEquals(160, vp.videoX(960f))
        assertEquals(90, vp.videoY(540f))
    }

    @Test
    fun clampsOutsidePointsToEdgePixels() {
        val vp = VideoViewport(1920, 1080, 1080, 1080)
        assertEquals(420, vp.left)
        assertEquals(0, vp.videoX(0f), "左边黑边钳到第 0 列")
        assertEquals(1079, vp.videoX(1919f), "右边黑边钳到最后一列")
        assertEquals(0, vp.videoY(-50f))
        assertEquals(1079, vp.videoY(5000f))
        assertEquals(0, vp.videoX(Float.NaN))
        assertEquals(50f, vp.distanceOutside(370f, 500f))
        assertEquals(5f, vp.distanceOutside(417f, -4f), "角上按直线距离：3-4-5")
    }

    @Test
    fun hideDockCropsLeftAndStretchesToFillView() {
        // 1920×720 隐藏 8% 左侧 Dock：可见列从 153 开始，剩下 1767 列横向拉伸铺满 1920 宽。
        val vp = VideoViewport(1920, 720, 1920, 720, cropLeftFraction = 0.08f, stretch = true)
        assertEquals(153, vp.sourceLeft)
        assertEquals(listOf(0, 0, 1920, 720), listOf(vp.left, vp.top, vp.width, vp.height))
        assertEquals(153, vp.videoX(0f), "隐藏 Dock 后视图最左对应视频第 153 列")
        assertEquals(1919, vp.videoX(1919f))
        assertEquals(1036, vp.videoX(960f))
        // 显示完整帧的 Surface 往左超出一截（多出被裁掉的 8%），宽度按同一比例放大。
        assertEquals(-166, vp.surfaceLeft)
        assertEquals(2086, vp.surfaceWidth)
    }

    @Test
    fun hideDockWithoutStretchFitsCroppedAspect() {
        val vp = VideoViewport(1920, 1080, 1920, 720, cropLeftFraction = 0.08f, stretch = false)
        assertEquals(153, vp.sourceLeft)
        assertEquals(1920, vp.width)
        assertEquals(782, vp.height, "裁掉左边后画面更宽，等比放进 16:9 视图宽度占满、上下黑边更大")
    }

    @Test
    fun hiddenDockInTallFloatingBoxScalesProportionally() {
        // 悬浮窗固定区域接近方形（600×730）时不能把 16:9 画面压扁：隐藏 Dock 后等比缩放，上下留黑边。
        val vp = VideoViewport(600, 730, 1920, 1080, cropLeftFraction = 0.085f, stretch = false)
        assertEquals(163, vp.sourceLeft)
        assertEquals(listOf(0, 180, 600, 369), listOf(vp.left, vp.top, vp.width, vp.height))
        assertEquals(163, vp.videoX(0f))
        assertEquals(1919, vp.videoX(599.99f))
        assertEquals(-56, vp.surfaceLeft)
        assertEquals(656, vp.surfaceWidth)
    }

    @Test
    fun stretchFillsViewWithoutCrop() {
        // stretch=true 时整幅拉伸铺满视图，不裁切（全屏页隐藏 Dock 后的拉伸也走这条路径）。
        val vp = VideoViewport(1592, 1080, 1766, 1080, stretch = true)
        assertEquals(listOf(0, 0, 1592, 1080), listOf(vp.left, vp.top, vp.width, vp.height))
        assertEquals(0, vp.videoX(0f))
        assertEquals(1765, vp.videoX(1591.99f))
        assertEquals(0, vp.videoY(0f))
        assertEquals(1079, vp.videoY(1079.99f))
    }

    @Test
    fun dockOverlaySitsOverContentLeftEdgeAndMapsTouches() {
        // 悬浮窗：页面取裁掉左侧 Dock 的内容等比显示；Dock 改成浮层叠在页面左边缘。
        val vp = VideoViewport(
            1341,
            909,
            1766,
            1080,
            cropLeftFraction = 174f / 1766f,
            stretch = false,
            dockOverlay = true,
        )
        assertEquals(174, vp.sourceLeft)
        assertEquals(0, vp.left)
        assertEquals(1340, vp.width, "内容 1592x1080 等比放进 1341x909，宽度取整 1340")
        assertEquals(909, vp.height)
        assertEquals(174f / 1592f * vp.width, vp.dockOverlayWidth, 0.01f)

        // 浮层里：按 Dock 原始列换算（0 起）。
        assertEquals(0, vp.videoX(0f))
        assertEquals(87, vp.videoX(vp.dockOverlayWidth / 2f))
        assertEquals(173, vp.videoX(vp.dockOverlayWidth - 0.01f))

        // 浮层右边：回到内容列（内容本身从 sourceLeft 开始，浮层盖住的就是内容最左这一截）。
        assertEquals((vp.sourceLeft * 2).toDouble(), vp.videoX(vp.dockOverlayWidth + 1f).toDouble(), 1.0)
        assertEquals(1765, vp.videoX(vp.width - 0.01f))
    }

    @Test
    fun dockOverlayHiddenKeepsOldContentMapping() {
        // 不显示浮层时和普通裁掉 Dock 的页面完全一样，没有浮层宽度。
        val shown = VideoViewport(1341, 909, 1766, 1080, cropLeftFraction = 174f / 1766f, dockOverlay = true)
        val hidden = VideoViewport(1341, 909, 1766, 1080, cropLeftFraction = 174f / 1766f, dockOverlay = false)
        assertEquals(0f, hidden.dockOverlayWidth)
        assertEquals(174, hidden.videoX(0f))
        assertEquals(shown.left, hidden.left)
        assertEquals(shown.top, hidden.top)
        assertEquals(shown.width, hidden.width)
        assertEquals(shown.height, hidden.height)
        assertEquals(shown.videoX(shown.width - 0.01f), hidden.videoX(hidden.width - 0.01f))
    }

    @Test
    fun dockOverlayWithNoDockHasZeroWidth() {
        val vp = VideoViewport(1341, 909, 1766, 1080, dockOverlay = true)
        assertEquals(0f, vp.dockOverlayWidth)
        assertEquals(0, vp.videoX(0f))
    }

    @Test
    fun equalityDependsOnInputsOnly() {
        assertEquals(VideoViewport(800, 480, 1280, 720), VideoViewport(800, 480, 1280, 720))
        assertFailsWith<IllegalArgumentException> { VideoViewport(0, 480, 1280, 720) }
        assertFailsWith<IllegalArgumentException> { VideoViewport(800, 480, 1280, 0) }
    }
}
