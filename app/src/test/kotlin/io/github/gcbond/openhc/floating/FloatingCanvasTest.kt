package io.github.gcbond.openhc.floating

import io.github.gcbond.openhc.connection.DisplayPlan
import io.github.gcbond.openhc.connection.ResolutionChoice
import io.github.gcbond.openhc.connection.ScreenSpec
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 悬浮窗按迪粉固定框比例生成 HiCar 画布。 */
class FloatingCanvasTest {

    private val screen = ScreenSpec(width = 1920, height = 1080, densityDpi = 240, autoFps = 55)

    @Test
    fun nearSquareBoxProducesNearSquareCanvasWithDockRoom() {
        // 迪粉桌面的固定框约 610×635；裁掉 8.5% Dock 后剩下 1134*0.915=1037.6，和 610/635 ≈ 0.9606 一致。
        val spec = FloatingCanvas.specFor(610, 635, screen, 0.085f)!!
        assertEquals(1134, spec.width)
        assertEquals(1080, spec.height)
        assertEquals(0, spec.width % 2)
        assertEquals(0, spec.height % 2)
        assertEquals(610.0 / 635.0, spec.width * (1 - 0.085) / spec.height, 0.002)
    }

    @Test
    fun uncroppedCanvasMatchesBoxAspect() {
        // Dock 展开时不裁左侧：画布本身就要和框同比例（610/635 < 1，竖向略长的画布）。
        val spec = FloatingCanvas.specFor(610, 635, screen, 0f)!!
        assertEquals(0, spec.width % 2)
        assertEquals(0, spec.height % 2)
        assertEquals(610.0 / 635.0, spec.width.toDouble() / spec.height, 0.002)
    }

    @Test
    fun longBoxIsCappedAtScreenLongSide() {
        // 很宽的框：短边 1080 算出来的宽会超过 1920，压到 1920 并把高压下去。
        val spec = FloatingCanvas.specFor(1600, 700, screen, 0.085f)!!
        assertTrue(spec.width <= 1920 && spec.height <= 1080)
        assertEquals(0, spec.width % 2)
        assertEquals(0, spec.height % 2)
        assertEquals(1600.0 / 700.0, spec.width * (1 - 0.085) / spec.height, 0.004)
    }

    @Test
    fun cropFollowsUiScale() {
        // 界面大小缩小后 Dock 更窄，同一固定框对应的画布也略有不同。
        val full = FloatingCanvas.specFor(610, 635, screen, 0.085f)!!
        val small = FloatingCanvas.specFor(610, 635, screen, 0.085f * 0.65f)!!
        assertEquals(610.0 / 635.0, small.width * (1.0 - 0.085 * 0.65) / small.height, 0.002)
        assertTrue(full.width != small.width || full.height != small.height)
    }

    @Test
    fun invalidInputsReturnNull() {
        assertNull(FloatingCanvas.specFor(0, 635, screen, 0.085f))
        assertNull(FloatingCanvas.specFor(610, 635, ScreenSpec(0, 0, 240, 55), 0.085f))
    }

    @Test
    fun displayPlanUsesActiveFloatingCanvas() {
        FloatingCanvas.current = FloatingCanvas.specFor(610, 635, screen, 0.085f)
        try {
            val display = DisplayPlan.resolve(screen, ResolutionChoice.Auto, fpsSetting = 0)
            assertEquals(1134 to 1080, display.width to display.height)
            assertEquals(240, display.dpi, "近方形画布不放大，DPI 和原屏一致")
            assertTrue(abs(display.width.toDouble() / display.height - 1.05) < 0.01)
        } finally {
            FloatingCanvas.current = null
        }
        val restored = DisplayPlan.resolve(screen, ResolutionChoice.Auto, fpsSetting = 0)
        assertEquals(1920 to 1080, restored.width to restored.height)
    }
}
