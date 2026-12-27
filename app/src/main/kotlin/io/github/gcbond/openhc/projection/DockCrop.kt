package io.github.gcbond.openhc.projection

import io.github.gcbond.openhc.connection.DisplayPlan
import io.github.gcbond.openhc.connection.ScreenSpec
import kotlin.math.roundToInt

/**
 * HiCar 左侧 Dock 栏的像素宽度。Dock 里的图标/文字按 dp 排版，宽度只跟声明给手机的 DPI 走，
 * 跟视频画布本身有多宽无关：
 *
 * - 全屏 1920×1080（界面大小 100%）时约 174 像素；
 * - 悬浮窗按固定框比例重连后画布会变窄（例如 1766 宽），但 DPI 没变，Dock 仍是同样的像素宽度，
 *   所以不能继续按视频宽度的固定百分比裁（那样画布越窄裁得越少，会把 Dock 右边框露出来）。
 *   悬浮窗的 Dock 只作为半透明浮层叠在页面左侧，这条宽度同时决定浮层宽度和触摸分区。
 *
 * 基准宽度按之前实测的 8.5% × 1920 ≈ 163 像素再多留约 11 像素余量，盖住 Dock 最右侧的边框/分隔线。
 */
object DockCrop {
    /** Dock 栏宽度（dp，界面大小 100% 时）；1920×1080@240dpi 下 116dp = 174px。 */
    const val DOCK_WIDTH_DP = 116f

    /** Dock 栏在视频里的像素宽度；尺寸非法时返回 0。 */
    fun dockPixels(videoWidth: Int, videoHeight: Int, screen: ScreenSpec, uiScalePercent: Int): Float {
        if (videoWidth <= 0 || videoHeight <= 0 || screen.width <= 0 || screen.height <= 0 || screen.densityDpi <= 0) return 0f
        if (uiScalePercent !in 1..100) return 0f
        val dpi = DisplayPlan.declaredDpi(screen, videoWidth, videoHeight, uiScalePercent)
        return DOCK_WIDTH_DP * dpi / DisplayPlan.BASE_DPI.toFloat()
    }

    /** 需要裁掉的左侧比例（[dockPixels] / 视频宽度），钳在 0～50%。 */
    fun fraction(videoWidth: Int, videoHeight: Int, screen: ScreenSpec, uiScalePercent: Int): Float {
        if (videoWidth <= 0) return 0f
        return (dockPixels(videoWidth, videoHeight, screen, uiScalePercent) / videoWidth).coerceIn(0f, 0.5f)
    }

    /** 向上取整的像素宽度，日志里显示用。 */
    fun roundedPixels(videoWidth: Int, videoHeight: Int, screen: ScreenSpec, uiScalePercent: Int): Int =
        dockPixels(videoWidth, videoHeight, screen, uiScalePercent).roundToInt()
}
