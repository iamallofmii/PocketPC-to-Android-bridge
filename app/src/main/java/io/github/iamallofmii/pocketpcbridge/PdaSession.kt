package io.github.iamallofmii.pocketpcbridge

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import java.io.IOException

/**
 * One connection to the PDA, from USB up to a ready-to-use RAPI session.
 * connect() blocks, so call it off the main thread.
 */
class PdaSession(
    private val usb: UsbManager,
    val device: UsbDevice,
    private val log: (String) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onLost: (String) -> Unit,
) {
    private var link: UsbRndisLink? = null
    private var stack: NetStack? = null
    private var ctrl: NetStack.TcpConn? = null
    var rapi: Rapi? = null
        private set
    var info: DeviceInfo? = null
        private set
    @Volatile private var closing = false

    fun connect(): DeviceInfo {
        onStatus("Opening USB…")
        val l = UsbRndisLink(usb, device, log)
        link = l
        l.open()
        onStatus("Starting the USB network…")
        l.initialize()

        val s = NetStack(l, l.assignedMac, log)
        stack = s
        s.start()
        onStatus("Waiting for the PDA to give us an address…")
        if (!s.awaitLease(25_000)) {
            throw IOException(s.failure ?: "The PDA didn't hand out a network address. Soft-reset it, plug it back in, and try again.")
        }

        onStatus("Waking up ActiveSync…")
        val c = s.accept(30_000)
            ?: throw IOException("ActiveSync on the PDA didn't answer. Soft-reset it, plug it back in, and try again.")
        s.wakeUpEnabled = false
        ctrl = c

        onStatus("Saying hello…")
        val i = ActiveSync.handshake(c, log)
        info = i
        log("Connected to \"${i.name}\" (${i.model}, Windows CE ${i.osMajor}.${i.osMinor}, ${i.platform})")
        if (i.passwordKey != 0) {
            throw IOException("This PDA has a password set. Password unlock isn't supported yet; remove the password on the PDA and reconnect.")
        }

        onStatus("Opening a file session…")
        ActiveSync.requestRapi(c, 1)
        val rc = s.accept(15_000) ?: throw IOException("The PDA didn't open a file session.")
        val id = Bytes.le32(rc.readFully(4, 10_000), 0)
        if (id != 1) log("File session arrived with id $id (expected 1)")
        rapi = Rapi(rc)

        startWatcher(c, s)
        return i
    }

    /** Watches the control channel so we notice when the PDA goes away. */
    private fun startWatcher(c: NetStack.TcpConn, s: NetStack) {
        Thread({
            while (!closing) {
                try {
                    val req = Bytes.le32(c.readFully(4, 30_000), 0)
                    log("ActiveSync control message from the PDA: $req")
                } catch (e: NetStack.ReadTimeout) {
                    if (!s.running) break
                } catch (e: IOException) {
                    break
                }
            }
            if (!closing) onLost(s.failure ?: "The PDA disconnected.")
        }, "pda-watch").apply { isDaemon = true; start() }
    }

    fun close() {
        closing = true
        try { ctrl?.close() } catch (_: Exception) {}
        try { stack?.stop() } catch (_: Exception) {}
        try { link?.close() } catch (_: Exception) {}
        rapi = null
    }
}
