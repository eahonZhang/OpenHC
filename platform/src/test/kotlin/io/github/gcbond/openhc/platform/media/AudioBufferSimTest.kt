package io.github.gcbond.openhc.platform.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 在电脑上按无线实测的停顿规律造一段到达序列，对比旧的缓冲做法和「留住晚到的数据」。
 *
 * 模型（1 毫秒一步）：手机每 5ms 产生一包（48kHz 下 240 帧），停顿期间产生的包在停顿结束时一起到达（TCP 不丢、
 * 只是晚到）；开播时手机先一口气补发一批。播放端照 [AudioPlayer]：音轨缓冲约 80ms，队列有数据、音轨有空就写，
 * 队列空着、音轨剩得不到低水位就暂停并调 [AudioJitterQueue.onStarved]。时间都是合成的。
 */
class AudioBufferSimTest {

    class Outcome(
        val droppedMillis: Long,
        val starvations: Int,
        /** 开播之后没有声音放出的毫秒数（停顿造成的空白）。 */
        val silentMillis: Int,
        val maxLatencyMillis: Long,
        val endLatencyMillis: Long,
        val maxSpeed: Double = 1.0,
    ) {
        override fun toString() = "丢 ${droppedMillis}ms，放空 $starvations 次，空白 ${silentMillis}ms，" +
            "最大延迟 ${maxLatencyMillis}ms，结束时延迟 ${endLatencyMillis}ms，最快 ${"%.4f".format(java.util.Locale.ROOT, maxSpeed)}"
    }

    /** [stalls]：(开始毫秒, 时长毫秒)。[startBurstMillis]：开播时手机先补发的量。 */
    private fun simulate(
        tuning: AudioTuning,
        stalls: List<Pair<Int, Int>>,
        totalMillis: Int,
        startBurstMillis: Int = 0,
        pauseAt: Int = -1,
        pauseMillis: Int = 0,
        burstAfterPauseMillis: Int = 0,
        withDrift: Boolean = true,
    ): Outcome {
        var now = 0L
        val queue = AudioJitterQueue(
            startFrames = tuning.startFrames(RATE),
            targetFrames = tuning.targetFrames(RATE),
            maxFrames = tuning.maxFrames(RATE),
            trimHoldMillis = tuning.trimHoldMillis.toLong(),
            trimSpacingMillis = tuning.trimSpacingMillis.toLong(),
            trimStepFrames = tuning.trimStepFrames(RATE),
            startWindowMillis = tuning.effectiveStartWindowMillis.toLong(),
            steadyTrim = tuning.steadyTrim,
            startTrimAfterIdleMillis = tuning.startTrimAfterIdleMillis.toLong(),
            overflowToFrames = tuning.overflowToFrames(RATE),
            clockNanos = { now * 1_000_000L },
        )
        fun arrival(generatedAt: Int): Int {
            for ((start, length) in stalls) if (generatedAt in start until start + length) return start + length
            return generatedAt
        }
        // 手机产生的包：开播补发的那批在 0 时刻全部到达，之后每 5ms 一包。
        val arrivals = ArrayList<Int>()
        repeat(startBurstMillis / PACKET_MILLIS) { arrivals += 0 }
        var generated = 0
        while (generated < totalMillis) {
            if (pauseAt >= 0 && generated in pauseAt until pauseAt + pauseMillis) {
                generated += PACKET_MILLIS
                continue
            }
            if (pauseAt >= 0 && generated == pauseAt + pauseMillis) repeat(burstAfterPauseMillis / PACKET_MILLIS) { arrivals += generated }
            arrivals += arrival(generated)
            generated += PACKET_MILLIS
        }
        arrivals.sort()
        var next = 0
        val capacity = RATE / 1000 * TRACK_MILLIS
        val lowWater = RATE / 1000 * tuning.lowWaterMillis
        var device = 0.0
        val drift = if (tuning.keepLateData && withDrift) DriftController(tuning.targetTotalMillis) else null
        var maxSpeed = 1.0
        var playing = false
        var started = false
        var starvations = 0
        var silent = 0
        var maxLatency = 0L
        while (now < totalMillis) {
            while (next < arrivals.size && arrivals[next] <= now) {
                queue.offer(ByteArray(0), PACKET_FRAMES)
                next++
            }
            while (true) {
                if (device + PACKET_FRAMES > capacity) break
                val chunk = queue.take(0) ?: break
                val speed = drift?.update(queue.bufferedFrames * 1000.0 / RATE, now) ?: 1.0
                maxSpeed = maxOf(maxSpeed, speed)
                device += chunk.frames / speed
                playing = true
                started = true
            }
            if (playing && queue.bufferedFrames == 0L && device <= lowWater) {
                playing = false
                starvations++
                queue.onStarved()
                drift?.onStall(now)
            }
            if (playing) {
                device = (device - RATE / 1000).coerceAtLeast(0.0)
            } else if (started) {
                silent++
            }
            maxLatency = maxOf(maxLatency, ((queue.bufferedFrames + device) * 1000 / RATE).toLong())
            now++
        }
        val dropped = queue.droppedFrames + queue.startTrimmedFrames + queue.trimmedFrames
        return Outcome(dropped * 1000 / RATE, starvations, silent, maxLatency, ((queue.bufferedFrames + device) * 1000 / RATE).toLong(), maxSpeed)
    }

    private val old = AudioTuning().withCushion(300, keepLate = false)
    private val keepLate = AudioTuning().withCushion(300, keepLate = true)

    /** 实测的样子：约每 30 秒一次 330～355ms 的停顿，中间夹一次 906ms 和两次只卡声音的 500ms、1200ms。 */
    private val driveStalls = listOf(
        30_000 to 340, 60_000 to 355, 90_000 to 330, 100_000 to 500, 120_000 to 345,
        150_000 to 906, 180_000 to 340, 200_000 to 1_200, 210_000 to 335, 240_000 to 350, 245_000 to 500,
    )

    @Test
    fun lateDataIsKeptInsteadOfDroppedAndRepeatedStallsAreAbsorbed() {
        val before = simulate(old, driveStalls, 270_000, startBurstMillis = 500)
        val after = simulate(keepLate, driveStalls, 270_000, startBurstMillis = 500, withDrift = false)
        println("旧做法：$before")
        println("留住晚到的数据：$after")
        assertTrue(before.droppedMillis > 500, "旧做法停顿后会丢：$before")
        // 新做法只压回开播时手机预先补发的那批（约 500ms 补发里高出目标的部分），停顿后补来的一块不丢。
        assertTrue(after.droppedMillis <= 500, "新做法只压回开播补发：$after")
        assertTrue(after.starvations < before.starvations, "停顿被余量吸收，放空更少：$before → $after")
        assertTrue(after.silentMillis < before.silentMillis, "空白更少：$before → $after")
        // 没有变速时延迟只升不降，上限是目标加上最长的那次停顿（这里约 1.2 秒）。
        assertTrue(after.maxLatencyMillis <= keepLate.targetTotalMillis + 1_200 + TRACK_MILLIS, "$after")
    }

    @Test
    fun aRestartAfterAPauseIsStillTrimmedButAShortStallIsNot() {
        // 30 秒处手机停 5 秒（暂停）后补发 500ms：照旧压回；60 秒处网络停 400ms：补来的不丢。
        val stalls = listOf(60_000 to 400)
        val pause = simulateWithPause(keepLate, stalls)
        println("暂停后补发 + 网络停顿：$pause")
        assertTrue(pause.endLatencyMillis < keepLate.targetTotalMillis + 400 + TRACK_MILLIS, "$pause")
    }

    /** 30 秒处手机停发 5 秒（暂停）、再开播时补发 500ms，其余同 [simulate]。 */
    private fun simulateWithPause(tuning: AudioTuning, stalls: List<Pair<Int, Int>>): Outcome {
        // 暂停期间不产生数据：用「停顿 5 秒、但停顿里产生的包都不要」表示，补发的 500ms 记在恢复那一刻。
        return simulate(tuning, stalls, 90_000, startBurstMillis = 0, pauseAt = 30_000, pauseMillis = 5_000, burstAfterPauseMillis = 500)
    }

    @Test
    fun theExtraIsWonBackSlowlyOnceTheNetworkCalmsDown() {
        // 前 4.5 分钟照实测卡顿，之后 5 分钟没有停顿（例如换成车机自带热点）。
        val run = simulate(keepLate, driveStalls, 570_000, startBurstMillis = 500)
        val noDrift = simulate(keepLate, driveStalls, 570_000, startBurstMillis = 500, withDrift = false)
        println("留住 + 变速：$run")
        println("留住、不变速：$noDrift")
        assertTrue(run.maxSpeed <= 1.0 + DriftController.MAX_DEVIATION + 1e-9)
        assertTrue(run.droppedMillis <= noDrift.droppedMillis && run.starvations <= noDrift.starvations, "变速不该多丢、多断：$run")
        // 队列收回到目标加死区以内；延迟里还有音轨自己的约 80ms。
        val settled = keepLate.targetTotalMillis + DriftController.DEADBAND_MILLIS.toInt() + TRACK_MILLIS + 20
        assertTrue(run.endLatencyMillis <= settled, "安静下来以后收回到目标附近：$run")
        assertTrue(noDrift.endLatencyMillis > keepLate.targetTotalMillis + 500, "不变速时延迟一直停在高处：$noDrift")
    }

    @Test
    fun aShortPauseFollowedByPreRollRaisesLatencyOnlyUntilItIsWonBack() {
        // 手机停发 0.8 秒（例如切歌）再一口气补发 500ms：不到 2 秒，按晚到的数据留着，延迟先升后收。
        val run = simulate(keepLate, emptyList(), 300_000, pauseAt = 30_000, pauseMillis = 800, burstAfterPauseMillis = 500)
        println("停 0.8 秒后补发 500ms：$run")
        assertTrue(run.maxLatencyMillis <= keepLate.targetTotalMillis + 500 + TRACK_MILLIS + 50, "$run")
        val settled = keepLate.targetTotalMillis + DriftController.DEADBAND_MILLIS.toInt() + TRACK_MILLIS + 20
        assertTrue(run.endLatencyMillis <= settled, "之后收回：$run")
    }

    @Test
    fun aStallLongerThanTwoSecondsIsTreatedAsARestart() {
        // 网络停 3 秒：分不出是不是手机暂停，按重新开播处理，压回目标、接上现在的声音，不把 3 秒前的旧声音放完。
        val run = simulate(keepLate, listOf(30_000 to 3_000), 60_000, withDrift = false)
        println("停 3 秒：$run")
        assertTrue(run.endLatencyMillis <= keepLate.targetTotalMillis + TRACK_MILLIS + 20, "$run")
    }

    @Test
    fun hittingTheCapSkipsAboutASecondNotAllTheWayBack() {
        // 网络停 1.9 秒（延迟升到约 1.9 秒），10 秒后手机停 0.5 秒又一口气补发 1.5 秒：超过上限（目标 + 2 秒），
        // 丢到目标 + 1 秒，不丢回目标。
        val run = simulate(
            keepLate, listOf(30_000 to 1_900), 60_000, withDrift = false,
            pauseAt = 40_000, pauseMillis = 500, burstAfterPauseMillis = 1_500,
        )
        println("撞上限：$run")
        assertTrue(run.droppedMillis in 1..1_500, "只丢超出的那部分：$run")
        assertTrue(run.endLatencyMillis >= keepLate.targetTotalMillis + 900, "留着约 1 秒余量：$run")
        assertTrue(run.maxLatencyMillis <= keepLate.targetTotalMillis + AudioTuning.LATE_HEADROOM_MILLIS + TRACK_MILLIS + 10, "$run")
    }

    @Test
    fun videoStyleSmallHeadroomAbsorbsScanStallsWithoutHighDelay() {
        // 视频投屏时的音乐：目标之上只留 500ms 余量，吸收两次 250ms 的 WiFi 扫描停顿，
        // 不丢数据、不放空，延迟峰值也远低于导航那套（目标之上 2000ms）。
        val video = AudioTuning(
            startMillis = 250, targetMillis = 350, maxMillis = 800, trackMillis = 150,
            startWindowMillis = 0, trimHoldMillis = 600_000, lowLatency = false,
        ).withKeepLateData(500)
        val run = simulate(video, listOf(30_000 to 250, 60_000 to 250), 120_000)
        println("视频小余量：$run")
        assertEquals(0L, run.droppedMillis, "$run")
        assertEquals(0, run.starvations, "$run")
        assertTrue(run.maxLatencyMillis <= 350 + 500 + TRACK_MILLIS + 10, "峰值延迟受小余量约束：$run")
        assertTrue(run.endLatencyMillis <= 350 + DriftController.DEADBAND_MILLIS + TRACK_MILLIS + 10, "结束时收回目标：$run")
    }

    @Test
    fun withoutStallsBothBehaveTheSame() {
        val before = simulate(old, emptyList(), 60_000)
        val after = simulate(keepLate, emptyList(), 60_000)
        assertEquals(0, before.starvations)
        assertEquals(0, after.starvations)
        assertEquals(0L, after.droppedMillis)
        // 新做法在目标上下 50ms 的死区里不变速，延迟和旧做法差不出死区。
        assertTrue(kotlin.math.abs(before.endLatencyMillis - after.endLatencyMillis) <= DriftController.DEADBAND_MILLIS, "$before / $after")
    }

    private companion object {
        const val RATE = 48_000
        const val PACKET_MILLIS = 5
        const val PACKET_FRAMES = RATE / 1000 * PACKET_MILLIS
        const val TRACK_MILLIS = 80
    }
}
