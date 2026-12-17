package com.jw.tether

import android.app.Activity
import android.app.PendingIntent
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
import java.util.concurrent.Executors

class MainActivity : Activity() {

    companion object {
        private const val ACTION_PERMISSION = "com.jw.tether.USB_PERMISSION"
        private const val LEICA_VENDOR = 0x1A98
        private const val SELF_TIMER_SECS = 10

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
    private lateinit var preview: ImageView
    private lateinit var placeholder: TextView
    private lateinit var controlRow: LinearLayout
    private lateinit var shutter: View
    private lateinit var picker: HorizontalScrollView
    private lateinit var pickerRow: LinearLayout
    private lateinit var tabPhoto: TextView
    private lateinit var tabTimer: TextView
    private var selfTimer = false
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        usb = getSystemService(Context.USB_SERVICE) as UsbManager
        logoFont = try { Typeface.createFromAsset(assets, "LG1050_JW.ttf") } catch (_: Exception) { null }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = BG
        window.navigationBarColor = BG
        setContentView(buildUi())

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
            return
        }
        requestAndConnect(d)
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
        setStatus("Connecting…")
        worker.execute {
            try {
                val ptp = PtpUsb.open(usb, device)
                val cam = Camera(ptp)
                try { cam.connect { setStatus(it) } } catch (e: Throwable) { ptp.close(); throw e }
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
                ui.post {
                    setStatus("Could not connect: ${e.message}")
                    placeholder.gravity = Gravity.CENTER
                    placeholder.textSize = 14f
                    placeholder.text = "Could not connect.\nCheck the cable and that the camera is on."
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
        if (selfTimer) countdown(SELF_TIMER_SECS) { capture(cam) } else capture(cam)
    }

    /** Self-timer: count down in the status overlay, then fire. */
    private fun countdown(n: Int, then: () -> Unit) {
        if (camera == null) { busy = false; setStatus(""); return }
        if (n <= 0) { setStatus(""); then(); return }
        setStatus("$n")
        shutter.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        ui.postDelayed({ countdown(n - 1, then) }, 1000)
    }

    private fun capture(cam: Camera) {
        shutter.alpha = 0.5f
        worker.execute {
            val msg = try { cam.capture(); null }
                catch (e: Throwable) { "Shutter failed: ${e.message}" }
            ui.post {
                busy = false
                shutter.alpha = 1f
                if (msg != null) setStatus(msg)
                else preview.animate().alpha(0.2f).setDuration(60).withEndAction { preview.animate().alpha(1f).setDuration(160) }
            }
        }
    }

    /** Set a control to a chosen value (from the picker). */
    private fun chooseValue(c: Control, value: Long) {
        val cam = camera ?: return
        closePicker()
        worker.execute {
            val ok = try { cam.set(c, value) } catch (_: Exception) { false }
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

        // bottom bar: the shutter release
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
        val bottom = LinearLayout(this).apply { gravity = Gravity.CENTER }
        bottom.addView(ring, LinearLayout.LayoutParams(dp(72), dp(72)))
        root.addView(bottom, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })

        // mode tabs: PHOTO (immediate) and SELF TIMER (10 s countdown, then fire)
        val tabs = LinearLayout(this).apply { gravity = Gravity.CENTER }
        tabTimer = TextView(this).apply {
            text = "SELF TIMER"
            textSize = 13f
            setPadding(dp(14), dp(10), dp(14), dp(4))
            setOnClickListener { setMode(true) }
        }
        tabPhoto = TextView(this).apply {
            text = "PHOTO"
            textSize = 13f
            setPadding(dp(14), dp(10), dp(14), dp(4))
            setOnClickListener { setMode(false) }
        }
        tabs.addView(tabTimer)
        tabs.addView(tabPhoto)
        root.addView(tabs, LinearLayout.LayoutParams(-1, -2))
        setMode(false)

        buildControls()
        return root
    }

    /** Switch between immediate PHOTO and the self-timer, and highlight the active tab. */
    private fun setMode(timer: Boolean) {
        selfTimer = timer
        tabTimer.setTextColor(if (timer) RED else DIM)
        tabTimer.typeface = if (timer) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        tabPhoto.setTextColor(if (!timer) TEXT else DIM)
        tabPhoto.typeface = if (!timer) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        if (timer) setStatus("Self-timer on — ${SELF_TIMER_SECS}s")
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
            // The F-stop value always shows in red; the others go red only when the camera is auto.
            box.setTextColor(if (auto || c.kind == Kind.APERTURE) RED else TEXT)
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
