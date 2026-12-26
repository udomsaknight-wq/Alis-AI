package com.alice.companion

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private lateinit var webView: WebView
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val speechLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val spoken = if (result.resultCode == Activity.RESULT_OK) {
            result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull() ?: ""
        } else ""
        val escaped = JSONObject.quote(spoken)
        runOnUiThread {
            webView.evaluateJavascript("window.onNativeSpeechResult($escaped);", null)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tts = TextToSpeech(this, this)

        webView = WebView(this).apply {
            setBackgroundColor(0xFF0F1020.toInt())
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.allowFileAccess = true
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            webViewClient = WebViewClient()
            webChromeClient = WebChromeClient()
            addJavascriptInterface(AliceBridge(), "AndroidNative")
            loadUrl("file:///android_asset/index.html")
        }
        setContentView(webView)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val res = tts?.setLanguage(Locale("th", "TH"))
            if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                tts?.setLanguage(Locale.US)
            }
            ttsReady = true
        }
    }

    override fun onDestroy() {
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }

    inner class AliceBridge {

        @JavascriptInterface
        fun startVoiceRecognition() {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "th-TH")
                putExtra(RecognizerIntent.EXTRA_PROMPT, "พูดคุยกับอลิสได้เลยค่ะ...")
            }
            runOnUiThread {
                try { speechLauncher.launch(intent) } catch (_: Exception) {
                    webView.evaluateJavascript("window.onNativeSpeechResult('');", null)
                }
            }
        }

        @JavascriptInterface
        fun speak(text: String, rate: Float, pitch: Float) {
            if (!ttsReady) return
            tts?.setSpeechRate(rate.coerceIn(0.6f, 1.8f))
            tts?.setPitch(pitch.coerceIn(0.6f, 1.8f))
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "alice_voice")
        }

        @JavascriptInterface
        fun stopSpeaking() {
            tts?.stop()
        }

        @JavascriptInterface
        fun postCompatApi(endpoint: String, apiKey: String, payloadJson: String, callbackId: String) {
            ioScope.launch {
                try {
                    val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        connectTimeout = 20000
                        readTimeout = 30000
                        doOutput = true
                        setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                        setRequestProperty("Authorization", "Bearer ${apiKey.trim()}")
                    }
                    OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(payloadJson) }
                    val code = conn.responseCode
                    val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                    val body = BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
                    conn.disconnect()

                    val jsRes = JSONObject.quote(body)
                    val jsErr = if (code in 200..299) "null" else JSONObject.quote("HTTP $code: ${body.take(180)}")
                    runOnUiThread {
                        webView.evaluateJavascript("window.onNativeApiResult(${JSONObject.quote(callbackId)}, $jsRes, $jsErr);", null)
                    }
                } catch (e: Exception) {
                    val jsErr = JSONObject.quote(e.message ?: "Network Error")
                    runOnUiThread {
                        webView.evaluateJavascript("window.onNativeApiResult(${JSONObject.quote(callbackId)}, null, $jsErr);", null)
                    }
                }
            }
        }

        @JavascriptInterface
        fun postGeminiApi(apiKey: String, model: String, payloadJson: String, callbackId: String) {
            ioScope.launch {
                val key = apiKey.trim()
                val attempts = mutableListOf(
                    Triple("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent", true, "AI Studio Header"),
                    Triple("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$key", false, "AI Studio Query")
                )
                if (key.startsWith("AQ.")) {
                    attempts.add(
                        Triple("https://aiplatform.googleapis.com/v1beta1/publishers/google/models/$model:generateContent?key=$key", false, "Vertex Express")
                    )
                }

                var firstErr: String? = null
                for ((endpoint, useHeader, label) in attempts) {
                    try {
                        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                            requestMethod = "POST"
                            connectTimeout = 20000
                            readTimeout = 30000
                            doOutput = true
                            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                            if (useHeader) setRequestProperty("x-goog-api-key", key)
                        }
                        OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(payloadJson) }
                        val code = conn.responseCode
                        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                        val body = BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
                        conn.disconnect()

                        if (code in 200..299) {
                            val jsRes = JSONObject.quote(body)
                            runOnUiThread {
                                webView.evaluateJavascript("window.onNativeApiResult(${JSONObject.quote(callbackId)}, $jsRes, null);", null)
                            }
                            return@launch
                        } else if (firstErr == null) {
                            firstErr = "[$label] HTTP $code: ${body.take(180)}"
                        }
                    } catch (e: Exception) {
                        if (firstErr == null) firstErr = e.message ?: "Network Error"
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
