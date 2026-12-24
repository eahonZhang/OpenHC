package io.github.gcbond.openhc.floating

/**
 * 解析 `com.autonavi.plus.showmap` 广播里的悬浮区域。
 *
 * 高德悬浮协议的原始字段是 **x/y = 左上角，w/h = 右下角**（边界坐标，不是宽高），
 * 和 NUI 等桌面里实测的 `showmap` 发送方式一致：
 * ```
 * x = left; y = top; w = right; h = bottom
 * ```
 * 之前把 w/h 当宽高，会把迪粉桌面固定悬浮区（例如 x=600,w=1800）算成
 * “从 600 开始、宽 1800”的大窗口，再被 clamp 回屏幕，几乎盖满整屏。
 *
 * 另外兼容几种常见变体：
 * - `left/top/width/height`（宽高语义，CarDesktop 等调用方会一起发）；
 * - `left/top/right/bottom` 或 `x/y/right/bottom`（边界语义）。
 *
 * 有明确的 `width/height` 时优先按宽高算；只有 `x/y/w/h` 时按高德原生的边界语义算，
 * 仅当 w<=x 或 h<=y（边界不成立）时退回宽高语义，兼容写成宽高的调用方。
 */
object FloatingBounds {

    data class Bounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
    }

    fun parse(extras: Map<String, Any?>): Bounds? {
        val x = int(extras["x"])
        val y = int(extras["y"])
        val left = int(extras["left"]) ?: x
        val top = int(extras["top"]) ?: y
        val w = int(extras["w"])
        val h = int(extras["h"])
        val width = int(extras["width"])
        val height = int(extras["height"])
        val right = int(extras["right"])
        val bottom = int(extras["bottom"])
        if (left == null || top == null) return null

        // 1) 显式的宽高（无歧义）：left/top + width/height。
        if (width != null && height != null) {
            bounds(left, top, left + width, top + height)?.let { return it }
        }
        // 2) 显式的右/下边界。
        if (right != null && bottom != null) {
            bounds(left, top, right, bottom)?.let { return it }
        }
        // 3) 只有 x/y/w/h：按高德原始协议，w/h 是右下角边界。
        if (w != null && h != null) {
            if (w > left && h > top) bounds(left, top, w, h)?.let { return it }
            // 边界不成立（写成宽高了）：按 x+width / y+height 兜底。
            if (w > 0 && h > 0) bounds(left, top, left + w, top + h)?.let { return it }
        }
        // 4) 混用 width/height 与某一边的边界。
        val r = right ?: w?.let { if (it > left) it else left + it }
        val b = bottom ?: h?.let { if (it > top) it else top + it }
        if (r != null && b != null) bounds(left, top, r, b)?.let { return it }
        if (width != null && height == null && h != null) {
            bounds(left, top, left + width, top + h)?.let { return it }
        }
        if (height != null && width == null && w != null) {
            bounds(left, top, left + w, top + height)?.let { return it }
        }
        return null
    }

    private fun bounds(left: Int, top: Int, right: Int, bottom: Int): Bounds? =
        if (right > left && bottom > top) Bounds(left, top, right, bottom) else null

    private fun int(raw: Any?): Int? = when (raw) {
        is Int -> raw
        is Long -> raw.toInt()
        is Float -> raw.toInt()
        is Double -> raw.toInt()
        is Short -> raw.toInt()
        is String -> raw.trim().toIntOrNull() ?: raw.trim().toFloatOrNull()?.toInt()
        else -> null
    }
}
