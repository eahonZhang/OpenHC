package io.github.gcbond.openhc.floating

import io.github.gcbond.openhc.connection.ScreenSpec
import io.github.gcbond.openhc.floating.FloatingCanvasBase.Base
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * 悬浮窗画布基准：只跟框几何有关，Dock 展开/收起不影响画布；页面始终按“内容铺满框”的画布算，
 * Dock 只作为本地浮层显隐，切换不重连、不裁剪不拉伸页面。
 */
class FloatingDockCanvasTest {

    private val screen = ScreenSpec(width = 1920, height = 1080, densityDpi = 240, autoFps = 55)

    @Test
    fun dockToggleDoesNotChangeCanvasBase() {
        val key = FloatingCanvasBase.geometryKey(1064, 744, screen, 100)
        val entered = FloatingCanvasBase.resolve(null, key)
        assertEquals(Base(key), entered)
        // Dock 展开/收起与几何无关，基准不变。
        assertEquals(entered, FloatingCanvasBase.resolve(entered, key))
    }

    @Test
    fun geometryChangeRechoosesBase() {
        val oldKey = FloatingCanvasBase.geometryKey(1064, 744, screen, 100)
        val entered = FloatingCanvasBase.resolve(null, oldKey)

        // 固定框尺寸变了：几何键变化，按新框重新定基准。
        val newBoxKey = FloatingCanvasBase.geometryKey(1600, 700, screen, 100)
        assertNotEquals(oldKey, newBoxKey)
        assertEquals(Base(newBoxKey), FloatingCanvasBase.resolve(entered, newBoxKey))

        // 屏幕/界面大小变了也算几何变化。
        val scaledKey = FloatingCanvasBase.geometryKey(1064, 744, screen, 85)
        assertNotEquals(oldKey, scaledKey)
        assertEquals(Base(scaledKey), FloatingCanvasBase.resolve(entered, scaledKey))
    }

    @Test
    fun canvasAlwaysReservesDockSoPageFillsBoxWithoutStretch() {
        // 不管持久化 Dock 是展开还是收起，悬浮窗画布都用“内容 + 左侧 Dock”的规格：
        // 裁掉 Dock 后的页面比例正好等于框比例，页面可以等比铺满，Dock 自己走浮层。
        val spec = FloatingCanvas.specFor(1064, 744, screen, 100, dockHidden = true)!!
        assertEquals(1064.0 / 744.0, spec.visibleAspect, 0.002)
        assertTrue(spec.cropLeftFraction > 0f)
    }
}
