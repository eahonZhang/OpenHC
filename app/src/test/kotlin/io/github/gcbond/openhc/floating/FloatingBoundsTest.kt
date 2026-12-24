package io.github.gcbond.openhc.floating

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** showmap 广播坐标解析：x/y 左上、w/h 右下（边界），宽高写法的兼容与整屏占位值过滤。 */
class FloatingBoundsTest {

    @Test
    fun diFenDesktopUsesRightBottomForWAndH() {
        // 高德协议原生写法：白色固定悬浮区 left=600, top=200, right=1800, bottom=900。
        val b = FloatingBounds.parse(mapOf("x" to 600, "y" to 200, "w" to 1800, "h" to 900))!!
        assertEquals(600, b.left)
        assertEquals(200, b.top)
        assertEquals(1800, b.right)
        assertEquals(900, b.bottom)
        assertEquals(1200, b.width)
        assertEquals(700, b.height)
    }

    @Test
    fun explicitWidthAndHeightTakePriority() {
        // CarDesktop 等调用方同时发 x/y/w/h 和 left/top/width/height，后者是明确的宽高。
        val b = FloatingBounds.parse(
            mapOf(
                "x" to 600, "y" to 200, "w" to 1200, "h" to 700,
                "left" to 600, "top" to 200, "width" to 1200, "height" to 700,
            ),
        )!!
        assertEquals(600, b.left)
        assertEquals(200, b.top)
        assertEquals(1800, b.right)
        assertEquals(900, b.bottom)
    }

    @Test
    fun explicitRightBottomSupported() {
        val b = FloatingBounds.parse(mapOf("x" to 600, "y" to 200, "right" to 1800, "bottom" to 900))!!
        assertEquals(1200, b.width)
        assertEquals(700, b.height)
        val b2 = FloatingBounds.parse(mapOf("left" to 600, "top" to 200, "right" to 1800, "bottom" to 900))!!
        assertEquals(b, b2)
    }

    @Test
    fun widthFallbackWhenBoundaryCannotHold() {
        // 写成宽高的发送方：x=1500、宽 300 不可能是右边界 300（小于左边界），按 x+w 兜底。
        val b = FloatingBounds.parse(mapOf("x" to 1500, "y" to 700, "w" to 300, "h" to 200))!!
        assertEquals(1800, b.right)
        assertEquals(900, b.bottom)
    }

    @Test
    fun fullScreenWidthHeightPlaceholderFallsBackToBoundary() {
        // 同时带整屏占位的 width/height 和真实的 x/y/w/h：跳过整屏候选，按边界取固定区。
        val b = FloatingBounds.parse(
            mapOf(
                "x" to 600, "y" to 200, "w" to 1800, "h" to 900,
                "left" to 600, "top" to 200, "width" to 1920, "height" to 1080,
            ),
            screenWidth = 1920,
            screenHeight = 1080,
        )!!
        assertEquals(600, b.left)
        assertEquals(200, b.top)
        assertEquals(1800, b.right)
        assertEquals(900, b.bottom)
    }

    @Test
    fun fullScreenOnlyCandidateIsDropped() {
        assertNull(
            FloatingBounds.parse(
                mapOf("x" to 0, "y" to 0, "w" to 1920, "h" to 1080),
                screenWidth = 1920,
                screenHeight = 1080,
            ),
        )
    }

    @Test
    fun boundaryIsPreferredWhenBothInterpretationsFitScreen() {
        // x=300,y=100,w=1300,h=700 在 1366x768 上既像右下边界也像宽高；按协议取边界。
        val b = FloatingBounds.parse(
            mapOf("x" to 300, "y" to 100, "w" to 1300, "h" to 700),
            screenWidth = 1366,
            screenHeight = 768,
        )!!
        assertEquals(1300, b.right)
        assertEquals(700, b.bottom)
    }

    @Test
    fun mixedWidthWithBoundaryHeightUsesBoundarySemantics() {
        val a = FloatingBounds.parse(mapOf("left" to 100, "top" to 100, "width" to 500, "h" to 400))!!
        assertEquals(100, a.left)
        assertEquals(100, a.top)
        assertEquals(600, a.right)
        assertEquals(400, a.bottom)

        val b = FloatingBounds.parse(mapOf("x" to 100, "y" to 100, "w" to 600, "height" to 300))!!
        assertEquals(a, b)
    }

    @Test
    fun onlyXYWHIsAmbiguousAndPrefersBoundary() {
        // 只有 x/y/w/h 且两种解释都落在屏幕内时无法区分，按高德协议优先边界。
        val b = FloatingBounds.parse(
            mapOf("x" to 600, "y" to 200, "w" to 800, "h" to 600),
            screenWidth = 1920,
            screenHeight = 1080,
        )!!
        assertEquals(800, b.right)
        assertEquals(600, b.bottom)
    }

    @Test
    fun stringValuesSupported() {
        val b = FloatingBounds.parse(mapOf("x" to "600", "y" to "200", "w" to "1800", "h" to "900"))!!
        assertEquals(1200, b.width)
        assertEquals(700, b.height)
    }

    @Test
    fun invalidOrMissingReturnsNull() {
        assertNull(FloatingBounds.parse(emptyMap()))
        assertNull(FloatingBounds.parse(mapOf("x" to 600, "y" to 200)))
        assertNull(FloatingBounds.parse(mapOf("x" to 600, "y" to 200, "w" to 0, "h" to 0)))
        assertNull(FloatingBounds.parse(mapOf("x" to 600, "y" to 200, "w" to -100, "h" to -50)))
    }
}
