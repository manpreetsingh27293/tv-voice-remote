package com.manpreet.tvvoiceremote

import android.annotation.SuppressLint
import android.app.*
import android.content.*
import android.media.*
import android.os.*
import kotlin.math.sqrt

class ScreenOffWakeService : Service() {
    private lateinit var pm: PowerManager
    private lateinit var partialLock: PowerManager.WakeLock
    @Volatile private var listening = false
    private var worker: Thread? = null

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> startListeningLoop()
                Intent.ACTION_SCREEN_ON -> stopListeningLoop()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        pm = getSystemService(POWER_SERVICE) as PowerManager
        partialLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tvremote:screenoff_mic")
        val ch = NotificationChannel("wake_mic", "Screen-Off Voice Wake", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        val notif = Notification.Builder(this, "wake_mic")
            .setContentTitle("Screen-Off Voice Wake")
            .setContentText("Idle while screen is on; listens when screen is off")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .build()
        startForeground(101, notif)
        val f = IntentFilter().apply { addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) registerReceiver(screenReceiver, f, Context.RECEIVER_NOT_EXPORTED) else registerReceiver(screenReceiver, f)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!pm.isInteractive) startListeningLoop() else stopListeningLoop()
        return START_STICKY
    }

    @SuppressLint("MissingPermission")
    private fun startListeningLoop() {
        if (listening) return
        listening = true
        if (!partialLock.isHeld) partialLock.acquire(4 * 60 * 60 * 1000L)
        worker = Thread {
            val rate = 16000
            val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = AudioRecord(MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 2)
            val buf = ShortArray(1600)
            try {
                Thread.sleep(600)
                if (!listening) return@Thread
                rec.startRecording()
                var loudFrames = 0
                while (listening) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n > 0) {
                        var sum = 0.0
                        for (i in 0 until n) sum += buf[i] * buf[i]
                        if (sqrt(sum / n) > 1800.0) {
                            if (++loudFrames >= 3) {
                                listening = false
                                rec.stop(); rec.release()
                                wakeGemini()
                                return@Thread
                            }
                        } else loudFrames = 0
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) rec.stop() } catch (_: Exception) {}
                try { rec.release() } catch (_: Exception) {}
            }
        }.apply { start() }
    }

    private fun stopListeningLoop() {
        listening = false
        if (partialLock.isHeld) partialLock.release()
    }

    private fun wakeGemini() {
        @Suppress("DEPRECATION")
        val sLock = pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "tvremote:wake")
        sLock.acquire(5000L)
        startActivity(Intent(Intent.ACTION_VOICE_COMMAND).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    override fun onDestroy() {
        stopListeningLoop()
        try { unregisterReceiver(screenReceiver) } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onBind(intent: Intent?) = null
}
