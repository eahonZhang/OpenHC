package io.github.gcbond.openhc.platform.media

import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * 16 位小端交错 PCM 的小幅变速（纯逻辑，不引用安卓类）：按 [process] 给的速度读入、按原采样率输出。速度大于 1 时
 * 输出比输入少（收回多出来的延迟），小于 1 时多。只用于很小的速度差（见 [DriftController]），不改采样率。
 *
 * 插值用 4 点三阶 Hermite，需要读位置前 1 帧、后 2 帧，所以输出固定比输入晚 [LOOKAHEAD_FRAMES] 帧；
 * 状态（上一块末尾的几帧、读位置的小数部分）跨块保留，块边界上没有跳变。
 * 速度正好是 1 时读位置对齐到整帧，输出的采样值和输入逐个相同（只是晚两帧）。
 */
class PcmRateConverter(val channels: Int) {
    init {
        require(channels in 1..8) { "声道数超出范围: $channels" }
    }

    /** 上一块末尾 [HISTORY_FRAMES] 帧（交错）。 */
    private val history = ShortArray(HISTORY_FRAMES * channels)
    private var primed = false

    /** 下一个输出帧在「历史 [HISTORY_FRAMES] 帧 + 本块」里的读位置（帧，可带小数），总是 ≥ 1。 */
    private var position = HISTORY_FRAMES.toDouble()

    /** 最近一次 [process] 的输出（16 位小端交错），有效长度是返回值。会被下一次调用覆盖。 */
    var output = ByteArray(0)
        private set

    /** 丢掉状态：之后的数据当一段新的声音（例如重建音轨之后）。 */
    fun reset() {
        primed = false
        position = HISTORY_FRAMES.toDouble()
    }

    /**
     * 变速处理 `input[offset, offset + length)`（完整的帧，16 位小端交错），结果放进 [output]，返回输出的字节数。
     * [speed] 在 [MIN_SPEED]～[MAX_SPEED] 之间。
     */
    fun process(input: ByteArray, offset: Int, length: Int, speed: Double): Int {
        require(offset >= 0 && length >= 0 && offset <= input.size - length) { "范围非法" }
        require(speed in MIN_SPEED..MAX_SPEED) { "速度超出范围: $speed" }
        val frameBytes = 2 * channels
        require(length % frameBytes == 0) { "长度必须是整帧" }
        val frames = length / frameBytes
        if (frames == 0) return 0
        if (!primed) {
            // 第一块：历史用第一帧填，读位置正好落在本块第一帧上，开头不出现从 0 起的斜坡。
            for (f in 0 until HISTORY_FRAMES) for (c in 0 until channels) history[f * channels + c] = sample(input, offset, 0, c)
            position = HISTORY_FRAMES.toDouble()
            primed = true
        }
        // 速度回到 1 时把读位置对齐到整帧（最多挪半帧，约 10 微秒），之后逐个原样输出。
        if (speed == 1.0 && position != floor(position)) position = position.roundToInt().toDouble().coerceAtLeast(1.0)
        // 虚拟序列：下标 0..2 是历史，3.. 是本块。读位置 p 要用 p-1 .. p+2，所以 p 的整数部分最多到 frames。
        val maxOut = ((frames + HISTORY_FRAMES) / speed).toInt() + 2
        if (output.size < maxOut * frameBytes) output = ByteArray(maxOut * frameBytes)
        var out = 0
        var p = position
        while (true) {
            val k = floor(p).toInt()
            if (k > frames) break
            val x = p - k
            for (c in 0 until channels) {
                val value = if (x == 0.0) {
                    at(input, offset, k, c)
                } else {
                    val ym1 = at(input, offset, k - 1, c).toDouble()
                    val y0 = at(input, offset, k, c).toDouble()
                    val y1 = at(input, offset, k + 1, c).toDouble()
                    val y2 = at(input, offset, k + 2, c).toDouble()
                    val c1 = 0.5 * (y1 - ym1)
                    val c2 = ym1 - 2.5 * y0 + 2.0 * y1 - 0.5 * y2
                    val c3 = 0.5 * (y2 - ym1) + 1.5 * (y0 - y1)
                    (((c3 * x + c2) * x + c1) * x + y0).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                }
                val at = out * frameBytes + c * 2
                output[at] = value.toByte()
                output[at + 1] = (value shr 8).toByte()
            }
            out++
            p += speed
        }
        // 新的历史是虚拟序列最后 3 帧（本块最后 3 帧，本块不足 3 帧时带上旧历史），读位置跟着平移。
        val shifted = ShortArray(HISTORY_FRAMES * channels)
        for (f in 0 until HISTORY_FRAMES) {
            val k = frames + f
            for (c in 0 until channels) shifted[f * channels + c] = at(input, offset, k, c).toShort()
        }
        shifted.copyInto(history)
        position = p - frames
        return out * frameBytes
    }

    /** 虚拟序列第 [k] 帧第 [c] 声道：k < 3 取历史，否则取本块第 k - 3 帧。 */
    private fun at(input: ByteArray, offset: Int, k: Int, c: Int): Int =
        if (k < HISTORY_FRAMES) history[k * channels + c].toInt() else sample(input, offset, k - HISTORY_FRAMES, c).toInt()

    private fun sample(input: ByteArray, offset: Int, frame: Int, c: Int): Short {
        val i = offset + (frame * channels + c) * 2
        return ((input[i].toInt() and 0xFF) or (input[i + 1].toInt() shl 8)).toShort()
    }

    companion object {
        const val HISTORY_FRAMES = 3
        const val LOOKAHEAD_FRAMES = 2
        const val MIN_SPEED = 0.95
        const val MAX_SPEED = 1.05
    }
}

/**
 * 按队列水位算播放速度（纯逻辑）：平滑后的水位高出目标就稍微快放、低于目标就稍微慢放，最多偏 [MAX_DEVIATION]
 * （0.5%，音调变化听不出）；目标上下 [DEADBAND_MILLIS] 以内正好是 1（原样输出）。速度每秒最多变 [SLEW_PER_SECOND]，
 * 不会忽快忽慢。放空（网络停顿）之后 [HOLD_AFTER_STALL_MILLIS] 内不往回收：多出来的当余量，停顿往往一阵一阵来。
 * 两边时钟的漂移也由它一并抵掉（水位慢慢偏离目标就会被拉回来）。
 */
class DriftController(val targetMillis: Int) {
    var speed = 1.0
        private set

    private var smoothed: Double? = null
    private var lastAt: Long? = null
    private var holdUntil = Long.MIN_VALUE

    /** 网络停顿造成了放空：之后一段时间不收余量。 */
    fun onStall(nowMillis: Long) {
        holdUntil = nowMillis + HOLD_AFTER_STALL_MILLIS
    }

    /** 喂一次当前水位（毫秒），返回这一刻该用的速度。 */
    fun update(levelMillis: Double, nowMillis: Long): Double {
        val last = lastAt
        val dt = if (last == null) 0L else (nowMillis - last).coerceIn(0L, MAX_STEP_MILLIS)
        lastAt = nowMillis
        val s = smoothed
        smoothed = if (s == null) levelMillis else s + (levelMillis - s) * dt / (SMOOTHING_MILLIS + dt)
        val error = smoothed!! - targetMillis
        var desired = when {
            error > DEADBAND_MILLIS -> 1.0 + ((error - DEADBAND_MILLIS) * GAIN_PER_MILLI).coerceAtMost(MAX_DEVIATION)
            error < -DEADBAND_MILLIS -> 1.0 + ((error + DEADBAND_MILLIS) * GAIN_PER_MILLI).coerceAtLeast(-MAX_DEVIATION)
            else -> 1.0
        }
        if (desired > 1.0 && nowMillis < holdUntil) desired = 1.0
        val step = SLEW_PER_SECOND * dt / 1000.0
        speed = when {
            desired > speed -> minOf(desired, speed + step)
            desired < speed -> maxOf(desired, speed - step)
            else -> speed
        }
        return speed
    }

    companion object {
        /** 最多偏 0.5%：约 0.09 个半音，听不出来；收回 300ms 余量约要 1 分钟。 */
        const val MAX_DEVIATION = 0.005
        const val DEADBAND_MILLIS = 50.0

        /** 超出死区 200ms 时用满 [MAX_DEVIATION]。 */
        const val GAIN_PER_MILLI = MAX_DEVIATION / 200.0
        const val SLEW_PER_SECOND = 0.002
        const val SMOOTHING_MILLIS = 2_000.0
        const val HOLD_AFTER_STALL_MILLIS = 45_000L

        /** 两次更新隔太久（例如暂停）时按这么长算，免得平滑和变速一下跳太多。 */
        const val MAX_STEP_MILLIS = 200L
    }
}
