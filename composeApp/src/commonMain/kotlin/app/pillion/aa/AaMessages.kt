package app.pillion.aa

/** Channel (service) ids Pillion advertises. Android Auto opens one channel per advertised service. */
object AaChannel {
    const val CONTROL = 0
    const val SENSOR = 1
    const val VIDEO = 2
    const val INPUT = 3
    const val AUDIO_SYSTEM = 5
    const val MIC = 7

    fun name(ch: Int) = when (ch) {
        CONTROL -> "CONTROL"
        SENSOR -> "SENSOR"
        VIDEO -> "VIDEO"
        INPUT -> "INPUT"
        AUDIO_SYSTEM -> "AUDIO_SYSTEM"
        MIC -> "MIC"
        else -> "CH$ch"
    }
}

/** Message type ids. Control (1..26) are valid on any channel; media/sensor/input share 0x8000+. */
object AaType {
    // control
    const val VERSION_REQUEST = 1
    const val VERSION_RESPONSE = 2
    const val SSL_HANDSHAKE = 3
    const val AUTH_COMPLETE = 4
    const val SERVICE_DISCOVERY_REQUEST = 5
    const val SERVICE_DISCOVERY_RESPONSE = 6
    const val CHANNEL_OPEN_REQUEST = 7
    const val CHANNEL_OPEN_RESPONSE = 8
    const val CHANNEL_CLOSE = 9
    const val PING_REQUEST = 11
    const val PING_RESPONSE = 12
    const val NAV_FOCUS_REQUEST = 13
    const val NAV_FOCUS_NOTIFICATION = 14
    const val BYEBYE_REQUEST = 15
    const val BYEBYE_RESPONSE = 16
    const val VOICE_SESSION = 17
    const val AUDIO_FOCUS_REQUEST = 18
    const val AUDIO_FOCUS_NOTIFICATION = 19

    // media (video/audio/mic channels)
    const val MEDIA_DATA = 0
    const val MEDIA_CODEC_CONFIG = 1
    const val MEDIA_SETUP = 0x8000
    const val MEDIA_START = 0x8001
    const val MEDIA_STOP = 0x8002
    const val MEDIA_CONFIG = 0x8003
    const val MEDIA_ACK = 0x8004
    const val MIC_REQUEST = 0x8005
    const val MIC_RESPONSE = 0x8006
    const val VIDEO_FOCUS_REQUEST = 0x8007
    const val VIDEO_FOCUS_NOTIFICATION = 0x8008

    // sensor channel
    const val SENSOR_START_REQUEST = 0x8001
    const val SENSOR_START_RESPONSE = 0x8002
    const val SENSOR_EVENT = 0x8003

    // input channel
    const val INPUT_EVENT = 0x8001
    const val INPUT_BINDING_REQUEST = 0x8002
    const val INPUT_BINDING_RESPONSE = 0x8003

    fun isControl(type: Int) = type in 1..26
}

/** Android keycodes Android Auto understands from a head unit (plus its rotary "scroll wheel" code). */
object AaKey {
    const val HOME = 3
    const val BACK = 4
    const val DPAD_UP = 19
    const val DPAD_DOWN = 20
    const val DPAD_LEFT = 21
    const val DPAD_RIGHT = 22
    const val DPAD_CENTER = 23
    const val SEARCH = 84 // Assistant / voice button
    const val ROTARY = 65536 // relative "scroll wheel" — drives focus navigation on non-touch dashes

    val SUPPORTED = listOf(ROTARY, DPAD_UP, DPAD_DOWN, DPAD_LEFT, DPAD_RIGHT, DPAD_CENTER, BACK, HOME, SEARCH)
}

/** Sensor type ids (subset). */
object AaSensor {
    const val NIGHT = 10
    const val DRIVING_STATUS = 13
    const val DRIVING_UNRESTRICTED = 0
}

/** The video stream Android Auto renders for us, and the margins that shape its UI to the dash. */
data class AaVideoConfig(
    /** Proto enum: 1 = 800x480, 2 = 1280x720, 3 = 1920x1080. */
    val resolution: Int = RES_800x480,
    val width: Int = 800,
    val height: Int = 480,
    val density: Int = 160,
    val marginWidth: Int = 0,
    val marginHeight: Int = 0,
    /** Proto enum: 1 = 60 fps, 2 = 30 fps. */
    val frameRate: Int = FPS_30,
) {
    /** The area Android Auto actually draws its UI into (the rest is margin, cropped away). */
    val contentWidth get() = width - marginWidth
    val contentHeight get() = height - marginHeight

    companion object {
        const val RES_800x480 = 1
        const val RES_1280x720 = 2
        const val FPS_60 = 1
        const val FPS_30 = 2

        /**
         * An 800x480 stream whose UI area matches the dash's aspect ratio (e.g. 640x360 → 800x450, so
         * marginHeight = 30). Android Auto centres its UI inside the margins.
         */
        fun forDash(dashWidth: Int, dashHeight: Int, density: Int): AaVideoConfig {
            val w = 800
            val h = 480
            var mw = 0
            var mh = 0
            if (dashWidth > 0 && dashHeight > 0) {
                // Compare w/h with dash aspect using integer cross-multiplication.
                if (w.toLong() * dashHeight > h.toLong() * dashWidth) {
                    // stream is wider than the dash → pad the sides
                    val contentW = (h.toLong() * dashWidth / dashHeight).toInt()
                    mw = (w - contentW).coerceAtLeast(0) and 1.inv()
                } else {
                    val contentH = (w.toLong() * dashHeight / dashWidth).toInt()
                    mh = (h - contentH).coerceAtLeast(0) and 1.inv()
                }
            }
            return AaVideoConfig(RES_800x480, w, h, density, mw, mh, FPS_30)
        }
    }
}

/** How we describe ourselves to Android Auto (shown in its "connected cars" list). */
data class AaIdentity(
    val make: String = "Pillion",
    val model: String = "Dash",
    val year: String = "2026",
    val vehicleId: String = "pillion",
    val headUnitMake: String = "Pillion",
    val headUnitModel: String = "Pillion Dash",
    val swBuild: String = "1",
    val swVersion: String = "1.0",
    val displayName: String = "Pillion",
)

/** A message to send: plaintext proto [payload] of [type] on [channel]. */
class AaOutgoing(val channel: Int, val type: Int, val payload: ByteArray) {
    override fun toString() = "AaOutgoing(ch=${AaChannel.name(channel)}, type=$type, ${payload.size} B)"
}

/** Builders and parsers for every message Pillion sends or reads. Pure functions — unit-tested. */
object AaMessages {
    /** Protocol version we ask for: 1.2 (what every open head unit uses; the phone answers with its own). */
    val VERSION_REQUEST_PAYLOAD = byteArrayOf(0, 1, 0, 2)

    /** AuthResponse{status=0} — sent in clear right after the TLS handshake. */
    val AUTH_COMPLETE_PAYLOAD = byteArrayOf(0x08, 0x00)

    data class Version(val major: Int, val minor: Int, val status: Int)

    fun parseVersionResponse(payload: ByteArray): Version? {
        if (payload.size < 4) return null
        fun u16(i: Int) = ((payload[i].toInt() and 0xFF) shl 8) or (payload[i + 1].toInt() and 0xFF)
        val status = if (payload.size >= 6) u16(4).toShort().toInt() else 0
        return Version(u16(0), u16(2), status)
    }

    fun serviceDiscoveryResponse(video: AaVideoConfig, id: AaIdentity): AaOutgoing {
        val pcm16kMono: ProtoWriter.() -> Unit = { uint(1, 16000); uint(2, 16); uint(3, 1) }
        val p = ProtoWriter()
            // sensors: driving status + night
            .message(1) {
                uint(1, AaChannel.SENSOR)
                message(2) {
                    message(1) { uint(1, AaSensor.DRIVING_STATUS) }
                    message(1) { uint(1, AaSensor.NIGHT) }
                }
            }
            // video sink: H.264 baseline
            .message(1) {
                uint(1, AaChannel.VIDEO)
                message(3) {
                    uint(1, CODEC_H264_BP)
                    uint(2, 0) // audio type NONE
                    message(4) {
                        uint(1, video.resolution)
                        uint(2, video.frameRate)
                        uint(3, video.marginWidth)
                        uint(4, video.marginHeight)
                        uint(5, video.density)
                        uint(10, CODEC_H264_BP)
                    }
                    bool(5, true) // available while in call
                }
            }
            // input: keys + rotary, no touchscreen (the dash has none → AA shows focus highlights)
            .message(1) {
                uint(1, AaChannel.INPUT)
                message(4) { AaKey.SUPPORTED.forEach { uint(1, it) } }
            }
            // one system-sound sink (AA drops head units with no audio sink). PCM is acked + discarded;
            // media and guidance keep playing on the phone (→ the Bluetooth helmet).
            .message(1) {
                uint(1, AaChannel.AUDIO_SYSTEM)
                message(3) {
                    uint(1, CODEC_PCM)
                    uint(2, AUDIO_STREAM_SYSTEM)
                    message(3, pcm16kMono)
                }
            }
            // microphone source (required for the connection; we never stream audio on it)
            .message(1) {
                uint(1, AaChannel.MIC)
                message(5) {
                    uint(1, CODEC_PCM)
                    message(2, pcm16kMono)
                }
            }
            .string(2, id.make)
            .string(3, id.model)
            .string(4, id.year)
            .string(5, id.vehicleId)
            .uint(6, 0) // driver position: left
            .string(7, id.headUnitMake)
            .string(8, id.headUnitModel)
            .string(9, id.swBuild)
            .string(10, id.swVersion)
            .bool(11, false)
            .bool(12, false)
            .string(14, id.displayName)
            .message(17) {
                string(1, id.headUnitMake)
                string(2, id.headUnitModel)
                string(3, id.make)
                string(4, id.model)
                string(5, id.year)
                string(6, id.swBuild)
                string(7, id.vehicleId)
                string(8, id.swVersion)
            }
        return AaOutgoing(AaChannel.CONTROL, AaType.SERVICE_DISCOVERY_RESPONSE, p.toByteArray())
    }

    fun channelOpenResponse(channel: Int) =
        AaOutgoing(channel, AaType.CHANNEL_OPEN_RESPONSE, ProtoWriter().int32(1, 0).toByteArray())

    fun pingResponse(timestamp: Long) =
        AaOutgoing(AaChannel.CONTROL, AaType.PING_RESPONSE, ProtoWriter().uint(1, timestamp).toByteArray())

    /** NavFocusNotification — 2 = projected (the phone's navigation owns the turn-by-turn). */
    fun navFocusNotification() =
        AaOutgoing(AaChannel.CONTROL, AaType.NAV_FOCUS_NOTIFICATION, ProtoWriter().uint(1, 2).toByteArray())

    /** Grant whatever audio focus the phone asks for; it must believe the head unit is cooperating. */
    fun audioFocusNotification(request: Int): AaOutgoing? {
        val state = when (request) {
            1 -> 1 // GAIN → STATE_GAIN
            2 -> 2 // GAIN_TRANSIENT → STATE_GAIN_TRANSIENT
            3 -> 7 // GAIN_TRANSIENT_MAY_DUCK → STATE_GAIN_TRANSIENT_GUIDANCE_ONLY
            4 -> 3 // RELEASE → STATE_LOSS
            else -> return null
        }
        return AaOutgoing(
            AaChannel.CONTROL, AaType.AUDIO_FOCUS_NOTIFICATION,
            ProtoWriter().uint(1, state).bool(2, false).toByteArray(),
        )
    }

    fun byeByeRequest() =
        AaOutgoing(AaChannel.CONTROL, AaType.BYEBYE_REQUEST, ProtoWriter().uint(1, 1).toByteArray()) // USER_SELECTION

    fun byeByeResponse() = AaOutgoing(AaChannel.CONTROL, AaType.BYEBYE_RESPONSE, ByteArray(0))

    /** Media Config reply to a Setup request: head unit ready, window of [maxUnacked] frames, config 0. */
    fun mediaConfig(channel: Int, maxUnacked: Int) = AaOutgoing(
        channel, AaType.MEDIA_CONFIG,
        ProtoWriter().uint(1, 2).uint(2, maxUnacked).uint(3, 0).toByteArray(),
    )

    fun mediaAck(channel: Int, sessionId: Int) = AaOutgoing(
        channel, AaType.MEDIA_ACK,
        ProtoWriter().int32(1, sessionId).uint(2, 1).toByteArray(),
    )

    /** VideoFocusNotification: [projected] = show the phone's UI (true) or the "native" head unit (false). */
    fun videoFocus(projected: Boolean, unsolicited: Boolean) = AaOutgoing(
        AaChannel.VIDEO, AaType.VIDEO_FOCUS_NOTIFICATION,
        ProtoWriter().uint(1, if (projected) VIDEO_FOCUS_PROJECTED else VIDEO_FOCUS_NATIVE).bool(2, unsolicited).toByteArray(),
    )

    fun sensorStartResponse() =
        AaOutgoing(AaChannel.SENSOR, AaType.SENSOR_START_RESPONSE, ProtoWriter().int32(1, 0).toByteArray())

    fun drivingStatus(status: Int) = AaOutgoing(
        AaChannel.SENSOR, AaType.SENSOR_EVENT,
        ProtoWriter().message(13) { int32(1, status) }.toByteArray(),
    )

    fun nightMode(night: Boolean) = AaOutgoing(
        AaChannel.SENSOR, AaType.SENSOR_EVENT,
        ProtoWriter().message(10) { bool(1, night) }.toByteArray(),
    )

    fun bindingResponse() =
        AaOutgoing(AaChannel.INPUT, AaType.INPUT_BINDING_RESPONSE, ProtoWriter().int32(1, 0).toByteArray())

    /** One key transition. Send down=true then down=false for a tap. [timestampUs] is monotonic micros. */
    fun keyEvent(keycode: Int, down: Boolean, longPress: Boolean, timestampUs: Long) = AaOutgoing(
        AaChannel.INPUT, AaType.INPUT_EVENT,
        ProtoWriter()
            .uint(1, timestampUs)
            .message(4) {
                message(1) { uint(1, keycode); bool(2, down); uint(3, 0); bool(4, longPress) }
            }
            .toByteArray(),
    )

    /** One rotary detent: [delta] -1 = previous item, +1 = next item. */
    fun rotary(delta: Int, timestampUs: Long) = AaOutgoing(
        AaChannel.INPUT, AaType.INPUT_EVENT,
        ProtoWriter()
            .uint(1, timestampUs)
            .message(6) { message(1) { uint(1, AaKey.ROTARY); int32(2, delta) } }
            .toByteArray(),
    )

    // ---- parsing helpers for incoming requests ----

    fun sensorType(payload: ByteArray): Int = ProtoMessage.parse(payload).int(1)

    fun mediaStartSessionId(payload: ByteArray): Int = ProtoMessage.parse(payload).int(1)

    fun videoFocusRequestMode(payload: ByteArray): Int = ProtoMessage.parse(payload).int(2)

    fun audioFocusRequest(payload: ByteArray): Int = ProtoMessage.parse(payload).int(1)

    fun pingTimestamp(payload: ByteArray): Long = ProtoMessage.parse(payload).long(1)

    fun byeByeReason(payload: ByteArray): Int = ProtoMessage.parse(payload).int(1)

    fun phoneName(serviceDiscoveryRequest: ByteArray): String? =
        runCatching { ProtoMessage.parse(serviceDiscoveryRequest).string(4) }.getOrNull()

    const val CODEC_PCM = 1
    const val CODEC_H264_BP = 3
    const val AUDIO_STREAM_SYSTEM = 2
    const val VIDEO_FOCUS_PROJECTED = 1
    const val VIDEO_FOCUS_NATIVE = 2
}
