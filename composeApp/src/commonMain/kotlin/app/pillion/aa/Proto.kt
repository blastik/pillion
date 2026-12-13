package app.pillion.aa

/**
 * A tiny protobuf (proto2) wire-format writer/reader — just enough for the Android Auto messages Pillion
 * speaks, so we don't pull in protobuf-java + generated classes. Only varint (wire type 0) and
 * length-delimited (wire type 2) fields are produced; fixed32/fixed64 are skipped when read.
 */
class ProtoWriter {
    private var buf = ByteArray(64)
    private var size = 0

    private fun ensure(extra: Int) {
        if (size + extra <= buf.size) return
        var cap = buf.size * 2
        while (cap < size + extra) cap *= 2
        buf = buf.copyOf(cap)
    }

    private fun rawByte(b: Int) {
        ensure(1)
        buf[size++] = b.toByte()
    }

    private fun rawVarint(value: Long) {
        var v = value
        while (true) {
            if (v and 0x7FL.inv() == 0L) {
                rawByte(v.toInt())
                return
            }
            rawByte(((v and 0x7F) or 0x80).toInt())
            v = v ushr 7
        }
    }

    private fun tag(field: Int, wireType: Int) = rawVarint(((field shl 3) or wireType).toLong())

    /** uint32/uint64/int64/enum and non-negative int32. */
    fun uint(field: Int, value: Long): ProtoWriter = apply { tag(field, 0); rawVarint(value) }

    fun uint(field: Int, value: Int): ProtoWriter = uint(field, value.toLong() and 0xFFFFFFFFL)

    /** int32 / enum: negative values are sign-extended to 64 bits (10-byte varint), per the spec. */
    fun int32(field: Int, value: Int): ProtoWriter = apply { tag(field, 0); rawVarint(value.toLong()) }

    fun bool(field: Int, value: Boolean): ProtoWriter = uint(field, if (value) 1L else 0L)

    fun bytes(field: Int, value: ByteArray): ProtoWriter = apply {
        tag(field, 2)
        rawVarint(value.size.toLong())
        ensure(value.size)
        value.copyInto(buf, size)
        size += value.size
    }

    fun string(field: Int, value: String): ProtoWriter = bytes(field, value.encodeToByteArray())

    fun message(field: Int, block: ProtoWriter.() -> Unit): ProtoWriter =
        bytes(field, ProtoWriter().apply(block).toByteArray())

    fun toByteArray(): ByteArray = buf.copyOf(size)
}

/** Parsed protobuf message: field number → values (Long for varints, ByteArray for length-delimited). */
class ProtoMessage private constructor(private val fields: Map<Int, List<Any>>) {

    fun has(field: Int): Boolean = fields.containsKey(field)

    fun long(field: Int, default: Long = 0): Long = (fields[field]?.lastOrNull() as? Long) ?: default

    fun int(field: Int, default: Int = 0): Int = long(field, default.toLong()).toInt()

    fun bool(field: Int): Boolean = long(field) != 0L

    fun bytes(field: Int): ByteArray? = fields[field]?.lastOrNull() as? ByteArray

    fun string(field: Int): String? = bytes(field)?.decodeToString()

    fun message(field: Int): ProtoMessage? = bytes(field)?.let { parse(it) }

    fun longs(field: Int): List<Long> = fields[field].orEmpty().filterIsInstance<Long>()

    fun messages(field: Int): List<ProtoMessage> =
        fields[field].orEmpty().filterIsInstance<ByteArray>().map { parse(it) }

    companion object {
        fun parse(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): ProtoMessage {
            val out = LinkedHashMap<Int, MutableList<Any>>()
            var pos = offset
            val end = offset + length

            fun varint(): Long {
                var result = 0L
                var shift = 0
                while (true) {
                    require(pos < end) { "truncated varint" }
                    val b = data[pos++].toInt() and 0xFF
                    result = result or ((b and 0x7F).toLong() shl shift)
                    if (b and 0x80 == 0) return result
                    shift += 7
                    require(shift < 64) { "varint too long" }
                }
            }

            while (pos < end) {
                val key = varint()
                val field = (key ushr 3).toInt()
                when ((key and 7).toInt()) {
                    0 -> out.getOrPut(field) { mutableListOf() }.add(varint())
                    1 -> pos += 8
                    2 -> {
                        val len = varint().toInt()
                        require(len >= 0 && pos + len <= end) { "bad length $len" }
                        out.getOrPut(field) { mutableListOf() }.add(data.copyOfRange(pos, pos + len))
                        pos += len
                    }
                    5 -> pos += 4
                    else -> throw IllegalArgumentException("unsupported wire type in key $key")
                }
            }
            return ProtoMessage(out)
        }
    }
}
