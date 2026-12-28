package com.alice.companion

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class AliceVoiceService : Service() {

    companion object {
        const val CHANNEL_ID = "alice_voice_channel_v2"
        const val NOTIF_ID = 2026
        const val ACTION_START = "com.alice.companion.ACTION_START"
        const val ACTION_STOP = "com.alice.companion.ACTION_STOP"
        const val ACTION_TOGGLE_PAUSE = "com.alice.companion.ACTION_TOGGLE_PAUSE"

        @Volatile var isRunning: Boolean = false
        @Volatile var isPaused: Boolean = false
        var uiListener: ((sender: String, text: String) -> Unit)? = null
        var stateListener: ((running: Boolean) -> Unit)? = null
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var speechRecognizer: SpeechRecognizer? = null
    private var voiceEngine: AliceVoiceEngine? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var isProcessingAi = false
    private var awakeUntilMs = 0L

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Alice::VoiceWakeLock").apply {
            setReferenceCounted(false)
        }
        voiceEngine = AliceVoiceEngine(this) { speaking ->
            if (!speaking && isRunning && !isPaused && !isProcessingAi) {
                scheduleListen(450L)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopServiceCleanly()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_PAUSE -> {
                isPaused = !isPaused
                updateNotification()
                if (isPaused) {
                    stopListeningNow()
                    voiceEngine?.stop()
                } else {
                    scheduleListen(300L)
                }
                return START_STICKY
            }
            else -> {
                isRunning = true
                isPaused = false
                try {
                    if (wakeLock?.isHeld == false) wakeLock?.acquire(60 * 60 * 1000L)
                } catch (_: Exception) {}

                val notif = buildNotification()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                } else {
                    startForeground(NOTIF_ID, notif)
                }
                stateListener?.invoke(true)
                scheduleListen(400L)
                return START_STICKY
            }
        }
    }

    private fun stopServiceCleanly() {
        isRunning = false
        isPaused = false
        stopListeningNow()
        voiceEngine?.stop()
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        stateListener?.invoke(false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        isRunning = false
        stopListeningNow()
        voiceEngine?.shutdown()
        ioScope.cancel()
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        stateListener?.invoke(false)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "อลิส — โหมดสนทนาตอนจอดับ",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "ควบคุมการรับฟังเสียงของอลิสขณะหน้าจอล็อค"
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(): Notification {
        val cfg = AliceStorage.loadConfig(this)
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val toggleIntent = PendingIntent.getService(
            this, 1, Intent(this, AliceVoiceService::class.java).setAction(ACTION_TOGGLE_PAUSE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this, 2, Intent(this, AliceVoiceService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val statusLine = when {
            isPaused -> "หยุดรับเสียงชั่วคราว — แตะ 'คุยต่อ' เพื่อเริ่ม"
            cfg.bgMode == "wakeword" -> "รอฟังคำปลุก \"อลิส\" (จอดับก็เรียกได้)"
            else -> "กำลังฟังต่อเนื่อง — พูดคุยกับอลิสได้เลย"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_alice_mic)
            .setContentTitle("อลิส (Alice AI)")
            .setContentText(statusLine)
            .setOngoing(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(openIntent)
            .addAction(R.drawable.ic_alice_mic, if (isPaused) "คุยต่อ" else "หยุดชั่วคราว", toggleIntent)
            .addAction(R.drawable.ic_alice_mic, "ปิดโหมดจอดับ", stopIntent)
            .build()
    }

    private fun updateNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification())
    }

    private fun scheduleListen(delayMs: Long) {
        mainHandler.removeCallbacks(listenRunnable)
        if (!isRunning || isPaused || isProcessingAi || (voiceEngine?.isSpeaking == true)) return
        mainHandler.postDelayed(listenRunnable, delayMs)
    }

    private val listenRunnable = Runnable {
        if (!isRunning || isPaused || isProcessingAi || (voiceEngine?.isSpeaking == true)) return@Runnable
        startListeningOnMain()
    }

    private fun stopListeningNow() {
        mainHandler.removeCallbacks(listenRunnable)
        mainHandler.post {
            try {
                speechRecognizer?.cancel()
                speechRecognizer?.destroy()
            } catch (_: Exception) {}
            speechRecognizer = null
        }
    }

    private fun startListeningOnMain() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return
        try {
            speechRecognizer?.destroy()
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onPartialResults(partialResults: Bundle?) {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}

                    override fun onError(error: Int) {
                        val backoff = if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) 400L else 1400L
                        scheduleListen(backoff)
                    }

                    override fun onResults(results: Bundle?) {
                        val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim() ?: ""
                        if (spoken.isNotEmpty()) {
                            handleSpokenText(spoken)
                        } else {
                            scheduleListen(400L)
                        }
                    }
                })
            }

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "th-TH")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 8000L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 5000L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 2000L)
            }
            speechRecognizer?.startListening(intent)
        } catch (_: Exception) {
            scheduleListen(1800L)
        }
    }

    private fun handleSpokenText(raw: String) {
        val cfg = AliceStorage.loadConfig(this)
        val lower = raw.lowercase()
        val wakeRegex = Regex("(เฮ้\\s*)?(อลิส|อลิซ|อาลิส|alice)", RegexOption.IGNORE_CASE)
        val hasWakeWord = wakeRegex.containsMatchIn(lower)

        var query = raw
        if (cfg.bgMode == "wakeword" && System.currentTimeMillis() > awakeUntilMs) {
            if (!hasWakeWord) {
                scheduleListen(350L)
                return
            }
            query = raw.replace(wakeRegex, "").trim()
            if (query.isEmpty()) {
                // User just called "อลิส" -> reply warmly and stay awake for 25 seconds
                awakeUntilMs = System.currentTimeMillis() + 25_000L
                voiceEngine?.speakNatural("ขา ว่าไงคะ", cfg.rate, cfg.pitch)
                return
            }
        } else if (hasWakeWord) {
            val stripped = raw.replace(wakeRegex, "").trim()
            if (stripped.isNotEmpty()) query = stripped
        }

        // Keep awake window open for natural back-and-forth follow-up
        awakeUntilMs = System.currentTimeMillis() + 30_000L
        isProcessingAi = true
        AliceStorage.appendHistory(this, "user", query)
        mainHandler.post { uiListener?.invoke("user", query) }

        ioScope.launch {
            val history = AliceStorage.getHistoryJson(this@AliceVoiceService)
            val (reply, err) = AliceAiClient.askAlice(cfg, history, query)
            val finalReply = reply ?: "ขอโทษนะคะ อลิสยังเชื่อมต่อไม่ได้ชั่วคราวค่ะ ${err ?: ""}"
            AliceStorage.appendHistory(this@AliceVoiceService, "alice", finalReply)
            mainHandler.post {
                uiListener?.invoke("alice", finalReply)
                isProcessingAi = false
                if (cfg.voiceOn) {
                    voiceEngine?.speakNatural(finalReply, cfg.rate, cfg.pitch)
                } else {
                    scheduleListen(450L)
                }
            }
        }
    }
}
