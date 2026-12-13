package app.pillion.aa

/**
 * The head-unit side of an Android Auto session after the handshake, as pure logic: it consumes
 * decrypted [AapMessage]s and answers through [Sink]. Transport, TLS and decoding live on the platform
 * side, so this is unit-testable.
 */
class AaSessionLogic(
    private val video: AaVideoConfig,
    private val identity: AaIdentity,
    private val sink: Sink,
    private val drivingStatus: Int = AaSensor.DRIVING_UNRESTRICTED,
) {
    interface Sink {
        fun send(message: AaOutgoing)

        /** H.264 Annex-B access unit (or SPS/PPS when [codecConfig]). Valid only during the call. */
        fun onVideo(data: ByteArray, offset: Int, length: Int, codecConfig: Boolean)

        /** The phone switched to showing us its UI (first video expected soon). */
        fun onProjecting() {}

        /** The session is over. [userExit] = the user tapped "Exit" in Android Auto. */
        fun onEnded(reason: String, userExit: Boolean)

        fun log(message: String) {}
    }

    private val sessionIds = HashMap<Int, Int>()
    private val startedSensors = HashSet<Int>()

    var night: Boolean = false
        private set

    var videoFrames: Long = 0
        private set

    fun setNight(isNight: Boolean) {
        night = isNight
        if (AaSensor.NIGHT in startedSensors) sink.send(AaMessages.nightMode(isNight))
    }

    fun handle(msg: AapMessage) {
        val ch = msg.channel
        val type = msg.type

        // Channel open is a control-type message on any channel.
        if (type == AaType.CHANNEL_OPEN_REQUEST) {
            sink.log("channel open: ${AaChannel.name(ch)}")
            sink.send(AaMessages.channelOpenResponse(ch))
            if (ch == AaChannel.SENSOR) sink.send(AaMessages.drivingStatus(drivingStatus))
            return
        }

        when (ch) {
            AaChannel.CONTROL -> control(msg)
            AaChannel.VIDEO -> video(msg)
            AaChannel.AUDIO_SYSTEM, AaChannel.MIC -> media(msg)
            AaChannel.SENSOR -> sensor(msg)
            AaChannel.INPUT -> input(msg)
            else -> sink.log("unhandled ${msg}")
        }
    }

    private fun control(msg: AapMessage) {
        val p = msg.payload
        when (msg.type) {
            AaType.SERVICE_DISCOVERY_REQUEST -> {
                sink.log("service discovery from '${AaMessages.phoneName(p) ?: "?"}' — advertising ${video.width}x${video.height} @${video.density}dpi margins ${video.marginWidth}x${video.marginHeight}")
                sink.send(AaMessages.serviceDiscoveryResponse(video, identity))
            }
            AaType.PING_REQUEST -> sink.send(AaMessages.pingResponse(AaMessages.pingTimestamp(p)))
            AaType.NAV_FOCUS_REQUEST -> sink.send(AaMessages.navFocusNotification())
            AaType.AUDIO_FOCUS_REQUEST -> AaMessages.audioFocusNotification(AaMessages.audioFocusRequest(p))?.let(sink::send)
            AaType.BYEBYE_REQUEST -> {
                sink.log("phone said bye-bye (reason ${AaMessages.byeByeReason(p)})")
                sink.send(AaMessages.byeByeResponse())
                sink.onEnded("phone ended the session", userExit = false)
            }
            AaType.BYEBYE_RESPONSE -> sink.onEnded("session closed", userExit = false)
            AaType.VOICE_SESSION, AaType.CHANNEL_CLOSE -> sink.log("control ${msg.type} (ignored)")
            else -> sink.log("unhandled control type ${msg.type}")
        }
    }

    private fun video(msg: AapMessage) {
        when (msg.type) {
            AaType.MEDIA_DATA, AaType.MEDIA_CODEC_CONFIG -> {
                val p = msg.payload
                // DATA carries an 8-byte timestamp before the Annex-B data; CODEC_CONFIG doesn't.
                // Some phones omit the timestamp, so trust the start code over the type.
                val off = when {
                    hasStartCode(p, 0) -> 0
                    p.size > 8 && hasStartCode(p, 8) -> 8
                    else -> if (msg.type == AaType.MEDIA_DATA) 8 else 0
                }
                if (p.size > off) {
                    videoFrames++
                    sink.onVideo(p, off, p.size - off, codecConfig = msg.type == AaType.MEDIA_CODEC_CONFIG)
                }
                sink.send(AaMessages.mediaAck(AaChannel.VIDEO, sessionIds[AaChannel.VIDEO] ?: 0))
            }
            AaType.MEDIA_SETUP -> {
                sink.send(AaMessages.mediaConfig(AaChannel.VIDEO, maxUnacked = 12))
                // We're always ready to show the phone UI: claim video focus right away.
                sink.send(AaMessages.videoFocus(projected = true, unsolicited = true))
                sink.onProjecting()
            }
            AaType.MEDIA_START -> sessionIds[AaChannel.VIDEO] = AaMessages.mediaStartSessionId(msg.payload)
            AaType.MEDIA_STOP -> sink.log("video stop")
            AaType.VIDEO_FOCUS_REQUEST -> {
                when (AaMessages.videoFocusRequestMode(msg.payload)) {
                    AaMessages.VIDEO_FOCUS_NATIVE -> {
                        sink.log("phone asked for native focus — user tapped Exit")
                        sink.send(AaMessages.videoFocus(projected = false, unsolicited = false))
                        sink.onEnded("Exit tapped in Android Auto", userExit = true)
                    }
                    else -> sink.send(AaMessages.videoFocus(projected = true, unsolicited = false))
                }
            }
            AaType.MEDIA_ACK -> Unit
            else -> sink.log("unhandled video type ${msg.type}")
        }
    }

    private fun media(msg: AapMessage) {
        val ch = msg.channel
        when (msg.type) {
            AaType.MEDIA_DATA, AaType.MEDIA_CODEC_CONFIG -> sink.send(AaMessages.mediaAck(ch, sessionIds[ch] ?: 0))
            AaType.MEDIA_SETUP -> sink.send(AaMessages.mediaConfig(ch, maxUnacked = 16))
            AaType.MEDIA_START -> sessionIds[ch] = AaMessages.mediaStartSessionId(msg.payload)
            AaType.MEDIA_STOP -> Unit
            AaType.MIC_REQUEST -> sink.log("mic request (not supported — Assistant voice stays off)")
            else -> sink.log("unhandled ${AaChannel.name(ch)} type ${msg.type}")
        }
    }

    private fun sensor(msg: AapMessage) {
        if (msg.type != AaType.SENSOR_START_REQUEST) {
            sink.log("unhandled sensor type ${msg.type}")
            return
        }
        val type = AaMessages.sensorType(msg.payload)
        sink.send(AaMessages.sensorStartResponse())
        startedSensors += type
        when (type) {
            AaSensor.DRIVING_STATUS -> sink.send(AaMessages.drivingStatus(drivingStatus))
            AaSensor.NIGHT -> sink.send(AaMessages.nightMode(night))
        }
    }

    private fun input(msg: AapMessage) {
        if (msg.type == AaType.INPUT_BINDING_REQUEST) sink.send(AaMessages.bindingResponse())
        else sink.log("unhandled input type ${msg.type}")
    }

    companion object {
        fun hasStartCode(b: ByteArray, off: Int): Boolean =
            b.size >= off + 4 && b[off].toInt() == 0 && b[off + 1].toInt() == 0 &&
                (b[off + 2].toInt() == 1 || (b[off + 2].toInt() == 0 && b[off + 3].toInt() == 1))
    }
}
