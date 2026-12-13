package app.pillion.aa

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AaProtocolTest {

    private fun hex(s: String): ByteArray =
        s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun protoVarintsAndStrings() {
        val b = ProtoWriter().uint(1, 150).string(2, "testing").bool(3, true).toByteArray()
        assertContentEquals(hex("08 96 01 12 07 74 65 73 74 69 6e 67 18 01"), b)
    }

    @Test
    fun protoNegativeInt32IsTenBytes() {
        val b = ProtoWriter().int32(2, -1).toByteArray()
        assertContentEquals(hex("10 ff ff ff ff ff ff ff ff ff 01"), b)
        assertEquals(-1, ProtoMessage.parse(b).int(2))
    }

    @Test
    fun protoRoundTripNestedAndRepeated() {
        val b = ProtoWriter()
            .message(1) { uint(1, 5) }
            .message(1) { uint(1, 7) }
            .uint(3, 65536)
            .uint(3, 4)
            .toByteArray()
        val m = ProtoMessage.parse(b)
        assertEquals(listOf(5, 7), m.messages(1).map { it.int(1) })
        assertEquals(listOf(65536L, 4L), m.longs(3))
    }

    @Test
    fun plainFrameLayout() {
        // Version request: ch0, flags 3, len 6 (type + 4), type 1, payload 00 01 00 02.
        val f = AapFrame.plain(AaChannel.CONTROL, AaType.VERSION_REQUEST, AaMessages.VERSION_REQUEST_PAYLOAD)
        assertContentEquals(hex("00 03 00 06 00 01 00 01 00 02"), f)
        // Auth complete is the well-known `0 3 0 4 0 4 8 0`.
        assertContentEquals(
            hex("00 03 00 04 00 04 08 00"),
            AapFrame.plain(AaChannel.CONTROL, AaType.AUTH_COMPLETE, AaMessages.AUTH_COMPLETE_PAYLOAD),
        )
    }

    @Test
    fun encryptedFlags() {
        assertEquals(0x0b, AapFrame.encryptedFlags(AaChannel.CONTROL, AaType.PING_RESPONSE))
        assertEquals(0x0f, AapFrame.encryptedFlags(AaChannel.SENSOR, AaType.CHANNEL_OPEN_RESPONSE))
        assertEquals(0x0b, AapFrame.encryptedFlags(AaChannel.VIDEO, AaType.MEDIA_ACK))
    }

    @Test
    fun headerParsing() {
        val h = AapFrame.parseHeader(hex("02 09 12 34"))
        assertEquals(2, h.channel)
        assertTrue(h.isFirst && !h.isLast && h.isEncrypted)
        assertEquals(0x1234, h.length)
        assertEquals(4, h.extraHeader)
        assertEquals(0, AapFrame.parseHeader(hex("02 0b 00 10")).extraHeader)
    }

    @Test
    fun reassemblesFragments() {
        val r = AapReassembler()
        val first = AapFrame.Header(2, 0x09, 0)
        val middle = AapFrame.Header(2, 0x08, 0)
        val last = AapFrame.Header(2, 0x0a, 0)
        assertNull(r.accept(first, hex("00 00 aa bb")))
        assertNull(r.accept(middle, hex("cc")))
        val msg = assertNotNull(r.accept(last, hex("dd ee")))
        assertEquals(2, msg.channel)
        assertEquals(0, msg.type)
        assertContentEquals(hex("aa bb cc dd ee"), msg.payload)
        // Single-fragment on another channel is independent.
        val single = assertNotNull(r.accept(AapFrame.Header(0, 0x0b, 0), hex("00 0b 08 01")))
        assertEquals(AaType.PING_REQUEST, single.type)
        // A stray continuation is dropped.
        assertNull(r.accept(last, hex("01 02")))
    }

    @Test
    fun versionResponse() {
        val v = assertNotNull(AaMessages.parseVersionResponse(hex("00 01 00 07 00 00")))
        assertEquals(1, v.major)
        assertEquals(7, v.minor)
        assertEquals(0, v.status)
        assertEquals(-1, AaMessages.parseVersionResponse(hex("00 01 00 07 ff ff"))!!.status)
    }

    @Test
    fun dashMargins() {
        // Tracer: 640x360 (16:9) → AA lays out 800x450 inside 800x480.
        val c = AaVideoConfig.forDash(640, 360, 160)
        assertEquals(0, c.marginWidth)
        assertEquals(30, c.marginHeight)
        assertEquals(800, c.contentWidth)
        assertEquals(450, c.contentHeight)
        // A 2:1 dash (480x240) → 800x400.
        assertEquals(80, AaVideoConfig.forDash(480, 240, 160).marginHeight)
        // A narrower 4:3 dash → pads the sides.
        val n = AaVideoConfig.forDash(640, 480, 160)
        assertEquals(160, n.marginWidth)
        assertEquals(0, n.marginHeight)
    }

    @Test
    fun serviceDiscoveryAdvertisesVideoAndKeys() {
        val video = AaVideoConfig.forDash(640, 360, 140)
        val out = AaMessages.serviceDiscoveryResponse(video, AaIdentity())
        assertEquals(AaType.SERVICE_DISCOVERY_RESPONSE, out.type)
        val m = ProtoMessage.parse(out.payload)
        val services = m.messages(1)
        assertEquals(
            listOf(AaChannel.SENSOR, AaChannel.VIDEO, AaChannel.INPUT, AaChannel.AUDIO_SYSTEM, AaChannel.MIC),
            services.map { it.int(1) },
        )
        val vcfg = services[1].message(3)!!.messages(4).single()
        assertEquals(1, vcfg.int(1))
        assertEquals(30, vcfg.int(4))
        assertEquals(140, vcfg.int(5))
        assertEquals(AaKey.SUPPORTED.map { it.toLong() }, services[2].message(4)!!.longs(1))
        assertEquals("Pillion", m.string(14))
    }

    private class RecordingSink : AaSessionLogic.Sink {
        val sent = mutableListOf<AaOutgoing>()
        val video = mutableListOf<ByteArray>()
        var ended: Pair<String, Boolean>? = null
        var projecting = false
        override fun send(message: AaOutgoing) { sent += message }
        override fun onVideo(data: ByteArray, offset: Int, length: Int, codecConfig: Boolean) {
            video += data.copyOfRange(offset, offset + length)
        }
        override fun onProjecting() { projecting = true }
        override fun onEnded(reason: String, userExit: Boolean) { ended = reason to userExit }
    }

    @Test
    fun sessionFlow() {
        val sink = RecordingSink()
        val logic = AaSessionLogic(AaVideoConfig.forDash(640, 360, 160), AaIdentity(), sink)

        logic.handle(AapMessage(0, AaType.SERVICE_DISCOVERY_REQUEST, ByteArray(0)))
        assertEquals(AaType.SERVICE_DISCOVERY_RESPONSE, sink.sent.last().type)

        // Sensor channel open → open response + unrestricted driving status.
        logic.handle(AapMessage(AaChannel.SENSOR, AaType.CHANNEL_OPEN_REQUEST, ByteArray(0)))
        assertEquals(AaType.CHANNEL_OPEN_RESPONSE, sink.sent[sink.sent.size - 2].type)
        val ds = sink.sent.last()
        assertEquals(AaType.SENSOR_EVENT, ds.type)
        assertEquals(0, ProtoMessage.parse(ds.payload).message(13)!!.int(1))

        // Night sensor start → reports current night value; later toggles are pushed.
        logic.handle(AapMessage(AaChannel.SENSOR, AaType.SENSOR_START_REQUEST, ProtoWriter().uint(1, AaSensor.NIGHT).toByteArray()))
        sink.sent.clear()
        logic.setNight(true)
        assertTrue(ProtoMessage.parse(sink.sent.single().payload).message(10)!!.bool(1))

        // Video setup → config + unsolicited focus gain.
        sink.sent.clear()
        logic.handle(AapMessage(AaChannel.VIDEO, AaType.MEDIA_SETUP, ProtoWriter().uint(1, 3).toByteArray()))
        assertEquals(listOf(AaType.MEDIA_CONFIG, AaType.VIDEO_FOCUS_NOTIFICATION), sink.sent.map { it.type })
        assertTrue(sink.projecting)

        logic.handle(AapMessage(AaChannel.VIDEO, AaType.MEDIA_START, ProtoWriter().uint(1, 42).uint(2, 0).toByteArray()))
        sink.sent.clear()
        // A data frame with an 8-byte timestamp then Annex-B.
        val frame = hex("00 00 00 00 00 00 00 01 00 00 00 01 65 88")
        logic.handle(AapMessage(AaChannel.VIDEO, AaType.MEDIA_DATA, frame))
        assertContentEquals(hex("00 00 00 01 65 88"), sink.video.single())
        val ack = ProtoMessage.parse(sink.sent.single().payload)
        assertEquals(42, ack.int(1))

        // Exit in Android Auto.
        logic.handle(AapMessage(AaChannel.VIDEO, AaType.VIDEO_FOCUS_REQUEST, ProtoWriter().uint(1, 0).uint(2, 2).toByteArray()))
        assertEquals(true, sink.ended?.second)
    }

    @Test
    fun keyAndRotaryEvents() {
        val k = ProtoMessage.parse(AaMessages.keyEvent(AaKey.DPAD_CENTER, down = true, longPress = false, timestampUs = 5).payload)
        assertEquals(5L, k.long(1))
        val key = k.message(4)!!.messages(1).single()
        assertEquals(23, key.int(1))
        assertTrue(key.bool(2))

        val r = ProtoMessage.parse(AaMessages.rotary(-1, 9).payload)
        val rel = r.message(6)!!.messages(1).single()
        assertEquals(65536, rel.int(1))
        assertEquals(-1, rel.int(2))
    }
}
