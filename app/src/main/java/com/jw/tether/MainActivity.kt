package com.jw.tether

import android.app.Activity
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors

class MainActivity : Activity() {

    companion object {
        private const val ACTION_PERMISSION = "com.jw.tether.USB_PERMISSION"
        private const val LEICA_VENDOR = 0x1A98

        private const val BG = 0xFF0E0E0E.toInt()
        private const val PANEL = 0xFF1A1A1A.toInt()
        private const val TEXT = 0xFFEDEDED.toInt()
        private const val DIM = 0xFF8A8A8A.toInt()
        private const val ACCENT = 0xFFF2B33D.toInt()
    }

    private lateinit var usb: UsbManager
    private val ui = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    @Volatile private var camera: Camera? = null
    @Volatile private var liveRunning = false
    @Volatile private var busy = false
    private var liveThread: Thread? = null
    private var controls: List<Control> = emptyList()

    private lateinit var status: TextView
    private lateinit var connectBtn: TextView
    private lateinit var logBtn: TextView
    private val logText = StringBuilder()
    private lateinit var preview: ImageView
    private lateinit var placeholder: TextView
    private lateinit var controlRow: LinearLayout
    private lateinit var shutter: View
    private val valueViews = HashMap<Kind, TextView>()

    // ---------- lifecycle ----------

    private fun crashFile() = java.io.File(filesDir, "last_crash.txt")

    /** Catch any uncaught exception, save its stack trace, so the next launch can show it. */
    private fun installCrashCatcher() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                val sw = java.io.StringWriter()
                sw.append("Tether crash on ${Build.MANUFACTURER} ${Build.MODEL} Android ${Build.VERSION.RELEASE}\n")
                sw.append("thread: ${t.name}\n")
                e.printStackTrace(java.io.PrintWriter(sw))
                crashFile().writeText(sw.toString())
            } catch (_: Throwable) {}
            prev?.uncaughtException(t, e)
        }
    }

    /** If the previous run crashed, show the saved trace and keep it in the log for Copy. */
    private fun showLastCrash() {
        val f = crashFile()
        if (!f.exists()) return
        val text = try { f.readText() } catch (_: Exception) { return }
        f.delete()
        synchronized(logText) { logText.setLength(0); logText.append(text).append('\n') }
        setStatus("Previous run crashed — tap Copy log")
        ui.post {
            placeholder.gravity = Gravity.TOP or Gravity.START
            placeholder.textSize = 10f
            placeholder.text = text
            placeholder.visibility = View.VISIBLE
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        installCrashCatcher()
        usb = getSystemService(Context.USB_SERVICE) as UsbManager
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = BG
        window.navigationBarColor = BG
        setContentView(buildUi())
        showLastCrash()

        val filter = IntentFilter().apply {
            addAction(ACTION_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(usbReceiver, filter)

        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onDestroy() {
        try { unregisterReceiver(usbReceiver) } catch (_: Exception) {}
        disconnect()
        worker.shutdown()
        super.onDestroy()
    }

    /** Volume buttons fire the shutter, like a physical remote. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if ((keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) && camera != null) {
            if (event.repeatCount == 0) shoot()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    // ---------- USB ----------

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device = deviceFrom(intent)
            when (intent.action) {
                ACTION_PERMISSION -> {
                    if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) && device != null) connect(device)
                    else setStatus("USB permission denied")
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    if (camera != null) { disconnect(); setStatus("Camera unplugged") }
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun deviceFrom(intent: Intent): UsbDevice? =
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        else intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)

    private fun handleIntent(intent: Intent?) {
        if (intent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            deviceFrom(intent)?.let { requestAndConnect(it) }
        }
    }

    private fun findCamera(): UsbDevice? {
        val all = usb.deviceList.values
        return all.firstOrNull { it.vendorId == LEICA_VENDOR }
            ?: all.firstOrNull { d ->
                (0 until d.interfaceCount).any { d.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE }
            }
    }

    private fun onConnectClicked() {
        if (camera != null) { disconnect(); setStatus("Disconnected"); return }
        val d = findCamera()
        if (d == null) {
            setStatus("No camera found. Connect it with a USB-C cable and switch it on.")
            logUsbDevices()
            return
        }
        requestAndConnect(d)
    }

    /** List every USB device the phone currently sees, into the log (for "No camera found"). */
    private fun logUsbDevices() {
        synchronized(logText) { logText.setLength(0) }
        val v = try { packageManager.getPackageInfo(packageName, 0).versionName } catch (_: Exception) { "?" }
        log("Tether $v · ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        val all = usb.deviceList.values
        log("USB devices seen: ${all.size}")
        for (d in all) {
            log(try { PtpUsb.describe(d) } catch (e: Exception) { "  describe failed: ${e.message}" })
            log("  name=${d.deviceName} perm=${usb.hasPermission(d)}")
        }
        if (all.isEmpty()) log("The phone sees no USB device at all. The camera is not on the USB bus right now.")
        val all2 = synchronized(logText) { logText.toString() }
        ui.post {
            placeholder.gravity = Gravity.TOP or Gravity.START
            placeholder.textSize = 10f
            placeholder.text = all2
            placeholder.visibility = View.VISIBLE
        }
    }

    private fun requestAndConnect(device: UsbDevice) {
        if (camera != null) return
        if (usb.hasPermission(device)) { connect(device); return }
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val pi = PendingIntent.getBroadcast(this, 0, Intent(ACTION_PERMISSION).setPackage(packageName), flags)
        setStatus("Allow USB access to the camera…")
        usb.requestPermission(device, pi)
    }

    private fun connect(device: UsbDevice) {
        if (camera != null) return
        val version = try { packageManager.getPackageInfo(packageName, 0).versionName } catch (_: Exception) { "?" }
        setStatus("Connecting… (Tether $version)")
        synchronized(logText) { logText.setLength(0) }
        log("Tether $version · ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        log(try { PtpUsb.describe(device) } catch (e: Exception) { "describe failed: ${e.message}" })
        worker.execute {
            try {
                val ptp = PtpUsb.open(usb, device)
                ptp.log = { log(it) }
                val cam = Camera(ptp)
                try { cam.connect { setStatus(it) } } catch (e: Throwable) { ptp.close(); throw e }
                val found = try { cam.findControls() } catch (_: Exception) { emptyList() }
                val hasLive = try { cam.startLiveView() } catch (_: Exception) { false }
                camera = cam
                ui.post {
                    controls = found
                    buildControls()
                    connectBtn.text = "Disconnect"
                    setStatus(cam.model + if (hasLive) "" else " · no live view")
                    placeholder.visibility = if (hasLive) View.GONE else View.VISIBLE
                    if (!hasLive) placeholder.text = "Live view not available.\nShutter and settings still work."
                    if (hasLive) startLiveLoop()
                }
            } catch (e: Throwable) {
                val sw = java.io.StringWriter(); e.printStackTrace(java.io.PrintWriter(sw))
                log("FAILED: ${e.message}\n$sw")
                val all = synchronized(logText) { logText.toString() }
                ui.post {
                    setStatus("Could not connect: ${e.message}")
                    placeholder.gravity = Gravity.TOP or Gravity.START
                    placeholder.textSize = 10f
                    placeholder.text = all
                    placeholder.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun disconnect() {
        liveRunning = false
        liveThread?.interrupt()
        liveThread = null
        val cam = camera
        camera = null
        if (cam != null) worker.execute { cam.disconnect() }
        ui.post {
            controls = emptyList()
            buildControls()
            preview.setImageDrawable(null)
            placeholder.gravity = Gravity.CENTER
            placeholder.textSize = 14f
            placeholder.text = "Connect the camera with a USB-C cable"
            placeholder.visibility = View.VISIBLE
            connectBtn.text = "Connect"
        }
    }

    // ---------- live view ----------

    private fun startLiveLoop() {
        liveRunning = true
        liveThread = Thread {
            var failures = 0
            var frames = 0
            while (liveRunning) {
                val cam = camera ?: break
                try {
                    val bmp = cam.liveFrame()
                    if (bmp != null) {
                        failures = 0
                        ui.post { if (liveRunning) preview.setImageBitmap(bmp) }
                    } else {
                        Thread.sleep(60)
                    }
                    if (++frames % 60 == 0 && !busy) refreshValues(cam)
                } catch (_: InterruptedException) {
                    break
                } catch (e: Exception) {
                    if (++failures > 25) {
                        ui.post { setStatus("Live view stopped: ${e.message}") }
                        break
                    }
                    try { Thread.sleep(200) } catch (_: InterruptedException) { break }
                }
            }
        }.apply { isDaemon = true; start() }
    }

    private fun refreshValues(cam: Camera) {
        for (c in controls) try { cam.refresh(c) } catch (_: Exception) {}
        ui.post { updateValues() }
    }

    // ---------- actions ----------

    private fun shoot() {
        val cam = camera ?: return
        if (busy) return
        busy = true
        shutter.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        shutter.alpha = 0.5f
        worker.execute {
            val msg = try { cam.capture(); null } catch (e: Exception) { "Shutter failed: ${e.message}" }
            ui.post {
                busy = false
                shutter.alpha = 1f
                if (msg != null) setStatus(msg)
                else { preview.animate().alpha(0.2f).setDuration(60).withEndAction { preview.animate().alpha(1f).setDuration(160) } }
            }
        }
    }

    private fun stepControl(c: Control, dir: Int) {
        val cam = camera ?: return
        worker.execute {
            val ok = try { cam.step(c, dir) } catch (_: Exception) { false }
            ui.post {
                updateValues()
                if (!ok) setStatus("${c.kind.label} is set on the camera (dial/ring not on A?)")
            }
        }
    }

    // ---------- UI ----------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun setStatus(s: String) { ui.post { status.text = s } }

    private fun log(s: String) { synchronized(logText) { logText.append(s).append('\n') } }

    private fun copyLog() {
        val all = synchronized(logText) { logText.toString() }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Tether log", all.ifEmpty { "(log is empty)" }))
        Toast.makeText(this, "Log copied", Toast.LENGTH_SHORT).show()
    }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG)
            setPadding(dp(16), dp(28), dp(16), dp(20))
        }

        // top bar
        val top = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        status = TextView(this).apply {
            text = "Not connected"
            setTextIsSelectable(true)
            setTextColor(DIM)
            textSize = 13f
        }
        connectBtn = pill("Connect").apply { setOnClickListener { onConnectClicked() } }
        logBtn = pill("Copy log").apply { setOnClickListener { copyLog() } }
        top.addView(status, LinearLayout.LayoutParams(0, -2, 1f))
        top.addView(logBtn, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(8) })
        top.addView(connectBtn)
        root.addView(top)

        // live view
        val frame = FrameLayout(this).apply {
            background = GradientDrawable().apply { setColor(Color.BLACK); cornerRadius = dp(10).toFloat() }
            clipToOutline = true
        }
        preview = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        placeholder = TextView(this).apply {
            text = "Connect the camera with a USB-C cable"
            setTextColor(DIM)
            textSize = 14f
            gravity = Gravity.CENTER
        }
        frame.addView(preview, FrameLayout.LayoutParams(-1, -1))
        frame.addView(placeholder, FrameLayout.LayoutParams(-1, -1))
        root.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(14) })

        // settings
        controlRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        root.addView(controlRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })

        // shutter
        shutter = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(TEXT)
                setStroke(dp(5), BG)
            }
            setOnClickListener { shoot() }
            contentDescription = "Shutter"
        }
        val ring = FrameLayout(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setStroke(dp(3), TEXT) }
            setPadding(dp(3), dp(3), dp(3), dp(3))
            addView(shutter, FrameLayout.LayoutParams(-1, -1))
        }
        root.addView(ring, LinearLayout.LayoutParams(dp(84), dp(84)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(18)
        })
        val hint = TextView(this).apply {
            text = "Volume buttons also fire the shutter"
            setTextColor(DIM)
            textSize = 11f
            gravity = Gravity.CENTER
        }
        root.addView(hint, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        buildControls()
        return root
    }

    private fun pill(label: String) = TextView(this).apply {
        text = label
        setTextColor(BG)
        textSize = 13f
        typeface = Typeface.DEFAULT_BOLD
        setPadding(dp(16), dp(8), dp(16), dp(8))
        background = GradientDrawable().apply { setColor(ACCENT); cornerRadius = dp(20).toFloat() }
    }

    private fun buildControls() {
        controlRow.removeAllViews()
        valueViews.clear()
        if (controls.isEmpty()) {
            controlRow.addView(TextView(this).apply {
                text = if (camera == null) "" else "No adjustable settings reported by the camera"
                setTextColor(DIM)
                textSize = 12f
            })
            return
        }
        controls.forEachIndexed { i, c ->
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                background = GradientDrawable().apply { setColor(PANEL); cornerRadius = dp(10).toFloat() }
                setPadding(0, dp(8), 0, dp(4))
            }
            cell.addView(TextView(this).apply {
                text = c.kind.label.uppercase()
                setTextColor(DIM)
                textSize = 10f
                letterSpacing = 0.1f
                gravity = Gravity.CENTER
            })
            val value = TextView(this).apply {
                text = c.text
                setTextColor(TEXT)
                textSize = 17f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(0, dp(2), 0, dp(2))
            }
            valueViews[c.kind] = value
            cell.addView(value)
            val arrows = LinearLayout(this)
            arrows.addView(arrow("–") { stepControl(c, -1) }, LinearLayout.LayoutParams(0, dp(40), 1f))
            arrows.addView(arrow("+") { stepControl(c, +1) }, LinearLayout.LayoutParams(0, dp(40), 1f))
            cell.addView(arrows, LinearLayout.LayoutParams(-1, -2))
            controlRow.addView(cell, LinearLayout.LayoutParams(0, -2, 1f).apply {
                if (i > 0) leftMargin = dp(8)
            })
        }
    }

    private fun arrow(s: String, onClick: () -> Unit) = TextView(this).apply {
        text = s
        setTextColor(ACCENT)
        textSize = 22f
        gravity = Gravity.CENTER
        setOnClickListener { onClick() }
    }

    private fun updateValues() {
        for (c in controls) valueViews[c.kind]?.text = c.text
    }
}
