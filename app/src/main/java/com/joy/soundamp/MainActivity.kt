package com.joy.soundamp

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

class MainActivity : Activity() {

    private companion object {
        const val REQ_MIC = 101
    }

    private var isLightTheme = false
    private fun cPage() = if (isLightTheme) "#F8FAFC" else "#0B1320"
    private fun cCard() = if (isLightTheme) "#FFFFFF" else "#131E30"
    private fun cDeep() = if (isLightTheme) "#E2E8F0" else "#0F172A"
    private fun cStroke() = if (isLightTheme) "#CBD5E1" else "#24324A"
    private fun cText() = if (isLightTheme) "#0F172A" else "#F8FAFC"
    private fun cSubText() = if (isLightTheme) "#475569" else "#94A3B8"
    private fun cGreen() = if (isLightTheme) "#059669" else "#10B981"

    private fun toggleTheme() {
        getSharedPreferences("theme_prefs", Context.MODE_PRIVATE).edit().putBoolean("is_light", !isLightTheme).apply()
        recreate()
    }

    private lateinit var tvHeadphoneStatus: TextView
    private lateinit var btnPower: Button
    private lateinit var tvStatus: TextView
    private lateinit var meterView: SoundMeterView
    private lateinit var tvGainVal: TextView
    private lateinit var seekGain: SeekBar
    private lateinit var btnNoise: Button
    private lateinit var btnVoice: Button
    private lateinit var btnProtect: Button
    private lateinit var btnRecord: Button
    private lateinit var btnSleep: Button

    private lateinit var audioManager: AudioManager
    private var service: SoundAmpService? = null
    private var bound = false
    private val uiHandler = Handler(Looper.getMainLooper())

    private val audioCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            runOnUiThread { updateHeadphoneStatus() }
        }
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            runOnUiThread { updateHeadphoneStatus() }
        }
    }

    private val meterTick = object : Runnable {
        override fun run() {
            val s = service
            meterView.setLevel(if (s?.isRunning == true) s.currentLevel else 0f)
            uiHandler.postDelayed(this, 60L)
        }
    }

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val b = binder as SoundAmpService.LocalBinder
            service = b.getService()
            bound = true
            service?.onStateChanged = { runOnUiThread { syncUi() } }
            service?.onRecordingSaved = { fname ->
                runOnUiThread {
                    if (fname != null) {
                        Toast.makeText(this@MainActivity, "Music ফোল্ডারে সেভ হয়েছে: $fname", Toast.LENGTH_LONG).show()
                    } else {
                        Toast.makeText(this@MainActivity, "রেকর্ডিং সেভ করা যায়নি", Toast.LENGTH_SHORT).show()
                    }
                    syncUi()
                }
            }
            syncUi()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bound = false
            service = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        isLightTheme = getSharedPreferences("theme_prefs", Context.MODE_PRIVATE).getBoolean("is_light", false)
        setTheme(if (isLightTheme) android.R.style.Theme_DeviceDefault_Light_NoActionBar else android.R.style.Theme_DeviceDefault_NoActionBar)
        super.onCreate(savedInstanceState)

        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        buildUi()
        updateHeadphoneStatus()
        audioManager.registerAudioDeviceCallback(audioCallback, uiHandler)

        val i = Intent(this, SoundAmpService::class.java)
        startService(i)
        bindService(i, conn, Context.BIND_AUTO_CREATE)
        uiHandler.post(meterTick)
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(meterTick)
        try { audioManager.unregisterAudioDeviceCallback(audioCallback) } catch (_: Exception) {}
        if (bound) {
            unbindService(conn)
            bound = false
        }
        super.onDestroy()
    }

    private fun isHeadphoneConnected(): Boolean {
        val devs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return devs.any {
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET
        }
    }

    private fun updateHeadphoneStatus() {
        val ok = isHeadphoneConnected()
        if (ok) {
            tvHeadphoneStatus.text = "🎧 হেডফোন যুক্ত আছে (ব্যবহারের জন্য প্রস্তুত)"
            tvHeadphoneStatus.setTextColor(Color.parseColor("#FFFFFF"))
            tvHeadphoneStatus.background = roundBg("#059669", 12)
        } else {
            tvHeadphoneStatus.text = "⚠️ হেডফোন লাগান (স্পিকারে হুইসেল শব্দ হতে পারে)"
            tvHeadphoneStatus.setTextColor(Color.parseColor("#FEF3C7"))
            tvHeadphoneStatus.background = roundBg("#B45309", 12)
        }
    }

    private fun requestStartAmp() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            val perms = if (Build.VERSION.SDK_INT >= 33) {
                arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
            } else {
                arrayOf(Manifest.permission.RECORD_AUDIO)
            }
            requestPermissions(perms, REQ_MIC)
            return
        }
        if (!isHeadphoneConnected()) {
            AlertDialog.Builder(this)
                .setTitle("হেডফোন যুক্ত নেই!")
                .setMessage("হেডফোন ছাড়া চালু করলে স্পিকার ও মাইক্রোফোনের শব্দে তীব্র হুইসেল শব্দ হতে পারে। তবুও কি চালু করবেন?")
                .setPositiveButton("হ্যাঁ, চালু করুন") { _, _ -> service?.startAmplifier() }
                .setNegativeButton("বাতিল", null)
                .show()
        } else {
            service?.startAmplifier()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            requestStartAmp()
        } else {
            Toast.makeText(this, "মাইক্রোফোন অনুমতি প্রয়োজন", Toast.LENGTH_SHORT).show()
        }
    }

    private fun syncUi() {
        val s = service ?: return
        val on = s.isRunning
        btnPower.text = if (on) "⏹ বন্ধ করুন" else "🎧 চালু করুন"
        btnPower.background = roundBg(if (on) "#DC2626" else cGreen(), 24)
        tvStatus.text = if (on) "লাইভ সাউন্ড বুস্ট চলছে (${String.format(Locale.US, "%.1fx", s.gainMultiplier)})" else "বন্ধ আছে — শুরু করতে উপরের বাটন চাপুন"
        tvStatus.setTextColor(Color.parseColor(if (on) cGreen() else cSubText()))

        styleToggle(btnNoise, "নয়েজ ফিল্টার", s.noiseFilterOn)
        styleToggle(btnVoice, "ভয়েস ক্ল্যারিটি", s.voiceBoostOn)
        styleToggle(btnProtect, "কানের সুরক্ষা", s.earProtectOn)

        btnRecord.text = if (s.isRecording) "⏹ সেভ করুন" else "🔴 রেকর্ড"
        btnRecord.background = roundBg(if (s.isRecording) "#DC2626" else cDeep(), 12, cStroke())
        btnRecord.setTextColor(Color.parseColor(if (s.isRecording) "#FFFFFF" else cText()))

        val left = s.sleepSecondsLeft
        if (left > 0) {
            val mins = (left + 59) / 60
            btnSleep.text = "🌙 ${mins}মি."
            btnSleep.background = roundBg("#0284C7", 12)
            btnSleep.setTextColor(Color.WHITE)
        } else {
            btnSleep.text = "🌙 টাইমার"
            btnSleep.background = roundBg(cDeep(), 12, cStroke())
            btnSleep.setTextColor(Color.parseColor(cText()))
        }
    }

    private fun styleToggle(b: Button, label: String, on: Boolean) {
        b.text = if (on) "✅ $label" else "⬜ $label"
        b.background = roundBg(if (on) "#0284C7" else cDeep(), 12, if (on) "#38BDF8" else cStroke())
        b.setTextColor(Color.parseColor(if (on) "#FFFFFF" else cSubText()))
    }

    private fun buildUi() {
        val scroll = ScrollView(this).apply { setBackgroundColor(Color.parseColor(cPage())) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(24), dp(16), dp(20))
        }

        // Top Bar
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        top.addView(makeText("🎧 সাউন্ড বুস্টার", 21f, cText(), bold = true), LinearLayout.LayoutParams(0, -2, 1f))
        val btnTheme = Button(this).apply {
            text = if (isLightTheme) "🌙" else "☀️"
            textSize = 14f
            isAllCaps = false
            setTextColor(Color.parseColor(cText()))
            background = roundBg(cCard(), 10, cStroke())
            minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
            setPadding(dp(10), dp(7), dp(10), dp(7))
            setOnClickListener { toggleTheme() }
        }
        top.addView(btnTheme)
        root.addView(top, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })

        // Headphone Banner
        tvHeadphoneStatus = makeText("", 12.5f, "#FFFFFF", bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        root.addView(tvHeadphoneStatus, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) })

        // Main Power + Meter Card
        val mainCard = cardLayout()
        meterView = SoundMeterView(this)
        mainCard.addView(meterView, LinearLayout.LayoutParams(-1, dp(72)).apply { bottomMargin = dp(14) })

        btnPower = Button(this).apply {
            text = "🎧 চালু করুন"
            textSize = 17f
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            background = roundBg(cGreen(), 24)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            setOnClickListener {
                val s = service ?: return@setOnClickListener
                if (s.isRunning) s.stopAmplifier() else requestStartAmp()
            }
        }
        mainCard.addView(btnPower, LinearLayout.LayoutParams(-1, -2))

        tvStatus = makeText("বন্ধ আছে — শুরু করতে উপরের বাটন চাপুন", 12.5f, cSubText()).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, 0)
        }
        mainCard.addView(tvStatus)
        root.addView(mainCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) })

        // Gain Slider Card
        val gainCard = cardLayout()
        val gainHead = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        gainHead.addView(makeText("🔊 সাউন্ড বুস্ট (Gain)", 14f, cText(), bold = true), LinearLayout.LayoutParams(0, -2, 1f))
        tvGainVal = makeText("2.5x", 15f, cGreen(), bold = true)
        gainHead.addView(tvGainVal)
        gainCard.addView(gainHead)

        seekGain = SeekBar(this).apply {
            max = 70 // 1.0x to 8.0x
            progress = 15 // 2.5x
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val g = 1.0f + (p / 10f)
                    tvGainVal.text = String.format(Locale.US, "%.1fx", g)
                    service?.gainMultiplier = g
                    if (service?.isRunning == true) syncUi()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        gainCard.addView(seekGain, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        gainCard.addView(makeText("দূরের মৃদু শব্দ শুনতে স্লাইডার ডানে বাড়ান", 11.5f, cSubText()).apply {
            setPadding(0, dp(4), 0, 0)
        })
        root.addView(gainCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) })

        // Filters & Features Card
        val featCard = cardLayout()
        featCard.addView(makeText("⚙️ সাউন্ড ফিল্টার ও সুবিধা", 14f, cText(), bold = true))

        btnNoise = smallBtn {
            val s = service ?: return@smallBtn
            s.noiseFilterOn = !s.noiseFilterOn
            syncUi()
        }
        btnVoice = smallBtn {
            val s = service ?: return@smallBtn
            s.voiceBoostOn = !s.voiceBoostOn
            syncUi()
        }
        btnProtect = smallBtn {
            val s = service ?: return@smallBtn
            s.earProtectOn = !s.earProtectOn
            syncUi()
        }

        featCard.addView(btnNoise, lpTop(10))
        featCard.addView(btnVoice, lpTop(8))
        featCard.addView(btnProtect, lpTop(8))

        val extraRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        btnRecord = smallBtn {
            val s = service ?: return@smallBtn
            if (!s.isRunning) {
                Toast.makeText(this, "আগে সাউন্ড বুস্টার চালু করুন", Toast.LENGTH_SHORT).show()
            } else {
                s.toggleRecording()
            }
        }
        btnSleep = smallBtn {
            service?.cycleSleepTimer()
        }
        extraRow.addView(btnRecord, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(8) })
        extraRow.addView(btnSleep, LinearLayout.LayoutParams(0, -2, 1f))
        featCard.addView(extraRow)

        root.addView(featCard)
        scroll.addView(root)
        setContentView(scroll)
    }

    private fun smallBtn(onClick: () -> Unit): Button = Button(this).apply {
        textSize = 13f
        isAllCaps = false
        minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
        setPadding(dp(12), dp(10), dp(12), dp(10))
        setOnClickListener { onClick() }
    }

    private fun cardLayout(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = roundBg(cCard(), 18, cStroke())
        setPadding(dp(14), dp(14), dp(14), dp(14))
    }

    private fun lpTop(v: Int) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(v) }

    private fun makeText(txt: String, size: Float, colorHex: String, bold: Boolean = false): TextView = TextView(this).apply {
        text = txt
        textSize = size
        setTextColor(Color.parseColor(colorHex))
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun roundBg(colorHex: String, radiusDp: Int, strokeHex: String? = null): GradientDrawable = GradientDrawable().apply {
        setColor(Color.parseColor(colorHex))
        cornerRadius = dp(radiusDp).toFloat()
        if (strokeHex != null) setStroke(dp(1), Color.parseColor(strokeHex))
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private inner class SoundMeterView(ctx: Context) : View(ctx) {
        private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val bars = FloatArray(24)
        private var smoothed = 0f

        fun setLevel(lvl: Float) {
            smoothed = smoothed * 0.55f + lvl * 0.45f
            for (i in 0 until bars.size - 1) bars[i] = bars[i + 1]
            bars[bars.size - 1] = smoothed
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val n = bars.size
            val gap = dp(4).toFloat()
            val bw = (w - gap * (n - 1)) / n
            val midY = h / 2f
            for (i in 0 until n) {
                val v = bars[i].coerceIn(0.06f, 1f)
                val bh = v * (h - dp(8))
                barPaint.color = when {
                    v > 0.78f -> Color.parseColor("#EF4444")
                    v > 0.48f -> Color.parseColor("#38BDF8")
                    else -> Color.parseColor("#10B981")
                }
                val x = i * (bw + gap)
                canvas.drawRoundRect(x, midY - bh / 2f, x + bw, midY + bh / 2f, bw / 2f, bw / 2f, barPaint)
            }
        }
    }
}
