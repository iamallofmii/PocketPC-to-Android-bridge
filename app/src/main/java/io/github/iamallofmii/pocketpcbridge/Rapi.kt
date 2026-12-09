package io.github.iamallofmii.pocketpcbridge

import java.io.IOException

/** A byte stream to the PDA. NetStack.TcpConn in the app, a fake in tests. */
interface PdaStream {
    fun write(data: ByteArray)
    fun readFully(n: Int, timeoutMs: Long): ByteArray
}

data class DeviceInfo(
    val name: String,
    val osMajor: Int,
    val osMinor: Int,
    val platform: String,
    val model: String,
    val passwordKey: Int,
)

/** The ActiveSync control channel (port 990), as reverse-engineered by SynCE's dccm. */
object ActiveSync {
    fun handshake(ctrl: PdaStream, log: (String) -> Unit): DeviceInfo {
        var unknown = 0
        while (true) {
            when (val req = Bytes.le32(ctrl.readFully(4, 20_000), 0)) {
                0 -> ctrl.write(Bytes.le32(3))
                6 -> ctrl.write(Bytes.leInts(7, 8, 4, 5))
                4 -> {
                    val size = Bytes.le32(ctrl.readFully(4, 10_000), 0)
                    if (size <= 0 || size > 65536) throw IOException("Odd device-info size $size")
                    return parseInfo(ctrl.readFully(size, 10_000))
                }
                else -> {
                    log("Unexpected ActiveSync request $req")
                    if (++unknown > 8) throw IOException("The PDA sent an ActiveSync handshake we don't understand")
                }
            }
        }
    }

    fun requestRapi(ctrl: PdaStream, id: Int) = ctrl.write(Bytes.leInts(5, 4, id))

    fun parseInfo(b: ByteArray): DeviceInfo {
        try {
            var p = 16
            val osMajor = Bytes.le32(b, p); p += 4
            val osMinor = Bytes.le32(b, p); p += 4
            val nameLen = Bytes.le32(b, p); p += 4
            val name = String(b, p, nameLen * 2, Charsets.UTF_16LE).trimEnd('\u0000')
            p += nameLen * 2 + 2
            p += 20 // version, cpu type, flags, partner id, id
            val platLen = Bytes.le32(b, p); p += 4
            val platform = String(b, p, platLen, Charsets.US_ASCII).split('\u0000').filter { it.isNotEmpty() }.joinToString("/")
            p += platLen
            val modelLen = Bytes.le32(b, p); p += 4
            val model = String(b, p, modelLen, Charsets.US_ASCII).trimEnd('\u0000')
            p += modelLen + 1
            val comps = Bytes.le32(b, p)
            p += 4 + comps * 8
            val pwKey = Bytes.le32(b, p)
            return DeviceInfo(name, osMajor, osMinor, platform, model, pwKey)
        } catch (e: IndexOutOfBoundsException) {
            throw IOException("Couldn't read the PDA's device information")
        }
    }
}

class RapiException(val op: String, val code: Int) : IOException("$op failed: ${describe(code)}") {
    companion object {
        fun describe(code: Int) = when (code) {
            2 -> "file not found"
            3 -> "folder not found"
            5 -> "access denied"
            32 -> "the file is in use"
            80, 183 -> "it already exists"
            112 -> "the PDA's storage is full"
            123 -> "invalid name"
            145 -> "the folder isn't empty"
            else -> "error $code"
        }
    }
}

data class CeFile(val name: String, val isDir: Boolean, val size: Long, val attributes: Int, val modifiedMs: Long)

/** RAPI2 client: remote file operations on the PDA. Calls are serialised. */
class Rapi(private val conn: PdaStream) {
    companion object {
        const val GENERIC_READ = 0x80000000.toInt()
        const val GENERIC_WRITE = 0x40000000
        const val CREATE_ALWAYS = 2
        const val CREATE_NEW = 1
        const val OPEN_EXISTING = 3
        const val FILE_SHARE_READ = 1
        const val FILE_ATTRIBUTE_NORMAL = 0x80
        const val FILE_ATTRIBUTE_DIRECTORY = 0x10
        const val INVALID_HANDLE = -1

        fun join(dir: String, name: String) = if (dir.endsWith("\\")) dir + name else "$dir\\$name"
        fun parent(path: String): String {
            val i = path.trimEnd('\\').lastIndexOf('\\')
            return if (i <= 0) "\\" else path.substring(0, i)
        }
    }

    class Reply(private val b: ByteArray) {
        var pos = 0
        val remaining get() = b.size - pos
        fun u32(): Int {
            if (pos + 4 > b.size) throw IOException("Short reply from the PDA")
            return Bytes.le32(b, pos).also { pos += 4 }
        }
        fun bytes(n: Int): ByteArray {
            if (pos + n > b.size) throw IOException("Short reply from the PDA")
            return b.copyOfRange(pos, pos + n).also { pos += n }
        }
    }

    @Synchronized
    fun call(cmd: Int, body: ByteArray, timeoutMs: Long = 60_000): Reply {
        val req = ByteArray(8 + body.size)
        Bytes.putLe32(req, 0, 4 + body.size)
        Bytes.putLe32(req, 4, cmd)
        System.arraycopy(body, 0, req, 8, body.size)
        conn.write(req)
        val size = Bytes.le32(conn.readFully(4, timeoutMs), 0)
        if (size < 0 || size > 64 * 1024 * 1024) throw IOException("Garbled reply from the PDA")
        return Reply(conn.readFully(size, timeoutMs))
    }

    fun listDir(dir: String): List<CeFile> {
        val pattern = join(dir, "*")
        // attributes | last-write time | size high | size low | name
        val flags = 0x01 or 0x08 or 0x10 or 0x20 or 0x80
        val r = call(0x1a, Bytes.rapiString(pattern) + Bytes.le32(flags))
        r.u32() // last error
        r.u32() // unknown
        val count = r.u32()
        val out = ArrayList<CeFile>(count.coerceIn(0, 4096))
        repeat(count) {
            val nameSize = r.u32()
            val attrs = r.u32()
            val ftLow = r.u32().toLong() and 0xFFFFFFFFL
            val ftHigh = r.u32().toLong() and 0xFFFFFFFFL
            val sizeHigh = r.u32().toLong() and 0xFFFFFFFFL
            val sizeLow = r.u32().toLong() and 0xFFFFFFFFL
            val name = String(r.bytes(nameSize), Charsets.UTF_16LE).substringBefore('\u0000')
            val ft = (ftHigh shl 32) or ftLow
            val ms = if (ft == 0L) 0L else ft / 10_000 - 11_644_473_600_000L
            out += CeFile(name, attrs and FILE_ATTRIBUTE_DIRECTORY != 0, (sizeHigh shl 32) or sizeLow, attrs, ms)
        }
        return out
    }

    fun createFile(
        path: String, access: Int = GENERIC_WRITE, disposition: Int = CREATE_ALWAYS, share: Int = 0,
    ): Int {
        val r = call(0x16, Bytes.rapiString(path) + Bytes.leInts(access, share, disposition, FILE_ATTRIBUTE_NORMAL, 0))
        val err = r.u32()
        val handle = r.u32()
        if (handle == INVALID_HANDLE) throw RapiException(if (access == GENERIC_READ) "Opening the file" else "Creating the file", err)
        return handle
    }

    fun openForRead(path: String) = createFile(path, GENERIC_READ, OPEN_EXISTING, FILE_SHARE_READ)

    /** Read up to max bytes; an empty array means end of file. */
    fun read(handle: Int, max: Int): ByteArray {
        val r = call(0x17, Bytes.leInts(handle, max), 120_000)
        val err = r.u32()
        val ok = r.u32()
        val n = r.u32()
        if (ok == 0) throw RapiException("Reading", err)
        if (n < 0 || n > max) throw IOException("The PDA returned $n bytes for a $max-byte read")
        return r.bytes(n)
    }

    fun write(handle: Int, data: ByteArray, off: Int = 0, len: Int = data.size): Int {
        val body = ByteArray(8 + len)
        Bytes.putLe32(body, 0, handle)
        Bytes.putLe32(body, 4, len)
        System.arraycopy(data, off, body, 8, len)
        val r = call(0x18, body, 120_000)
        val err = r.u32()
        val ok = r.u32()
        val written = r.u32()
        if (ok == 0) throw RapiException("Writing", err)
        if (written != len) throw IOException("The PDA only accepted $written of $len bytes")
        return written
    }

    fun closeHandle(handle: Int) {
        val r = call(0x19, Bytes.le32(handle))
        val err = r.u32()
        if (r.u32() == 0) throw RapiException("Closing the file", err)
    }

    fun deleteFile(path: String) = simple(0x2d, "Deleting", Bytes.rapiString(path))
    fun createDirectory(path: String) = simple(0x28, "Creating the folder", Bytes.rapiString(path))
    fun removeDirectory(path: String) = simple(0x29, "Deleting the folder", Bytes.rapiString(path))

    /** Returns (bytes free to us, total bytes), or null if the PDA won't say. */
    fun diskFree(path: String): Pair<Long, Long>? = try {
        val r = call(0x5c, Bytes.rapiString(path))
        r.u32()
        val ok = r.u32()
        fun u64(): Long { val lo = r.u32().toLong() and 0xFFFFFFFFL; val hi = r.u32().toLong() and 0xFFFFFFFFL; return (hi shl 32) or lo }
        val free = u64()
        val total = u64()
        if (ok == 0) null else free to total
    } catch (e: IOException) {
        null
    }

    /** Launch a program on the PDA (e.g. wceload.exe to install a .cab). */
    fun createProcess(app: String, args: String) {
        val r = call(0x2a, Bytes.rapiString(app) + Bytes.rapiString(args) + Bytes.leInts(0, 0, 0, 0, 0, 0, 0))
        val err = r.u32()
        if (r.u32() == 0) throw RapiException("Starting $app", err)
    }

    private fun simple(cmd: Int, op: String, body: ByteArray) {
        val r = call(cmd, body)
        val err = r.u32()
        if (r.u32() == 0) throw RapiException(op, err)
    }
}
