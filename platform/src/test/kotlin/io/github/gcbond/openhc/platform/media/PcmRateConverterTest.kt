package io.github.gcbond.openhc.platform.media

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 小幅变速：原样通过、块边界连续、声道不串；水位控速的死区、限幅、限速和停顿后不收。数据都是合成的。 */
class PcmRateConverterTest {

    private fun pcm(frames: Int, channels: Int, value: (frame: Int, channel: Int) -> Int): ByteArray {
        val out = ByteArray(frames * channels * 2)
        for (f in 0 until frames) for (c in 0 until channels) {
            val v = value(f, c)
            out[(f * channels + c) * 2] = v.toByte()
            out[(f * channels + c) * 2 + 1] = (v shr 8).toByte()
        }
        return out
    }

    private fun samples(bytes: ByteArray, length: Int, channels: Int, channel: Int): List<Int> =
        (0 until length / 2 / channels).map { f ->
            val i = (f * channels + channel) * 2
            ((bytes[i].toInt() and 0xFF) or (bytes[i + 1].toInt() shl 8)).toShort().toInt()
        }

    /** 按 [sizes] 把 [input] 切块送进去，拼起输出。 */
    private fun run(converter: PcmRateConverter, input: ByteArray, sizes: List<Int>, speed: (Int) -> Double): ByteArray {
        val frameBytes = 2 * converter.channels
        val out = java.io.ByteArrayOutputStream()
        var at = 0
        var i = 0
        while (at < input.size) {
            val frames = sizes[i % sizes.size]
            val len = minOf(frames * frameBytes, input.size - at)
            val n = converter.process(input, at, len, speed(i))
            out.write(converter.output, 0, n)
            at += len
            i++
        }
        return out.toByteArray()
    }

    @Test
    fun atSpeedOneEverySampleComesOutUnchangedTwoFramesLate() {
        val random = Random(7)
        val input = pcm(5_000, 2) { _, _ -> random.nextInt(-32768, 32768) }
        val output = run(PcmRateConverter(2), input, listOf(240, 1, 2, 97, 3, 512), speed = { 1.0 })
        val expected = input.copyOf(input.size - PcmRateConverter.LOOKAHEAD_FRAMES * 4)
        assertContentEquals(expected, output)
    }

    @Test
    fun speedingUpShortensTheOutputWithoutJumpsAtBlockEdges() {
        val tone = pcm(48_000, 2) { f, c -> if (c == 0) (10_000 * sin(2 * PI * 1_000 * f / 48_000)).roundToInt() else 0 }
        val output = run(PcmRateConverter(2), tone, listOf(240, 241, 17), speed = { 1.005 })
        val frames = output.size / 4
        assertEquals(48_000 / 1.005, frames.toDouble(), 3.0)
        val left = samples(output, output.size, 2, 0)
        // 1kHz、幅度 10000 的正弦，相邻采样差最多约 2π×1000/48000×10000 ≈ 1309（速度快 0.5% 再多一点）。
        val maxStep = left.zipWithNext { a, b -> abs(b - a) }.maxOrNull()!!
        assertTrue(maxStep <= 1_330, "块边界上不该有跳变：$maxStep")
        assertTrue(samples(output, output.size, 2, 1).all { it == 0 }, "右声道是静音，不能串进左声道")
    }

    @Test
    fun goingBackToSpeedOneRealignsToWholeFrames() {
        val random = Random(3)
        val input = pcm(4_000, 1) { _, _ -> random.nextInt(-20_000, 20_000) }
        val converter = PcmRateConverter(1)
        // 先快放几块，再回到 1：之后的输出是输入里的原值（对齐后不再插值）。
        val output = run(converter, input, listOf(200), speed = { if (it < 5) 1.004 else 1.0 })
        val tail = samples(output, output.size, 1, 0).takeLast(500)
        val all = samples(input, input.size, 1, 0)
        val start = all.windowed(tail.size).indexOfFirst { it == tail }
        assertTrue(start >= 0, "回到 1 之后应当原样输出")
    }

    @Test
    fun monoAndOddBlocksAreHandled() {
        val input = pcm(10, 1) { f, _ -> f * 100 }
        val converter = PcmRateConverter(1)
        val first = converter.process(input, 0, 2, 1.0)
        assertEquals(0, first, "第一块只有 1 帧时先攒着（固定晚两帧）")
        val rest = converter.process(input, 2, input.size - 2, 1.0)
        assertEquals(listOf(0, 100, 200, 300, 400, 500, 600, 700), samples(converter.output, rest, 1, 0))
    }

    @Test
    fun resetStartsANewSegmentWithoutOldHistory() {
        val previous = pcm(100, 1) { _, _ -> 30_000 }
        val fresh = pcm(100, 1) { f, _ -> -20_000 + f }
        val converter = PcmRateConverter(1)
        converter.process(previous, 0, previous.size, 1.005)
        converter.reset()
        val length = converter.process(fresh, 0, fresh.size, 1.0)
        assertEquals(98, length / 2, "reset 后按新段第一帧重新起头，固定晚两帧")
        assertEquals(
            samples(fresh, fresh.size, 1, 0).take(98),
            samples(converter.output, length, 1, 0),
            "不该把上一段声音的尾帧带进新段",
        )
    }

    @Test
    fun controllerStaysAtOneInsideTheDeadband() {
        val c = DriftController(targetMillis = 400)
        var t = 0L
        repeat(100) { assertEquals(1.0, c.update(420.0, t)); t += 100 }
    }

    @Test
    fun controllerSpeedsUpGraduallyAndNeverBeyondHalfAPercent() {
        val c = DriftController(targetMillis = 400)
        var t = 0L
        var previous = 1.0
        repeat(200) {
            val s = c.update(1_200.0, t)
            assertTrue(s - previous <= DriftController.SLEW_PER_SECOND * 0.1 + 1e-12, "每 100ms 最多变一点")
            assertTrue(s <= 1.0 + DriftController.MAX_DEVIATION + 1e-12)
            previous = s
            t += 100
        }
        assertEquals(1.0 + DriftController.MAX_DEVIATION, previous, 1e-9)
        // 水位回到目标附近，速度一步步回到正好 1。
        repeat(400) { c.update(400.0, t); t += 100 }
        assertEquals(1.0, c.speed)
    }

    @Test
    fun controllerSlowsDownWhenTheQueueRunsLow() {
        val c = DriftController(targetMillis = 400)
        var t = 0L
        repeat(100) { c.update(150.0, t); t += 100 }
        assertTrue(c.speed < 1.0 && c.speed >= 1.0 - DriftController.MAX_DEVIATION, "${c.speed}")
    }

    @Test
    fun afterAStallTheExtraIsKeptForAWhile() {
        val c = DriftController(targetMillis = 400)
        var t = 0L
        c.onStall(t)
        repeat(400) { assertEquals(1.0, c.update(1_000.0, t)); t += 100 }
        // 过了保持时间才开始收。
        repeat(100) { c.update(1_000.0, t); t += 100 }
        assertTrue(c.speed > 1.0, "${c.speed}")
    }
}
