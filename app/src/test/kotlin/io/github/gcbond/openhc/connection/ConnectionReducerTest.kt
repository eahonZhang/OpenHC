package io.github.gcbond.openhc.connection

import io.github.gcbond.openhc.core.auth.AuthMode
import io.github.gcbond.openhc.core.dmsdp.KeepAliveMode
import io.github.gcbond.openhc.core.session.EndReason
import io.github.gcbond.openhc.core.session.SessionEvent
import io.github.gcbond.openhc.core.session.VideoParameters
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 投屏段状态归并：开始/停止、会话事件、解码器信号 → 界面状态。测试数据都是合成值。 */
class ConnectionReducerTest {

    private val video = VideoParameters(1280, 720, 60, touchInput = true, keyInput = false, textInput = false)

    private fun run(vararg signals: ConnectionSignal, from: ConnectionUiState = ConnectionUiState()): ConnectionUiState =
        signals.fold(from) { state, signal -> ConnectionReducer.reduce(state, signal) }

    private fun session(event: SessionEvent) = ConnectionSignal.Session(event)

    @Test
    fun startsInIdle() {
        val state = ConnectionUiState()
        assertEquals(Phase.IDLE, state.phase)
        assertFalse(state.active)
        assertNull(state.step)
    }

    @Test
    fun attemptStartedPrepares() {
        val state = run(ConnectionSignal.AttemptStarted(2))
        assertEquals(Phase.PREPARING, state.phase)
        assertEquals(2, state.attempt)
        assertTrue(state.active)
    }

    @Test
    fun sessionStepsMapToPhases() {
        var state = run(ConnectionSignal.AttemptStarted(1))
        state = run(session(SessionEvent.PhoneConnected("192.168.49.2")), from = state)
        assertEquals(Phase.CONNECTING to Step.HANDSHAKE, state.phase to state.step)

        state = run(session(SessionEvent.ControlHandshakeCompleted(encrypted = true)), from = state)
        assertEquals(Phase.CONNECTING to Step.WAITING_AUTH, state.phase to state.step)

        // 免码回连：开始认证
        state = run(session(SessionEvent.AuthStarted(AuthMode.TRUSTED_RECONNECT)), from = state)
        assertEquals(Step.AUTHENTICATING, state.step)

        state = run(session(SessionEvent.Authenticated(AuthMode.TRUSTED_RECONNECT)), from = state)
        assertEquals(Step.DEVICE_SESSION, state.step)

        state = run(session(SessionEvent.DeviceSessionReady(KeepAliveMode.UDP)), from = state)
        assertEquals(Step.WAITING_PROJECTION, state.step)

        state = run(session(SessionEvent.ProjectionRequested(40500)), from = state)
        assertEquals(Step.NEGOTIATING, state.step)

        state = run(session(SessionEvent.VideoNegotiated(video)), from = state)
        assertEquals(Phase.PROJECTING, state.phase)
        assertNull(state.step)
        assertEquals(1280, state.video?.width)
        assertFalse(state.inputReady)
        assertFalse(state.firstFrame)

        state = run(session(SessionEvent.PlayAccepted), from = state)
        assertTrue(state.inputReady, "手机接受 PLAY 且接受触摸：回控就绪")

        state = run(session(SessionEvent.VideoStarted(video)), from = state)
        assertTrue(state.firstFrame)
    }

    @Test
    fun pinPairingHidesStepWhileAuthenticating() {
        var state = run(ConnectionSignal.AttemptStarted(1), session(SessionEvent.PhoneConnected("192.168.49.2")))
        state = run(
            session(SessionEvent.ControlHandshakeCompleted(encrypted = false)),
            session(SessionEvent.AuthStarted(AuthMode.PIN_PAIRING)),
            from = state,
        )
        assertEquals(Phase.CONNECTING, state.phase)
        assertNull(state.step, "配对时界面显示连接码，不显示步骤提示")
    }

    @Test
    fun playAcceptedDoesNotEnableInputWithoutTouch() {
        val noTouch = VideoParameters(1280, 720, 30, touchInput = false, keyInput = false, textInput = false)
        val state = run(
            ConnectionSignal.AttemptStarted(1),
            session(SessionEvent.PhoneConnected("192.168.49.2")),
            session(SessionEvent.VideoNegotiated(noTouch)),
            session(SessionEvent.PlayAccepted),
        )
        assertFalse(state.inputReady)
    }

    @Test
    fun videoSizeAndDecoderProblemUpdateDuringAttempt() {
        var state = run(ConnectionSignal.AttemptStarted(1))
        state = run(ConnectionSignal.VideoSize(1280, 704), ConnectionSignal.DecoderProblem("合成问题"), from = state)
        assertEquals(1280, state.videoWidth)
        assertEquals(704, state.videoHeight)
        assertEquals("合成问题", state.decoderProblem)

        val idle = run(ConnectionSignal.VideoSize(1280, 704), ConnectionSignal.DecoderProblem("合成问题"))
        assertEquals(0, idle.videoWidth)
        assertNull(idle.decoderProblem)
    }

    @Test
    fun stopRequestedStopsAndIgnoresLateSignals() {
        var state = run(ConnectionSignal.AttemptStarted(1), session(SessionEvent.PhoneConnected("192.168.49.2")))
        state = run(ConnectionSignal.StopRequested, from = state)
        assertEquals(Phase.STOPPING, state.phase)
        assertNull(state.step)
        assertFalse(state.inputReady)

        val after = run(
            session(SessionEvent.VideoNegotiated(video)),
            session(SessionEvent.VideoStarted(video)),
            ConnectionSignal.VideoSize(1280, 720),
            ConnectionSignal.DecoderProblem("迟到"),
            from = state,
        )
        assertEquals(state, after, "收尾阶段和空闲时迟到的事件不理")
        assertEquals(state, run(ConnectionSignal.StopRequested, from = state))

        val idle = run(ConnectionSignal.StopRequested)
        assertEquals(Phase.IDLE, idle.phase)
    }

    @Test
    fun endedMovesToStopping() {
        var state = run(
            ConnectionSignal.AttemptStarted(1),
            session(SessionEvent.PhoneConnected("192.168.49.2")),
            session(SessionEvent.VideoNegotiated(video)),
            session(SessionEvent.VideoStarted(video)),
        )
        state = run(session(SessionEvent.Ended(EndReason.LocalStop)), from = state)
        assertEquals(Phase.STOPPING, state.phase)
        assertNull(state.step)
        assertFalse(state.inputReady)
        assertTrue(state.firstFrame, "已收到的首帧信息保留")
    }
}
