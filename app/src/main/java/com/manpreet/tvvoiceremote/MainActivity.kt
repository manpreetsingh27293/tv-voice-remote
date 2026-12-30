package com.manpreet.tvvoiceremote

import android.Manifest
import android.content.pm.PackageManager
import android.media.*
import android.os.*
import android.speech.tts.TextToSpeech
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.switchmaterial.SwitchMaterial
import dadb.*
import kotlinx.coroutines.*
import java.io.File
import java.util.Locale

class MainActivity : AppCompatActivity() {
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var tts: TextToSpeech? = null
    private var isListening = false
    private var autoTriggered = false
    private lateinit var tvStatus: TextView
    private lateinit var tvLog: TextView
    private lateinit var etTvIp: EditText
    private lateinit var etApiKey: EditText
    private lateinit var swAutoListen: SwitchMaterial

    private val micPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startVoiceCapture() else log("Mic permission denied.")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        tvStatus = findViewById(R.id.tvStatus)
        tvLog = findViewById(R.id.tvLog)
        etTvIp = findViewById(R.id.etTvIp)
        etApiKey = findViewById(R.id.etApiKey)
        swAutoListen = findViewById(R.id.swAutoListen)

        val prefs = getSharedPreferences("tv_prefs", MODE_PRIVATE)
        etTvIp.setText(prefs.getString("tv_ip", "192.168.29.253:5555"))
        etApiKey.setText(prefs.getString("api_key", ""))
        swAutoListen.isChecked = prefs.getBoolean("auto_listen", false)

        tts = TextToSpeech(this) { if (it == TextToSpeech.SUCCESS) tts?.language = Locale.US }
        findViewById<Button>(R.id.btnSave).setOnClickListener {
            prefs.edit().putString("tv_ip", etTvIp.text.toString().trim())
                .putString("api_key", etApiKey.text.toString().trim())
                .putBoolean("auto_listen", swAutoListen.isChecked).apply()
            log("Settings saved."); speak("Settings saved")
        }
        findViewById<Button>(R.id.btnTestAdb).setOnClickListener { testTvConnection() }
        findViewById<Button>(R.id.btnMic).setOnClickListener { checkMicAndRecord() }
    }

    override fun onResume() {
        super.onResume()
        if (swAutoListen.isChecked && !autoTriggered) { autoTriggered = true; checkMicAndRecord() }
    }

    private fun checkMicAndRecord() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startVoiceCapture()
        else micPerm.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun startVoiceCapture() {
        if (isListening) return
        isListening = true
        scope.launch {
            try {
                val audioFile = File(cacheDir, "cmd.m4a").apply { if (exists()) delete() }
                ToneGenerator(AudioManager.STREAM_NOTIFICATION, 85).apply { startTone(ToneGenerator.TONE_PROP_BEEP, 180); delay(220); release() }
                tvStatus.text = "Listening (4s)..."; log("Recording voice...")
                @Suppress("DEPRECATION")
                val rec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(this@MainActivity) else MediaRecorder()
                rec.apply {
                    setAudioSource(MediaRecorder.AudioSource.MIC); setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                    setAudioEncoder(MediaRecorder.AudioEncoder.AAC); setAudioSamplingRate(16000); setAudioEncodingBitRate(32000)
                    setOutputFile(audioFile.absolutePath); prepare(); start()
                }
                delay(4000)
                try { rec.stop() } catch (_: Exception) {}; rec.release()
                val kb = audioFile.length() / 1024
                tvStatus.text = "Captured ${kb} KB"; log("Voice captured (${kb} KB)."); speak("Voice captured")
            } catch (e: Exception) { tvStatus.text = "Mic error"; log("Error: ${e.message}") } finally { isListening = false }
        }
    }

    private fun testTvConnection() {
        val raw = etTvIp.text.toString().trim()
        val host = raw.substringBefore(":"); val port = raw.substringAfter(":", "5555").toIntOrNull() ?: 5555
        tvStatus.text = "Connecting to $host:$port..."
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                try {
                    val kp = AdbKeyPair.read(File(filesDir, "adbkey"), File(filesDir, "adbkey.pub"))
                    Dadb.create(host, port, kp).use { d ->
                        "Connected to ${d.shell("getprop ro.product.model").output.trim()} (${d.shell("pm list packages -3").output.lines().size} apps)"
                    }
                } catch (e: Exception) { "Failed: ${e.javaClass.simpleName} - ${e.message}" }
            }
            tvStatus.text = res; log(res); speak(if (res.startsWith("Connected")) "TV connected" else "Connection failed")
        }
    }

    private fun speak(t: String) { tts?.speak(t, TextToSpeech.QUEUE_FLUSH, null, "tv_tts") }
    private fun log(m: String) { tvLog.text = "$m\n\n${tvLog.text}" }
    override fun onDestroy() { tts?.stop(); tts?.shutdown(); scope.cancel(); super.onDestroy() }
}
