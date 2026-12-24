package io.github.gcbond.openhc.floating

import io.github.gcbond.openhc.connection.ScreenSpec
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 悬浮投屏的画布比例覆盖。
 *
 * 迪粉桌面的悬浮框不是 16:9（不同桌面样式的宽度由布局 dp 算出来，比如 s4 样式的 `flowLayout` 宽 =
 * 屏宽dp - 376.66dp、高 = 屏高dp - 105.32dp，在 640×400dp 屏上约 263.34×294.68dp、比例约 0.8935），
 * HiCar 流却是连接时按车机屏幕比例声明的；固定比例的视频流塞进不同比例的框，只能黑边、裁剪或拉伸。
 * 要铺满又不裁剪不变形，就得让手机按框的比例重新排版：
 * 悬浮窗出现时把这里的 [current] 设成目标画布，[io.github.gcbond.openhc.connection.DisplayPlan] 连接时改用这个
 * 尺寸，再让无线控制器断开重连一次；悬浮窗收起时清掉，下次连接恢复车机屏幕的原始画布。
 *
 * 画布按**收起左侧 HiCar Dock 之后的可见区域**匹配悬浮框：手机重排时会留出一条 Dock，显示时裁掉它，
 * 剩下的正文正好填满框。所以悬浮窗固定隐藏 Dock。
 */
object FloatingCanvas {

    /**
     * 悬浮时临时声明的画布。宽度包含左侧会被裁掉的 Dock。
     * [cropLeftFraction] 是生成它时用的 Dock 裁剪比例，便于校验。
     */
    data class Spec(
        val width: Int,
        val height: Int,
        val cropLeftFraction: Float,
    ) {
        /** 去掉 Dock 后可见画面的宽高比（宽 / 高）。 */
        val visibleAspect: Double
            get() = width * (1.0 - cropLeftFraction) / height
    }

    /** 当前悬浮窗要求的画布；null 表示按车机屏幕原始比例。只在悬浮窗运行时设置。 */
    @Volatile
    var current: Spec? = null

    /**
     * 按悬浮框尺寸算 HiCar 画布：短边沿用屏幕短边（通常 1080），长边不超过屏幕长边，
     * 最终宽高取偶数（H.264 编码按宏块）。框比例不合适时可能返回 null（非法尺寸）。
     */
    fun specFor(boxWidth: Int, boxHeight: Int, screen: ScreenSpec, cropLeftFraction: Float): Spec? {
        if (boxWidth <= 0 || boxHeight <= 0 || screen.width <= 0 || screen.height <= 0) return null
        val crop = cropLeftFraction.coerceIn(0f, 0.5f)
        // 画布（含 Dock）要比可见区宽，这样裁掉 Dock 之后剩下的可见区和框同比例。
        val visibleAspect = boxWidth.toDouble() / boxHeight
        val canvasAspect = visibleAspect / (1.0 - crop)
        val shortSide = min(screen.width, screen.height).toDouble()
        val maxLongSide = max(screen.width, screen.height).toDouble()

        var rawW: Double
        var rawH: Double
        if (canvasAspect >= 1.0) {
            rawH = shortSide
            rawW = shortSide * canvasAspect
        } else {
            rawW = shortSide
            rawH = shortSide / canvasAspect
        }
        val longSide = max(rawW, rawH)
        if (longSide > maxLongSide) {
            val scale = maxLongSide / longSide
            rawW *= scale
            rawH *= scale
        }
        val w = even(rawW)
        val h = even(rawH)
        if (w < 2 || h < 2) return null
        return Spec(w, h, crop)
    }

    private fun even(value: Double): Int {
        val rounded = value.roundToInt()
        return (rounded - (rounded and 1)).coerceAtLeast(2)
    }
}
