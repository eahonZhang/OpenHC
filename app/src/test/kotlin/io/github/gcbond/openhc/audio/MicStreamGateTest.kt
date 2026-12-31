package io.github.gcbond.openhc.audio

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MicStreamGateTest {
    @Test
    fun queuedAudioCannotCrossFromVoiceToCallOrBack() {
        val streams = MicStreamGate()
        val voice = streams.begin()
        assertTrue(voice())
        val call = streams.begin()
        assertFalse(voice())
        assertTrue(call())
        streams.stop()
        assertFalse(call())
        val resumed = streams.begin()
        assertTrue(resumed())
        assertFalse(voice())
        assertFalse(call())
    }
}
