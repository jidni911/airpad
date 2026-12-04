package com.example.airpad

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.*
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

private const val PORT = 7878
private const val DISC_PORT = 7879
private const val GYRO_GAIN = 2000f   // px per radian at sens=1
private const val DEADZONE = 0.02f    // rad/s
private const val PAD_COLOR = 0xFF222222.toInt()

// Standard 3-button + wheel HID mouse: report = [buttons, dx, dy, wheel]
private val HID_DESC = intArrayOf(
    0x05, 0x01, 0x09, 0x02, 0xA1, 0x01, 0x09, 0x01, 0xA1, 0x00, 0x05, 0x09, 0x19, 0x01, 0x29, 0x03,
    0x15, 0x00, 0x25, 0x01, 0x95, 0x03, 0x75, 0x01, 0x81, 0x02, 0x95, 0x01, 0x75, 0x05, 0x81, 0x03,
    0x05, 0x01, 0x09, 0x30, 0x09, 0x31, 0x09, 0x38, 0x15, 0x81, 0x25, 0x7F, 0x75, 0x08, 0x95, 0x03,
    0x81, 0x06, 0xC0, 0xC0
).map { it.toByte() }.toByteArray()

@SuppressLint("MissingPermission")
class MainActivity : Activity(), SensorEventListener {
    private val q = LinkedBlockingQueue<String>()   // buttons / scroll lines
    private val lock = Any()
    private var px = 0f                              // pending cursor movement
    private var py = 0f
    @Volatile private var session = 0
    @Volatile private var connected = false
    @Volatile private var touching = false
    private var gyroMode = false
    private var black = false
    private var sens = 1.5f
    private var mode = 0                             // 0 Wi-Fi, 1 USB, 2 Bluetooth
    private val modes = arrayOf("Wi-Fi", "USB", "Bluetooth")
    private var lastTs = 0L
    private var hid: BluetoothHidDevice? = null
    private var hidHost: BluetoothDevice? = null
    private var btnMask = 0

    private lateinit var prefs: SharedPreferences
    private lateinit var status: TextView
    private lateinit var bar: LinearLayout
    private lateinit var pad: Pad
    private lateinit var sm: SensorManager
    private lateinit var host: EditText
    private lateinit var pinF: EditText
    private lateinit var findBtn: Button
    private lateinit var modeBtn: Button

    private fun send(m: String) { if (connected) q.offer(m) }
    private fun addMove(dx: Float, dy: Float) { if (connected) synchronized(lock) { px += dx; py += dy } }
    private fun ui(m: String) = runOnUiThread { status.text = m }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        sm = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        prefs = getSharedPreferences("p", 0)
        mode = prefs.getInt("m", 0)

        status = TextView(this).apply { setTextColor(Color.LTGRAY); setPadding(24, 12, 24, 4) }
        host = EditText(this).apply { hint = "PC IP"; setSingleLine(); setTextColor(Color.WHITE); setHintTextColor(Color.GRAY) }
        pinF = EditText(this).apply { setText(prefs.getString("p", "")); hint = "PIN"; inputType = InputType.TYPE_CLASS_NUMBER; setTextColor(Color.WHITE); setHintTextColor(Color.GRAY) }
        fun btn(t: String, f: (Button) -> Unit) = Button(this).apply { text = t; isAllCaps = false; setOnClickListener { f(this) } }
        fun row(vararg v: View) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            v.forEach { addView(it, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)) }
        }

        findBtn = btn("Find PC") {
            when (mode) {
                0 -> discover()
                1 -> ui("USB: plug the cable in, then tap Connect")
                else -> startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 120))
            }
        }
        val conn = btn("Connect") {
            if (mode == 2) pickBt() else {
                if (mode == 0) prefs.edit().putString("h", host.text.toString().trim()).apply()
                prefs.edit().putString("p", pinF.text.toString()).apply()
                connect(host.text.toString().trim(), pinF.text.toString().trim())
            }
        }
        modeBtn = btn("") { mode = (mode + 1) % 3; prefs.edit().putInt("m", mode).apply(); applyMode() }
        val gyro = btn("Gyro: off") { gyroMode = !gyroMode; it.text = if (gyroMode) "Gyro: on" else "Gyro: off" }
        val blk = btn("Black") { setBlack(true) }
        val seek = SeekBar(this).apply {
            max = 40; progress = 15
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, u: Boolean) { sens = (p + 5) / 10f }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        }
        bar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(status); addView(row(host, pinF)); addView(row(findBtn, conn, modeBtn)); addView(row(gyro, blk)); addView(seek)
        }
        pad = Pad(this).apply { setBackgroundColor(PAD_COLOR) }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.BLACK)
            addView(bar)
            addView(pad, LinearLayout.LayoutParams(-1, 0, 1f))
        })
        applyMode()
    }

    // ---------- modes ----------
    private fun applyMode() {
        session++; connected = false
        hidHost?.let { hid?.disconnect(it) }; hidHost = null
        modeBtn.text = "Mode: ${modes[mode]}"
        host.isEnabled = mode == 0
        pinF.isEnabled = mode != 2
        host.setText(if (mode == 1) "127.0.0.1" else prefs.getString("h", ""))
        findBtn.text = if (mode == 2) "Discoverable" else "Find PC"
        ui(when (mode) {
            0 -> "Wi-Fi: Find PC or type its IP, enter PIN, Connect"
            1 -> "USB: cable in, USB debugging on, Connect"
            else -> "Bluetooth: pair with PC once, then Connect"
        })
        if (mode == 2) { if (hasBtPerm()) initHid() else requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 1) }
    }

    private fun hasBtPerm() = checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    override fun onRequestPermissionsResult(c: Int, p: Array<out String>, r: IntArray) { if (hasBtPerm()) { initHid(); ui("Bluetooth ready") } }

    // ---------- shared sender: ~250 Hz fixed tick, smoothed movement ----------
    private fun part(p: Float) = if (abs(p) < 3f) p.toInt() else (p * 0.5f).toInt()

    private fun runLoop(my: Int, deliver: (String) -> Unit) {
        synchronized(lock) { px = 0f; py = 0f }
        q.clear()
        while (session == my) {
            Thread.sleep(4)
            var ix = 0; var iy = 0
            synchronized(lock) { ix = part(px); iy = part(py); px -= ix; py -= iy }
            val sb = StringBuilder()
            if (ix != 0 || iy != 0) sb.append("M $ix $iy\n")
            while (true) { sb.append(q.poll() ?: break).append('\n') }
            if (sb.isNotEmpty()) deliver(sb.toString())
        }
    }

    // ---------- Wi-Fi / USB ----------
    private fun connect(host: String, pin: String) {
        val my = ++session
        connected = false
        ui("Connecting...")
        thread {
            var s: Socket? = null
            try {
                s = Socket()
                s.connect(InetSocketAddress(host, PORT), 3000)
                s.tcpNoDelay = true; s.soTimeout = 3000
                val out = s.getOutputStream().bufferedWriter()
                out.write("HELLO $pin\n"); out.flush()
                if (s.getInputStream().bufferedReader().readLine() != "OK") { ui("Wrong PIN"); return@thread }
                connected = true; ui("Connected: $host (${modes[mode]})")
                runLoop(my) { out.write(it); out.flush() }
            } catch (e: Exception) {
                if (session == my) ui("Error: ${e.message}")
            } finally {
                if (session == my) connected = false
                try { s?.close() } catch (_: Exception) {}
            }
        }
    }

    private fun discover() {
        ui("Searching...")
        thread {
            try {
                DatagramSocket().use { s ->
                    s.broadcast = true; s.soTimeout = 1500
                    val d = "DISCOVER".toByteArray()
                    s.send(DatagramPacket(d, d.size, InetAddress.getByName("255.255.255.255"), DISC_PORT))
                    val p = DatagramPacket(ByteArray(16), 16)
                    s.receive(p)
                    runOnUiThread { host.setText(p.address.hostAddress) }
                    ui("Found ${p.address.hostAddress}")
                }
            } catch (e: Exception) { ui("No PC found (same Wi-Fi? firewall?)") }
        }
    }

    // ---------- Bluetooth HID mouse ----------
    private fun initHid() {
        if (hid != null) return
        val ad = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter ?: return
        ad.getProfileProxy(this, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(p: Int, proxy: BluetoothProfile) {
                val d = proxy as BluetoothHidDevice
                hid = d
                val sdp = BluetoothHidDeviceAppSdpSettings("AirPad", "Phone mouse", "AirPad", BluetoothHidDevice.SUBCLASS1_MOUSE, HID_DESC)
                d.registerApp(sdp, null, null, mainExecutor, object : BluetoothHidDevice.Callback() {
                    override fun onConnectionStateChanged(dev: BluetoothDevice?, state: Int) {
                        if (state == BluetoothProfile.STATE_CONNECTED && dev != null && mode == 2) {
                            hidHost = dev; connected = true
                            val my = ++session
                            ui("Bluetooth: ${dev.name}")
                            thread { try { runLoop(my) { btDeliver(it) } } catch (_: Exception) {} }
                        } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                            hidHost = null; connected = false; session++
                            if (mode == 2) ui("Bluetooth disconnected")
                        }
                    }
                })
            }
            override fun onServiceDisconnected(p: Int) { hid = null }
        }, BluetoothProfile.HID_DEVICE)
    }

    private fun pickBt() {
        if (!hasBtPerm()) { requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 1); return }
        initHid()
        val devs = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter.bondedDevices.toList()
        if (devs.isEmpty()) { ui("No paired devices. Windows: Settings > Bluetooth > Add device (tap Discoverable first)"); return }
        AlertDialog.Builder(this).setTitle("Connect to").setItems(devs.map { it.name ?: it.address }.toTypedArray()) { _, i ->
            if (hid?.connect(devs[i]) != true) ui("Bluetooth not ready, try again")
        }.show()
    }

    private fun mask(b: String) = when (b) { "r" -> 2; "m" -> 4; else -> 1 }

    private fun btDeliver(text: String) {
        val d = hid ?: return
        val h = hidHost ?: return
        fun rep(dx: Int, dy: Int, w: Int) = d.sendReport(h, 0, byteArrayOf(btnMask.toByte(), dx.toByte(), dy.toByte(), w.toByte()))
        for (l in text.lines()) {
            val p = l.split(' ')
            when (p[0]) {
                "M" -> {
                    var x = p[1].toInt(); var y = p[2].toInt()
                    while (x != 0 || y != 0) {
                        val cx = x.coerceIn(-127, 127); val cy = y.coerceIn(-127, 127)
                        rep(cx, cy, 0); x -= cx; y -= cy
                    }
                }
                "S" -> rep(0, 0, (-p[2].toInt()).coerceIn(-127, 127))
                "D" -> { val m = mask(p[1]); btnMask = if (p[2] == "d") btnMask or m else btnMask and m.inv(); rep(0, 0, 0) }
                "C" -> { val m = mask(p[1]); btnMask = btnMask or m; rep(0, 0, 0); btnMask = btnMask and m.inv(); rep(0, 0, 0) }
            }
        }
    }

    // ---------- black / fullscreen ----------
    @Suppress("DEPRECATION")
    private fun immersive(on: Boolean) {
        window.setDecorFitsSystemWindows(!on)
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = if (on) WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
            screenBrightness = if (on) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
        window.insetsController?.let {
            if (on) {
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                it.hide(WindowInsets.Type.systemBars())
            } else it.show(WindowInsets.Type.systemBars())
        }
        window.decorView.systemUiVisibility = if (on) (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN) else View.SYSTEM_UI_FLAG_VISIBLE
    }

    private fun setBlack(on: Boolean) {
        black = on
        bar.visibility = if (on) View.GONE else View.VISIBLE
        pad.setBackgroundColor(if (on) Color.BLACK else PAD_COLOR)
        immersive(on)
        if (on) Toast.makeText(this, "Volume Up to exit", Toast.LENGTH_SHORT).show()
    }

    override fun onWindowFocusChanged(f: Boolean) { super.onWindowFocusChanged(f); if (f && black) immersive(true) }
    override fun onKeyDown(k: Int, e: KeyEvent): Boolean {
        if (black && k == KeyEvent.KEYCODE_VOLUME_UP) { setBlack(false); return true }
        return super.onKeyDown(k, e)
    }

    // ---------- gyro (remote-style: yaw = z axis, pitch = x axis; flip signs if inverted) ----------
    override fun onResume() { super.onResume(); sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let { sm.registerListener(this, it, 2000) } }
    override fun onPause() { super.onPause(); sm.unregisterListener(this) }
    override fun onDestroy() { super.onDestroy(); session++ }
    override fun onAccuracyChanged(s: Sensor?, a: Int) {}

    override fun onSensorChanged(e: SensorEvent) {
        if (!gyroMode || !touching) { lastTs = 0; return }
        if (lastTs == 0L) { lastTs = e.timestamp; return }
        val dt = (e.timestamp - lastTs) / 1e9f
        lastTs = e.timestamp
        fun dz(v: Float) = if (abs(v) < DEADZONE) 0f else v
        addMove(-dz(e.values[2]) * dt * GYRO_GAIN * sens, -dz(e.values[0]) * dt * GYRO_GAIN * sens)
    }

    // ---------- touchpad ----------
    private inner class Pad(c: Context) : View(c) {
        var downT = 0L; var maxP = 0; var moved = 0f
        var lx = 0f; var ly = 0f; var scrollAcc = 0f
        var dragging = false
        val h = Handler(Looper.getMainLooper())
        val longPress = Runnable {
            if (moved < 12 && maxP == 1) { dragging = true; send("D l d"); performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) }
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            val act = e.actionMasked
            var cx = 0f; var cy = 0f; var cnt = 0
            for (i in 0 until e.pointerCount) {
                if (act == MotionEvent.ACTION_POINTER_UP && i == e.actionIndex) continue
                cx += e.getX(i); cy += e.getY(i); cnt++
            }
            if (cnt > 0) { cx /= cnt; cy /= cnt }
            when (act) {
                MotionEvent.ACTION_DOWN -> {
                    downT = e.eventTime; maxP = 1; moved = 0f; lx = cx; ly = cy
                    touching = true; scrollAcc = 0f
                    h.postDelayed(longPress, 400)
                }
                MotionEvent.ACTION_POINTER_DOWN -> { maxP = maxOf(maxP, e.pointerCount); lx = cx; ly = cy; h.removeCallbacks(longPress) }
                MotionEvent.ACTION_POINTER_UP -> { lx = cx; ly = cy }
                MotionEvent.ACTION_MOVE -> {
                    val dx = cx - lx; val dy = cy - ly; lx = cx; ly = cy
                    val dist = hypot(dx, dy)
                    moved += dist
                    if (moved > 12) h.removeCallbacks(longPress)
                    if (cnt >= 2) {
                        scrollAcc += -dy / 25f
                        val s = scrollAcc.toInt()
                        if (s != 0) { send("S 0 $s"); scrollAcc -= s }
                    } else if (!gyroMode) {
                        val gain = sens * (1f + min(dist / 25f, 2f))
                        addMove(dx * gain, dy * gain)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    h.removeCallbacks(longPress)
                    touching = false
                    if (dragging) { send("D l u"); dragging = false }
                    else if (act == MotionEvent.ACTION_UP && moved < 12 && e.eventTime - downT < 250) send(if (maxP >= 2) "C r" else "C l")
                }
            }
            return true
        }
    }
}
