package com.jw.tether

import android.hardware.usb.UsbConfiguration
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** A PTP response: result code, response parameters and the data phase (if any). */
class PtpResponse(val code: Int, val params: IntArray, val data: ByteArray?) {
    val ok: Boolean get() = code == Ptp.RC_OK
}

class PtpException(val code: Int, op: Int) :
    IOException("Camera refused 0x%04X (response 0x%04X)".format(op, code))

/**
 * Minimal PTP-over-USB transport (ISO 15740 bulk-only container protocol).
 * One transaction at a time; every call is synchronized.
 */
class PtpUsb private constructor(
    private val conn: UsbDeviceConnection,
    private val intf: UsbInterface,
    private val epIn: UsbEndpoint,
    private val epOut: UsbEndpoint,
) {
    private var transactionId = 0
    private val chunk = if (Build.VERSION.SDK_INT >= 28) 512 * 1024 else 16 * 1024
    private val readBuf = ByteArray(chunk)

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
                    sb.append(eps.joinToString(",", "[", "]") { "%02X".format(it.address) })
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
            conn.setInterface(p.itf)
            val ptp = PtpUsb(conn, p.itf, p.inEp, p.outEp)
            ptp.reset()
            return ptp
        }
    }

    /** PTP class "Device Reset" plus clearing any stalled endpoints, so a stuck camera starts clean. */
    private fun reset() {
        val ifNum = intf.id
        conn.controlTransfer(0x21, 0x66, 0, ifNum, null, 0, 1000)    // PTP Device Reset Request
        clearHalt(epOut)
        clearHalt(epIn)
        // Drain anything left over from an earlier session
        while (conn.bulkTransfer(epIn, readBuf, readBuf.size, 100) > 0) { /* discard */ }
    }

    private fun clearHalt(ep: UsbEndpoint) {
        // CLEAR_FEATURE(ENDPOINT_HALT) to the endpoint
        conn.controlTransfer(0x02, 0x01, 0, ep.address, null, 0, 1000)
    }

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
        val tid = if (op == Ptp.OC_OPEN_SESSION) { transactionId = 0; 0 } else ++transactionId

        val cmdLen = HEADER + 4 * params.size
        val cmd = header(cmdLen, TYPE_COMMAND, op, tid)
        for (p in params) cmd.putInt(p)
        write(cmd.array(), timeoutMs)

        if (dataOut != null) {
            val dlen = HEADER + dataOut.size
            val d = header(dlen, TYPE_DATA, op, tid)
            d.put(dataOut)
            write(d.array(), timeoutMs)
        }

        var data: ByteArray? = null
        var c = readContainer(timeoutMs)
        if (c.type == TYPE_DATA) {
            data = c.payload
            c = readContainer(timeoutMs)
        }
        if (c.type != TYPE_RESPONSE) throw IOException("Unexpected USB container type ${c.type}")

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

    private fun write(bytes: ByteArray, timeoutMs: Int) {
        var off = 0
        while (off < bytes.size) {
            val n = minOf(16 * 1024, bytes.size - off)
            val w = conn.bulkTransfer(epOut, bytes, off, n, timeoutMs)
            if (w < 0) throw IOException("USB write failed")
            off += w
        }
    }

    private class Container(val type: Int, val code: Int, val payload: ByteArray)

    private fun readContainer(timeoutMs: Int): Container {
        var n = conn.bulkTransfer(epIn, readBuf, readBuf.size, timeoutMs)
        if (n == 0) n = conn.bulkTransfer(epIn, readBuf, readBuf.size, timeoutMs) // zero-length packet
        if (n < HEADER) throw IOException("USB read failed ($n)")

        val hb = ByteBuffer.wrap(readBuf, 0, n).order(ByteOrder.LITTLE_ENDIAN)
        val len = hb.getInt(0)
        val type = hb.getShort(4).toInt() and 0xFFFF
        val code = hb.getShort(6).toInt() and 0xFFFF
        if (len < HEADER || len > MAX_CONTAINER) throw IOException("Bad container length $len")

        val out = ByteArrayOutputStream(len)
        out.write(readBuf, 0, minOf(n, len))
        while (out.size() < len) {
            val m = conn.bulkTransfer(epIn, readBuf, readBuf.size, timeoutMs)
            if (m < 0) throw IOException("USB read failed during data phase")
            out.write(readBuf, 0, minOf(m, len - out.size()))
        }
        val all = out.toByteArray()
        return Container(type, code, all.copyOfRange(HEADER, len))
    }
}
