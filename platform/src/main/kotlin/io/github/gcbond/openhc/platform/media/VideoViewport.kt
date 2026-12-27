package io.github.gcbond.openhc.platform.media

import kotlin.math.floor

/**
 * 等比缩放：把 [videoWidth]×[videoHeight] 的画面放进 [viewWidth]×[viewHeight] 的视图，居中，多出来的地方是黑边。
 * 纯逻辑，不引用安卓类。
 *
 * [cropLeftFraction]：裁掉画面最左边这一部分（HiCar 左侧 Dock 栏，按视频宽度比例），[stretch] 为 true 时把剩下的
 * 画面直接拉伸铺满整个视图（隐藏 Dock 用）；为 false 时只按裁后宽度等比缩放。默认 0、false 时和原来完全一样。
 *
 * [dockOverlay] 为 true 时（悬浮窗）：页面仍按裁掉 Dock 后的内容等比显示，左侧 Dock 栏改成半透明浮层叠在内容
 * 最左边（宽度 [dockOverlayWidth]）；触摸落在这条浮层里按 Dock 的原始坐标发给手机，其余按内容坐标。
 *
 * 画面矩形（[left]、[top]、[width]、[height]）是**可见部分**在视图里的位置（触摸按它换算）；
 * [surfaceLeft]、[surfaceWidth] 是显示完整视频帧的 SurfaceView 该摆的位置和宽（比可见部分多出被裁掉的那一截，
 * 往左摆到视图外面由父容器裁掉）。不裁剪时两者相同。
 */
data class VideoViewport(
    val viewWidth: Int,
    val viewHeight: Int,
    val videoWidth: Int,
    val videoHeight: Int,
    val cropLeftFraction: Float = 0f,
    val stretch: Boolean = false,
    val dockOverlay: Boolean = false,
) {
    /** 被裁掉的左侧视频像素列数。 */
    val sourceLeft: Int
    private val sourceWidth: Int

    val left: Int
    val top: Int
    val width: Int
    val height: Int

    /** 显示完整视频帧的 SurfaceView 的左边和宽度（裁剪时向左超出视图，由父容器裁掉）。 */
    val surfaceLeft: Int
    val surfaceWidth: Int

    /** Dock 以浮层叠在内容最左边时，浮层在视图里的宽度（像素）；不显示浮层或没有 Dock 时为 0。 */
    val dockOverlayWidth: Float

    init {
        require(viewWidth > 0 && viewHeight > 0 && videoWidth > 0 && videoHeight > 0) { "尺寸必须是正数" }
        val fraction = if (cropLeftFraction.isFinite()) cropLeftFraction.coerceIn(0f, MAX_CROP_LEFT) else 0f
        sourceLeft = floor(videoWidth * fraction).toInt().coerceIn(0, videoWidth - 1)
        sourceWidth = videoWidth - sourceLeft
        if (stretch) {
            // 隐藏 Dock：剩下的画面直接拉伸铺满整个视图。
            left = 0
            top = 0
            width = viewWidth
            height = viewHeight
        } else {
            // 交叉相乘比较宽高比，避免浮点误差；用 Long 防溢出。
            if (sourceWidth.toLong() * viewHeight >= viewWidth.toLong() * videoHeight) {
                width = viewWidth
                height = roundDiv(viewWidth.toLong() * videoHeight, sourceWidth.toLong()).coerceIn(1, viewHeight)
            } else {
                height = viewHeight
                width = roundDiv(viewHeight.toLong() * sourceWidth, videoHeight.toLong()).coerceIn(1, viewWidth)
            }
            left = (viewWidth - width) / 2
            top = (viewHeight - height) / 2
        }
        if (sourceLeft == 0) {
            surfaceLeft = left
            surfaceWidth = width
        } else {
            surfaceLeft = left - roundDiv(sourceLeft.toLong() * width, sourceWidth.toLong())
            surfaceWidth = roundDiv(videoWidth.toLong() * width, sourceWidth.toLong()).coerceAtLeast(1)
        }
        dockOverlayWidth = if (dockOverlay && sourceLeft > 0) width.toFloat() * sourceLeft / sourceWidth else 0f
    }

    val right: Int get() = left + width
    val bottom: Int get() = top + height

    /** 视图坐标点到画面矩形的距离（视图像素），在画面里为 0。 */
    fun distanceOutside(x: Float, y: Float): Float {
        val dx = maxOf(left - x, 0f, x - right)
        val dy = maxOf(top - y, 0f, y - bottom)
        return if (dx == 0f) dy else if (dy == 0f) dx else kotlin.math.sqrt(dx * dx + dy * dy)
    }

    /**
     * 视图横坐标 → 视频像素列（含被裁掉的左侧偏移），超出画面的钳到边缘像素。
     * Dock 浮层显示时，落在浮层里的点按 Dock 原始列（0 起）换算，其余按内容列换算。
     */
    fun videoX(x: Float): Int {
        if (x.isNaN()) return if (dockOverlay && sourceLeft > 0) 0 else sourceLeft
        if (dockOverlay && sourceLeft > 0 && x >= left && x < left + dockOverlayWidth) {
            val value = (x - left) * sourceLeft / dockOverlayWidth
            return floor(value).toInt().coerceIn(0, sourceLeft - 1)
        }
        val value = sourceLeft + (x - left) * sourceWidth / width
        return floor(value).toInt().coerceIn(sourceLeft, videoWidth - 1)
    }

    /** 视图纵坐标 → 视频像素行，超出画面的钳到边缘像素。 */
    fun videoY(y: Float): Int = toPixel((y - top) * videoHeight / height, videoHeight)

    private fun toPixel(value: Float, size: Int): Int {
        if (value.isNaN()) return 0
        return floor(value).toInt().coerceIn(0, size - 1)
    }

    private fun roundDiv(a: Long, b: Long): Int = ((a * 2 + b) / (b * 2)).toInt()

    private companion object {
        /** 最多裁掉 90% 的宽度，留一点画面。 */
        const val MAX_CROP_LEFT = 0.9f
    }
}
