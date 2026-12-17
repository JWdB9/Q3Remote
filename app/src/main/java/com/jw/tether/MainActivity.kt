package com.jw.tether

import android.app.Activity
import android.app.AlertDialog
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
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors

class MainActivity : Activity() {

    companion object {
        private const val ACTION_PERMISSION = "com.jw.tether.USB_PERMISSION"
        private const val LEICA_VENDOR = 0x1A98

        private const val BG = 0xFF000000.toInt()
        private const val PANEL = 0xFF1A1A1A.toInt()
        private const val TEXT = 0xFFEDEDED.toInt()
        private const val DIM = 0xFF8A8A8A.toInt()
        private const val ACCENT = 0xFFF2B33D.toInt()
        private const val RED = 0xFFE20612.toInt()     // Leica/LG1050 red, same as the other apps
        private const val BORDER = 0xFF4A4A4A.toInt()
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
    private val logText = StringBuilder()
    private lateinit var preview: ImageView
    private lateinit var placeholder: TextView
    private lateinit var controlRow: LinearLayout
    private lateinit var shutter: View
    private lateinit var picker: HorizontalScrollView
    private lateinit var pickerRow: LinearLayout
    private lateinit var thumb: ImageView
    private var logoFont: Typeface? = null
    private val boxes = HashMap<Kind, TextView>()
    private val valueViews = HashMap<Kind, TextView>()
    private var pickerKind: Kind? = null
    private val hideStatus = Runnable { if (::status.isInitialized) status.visibility = View.GONE }

    /** Controls in the Leica display order: F, S, ISO, EV. */
    private fun ordered(): List<Control> {
        val order = listOf(Kind.APERTURE, Kind.SHUTTER, Kind.ISO, Kind.EV)
        return controls.sortedBy { order.indexOf(it.kind).let { i -> if (i < 0) 99 else i } }
    }

    private fun boxLabel(k: Kind) = when (k) {
        Kind.APERTURE -> "F"; Kind.SHUTTER -> "S"; Kind.ISO -> "ISO"; Kind.EV -> "EV"
    }

    /** Short value for a box: aperture without "f/", EV without a leading "+". */
    private fun boxValue(c: Control): String {
        val t = c.text
        return when (c.kind) {
            Kind.APERTURE -> t.removePrefix("f/")
            Kind.EV -> t.removePrefix("+").let { if (it == "±0") "0" else it }
            else -> t
        }
    }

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
        logoFont = try { Typeface.createFromAsset(assets, "LG1050_JW.ttf") } catch (_: Exception) { null }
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
                try { log(cam.dumpProps()) } catch (e: Exception) { log("dumpProps failed: ${e.message}") }
                val found = try { cam.findControls() } catch (_: Exception) { emptyList() }
                val hasLive = try { cam.startLiveView() } catch (_: Exception) { false }
                camera = cam
                ui.post {
                    controls = found
                    buildControls()
                    connectBtn.text = "✕"
                    setStatus(if (hasLive) "" else "no live view")
                    placeholder.gravity = Gravity.CENTER
                    placeholder.textSize = 14f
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
            closePicker()
            buildControls()
            preview.setImageDrawable(null)
            thumb.setImageDrawable(null)
            placeholder.gravity = Gravity.CENTER
            placeholder.textSize = 14f
            placeholder.text = "Connect the camera with a USB-C cable"
            placeholder.visibility = View.VISIBLE
            setStatus("")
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
        closePicker()
        shutter.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        shutter.alpha = 0.5f
        worker.execute {
            val msg = try { cam.capture(); log("Shutter: OK"); null }
                catch (e: Throwable) { log("Shutter FAILED: ${e.message}"); "Shutter failed: ${e.message}" }
            ui.post {
                busy = false
                shutter.alpha = 1f
                if (msg != null) setStatus(msg)
                else {
                    (preview.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap?.let { thumb.setImageBitmap(it) }
                    preview.animate().alpha(0.2f).setDuration(60).withEndAction { preview.animate().alpha(1f).setDuration(160) }
                }
            }
        }
    }

    /** Set a control to a chosen value (from the picker). */
    private fun chooseValue(c: Control, value: Long) {
        val cam = camera ?: return
        closePicker()
        worker.execute {
            val ok = try { cam.set(c, value) } catch (e: Exception) { log("set ${boxLabel(c.kind)} FAILED: ${e.message}"); false }
            ui.post {
                updateValues()
                if (!ok) setStatus("Camera didn't accept that ${boxLabel(c.kind)} value")
            }
        }
    }

    // ---------- UI ----------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /** Show a message centered over the live view; transient messages fade after a few seconds. */
    private fun setStatus(s: String) {
        ui.post {
            ui.removeCallbacks(hideStatus)
            if (s.isEmpty()) { status.visibility = View.GONE; return@post }
            status.text = s
            status.visibility = View.VISIBLE
            ui.postDelayed(hideStatus, 4000)
        }
    }

    private fun log(s: String) { synchronized(logText) { logText.append(s).append('\n') } }

    private fun copyLog() {
        val all = synchronized(logText) { logText.toString() }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Q3 log", all.ifEmpty { "(log is empty)" }))
        Toast.makeText(this, "Log copied", Toast.LENGTH_SHORT).show()
    }

    private fun showMenu() {
        AlertDialog.Builder(this)
            .setItems(arrayOf("Copy log", if (camera == null) "Connect" else "Disconnect")) { _, i ->
                when (i) {
                    0 -> copyLog()
                    1 -> onConnectClicked()
                }
            }
            .show()
    }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG)
            setPadding(dp(14), dp(28), dp(14), dp(12))
        }
        // Keep the UI clear of the phone's status bar and nav bar (edge-to-edge on Android 15+).
        root.setOnApplyWindowInsetsListener { v, insets ->
            val top: Int; val bottom: Int
            if (Build.VERSION.SDK_INT >= 30) {
                val b = insets.getInsets(android.view.WindowInsets.Type.systemBars())
                top = b.top; bottom = b.bottom
            } else {
                @Suppress("DEPRECATION") top = insets.systemWindowInsetTop
                @Suppress("DEPRECATION") bottom = insets.systemWindowInsetBottom
            }
            v.setPadding(dp(14), top + dp(10), dp(14), bottom + dp(10))
            insets
        }

        // top bar: "Q3 Remote" (Q3 in red LG1050), then the connect / close button
        val top = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val logo = TextView(this).apply {
            text = "Q3"
            setTextColor(RED)
            textSize = 30f
            logoFont?.let { typeface = it }
        }
        val sub = TextView(this).apply {
            text = "Remote"
            setTextColor(DIM)
            textSize = 15f
            setPadding(dp(8), 0, 0, 0)
        }
        connectBtn = TextView(this).apply {
            text = "Connect"
            setTextColor(TEXT)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(10), dp(20), dp(10))
            background = GradientDrawable().apply { cornerRadius = dp(22).toFloat(); setStroke(dp(2), RED) }
            setOnClickListener { onConnectClicked() }
        }
        top.addView(logo)
        top.addView(sub)
        top.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        top.addView(connectBtn)
        root.addView(top)

        // live view, with the status/error message centered over it
        val frame = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }
        preview = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        placeholder = TextView(this).apply {
            text = "Connect the camera with a USB-C cable"
            setTextColor(DIM)
            textSize = 14f
            gravity = Gravity.CENTER
        }
        status = TextView(this).apply {
            text = ""
            setTextColor(TEXT)
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(12), dp(18), dp(12))
            background = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(0xDD202020.toInt()) }
            visibility = View.GONE
        }
        frame.addView(preview, FrameLayout.LayoutParams(-1, -1))
        frame.addView(placeholder, FrameLayout.LayoutParams(-1, -1))
        frame.addView(status, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER).apply { leftMargin = dp(24); rightMargin = dp(24) })
        root.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(10) })

        // value picker (hidden until a control box is tapped)
        pickerRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        picker = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            addView(pickerRow, FrameLayout.LayoutParams(-2, -2))
        }
        root.addView(picker, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        // control boxes: F S ISO EV
        controlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        root.addView(controlRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })

        // bottom bar: thumbnail · shutter · menu
        shutter = View(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(TEXT) }
            setOnClickListener { shoot() }
            contentDescription = "Shutter"
        }
        val ring = FrameLayout(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setStroke(dp(3), TEXT) }
            setPadding(dp(5), dp(5), dp(5), dp(5))
            addView(shutter, FrameLayout.LayoutParams(-1, -1))
        }
        thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply { cornerRadius = dp(6).toFloat(); setStroke(dp(1), BORDER) }
            clipToOutline = true
        }
        val menu = TextView(this).apply {
            text = "☰"
            setTextColor(TEXT)
            textSize = 22f
            gravity = Gravity.CENTER
            setOnClickListener { showMenu() }
        }
        val bottom = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        bottom.addView(thumb, LinearLayout.LayoutParams(dp(46), dp(46)))
        bottom.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        bottom.addView(ring, LinearLayout.LayoutParams(dp(72), dp(72)))
        bottom.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        bottom.addView(menu, LinearLayout.LayoutParams(dp(46), dp(46)))
        root.addView(bottom, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })

        // mode tabs (PHOTO active; SELF TIMER is a placeholder for now)
        val tabs = LinearLayout(this).apply { gravity = Gravity.CENTER }
        for ((label, active) in listOf("SELF TIMER" to false, "PHOTO" to true)) {
            tabs.addView(TextView(this).apply {
                text = label
                setTextColor(if (active) TEXT else DIM)
                textSize = 13f
                if (active) typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(14), dp(10), dp(14), dp(4))
                if (!active) setOnClickListener { Toast.makeText(this@MainActivity, "$label not available yet", Toast.LENGTH_SHORT).show() }
            })
        }
        root.addView(tabs, LinearLayout.LayoutParams(-1, -2))

        buildControls()
        return root
    }

    private fun boxBackground(active: Boolean) = GradientDrawable().apply {
        cornerRadius = dp(8).toFloat()
        setStroke(dp(if (active) 2 else 1), if (active) RED else BORDER)
    }

    private fun buildControls() {
        controlRow.removeAllViews()
        boxes.clear()
        valueViews.clear()
        if (controls.isEmpty()) return
        ordered().forEachIndexed { i, c ->
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
            }
            val box = TextView(this).apply {
                text = boxValue(c)
                textSize = 17f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                minWidth = dp(72)
                setPadding(dp(14), dp(10), dp(14), dp(10))
                background = boxBackground(false)
                setOnClickListener { openPicker(c) }
            }
            boxes[c.kind] = box
            valueViews[c.kind] = box
            cell.addView(box)
            cell.addView(TextView(this).apply {
                text = boxLabel(c.kind)
                setTextColor(DIM)
                textSize = 11f
                letterSpacing = 0.08f
                gravity = Gravity.CENTER
                setPadding(0, dp(6), 0, 0)
            })
            controlRow.addView(cell, LinearLayout.LayoutParams(-2, -2).apply {
                if (i > 0) leftMargin = dp(18)
            })
        }
        updateValues()
    }

    /** Red "A <value>" when the camera lets this be set remotely (dial on A); white value otherwise. */
    private fun updateValues() {
        for (c in controls) {
            val box = boxes[c.kind] ?: continue
            // Aperture/shutter are "auto" when the ring/dial is on A; ISO/EV when writable.
            val auto = when (c.kind) {
                Kind.APERTURE, Kind.SHUTTER -> c.desc.auto
                else -> c.desc.writable
            }
            box.text = if (auto) "A ${boxValue(c)}" else boxValue(c)
            box.setTextColor(if (auto) RED else TEXT)
        }
    }

    private fun fmtValue(c: Control, v: Long): String {
        val s = Control.format(c.kind, c.code, v)
        return when (c.kind) {
            Kind.APERTURE -> s.removePrefix("f/")
            Kind.EV -> s.removePrefix("+").let { if (it == "±0") "0" else it }
            else -> s
        }
    }

    private fun openPicker(c: Control) {
        if (pickerKind == c.kind) { closePicker(); return }
        // Aperture and shutter are controlled by the lens ring and the top dial on the Q3; the
        // camera won't let an app move them (A on each hands that axis to auto-exposure, nudged
        // with EV). So F/S are live read-outs only; ISO and EV are the remote-settable controls.
        if (c.kind == Kind.APERTURE || c.kind == Kind.SHUTTER) {
            setStatus(
                if (c.kind == Kind.APERTURE) "Aperture is set with the lens ring (A = auto exposure)"
                else "Shutter is set with the top dial (A = auto exposure)"
            )
            return
        }
        if (!c.desc.writable) {
            setStatus("${boxLabel(c.kind)} is set on the camera")
            return
        }
        // The Q3 only accepts full-stop ISO over USB (it rejects 1/3-stop values like 125/160),
        // so offer just the full stops to avoid a pick the camera refuses.
        var values = c.desc.values
        if (c.kind == Kind.ISO) {
            val full = setOf(50L, 100L, 200L, 400L, 800L, 1600L, 3200L, 6400L, 12500L, 25000L, 50000L, 100000L)
            values.filter { it in full }.takeIf { it.size >= 2 }?.let { values = it }
        }
        if (values.size < 2) { setStatus("${boxLabel(c.kind)} has no adjustable values"); return }
        pickerKind = c.kind
        for ((k, b) in boxes) b.background = boxBackground(k == c.kind)
        pickerRow.removeAllViews()
        val nearest = values.minByOrNull { Math.abs(it - c.desc.current) }
        var currentView: View? = null
        for (v in values) {
            val isCur = v == nearest
            val tv = TextView(this).apply {
                text = fmtValue(c, v)
                setTextColor(if (isCur) RED else TEXT)
                textSize = 16f
                if (isCur) typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(dp(14), dp(8), dp(14), dp(8))
                setOnClickListener { chooseValue(c, v) }
            }
            if (isCur) currentView = tv
            pickerRow.addView(tv)
        }
        picker.visibility = View.VISIBLE
        currentView?.let { cv -> picker.post { picker.scrollTo(cv.left - picker.width / 2 + cv.width / 2, 0) } }
    }

    private fun closePicker() {
        pickerKind = null
        if (::picker.isInitialized) picker.visibility = View.GONE
        for (b in boxes.values) b.background = boxBackground(false)
    }
}
