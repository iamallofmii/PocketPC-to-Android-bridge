package io.github.iamallofmii.pocketpcbridge

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.hardware.usb.UsbRequest
import android.os.Build
import java.nio.ByteBuffer
import java.util.concurrent.TimeoutException
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * User-space RNDIS host: the USB half of the link.
 * Turns the PDA's USB function into something that sends and receives Ethernet frames.
 */
class UsbRndisLink(
    private val usb: UsbManager,
    val device: UsbDevice,
    private val log: (String) -> Unit,
) : FrameLink {
    companion object {
        private const val PACKET_MSG = 0x00000001
        private const val INITIALIZE_MSG = 0x00000002
        private const val HALT_MSG = 0x00000003
        private const val QUERY_MSG = 0x00000004
        private const val SET_MSG = 0x00000005
        private const val KEEPALIVE_MSG = 0x00000008
        private const val INITIALIZE_CMPLT = 0x80000002.toInt()
        private const val QUERY_CMPLT = 0x80000004.toInt()
        private const val SET_CMPLT = 0x80000005.toInt()
        private const val INDICATE_STATUS = 0x80000007.toInt()
        private const val KEEPALIVE_CMPLT = 0x80000008.toInt()

        private const val OID_GEN_CURRENT_PACKET_FILTER = 0x0001010E
        private const val OID_802_3_PERMANENT_ADDRESS = 0x01010101

        const val HOST_MAX_TRANSFER = 0x4000

        fun isRndis(d: UsbDevice) = (0 until d.interfaceCount).map { d.getInterface(it) }.any { isRndisControl(it) }

        private fun isRndisControl(it: UsbInterface) =
            (it.interfaceClass == 0xEF && it.interfaceSubclass == 0x01 && it.interfaceProtocol == 0x01) ||
                (it.interfaceClass == 0xE0 && it.interfaceSubclass == 0x01 && it.interfaceProtocol == 0x03) ||
                (it.interfaceClass == 0x02 && it.interfaceSubclass == 0x02 && it.interfaceProtocol == 0xFF)
    }

    private var conn: UsbDeviceConnection? = null
    private lateinit var commIntf: UsbInterface
    private lateinit var dataIntf: UsbInterface
    private var notifyEp: UsbEndpoint? = null
    private lateinit var bulkIn: UsbEndpoint
    private lateinit var bulkOut: UsbEndpoint

    private var requestId = 1
    private var initialised = false
    private val outLock = Any()
    private val ctrlLock = Any()
    private val rxBuf = ByteArray(HOST_MAX_TRANSFER)

    // Queued (asynchronous) USB reads: they wait without being cancelled, so a
    // transfer that is half-way through arriving is never thrown away.
    private var asyncMode = false
    private var rxReq: UsbRequest? = null
    private var notifyReq: UsbRequest? = null
    private val rxByteBuf: ByteBuffer = ByteBuffer.allocate(HOST_MAX_TRANSFER)
    private val notifyByteBuf: ByteBuffer = ByteBuffer.allocate(16)
    @Volatile private var controlPending = false
    private var readHiccups = 0

    // What the PDA told us in INITIALIZE_CMPLT
    private var devMaxPackets = 1
    private var devMaxTransfer = 1600
    private var devAlign = 8

    /** MAC address the PDA assigned to our side, or null if it reported zeros. */
    var assignedMac: ByteArray? = null
        private set

    // ---- Setup / teardown ------------------------------------------------

    fun open() {
        val intfs = (0 until device.interfaceCount).map { device.getInterface(it) }
        commIntf = intfs.firstOrNull { isRndisControl(it) }
            ?: throw IOException("This device isn't in RNDIS mode. Tick 'advanced network functionality' in ActiveSync on the PDA.")
        dataIntf = intfs.firstOrNull { it.interfaceClass == 0x0A }
            ?: throw IOException("No RNDIS data interface found.")
        notifyEp = (0 until commIntf.endpointCount).map { commIntf.getEndpoint(it) }.firstOrNull {
            it.type == UsbConstants.USB_ENDPOINT_XFER_INT && it.direction == UsbConstants.USB_DIR_IN
        }
        val eps = (0 until dataIntf.endpointCount).map { dataIntf.getEndpoint(it) }
        bulkIn = eps.firstOrNull { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == UsbConstants.USB_DIR_IN }
            ?: throw IOException("No bulk IN endpoint.")
        bulkOut = eps.firstOrNull { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == UsbConstants.USB_DIR_OUT }
            ?: throw IOException("No bulk OUT endpoint.")

        val c = usb.openDevice(device) ?: throw IOException("Android refused to open the USB device.")
        if (!c.claimInterface(commIntf, true) || !c.claimInterface(dataIntf, true)) {
            c.close()
            throw IOException("Couldn't claim the PDA's USB interfaces.")
        }
        conn = c
        log("USB opened: ${device.productName ?: device.deviceName}")
    }

    fun initialize() {
        drainControl()
        for (attempt in 1..4) {
            if (attempt > 1) {
                log("RNDIS handshake attempt $attempt (sending HALT first)")
                halt()
                Thread.sleep(1500)
                drainControl()
            }
            if (initializeOnce()) {
                initialised = true
                val mac = query(OID_802_3_PERMANENT_ADDRESS, 6)
                assignedMac = if (mac != null && mac.size >= 6 && mac.copyOf(6).any { it != 0.toByte() }) mac.copyOf(6) else null
                if (!set(OID_GEN_CURRENT_PACKET_FILTER, Bytes.le32(0x0F))) {
                    throw IOException("The PDA rejected the packet filter.")
                }
                startAsync()
                log("RNDIS link up (device takes up to $devMaxPackets packets / $devMaxTransfer bytes per transfer" +
                    (if (asyncMode) ", queued reads)" else ")"))
                return
            }
        }
        throw IOException("The PDA didn't answer the USB network handshake. Soft-reset the PDA and try again.")
    }

    private fun startAsync() {
        val c = conn ?: return
        if (Build.VERSION.SDK_INT < 26) return
        try {
            val r = UsbRequest()
            if (!r.initialize(c, bulkIn)) return
            rxByteBuf.clear()
            if (!r.queue(rxByteBuf)) { r.close(); return }
            rxReq = r
            notifyEp?.let { ep ->
                val n = UsbRequest()
                if (n.initialize(c, ep)) {
                    notifyByteBuf.clear()
                    if (n.queue(notifyByteBuf)) notifyReq = n else n.close()
                }
            }
            asyncMode = true
        } catch (e: Exception) {
            log("Queued USB reads unavailable (${e.message}); using plain reads")
        }
    }

    fun close() {
        val c = conn ?: return
        asyncMode = false
        try { rxReq?.cancel(); rxReq?.close() } catch (_: Exception) {}
        try { notifyReq?.cancel(); notifyReq?.close() } catch (_: Exception) {}
        rxReq = null
        notifyReq = null
        try {
            if (initialised) halt()
            c.releaseInterface(dataIntf)
            c.releaseInterface(commIntf)
        } catch (_: Exception) {
        }
        c.close()
        conn = null
        initialised = false
    }

    // ---- Data path --------------------------------------------------------

    /** Send one or more Ethernet frames, packing several into each USB transfer when the PDA allows it. */
    override fun send(frames: List<ByteArray>) {
        val c = conn ?: throw IOException("USB link closed")
        synchronized(outLock) {
            val batch = ByteArrayOutputStream()
            var count = 0
            fun flush() {
                if (count == 0) return
                val bytes = batch.toByteArray()
                if (c.bulkTransfer(bulkOut, bytes, bytes.size, 2000) < 0) throw IOException("USB write failed")
                if (bytes.size % bulkOut.maxPacketSize == 0) c.bulkTransfer(bulkOut, ByteArray(0), 0, 1000)
                batch.reset()
                count = 0
            }
            for (f in frames) {
                val raw = 44 + f.size
                val padded = if (devMaxPackets > 1) (raw + devAlign - 1) / devAlign * devAlign else raw
                if (count > 0 && (count >= devMaxPackets || batch.size() + padded > devMaxTransfer)) flush()
                val msg = ByteArray(padded)
                Bytes.putLe32(msg, 0, PACKET_MSG)
                Bytes.putLe32(msg, 4, padded)
                Bytes.putLe32(msg, 8, 36)       // data offset (from byte 8)
                Bytes.putLe32(msg, 12, f.size)  // data length
                System.arraycopy(f, 0, msg, 44, f.size)
                batch.write(msg)
                count++
            }
            flush()
        }
    }

    fun send(frame: ByteArray) = send(listOf(frame))

    /** Wait up to timeoutMs for a USB transfer from the PDA and return the Ethernet frames in it. */
    override fun receive(timeoutMs: Int): List<ByteArray> {
        val c = conn ?: throw IOException("USB link closed")
        if (asyncMode && Build.VERSION.SDK_INT >= 26) {
            val done = try {
                c.requestWait(timeoutMs.toLong())
            } catch (e: TimeoutException) {
                return emptyList()
            }
            if (done == null) {
                // requestWait can fail transiently; re-arm the reads a few times before giving up.
                if (++readHiccups > 5 || !usb.deviceList.values.any { it.deviceName == device.deviceName }) {
                    throw IOException("The USB link to the PDA was lost")
                }
                log("USB read hiccup #$readHiccups; re-arming")
                try { rxReq?.cancel(); rxReq?.close() } catch (_: Exception) {}
                try { notifyReq?.cancel(); notifyReq?.close() } catch (_: Exception) {}
                rxReq = null; notifyReq = null; asyncMode = false
                Thread.sleep(50)
                startAsync()
                return emptyList()
            }
            if (done === notifyReq) {
                controlPending = true
                notifyByteBuf.clear()
                done.queue(notifyByteBuf)
                return emptyList()
            }
            if (done !== rxReq) return emptyList()
            val n = rxByteBuf.position()
            System.arraycopy(rxByteBuf.array(), 0, rxBuf, 0, n)
            rxByteBuf.clear()
            if (!done.queue(rxByteBuf)) throw IOException("Couldn't queue the next USB read")
            return parseTransfer(n)
        }
        val n = c.bulkTransfer(bulkIn, rxBuf, rxBuf.size, maxOf(timeoutMs, 100))
        if (n <= 0) return emptyList()
        return parseTransfer(n)
    }

    private fun parseTransfer(n: Int): List<ByteArray> {
        val out = ArrayList<ByteArray>(2)
        var off = 0
        while (off + 8 <= n) {
            val type = Bytes.le32(rxBuf, off)
            val len = Bytes.le32(rxBuf, off + 4)
            if (len < 8 || off + len > n) break
            if (type == PACKET_MSG && len >= 44) {
                val dOff = off + 8 + Bytes.le32(rxBuf, off + 8)
                val dLen = Bytes.le32(rxBuf, off + 12)
                if (dLen > 0 && dOff + dLen <= off + len) out += rxBuf.copyOfRange(dOff, dOff + dLen)
            }
            off += len
        }
        return out
    }

    /** Check the interrupt endpoint for control traffic (status changes, keepalives). */
    override fun pollControl() {
        val c = conn ?: return
        val ep = notifyEp ?: return
        synchronized(ctrlLock) {
            if (asyncMode) {
                if (!controlPending) return
                controlPending = false
            } else if (c.bulkTransfer(ep, ByteArray(8), 8, 5) <= 0) return
            val b = ByteArray(4096)
            val r = c.controlTransfer(0xA1, 0x01, 0, commIntf.id, b, b.size, 1000)
            if (r >= 8) handleControlMessage(b.copyOf(r))
        }
    }

    // ---- RNDIS control ----------------------------------------------------

    private fun sendCommand(msg: ByteArray): Boolean {
        val c = conn ?: return false
        return c.controlTransfer(0x21, 0x00, 0, commIntf.id, msg, msg.size, 2000) >= 0
    }

    private fun fetchResponse(waitMs: Int): ByteArray? {
        val c = conn ?: return null
        notifyEp?.let { c.bulkTransfer(it, ByteArray(8), 8, waitMs) }
        val buf = ByteArray(4096)
        val r = c.controlTransfer(0xA1, 0x01, 0, commIntf.id, buf, buf.size, 2000)
        return if (r >= 8) buf.copyOf(r) else null
    }

    private fun drainControl() {
        repeat(8) { fetchResponse(50) ?: return }
    }

    private fun awaitReply(type: Int, id: Int): ByteArray? {
        repeat(10) {
            val msg = fetchResponse(500) ?: return@repeat
            if (Bytes.le32(msg, 0) == type && Bytes.le32(msg, 8) == id) return msg
            handleControlMessage(msg)
        }
        return null
    }

    private fun handleControlMessage(msg: ByteArray) {
        when (Bytes.le32(msg, 0)) {
            INDICATE_STATUS -> when (Bytes.le32(msg, 8)) {
                0x4001000B -> log("PDA reports: USB network connected")
                0x4001000C -> log("PDA reports: USB network disconnected")
                else -> {}
            }
            KEEPALIVE_MSG -> sendCommand(rndisMsg(KEEPALIVE_CMPLT, intArrayOf(Bytes.le32(msg, 8), 0)))
            else -> {}
        }
    }

    private fun halt() {
        sendCommand(rndisMsg(HALT_MSG, intArrayOf(requestId++)))
    }

    private fun initializeOnce(): Boolean {
        val id = requestId++
        if (!sendCommand(rndisMsg(INITIALIZE_MSG, intArrayOf(id, 1, 0, HOST_MAX_TRANSFER)))) return false
        val r = awaitReply(INITIALIZE_CMPLT, id) ?: return false
        if (Bytes.le32(r, 12) != 0) return false
        devMaxPackets = Bytes.le32(r, 32).coerceIn(1, 64)
        devMaxTransfer = Bytes.le32(r, 36).coerceIn(1600, 65536)
        devAlign = (1 shl Bytes.le32(r, 40).coerceIn(0, 6))
        return true
    }

    private fun query(oid: Int, inLen: Int): ByteArray? {
        val id = requestId++
        if (!sendCommand(rndisMsg(QUERY_MSG, intArrayOf(id, oid, inLen, 20, 0), ByteArray(inLen)))) return null
        val r = awaitReply(QUERY_CMPLT, id) ?: return null
        if (Bytes.le32(r, 12) != 0) return null
        val len = Bytes.le32(r, 16)
        val off = 8 + Bytes.le32(r, 20)
        if (len < 0 || off + len > r.size) return null
        return r.copyOfRange(off, off + len)
    }

    private fun set(oid: Int, value: ByteArray): Boolean {
        val id = requestId++
        if (!sendCommand(rndisMsg(SET_MSG, intArrayOf(id, oid, value.size, 20, 0), value))) return false
        val r = awaitReply(SET_CMPLT, id) ?: return false
        return Bytes.le32(r, 12) == 0
    }

    private fun rndisMsg(type: Int, fields: IntArray, payload: ByteArray = ByteArray(0)): ByteArray {
        val len = 8 + fields.size * 4 + payload.size
        val b = ByteArray(len)
        Bytes.putLe32(b, 0, type)
        Bytes.putLe32(b, 4, len)
        fields.forEachIndexed { i, v -> Bytes.putLe32(b, 8 + i * 4, v) }
        System.arraycopy(payload, 0, b, 8 + fields.size * 4, payload.size)
        return b
    }
}
