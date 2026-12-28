package com.alice.companion

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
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
import org.json.JSONArray
import org.json.JSONObject

class AliceVoiceService : Service() {

    companion object {
        const val CHANNEL_ID = "alice_voice_channel_v2"
        const val NOTIF_ID = 2026
        const val ACTION_START = "com.alice.companion.ACTION_START"
        const val ACTION_STOP = "com.alice.companion.ACTION_STOP"
        const val ACTION_TOGGLE_PAUSE = "com.alice.companion.ACTION_TOGGLE_PAUSE"
        const val ACTION_PAUSE_FOR_FG = "com.alice.companion.ACTION_PAUSE_FOR_FG"
        const val ACTION_RESUME_FROM_FG = "com.alice.companion.ACTION_RESUME_FROM_FG"
        const val ACTION_STOP_SPEAKING = "com.alice.companion.ACTION_STOP_SPEAKING"

        @Volatile var isRunning: Boolean = false
        @Volatile var isPaused: Boolean = false
        @Volatile var currentStatusText: String = "โหมดจอดับปิดอยู่"
        var uiListener: ((sender: String, text: String) -> Unit)? = null
        var stateListener: ((running: Boolean) -> Unit)? = null
        var statusListener: ((text: String) -> Unit)? = null
        var speakingListener: ((speaking: Boolean) -> Unit)? = null
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var speechRecognizer: SpeechRecognizer? = null
    private var voiceEngine: AliceVoiceEngine? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private var isProcessingAi = false
    private var isPausedByFg = false
    private var awakeUntilMs = 0L
    private var lastCallbackMs = 0L
    private var isListeningActive = false
    private var consecutiveErrors = 0

    // RAM-only short context (no persistent chat history on disk)
    private val shortContext = mutableListOf<Pair<String, String>>()

    private val wakeRegex = Regex("(เฮ้\\s*)?(อลิส|อลิซ|อาลิส|alice|alis)", RegexOption.IGNORE_CASE)
    private val stopRegex = Regex(
        "^(อลิส\\s*|อลิซ\\s*)?(หยุด|หยุดพูด|หยุดเล่า|พอแล้ว|พอแค่นี้|เงียบ|เงียบก่อน|เลิกพูด|ปิดเสียง|stop|quiet|shut up)(\\s*ได้แล้ว|\\s*ครับ|\\s*ค่ะ|\\s*นะ)?$",
        RegexOption.IGNORE_CASE
    )
    private val stopContainsRegex = Regex("(หยุดพูด|หยุดเล่า|พอแล้ว|เงียบก่อน|อลิสหยุด|stop speaking)", RegexOption.IGNORE_CASE)

    override fun onCreate() {
        super.onCreate()
        AliceStorage.clearLegacyHistory(this)
        createNotificationChannel()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Alice::VoiceWakeLock").apply {
            setReferenceCounted(false)
        }
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(mode, "Alice::VoiceWifiLock").apply {
                setReferenceCounted(false)
            }
        } catch (_: Exception) {}

        voiceEngine = AliceVoiceEngine(this) { speaking ->
            mainHandler.post {
                speakingListener?.invoke(speaking)
                updateNotification()
                if (speaking) {
                    emitStatus("กำลังพูด... (พูด 'หยุด' หรือกดหยุดได้)")
                    // Keep barge-in listener paused briefly or start cleanly after short delay
                    stopListeningNow()
                    if (isRunning && !isPaused && !isPausedByFg) {
                        scheduleListen(650L)
                    }
                } else {
                    if (isRunning && !isPaused && !isPausedByFg && !isProcessingAi) {
                        emitStatus("พร้อมฟังคำปลุก 'อลิส' ต่อเนื่อง")
                        scheduleListen(350L)
                    }
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopServiceCleanly()
                return START_NOT_STICKY
            }
            ACTION_STOP_SPEAKING -> {
                voiceEngine?.stop()
                awakeUntilMs = System.currentTimeMillis() + 20_000L
                emitStatus("หยุดพูดแล้ว — พร้อมฟังต่อค่ะ")
                updateNotification()
                if (isRunning && !isPaused && !isPausedByFg) {
                    scheduleListen(300L)
                }
                return START_STICKY
            }
            ACTION_TOGGLE_PAUSE -> {
                isPaused = !isPaused
                if (!isPaused) isPausedByFg = false
                updateNotification()
                if (isPaused) {
                    stopListeningNow()
                    voiceEngine?.stop()
                    emitStatus("พักรับเสียงชั่วคราว")
                } else {
                    emitStatus("กลับมาฟังคำปลุก 'อลิส' แล้ว")
                    scheduleListen(250L)
                }
                return START_STICKY
            }
            ACTION_PAUSE_FOR_FG -> {
                isPausedByFg = true
                stopListeningNow()
                voiceEngine?.stop()
                emitStatus("พักชั่วคราวระหว่างใช้ไมค์หน้าแอป")
                updateNotification()
                return START_STICKY
            }
            ACTION_RESUME_FROM_FG -> {
                if (isPausedByFg) {
                    isPausedByFg = false
                    if (isRunning && !isPaused) {
                        emitStatus("กลับมาฟังคำปลุก 'อลิส' อัตโนมัติแล้ว")
                        updateNotification()
                        scheduleListen(350L)
                    }
                }
                return START_STICKY
            }
            else -> {
                isRunning = true
                isPaused = false
                isPausedByFg = false
                consecutiveErrors = 0
                acquireLocks()

                val notif = buildNotification()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                } else {
                    startForeground(NOTIF_ID, notif)
                }
                stateListener?.invoke(true)
                emitStatus("กำลังเปิดระบบฟังตอนจอดับ...")
                lastCallbackMs = System.currentTimeMillis()
                startWatchdog()
                scheduleListen(350L)
                return START_STICKY
            }
        }
    }

    private fun acquireLocks() {
        try {
            if (wakeLock?.isHeld == false) wakeLock?.acquire(6 * 60 * 60 * 1000L)
        } catch (_: Exception) {}
        try {
            if (wifiLock?.isHeld == false) wifiLock?.acquire()
        } catch (_: Exception) {}
    }

    private fun releaseLocks() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Exception) {}
    }

    private fun emitStatus(text: String) {
        currentStatusText = text
        mainHandler.post { statusListener?.invoke(text) }
    }

    private fun stopServiceCleanly() {
        isRunning = false
        isPaused = false
        isPausedByFg = false
        mainHandler.removeCallbacks(watchdogRunnable)
        stopListeningNow()
        voiceEngine?.stop()
        releaseLocks()
        emitStatus("โหมดจอดับปิดอยู่")
        stateListener?.invoke(false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        isRunning = false
        mainHandler.removeCallbacks(watchdogRunnable)
        stopListeningNow()
        voiceEngine?.shutdown()
        ioScope.cancel()
        releaseLocks()
        emitStatus("โหมดจอดับปิดอยู่")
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
        val stopSpeakIntent = PendingIntent.getService(
            this, 3, Intent(this, AliceVoiceService::class.java).setAction(ACTION_STOP_SPEAKING),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val speakingNow = voiceEngine?.isSpeaking == true
        val statusLine = when {
            speakingNow -> "กำลังพูด — กด 'หยุดพูด' หรือพูดว่า 'หยุด' ได้"
            isPausedByFg -> "พักชั่วคราว (ใช้ไมค์หน้าแอปอยู่)"
            isPaused -> "หยุดรับเสียงชั่วคราว — แตะ 'คุยต่อ' เพื่อเริ่ม"
            cfg.bgMode == "wakeword" -> "รอฟังคำปลุก \"อลิส\" (จอดับก็เรียกได้)"
            else -> "กำลังฟังต่อเนื่อง — พูดคุยกับอลิสได้เลย"
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_alice_mic)
            .setContentTitle("อลิส (Alice AI)")
            .setContentText(statusLine)
            .setOngoing(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(openIntent)

        if (speakingNow) {
            builder.addAction(R.drawable.ic_alice_mic, "หยุดพูด", stopSpeakIntent)
        } else {
            builder.addAction(R.drawable.ic_alice_mic, if (isPaused) "คุยต่อ" else "หยุดชั่วคราว", toggleIntent)
        }
        builder.addAction(R.drawable.ic_alice_mic, "ปิดโหมดจอดับ", stopIntent)
        return builder.build()
    }

    private fun updateNotification() {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIF_ID, buildNotification())
        } catch (_: Exception) {}
    }

    private fun startWatchdog() {
        mainHandler.removeCallbacks(watchdogRunnable)
        mainHandler.postDelayed(watchdogRunnable, 15_000L)
    }

    private val watchdogRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) return
            try {
                acquireLocks()
                val idleMs = System.currentTimeMillis() - lastCallbackMs
                if (!isPaused && !isPausedByFg && !isProcessingAi && idleMs > 22_000L) {
                    emitStatus("รีสตาร์ทไมค์จอดับอัตโนมัติ...")
                    stopListeningNow()
                    scheduleListen(400L)
                }
            } catch (_: Exception) {}
            mainHandler.postDelayed(this, 15_000L)
        }
    }

    private fun scheduleListen(delayMs: Long) {
        mainHandler.removeCallbacks(listenRunnable)
        if (!isRunning || isPaused || isPausedByFg || isProcessingAi) return
        mainHandler.postDelayed(listenRunnable, delayMs)
    }

    private val listenRunnable = Runnable {
        if (!isRunning || isPaused || isPausedByFg || isProcessingAi) return@Runnable
        startListeningOnMain()
    }

    private fun stopListeningNow() {
        isListeningActive = false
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
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            emitStatus("ไม่พบระบบรู้จำเสียงบนเครื่องนี้")
            return
        }
        try {
            isListeningActive = false
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
            speechRecognizer = null

            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        lastCallbackMs = System.currentTimeMillis()
                        isListeningActive = true
                        consecutiveErrors = 0
                        if (voiceEngine?.isSpeaking == false && !isProcessingAi) {
                            val cfg = AliceStorage.loadConfig(this@AliceVoiceService)
                            val modeLabel = if (cfg.bgMode == "wakeword" && System.currentTimeMillis() > awakeUntilMs) {
                                "รอฟังคำปลุก 'อลิส'..."
                            } else {
                                "กำลังฟังคุณพูด..."
                            }
                            emitStatus(modeLabel)
                        }
                    }

                    override fun onBeginningOfSpeech() {
                        lastCallbackMs = System.currentTimeMillis()
                    }

                    override fun onRmsChanged(rmsdB: Float) {
                        lastCallbackMs = System.currentTimeMillis()
                    }

                    override fun onBufferReceived(buffer: ByteArray?) {}

                    override fun onEndOfSpeech() {
                        lastCallbackMs = System.currentTimeMillis()
                        isListeningActive = false
                    }

                    override fun onEvent(eventType: Int, params: Bundle?) {}

                    override fun onPartialResults(partialResults: Bundle?) {
                        lastCallbackMs = System.currentTimeMillis()
                        val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim() ?: ""
                        if (partial.isNotEmpty() && voiceEngine?.isSpeaking == true) {
                            if (isStopCommand(partial)) {
                                voiceEngine?.stop()
                                awakeUntilMs = System.currentTimeMillis() + 20_000L
                                emitStatus("หยุดพูดตามคำสั่งแล้วค่ะ")
                                scheduleListen(400L)
                            }
                        }
                    }

                    override fun onError(error: Int) {
                        lastCallbackMs = System.currentTimeMillis()
                        isListeningActive = false
                        consecutiveErrors += 1
                        val backoff = when (error) {
                            SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                                consecutiveErrors = 0
                                350L
                            }
                            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> 1800L
                            SpeechRecognizer.ERROR_AUDIO -> 2000L
                            SpeechRecognizer.ERROR_CLIENT -> 1500L
                            else -> minOf(3500L, 900L + (consecutiveErrors * 300L))
                        }
                        scheduleListen(backoff)
                    }

                    override fun onResults(results: Bundle?) {
                        lastCallbackMs = System.currentTimeMillis()
                        isListeningActive = false
                        consecutiveErrors = 0
                        val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim() ?: ""
                        if (spoken.isNotEmpty()) {
                            handleSpokenText(spoken)
                        } else {
                            scheduleListen(350L)
                        }
                    }
                })
            }

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "th-TH")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 7000L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 4500L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1500L)
            }
            speechRecognizer?.startListening(intent)
        } catch (_: Exception) {
            isListeningActive = false
            scheduleListen(1800L)
        }
    }

    private fun isStopCommand(raw: String): Boolean {
        val clean = raw.trim().lowercase()
        if (clean.isEmpty() || clean.length > 28) return false
        return stopRegex.matches(clean) || stopContainsRegex.containsMatchIn(clean)
    }

    private fun buildShortContextJson(): String {
        val arr = JSONArray()
        for ((sender, txt) in shortContext) {
            arr.put(JSONObject().put("sender", sender).put("text", txt))
        }
        return arr.toString()
    }

    private fun pushShortContext(sender: String, text: String) {
        shortContext.add(Pair(sender, text))
        while (shortContext.size > 6) {
            shortContext.removeAt(0)
        }
    }

    private fun handleSpokenText(raw: String) {
        val cfg = AliceStorage.loadConfig(this)

        // Immediate voice barge-in stop while Alice is speaking
        if (isStopCommand(raw)) {
            if (voiceEngine?.isSpeaking == true) {
                voiceEngine?.stop()
                awakeUntilMs = System.currentTimeMillis() + 20_000L
                emitStatus("หยุดพูดตามคำสั่งแล้วค่ะ")
            }
            scheduleListen(350L)
            return
        }

        // Ignore echo while Alice is still speaking non-stop commands
        if (voiceEngine?.isSpeaking == true) {
            scheduleListen(500L)
            return
        }

        val lower = raw.lowercase()
        val hasWakeWord = wakeRegex.containsMatchIn(lower)

        var query = raw
        if (cfg.bgMode == "wakeword" && System.currentTimeMillis() > awakeUntilMs) {
            if (!hasWakeWord) {
                scheduleListen(350L)
                return
            }
            query = raw.replace(wakeRegex, "").trim()
            if (query.isEmpty()) {
                awakeUntilMs = System.currentTimeMillis() + 30_000L
                emitStatus("อลิสตื่นแล้ว — พูดต่อได้เลยค่ะ")
                voiceEngine?.speakNatural("ขา ว่าไงคะ", cfg.rate, cfg.pitch)
                return
            }
        } else if (hasWakeWord) {
            val stripped = raw.replace(wakeRegex, "").trim()
            if (stripped.isNotEmpty()) query = stripped
        }

        awakeUntilMs = System.currentTimeMillis() + 35_000L
        isProcessingAi = true
        emitStatus("กำลังคิดคำตอบ...")
        pushShortContext("user", query)
        mainHandler.post { uiListener?.invoke("user", query) }

        val ctxJson = buildShortContextJson()
        ioScope.launch {
            val (reply, err) = AliceAiClient.askAlice(cfg, ctxJson, query)
            val finalReply = reply ?: "ขอโทษนะคะ อลิสยังเชื่อมต่อไม่ได้ชั่วคราวค่ะ ${err ?: ""}"
            mainHandler.post {
                pushShortContext("alice", finalReply)
                uiListener?.invoke("alice", finalReply)
                isProcessingAi = false
                if (cfg.voiceOn) {
                    voiceEngine?.speakNatural(finalReply, cfg.rate, cfg.pitch)
                } else {
                    emitStatus("พร้อมฟังต่อเนื่อง...")
                    scheduleListen(400L)
                }
            }
        }
    }
}
