package io.github.gcbond.openhc.core.dmsdp

import io.github.gcbond.openhc.core.dmsdp.audio.AudioEvent
import io.github.gcbond.openhc.core.dmsdp.audio.AudioStreamListener
import io.github.gcbond.openhc.core.dmsdp.audio.MicEvent
import io.github.gcbond.openhc.core.dmsdp.audio.MicStreamListener
import kotlin.test.Test
import kotlin.test.assertSame
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VirtualModemFlowTest {
    private val phone = Phone()
    private val session = encryptedSession(Synthetic.config(virtualModem = DmsdpConfig.VirtualModem())).first

    private fun request(method: String, extra: String, body: String = "", type: Int = 9): List<DmsdpOutput> {
        val headers = "$method * DMSDP/1.0\r\nCSeq: 7\r\nServiceID: virmodemmic1\r\n" +
            "ServiceType: $type\r\nDataSessionID: -42\r\nSimple: 1\r\n$extra"
        return session.feed(DmsdpChannel.CONTROL, phone.encryptedText(headers + "Content-Length: " + body.length + "\r\n\r\n" + body))
    }

    @Test
    fun newSpeakerRequestPrecedesFirstDatagramAndClosesTheSameStream() {
        val events = mutableListOf<AudioEvent>()
        val listener = object : AudioStreamListener {
            override fun onAudioEvent(event: AudioEvent) {
                events.add(event)
            }
        }
        val config = Synthetic.config(virtualModem = DmsdpConfig.VirtualModem())
        val receiver = encryptedSession(config, audio = listener).first
        fun trigger(method: String, sessionId: String = "-44"): List<DmsdpOutput> {
            val body = "msdp_trigger_method: $method\r\n"
            val headers = "SET_PARAMETER * DMSDP/1.0\r\nCSeq: 8\r\nServiceID: virmodemspeaker1\r\n" +
                "ServiceType: 10\r\nDataSessionID: $sessionId\r\nSimple: 1\r\nContent-Length: " + body.length + "\r\n\r\n"
            return receiver.feed(DmsdpChannel.CONTROL, phone.encryptedText(headers + body))
        }
        assertTrue(DmsdpAction.OpenVirtualModemSpeakers in trigger("OPTIONS"))
        val stream = events.filterIsInstance<AudioEvent.Requested>().single().stream
        assertTrue(stream.virtualModem)
        receiver.virtualModemSpeakersReady(42004)
        receiver.onConnected(DmsdpChannel.VIRMODEM_SPEAKER, 100010L)
        trigger("TEARDOWN")
        assertSame(stream, events.filterIsInstance<AudioEvent.PeerClosed>().single().stream)
    }

    @Test
    fun capabilityIsAnsweredAndModemSessionOnlyWhenEnabled() {
        fun query(target: DmsdpSession): Boolean {
            val message = """{"service":"virtualModem","subService":"capability","command":1}"""
            val data = phone.encryptedRecord(1, 523, message.toByteArray())
            return target.feed(DmsdpChannel.CONTROL, data).any { it is DmsdpEvent.VirtualModemCapabilityAnswered }
        }
        assertTrue(query(encryptedSession().first))
        assertTrue(query(session))
    }

    @Test
    fun onlySendAfterValidSetupAndStopOnTeardown() {
        val options = "msdp_trigger_method: OPTIONS\r\n"
        assertFalse(DmsdpAction.OpenVirtualModemMic in request("SET_PARAMETER", "", options, 10))
        assertTrue(DmsdpAction.OpenVirtualModemMic in request("SET_PARAMETER", "", options))
        session.virtualModemMicReady(42000)
        fun setup(port: Int) = request("SETUP", "Transport: RTP/AVP/UDP;unicast;client_port=$port--1\r\n")
        request("SETUP", "Transport: RTP/AVP/TCP;unicast;client_port=42002--1\r\n")
        assertFalse(session.virtualModemUplinkActive)
        setup(0)
        assertFalse(session.virtualModemUplinkActive)
        setup(42002)
        assertTrue(session.virtualModemUplinkActive)
        val packet = session.sendMicAudio(ByteArray(100), 0, 100, 100010L)
            .filterIsInstance<DmsdpAction.SendVirtualModemMic>().first()
        assertEquals(42002, packet.port)
        request("SET_PARAMETER", "", "msdp_trigger_method: TEARDOWN\r\n")
        assertFalse(session.virtualModemUplinkActive)
    }

    @Test
    fun uplinkSummaryCountsBytesDropsAndMillis() {
        val micEvents = mutableListOf<MicEvent>()
        val receiver = encryptedSession(
            Synthetic.config(virtualModem = DmsdpConfig.VirtualModem()),
            mic = object : MicStreamListener {
                override fun onMicEvent(event: MicEvent) {
                    micEvents.add(event)
                }
            },
        ).first
        fun feed(method: String, extra: String, body: String = "", cseq: Int = 30): List<DmsdpOutput> {
            val headers = "$method * DMSDP/1.0\r\nCSeq: $cseq\r\nServiceID: virmodemmic1\r\n" +
                "ServiceType: 9\r\nDataSessionID: -62\r\nSimple: 1\r\n$extra"
            return receiver.feed(DmsdpChannel.CONTROL, phone.encryptedText(headers + "Content-Length: " + body.length + "\r\n\r\n" + body))
        }
        assertTrue(DmsdpAction.OpenVirtualModemMic in feed("SET_PARAMETER", "", "msdp_trigger_method: OPTIONS\r\n"))
        receiver.virtualModemMicReady(42100)
        feed("SETUP", "Transport: RTP/AVP/UDP;unicast;client_port=42100--1\r\n", cseq = 31)
        assertTrue(receiver.virtualModemUplinkActive)
        // 长度为 0 的 AAC 帧不合法：丢掉并计数（上行编码默认 AAC，见 micParameters）。
        assertEquals(0, receiver.sendMicAudio(ByteArray(0), 0, 0, 100020L).count { it is DmsdpAction.SendVirtualModemMic })
        // 一个 AAC 帧（1024 采样 ≈ 21ms）：一个 RTP 包；线上字节含帧头与 IV。
        val sent = receiver.sendMicAudio(ByteArray(100), 0, 100, 100030L).filterIsInstance<DmsdpAction.SendVirtualModemMic>()
        assertEquals(1, sent.size)
        assertEquals(42100, sent.single().port)
        feed("SET_PARAMETER", "", "msdp_trigger_method: TEARDOWN\r\n", cseq = 32)
        val summary = micEvents.filterIsInstance<MicEvent.Stopped>().single().summary
        assertEquals(1L, summary.packets)
        assertTrue(summary.bytes > 0)
        assertEquals(21L, summary.audioMillis)
        assertEquals(1L, summary.dropped)
    }

    @Test
    fun triggerWithMismatchedServiceTypeIsIgnored() {
        val body = "msdp_trigger_method: OPTIONS\r\n"
        val headers = "SET_PARAMETER * DMSDP/1.0\r\nCSeq: 9\r\nServiceID: virmodemspeaker1\r\n" +
            "ServiceType: 9\r\nDataSessionID: -46\r\nSimple: 1\r\nContent-Length: " + body.length + "\r\n\r\n"
        val outputs = session.feed(DmsdpChannel.CONTROL, phone.encryptedText(headers + body))
        assertFalse(outputs.any { it is DmsdpAction.OpenVirtualModemSpeakers })
        assertFalse(outputs.any { it is DmsdpEvent.VirtualModemSessionRequested })
    }

    @Test
    fun repeatedSpeakerConnectedDoesNotRebuildDownlink() {
        val events = mutableListOf<AudioEvent>()
        val receiver = encryptedSession(Synthetic.config(virtualModem = DmsdpConfig.VirtualModem()), audio = object : AudioStreamListener {
            override fun onAudioEvent(event: AudioEvent) {
                events.add(event)
            }
        }).first
        val body = "msdp_trigger_method: OPTIONS\r\n"
        val headers = "SET_PARAMETER * DMSDP/1.0\r\nCSeq: 10\r\nServiceID: virmodemspeaker1\r\n" +
            "ServiceType: 10\r\nDataSessionID: -48\r\nSimple: 1\r\nContent-Length: " + body.length + "\r\n\r\n"
        receiver.feed(DmsdpChannel.CONTROL, phone.encryptedText(headers + body))
        receiver.virtualModemSpeakersReady(42006)
        receiver.onConnected(DmsdpChannel.VIRMODEM_SPEAKER, 100010L)
        val second = receiver.onConnected(DmsdpChannel.VIRMODEM_SPEAKER, 100020L)
        assertFalse(second.any { it is DmsdpEvent.VirtualModemSessionEstablished })
    }

    @Test
    fun rejectedSetupClosesSpeakerListener() {
        val receiver = encryptedSession(Synthetic.config(virtualModem = DmsdpConfig.VirtualModem())).first
        val body = "msdp_trigger_method: OPTIONS\r\n"
        val headers = "SET_PARAMETER * DMSDP/1.0\r\nCSeq: 12\r\nServiceID: virmodemspeaker1\r\n" +
            "ServiceType: 10\r\nDataSessionID: -50\r\nSimple: 1\r\nContent-Length: " + body.length + "\r\n\r\n"
        receiver.feed(DmsdpChannel.CONTROL, phone.encryptedText(headers + body))
        val setupOutput = receiver.virtualModemSpeakersReady(42008)
            .filterIsInstance<DmsdpAction.Send>().single()
        val setupText = String(phone.openControlFrame(setupOutput.bytes), Charsets.ISO_8859_1)
        val cseq = setupText.lines().first { it.startsWith("CSeq:", ignoreCase = true) }.substringAfter(':').trim()
        val outputs = receiver.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedText("DMSDP/1.0 400 Bad Request\r\nCSeq: $cseq\r\n\r\n"),
        )
        assertTrue(DmsdpAction.CloseVirtualModemSpeakers in outputs)
    }

    @Test
    fun newSpeakerTriggerFinishesPreviousDownlinkOnce() {
        val events = mutableListOf<AudioEvent>()
        val receiver = encryptedSession(Synthetic.config(virtualModem = DmsdpConfig.VirtualModem()), audio = object : AudioStreamListener {
            override fun onAudioEvent(event: AudioEvent) {
                events.add(event)
            }
        }).first
        fun trigger(sessionId: String) {
            val body = "msdp_trigger_method: OPTIONS\r\n"
            val headers = "SET_PARAMETER * DMSDP/1.0\r\nCSeq: 13\r\nServiceID: virmodemspeaker1\r\n" +
                "ServiceType: 10\r\nDataSessionID: $sessionId\r\nSimple: 1\r\nContent-Length: " + body.length + "\r\n\r\n"
            receiver.feed(DmsdpChannel.CONTROL, phone.encryptedText(headers + body))
        }
        trigger("-52")
        val old = events.filterIsInstance<AudioEvent.Requested>().single().stream
        receiver.virtualModemSpeakersReady(42010)
        receiver.onConnected(DmsdpChannel.VIRMODEM_SPEAKER, 100010L)
        trigger("-54")
        val requests = events.filterIsInstance<AudioEvent.Requested>()
        assertEquals(2, requests.size)
        assertSame(old, requests[0].stream)
        assertEquals("-54", requests[1].stream.dataSessionId)
        assertTrue(requests[1].stream.virtualModem)
        assertEquals(1, events.filterIsInstance<AudioEvent.PeerClosed>().count { it.stream === old })
    }
}
