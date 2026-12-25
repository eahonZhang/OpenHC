package io.github.gcbond.openhc.floating

import io.github.gcbond.openhc.connection.DisplayPlan
import io.github.gcbond.openhc.connection.ResolutionChoice
import io.github.gcbond.openhc.connection.ScreenSpec
import io.github.gcbond.openhc.projection.DockCrop
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 悬浮窗按迪粉固定框比例生成 HiCar 画布。 */
class FloatingCanvasTest {

    private val screen = ScreenSpec(width = 1920, height = 1080, densityDpi = 240, autoFps = 55)

    @Test
    fun dockHiddenBoxProducesCanvasWithDockRoom() {
        // 横向长方形示例框 1064×744（比例约 1.430）；Dock 收起时画布可见宽度 = 框比例 × 1080，再加 Dock 174px。
        val spec = FloatingCanvas.specFor(1064, 744, screen, 100, dockHidden = true)!!
        assertEquals(1718, spec.width)
        assertEquals(1080, spec.height)
        assertEquals(0, spec.width % 2)
        assertEquals(0, spec.height % 2)
        assertEquals(174f / 1718, spec.cropLeftFraction, 0.0001f)
        assertTrue(abs(spec.visibleAspect - 1064.0 / 744.0) < 0.002)
    }

    @Test
    fun uncroppedCanvasMatchesBoxAspect() {
        // Dock 展开时不裁左侧：画布本身就要和框同比例。
        val spec = FloatingCanvas.specFor(1064, 744, screen, 100, dockHidden = false)!!
        assertEquals(0, spec.width % 2)
        assertEquals(0, spec.height % 2)
        assertEquals(0f, spec.cropLeftFraction)
        assertEquals(1064.0 / 744.0, spec.width.toDouble() / spec.height, 0.002)
    }

    @Test
    fun longBoxIsCappedAtScreenLongSide() {
        // 很宽的框：按框比例算出的宽会超过 1920，压到 1920 并把高压下去；Dock 像素宽度不变。
        val spec = FloatingCanvas.specFor(1600, 700, screen, 100, dockHidden = true)!!
        assertTrue(spec.width <= 1920 && spec.height <= 1080)
        assertEquals(0, spec.width % 2)
        assertEquals(0, spec.height % 2)
        assertEquals(174f / 1920, spec.cropLeftFraction, 0.0001f)
        assertTrue(abs(spec.visibleAspect - 1600.0 / 700.0) < 0.004)
    }

    @Test
    fun cropFollowsUiScale() {
        // 界面大小缩小后声明 DPI 变低，Dock 像素宽度按同一比例变窄，同一固定框对应的画布也略有不同。
        val full = FloatingCanvas.specFor(1064, 744, screen, 100, dockHidden = true)!!
        val small = FloatingCanvas.specFor(1064, 744, screen, 65, dockHidden = true)!!
        assertTrue(full.width != small.width)
        assertTrue(abs(full.visibleAspect - 1064.0 / 744.0) < 0.002)
        assertTrue(abs(small.visibleAspect - 1064.0 / 744.0) < 0.002)
        assertEquals(116f * 156 / 160, DockCrop.dockPixels(small.width, small.height, screen, 65), 0.05f)
    }

    @Test
    fun narrowCanvasCropsMorePercentageSoDockStillHidden() {
        // 关键回归：画布从 1920 变窄到 1718 后，Dock 像素宽度不变，裁剪比例必须变大，不能只裁 8.5%（那样会露右边框）。
        val narrow = FloatingCanvas.specFor(1064, 744, screen, 100, dockHidden = true)!!
        assertEquals(1718, narrow.width)
        assertEquals(174f / narrow.width, narrow.cropLeftFraction, 0.0002f)
        assertTrue(narrow.cropLeftFraction > 0.09f)
    }

    @Test
    fun invalidInputsReturnNull() {
        assertNull(FloatingCanvas.specFor(0, 744, screen, 100, dockHidden = true))
        assertNull(FloatingCanvas.specFor(1064, 744, ScreenSpec(0, 0, 240, 55), 100, dockHidden = true))
        assertNull(FloatingCanvas.specFor(1064, 744, screen, 0, dockHidden = true))
    }

    @Test
    fun displayPlanOnlyUsesFloatingCanvasWhenExplicitlyPassed() {
        val spec = FloatingCanvas.specFor(1064, 744, screen, 100, dockHidden = true)!!
        FloatingCanvas.current = spec
        try {
            val display = DisplayPlan.resolve(
                screen,
                ResolutionChoice.Auto,
                fpsSetting = 0,
                canvasOverride = ResolutionChoice.Fixed(spec.width, spec.height),
            )
            assertEquals(1718 to 1080, display.width to display.height)
            assertEquals(240, display.dpi, "画布高和屏幕一致，DPI 不被拉伸，保持原屏值")
            // 声明画布含左侧待裁剪的 Dock；裁掉后可见区比例才等于固定框。
            val shownAspect = display.width * (1 - spec.cropLeftFraction) / display.height
            assertTrue(abs(shownAspect - 1064.0 / 744.0) < 0.01)

            // 全局的 FloatingCanvas.current 不能影响没显式传覆盖的画布（有线连接走这里）。
            val untouched = DisplayPlan.resolve(screen, ResolutionChoice.Auto, fpsSetting = 0)
            assertEquals(1920 to 1080, untouched.width to untouched.height)
        } finally {
            FloatingCanvas.current = null
        }
        val restored = DisplayPlan.resolve(screen, ResolutionChoice.Auto, fpsSetting = 0)
        assertEquals(1920 to 1080, restored.width to restored.height)
    }
}
