package com.example.airpad

import android.app.Activity
import android.content.Context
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
import android.view.WindowManager
import android.widget.*
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

private const val PORT = 7878
private const val DISC_PORT = 7879
private const val GYRO_GAIN = 2000f   // px per radian at sens=1
private const val DEADZONE = 0.02f    // rad/s
private const val PAD_COLOR = 0xFF222222.toInt()

class MainActivity : Activity(), SensorEventListener {
    private val q = LinkedBlockingQueue<String>()
    @Volatile private var session = 0
    @Volatile private var connected = false
    @Volatile private var touching = false
    private var gyroMode = false
    private var black = false
    private var sens = 1.5f
    private var gRemX = 0f
    private var gRemY = 0f
    private var lastTs = 0L
    private lateinit var status: TextView
    private lateinit var bar: LinearLayout
    private lateinit var pad: Pad
    private lateinit var sm: SensorManager

    private fun send(m: String) { if (connected) q.offer(m) }
    private fun ui(m: String) = runOnUiThread { status.text = m }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        sm = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val prefs = getSharedPreferences("p", 0)

        status = TextView(this).apply { setTextColor(Color.LTGRAY); text = "Not connected"; setPadding(24, 12, 24, 4) }
        val host = EditText(this).apply { setText(prefs.getString("h", "127.0.0.1")); hint = "PC IP"; setSingleLine(); setTextColor(Color.WHITE); setHintTextColor(Color.GRAY) }
        val pin = EditText(this).apply { setText(prefs.getString("p", "")); hint = "PIN"; inputType = InputType.TYPE_CLASS_NUMBER; setTextColor(Color.WHITE); setHintTextColor(Color.GRAY) }
        fun btn(t: String, f: (Button) -> Unit) = Button(this).apply { text = t; isAllCaps = false; setOnClickListener { f(this) } }
        fun row(vararg v: View) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            v.forEach { addView(it, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)) }
        }

        val find = btn("Find PC") {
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
        val conn = btn("Connect") {
            prefs.edit().putString("h", host.text.toString()).putString("p", pin.text.toString()).apply()
            connect(host.text.toString().trim(), pin.text.toString().trim())
        }
        val gyro = btn("Gyro: off") { it.text = if (toggleGyro()) "Gyro: on" else "Gyro: off" }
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
            addView(status); addView(row(host, pin)); addView(row(find, conn, gyro, blk)); addView(seek)
        }
        pad = Pad(this).apply { setBackgroundColor(PAD_COLOR) }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.BLACK)
            addView(bar)
            addView(pad, LinearLayout.LayoutParams(-1, 0, 1f))
        })
    }

    private fun toggleGyro(): Boolean { gyroMode = !gyroMode; return gyroMode }

    private fun setBlack(on: Boolean) {
        black = on
        bar.visibility = if (on) View.GONE else View.VISIBLE
        pad.setBackgroundColor(if (on) Color.BLACK else PAD_COLOR)
        window.attributes = window.attributes.apply {
            screenBrightness = if (on) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
        window.insetsController?.let { if (on) it.hide(WindowInsets.Type.systemBars()) else it.show(WindowInsets.Type.systemBars()) }
        if (on) Toast.makeText(this, "Volume Up to exit", Toast.LENGTH_SHORT).show()
    }

    override fun onKeyDown(k: Int, e: KeyEvent): Boolean {
        if (black && k == KeyEvent.KEYCODE_VOLUME_UP) { setBlack(false); return true }
        return super.onKeyDown(k, e)
    }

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
                q.clear(); connected = true; ui("Connected to $host")
                while (session == my) {
                    val m = q.poll(500, TimeUnit.MILLISECONDS) ?: continue
                    out.write(m); out.write("\n"); out.flush()
                }
            } catch (e: Exception) {
                if (session == my) ui("Error: ${e.message}")
            } finally {
                if (session == my) connected = false
                try { s?.close() } catch (_: Exception) {}
            }
        }
    }

    override fun onResume() { super.onResume(); sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) } }
    override fun onPause() { super.onPause(); sm.unregisterListener(this) }
    override fun onDestroy() { super.onDestroy(); session++ }
    override fun onAccuracyChanged(s: Sensor?, a: Int) {}

    // Remote-style hold: phone flat/held like a TV remote. Yaw = z axis, pitch = x axis.
    // If a direction feels inverted, flip the sign below.
    override fun onSensorChanged(e: SensorEvent) {
        if (!gyroMode || !touching) { lastTs = 0; return }
        if (lastTs == 0L) { lastTs = e.timestamp; return }
        val dt = (e.timestamp - lastTs) / 1e9f
        lastTs = e.timestamp
        fun dz(v: Float) = if (abs(v) < DEADZONE) 0f else v
        gRemX += -dz(e.values[2]) * dt * GYRO_GAIN * sens
        gRemY += -dz(e.values[0]) * dt * GYRO_GAIN * sens
        val ix = gRemX.toInt(); val iy = gRemY.toInt()
        if (ix != 0 || iy != 0) { gRemX -= ix; gRemY -= iy; send("M $ix $iy") }
    }

    // Touchpad: 1 finger move, tap=left click, 2-finger tap=right click,
    // 2-finger drag=scroll, long-press then move=drag. In gyro mode, hold a finger to steer.
    private inner class Pad(c: Context) : View(c) {
        var downT = 0L; var maxP = 0; var moved = 0f
        var lx = 0f; var ly = 0f; var remX = 0f; var remY = 0f; var scrollAcc = 0f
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
                    touching = true; remX = 0f; remY = 0f; scrollAcc = 0f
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
                        remX += dx * gain; remY += dy * gain
                        val ix = remX.toInt(); val iy = remY.toInt()
                        if (ix != 0 || iy != 0) { remX -= ix; remY -= iy; send("M $ix $iy") }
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
