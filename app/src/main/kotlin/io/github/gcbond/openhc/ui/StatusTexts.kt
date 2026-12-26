package io.github.gcbond.openhc.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.github.gcbond.openhc.R
import io.github.gcbond.openhc.core.auth.AuthFailure
import io.github.gcbond.openhc.core.hisight.HiSightEndReason
import io.github.gcbond.openhc.core.session.EndReason

// 会话结束原因 → 界面文字（无线连接里 WiFi 段结束后沿用这套说法）。

/** 常见原因给一句好懂的话；其余的用会话层自带的说明（已经是中文，不含密钥和设备标识）。 */
@Composable
internal fun sessionEndText(reason: EndReason): String = when (reason) {
    EndReason.LocalStop -> stringResource(R.string.end_user_stop)
    EndReason.ControlHandshakeTimeout -> stringResource(R.string.end_session_handshake_timeout)
    is EndReason.AuthFailed -> when (reason.failure) {
        is AuthFailure.ConnectionClosed -> stringResource(R.string.end_session_auth_closed)
        AuthFailure.NotTrusted -> stringResource(R.string.end_session_not_trusted)
        else -> stringResource(R.string.end_session_auth_failed, reason.failure.toString())
    }
    is EndReason.KeepAliveTimeout -> stringResource(R.string.end_session_keepalive)
    is EndReason.ProjectionEnded -> when (reason.reason) {
        HiSightEndReason.LOCAL_SHUTDOWN -> stringResource(R.string.end_user_stop)
        HiSightEndReason.PEER_TEARDOWN -> stringResource(R.string.end_projection_teardown)
        HiSightEndReason.CONTROL_CLOSED -> stringResource(R.string.end_projection_control_closed)
        HiSightEndReason.VIDEO_CLOSED -> stringResource(R.string.end_projection_video_closed)
        HiSightEndReason.REMOTE_CONTROL_CLOSED -> stringResource(R.string.end_projection_remote_closed)
    }
    is EndReason.ProtocolError, is EndReason.PeerClosed, is EndReason.NetworkError,
    is EndReason.VideoSinkFailed, is EndReason.InternalError,
    -> reason.toString()
}
