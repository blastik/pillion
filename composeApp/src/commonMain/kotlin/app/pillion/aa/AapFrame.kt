package app.pillion.aa

/**
 * Android Auto Protocol (AAP) framing.
 *
 * Every frame on the wire is `[channel:1][flags:1][length:2 BE]` followed, on the first fragment of a
 * multi-fragment message only, by `[totalLength:4 BE]`, then `length` bytes of payload. After the TLS
 * handshake the payload is one TLS record; its plaintext starts with `[messageType:2 BE]` on the first
 * (or only) fragment, and continuation fragments carry raw message bytes.
 */
object AapFrame {
    const val HEADER_SIZE = 4
    const val TYPE_SIZE = 2

    const val FLAG_FIRST = 0x01
    const val FLAG_LAST = 0x02
    const val FLAG_CONTROL = 0x04 // "control-type" message on a non-control channel
    const val FLAG_ENCRYPTED = 0x08

    /** Unencrypted, unfragmented — used for the version exchange and the TLS handshake records. */
    const val FLAGS_PLAIN = FLAG_FIRST or FLAG_LAST

    /** Encrypted single-fragment frame flags for a message of [type] on [channel]. */
    fun encryptedFlags(channel: Int, type: Int): Int {
        var flags = FLAG_FIRST or FLAG_LAST or FLAG_ENCRYPTED
        if (channel != AaChannel.CONTROL && AaType.isControl(type)) flags = flags or FLAG_CONTROL
        return flags
    }

    /** `[type BE16][payload]` — the plaintext of a message (what gets encrypted). */
    fun typed(type: Int, payload: ByteArray): ByteArray {
        val out = ByteArray(TYPE_SIZE + payload.size)
        out[0] = (type shr 8).toByte()
        out[1] = type.toByte()
        payload.copyInto(out, TYPE_SIZE)
        return out
    }

    /** A whole frame: header + [body] (already encrypted, or plaintext for [FLAGS_PLAIN] frames). */
    fun frame(channel: Int, flags: Int, body: ByteArray): ByteArray {
        require(body.size <= 0xFFFF) { "frame body too large: ${body.size}" }
        val out = ByteArray(HEADER_SIZE + body.size)
        out[0] = channel.toByte()
        out[1] = flags.toByte()
        out[2] = (body.size shr 8).toByte()
        out[3] = body.size.toByte()
        body.copyInto(out, HEADER_SIZE)
        return out
    }

    /** Unencrypted message frame (version request, TLS handshake data, auth complete). */
    fun plain(channel: Int, type: Int, payload: ByteArray): ByteArray =
        frame(channel, FLAGS_PLAIN, typed(type, payload))

    /** Parsed frame header. [extraHeader] is 4 when a total-length field follows (first of many). */
    data class Header(val channel: Int, val flags: Int, val length: Int) {
        val isFirst get() = flags and FLAG_FIRST != 0
        val isLast get() = flags and FLAG_LAST != 0
        val isEncrypted get() = flags and FLAG_ENCRYPTED != 0
        val extraHeader get() = if (isFirst && !isLast) 4 else 0
    }

    fun parseHeader(b: ByteArray, offset: Int = 0): Header = Header(
        channel = b[offset].toInt() and 0xFF,
        flags = b[offset + 1].toInt() and 0xFF,
        length = ((b[offset + 2].toInt() and 0xFF) shl 8) or (b[offset + 3].toInt() and 0xFF),
    )

    fun readType(b: ByteArray, offset: Int = 0): Int =
        ((b[offset].toInt() and 0xFF) shl 8) or (b[offset + 1].toInt() and 0xFF)
}

/** A complete, decrypted AAP message. [payload] excludes the 2-byte type. */
class AapMessage(val channel: Int, val type: Int, val payload: ByteArray) {
    override fun toString() = "AapMessage(ch=${AaChannel.name(channel)}, type=$type, ${payload.size} B)"
}

/**
 * Reassembles decrypted fragments into whole [AapMessage]s, per channel. Feed each frame's plaintext
 * with its header; a message is returned once its LAST fragment arrives.
 */
class AapReassembler(private val maxMessageSize: Int = 4 * 1024 * 1024) {
    private val partial = HashMap<Int, ByteBuilder>()

    fun accept(header: AapFrame.Header, plaintext: ByteArray): AapMessage? {
        val ch = header.channel
        if (header.isFirst && header.isLast) {
            partial.remove(ch)
            return toMessage(ch, plaintext)
        }
        if (header.isFirst) {
            partial[ch] = ByteBuilder().also { it.append(plaintext) }
            return null
        }
        val acc = partial[ch] ?: return null // continuation without a start: drop
        if (acc.size + plaintext.size > maxMessageSize) {
            partial.remove(ch)
            return null
        }
        acc.append(plaintext)
        if (!header.isLast) return null
        partial.remove(ch)
        return toMessage(ch, acc.toByteArray())
    }

    private fun toMessage(channel: Int, data: ByteArray): AapMessage? {
        if (data.size < AapFrame.TYPE_SIZE) return null
        return AapMessage(channel, AapFrame.readType(data), data.copyOfRange(AapFrame.TYPE_SIZE, data.size))
    }

    private class ByteBuilder {
        private var buf = ByteArray(16 * 1024)
        var size = 0
            private set

        fun append(b: ByteArray) {
            if (size + b.size > buf.size) {
                var cap = buf.size * 2
                while (cap < size + b.size) cap *= 2
                buf = buf.copyOf(cap)
            }
            b.copyInto(buf, size)
            size += b.size
        }

        fun toByteArray() = buf.copyOf(size)
    }
}
