package io.github.iamallofmii.pocketpcbridge

/** Little helpers for packing and unpacking protocol fields. Pure Kotlin, no Android. */
object Bytes {
    fun le32(b: ByteArray, o: Int) =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)

    fun le32(v: Int) = ByteArray(4).also { putLe32(it, 0, v) }

    fun leInts(vararg v: Int) = ByteArray(v.size * 4).also { b -> v.forEachIndexed { i, x -> putLe32(b, i * 4, x) } }

    fun putLe32(b: ByteArray, o: Int, v: Int) {
        b[o] = v.toByte(); b[o + 1] = (v shr 8).toByte(); b[o + 2] = (v shr 16).toByte(); b[o + 3] = (v shr 24).toByte()
    }

    fun be16(b: ByteArray, o: Int) = ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)
    fun be32(b: ByteArray, o: Int) = (be16(b, o) shl 16) or be16(b, o + 2)
    fun putBe16(b: ByteArray, o: Int, v: Int) { b[o] = (v shr 8).toByte(); b[o + 1] = v.toByte() }
    fun putBe32(b: ByteArray, o: Int, v: Int) { putBe16(b, o, v ushr 16); putBe16(b, o + 2, v) }

    /** Internet checksum (RFC 1071). */
    fun checksum(b: ByteArray, off: Int, len: Int): Int {
        var sum = 0L
        var i = off
        while (i + 1 < off + len) { sum += be16(b, i); i += 2 }
        if (i < off + len) sum += (b[i].toInt() and 0xFF) shl 8
        while (sum shr 16 != 0L) sum = (sum and 0xFFFF) + (sum shr 16)
        return (sum.inv() and 0xFFFF).toInt()
    }

    /** RAPI2 string: byte length including the terminator, then UTF-16LE text with a NUL. */
    fun rapiString(s: String): ByteArray {
        val text = (s + "\u0000").toByteArray(Charsets.UTF_16LE)
        return le32(text.size) + text
    }

    fun ip(b: ByteArray) = b.take(4).joinToString(".") { (it.toInt() and 0xFF).toString() }
    fun mac(b: ByteArray) = b.take(6).joinToString(":") { "%02X".format(it) }
    fun hex(b: ByteArray, max: Int = 64) =
        b.take(max).joinToString(" ") { "%02X".format(it) } + if (b.size > max) " ..." else ""
}

/** A growable FIFO of bytes with random access from the head. */
class ByteQueue(initial: Int = 65536) {
    private var buf = ByteArray(initial)
    private var head = 0
    private var tail = 0

    val size get() = tail - head

    fun append(src: ByteArray, off: Int = 0, len: Int = src.size - off) {
        ensure(len)
        System.arraycopy(src, off, buf, tail, len)
        tail += len
    }

    fun copy(offset: Int, len: Int): ByteArray = buf.copyOfRange(head + offset, head + offset + len)

    fun drop(n: Int) {
        head += n
        if (head >= tail) { head = 0; tail = 0 }
    }

    fun take(n: Int): ByteArray = copy(0, n).also { drop(n) }

    fun clear() { head = 0; tail = 0 }

    private fun ensure(extra: Int) {
        if (tail + extra <= buf.size) return
        val sz = size
        if (sz + extra <= buf.size) {
            System.arraycopy(buf, head, buf, 0, sz)
        } else {
            var n = buf.size
            while (n < sz + extra) n *= 2
            val nb = ByteArray(n)
            System.arraycopy(buf, head, nb, 0, sz)
            buf = nb
        }
        head = 0
        tail = sz
    }
}
