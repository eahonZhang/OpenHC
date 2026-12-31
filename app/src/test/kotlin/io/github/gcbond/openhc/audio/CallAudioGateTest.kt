package io.github.gcbond.openhc.audio

import io.github.gcbond.openhc.core.dmsdp.audio.AudioCodec
import io.github.gcbond.openhc.core.dmsdp.audio.AudioRoute
import io.github.gcbond.openhc.core.dmsdp.audio.AudioStreamInfo
import io.github.gcbond.openhc.core.dmsdp.audio.AudioTransport
import io.github.gcbond.openhc.core.dmsdp.audio.PhoneCallPhase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CallAudioGateTest {
    private val gate = CallAudioGate()
    private fun stream(modem: Boolean) =
        AudioStreamInfo("42", 48000, 2, 16, null, AudioCodec.AAC, AudioTransport.UDP, "", modem)

    @Test
    fun allowNewModemBeforeActiveButIgnoreLatePacketsEvenWithReusedId() {
        val old = stream(true)
        gate.phaseChanged(PhoneCallPhase.IDLE)
        gate.requested(old)
        assertTrue(gate.accepts(AudioRoute.CALL, old))
        gate.phaseChanged(PhoneCallPhase.ACTIVE)
        gate.phaseChanged(PhoneCallPhase.IDLE)
        assertFalse(gate.accepts(AudioRoute.CALL, old))
        val next = stream(true)
        gate.requested(next)
        gate.closed(old)
        assertFalse(gate.accepts(AudioRoute.CALL, old))
        assertTrue(gate.accepts(AudioRoute.CALL, next))
        gate.closed(next)
        assertFalse(gate.accepts(AudioRoute.CALL, next))
    }

    @Test
    fun onlyExplicitHangupBlocksOrdinaryCallAndRing() {
        val audio = stream(false)
        assertTrue(gate.accepts(AudioRoute.CALL, audio))
        gate.phaseChanged(PhoneCallPhase.IDLE)
        assertFalse(gate.accepts(AudioRoute.CALL, audio))
        assertFalse(gate.accepts(AudioRoute.RINGTONE, audio))
        assertTrue(gate.accepts(AudioRoute.MEDIA, audio))
        assertTrue(gate.accepts(AudioRoute.NAVIGATION, audio))
        gate.phaseChanged(PhoneCallPhase.RINGING)
        assertTrue(gate.accepts(AudioRoute.RINGTONE, audio))
    }

    @Test
    fun modemCloseDoesNotReleaseAnotherPlayerWithTheSameSessionNumber() {
        val audio = stream(false)
        val oldCall = stream(true)
        val nextCall = stream(true)
        val music = StreamKey(audio, 1L, AudioRoute.MEDIA)
        val call = StreamKey(oldCall, 1L, AudioRoute.CALL)
        val next = StreamKey(nextCall, 1L, AudioRoute.CALL)
        val players = setOf(music, call, next)
        assertEquals(3, players.size)
        assertEquals(listOf(music, next), players.filterNot { it.belongsTo(oldCall) })
        assertEquals(call, StreamKey(oldCall, 1L, AudioRoute.CALL))
    }
}
