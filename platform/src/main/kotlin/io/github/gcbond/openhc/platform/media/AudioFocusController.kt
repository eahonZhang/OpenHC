package io.github.gcbond.openhc.platform.media

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import java.io.Closeable
import java.util.EnumMap

/**
 * 按 [AudioFocusPolicy] 的决定向系统申请、放弃音频焦点，把系统的焦点变化交回给它。
 *
 * - 线程：所有方法任意线程调用、不阻塞；决策和安卓调用都在自己的线程上串行做，[Listener] 也在那个线程上回调。
 * - 安卓 8.0 起每个用途一份 `AudioFocusRequest`（带音轨同样的 AudioAttributes；媒体允许「稍后给」，
 *   压低交给系统做）；更低的版本用老接口按流类型申请，压低由我们自己做。
 * - [close] 放掉全部焦点、停线程；之后的调用都不再生效。
 */
class AudioFocusController(context: Context, private val listener: Listener) : Closeable {

    interface Listener {
        /** 这个用途的播放器该用的音量（0～1）。 */
        fun onVolume(usage: AudioUsage, volume: Float)

        /** 要告诉手机的焦点变化。 */
        fun onPhoneChange(change: AudioFocusPolicy.PhoneChange)

        /** 一行中文日志。 */
        fun onLog(message: String)

        /**
         * 媒体焦点是不是由我们替手机拿着（见 [AudioFocusPolicy.holds]），变化时回调一次；[close] 时报 false。
         * 例如媒体按钮会话只在拿着时存在，免得车机收音机在放时方向盘键被我们拿走。
         */
        fun onMediaFocus(held: Boolean) {}
    }

    private val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val thread = HandlerThread("OpenHC-AudioFocus").also { it.start() }
    private val handler = Handler(thread.looper)
    private val policy = AudioFocusPolicy(systemDucks = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)

    // 以下只在自己的线程上访问。
    private val listeners = EnumMap<AudioUsage, AudioManager.OnAudioFocusChangeListener>(AudioUsage::class.java)
    private val requests = EnumMap<AudioUsage, Any>(AudioUsage::class.java)
    private var closed = false
    private var mediaHeld = false
    private val tick = Runnable { step { policy.onTick(now()) } }

    /** 上一次记下的车机音频状态（模式、各路音量、输出、蓝牙 HFP/A2DP），变了才再记一行。 */
    private var audioStateNote = ""

    /** 定时看车机音频状态：通话时音频模式、SCO、铃声/通话/媒体流音量有没有变，给排查留现场。 */
    private val audioStateTick = object : Runnable {
        override fun run() {
            if (closed) return
            reportAudioState()
            handler.postDelayed(this, AUDIO_STATE_POLL_MS)
        }
    }

    init {
        handler.postDelayed(audioStateTick, 0)
    }

    /** 手机要这个用途的焦点；[gain] 是它要的类型（null 按用途的默认）。 */
    fun phoneRequested(usage: AudioUsage, gain: AudioFocusPolicy.Gain? = null) = post { policy.phoneRequested(usage, now(), gain) }

    fun phoneAbandoned(usage: AudioUsage) = post { policy.phoneAbandoned(usage, now()) }

    fun phoneAbandonedAll() = post { policy.phoneAbandonedAll(now()) }

    fun soundStarted(usage: AudioUsage) = post { policy.soundStarted(usage, now()) }

    fun soundStopped(usage: AudioUsage) = post { policy.soundStopped(usage, now()) }

    /** 一次数据会话被手机拆掉：放掉焦点（通话中钉住的通话焦点除外，手机重新出声时会再要）。 */
    fun dataSessionEnded() = post { policy.dataSessionEnded() }

    /** 手机报通话状态（来电、通话中、挂断）。 */
    fun callStateChanged(phase: AudioFocusPolicy.CallPhase) = post { policy.callStateChanged(phase, now()) }

    /**
     * 手机报语音助手在用 / 空闲。[separate] 表示助手的声音是不是单独走了一路：只有分流时才压低媒体，
     * 不分流时回答混在媒体里，压低它等于把回答自己也变小。
     */
    fun assistantStateChanged(active: Boolean, separate: Boolean = false) =
        post { policy.assistantStateChanged(active, now(), separate) }

    override fun close() {
        handler.post {
            if (!closed) {
                execute(policy.releaseAll())
                reportMediaFocus()
                closed = true
            }
            thread.quitSafely()
        }
    }

    // ---------------- 自己的线程 ----------------

    private fun post(block: () -> List<AudioFocusPolicy.Command>) {
        handler.post { step(block) }
    }

    /** 跑一步决策、执行它给出的动作，再按下一次到期时间排好定时。 */
    private fun step(block: () -> List<AudioFocusPolicy.Command>) {
        if (closed) return
        execute(block())
        reportMediaFocus()
        handler.removeCallbacks(tick)
        policy.nextDeadlineMillis?.let { at -> handler.postDelayed(tick, (at - now()).coerceAtLeast(0)) }
    }

    private fun reportMediaFocus() {
        val held = policy.holds(AudioUsage.MEDIA)
        if (held == mediaHeld) return
        mediaHeld = held
        listener.onMediaFocus(held)
    }

    private fun execute(commands: List<AudioFocusPolicy.Command>) {
        for (command in commands) {
            when (command) {
                is AudioFocusPolicy.Command.Request -> {
                    val result = request(command.usage, command.gain)
                    listener.onLog("音频焦点：$command → ${result.label()}${ringtoneStreamNote(command.usage)}")
                    execute(policy.requestResult(command.usage, result, now()))
                }
                is AudioFocusPolicy.Command.Abandon -> {
                    abandon(command.usage)
                    listener.onLog("音频焦点：$command")
                }
                is AudioFocusPolicy.Command.Volume -> {
                    listener.onLog("音频焦点：$command${ringtoneStreamNote(command.usage)}")
                    listener.onVolume(command.usage, command.level.volume)
                }
                is AudioFocusPolicy.Command.NotifyPhone -> {
                    listener.onLog("音频焦点：$command")
                    listener.onPhoneChange(command.change)
                }
            }
        }
    }

    private fun request(usage: AudioUsage, gain: AudioFocusPolicy.Gain): AudioFocusPolicy.Result {
        val manager = audioManager ?: return AudioFocusPolicy.Result.FAILED
        val androidGain = when (gain) {
            AudioFocusPolicy.Gain.GAIN -> AudioManager.AUDIOFOCUS_GAIN
            AudioFocusPolicy.Gain.TRANSIENT -> AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
            AudioFocusPolicy.Gain.TRANSIENT_EXCLUSIVE -> AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
            AudioFocusPolicy.Gain.TRANSIENT_MAY_DUCK -> AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
        }
        val code = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val request = AudioFocusRequest.Builder(androidGain)
                    .setAudioAttributes(usage.attributes())
                    .setAcceptsDelayedFocusGain(usage == AudioUsage.MEDIA)
                    .setWillPauseWhenDucked(false)
                    .setOnAudioFocusChangeListener(listenerFor(usage), handler)
                    .build()
                requests[usage] = request
                manager.requestAudioFocus(request)
            } else {
                @Suppress("DEPRECATION")
                manager.requestAudioFocus(listenerFor(usage), streamOf(usage), androidGain)
            }
        } catch (e: RuntimeException) {
            listener.onLog("音频焦点：申请${usage.label}出错（${e.javaClass.simpleName}：${e.message}），按被拒绝处理")
            AudioManager.AUDIOFOCUS_REQUEST_FAILED
        }
        return when (code) {
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> AudioFocusPolicy.Result.GRANTED
            AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> AudioFocusPolicy.Result.DELAYED
            else -> AudioFocusPolicy.Result.FAILED
        }
    }

    private fun abandon(usage: AudioUsage) {
        val manager = audioManager ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                (requests.remove(usage) as? AudioFocusRequest)?.let { manager.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                listeners[usage]?.let { manager.abandonAudioFocus(it) }
            }
        } catch (e: RuntimeException) {
            listener.onLog("音频焦点：放弃${usage.label}出错（${e.javaClass.simpleName}：${e.message}）")
        }
    }

    /** 每个用途一个回调对象：系统按它区分是谁的焦点。回调转到自己的线程上交给决策。 */
    private fun listenerFor(usage: AudioUsage): AudioManager.OnAudioFocusChangeListener = listeners.getOrPut(usage) {
        AudioManager.OnAudioFocusChangeListener { change ->
            handler.post {
                val mapped = changeOf(change)
                listener.onLog("音频焦点：系统通知${usage.label} ${describe(change)}")
                if (mapped != null) step { policy.focusChanged(usage, mapped, now()) }
            }
        }
    }

    private fun now(): Long = SystemClock.elapsedRealtime()

    /** 车机音频状态变了就记一行（模式、铃声/通话/媒体流音量、当前输出、蓝牙 HFP/A2DP 连接状态）。 */
    private fun reportAudioState() {
        val manager = audioManager ?: return
        val note = try {
            carAudioState(manager)
        } catch (e: RuntimeException) {
            return
        }
        if (note == audioStateNote) return
        audioStateNote = note
        listener.onLog("车机音频状态：$note")
    }

    @Suppress("DEPRECATION")
    private fun carAudioState(manager: AudioManager): String = buildString {
        append("模式 ").append(modeLabel(manager.mode))
        append("，铃声流 ").append(streamVolume(manager, AudioManager.STREAM_RING))
        append("，通话音流 ").append(streamVolume(manager, AudioManager.STREAM_VOICE_CALL))
        append("，媒体流 ").append(streamVolume(manager, AudioManager.STREAM_MUSIC))
        append("，输出 ").append(outputLabels(manager).ifEmpty { listOf("无") }.joinToString("＋"))
        val adapter = try {
            BluetoothAdapter.getDefaultAdapter()
        } catch (e: RuntimeException) {
            null
        }
        if (adapter != null) {
            append("，蓝牙 HFP ").append(profileLabel(profileState(adapter, BluetoothProfile.HEADSET)))
            append("／A2DP ").append(profileLabel(profileState(adapter, BluetoothProfile.A2DP)))
        }
    }

    private fun streamVolume(manager: AudioManager, stream: Int): String = try {
        "${manager.getStreamVolume(stream)}/${manager.getStreamMaxVolume(stream)}"
    } catch (e: RuntimeException) {
        "未知"
    }

    private fun outputLabels(manager: AudioManager): List<String> {
        val devices = try {
            manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        } catch (e: RuntimeException) {
            return emptyList()
        }
        return devices.map { outputLabel(it.type) }.distinct()
    }

    private fun outputLabel(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "扬声器"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "听筒"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "蓝牙SCO"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "蓝牙A2DP"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "有线耳麦"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "有线耳机"
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB音频"
        AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_LINE_DIGITAL -> "线路输出"
        else -> "类型$type"
    }

    private fun modeLabel(mode: Int): String = when (mode) {
        AudioManager.MODE_NORMAL -> "正常"
        AudioManager.MODE_RINGTONE -> "响铃"
        AudioManager.MODE_IN_CALL -> "通话（MODE_IN_CALL）"
        AudioManager.MODE_IN_COMMUNICATION -> "通信（MODE_IN_COMMUNICATION）"
        else -> "模式$mode"
    }

    /** app 清单已声明 BLUETOOTH_CONNECT；没授予时这里抛的 SecurityException 会被接住，显示「未知」。 */
    @SuppressLint("MissingPermission")
    private fun profileState(adapter: BluetoothAdapter, profile: Int): Int = try {
        adapter.getProfileConnectionState(profile)
    } catch (e: RuntimeException) {
        -1
    }

    private fun profileLabel(state: Int): String = when (state) {
        BluetoothProfile.STATE_CONNECTED -> "已连"
        BluetoothProfile.STATE_CONNECTING -> "连接中"
        BluetoothProfile.STATE_DISCONNECTING -> "断开中"
        BluetoothProfile.STATE_DISCONNECTED -> "未连"
        else -> "未知"
    }

    /**
     * 铃声这一路附带车机铃声流、媒体流现在的音量，给日志看：我们只调音轨音量（`setVolume`），
     * 铃声实际响度还乘车机铃声流（[AudioManager.STREAM_RING]）的音量，为零时日志里也是「铃声音量：正常」却听不见。
     */
    private fun ringtoneStreamNote(usage: AudioUsage): String {
        if (usage != AudioUsage.RINGTONE) return ""
        val manager = audioManager ?: return ""
        return try {
            val ring = AudioManager.STREAM_RING
            val music = AudioManager.STREAM_MUSIC
            "，车机铃声流音量 ${manager.getStreamVolume(ring)}/${manager.getStreamMaxVolume(ring)}" +
                "（媒体流 ${manager.getStreamVolume(music)}/${manager.getStreamMaxVolume(music)}）"
        } catch (e: RuntimeException) {
            ""
        }
    }

    private companion object {
        /** 多久看一次车机音频状态（只在变化时记一行）。 */
        const val AUDIO_STATE_POLL_MS = 1_000L

        fun streamOf(usage: AudioUsage): Int = when (usage) {
            AudioUsage.CALL -> AudioManager.STREAM_VOICE_CALL
            AudioUsage.RINGTONE -> AudioManager.STREAM_RING
            else -> AudioManager.STREAM_MUSIC
        }

        fun changeOf(change: Int): AudioFocusPolicy.Change? = when (change) {
            AudioManager.AUDIOFOCUS_GAIN, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT,
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE,
            -> AudioFocusPolicy.Change.GAIN
            AudioManager.AUDIOFOCUS_LOSS -> AudioFocusPolicy.Change.LOSS
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> AudioFocusPolicy.Change.LOSS_TRANSIENT
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> AudioFocusPolicy.Change.LOSS_TRANSIENT_CAN_DUCK
            else -> null
        }

        fun describe(change: Int): String = when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> "长期失去焦点"
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> "暂时失去焦点"
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> "暂时失去焦点（可压低）"
            else -> if (change > 0) "拿回焦点" else "焦点变化 $change"
        }

        fun AudioFocusPolicy.Result.label(): String = when (this) {
            AudioFocusPolicy.Result.GRANTED -> "拿到"
            AudioFocusPolicy.Result.DELAYED -> "要等（稍后给）"
            AudioFocusPolicy.Result.FAILED -> "被拒绝"
        }
    }
}
