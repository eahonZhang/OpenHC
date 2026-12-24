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
 * 解析优先级：显式 `width/height` → 显式 `right/bottom` → `x/y/w/h` → 混用字段。
 * 候选矩形如果接近整屏（发送方塞进来的占位值）会被跳过，继续看下一组字段，
 * 避免“整屏占位 + 真实固定区”同时存在时把真实区域丢掉。
 *
 * 注意只有 `x/y/w/h` 而没有显式 `width/height` 时，边界和宽高在数值上可能都成立，无法区分；
 * 这时按高德协议优先当边界。仅当边界不成立（w<=x、h<=y，例如右下边界值小于左上角）时，
 * 才退回宽高语义兜底。发送方要用宽高语义，应显式带 `width/height`。
 */
object FloatingBounds {

    /** 候选矩形宽高都达到屏幕这个比例就视为整屏占位值。 */
    const val FULL_SCREEN_RATIO = 0.95f

    data class Bounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
    }

    fun coversScreen(width: Int, height: Int, screenWidth: Int, screenHeight: Int): Boolean =
        width >= (screenWidth * FULL_SCREEN_RATIO).toInt() &&
            height >= (screenHeight * FULL_SCREEN_RATIO).toInt()

    fun parse(
        extras: Map<String, Any?>,
        screenWidth: Int? = null,
        screenHeight: Int? = null,
    ): Bounds? {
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

        fun usable(b: Bounds?): Bounds? {
            val candidate = b ?: return null
            if (screenWidth != null && screenHeight != null &&
                coversScreen(candidate.width, candidate.height, screenWidth, screenHeight)
            ) {
                return null
            }
            return candidate
        }

        // 1) 显式的宽高（无歧义）：left/top + width/height。接近整屏的占位值跳过，继续看别的字段。
        if (width != null && height != null) {
            usable(bounds(left, top, left + width, top + height))?.let { return it }
        }
        // 2) 显式的右/下边界。
        if (right != null && bottom != null) {
            usable(bounds(left, top, right, bottom))?.let { return it }
        }
        // 3) x/y/w/h：按高德原始协议 w/h 是右下角边界；只有边界不成立时才按宽高兜底。
        if (w != null && h != null) {
            usable(sizeOrBoundary(left, top, w, h))?.let { return it }
        }
        // 4) 混用字段：width 配 h（边界）、w（边界）配 height，以及剩下的右/下组合。
        val candidates = ArrayList<Bounds>()
        if (width != null && h != null) {
            usable(bounds(left, top, left + width, if (h > top) h else top + h))?.let { candidates += it }
        }
        if (w != null && height != null) {
            usable(bounds(left, top, if (w > left) w else left + w, top + height))?.let { candidates += it }
        }
        val r = right ?: w?.let { if (it > left) it else left + it }
        val b = bottom ?: h?.let { if (it > top) it else top + it }
        if (r != null && b != null) usable(bounds(left, top, r, b))?.let { candidates += it }
        return candidates.minByOrNull { it.width.toLong() * it.height.toLong() }
    }

    /**
     * 只有 x/y/w/h 时判断 w/h 是右下边界还是宽高。
     * 高德原始协议优先按边界；只有边界不成立（w<=left 或 h<=top）才按宽高兜底。
     */
    private fun sizeOrBoundary(left: Int, top: Int, w: Int, h: Int): Bounds? {
        val asBoundary = if (w > left && h > top) bounds(left, top, w, h) else null
        if (asBoundary != null) return asBoundary
        return if (w > 0 && h > 0) bounds(left, top, left + w, top + h) else null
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
