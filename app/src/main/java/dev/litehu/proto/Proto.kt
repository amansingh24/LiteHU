package dev.litehu.proto

/**
 * Minimal protobuf encoder/decoder. The Android Auto messages this app uses are small,
 * so a hand-written codec avoids a protobuf runtime and code generation entirely.
 */
class ProtoWriter(initial: Int = 64) {
    private var buf = ByteArray(initial)
    private var pos = 0

    private fun ensure(n: Int) {
        if (pos + n > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, pos + n))
    }

    fun rawVarint(value: Long) {
        var v = value
        ensure(10)
        while (true) {
            if (v and 0x7FL.inv() == 0L) {
                buf[pos++] = v.toByte()
                return
            }
            buf[pos++] = ((v and 0x7F) or 0x80).toByte()
            v = v ushr 7
        }
    }

    private fun tag(field: Int, wire: Int) = rawVarint(((field shl 3) or wire).toLong())

    /** int32 / enum: negative values are sign-extended to 64 bits, as protobuf requires. */
    fun int32(field: Int, v: Int) { tag(field, 0); rawVarint(v.toLong()) }
    fun uint32(field: Int, v: Int) { tag(field, 0); rawVarint(v.toLong() and 0xFFFFFFFFL) }
    fun int64(field: Int, v: Long) { tag(field, 0); rawVarint(v) }
    fun sint32(field: Int, v: Int) { tag(field, 0); rawVarint(((v shl 1) xor (v shr 31)).toLong() and 0xFFFFFFFFL) }
    fun bool(field: Int, v: Boolean) { tag(field, 0); rawVarint(if (v) 1 else 0) }

    fun bytes(field: Int, b: ByteArray) {
        tag(field, 2)
        rawVarint(b.size.toLong())
        ensure(b.size)
        System.arraycopy(b, 0, buf, pos, b.size)
        pos += b.size
    }

    fun string(field: Int, s: String) = bytes(field, s.toByteArray(Charsets.UTF_8))

    inline fun message(field: Int, block: ProtoWriter.() -> Unit) {
        val w = ProtoWriter()
        w.block()
        bytes(field, w.toByteArray())
    }

    fun packedInt32(field: Int, values: IntArray) {
        val w = ProtoWriter()
        for (v in values) w.rawVarint(v.toLong())
        bytes(field, w.toByteArray())
    }

    fun toByteArray(): ByteArray = buf.copyOf(pos)
}

/** A decoded message: field number -> values (Long for numeric wire types, ByteArray for length-delimited). */
class ProtoMsg private constructor(private val fields: Map<Int, List<Any>>) {

    fun has(f: Int) = fields.containsKey(f)
    fun long(f: Int, def: Long = 0): Long = (fields[f]?.firstOrNull() as? Long) ?: def
    fun int(f: Int, def: Int = 0): Int = long(f, def.toLong()).toInt()
    fun bool(f: Int, def: Boolean = false): Boolean = long(f, if (def) 1 else 0) != 0L
    fun bytes(f: Int): ByteArray? = fields[f]?.firstOrNull() as? ByteArray
    fun string(f: Int): String? = bytes(f)?.toString(Charsets.UTF_8)
    fun msg(f: Int): ProtoMsg? = bytes(f)?.let { parse(it) }

    override fun toString(): String = fields.entries.joinToString(prefix = "{", postfix = "}") { (k, v) ->
        "$k=" + v.joinToString(",") { if (it is ByteArray) "bytes[${it.size}]" else it.toString() }
    }

    companion object {
        fun parse(b: ByteArray, offset: Int = 0, length: Int = b.size - offset): ProtoMsg {
            val out = HashMap<Int, MutableList<Any>>()
            var p = offset
            val end = offset + length

            fun varint(): Long {
                var shift = 0
                var result = 0L
                while (true) {
                    if (p >= end) throw IllegalArgumentException("truncated varint")
                    val x = b[p++].toInt()
                    result = result or ((x and 0x7F).toLong() shl shift)
                    if (x and 0x80 == 0) return result
                    shift += 7
                    if (shift > 63) throw IllegalArgumentException("varint too long")
                }
            }

            fun fixed(n: Int): Long {
                if (p + n > end) throw IllegalArgumentException("truncated fixed")
                var r = 0L
                for (i in 0 until n) r = r or ((b[p + i].toLong() and 0xFF) shl (8 * i))
                p += n
                return r
            }

            while (p < end) {
                val key = varint()
                val field = (key ushr 3).toInt()
                val value: Any = when ((key and 7).toInt()) {
                    0 -> varint()
                    1 -> fixed(8)
                    2 -> {
                        val len = varint().toInt()
                        if (len < 0 || p + len > end) throw IllegalArgumentException("bad length")
                        b.copyOfRange(p, p + len).also { p += len }
                    }
                    5 -> fixed(4)
                    else -> throw IllegalArgumentException("unsupported wire type")
                }
                out.getOrPut(field) { ArrayList(1) }.add(value)
            }
            return ProtoMsg(out)
        }
    }
}

inline fun proto(block: ProtoWriter.() -> Unit): ByteArray = ProtoWriter().apply(block).toByteArray()
