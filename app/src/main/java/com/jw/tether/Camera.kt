package com.jw.tether

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToLong

/** PTP operation, response and property codes used by this app. */
object Ptp {
    // Standard operations
    const val OC_GET_DEVICE_INFO = 0x1001
    const val OC_OPEN_SESSION = 0x1002
    const val OC_CLOSE_SESSION = 0x1003
    const val OC_INITIATE_CAPTURE = 0x100E
    const val OC_GET_DEVICE_PROP_DESC = 0x1014
    const val OC_GET_DEVICE_PROP_VALUE = 0x1015
    const val OC_SET_DEVICE_PROP_VALUE = 0x1016
    const val OC_GET_STREAM_INFO = 0x1024
    const val OC_GET_STREAM = 0x1025

    // Leica vendor operations
    const val OC_LEICA_LE_OPEN_SESSION = 0x9005
    const val OC_LEICA_LE_CLOSE_SESSION = 0x9006
    const val OC_LEICA_LE_GET_STREAM_DATA = 0x9025

    // Responses
    const val RC_OK = 0x2001
    const val RC_DEVICE_BUSY = 0x2019
    const val RC_SESSION_ALREADY_OPEN = 0x201E

    // Standard properties
    const val DPC_FNUMBER = 0x5007
    const val DPC_EXPOSURE_TIME = 0x500D
    const val DPC_EXPOSURE_INDEX = 0x500F
    const val DPC_EXPOSURE_BIAS = 0x5010
    const val DPC_ENABLED_STREAMS = 0x5021

    // Leica properties (observed on the Q3 over USB)
    const val DPC_LEICA_ISO = 0xD0EC
    const val DPC_LEICA_SHUTTER = 0xD03C         // APEX Tv ×256: t = 2^(-v/256) s
    const val DPC_LEICA_APERTURE = 0xD03B        // APEX Av ×256: f = 2^(v/512)
    const val DPC_LEICA_SHUTTER_METER = 0xD60E   // read-only metered shutter (when dial on A)
    const val DPC_LEICA_APERTURE_METER = 0xD60C  // read-only metered aperture (when ring on A)

    /** When the ring/dial is on A, the camera reports this sentinel instead of a real APEX value. */
    fun isApexAuto(v: Long) = v <= -32768L || v >= 0x40000000L

    // Data types
    const val T_INT8 = 1; const val T_UINT8 = 2; const val T_INT16 = 3; const val T_UINT16 = 4
    const val T_INT32 = 5; const val T_UINT32 = 6; const val T_INT64 = 7; const val T_UINT64 = 8
    const val T_STRING = 0xFFFF
}

/** Little-endian reader for PTP datasets. */
private class Le(val b: ByteArray) {
    private val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
    fun u8() = bb.get().toInt() and 0xFF
    fun u16() = bb.short.toInt() and 0xFFFF
    fun u32() = bb.int.toLong() and 0xFFFFFFFFL
    fun u16Array(): List<Int> = List(u32().toInt()) { u16() }
    fun string(): String {
        val n = u8()
        if (n == 0) return ""
        val sb = StringBuilder()
        repeat(n) { val c = u16(); if (c != 0) sb.append(c.toChar()) }
        return sb.toString()
    }
    fun value(type: Int): Long = when (type) {
        Ptp.T_INT8 -> bb.get().toLong()
        Ptp.T_UINT8 -> (bb.get().toLong() and 0xFF)
        Ptp.T_INT16 -> bb.short.toLong()
        Ptp.T_UINT16 -> (bb.short.toLong() and 0xFFFF)
        Ptp.T_INT32 -> bb.int.toLong()
        Ptp.T_UINT32 -> (bb.int.toLong() and 0xFFFFFFFFL)
        Ptp.T_INT64, Ptp.T_UINT64 -> bb.long
        Ptp.T_STRING -> { string(); 0L }
        else -> throw IllegalArgumentException("Unsupported data type $type")
    }
}

private fun encode(type: Int, v: Long): ByteArray {
    val size = when (type) {
        Ptp.T_INT8, Ptp.T_UINT8 -> 1
        Ptp.T_INT16, Ptp.T_UINT16 -> 2
        Ptp.T_INT32, Ptp.T_UINT32 -> 4
        Ptp.T_INT64, Ptp.T_UINT64 -> 8
        else -> throw IllegalArgumentException("Unsupported data type $type")
    }
    val bb = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
    when (size) {
        1 -> bb.put(v.toByte())
        2 -> bb.putShort(v.toShort())
        4 -> bb.putInt(v.toInt())
        else -> bb.putLong(v)
    }
    return bb.array()
}

class PropDesc(
    val code: Int,
    val type: Int,
    val writable: Boolean,
    val current: Long,
    val values: List<Long>,
    /** The camera is auto-deciding this (ring/dial on A): show a red "A". */
    val auto: Boolean = false,
)

enum class Kind(val label: String) { SHUTTER("Shutter"), APERTURE("Aperture"), ISO("ISO"), EV("EV") }

class Control(val kind: Kind, val code: Int, @Volatile var desc: PropDesc) {
    val text: String get() = format(kind, code, desc.current)

    companion object {
        /** Standard f-stops of the Q3 lens (1/3 stops), for display snapping and the picker. */
        val F_STOPS = doubleArrayOf(
            1.7, 1.8, 2.0, 2.2, 2.5, 2.8, 3.2, 3.5, 4.0, 4.5, 5.0,
            5.6, 6.3, 7.1, 8.0, 9.0, 10.0, 11.0, 13.0, 14.0, 16.0,
        )

        /** Standard shutter speeds in seconds (1/3 stops), so the display reads 1/250 not 1/256. */
        val SHUTTER_S = doubleArrayOf(
            1.0 / 16000, 1.0 / 12500, 1.0 / 10000, 1.0 / 8000, 1.0 / 6400, 1.0 / 5000, 1.0 / 4000,
            1.0 / 3200, 1.0 / 2500, 1.0 / 2000, 1.0 / 1600, 1.0 / 1250, 1.0 / 1000, 1.0 / 800,
            1.0 / 640, 1.0 / 500, 1.0 / 400, 1.0 / 320, 1.0 / 250, 1.0 / 200, 1.0 / 160, 1.0 / 125,
            1.0 / 100, 1.0 / 80, 1.0 / 60, 1.0 / 50, 1.0 / 40, 1.0 / 30, 1.0 / 25, 1.0 / 20, 1.0 / 15,
            1.0 / 13, 1.0 / 10, 1.0 / 8, 1.0 / 6, 1.0 / 5, 1.0 / 4, 0.3, 0.5, 0.7, 1.0, 1.5, 2.0,
            3.0, 4.0, 6.0, 8.0, 10.0, 15.0, 20.0, 30.0, 45.0, 60.0,
        )

        fun format(kind: Kind, code: Int, v: Long): String = when (kind) {
            Kind.ISO -> if (v == 0L || v == 0xFFFFL || v == 0xFFFFFFL || v == 0xFFFFFFFFL) "Auto" else "$v"
            Kind.APERTURE -> {
                val f = if (code == Ptp.DPC_LEICA_APERTURE) 2.0.pow(v / 512.0) else v / 100.0
                val snapped = F_STOPS.minByOrNull { abs(it - f) } ?: f
                "f/" + trim("%.1f".format(snapped))
            }
            Kind.EV -> {
                val ev = v / 1000.0
                if (abs(ev) < 0.05) "±0" else "%+.1f".format(ev)
            }
            Kind.SHUTTER -> when {
                code == Ptp.DPC_EXPOSURE_TIME && v == 0xFFFFFFFFL -> "Bulb"
                code == Ptp.DPC_EXPOSURE_TIME && v == 0L -> "Auto"
                code == Ptp.DPC_EXPOSURE_TIME -> seconds(v / 10000.0)
                else -> {
                    val t = 2.0.pow(-v / 256.0)
                    seconds(SHUTTER_S.minByOrNull { abs(it - t) } ?: t)
                }
            }
        }

        private fun seconds(s: Double): String =
            if (s >= 0.4) trim("%.1f".format(s)) + "s" else "1/" + (1.0 / s).roundToLong()

        private fun trim(s: String) = if (s.endsWith(".0") || s.endsWith(",0")) s.dropLast(2) else s
    }
}

/** Remote-control session with a camera over PTP/USB. */
class Camera(private val ptp: PtpUsb) {
    private val MAX_VALUES = 400          // a settings picker never needs more than this

    var model = "Camera"; private set
    private var ops: Set<Int> = emptySet()
    private var props: Set<Int> = emptySet()
    private var liveOp = 0

    /**
     * Same order as the desktop tether app that works on the Q3: GetDeviceInfo outside a
     * session, OpenSession, then the Leica session. If the camera does not take the first
     * command, a series of different USB fixes is tried, each logged through ptp.log, so
     * the log shows which (if any) gets the camera listening. [progress] gets status lines.
     */
    fun connect(progress: (String) -> Unit = {}) {
        val tries: List<Pair<String, () -> Unit>> = listOf(
            "plain" to {},
            "read pending data first" to { ptp.drainPending() },
            "PTP device reset" to { ptp.deviceReset() },
            "set interface" to { ptp.setInterface() },
            "clear both endpoints" to { ptp.clearBoth() },
            "reopen USB connection" to { ptp.reopen() },
            "async write" to { ptp.useAsyncWrite = true },
            "async write after device reset" to { ptp.deviceReset() },
            "wait 5 s" to { Thread.sleep(5000) },
        )
        var ok = false
        var last = ""
        for ((i, t) in tries.withIndex()) {
            val (name, prep) = t
            progress("Connecting: try ${i + 1}/${tries.size} ($name)…")
            ptp.log("try ${i + 1}: $name")
            try { prep() } catch (e: Exception) { ptp.log("  step failed: ${e.message}") }
            try { ptp.log("  " + ptp.state()) } catch (_: Exception) {}
            try {
                readDeviceInfo(timeoutMs = 3000)
                ptp.log("  GetDeviceInfo OK: $model")
                ok = true
            } catch (e: PtpException) {
                ptp.log("  camera answered: ${e.message}")
                ok = true                          // it answered: go on, like the desktop app
            } catch (e: Exception) {
                last = e.message ?: e.toString()
                ptp.log("  $last")
            }
            if (ok) break
        }
        if (!ok) throw UsbIoException("$last. Tried ${tries.size} ways; tap Copy log and send it.")

        var r = ptp.transact(Ptp.OC_OPEN_SESSION, intArrayOf(1))
        if (r.code == Ptp.RC_SESSION_ALREADY_OPEN) {
            ptp.transact(Ptp.OC_CLOSE_SESSION)
            r = ptp.transact(Ptp.OC_OPEN_SESSION, intArrayOf(1))
        }
        if (!r.ok) throw PtpException(r.code, Ptp.OC_OPEN_SESSION)
        if (ops.isEmpty()) try { readDeviceInfo() } catch (_: PtpException) {}

        // Leica remote-control session: unlocks the vendor commands (live view, settings).
        // Optional: if the camera refuses, shutter and standard settings may still work.
        if (Ptp.OC_LEICA_LE_OPEN_SESSION in ops) {
            val until = SystemClock.elapsedRealtime() + 5000
            while (true) {
                val le = ptp.transact(Ptp.OC_LEICA_LE_OPEN_SESSION, intArrayOf(0))
                if (le.ok) { ptp.log("Leica LE session: open (0x%04X)".format(le.code)); readDeviceInfo(); break }
                if (le.code != Ptp.RC_DEVICE_BUSY || SystemClock.elapsedRealtime() > until) {
                    ptp.log("Leica LE session: refused (0x%04X)".format(le.code))
                    progress("Leica session refused (0x%04X), continuing without it".format(le.code))
                    break
                }
                Thread.sleep(300)
            }
        }
    }

    fun disconnect() {
        try { if (Ptp.OC_LEICA_LE_CLOSE_SESSION in ops) ptp.transact(Ptp.OC_LEICA_LE_CLOSE_SESSION, timeoutMs = 1500) } catch (_: Exception) {}
        try { ptp.transact(Ptp.OC_CLOSE_SESSION, timeoutMs = 1500) } catch (_: Exception) {}
        ptp.close()
    }

    private fun readDeviceInfo(timeoutMs: Int = 5000) {
        val d = ptp.call(Ptp.OC_GET_DEVICE_INFO, timeoutMs = timeoutMs).data ?: return
        val r = Le(d)
        r.u16(); r.u32(); r.u16(); r.string(); r.u16()   // version, vendor ext id/version/desc, functional mode
        ops = r.u16Array().toSet()
        r.u16Array()                                      // events
        props = r.u16Array().toSet()
        r.u16Array(); r.u16Array()                        // capture + image formats
        val maker = r.string()
        val m = r.string()
        model = listOf(maker, m).filter { it.isNotBlank() }.joinToString(" ").ifBlank { "Camera" }
    }

    // ---------- settings ----------

    fun getDesc(code: Int): PropDesc {
        val d = ptp.call(Ptp.OC_GET_DEVICE_PROP_DESC, intArrayOf(code)).data
            ?: throw IllegalStateException("Empty property description")
        val r = Le(d)
        val pc = r.u16()
        val type = r.u16()
        val writable = r.u8() == 1
        r.value(type)                     // factory default
        var current = r.value(type)
        val values = when (r.u8()) {
            1 -> {                        // range
                val min = r.value(type); val max = r.value(type); val step = r.value(type)
                rangeValues(min, max, step)
            }
            2 -> List(minOf(r.u16(), MAX_VALUES)) { r.value(type) }   // enumeration
            else -> emptyList()
        }

        // Leica aperture/shutter: APEX scale. Use a clean 1/3-stop ladder instead of the camera's
        // raw range (its minimum is a sentinel). When the ring/dial is on A the current is also a
        // sentinel, with the live value in a read-only twin property.
        if (code == Ptp.DPC_LEICA_APERTURE || code == Ptp.DPC_LEICA_SHUTTER) {
            var auto = false
            if (Ptp.isApexAuto(current)) {
                auto = true
                val meter = if (code == Ptp.DPC_LEICA_APERTURE) Ptp.DPC_LEICA_APERTURE_METER
                            else Ptp.DPC_LEICA_SHUTTER_METER
                current = try { readValue(meter) } catch (_: Exception) { current }
            }
            return PropDesc(pc, type, writable, current, apexLadder(code), auto)
        }
        return PropDesc(pc, type, writable, current, values)
    }

    /** APEX 1/3-stop ladders: aperture from the lens f-stops, shutter ~64 s … 1/16000 s. */
    private fun apexLadder(code: Int): List<Long> = when (code) {
        Ptp.DPC_LEICA_APERTURE -> Control.F_STOPS.map { (512.0 * log2(it)).roundToLong() }
        Ptp.DPC_LEICA_SHUTTER -> Control.SHUTTER_S.map { (-256.0 * log2(it)).roundToLong() }.sorted()
        else -> emptyList()
    }

    /** Read a property's current value (GetDevicePropValue), used for the read-only meter twins. */
    private fun readValue(code: Int): Long {
        val d = ptp.call(Ptp.OC_GET_DEVICE_PROP_VALUE, intArrayOf(code)).data ?: return 0
        return ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN).int.toLong()
    }

    private fun rangeValues(min: Long, max: Long, step: Long): List<Long> {
        if (max <= min) return listOf(min)
        // Linear range, capped so an outsized or mis-parsed range can never blow up memory.
        val s = if (step <= 0) 1L else step
        val count = (max - min) / s + 1
        val stride = if (count > MAX_VALUES) (max - min) / (MAX_VALUES - 1) else s
        val out = ArrayList<Long>()
        var v = min
        while (v <= max && out.size < MAX_VALUES) { out.add(v); v += stride }
        return out
    }

    /** Diagnostic: the camera's property codes and each one's type/range/current/values. */
    fun dumpProps(): String {
        val sb = StringBuilder("ops (${ops.size}): " + ops.sorted().joinToString(" ") { "%04X".format(it) } + "\n")
        sb.append("props (${props.size}): " + props.sorted().joinToString(" ") { "%04X".format(it) } + "\n")
        for (code in props.sorted()) {
            try {
                val d = getDesc(code)
                sb.append("  %04X type=%d w=%b cur=%d n=%d".format(code, d.type, d.writable, d.current, d.values.size))
                if (d.values.isNotEmpty())
                    sb.append(" [" + d.values.take(8).joinToString(",") + if (d.values.size > 8) ",…" else "" + "]")
                sb.append("\n")
            } catch (e: Exception) {
                sb.append("  %04X desc failed: %s\n".format(code, e.message))
            }
        }
        return sb.toString()
    }

    /** The exposure controls this camera exposes as writable, in display order. */
    fun findControls(): List<Control> {
        val candidates = listOf(
            Kind.SHUTTER to listOf(Ptp.DPC_LEICA_SHUTTER, Ptp.DPC_EXPOSURE_TIME),
            Kind.APERTURE to listOf(Ptp.DPC_LEICA_APERTURE, Ptp.DPC_FNUMBER),
            Kind.ISO to listOf(Ptp.DPC_LEICA_ISO, Ptp.DPC_EXPOSURE_INDEX),
            Kind.EV to listOf(Ptp.DPC_EXPOSURE_BIAS),
        )
        val out = ArrayList<Control>()
        for ((kind, codes) in candidates) {
            for (code in codes) {
                if (code !in props) continue
                val desc = try { getDesc(code) } catch (_: Exception) { null } ?: continue
                out.add(Control(kind, code, desc))
                break
            }
        }
        return out
    }

    fun refresh(c: Control) { c.desc = getDesc(c.code) }

    /** Set a control to a specific value. Returns false if the camera refused it. */
    fun set(c: Control, value: Long): Boolean {
        val before = c.desc.current
        val r = ptp.transact(Ptp.OC_SET_DEVICE_PROP_VALUE, intArrayOf(c.code), encode(c.desc.type, value))
        refresh(c)
        ptp.log("set %04X=%d resp=0x%04X cur %d->%d".format(c.code, value, r.code, before, c.desc.current))
        // The camera snaps to its own grid (e.g. aperture 1771 -> 1792), so a changed value is a
        // success even when the read-back isn't exactly what we asked; only a refusal is a failure.
        return r.ok
    }

    /** Move a setting one step. Returns false if the camera refused (e.g. the dial is not on A). */
    fun step(c: Control, dir: Int): Boolean {
        refresh(c)
        val d = c.desc
        if (!d.writable || d.values.size < 2) return false
        var idx = d.values.indexOf(d.current)
        if (idx < 0) idx = d.values.indices.minByOrNull { abs(d.values[it] - d.current) } ?: 0
        val next = (idx + dir).coerceIn(0, d.values.size - 1)
        if (next == idx) return true
        val r = ptp.transact(Ptp.OC_SET_DEVICE_PROP_VALUE, intArrayOf(c.code), encode(d.type, d.values[next]))
        refresh(c)
        return r.ok
    }

    // ---------- shutter ----------

    fun capture() {
        repeat(10) {
            val r = ptp.transact(Ptp.OC_INITIATE_CAPTURE, intArrayOf(0, 0), timeoutMs = 20000)
            if (r.ok) return
            if (r.code != Ptp.RC_DEVICE_BUSY) throw PtpException(r.code, Ptp.OC_INITIATE_CAPTURE)
            Thread.sleep(300)
        }
        throw PtpException(Ptp.RC_DEVICE_BUSY, Ptp.OC_INITIATE_CAPTURE)
    }

    // ---------- live view ----------

    fun startLiveView(): Boolean {
        liveOp = when {
            Ptp.OC_LEICA_LE_GET_STREAM_DATA in ops -> Ptp.OC_LEICA_LE_GET_STREAM_DATA
            Ptp.OC_GET_STREAM in ops -> Ptp.OC_GET_STREAM
            else -> return false
        }
        if (Ptp.DPC_ENABLED_STREAMS in props) {
            val type = try { getDesc(Ptp.DPC_ENABLED_STREAMS).type } catch (_: Exception) { Ptp.T_UINT32 }
            ptp.transact(Ptp.OC_SET_DEVICE_PROP_VALUE, intArrayOf(Ptp.DPC_ENABLED_STREAMS), encode(type, 1))
        }
        if (Ptp.OC_GET_STREAM_INFO in ops) {
            try { ptp.transact(Ptp.OC_GET_STREAM_INFO, intArrayOf(1)) } catch (_: Exception) {}
        }
        return true
    }

    /** One live-view frame, or null if the camera had nothing ready. */
    fun liveFrame(): Bitmap? {
        if (liveOp == 0) return null
        val r = ptp.transact(liveOp)
        if (!r.ok) return null
        val d = r.data ?: return null
        val start = indexOf(d, 0xFF, 0xD8, 0)
        if (start < 0) return null
        var end = lastIndexOf(d, 0xFF, 0xD9)
        end = if (end > start) end + 2 else d.size
        return BitmapFactory.decodeByteArray(d, start, end - start)
    }

    private fun indexOf(d: ByteArray, a: Int, b: Int, from: Int): Int {
        for (i in from until d.size - 1) if ((d[i].toInt() and 0xFF) == a && (d[i + 1].toInt() and 0xFF) == b) return i
        return -1
    }

    private fun lastIndexOf(d: ByteArray, a: Int, b: Int): Int {
        for (i in d.size - 2 downTo 0) if ((d[i].toInt() and 0xFF) == a && (d[i + 1].toInt() and 0xFF) == b) return i
        return -1
    }
}
