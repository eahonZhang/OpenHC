package io.github.gcbond.openhc.audio

import io.github.gcbond.openhc.core.dmsdp.audio.AudioRoute
import io.github.gcbond.openhc.core.dmsdp.audio.AudioStreamInfo
import io.github.gcbond.openhc.core.dmsdp.audio.PhoneCallPhase

/** 由 AudioOutput 在同一把锁下调用。新通话的下行请求可能早于手机通话状态。 */
internal class CallAudioGate {
    private var phase: PhoneCallPhase? = null
    private var modem: AudioStreamInfo? = null

    fun requested(stream: AudioStreamInfo) {
        if (stream.virtualModem) modem = stream
    }

    fun closed(stream: AudioStreamInfo) {
        if (stream === modem) modem = null
    }

    fun phaseChanged(next: PhoneCallPhase) {
        phase = next
        if (next == PhoneCallPhase.IDLE) modem = null
    }

    fun accepts(route: AudioRoute, stream: AudioStreamInfo): Boolean = when {
        route == AudioRoute.CALL && stream.virtualModem -> stream === modem
        route == AudioRoute.CALL || route == AudioRoute.RINGTONE -> phase != PhoneCallPhase.IDLE
        else -> true
    }
}
