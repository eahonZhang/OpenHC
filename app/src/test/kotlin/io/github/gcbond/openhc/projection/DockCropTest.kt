package io.github.gcbond.openhc.projection

import io.github.gcbond.openhc.connection.ScreenSpec
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Dock 栏像素宽度按声明 DPI 和固定 dp 算，不随画布宽度百分比变化。 */
class DockCropTest {

    private val screen = ScreenSpec(width = 1920, height = 1080, densityDpi = 240, autoFps = 55)

    @Test
    fun fullScreenDockWidthIsFixedDp() {
        // 界面大小 100%，density 1.5：116dp = 174px；之前 8.5% 只有 163px，右边框还露一点。
        assertEquals(174f, DockCrop.dockPixels(1920, 1080, screen, 100), 0.01f)
        assertEquals(174f / 1920, DockCrop.fraction(1920, 1080, screen, 100), 0.0001f)
        assertTrue(DockCrop.dockPixels(1920, 1080, screen, 100) > 163f)
    }

    @Test
    fun narrowFloatingCanvasCropsSamePixelsWithLargerFraction() {
        val fullFrac = DockCrop.fraction(1920, 1080, screen, 100)
        val narrowFrac = DockCrop.fraction(1740, 1080, screen, 100)
        assertEquals(174f, DockCrop.dockPixels(1740, 1080, screen, 100), 0.01f)
        assertTrue(narrowFrac > fullFrac)
        assertEquals(174, (1740 * narrowFrac).roundToInt())
    }

    @Test
    fun uiScaleShrinksDockPixels() {
        assertEquals(174f * 0.85f, DockCrop.dockPixels(1920, 1080, screen, 85), 1f)
        assertEquals(174f * 0.65f, DockCrop.dockPixels(1920, 1080, screen, 65), 1f)
    }

    @Test
    fun otherScreenDensityUsesSameDpWidth() {
        // 1280×720@160：density 1.0，116dp = 116px。
        val small = ScreenSpec(width = 1280, height = 720, densityDpi = 160, autoFps = 60)
        assertEquals(116f, DockCrop.dockPixels(1280, 720, small, 100), 0.01f)
    }

    @Test
    fun invalidInputsReturnZero() {
        assertEquals(0f, DockCrop.dockPixels(0, 1080, screen, 100))
        assertEquals(0f, DockCrop.dockPixels(1920, 1080, screen, 0))
        assertEquals(0f, DockCrop.fraction(0, 1080, screen, 100))
    }
}
