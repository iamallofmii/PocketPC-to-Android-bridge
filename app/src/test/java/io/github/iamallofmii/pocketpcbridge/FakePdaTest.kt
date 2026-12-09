package io.github.iamallofmii.pocketpcbridge

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * A simulated ASUS MyPal A696 on the far end of a FrameLink: DHCP server, ARP,
 * a minimal TCP client, the ActiveSync control handshake and a RAPI file server.
 * It drops a share of the frames we send it, to exercise retransmission, and
 * checks every IP and TCP checksum.
 */
class FakePda(private val dropEvery: Int) : FrameLink {
    val pdaMac = byteArrayOf(0x82.toByte(), 0, 0x60, 0x0F, 0xE8.toByte(), 0)
    val pdaIp = byteArrayOf(169.toByte(), 254.toByte(), 2, 1)
    val hostIp = byteArrayOf(169.toByte(), 254.toByte(), 2, 2)
    private var hostMac = ByteArray(6)
    private val toHost = LinkedBlockingQueue<ByteArray>()
    private var dataSegments = 0
    var dropped = 0
    var checksumErrors = 0
    var maxSegment = 0

    val files = HashMap<String, ByteArrayOutputStream>()
    val createdDirs = ArrayList<String>()
    private val conns = HashMap<Int, Conn>()
    private var nextPort = 1025

    override fun receive(timeoutMs: Int): List<ByteArray> {
        val first = toHost.poll(timeoutMs.toLong(), TimeUnit.MILLISECONDS) ?: return emptyList()
        val out = arrayListOf(first)
        toHost.drainTo(out)
        return out
    }

    override fun send(frames: List<ByteArray>) = synchronized(this) { frames.forEach { handle(it) } }

    // ---- Frame handling -------------------------------------------------------

    private fun handle(f: ByteArray) {
        hostMac = f.copyOfRange(6, 12)
        when (Bytes.be16(f, 12)) {
            0x0806 -> {
                val op = Bytes.be16(f, 20)
                if (op == 1 && f.copyOfRange(38, 42).contentEquals(pdaIp)) {
                    val arp = ByteArray(28)
                    Bytes.putBe16(arp, 0, 1); Bytes.putBe16(arp, 2, 0x0800); arp[4] = 6; arp[5] = 4
                    Bytes.putBe16(arp, 6, 2)
                    System.arraycopy(pdaMac, 0, arp, 8, 6); System.arraycopy(pdaIp, 0, arp, 14, 4)
                    System.arraycopy(f, 22, arp, 18, 10)
                    emit(eth(0x0806, arp))
                }
            }
            0x0800 -> {
                if (Bytes.checksum(f, 14, 20) != 0) checksumErrors++
                val proto = f[23].toInt() and 0xFF
                val total = Bytes.be16(f, 16)
                val seg = f.copyOfRange(34, 14 + total)
                when (proto) {
                    17 -> handleUdp(seg)
                    6 -> {
                        val pseudo = ByteArray(12 + seg.size)
                        System.arraycopy(f, 26, pseudo, 0, 8); pseudo[9] = 6
                        Bytes.putBe16(pseudo, 10, seg.size); System.arraycopy(seg, 0, pseudo, 12, seg.size)
                        if (Bytes.checksum(pseudo, 0, pseudo.size) != 0) checksumErrors++
                        handleTcp(seg)
                    }
                }
            }
        }
    }

    private fun handleUdp(u: ByteArray) {
        val dport = Bytes.be16(u, 2)
        if (dport == 67) {
            val bootp = u.copyOfRange(8, u.size)
            val xid = Bytes.be32(bootp, 4)
            val type = bootp[242].toInt()
            val reply = ByteArray(300)
            reply[0] = 2; reply[1] = 1; reply[2] = 6
            Bytes.putBe32(reply, 4, xid)
            System.arraycopy(hostIp, 0, reply, 16, 4)
            System.arraycopy(bootp, 28, reply, 28, 6)
            val opts = byteArrayOf(0x63, 0x82.toByte(), 0x53, 0x63, 53, 1, (if (type == 1) 2 else 5).toByte(), 54, 4) + pdaIp + byteArrayOf(255.toByte())
            System.arraycopy(opts, 0, reply, 236, opts.size)
            val udp = ByteArray(8 + reply.size)
            Bytes.putBe16(udp, 0, 67); Bytes.putBe16(udp, 2, 68); Bytes.putBe16(udp, 4, udp.size)
            System.arraycopy(reply, 0, udp, 8, reply.size)
            emit(eth(0x0800, ipv4(17, byteArrayOf(-1, -1, -1, -1), udp)))
        } else if (dport == 5679 && u.size >= 9 && u[8] == 0x7F.toByte()) {
            if (conns.values.none { it.role == Role.CONTROL }) openConn(Role.CONTROL)
        }
    }

    // ---- Minimal TCP client ------------------------------------------------------

    enum class Role { CONTROL, RAPI }

    inner class Conn(val port: Int, val role: Role) {
        var sndNxt = Random.nextInt()
        var rcvNxt = 0
        var established = false
        val inbox = ByteQueue()
        var ctrlStage = 0
        var handles = HashMap<Int, String>()
        var readPos = HashMap<Int, Int>()
        var nextHandle = 0x1000
    }

    private fun openConn(role: Role) {
        val c = Conn(nextPort++, role)
        conns[c.port] = c
        val mss = byteArrayOf(2, 4, 0x05, 0xB4.toByte())
        emit(eth(0x0800, ipv4(6, hostIp, tcp(c, 0x02, ByteArray(0), mss))))
        c.sndNxt += 1
    }

    private fun handleTcp(t: ByteArray) {
        val dport = Bytes.be16(t, 2)
        val c = conns[dport] ?: return
        val seq = Bytes.be32(t, 4)
        val flags = t[13].toInt() and 0xFF
        val dataOff = ((t[12].toInt() shr 4) and 0xF) * 4
        val payload = t.copyOfRange(dataOff, t.size)
        if (flags and 0x12 == 0x12 && !c.established) {
            c.rcvNxt = seq + 1
            c.established = true
            emit(eth(0x0800, ipv4(6, hostIp, tcp(c, 0x10, ByteArray(0)))))
            onEstablished(c)
            return
        }
        if (payload.isEmpty()) return
        dataSegments++
        maxSegment = maxOf(maxSegment, payload.size)
        if (dropEvery > 0 && dataSegments % dropEvery == 0) { dropped++; return }
        if (seq == c.rcvNxt) {
            c.inbox.append(payload)
            c.rcvNxt += payload.size
        }
        emit(eth(0x0800, ipv4(6, hostIp, tcp(c, 0x10, ByteArray(0)))))
        process(c)
    }

    private fun write(c: Conn, data: ByteArray) {
        var off = 0
        while (off < data.size) {
            val n = minOf(1460, data.size - off)
            emit(eth(0x0800, ipv4(6, hostIp, tcp(c, 0x18, data.copyOfRange(off, off + n)))))
            c.sndNxt += n
            off += n
        }
    }

    // ---- ActiveSync device behaviour ----------------------------------------------

    private val infoBlock = hex(
        "F2 16 0A 20 5E 4F 22 C1 0F 6E A1 7E 26 F4 8E 81 05 00 00 00 02 00 00 00 0E 00 00 00" +
            " 57 00 69 00 6E 00 64 00 6F 00 77 00 73 00 2D 00 4E 00 75 00 67 00 67 00 65 00 74 00 00 00" +
            " 05 02 D7 04 11 0A 00 00 05 00 00 00 00 00 00 00 00 00 00 00 0F 00 00 00" +
            " 50 6F 63 6B 65 74 50 43 00 53 53 44 4B 00 00 0B 00 00 00 41 73 75 73 20 43 41 4E 4E 45 53 00" +
            " 02 00 00 00 05 00 00 00 02 00 00 00 05 00 00 00 02 00 00 00 00 00 00 00" +
            " 10 00 00 00 0C 00 00 00 5D 00 00 00 01 00 00 00")

    private fun onEstablished(c: Conn) {
        if (c.role == Role.CONTROL) write(c, Bytes.le32(0)) else write(c, Bytes.le32(1))
    }

    private fun process(c: Conn) {
        if (c.role == Role.CONTROL) {
            while (true) {
                when (c.ctrlStage) {
                    0 -> { if (c.inbox.size < 4) return; check(Bytes.le32(c.inbox.take(4), 0) == 3); write(c, Bytes.le32(6)); c.ctrlStage = 1 }
                    1 -> { if (c.inbox.size < 16) return; c.inbox.take(16); write(c, Bytes.le32(4) + Bytes.le32(infoBlock.size) + infoBlock); c.ctrlStage = 2 }
                    2 -> { if (c.inbox.size < 12) return; val r = c.inbox.take(12); check(Bytes.le32(r, 0) == 5); openConn(Role.RAPI); c.ctrlStage = 3 }
                    else -> return
                }
            }
        }
        while (c.inbox.size >= 4) {
            val size = Bytes.le32(c.inbox.copy(0, 4), 0)
            if (c.inbox.size < 4 + size) return
            val req = c.inbox.take(4 + size).copyOfRange(4, 4 + size)
            val reply = rapi(c, Bytes.le32(req, 0), req.copyOfRange(4, req.size))
            write(c, Bytes.le32(reply.size) + reply)
        }
    }

    private fun rapiStr(b: ByteArray, off: Int): Pair<String, Int> {
        val len = Bytes.le32(b, off)
        return String(b, off + 4, len, Charsets.UTF_16LE).trimEnd('\u0000') to off + 4 + len
    }

    private fun rapi(c: Conn, cmd: Int, body: ByteArray): ByteArray = when (cmd) {
        0x1a -> {
            val out = ByteArrayOutputStream()
            out.write(Bytes.leInts(0, 0, 2))
            for ((name, attrs, size) in listOf(Triple("Music", 0x10, 0), Triple("Notes.txt", 0x20, 1234))) {
                val n = (name + "\u0000").toByteArray(Charsets.UTF_16LE)
                out.write(Bytes.leInts(n.size, attrs, 0x5A5A0000, 0x01D00000, 0, size)); out.write(n)
            }
            out.toByteArray()
        }
        0x16 -> {
            val (path, off) = rapiStr(body, 0)
            val access = Bytes.le32(body, off)
            val disposition = Bytes.le32(body, off + 8)
            if (access == Rapi.GENERIC_READ && disposition == Rapi.OPEN_EXISTING) {
                if (files[path] == null) Bytes.leInts(2, -1)
                else { val h = c.nextHandle++; c.handles[h] = path; c.readPos[h] = 0; Bytes.leInts(0, h) }
            } else {
                val h = c.nextHandle++
                c.handles[h] = path
                files[path] = ByteArrayOutputStream()
                Bytes.leInts(0, h)
            }
        }
        0x17 -> {
            val h = Bytes.le32(body, 0)
            val max = Bytes.le32(body, 4)
            val all = files[c.handles[h]!!]!!.toByteArray()
            val pos = c.readPos[h]!!
            val n = minOf(max, all.size - pos)
            c.readPos[h] = pos + n
            Bytes.leInts(0, 1, n) + all.copyOfRange(pos, pos + n)
        }
        0x18 -> {
            val h = Bytes.le32(body, 0)
            val len = Bytes.le32(body, 4)
            files[c.handles[h]!!]!!.write(body, 8, len)
            Bytes.leInts(0, 1, len)
        }
        0x19 -> Bytes.leInts(0, 1)
        0x28 -> { createdDirs += rapiStr(body, 0).first; Bytes.leInts(0, 1) }
        0x2d -> { files.remove(rapiStr(body, 0).first); Bytes.leInts(0, 1) }
        0x5c -> Bytes.leInts(0, 1, 50_000_000, 0, 120_000_000, 0, 50_000_000, 0)
        else -> Bytes.leInts(120, 0)
    }

    // ---- Builders -----------------------------------------------------------------

    private fun emit(f: ByteArray) { toHost.put(f) }

    private fun eth(type: Int, payload: ByteArray): ByteArray {
        val f = ByteArray(14 + payload.size)
        System.arraycopy(hostMac, 0, f, 0, 6); System.arraycopy(pdaMac, 0, f, 6, 6)
        Bytes.putBe16(f, 12, type); System.arraycopy(payload, 0, f, 14, payload.size)
        return f
    }

    private fun ipv4(proto: Int, dst: ByteArray, payload: ByteArray): ByteArray {
        val p = ByteArray(20 + payload.size)
        p[0] = 0x45; Bytes.putBe16(p, 2, p.size); p[8] = 128.toByte(); p[9] = proto.toByte()
        System.arraycopy(pdaIp, 0, p, 12, 4); System.arraycopy(dst, 0, p, 16, 4)
        Bytes.putBe16(p, 10, Bytes.checksum(p, 0, 20))
        System.arraycopy(payload, 0, p, 20, payload.size)
        return p
    }

    private fun tcp(c: Conn, flags: Int, payload: ByteArray, opts: ByteArray = ByteArray(0)): ByteArray {
        val hl = 20 + opts.size
        val t = ByteArray(hl + payload.size)
        Bytes.putBe16(t, 0, c.port); Bytes.putBe16(t, 2, 990)
        Bytes.putBe32(t, 4, c.sndNxt); Bytes.putBe32(t, 8, c.rcvNxt)
        t[12] = ((hl / 4) shl 4).toByte(); t[13] = flags.toByte(); Bytes.putBe16(t, 14, 8192)
        System.arraycopy(opts, 0, t, 20, opts.size); System.arraycopy(payload, 0, t, hl, payload.size)
        val pseudo = ByteArray(12 + t.size)
        System.arraycopy(pdaIp, 0, pseudo, 0, 4); System.arraycopy(hostIp, 0, pseudo, 4, 4); pseudo[9] = 6
        Bytes.putBe16(pseudo, 10, t.size); System.arraycopy(t, 0, pseudo, 12, t.size)
        Bytes.putBe16(t, 16, Bytes.checksum(pseudo, 0, pseudo.size))
        return t
    }

    private fun hex(s: String) = s.trim().split(Regex("\\s+")).map { it.toInt(16).toByte() }.toByteArray()
}

class FakePdaTest {
    private fun session(fake: FakePda): Pair<NetStack, Rapi> {
        val stack = NetStack(fake, byteArrayOf(0x80.toByte(), 0, 0x60, 0x0F, 0xE8.toByte(), 0)) { println("[net] $it") }
        stack.start()
        assertTrue("DHCP lease", stack.awaitLease(10_000))
        val ctrl = stack.accept(10_000)!!
        stack.wakeUpEnabled = false
        val info = ActiveSync.handshake(ctrl) { println("[as] $it") }
        assertEquals("Windows-Nugget", info.name)
        assertEquals("Asus CANNES", info.model)
        assertEquals("PocketPC/SSDK", info.platform)
        assertEquals(0, info.passwordKey)
        ActiveSync.requestRapi(ctrl, 1)
        val rc = stack.accept(10_000)!!
        assertEquals(1, Bytes.le32(rc.readFully(4, 5000), 0))
        return stack to Rapi(rc)
    }

    @Test
    fun connectsListsAndUploadsCleanly() = runUpload(dropEvery = 0, size = 300_000)

    @Test
    fun survivesHeavyPacketLossOnALargeUpload() = runUpload(dropEvery = 7, size = 2_000_000)

    @Test
    fun survivesLightPacketLossOnAHugeUpload() = runUpload(dropEvery = 200, size = 8_000_000)

    private fun runUpload(dropEvery: Int, size: Int) {
        val fake = FakePda(dropEvery)
        val (stack, rapi) = session(fake)
        try {
            val list = rapi.listDir("\\My Documents")
            assertEquals(listOf("Music", "Notes.txt"), list.map { it.name })
            assertTrue(list[0].isDir)
            assertEquals(1234L, list[1].size)

            val free = rapi.diskFree("\\My Documents")!!
            assertEquals(50_000_000L, free.first)

            rapi.createDirectory("\\My Documents\\New")
            assertEquals(listOf("\\My Documents\\New"), fake.createdDirs)

            val data = Random(1).nextBytes(size)
            val path = "\\My Documents\\Big file.bin"
            val start = System.currentTimeMillis()
            val h = rapi.createFile(path)
            var off = 0
            while (off < data.size) {
                val n = minOf(32 * 1024, data.size - off)
                rapi.write(h, data, off, n)
                off += n
            }
            rapi.closeHandle(h)
            val ms = System.currentTimeMillis() - start
            println("Uploaded ${data.size} bytes in ${ms}ms; dropped ${fake.dropped} segments; largest segment ${fake.maxSegment}; " +
                "dupAcks ${stack.dupAcksSeen}, fast ${stack.fastRetransmits}, timeout ${stack.timeoutRetransmits}")
            assertArrayEquals(data, fake.files[path]!!.toByteArray())
            assertEquals(0, fake.checksumErrors)
            assertTrue(fake.maxSegment <= 1460)
            if (dropEvery > 0) assertTrue("loss was exercised", fake.dropped > 10)
        } finally {
            stack.stop()
        }
    }

    @Test
    fun downloadsAFileIntact() = runDownload(dropEvery = 0, size = 1_000_000)

    @Test
    fun downloadsAFileIntactDespiteLoss() = runDownload(dropEvery = 5, size = 3_000_000)

    private fun runDownload(dropEvery: Int, size: Int) {
        val fake = FakePda(dropEvery)
        val (stack, rapi) = session(fake)
        try {
            val data = Random(2).nextBytes(size)
            val path = "\\Storage Card\\Photo.jpg"
            fake.files[path] = ByteArrayOutputStream().apply { write(data) }

            // Missing file gives a clean "file not found"
            try { rapi.openForRead("\\nope.txt"); throw AssertionError("should have failed") }
            catch (e: RapiException) { assertEquals(2, e.code) }

            val start = System.currentTimeMillis()
            val h = rapi.openForRead(path)
            val got = ByteArrayOutputStream()
            while (true) {
                val chunk = rapi.read(h, 32 * 1024)
                if (chunk.isEmpty()) break
                got.write(chunk)
            }
            rapi.closeHandle(h)
            println("Downloaded ${data.size} bytes in ${System.currentTimeMillis() - start}ms (dropped ${fake.dropped} of our segments)")
            assertArrayEquals(data, got.toByteArray())
            assertEquals(0, fake.checksumErrors)
        } finally {
            stack.stop()
        }
    }

    @Test
    fun parsesRealDeviceInfo() {
        val hexStr = "F2 16 0A 20 5E 4F 22 C1 0F 6E A1 7E 26 F4 8E 81 05 00 00 00 02 00 00 00 0E 00 00 00 57 00 69 00 6E 00 64 00 6F 00 77 00 73 00 2D 00 4E 00 75 00 67 00 67 00 65 00 74 00 00 00 05 02 D7 04 11 0A 00 00 05 00 00 00 00 00 00 00 00 00 00 00 0F 00 00 00 50 6F 63 6B 65 74 50 43 00 53 53 44 4B 00 00 0B 00 00 00 41 73 75 73 20 43 41 4E 4E 45 53 00 02 00 00 00 05 00 00 00 02 00 00 00 05 00 00 00 02 00 00 00 00 00 00 00 10 00 00 00 0C 00 00 00 5D 00 00 00 01 00 00 00"
        val b = hexStr.split(" ").map { it.toInt(16).toByte() }.toByteArray()
        assertEquals(153, b.size)
        val i = ActiveSync.parseInfo(b)
        assertEquals(DeviceInfo("Windows-Nugget", 5, 2, "PocketPC/SSDK", "Asus CANNES", 0), i)
    }

    @Test
    fun rapiPathsAndStrings() {
        assertEquals("\\My Documents\\a.txt", Rapi.join("\\My Documents", "a.txt"))
        assertEquals("\\a.txt", Rapi.join("\\", "a.txt"))
        assertEquals("\\My Documents", Rapi.parent("\\My Documents\\Music"))
        assertEquals("\\", Rapi.parent("\\My Documents"))
        // Matches the bytes the real PDA accepted for CeCreateFile's path
        val s = Bytes.rapiString("\\My")
        assertArrayEquals(byteArrayOf(8, 0, 0, 0, 0x5C, 0, 0x4D, 0, 0x79, 0, 0, 0), s)
    }
}
