package com.alice.companion

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var voiceEngine: AliceVoiceEngine
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var fgSpeechRecognizer: SpeechRecognizer? = null
    private var micSessionActive = false
    private var micSessionEndMs = 0L
    private var bgPausedForFg = false

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        AliceStorage.clearLegacyHistory(this)
        requestNeededPermissions()

        voiceEngine = AliceVoiceEngine(this) { speaking ->
            mainHandler.post {
                webView.evaluateJavascript("window.onNativeSpeakingState($speaking);", null)
                // Auto-resume 5-minute continuous mic once Alice finishes speaking
                if (!speaking && micSessionActive && System.currentTimeMillis() < micSessionEndMs) {
                    scheduleFgMic(350L)
                }
            }
        }

        webView = WebView(this).apply {
            setBackgroundColor(0xFF020813.toInt())
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.allowFileAccess = true
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    pushLiveStatusToWeb()
                }
            }
            webChromeClient = WebChromeClient()
            addJavascriptInterface(AliceBridge(), "AndroidNative")
            loadUrl("file:///android_asset/index.html")
        }
        setContentView(webView)

        AliceVoiceService.uiListener = { sender, text ->
            val s = JSONObject.quote(sender)
            val t = JSONObject.quote(text)
            runOnUiThread {
                webView.evaluateJavascript("window.onNativeConversationEvent($s, $t);", null)
            }
        }
        AliceVoiceService.stateListener = { running ->
            runOnUiThread {
                webView.evaluateJavascript("window.onNativeBgStateChanged($running);", null)
            }
        }
        AliceVoiceService.statusListener = { statusTxt ->
            val q = JSONObject.quote(statusTxt)
            runOnUiThread {
                webView.evaluateJavascript("window.onNativeBgStatusText($q);", null)
            }
        }
        AliceVoiceService.speakingListener = { speaking ->
            runOnUiThread {
                webView.evaluateJavascript("window.onNativeSpeakingState($speaking);", null)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        pushLiveStatusToWeb()
    }

    private fun pushLiveStatusToWeb() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val ignored = pm.isIgnoringBatteryOptimizations(packageName)
            val running = AliceVoiceService.isRunning
            val statusTxt = JSONObject.quote(AliceVoiceService.currentStatusText)
            webView.evaluateJavascript("window.onNativeBatteryStatus($ignored);", null)
            webView.evaluateJavascript("window.onNativeBgStateChanged($running);", null)
            webView.evaluateJavascript("window.onNativeBgStatusText($statusTxt);", null)
        } catch (_: Exception) {}
    }

    private fun requestNeededPermissions() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            permLauncher.launch(needed.toTypedArray())
        }
    }

    override fun onDestroy() {
        stopFgMicInternal(resumeBg = true)
        AliceVoiceService.uiListener = null
        AliceVoiceService.stateListener = null
        AliceVoiceService.statusListener = null
        AliceVoiceService.speakingListener = null
        voiceEngine.shutdown()
        ioScope.cancel()
        super.onDestroy()
    }

    private fun scheduleFgMic(delayMs: Long) {
        mainHandler.removeCallbacks(fgMicRunnable)
        if (!micSessionActive) return
        if (System.currentTimeMillis() >= micSessionEndMs) {
            stopFgMicInternal(resumeBg = true)
            webView.evaluateJavascript("window.onNativeMicSessionEnded();", null)
            return
        }
        if (voiceEngine.isSpeaking) return
        mainHandler.postDelayed(fgMicRunnable, delayMs)
    }

    private val fgMicRunnable = Runnable {
        if (!micSessionActive || voiceEngine.isSpeaking) return@Runnable
        if (System.currentTimeMillis() >= micSessionEndMs) {
            stopFgMicInternal(resumeBg = true)
            webView.evaluateJavascript("window.onNativeMicSessionEnded();", null)
            return@Runnable
        }
        startFgSpeechRecognizer()
    }

    private fun startFgSpeechRecognizer() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return
        try {
            fgSpeechRecognizer?.destroy()
            fgSpeechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}

                    override fun onPartialResults(partialResults: Bundle?) {
                        val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: ""
                        if (partial.isNotEmpty()) {
                            val q = JSONObject.quote(partial)
                            webView.evaluateJavascript("window.onNativePartialSpeech($q);", null)
                        }
                    }

                    override fun onError(error: Int) {
                        val delay = if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) 250L else 1000L
                        scheduleFgMic(delay)
                    }

                    override fun onResults(results: Bundle?) {
                        val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim() ?: ""
                        if (spoken.isNotEmpty()) {
                            val q = JSONObject.quote(spoken)
                            webView.evaluateJavascript("window.onNativeFinalSpeech($q);", null)
                        } else {
                            scheduleFgMic(300L)
                        }
                    }
                })
            }

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "th-TH")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 15000L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 10000L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 5000L)
            }
            fgSpeechRecognizer?.startListening(intent)
        } catch (_: Exception) {
            scheduleFgMic(1200L)
        }
    }

    private fun stopFgMicInternal(resumeBg: Boolean) {
        micSessionActive = false
        mainHandler.removeCallbacks(fgMicRunnable)
        mainHandler.post {
            try {
                fgSpeechRecognizer?.cancel()
                fgSpeechRecognizer?.destroy()
            } catch (_: Exception) {}
            fgSpeechRecognizer = null
        }
        if (resumeBg && bgPausedForFg) {
            bgPausedForFg = false
            if (AliceVoiceService.isRunning) {
                try {
                    startService(Intent(this, AliceVoiceService::class.java).setAction(AliceVoiceService.ACTION_RESUME_FROM_FG))
                } catch (_: Exception) {}
            }
        }
    }

    inner class AliceBridge {

        @JavascriptInterface
        fun saveNativeConfig(configJson: String) {
            AliceStorage.saveConfigJson(this@MainActivity, configJson)
        }

        @JavascriptInterface
        fun getSavedApiKey(): String = AliceStorage.getSavedApiKey(this@MainActivity)

        @JavascriptInterface
        fun isBackgroundServiceRunning(): Boolean = AliceVoiceService.isRunning

        @JavascriptInterface
        fun isIgnoringBatteryOptimizations(): Boolean {
            return try {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                pm.isIgnoringBatteryOptimizations(packageName)
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun getDeviceStatus(): String {
            val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            val bat = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            val ramMb = (mi.availMem / (1024 * 1024)).toInt()
            return JSONObject().put("battery", bat).put("availRamMb", ramMb).toString()
        }

        @JavascriptInterface
        fun startContinuousMicSession(durationSeconds: Int) {
            mainHandler.post {
                if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    requestNeededPermissions()
                    webView.evaluateJavascript("window.onNativeMicSessionEnded();", null)
                    return@post
                }
                if (AliceVoiceService.isRunning && !AliceVoiceService.isPaused) {
                    bgPausedForFg = true
                    startService(Intent(this@MainActivity, AliceVoiceService::class.java).setAction(AliceVoiceService.ACTION_PAUSE_FOR_FG))
                }
                micSessionActive = true
                micSessionEndMs = System.currentTimeMillis() + (durationSeconds.coerceIn(30, 600) * 1000L)
                voiceEngine.stop()
                scheduleFgMic(150L)
            }
        }

        @JavascriptInterface
        fun stopContinuousMicSession() {
            stopFgMicInternal(resumeBg = true)
        }

        @JavascriptInterface
        fun toggleBackgroundService(enable: Boolean) {
            mainHandler.post {
                if (enable) {
                    if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                        requestNeededPermissions()
                        return@post
                    }
                    stopFgMicInternal(resumeBg = false)
                    bgPausedForFg = false
                    val intent = Intent(this@MainActivity, AliceVoiceService::class.java).setAction(AliceVoiceService.ACTION_START)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
                } else {
                    bgPausedForFg = false
                    startService(Intent(this@MainActivity, AliceVoiceService::class.java).setAction(AliceVoiceService.ACTION_STOP))
                }
            }
        }

        @SuppressLint("BatteryLife")
        @JavascriptInterface
        fun requestIgnoreBatteryOptimizations() {
            mainHandler.post {
                try {
                    val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                    if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                            data = Uri.parse("package:$packageName")
                        }
                        startActivity(intent)
                    } else {
                        webView.evaluateJavascript("window.onNativeBatteryStatus(true);", null)
                    }
                } catch (_: Exception) {
                    try { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (_: Exception) {}
                }
            }
        }

        @JavascriptInterface
        fun speak(text: String, rate: Float, pitch: Float) {
            mainHandler.post {
                if (micSessionActive) {
                    mainHandler.removeCallbacks(fgMicRunnable)
                    try { fgSpeechRecognizer?.cancel() } catch (_: Exception) {}
                }
                voiceEngine.speakNatural(text, rate, pitch)
            }
        }

        @JavascriptInterface
        fun stopSpeaking() {
            mainHandler.post {
                voiceEngine.stop()
                if (AliceVoiceService.isRunning) {
                    try {
                        startService(Intent(this@MainActivity, AliceVoiceService::class.java).setAction(AliceVoiceService.ACTION_STOP_SPEAKING))
                    } catch (_: Exception) {}
                }
            }
        }

        @JavascriptInterface
        fun postCompatApi(endpoint: String, apiKey: String, payloadJson: String, callbackId: String) {
            ioScope.launch {
                val (body, err) = AliceAiClient.postJson(endpoint, payloadJson, mapOf("Authorization" to "Bearer ${apiKey.trim()}"))
                val jsRes = if (body != null) JSONObject.quote(body) else "null"
                val jsErr = if (err != null) JSONObject.quote(err) else "null"
                runOnUiThread {
                    webView.evaluateJavascript("window.onNativeApiResult(${JSONObject.quote(callbackId)}, $jsRes, $jsErr);", null)
                }
            }
        }

        @JavascriptInterface
        fun postGeminiApi(apiKey: String, model: String, payloadJson: String, callbackId: String) {
            ioScope.launch {
                val key = apiKey.trim()
                val attempts = listOf(
                    Pair("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent", mapOf("x-goog-api-key" to key)),
                    Pair("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$key", emptyMap())
                )
                var firstErr: String? = null
                for ((url, headers) in attempts) {
                    val (body, err) = AliceAiClient.postJson(url, payloadJson, headers)
                    if (err == null && body != null) {
                        val jsRes = JSONObject.quote(body)
                        runOnUiThread {
                            webView.evaluateJavascript("window.onNativeApiResult(${JSONObject.quote(callbackId)}, $jsRes, null);", null)
                        }
                        return@launch
                    } else if (firstErr == null) {
                        firstErr = err
                    }
                }
                val jsErr = JSONObject.quote(firstErr ?: "เชื่อมต่อไม่สำเร็จ")
                runOnUiThread {
                    webView.evaluateJavascript("window.onNativeApiResult(${JSONObject.quote(callbackId)}, null, $jsErr);", null)
                }
            }
        }
    }
}
