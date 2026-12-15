package com.joy.soundamp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Binder
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.math.tanh

class SoundAmpService : Service() {

    companion object {
        const val ACTION_STOP = "com.joy.soundamp.STOP"
        private const val CHANNEL_ID = "soundamp_ch"
        private const val NOTIF_ID = 3091
        private const val SAMPLE_RATE = 22050
    }

    inner class LocalBinder : Binder() {
        fun getService(): SoundAmpService = this@SoundAmpService
    }

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile var isRunning = false
        private set
    @Volatile var gainMultiplier = 2.5f
    @Volatile var noiseFilterOn = true
    @Volatile var voiceBoostOn = true
    @Volatile var earProtectOn = true
    @Volatile var isRecording = false
        private set

    @Volatile var currentLevel = 0f
        private set
    var sleepSecondsLeft = 0
        private set

    var onStateChanged: (() -> Unit)? = null
    var onRecordingSaved: ((String?) -> Unit)? = null

    private var workerThread: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var pcmTmpFile: File? = null
    private var pcmOutStream: FileOutputStream? = null
    private var recordedBytes = 0L

    private val sleepTick = object : Runnable {
        override fun run() {
            if (sleepSecondsLeft > 0) {
                sleepSecondsLeft--
                if (sleepSecondsLeft <= 0) {
                    sleepSecondsLeft = 0
                    stopAmplifier()
                } else {
                    onStateChanged?.invoke()
                    mainHandler.postDelayed(this, 1000L)
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopAmplifier()
            stopSelf()
        }
        return START_NOT_STICKY
    }

    fun startAmplifier() {
        if (isRunning) return
        isRunning = true
        acquireWakeLock()
        showForegroundNotif()

        workerThread = Thread {
            runAudioLoop()
        }.apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
        mainHandler.post { onStateChanged?.invoke() }
    }

    fun stopAmplifier() {
        if (!isRunning) return
        isRunning = false
        stopRecordingInternal()
        cancelSleepTimer()
        try { workerThread?.join(500) } catch (_: Exception) {}
        workerThread = null
        currentLevel = 0f
        releaseWakeLock()
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        mainHandler.post { onStateChanged?.invoke() }
    }

    fun toggleRecording() {
        if (!isRunning) return
        if (isRecording) {
            stopRecordingInternal()
        } else {
            try {
                val f = File(cacheDir, "amp_rec_${System.currentTimeMillis()}.pcm")
                pcmTmpFile = f
                pcmOutStream = FileOutputStream(f)
                recordedBytes = 0L
                isRecording = true
            } catch (_: Exception) {
                isRecording = false
            }
        }
        mainHandler.post { onStateChanged?.invoke() }
    }

    private fun stopRecordingInternal() {
        if (!isRecording) return
        isRecording = false
        val f = pcmTmpFile
        val bytesLen = recordedBytes
        try { pcmOutStream?.flush() } catch (_: Exception) {}
        try { pcmOutStream?.close() } catch (_: Exception) {}
        pcmOutStream = null
        pcmTmpFile = null

        if (f != null && f.exists() && bytesLen > 2048L) {
            Thread {
                val savedName = saveWavToMusic(f, bytesLen)
                f.delete()
                mainHandler.post { onRecordingSaved?.invoke(savedName) }
            }.start()
        } else {
            f?.delete()
        }
    }

    private fun saveWavToMusic(pcmFile: File, pcmLen: Long): String? {
        return try {
            val fileName = "SoundAmp_${System.currentTimeMillis() % 100000}.wav"
            val cv = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Audio.Media.TITLE, fileName.substringBeforeLast("."))
                put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav")
                put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC)
                put(MediaStore.Audio.Media.IS_MUSIC, 1)
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }
            val cr = contentResolver
            val uri = cr.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, cv) ?: return null
            cr.openOutputStream(uri)?.use { out ->
                writeWavHeader(out, pcmLen, SAMPLE_RATE, 1)
                pcmFile.inputStream().use { inp -> inp.copyTo(out) }
            }
            cr.update(uri, ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }, null, null)
            fileName
        } catch (_: Exception) {
            null
        }
    }

    private fun writeWavHeader(out: OutputStream, pcmLen: Long, sampleRate: Int, channels: Int) {
        val hdr = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        hdr.put("RIFF".toByteArray())
        hdr.putInt((pcmLen + 36).toInt())
        hdr.put("WAVE".toByteArray())
        hdr.put("fmt ".toByteArray())
        hdr.putInt(16)
        hdr.putShort(1.toShort())
        hdr.putShort(channels.toShort())
        hdr.putInt(sampleRate)
        hdr.putInt(sampleRate * channels * 2)
        hdr.putShort((channels * 2).toShort())
        hdr.putShort(16.toShort())
        hdr.put("data".toByteArray())
        hdr.putInt(pcmLen.toInt())
        out.write(hdr.array())
    }

    fun cycleSleepTimer() {
        mainHandler.removeCallbacks(sleepTick)
        sleepSecondsLeft = when {
            sleepSecondsLeft <= 0 -> 15 * 60
            sleepSecondsLeft <= 15 * 60 -> 30 * 60
            sleepSecondsLeft <= 30 * 60 -> 60 * 60
            else -> 0
        }
        if (sleepSecondsLeft > 0) mainHandler.postDelayed(sleepTick, 1000L)
        onStateChanged?.invoke()
    }

    fun cancelSleepTimer() {
        mainHandler.removeCallbacks(sleepTick)
        sleepSecondsLeft = 0
    }

    private fun runAudioLoop() {
        val minRec = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(1024)
        val minPlay = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(1024)

        val bufShorts = (minRec / 2).coerceAtLeast(512).coerceAtMost(2048)
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minRec * 2
            )
        } catch (_: Exception) {
            isRunning = false
            mainHandler.post { onStateChanged?.invoke() }
            return
        }

        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minPlay * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (_: Exception) {
            rec.release()
            isRunning = false
            mainHandler.post { onStateChanged?.invoke() }
            return
        }

        if (rec.state != AudioRecord.STATE_INITIALIZED || track.state != AudioTrack.STATE_INITIALIZED) {
            try { rec.release() } catch (_: Exception) {}
            try { track.release() } catch (_: Exception) {}
            isRunning = false
            mainHandler.post { onStateChanged?.invoke() }
            return
        }

        val samples = ShortArray(bufShorts)
        val byteBuf = ByteArray(bufShorts * 2)
        var prevIn = 0f
        var prevHp = 0f
        var prevVoice = 0f

        try {
            rec.startRecording()
            track.play()

            while (isRunning) {
                val read = rec.read(samples, 0, bufShorts)
                if (read <= 0) continue

                val gain = gainMultiplier
                val doNoise = noiseFilterOn
                val doVoice = voiceBoostOn
                val doProtect = earProtectOn

                var sumSq = 0.0
                for (i in 0 until read) {
                    var x = samples[i].toFloat()

                    // 1. High-pass filter (~160Hz) to remove wind/hum rumble
                    if (doNoise) {
                        val hp = 0.94f * (prevHp + x - prevIn)
                        prevIn = x
                        prevHp = hp
                        x = hp
                        // Soft noise gate for very faint mic hiss
                        if (abs(x) < 110f) x *= 0.25f
                    } else {
                        prevIn = x
                    }

                    // 2. Voice presence emphasis
                    if (doVoice) {
                        val diff = x - prevVoice
                        prevVoice = x
                        x += diff * 0.35f
                    }

                    // 3. Apply Gain
                    x *= gain

                    // 4. Ear protection soft-knee limiter
                    if (doProtect) {
                        val norm = x / 28000f
                        x = (tanh(norm.toDouble()) * 28000.0).toFloat()
                    } else {
                        if (x > 32767f) x = 32767f
                        if (x < -32768f) x = -32768f
                    }

                    val outShort = x.toInt().toShort()
                    samples[i] = outShort
                    sumSq += (outShort * outShort).toDouble()
                }

                val rms = sqrt(sumSq / read).toFloat()
                currentLevel = (rms / 14000f).coerceIn(0f, 1f)

                track.write(samples, 0, read)

                if (isRecording) {
                    val stream = pcmOutStream
                    if (stream != null) {
                        for (i in 0 until read) {
                            val v = samples[i].toInt()
                            byteBuf[i * 2] = (v and 0xFF).toByte()
                            byteBuf[i * 2 + 1] = ((v ushr 8) and 0xFF).toByte()
                        }
                        try {
                            stream.write(byteBuf, 0, read * 2)
                            recordedBytes += (read * 2)
                        } catch (_: Exception) {}
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            try { rec.stop() } catch (_: Exception) {}
            try { rec.release() } catch (_: Exception) {}
            try { track.stop() } catch (_: Exception) {}
            try { track.release() } catch (_: Exception) {}
        }
    }

    private fun showForegroundNotif() {
        val mgr = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(CHANNEL_ID, "SoundAmp Active", NotificationManager.IMPORTANCE_LOW)
        mgr.createNotificationChannel(ch)

        val openPi = PendingIntent.getActivity(
            this, 1,
            Intent(this, MainActivity::class.java).apply { flags = Intent.FLAG_ACTIVITY_SINGLE_TOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPi = PendingIntent.getService(
            this, 2,
            Intent(this, SoundAmpService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("সাউন্ড অ্যাম্প্লিফায়ার চালু আছে")
            .setContentText("বন্ধ করতে ট্যাপ করুন")
            .setContentIntent(openPi)
            .addAction(Notification.Action.Builder(null, "বন্ধ করুন", stopPi).build())
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= 30) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SoundAmp::MicLock").apply {
                acquire(60 * 60 * 1000L)
            }
        } catch (_: Exception) {}
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {}
        wakeLock = null
    }

    override fun onDestroy() {
        stopAmplifier()
        super.onDestroy()
    }
}
