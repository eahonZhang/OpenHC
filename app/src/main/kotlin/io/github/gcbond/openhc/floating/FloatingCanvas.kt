package io.github.gcbond.openhc.floating

import io.github.gcbond.openhc.connection.ScreenSpec
import io.github.gcbond.openhc.projection.DockCrop
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 悬浮投屏的画布比例覆盖。
 *
 * 迪粉桌面按屏幕宽度/高度减去布局边距算出悬浮框（不同样式和车机屏尺寸比例不同，通常是横向长方形；
 * 具体像素矩形由 `com.autonavi.plus.showmap` 广播给出，见 [FloatingBounds]），HiCar 流却是连接时按
 * 车机屏幕比例声明的；固定比例的视频流塞进不同比例的框，只能黑边、裁剪或拉伸。
 * 要铺满，就得让手机按框的比例重新排版：
 * 悬浮窗出现时按**进入时的 Dock 状态**把这里的 [current] 设成基准画布，[io.github.gcbond.openhc.connection.DisplayPlan]
 * 连接时改用这个尺寸，再让无线控制器断开重连一次；悬浮窗打开期间切换 Dock 不再改基准、不重连，只在车机本地
 * 裁剪/拉伸（见 [FloatingCanvasBase]、[FloatingDockDisplay]）。悬浮窗收起时清掉临时画布，下次连接恢复车机屏幕的原始画布。
 *
 * Dock 收起时画布按**裁掉左侧 HiCar Dock 之后的可见区域**匹配悬浮框：Dock 栏是固定 dp 宽度，
 * 对应的视频像素宽度只跟声明 DPI 走（见 [DockCrop]），不能写死成画布宽度的百分比——画布重连变窄后
 * 同样的百分比会少裁一截，露出 Dock 右边框。所以这里按像素加上 Dock 宽度来算画布。
 * 基准按进入悬浮窗时的 Dock 状态选：收起时按带 Dock 的画布算，展开时按完整画布算；窗内切换只改本地显示。
 */
object FloatingCanvas {

    /**
     * 悬浮时临时声明的画布。宽度包含左侧会被裁掉的 Dock。
     * [cropLeftFraction] 是这份画布对应的 Dock 裁剪比例，生成时按 [DockCrop] 算好，便于校验和日志。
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
     *
     * [dockHidden] 为 true 时画布宽 = 框比例算出的可见宽度 + Dock 实际像素宽度（其中左侧 Dock 会被裁掉）；
     * 为 false 时整幅画布直接按框比例算。Dock 像素宽度依赖最终画布尺寸（声明 DPI 随画布缩放变），迭代几轮收敛。
     */
    fun specFor(
        boxWidth: Int,
        boxHeight: Int,
        screen: ScreenSpec,
        uiScalePercent: Int,
        dockHidden: Boolean,
    ): Spec? {
        if (boxWidth <= 0 || boxHeight <= 0 || screen.width <= 0 || screen.height <= 0) return null
        if (uiScalePercent !in 1..100) return null
        val boxAspect = boxWidth.toDouble() / boxHeight
        val shortSide = min(screen.width, screen.height).toDouble()
        val maxLongSide = max(screen.width, screen.height).toDouble()

        if (!dockHidden) return pureAspectSpec(boxAspect, shortSide, maxLongSide)

        // 初始 Dock 像素宽度按屏幕原画布（DPI 不缩放）估一个，再随最终画布尺寸迭代修正。
        var dockPx = DockCrop.dockPixels(screen.width, screen.height, screen, uiScalePercent)
        var w = 0.0
        var h = 0.0
        repeat(6) {
            if (boxAspect >= 1.0) {
                // 横向框：可见高度先占满短边，宽度 = 可见宽 + Dock。
                h = shortSide
                w = boxAspect * h + dockPx
                if (w > maxLongSide) {
                    w = maxLongSide
                    h = (w - dockPx) / boxAspect
                }
            } else {
                // 竖向框：可见宽度先占满短边，高度按框比例算，再加 Dock。
                h = shortSide / boxAspect
                if (h > maxLongSide) h = maxLongSide
                w = boxAspect * h + dockPx
                if (w > maxLongSide) {
                    w = maxLongSide
                    h = (w - dockPx) / boxAspect
                }
            }
            val nextPx = DockCrop.dockPixels(even(w), even(h), screen, uiScalePercent)
            if (abs(nextPx - dockPx) < 0.01f) {
                dockPx = nextPx
                return@repeat
            }
            dockPx = nextPx
        }
        val width = even(w)
        val height = even(h)
        if (width < 2 || height < 2) return null
        val crop = DockCrop.fraction(width, height, screen, uiScalePercent)
        return Spec(width, height, crop)
    }

    /** Dock 展开时整幅画面直接按框比例缩放，短边取屏幕短边，长边封顶屏幕长边。 */
    private fun pureAspectSpec(boxAspect: Double, shortSide: Double, maxLongSide: Double): Spec? {
        var rawW: Double
        var rawH: Double
        if (boxAspect >= 1.0) {
            rawH = shortSide
            rawW = shortSide * boxAspect
        } else {
            rawW = shortSide
            rawH = shortSide / boxAspect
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
        return Spec(w, h, 0f)
    }

    private fun even(value: Double): Int {
        val rounded = value.roundToInt()
        return (rounded - (rounded and 1)).coerceAtLeast(2)
    }
}

/**
 * 悬浮窗画布基准（纯逻辑，JVM 单元测试覆盖）。
 *
 * 基准只在进入悬浮窗、固定框尺寸或屏幕/界面大小变化时按当时的 Dock 状态确定一次；
 * 窗内切换 Dock 不改变几何键，继续沿用原来的基准画布，因此不会触发重连。
 */
internal object FloatingCanvasBase {
    data class Base(val geometryKey: String, val dockHidden: Boolean)

    fun geometryKey(rectWidth: Int, rectHeight: Int, screen: ScreenSpec, uiScalePercent: Int): String =
        "${rectWidth}x$rectHeight@${screen.width}x${screen.height}/${screen.densityDpi}%$uiScalePercent"

    fun resolve(previous: Base?, geometryKey: String, dockHidden: Boolean): Base =
        if (previous != null && previous.geometryKey == geometryKey) previous
        else Base(geometryKey, dockHidden)
}

/**
 * 悬浮窗里按「基准画布 + 当前 Dock 开关」决定显示方式（纯逻辑，JVM 单元测试覆盖）。
 *
 * 基准画布和固定框比例匹配时，两种 Dock 状态都用拉伸铺满框：
 * - 收起：裁掉左侧 Dock 再拉伸（基准按展开算时横向拉伸约 10%）；
 * - 展开：整幅拉伸（基准按收起算时横向压缩相同比例）。
 * 画布没匹配（重连失败/等比兜底）时不拉伸，保持比例留黑边。
 */
internal object FloatingDockDisplay {
    data class Display(val hideDock: Boolean, val stretchDockCrop: Boolean, val stretchFullFrame: Boolean)

    fun decide(dockHidden: Boolean, canvasMatched: Boolean): Display =
        if (canvasMatched) Display(dockHidden, true, true)
        else Display(dockHidden, false, false)
}

/**
 * 应用内全屏投屏页恢复默认画布时的判定（纯逻辑，JVM 单元测试覆盖）。
 *
 * 刚切到全屏页时视频尺寸可能还是 0x0（解码器还没报出 SPS），这时不能拿 0x0 和全屏画布比较后去重连；
 * 等真实尺寸到了，投屏页的 DisposableEffect 会以新尺寸为 key 再调用一次。
 */
internal object FullCanvasRestore {
    sealed interface Decision {
        /** 视频尺寸还没上报，先什么都不做。 */
        data object WaitForVideo : Decision

        /** 已经是默认全屏画布，清掉临时画布即可。 */
        data object AlreadyFull : Decision

        /** 已经为这组视频尺寸发起过恢复，不重复重启连接。 */
        data object AlreadyRestored : Decision

        /** 需要按默认全屏画布重连一次。 */
        data object Restart : Decision
    }

    fun decide(
        videoWidth: Int,
        videoHeight: Int,
        fullWidth: Int,
        fullHeight: Int,
        restoredFor: String?,
    ): Decision {
        if (videoWidth <= 0 || videoHeight <= 0) return Decision.WaitForVideo
        if (videoWidth == fullWidth && videoHeight == fullHeight) return Decision.AlreadyFull
        return if (restoredFor == "${videoWidth}x$videoHeight") Decision.AlreadyRestored else Decision.Restart
    }
}

/**
 * 画布变更收尾后要不要按当前画布重开一次无线连接（纯逻辑，JVM 单元测试覆盖）。
 *
 * [FloatingCanvas.current] 为 null 是**默认全屏画布**（回到全屏投屏页恢复画布时的正常目标），
 * 不是“已取消”；悬浮窗收起等取消由 [io.github.gcbond.openhc.wireless.WirelessController.cancelCanvasRestart]
 * 清掉 pending 来明确表示。所以这里只看 stopReason 和 pending，不看画布是不是 null。
 */
internal object CanvasRestart {
    sealed interface Decision {
        /** 不重开（不是按画布重连结束，或者已经被明确取消）。 */
        data object None : Decision

        /** 按 [canvas] 重开一次无线连接；null 表示默认全屏画布。 */
        data class Restart(val canvas: FloatingCanvas.Spec?) : Decision
    }

    fun afterAttempt(stopReasonIsRestart: Boolean, pending: Boolean, current: FloatingCanvas.Spec?): Decision =
        if (stopReasonIsRestart && pending) Decision.Restart(current) else Decision.None

    fun describe(canvas: FloatingCanvas.Spec?): String =
        canvas?.let { "Spec(width=${it.width}, height=${it.height}, cropLeftFraction=${it.cropLeftFraction})" }
            ?: "默认全屏画布（null）"
}
