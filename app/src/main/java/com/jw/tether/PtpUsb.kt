package com.jw.tether

import android.hardware.usb.UsbConfiguration
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.hardware.usb.UsbRequest
import android.os.Build
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** A PTP response: result code, response parameters and the data phase (if any). */
class PtpResponse(val code: Int, val params: IntArray, val data: ByteArray?) {
    val ok: Boolean get() = code == Ptp.RC_OK
}

/** The camera answered, but not with OK. */
class PtpException(val code: Int, op: Int) :
    IOException("Camera refused 0x%04X (response 0x%04X)".format(op, code))

/** A USB transfer failed: the camera did not answer at all. */
class UsbIoException(msg: String) : IOException(msg)

/**
 * Minimal PTP-over-USB transport (ISO 15740 bulk-only container protocol).
 * One transaction at a time; every call is synchronized.
 *
 * Opening only claims the interface, like the desktop tether app that works on the Q3:
 * no device reset, no SET_INTERFACE, no clear-halt. Those are only used by [recover]
 * after a transfer has failed.
 */
class PtpUsb private constructor(
    private val manager: UsbManager,
    private val device: UsbDevice,
    private var conn: UsbDeviceConnection,
    private val intf: UsbInterface,
    private val epIn: UsbEndpoint,
    private val epOut: UsbEndpoint,
    private val epEvent: UsbEndpoint?,
) {
    /** Diagnostic log sink (shown in the app after a failed connect). */
    var log: (String) -> Unit = {}

    /** Send commands with an async UsbRequest instead of bulkTransfer (a different kernel path). */
    var useAsyncWrite = false

    private var transactionId = 0
    private var sessionOpen = false
    // 16 KB reads: some phone USB controllers (e.g. MediaTek, moto g86) drop the device on larger bulk-in reads
    private val chunk = 16 * 1024
    private val readBuf = ByteArray(chunk)
    private val writeBuf = ByteArray(16 * 1024)

    /** Bytes read past the end of the last container (the next container's start). */
    private var pending: ByteArray? = null

    companion object {
        private const val TYPE_COMMAND = 1
        private const val TYPE_DATA = 2
        private const val TYPE_RESPONSE = 3
        private const val HEADER = 12
        private const val MAX_CONTAINER = 64 * 1024 * 1024

        /** Short description of the camera's USB layout, shown when connecting fails. */
        fun describe(device: UsbDevice): String {
            val sb = StringBuilder("USB %04X:%04X".format(device.vendorId, device.productId))
            for (c in 0 until device.configurationCount) {
                val cfg = device.getConfiguration(c)
                sb.append(" | cfg${cfg.id}:")
                for (i in 0 until cfg.interfaceCount) {
                    val itf = cfg.getInterface(i)
                    sb.append(" if${itf.id}/${itf.alternateSetting} cls${itf.interfaceClass}")
                    val eps = (0 until itf.endpointCount).map { itf.getEndpoint(it) }
                    sb.append(eps.joinToString(",", "[", "]") { "%02X/%d".format(it.address, it.maxPacketSize) })
                }
            }
            return sb.toString()
        }

        private class Pick(val cfg: UsbConfiguration?, val itf: UsbInterface, val inEp: UsbEndpoint, val outEp: UsbEndpoint)

        private fun bulkPair(itf: UsbInterface): Pair<UsbEndpoint, UsbEndpoint>? {
            var inEp: UsbEndpoint? = null
            var outEp: UsbEndpoint? = null
            for (e in 0 until itf.endpointCount) {
                val ep = itf.getEndpoint(e)
                if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
                if (ep.direction == UsbConstants.USB_DIR_IN) { if (inEp == null) inEp = ep }
                else { if (outEp == null) outEp = ep }
            }
            return if (inEp != null && outEp != null) inEp to outEp else null
        }

        /** Find the still-image (PTP) interface, looking through every USB configuration. */
        private fun pick(device: UsbDevice): Pick? {
            for (c in 0 until device.configurationCount) {
                val cfg = device.getConfiguration(c)
                for (i in 0 until cfg.interfaceCount) {
                    val itf = cfg.getInterface(i)
                    if (itf.interfaceClass != UsbConstants.USB_CLASS_STILL_IMAGE) continue
                    val p = bulkPair(itf) ?: continue
                    return Pick(cfg, itf, p.first, p.second)
                }
            }
            // Fallback: any vendor-specific interface with a bulk pair (some cameras hide PTP there)
            for (i in 0 until device.interfaceCount) {
                val itf = device.getInterface(i)
                if (itf.interfaceClass != UsbConstants.USB_CLASS_VENDOR_SPEC) continue
                val p = bulkPair(itf) ?: continue
                return Pick(null, itf, p.first, p.second)
            }
            return null
        }

        fun open(manager: UsbManager, device: UsbDevice): PtpUsb {
            val p = pick(device)
                ?: throw IOException("Camera offers no PTP interface. Check the camera's USB mode. (${describe(device)})")

            val conn = manager.openDevice(device) ?: throw IOException("Could not open USB device")
            if (p.cfg != null && device.configurationCount > 1) conn.setConfiguration(p.cfg)
            if (!conn.claimInterface(p.itf, true)) {
                conn.close()
                throw IOException("Could not claim the camera's USB interface")
            }
            val ev = (0 until p.itf.endpointCount).map { p.itf.getEndpoint(it) }
                .firstOrNull { it.type == UsbConstants.USB_ENDPOINT_XFER_INT && it.direction == UsbConstants.USB_DIR_IN }
            return PtpUsb(manager, device, conn, p.itf, p.inEp, p.outEp, ev)
        }
    }

    /**
     * Try to get a stuck camera talking again after a failed transfer: PTP class
     * "Device Reset", clear endpoints the camera reports as stalled, drop stale data.
     * Returns a short note of what was found, for the status line.
     */
    @Synchronized
    fun recover(): String {
        val notes = ArrayList<String>()
        val st = deviceStatus()
        if (st != null) notes.add("status 0x%04X".format(st))
        val rc = conn.controlTransfer(0x21, 0x66, 0, intf.id, null, 0, 1000)    // PTP Device Reset Request
        notes.add(if (rc < 0) "reset refused" else "reset ok")
        for (ep in listOf(epOut, epIn)) {
            if (isHalted(ep)) {
                conn.controlTransfer(0x02, 0x01, 0, ep.address, null, 0, 1000) // CLEAR_FEATURE(ENDPOINT_HALT)
                notes.add("cleared stall on %02X".format(ep.address))
            }
        }
        pending = null
        while (conn.bulkTransfer(epIn, readBuf, readBuf.size, 100) > 0) { /* discard */ }
        transactionId = 0
        sessionOpen = false
        return notes.joinToString(", ")
    }

    /** PTP class "Get Device Status" (0x67): the response code, or null if not supported. */
    private fun deviceStatus(): Int? {
        val b = ByteArray(32)
        val n = conn.controlTransfer(0xA1, 0x67, 0, intf.id, b, b.size, 1000)
        if (n < 4) return null
        return ByteBuffer.wrap(b, 0, n).order(ByteOrder.LITTLE_ENDIAN).getShort(2).toInt() and 0xFFFF
    }

    /** Standard GET_STATUS on an endpoint: bit 0 means halted (stalled). */
    private fun isHalted(ep: UsbEndpoint): Boolean {
        val b = ByteArray(2)
        val n = conn.controlTransfer(0x82, 0x00, 0, ep.address, b, 2, 1000)
        return n == 2 && (b[0].toInt() and 1) == 1
    }

    // ---------- diagnostics: each is one way to get a camera that ignores commands listening ----------

    /** Endpoint stall bits and the PTP class device status, for the log. */
    @Synchronized
    fun state(): String {
        val st = deviceStatus()
        return "out %02X halted=%s, in %02X halted=%s, device status=%s".format(
            epOut.address, isHalted(epOut), epIn.address, isHalted(epIn),
            if (st == null) "n/a" else "0x%04X".format(st))
    }

    /** Read whatever the camera has waiting on the bulk-in and event endpoints. */
    @Synchronized
    fun drainPending() {
        val n = conn.bulkTransfer(epIn, readBuf, readBuf.size, 500)
        log("  bulk-in read: " + if (n > 0) "$n bytes ${hex(readBuf, n)}" else "nothing ($n)")
        val ev = epEvent ?: return
        val b = ByteArray(64)
        val m = conn.bulkTransfer(ev, b, b.size, 500)
        log("  event read: " + if (m > 0) "$m bytes ${hex(b, m)}" else "nothing ($m)")
    }

    @Synchronized
    fun deviceReset() {
        val rc = conn.controlTransfer(0x21, 0x66, 0, intf.id, null, 0, 1000)
        log("  device reset: rc=$rc")
        Thread.sleep(300)
    }

    @Synchronized
    fun setInterface() {
        log("  set interface: ${conn.setInterface(intf)}")
    }

    @Synchronized
    fun clearBoth() {
        for (ep in listOf(epOut, epIn)) {
            val rc = conn.controlTransfer(0x02, 0x01, 0, ep.address, null, 0, 1000)
            log("  clear halt %02X: rc=$rc".format(ep.address))
        }
    }

    /** Close the USB connection and open it again from scratch. */
    @Synchronized
    fun reopen() {
        try { conn.releaseInterface(intf) } catch (_: Exception) {}
        try { conn.close() } catch (_: Exception) {}
        Thread.sleep(500)
        val c = manager.openDevice(device) ?: throw IOException("reopen: openDevice failed")
        val claimed = c.claimInterface(intf, true)
        conn = c
        pending = null
        log("  reopened, claim=$claimed")
    }

    private fun hex(b: ByteArray, n: Int) = (0 until minOf(n, 24)).joinToString(" ") { "%02X".format(b[it]) }

    fun close() {
        try { conn.releaseInterface(intf) } catch (_: Exception) {}
        try { conn.close() } catch (_: Exception) {}
    }

    /** Run one PTP transaction. [dataOut] is sent as the data phase if given. */
    @Synchronized
    fun transact(
        op: Int,
        params: IntArray = IntArray(0),
        dataOut: ByteArray? = null,
        timeoutMs: Int = 5000,
    ): PtpResponse {
        // OpenSession and anything outside a session use transaction id 0.
        val tid = when {
            op == Ptp.OC_OPEN_SESSION -> { transactionId = 0; 0 }
            !sessionOpen -> 0
            else -> ++transactionId
        }

        val cmdLen = HEADER + 4 * params.size
        val cmd = header(cmdLen, TYPE_COMMAND, op, tid)
        for (p in params) cmd.putInt(p)
        write(cmd.array(), timeoutMs, op)

        if (dataOut != null) {
            val dlen = HEADER + dataOut.size
            val d = header(dlen, TYPE_DATA, op, tid)
            d.put(dataOut)
            write(d.array(), timeoutMs, op)
        }

        var data: ByteArray? = null
        var c = readContainer(timeoutMs, op)
        if (c.type == TYPE_DATA) {
            data = c.payload
            c = readContainer(timeoutMs, op)
        }
        if (c.type != TYPE_RESPONSE) throw UsbIoException("Unexpected USB container type ${c.type} for 0x%04X".format(op))

        when {
            op == Ptp.OC_OPEN_SESSION && (c.code == Ptp.RC_OK || c.code == Ptp.RC_SESSION_ALREADY_OPEN) -> sessionOpen = true
            op == Ptp.OC_CLOSE_SESSION -> sessionOpen = false
        }

        val bb = ByteBuffer.wrap(c.payload).order(ByteOrder.LITTLE_ENDIAN)
        val rp = IntArray(c.payload.size / 4) { bb.int }
        return PtpResponse(c.code, rp, data)
    }

    /** Like [transact] but throws unless the camera answers OK. */
    fun call(op: Int, params: IntArray = IntArray(0), dataOut: ByteArray? = null, timeoutMs: Int = 5000): PtpResponse {
        val r = transact(op, params, dataOut, timeoutMs)
        if (!r.ok) throw PtpException(r.code, op)
        return r
    }

    private fun header(len: Int, type: Int, code: Int, tid: Int): ByteBuffer =
        ByteBuffer.allocate(len).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(len).putShort(type.toShort()).putShort(code.toShort()).putInt(tid)

    /** Why a transfer that returned -1 failed: a timeout (camera not listening) or an error. */
    private fun failure(what: String, op: Int, ep: UsbEndpoint, startMs: Long, timeoutMs: Int): UsbIoException {
        val ms = SystemClock.elapsedRealtime() - startMs
        val why = when {
            ms >= timeoutMs - 50 -> "no answer within ${ms} ms"
            isHalted(ep) -> "endpoint %02X stalled after ${ms} ms".format(ep.address)
            else -> "error after ${ms} ms"
        }
        return UsbIoException("USB $what failed for 0x%04X: $why".format(op))
    }

    private fun write(bytes: ByteArray, timeoutMs: Int, op: Int) {
        var off = 0
        while (off < bytes.size) {
            val n = minOf(writeBuf.size, bytes.size - off)
            val t0 = SystemClock.elapsedRealtime()
            // The offset overload of bulkTransfer needs Android 9; copy instead so 8.x works too.
            val w = when {
                useAsyncWrite -> asyncWrite(bytes, off, n, timeoutMs)
                off == 0 -> conn.bulkTransfer(epOut, bytes, n, timeoutMs)
                else -> {
                    System.arraycopy(bytes, off, writeBuf, 0, n)
                    conn.bulkTransfer(epOut, writeBuf, n, timeoutMs)
                }
            }
            if (w < 0) throw failure("write", op, epOut, t0, timeoutMs)
            off += w
        }
    }

    private fun asyncWrite(bytes: ByteArray, off: Int, n: Int, timeoutMs: Int): Int {
        val req = UsbRequest()
        if (!req.initialize(conn, epOut)) return -1
        try {
            val buf = ByteBuffer.allocateDirect(n)
            buf.put(bytes, off, n)
            buf.flip()
            if (!req.queue(buf)) return -1
            val done = try { conn.requestWait(timeoutMs.toLong()) } catch (_: java.util.concurrent.TimeoutException) { null }
            if (done == null) { req.cancel(); return -1 }
            return n
        } finally {
            req.close()
        }
    }

    /** One bulk-in transfer with data, skipping zero-length packets. */
    private fun readSome(timeoutMs: Int, op: Int): ByteArray {
        repeat(4) {
            val t0 = SystemClock.elapsedRealtime()
            val n = conn.bulkTransfer(epIn, readBuf, readBuf.size, timeoutMs)
            if (n < 0) throw failure("read", op, epIn, t0, timeoutMs)
            if (n > 0) return readBuf.copyOf(n)
        }
        throw UsbIoException("Camera sent no data for 0x%04X".format(op))
    }

    private class Container(val type: Int, val code: Int, val payload: ByteArray)

    private fun readContainer(timeoutMs: Int, op: Int): Container {
        val first = pending ?: readSome(timeoutMs, op)
        pending = null
        if (first.size < HEADER) throw UsbIoException("Short USB packet (${first.size} bytes) for 0x%04X".format(op))

        val hb = ByteBuffer.wrap(first).order(ByteOrder.LITTLE_ENDIAN)
        val len = hb.getInt(0)
        val type = hb.getShort(4).toInt() and 0xFFFF
        val code = hb.getShort(6).toInt() and 0xFFFF
        if (len < HEADER || len > MAX_CONTAINER) throw UsbIoException("Bad container length $len for 0x%04X".format(op))

        val out = ByteArrayOutputStream(len)
        out.write(first, 0, minOf(first.size, len))
        // The response container can arrive in the same transfer as the end of the data.
        if (first.size > len) pending = first.copyOfRange(len, first.size)
        while (out.size() < len) {
            val m = readSome(timeoutMs, op)
            val take = minOf(m.size, len - out.size())
            out.write(m, 0, take)
            if (m.size > take) pending = m.copyOfRange(take, m.size)
        }
        val all = out.toByteArray()
        return Container(type, code, all.copyOfRange(HEADER, len))
    }
}
