package io.github.gcbond.openhc.floating

import io.github.gcbond.openhc.connection.ScreenSpec
import io.github.gcbond.openhc.floating.FloatingCanvasBase.Base
import io.github.gcbond.openhc.floating.FloatingDockDisplay.Display
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * 悬浮窗画布基准与 Dock 切换显示：
 * 基准只在进入悬浮窗/几何变化时按当时的 Dock 状态定一次，窗内切 Dock 不再改画布、不触发重连。
 */
class FloatingDockCanvasTest {

    private val screen = ScreenSpec(width = 1920, height = 1080, densityDpi = 240, autoFps = 55)

    @Test
    fun dockToggleWithinSameBoxKeepsOriginalCanvasBase() {
        val key = FloatingCanvasBase.geometryKey(1064, 744, screen, 100)
        // 进入悬浮窗时 Dock 收起：以收起状态算基准画布。
        val entered = FloatingCanvasBase.resolve(null, key, dockHidden = true)
        assertEquals(Base(key, true), entered)
        // 窗内展开 Dock：几何没变，继续沿用进入时的基准，不换画布、不重连。
        assertEquals(entered, FloatingCanvasBase.resolve(entered, key, dockHidden = false))
        // 再收起也一样。
        assertEquals(entered, FloatingCanvasBase.resolve(entered, key, dockHidden = true))
    }

    @Test
    fun geometryChangeRechoosesBaseWithCurrentDock() {
        val oldKey = FloatingCanvasBase.geometryKey(1064, 744, screen, 100)
        val entered = FloatingCanvasBase.resolve(null, oldKey, dockHidden = true)

        // 固定框尺寸变了：按当前 Dock 状态重新定基准，准备按新框重排。
        val newBoxKey = FloatingCanvasBase.geometryKey(1600, 700, screen, 100)
        assertEquals(Base(newBoxKey, false), FloatingCanvasBase.resolve(entered, newBoxKey, dockHidden = false))

        // 屏幕/界面大小变了也算几何变化。
        val scaledKey = FloatingCanvasBase.geometryKey(1064, 744, screen, 85)
        assertNotEquals(oldKey, scaledKey)
        assertEquals(Base(scaledKey, false), FloatingCanvasBase.resolve(entered, scaledKey, dockHidden = false))
    }

    @Test
    fun matchedCanvasStretchesToFillInBothDockStates() {
        // 基准画布和框比例匹配：收起走裁剪+拉伸，展开走整幅拉伸；两种切换都即时生效，不重连。
        assertEquals(Display(hideDock = true, stretchDockCrop = true, stretchFullFrame = true), FloatingDockDisplay.decide(dockHidden = true, canvasMatched = true))
        assertEquals(Display(hideDock = false, stretchDockCrop = true, stretchFullFrame = true), FloatingDockDisplay.decide(dockHidden = false, canvasMatched = true))
    }

    @Test
    fun unmatchedCanvasFallsBackToProportionalWithoutStretch() {
        // 重连失败/比例对不上时保持等比显示，留黑边但不把画面压变形。
        assertEquals(Display(hideDock = true, stretchDockCrop = false, stretchFullFrame = false), FloatingDockDisplay.decide(dockHidden = true, canvasMatched = false))
        assertEquals(Display(hideDock = false, stretchDockCrop = false, stretchFullFrame = false), FloatingDockDisplay.decide(dockHidden = false, canvasMatched = false))
    }

    @Test
    fun bothBaselineOrderingsReuseTheSameSpecs() {
        // 无论基准按收起还是展开算，进入后窗内切换只改显示；画布规格只由基准 Dock 状态决定。
        val hidden = FloatingCanvas.specFor(1064, 744, screen, 100, dockHidden = true)!!
        val expanded = FloatingCanvas.specFor(1064, 744, screen, 100, dockHidden = false)!!
        assertNotEquals(hidden, expanded)
        // 按收起基准进入：收起时可见比例正好贴合框；展开时整幅拉伸交给显示层。
        assertEquals(1064.0 / 744.0, hidden.visibleAspect, 0.002)
        assertEquals(1064.0 / 744.0, expanded.width.toDouble() / expanded.height, 0.002)
    }
}
