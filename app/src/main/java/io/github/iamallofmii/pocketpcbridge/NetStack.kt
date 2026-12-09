package io.github.iamallofmii.pocketpcbridge

import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.random.Random

/** Anything that can move Ethernet frames: the USB link in the app, a fake in tests. */
interface FrameLink {
    fun send(frames: List<ByteArray>)
    fun receive(timeoutMs: Int): List<ByteArray>
    fun pollControl() {}
}

/**
 * A deliberately small IPv4 stack for a two-host network (us and the PDA):
 * ARP, a DHCP client, ICMP echo replies, the ActiveSync wake-up byte, and a TCP
 * server with segmentation, flow control and retransmission.
 *
 * Pure Kotlin so it can be tested on the JVM.
 */
class NetStack(
    private val link: FrameLink,
    initialMac: ByteArray?,
    private val log: (String) -> Unit,
) {
    companion object {
        private val BROADCAST_MAC = ByteArray(6) { 0xFF.toByte() }
        private val ZERO_IP = ByteArray(4)
        private val BROADCAST_IP = ByteArray(4) { 0xFF.toByte() }
        val DEFAULT_PDA_IP = byteArrayOf(169.toByte(), 254.toByte(), 2, 1)
        const val ACTIVESYNC_PORT = 990
        private const val OUR_MSS = 1460
        private const val MAX_RETRIES = 12
    }

    val lock = ReentrantLock()
    private val changed = lock.newCondition()

    var ourMac: ByteArray = initialMac ?: ByteArray(6)
        private set
    var pdaMac: ByteArray? = null
        private set
    var ourIp: ByteArray? = null
        private set
    var pdaIp: ByteArray? = null
        private set
    private var offeredIp: ByteArray? = null
    private val xid = Random.nextInt()
    private var lastDhcp = 0L
    private var dhcpAttempts = 0
    private var ipId = 1

    /** Send the ActiveSync wake-up byte periodically until a connection arrives. */
    @Volatile var wakeUpEnabled = true
    private var lastWake = 0L
    private var wakeUps = 0
    private var leaseAt = 0L
    private var pingSentAt = 0L
    private var pingOk = false
    private var arpLogged = false
    private var framesIn = 0
    private var framesAtLastWake = 0
    private var pingOkAt = 0L
    private var diagLines = 0

    private val conns = HashMap<Int, TcpConn>()
    var fastRetransmits = 0
    var timeoutRetransmits = 0
    var dupAcksSeen = 0
    private val acceptQueue = ArrayDeque<TcpConn>()

    @Volatile var running = false
        private set
    @Volatile var failure: String? = null
        private set
    private var thread: Thread? = null

    // ---- Lifecycle ----------------------------------------------------------

    fun start() {
        running = true
        thread = Thread({ loop() }, "pda-net").apply { isDaemon = true; start() }
    }

    fun stop() {
        running = false
        thread?.join(1500)
        lock.withLock {
            conns.values.forEach { it.closed = true }
            conns.clear()
            changed.signalAll()
        }
    }

    private fun loop() {
        var lastCtrl = 0L
        try {
            while (running) {
                val frames = link.receive(10)
                val now = System.currentTimeMillis()
                lock.withLock {
                    for (f in frames) handleFrame(f)
                    timers(now)
                }
                if (now - lastCtrl > 250) {
                    lastCtrl = now
                    link.pollControl()
                }
            }
        } catch (e: Exception) {
            failure = e.message ?: e.javaClass.simpleName
            log("Network loop stopped: $failure")
        } finally {
            lock.withLock {
                running = false
                conns.values.forEach { it.closed = true }
                changed.signalAll()
            }
        }
    }

    fun awaitLease(timeoutMs: Long): Boolean = lock.withLock {
        var remaining = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (ourIp == null && running && remaining > 0) remaining = changed.awaitNanos(remaining)
        ourIp != null
    }

    fun accept(timeoutMs: Long): TcpConn? = lock.withLock {
        var remaining = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (acceptQueue.isEmpty() && running && remaining > 0) remaining = changed.awaitNanos(remaining)
        acceptQueue.removeFirstOrNull()
    }

    // ---- Timers -------------------------------------------------------------

    private fun timers(now: Long) {
        if (ourIp == null && now - lastDhcp > 3000) {
            lastDhcp = now
            dhcpAttempts++
            if (dhcpAttempts == 1 || dhcpAttempts % 5 == 0) log("Asking the PDA for an address (DHCP #$dhcpAttempts)")
            send(buildDhcp(if (offeredIp == null) 1 else 3))
            send(buildArpRequest(ZERO_IP, DEFAULT_PDA_IP))
        }
        val pIp = pdaIp
        val pMac = pdaMac
        val me = ourIp
        if (me != null && pIp != null && pMac != null && wakeUpEnabled && pingSentAt == 0L) {
            // Introduce ourselves first, like the probe did: the PDA learns our address from this.
            pingSentAt = now
            val icmp = ByteArray(40)
            icmp[0] = 8
            Bytes.putBe16(icmp, 4, 0x4D50); Bytes.putBe16(icmp, 6, 1)
            for (i in 8 until 40) icmp[i] = ('a'.code + i % 26).toByte()
            Bytes.putBe16(icmp, 2, Bytes.checksum(icmp, 0, icmp.size))
            send(buildEth(pMac, 0x0800, buildIpv4(1, me, pIp, icmp)))
        }
        val readyToWake = (pingOk && now - pingOkAt > 2000) || (pingSentAt > 0 && now - pingSentAt > 4000)
        if (me != null && pIp != null && pMac != null && wakeUpEnabled && readyToWake && now - lastWake > 4000) {
            lastWake = now
            wakeUps++
            log("Sending ActiveSync wake-up #$wakeUps (heard ${framesIn - framesAtLastWake} frames from the PDA since the last one)")
            framesAtLastWake = framesIn
            send(buildEth(pMac, 0x0800, buildIpv4(17, me, pIp, buildUdp(50000, 5679, byteArrayOf(0x7F)))))
        }
        val dead = ArrayList<Int>()
        for ((key, c) in conns) {
            if (!c.established) {
                if (now - c.lastSynAck > 1000) {
                    if (++c.retries > 6) { dead += key; continue }
                    c.lastSynAck = now
                    sendSynAck(c)
                }
                continue
            }
            val inflight = c.sndNxt - c.sndUna
            if (inflight > 0 && c.rtoDeadline in 1..now) {
                if (++c.retries > MAX_RETRIES) {
                    log("TCP connection to PDA port ${c.pdaPort} timed out")
                    c.closed = true
                    dead += key
                    continue
                }
                timeoutRetransmits++
                c.sndNxt = c.sndUna      // go back and resend everything unacknowledged
                c.rto = minOf(c.rto * 2, 5000L)
                c.rtoDeadline = 0
                transmit(c, now)
            } else if (inflight == 0 && c.sendQ.size > 0 && c.peerWindow == 0 && now - c.lastTx > 1000) {
                transmit(c, now, probe = true) // zero-window probe
            }
        }
        if (dead.isNotEmpty()) {
            dead.forEach { conns.remove(it) }
            changed.signalAll()
        }
    }

    // ---- Receive path -------------------------------------------------------

    private fun handleFrame(f: ByteArray) {
        if (f.size < 14) return
        framesIn++
        if (wakeUpEnabled && ourIp != null && diagLines < 80) describeFrame(f)?.let { diagLines++; log("  PDA sent: $it") }
        when (Bytes.be16(f, 12)) {
            0x0806 -> handleArp(f)
            0x0800 -> handleIpv4(f)
        }
    }

    /** One-line summary of a frame, for diagnosing the wake-up stage. Null for routine noise. */
    private fun describeFrame(f: ByteArray): String? {
        return when (Bytes.be16(f, 12)) {
            0x0806 -> if (f.size >= 42) "ARP ${if (Bytes.be16(f, 20) == 1) "who-has" else "reply"} ${Bytes.ip(f.copyOfRange(38, 42))} (from ${Bytes.ip(f.copyOfRange(28, 32))})" else null
            0x86DD -> null
            0x0800 -> {
                if (f.size < 34) return null
                val ihl = (f[14].toInt() and 0x0F) * 4
                val l4 = 14 + ihl
                val src = Bytes.ip(f.copyOfRange(26, 30))
                val dst = Bytes.ip(f.copyOfRange(30, 34))
                when (f[23].toInt() and 0xFF) {
                    1 -> if (f.size >= l4 + 2) {
                        val t = f[l4].toInt() and 0xFF
                        val code = f[l4 + 1].toInt() and 0xFF
                        when {
                            t == 3 && code == 3 && f.size >= l4 + 8 + 28 ->
                                "ICMP port unreachable for UDP port ${Bytes.be16(f, l4 + 8 + 20 + 2)}: nothing is listening there on the PDA"
                            t == 3 -> "ICMP destination unreachable (code $code)"
                            t == 0 || t == 8 -> null
                            else -> "ICMP type $t code $code"
                        }
                    } else null
                    6 -> if (f.size >= l4 + 14) {
                        val fl = f[l4 + 13].toInt() and 0xFF
                        val names = listOf(0x02 to "SYN", 0x10 to "ACK", 0x01 to "FIN", 0x04 to "RST", 0x08 to "PSH")
                            .filter { fl and it.first != 0 }.joinToString("+") { it.second }
                        "TCP $src:${Bytes.be16(f, l4)} -> $dst:${Bytes.be16(f, l4 + 2)} [$names]"
                    } else null
                    17 -> if (f.size >= l4 + 4) {
                        val sp = Bytes.be16(f, l4); val dp = Bytes.be16(f, l4 + 2)
                        if (sp == 137 || dp == 137 || dp == 5355 || sp == 67) null else "UDP $src:$sp -> $dst:$dp"
                    } else null
                    else -> "IP protocol ${f[23].toInt() and 0xFF} $src -> $dst"
                }
            }
            else -> "Ethertype 0x%04X".format(Bytes.be16(f, 12))
        }
    }

    private fun handleArp(f: ByteArray) {
        if (f.size < 42) return
        val op = Bytes.be16(f, 20)
        val senderMac = f.copyOfRange(22, 28)
        val senderIp = f.copyOfRange(28, 32)
        val targetIp = f.copyOfRange(38, 42)
        if (op == 1) {
            val me = ourIp ?: offeredIp ?: return
            if (targetIp.contentEquals(me)) {
                if (!arpLogged) { arpLogged = true; log("The PDA asked for our hardware address; answered") }
                send(buildArpReply(senderMac, senderIp, me))
            }
        } else if (op == 2 && pdaMac == null && senderIp.contentEquals(pdaIp ?: DEFAULT_PDA_IP)) {
            pdaMac = senderMac
        }
    }

    private fun handleIpv4(f: ByteArray) {
        if (f.size < 34) return
        val ihl = (f[14].toInt() and 0x0F) * 4
        val total = Bytes.be16(f, 16)
        val proto = f[23].toInt() and 0xFF
        val src = f.copyOfRange(26, 30)
        val dst = f.copyOfRange(30, 34)
        val l4 = 14 + ihl
        val end = minOf(14 + total, f.size)
        when (proto) {
            17 -> if (end >= l4 + 8 && Bytes.be16(f, l4) == 67 && Bytes.be16(f, l4 + 2) == 68) handleDhcp(f, l4 + 8)
            1 -> {
                val me = ourIp ?: return
                if (end >= l4 + 8 && f[l4].toInt() == 0 && !pingOk) {
                    pingOk = true
                    pingOkAt = System.currentTimeMillis()
                    log("The PDA answered our ping")
                }
                if (end >= l4 + 8 && f[l4].toInt() == 8 && dst.contentEquals(me)) {
                    val icmp = f.copyOfRange(l4, end)
                    icmp[0] = 0; icmp[2] = 0; icmp[3] = 0
                    Bytes.putBe16(icmp, 2, Bytes.checksum(icmp, 0, icmp.size))
                    send(buildEth(f.copyOfRange(6, 12), 0x0800, buildIpv4(1, me, src, icmp)))
                }
            }
            6 -> if (end >= l4 + 20) handleTcp(f, l4, end, src, dst)
        }
    }

    private fun handleDhcp(f: ByteArray, off: Int) {
        if (f.size < off + 240 || Bytes.be32(f, off + 4) != xid || Bytes.be32(f, off + 236) != 0x63825363) return
        val yiaddr = f.copyOfRange(off + 16, off + 20)
        var msgType = 0
        var serverId: ByteArray? = null
        var p = off + 240
        while (p + 1 < f.size) {
            val code = f[p].toInt() and 0xFF
            if (code == 255) break
            if (code == 0) { p++; continue }
            val len = f[p + 1].toInt() and 0xFF
            if (p + 2 + len > f.size) break
            when (code) {
                53 -> msgType = f[p + 2].toInt() and 0xFF
                54 -> serverId = f.copyOfRange(p + 2, p + 2 + len)
            }
            p += 2 + len
        }
        when (msgType) {
            2 -> if (offeredIp == null) {
                offeredIp = yiaddr
                pdaIp = serverId ?: f.copyOfRange(26, 30)
                pdaMac = f.copyOfRange(6, 12)
                send(buildDhcp(3))
            }
            5 -> if (ourIp == null) {
                ourIp = yiaddr
                leaseAt = System.currentTimeMillis()
                if (pdaIp == null) pdaIp = serverId ?: f.copyOfRange(26, 30)
                if (pdaMac == null) pdaMac = f.copyOfRange(6, 12)
                log("Got address ${Bytes.ip(yiaddr)} from the PDA (${Bytes.ip(pdaIp!!)})")
                changed.signalAll()
            }
            6 -> { log("The PDA refused our DHCP request; starting over"); offeredIp = null }
        }
    }

    private fun handleTcp(f: ByteArray, l4: Int, end: Int, src: ByteArray, dst: ByteArray) {
        val me = ourIp ?: return
        if (!dst.contentEquals(me)) return
        val sport = Bytes.be16(f, l4)
        val dport = Bytes.be16(f, l4 + 2)
        val seq = Bytes.be32(f, l4 + 4)
        val ack = Bytes.be32(f, l4 + 8)
        val dataOff = ((f[l4 + 12].toInt() shr 4) and 0x0F) * 4
        val flags = f[l4 + 13].toInt() and 0xFF
        val window = Bytes.be16(f, l4 + 14)
        val key = (sport shl 16) or dport
        val now = System.currentTimeMillis()
        val isSyn = flags and 0x02 != 0
        val isAck = flags and 0x10 != 0
        val isRst = flags and 0x04 != 0
        val isFin = flags and 0x01 != 0

        if (isSyn && !isAck) {
            if (dport != ACTIVESYNC_PORT) {
                log("The PDA tried to connect to our port $dport (not 990); refusing")
                send(buildTcp(src, sport, dport, 0, seq + 1, 0x14, ByteArray(0), 0)) // RST+ACK
                return
            }
            val existing = conns[key]
            if (existing != null && !existing.established) { sendSynAck(existing); return }
            log("The PDA is connecting to us on port $dport")
            var mss = 536
            var p = l4 + 20
            while (p < l4 + dataOff && p < end) {
                val kind = f[p].toInt() and 0xFF
                if (kind == 0) break
                if (kind == 1) { p++; continue }
                if (p + 1 >= end) break
                val len = f[p + 1].toInt() and 0xFF
                if (len < 2) break
                if (kind == 2 && len == 4) mss = Bytes.be16(f, p + 2)
                p += len
            }
            val c = TcpConn(sport, dport, Random.nextInt(), seq + 1)
            c.mss = minOf(mss, OUR_MSS)
            c.peerWindow = window
            c.lastSynAck = now
            conns[key] = c
            sendSynAck(c)
            return
        }

        val c = conns[key] ?: run {
            if (!isRst) send(buildTcp(src, sport, dport, ack, seq + (end - l4 - dataOff), 0x14, ByteArray(0), 0))
            return
        }
        if (isRst) {
            c.closed = true
            conns.remove(key)
            changed.signalAll()
            return
        }
        if (isAck) {
            if (!c.established && ack == c.iss + 1) {
                c.established = true
                c.retries = 0
                acceptQueue.addLast(c)
            }
            if (c.established && ack - c.sndUna > 0 && ack - c.sndNxt <= 0) {
                c.sendQ.drop(ack - c.sndUna)
                c.sndUna = ack
                c.retries = 0
                c.rto = 300
                c.dupAcks = 0
                c.rtoDeadline = if (c.sndUna == c.sndNxt) 0 else now + c.rto
            } else if (c.established && ack == c.sndUna && c.sndNxt != c.sndUna &&
                end - l4 - dataOff == 0 && !isFin && window == c.peerWindow) {
                // Duplicate ACK: the PDA is missing the segment at sndUna.
                dupAcksSeen++
                if (++c.dupAcks >= 2 && !(c.fastRetxDone && c.fastRetxUna == c.sndUna)) {
                    fastRetransmits++
                    c.fastRetxDone = true
                    c.fastRetxUna = c.sndUna  // only once per hole
                    c.sndNxt = c.sndUna      // fast retransmit (go-back-N)
                    c.rtoDeadline = 0
                }
            }
            c.peerWindow = window
        }
        val payloadLen = end - l4 - dataOff
        var needAck = false
        if (payloadLen > 0) {
            if (seq == c.rcvNxt) {
                c.recvQ.append(f, l4 + dataOff, payloadLen)
                c.rcvNxt += payloadLen
            }
            needAck = true
        }
        if (isFin && seq + payloadLen == c.rcvNxt) {
            c.rcvNxt += 1
            c.peerFin = true
            send(buildTcp(src, sport, dport, c.sndNxt, c.rcvNxt, 0x11, ByteArray(0), c.ourWindow()))
            c.sndNxt += 1
            c.closed = true
            conns.remove(key)
            needAck = false
        }
        if (needAck) send(buildTcp(src, sport, dport, c.sndNxt, c.rcvNxt, 0x10, ByteArray(0), c.ourWindow()))
        if (!c.closed) transmit(c, now)
        changed.signalAll()
    }

    private fun sendSynAck(c: TcpConn) {
        val opts = ByteArray(4).also { it[0] = 2; it[1] = 4; Bytes.putBe16(it, 2, OUR_MSS) }
        send(buildTcp(pdaIp!!, c.pdaPort, c.ourPort, c.iss, c.rcvNxt, 0x12, ByteArray(0), c.ourWindow(), opts))
    }

    /** Send as much queued data as the PDA's window allows. Call with the lock held. */
    private fun transmit(c: TcpConn, now: Long, probe: Boolean = false) {
        if (!c.established || c.closed) return
        val frames = ArrayList<ByteArray>()
        val cap = maxOf(c.mss, 1)
        while (true) {
            val inflight = c.sndNxt - c.sndUna
            val unsent = c.sendQ.size - inflight
            if (unsent <= 0) break
            val window = if (probe && frames.isEmpty()) cap else minOf(c.peerWindow, 16 * cap)
            val room = window - inflight
            if (room <= 0) break
            val len = minOf(cap, unsent, room)
            frames += buildTcp(pdaIp!!, c.pdaPort, c.ourPort, c.sndNxt, c.rcvNxt, 0x18,
                c.sendQ.copy(inflight, len), c.ourWindow())
            c.sndNxt += len
            if (c.rtoDeadline == 0L) c.rtoDeadline = now + c.rto
            if (frames.size >= 16) break
        }
        if (frames.isNotEmpty()) {
            c.lastTx = now
            link.send(frames)
        }
    }

    private fun send(frame: ByteArray) = link.send(listOf(frame))

    // ---- TCP connection --------------------------------------------------------

    inner class TcpConn(val pdaPort: Int, val ourPort: Int, val iss: Int, var rcvNxt: Int) : PdaStream {
        var established = false
        @Volatile var closed = false
        var peerFin = false
        var sndUna = iss + 1
        var sndNxt = iss + 1
        val sendQ = ByteQueue()
        val recvQ = ByteQueue()
        var peerWindow = 4096
        var mss = 536
        var rto = 300L
        var dupAcks = 0
        var fastRetxDone = false
        var fastRetxUna = 0
        var rtoDeadline = 0L
        var retries = 0
        var lastSynAck = 0L
        var lastTx = 0L

        fun ourWindow() = (65535 - recvQ.size).coerceAtLeast(0)

        /** Queue bytes for the PDA; blocks only if a large backlog builds up. */
        override fun write(data: ByteArray) = lock.withLock {
            if (closed) throw IOException("The connection to the PDA closed")
            sendQ.append(data)
            transmit(this, System.currentTimeMillis())
            while (sendQ.size > 256 * 1024 && !closed && running) changed.await(500, TimeUnit.MILLISECONDS)
            if (closed) throw IOException("The connection to the PDA closed")
        }

        override fun readFully(n: Int, timeoutMs: Long): ByteArray = lock.withLock {
            var remaining = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (recvQ.size < n) {
                if (closed || peerFin || !running) throw IOException("The PDA closed the connection")
                if (remaining <= 0) throw ReadTimeout()
                remaining = changed.awaitNanos(remaining)
            }
            recvQ.take(n)
        }

        fun close() = lock.withLock {
            if (closed) return@withLock
            closed = true
            conns.remove((pdaPort shl 16) or ourPort)
            try { send(buildTcp(pdaIp!!, pdaPort, ourPort, sndNxt, rcvNxt, 0x14, ByteArray(0), 0)) } catch (_: Exception) {}
            changed.signalAll()
        }
    }

    class ReadTimeout : IOException("Timed out waiting for the PDA")

    // ---- Frame builders ------------------------------------------------------

    private fun buildTcp(
        dst: ByteArray, dport: Int, sport: Int, seq: Int, ack: Int, flags: Int,
        payload: ByteArray, window: Int, options: ByteArray = ByteArray(0),
    ): ByteArray {
        val me = ourIp!!
        val hlen = 20 + options.size
        val t = ByteArray(hlen + payload.size)
        Bytes.putBe16(t, 0, sport); Bytes.putBe16(t, 2, dport)
        Bytes.putBe32(t, 4, seq); Bytes.putBe32(t, 8, ack)
        t[12] = ((hlen / 4) shl 4).toByte()
        t[13] = flags.toByte()
        Bytes.putBe16(t, 14, window)
        System.arraycopy(options, 0, t, 20, options.size)
        System.arraycopy(payload, 0, t, hlen, payload.size)
        val pseudo = ByteArray(12 + t.size)
        System.arraycopy(me, 0, pseudo, 0, 4)
        System.arraycopy(dst, 0, pseudo, 4, 4)
        pseudo[9] = 6
        Bytes.putBe16(pseudo, 10, t.size)
        System.arraycopy(t, 0, pseudo, 12, t.size)
        Bytes.putBe16(t, 16, Bytes.checksum(pseudo, 0, pseudo.size))
        return buildEth(pdaMac ?: BROADCAST_MAC, 0x0800, buildIpv4(6, me, dst, t))
    }

    private fun buildDhcp(type: Int): ByteArray {
        val bootp = ByteArray(236)
        bootp[0] = 1; bootp[1] = 1; bootp[2] = 6
        Bytes.putBe32(bootp, 4, xid)
        bootp[10] = 0x80.toByte()
        System.arraycopy(ourMac, 0, bootp, 28, 6)
        val opts = java.io.ByteArrayOutputStream()
        opts.write(byteArrayOf(0x63, 0x82.toByte(), 0x53, 0x63))
        opts.write(byteArrayOf(53, 1, type.toByte()))
        if (type == 3) {
            opts.write(byteArrayOf(50, 4)); opts.write(offeredIp!!)
            pdaIp?.let { opts.write(byteArrayOf(54, 4)); opts.write(it) }
        }
        opts.write(byteArrayOf(55, 3, 1, 3, 6))
        opts.write(255)
        var payload = bootp + opts.toByteArray()
        if (payload.size < 300) payload = payload.copyOf(300)
        return buildEth(BROADCAST_MAC, 0x0800, buildIpv4(17, ZERO_IP, BROADCAST_IP, buildUdp(68, 67, payload)))
    }

    private fun buildArpRequest(senderIp: ByteArray, target: ByteArray): ByteArray {
        val arp = ByteArray(28)
        Bytes.putBe16(arp, 0, 1); Bytes.putBe16(arp, 2, 0x0800)
        arp[4] = 6; arp[5] = 4
        Bytes.putBe16(arp, 6, 1)
        System.arraycopy(ourMac, 0, arp, 8, 6)
        System.arraycopy(senderIp, 0, arp, 14, 4)
        System.arraycopy(target, 0, arp, 24, 4)
        return buildEth(BROADCAST_MAC, 0x0806, arp)
    }

    private fun buildArpReply(targetMac: ByteArray, targetIp: ByteArray, me: ByteArray): ByteArray {
        val arp = ByteArray(28)
        Bytes.putBe16(arp, 0, 1); Bytes.putBe16(arp, 2, 0x0800)
        arp[4] = 6; arp[5] = 4
        Bytes.putBe16(arp, 6, 2)
        System.arraycopy(ourMac, 0, arp, 8, 6)
        System.arraycopy(me, 0, arp, 14, 4)
        System.arraycopy(targetMac, 0, arp, 18, 6)
        System.arraycopy(targetIp, 0, arp, 24, 4)
        return buildEth(targetMac, 0x0806, arp)
    }

    private fun buildEth(dst: ByteArray, type: Int, payload: ByteArray): ByteArray {
        val f = ByteArray(14 + payload.size)
        System.arraycopy(dst, 0, f, 0, 6)
        System.arraycopy(ourMac, 0, f, 6, 6)
        Bytes.putBe16(f, 12, type)
        System.arraycopy(payload, 0, f, 14, payload.size)
        return f
    }

    private fun buildIpv4(proto: Int, src: ByteArray, dst: ByteArray, payload: ByteArray): ByteArray {
        val p = ByteArray(20 + payload.size)
        p[0] = 0x45
        Bytes.putBe16(p, 2, p.size)
        Bytes.putBe16(p, 4, ipId++ and 0xFFFF)
        p[8] = 64
        p[9] = proto.toByte()
        System.arraycopy(src, 0, p, 12, 4)
        System.arraycopy(dst, 0, p, 16, 4)
        Bytes.putBe16(p, 10, Bytes.checksum(p, 0, 20))
        System.arraycopy(payload, 0, p, 20, payload.size)
        return p
    }

    private fun buildUdp(sport: Int, dport: Int, payload: ByteArray): ByteArray {
        val u = ByteArray(8 + payload.size)
        Bytes.putBe16(u, 0, sport); Bytes.putBe16(u, 2, dport); Bytes.putBe16(u, 4, u.size)
        System.arraycopy(payload, 0, u, 8, payload.size)
        return u
    }
}
