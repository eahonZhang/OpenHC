package io.github.gcbond.openhc.connection

import io.github.gcbond.openhc.core.auth.AuthMode
import io.github.gcbond.openhc.core.session.SessionEvent
import io.github.gcbond.openhc.core.session.VideoParameters

// 投屏段状态：无线会话在投屏阶段的会话事件归并成界面看的一份状态（画面尺寸、第一帧、解码器问题、回控是否就绪）。
// 本文件是纯逻辑，不引用安卓类，由 JVM 单元测试覆盖；接线见 WirelessController / WirelessState。

/** 投屏段的阶段。 */
enum class Phase {
    /** 没在投屏：还没开始、用户点了停止，或者已经结束。 */
    IDLE,

    /** 正在准备一次连接（无线连上之前）。 */
    PREPARING,

    /** 正在连接：会话、认证、协商。 */
    CONNECTING,

    /** 投屏中。 */
    PROJECTING,

    /** 正在断开、收尾。 */
    STOPPING,
}

/** 阶段里更细的一步。 */
enum class Step {
    HANDSHAKE,
    WAITING_AUTH,
    AUTHENTICATING,
    DEVICE_SESSION,
    WAITING_PROJECTION,
    NEGOTIATING,
}

/** 手机选定的投屏参数。 */
data class VideoInfo(val width: Int, val height: Int, val fps: Int, val touchInput: Boolean) {
    companion object {
        fun of(video: VideoParameters) = VideoInfo(video.width, video.height, video.fps, video.touchInput)
    }
}

/** 投屏段状态归并的输入。 */
sealed class ConnectionSignal {
    /** 开始第 [attempt] 次连接。 */
    data class AttemptStarted(val attempt: Int) : ConnectionSignal()

    /** 用户要停止。 */
    object StopRequested : ConnectionSignal()

    class Session(val event: SessionEvent) : ConnectionSignal()

    /** 解码器报的画面尺寸（以码流为准，可能和协商值不同）。 */
    data class VideoSize(val width: Int, val height: Int) : ConnectionSignal()

    /** 解码器建不起来（没有能用的 H.264 解码器等），画面会一直黑着。 */
    data class DecoderProblem(val detail: String) : ConnectionSignal()
}

/** 界面看的投屏段状态。 */
data class ConnectionUiState(
    val phase: Phase = Phase.IDLE,
    val step: Step? = null,
    val video: VideoInfo? = null,
    /** 已收到第一帧。 */
    val firstFrame: Boolean = false,
    /** 回控已就绪（手机接受了 PLAY）且手机接受触摸：可以把触摸发给手机。 */
    val inputReady: Boolean = false,
    /** 解码器报的画面尺寸，0 表示还不知道。 */
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val decoderProblem: String? = null,
    /** 第几次连接（从 1 开始；0 表示还没开始过）。 */
    val attempt: Int = 0,
    /** 用户要求保持连接：从开始到停止都是 true。 */
    val active: Boolean = false,
) {
    override fun toString(): String =
        "ConnectionUiState(phase=$phase, step=$step, attempt=$attempt, active=$active, video=$video, " +
            "firstFrame=$firstFrame, inputReady=$inputReady)"
}

/** 状态归并：纯函数。 */
object ConnectionReducer {

    /** 仍在推进连接的阶段（收尾阶段和空闲时迟到的事件不理）。 */
    private val ATTEMPT_PHASES = setOf(Phase.PREPARING, Phase.CONNECTING, Phase.PROJECTING)

    fun reduce(state: ConnectionUiState, signal: ConnectionSignal): ConnectionUiState = when (signal) {
        is ConnectionSignal.AttemptStarted ->
            ConnectionUiState(phase = Phase.PREPARING, attempt = signal.attempt, active = true)

        ConnectionSignal.StopRequested -> when (state.phase) {
            Phase.IDLE -> state
            else -> state.copy(phase = Phase.STOPPING, step = null, inputReady = false)
        }

        is ConnectionSignal.Session -> onSession(state, signal.event)

        is ConnectionSignal.VideoSize ->
            if (state.phase in ATTEMPT_PHASES) state.copy(videoWidth = signal.width, videoHeight = signal.height) else state

        is ConnectionSignal.DecoderProblem ->
            if (state.phase in ATTEMPT_PHASES) state.copy(decoderProblem = signal.detail) else state
    }

    private fun onSession(state: ConnectionUiState, event: SessionEvent): ConnectionUiState {
        if (state.phase !in ATTEMPT_PHASES) return state
        return when (event) {
            is SessionEvent.ControlListening -> state
            is SessionEvent.PhoneConnected -> state.copy(phase = Phase.CONNECTING, step = Step.HANDSHAKE)
            is SessionEvent.ControlHandshakeCompleted -> state.copy(step = Step.WAITING_AUTH)
            is SessionEvent.AuthStarted ->
                state.copy(step = if (event.mode == AuthMode.PIN_PAIRING) null else Step.AUTHENTICATING)
            is SessionEvent.ShowPinCode -> state
            is SessionEvent.Authenticated -> state.copy(step = Step.DEVICE_SESSION)
            is SessionEvent.DeviceSessionReady -> state.copy(step = Step.WAITING_PROJECTION)
            is SessionEvent.ProjectionRequested -> state.copy(step = Step.NEGOTIATING)
            is SessionEvent.VideoNegotiated ->
                state.copy(phase = Phase.PROJECTING, step = null, video = VideoInfo.of(event.video))
            // PLAY 只在视频和回控两条连接都连上后才发，所以手机接受了 PLAY 就说明回控已就绪。
            SessionEvent.PlayAccepted -> state.copy(inputReady = state.video?.touchInput == true)
            is SessionEvent.VideoStarted -> state.copy(
                phase = Phase.PROJECTING,
                step = null,
                firstFrame = true,
                video = event.video?.let(VideoInfo::of) ?: state.video,
            )
            is SessionEvent.Diagnostic -> state
            SessionEvent.ProjectionPaused -> state
            is SessionEvent.Ended -> state.copy(phase = Phase.STOPPING, step = null, inputReady = false)
        }
    }
}
