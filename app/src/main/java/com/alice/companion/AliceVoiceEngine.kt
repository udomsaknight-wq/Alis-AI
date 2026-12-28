package com.alice.companion

import android.content.Context
import android.media.AudioAttributes
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import java.util.Locale
import java.util.UUID

class AliceVoiceEngine(
    context: Context,
    private val onStateChanged: (speaking: Boolean) -> Unit
) : TextToSpeech.OnInitListener {

    private var tts: TextToSpeech? = TextToSpeech(context.applicationContext, this)
    private var ready = false
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile var isSpeaking: Boolean = false
        private set
    private var lastUtteranceId: String = ""

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) return
        val engine = tts ?: return
        val thLocale = Locale("th", "TH")
        val res = engine.setLanguage(thLocale)
        if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
            engine.setLanguage(Locale.US)
        } else {
            pickBestThaiVoice(engine)
        }

        engine.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )

        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                isSpeaking = true
                mainHandler.post { onStateChanged(true) }
            }

            override fun onDone(utteranceId: String?) {
                if (utteranceId == lastUtteranceId) {
                    isSpeaking = false
                    mainHandler.post { onStateChanged(false) }
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                isSpeaking = false
                mainHandler.post { onStateChanged(false) }
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                isSpeaking = false
                mainHandler.post { onStateChanged(false) }
            }
        })
        ready = true
    }

    private fun pickBestThaiVoice(engine: TextToSpeech) {
        try {
            val voices = engine.voices ?: return
            val thaiVoices = voices.filter { it.locale.language.equals("th", ignoreCase = true) }
            if (thaiVoices.isEmpty()) return
            // Prefer high-quality neural/network female Thai voice (e.g., th-th-x-mol-network)
            val best = thaiVoices.maxByOrNull { v ->
                var score = v.quality
                val name = v.name.lowercase(Locale.US)
                if (name.contains("network") || name.contains("neural")) score += 300
                if (name.contains("mol") || name.contains("female") || name.contains("sfg")) score += 150
                if (v.quality >= Voice.QUALITY_HIGH) score += 200
                score
            }
            if (best != null) {
                engine.voice = best
            }
        } catch (_: Exception) {}
    }

    fun speakNatural(rawText: String, rate: Float = 0.98f, pitch: Float = 1.08f) {
        val engine = tts ?: return
        if (!ready) return
        val cleaned = cleanForSpeech(rawText)
        if (cleaned.isBlank()) {
            onStateChanged(false)
            return
        }

        engine.setSpeechRate(rate.coerceIn(0.75f, 1.35f))
        engine.setPitch(pitch.coerceIn(0.8f, 1.35f))

        // Split into natural human breath-sized segments
        val segments = splitIntoNaturalSegments(cleaned)
        if (segments.isEmpty()) return

        engine.stop()
        val params = Bundle()
        segments.forEachIndexed { idx, seg ->
            val uid = "alice_${UUID.randomUUID()}"
            if (idx == segments.lastIndex) {
                lastUtteranceId = uid
            }
            val mode = if (idx == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            engine.speak(seg, mode, params, uid)
            if (idx < segments.lastIndex) {
                engine.playSilentUtterance(160L, TextToSpeech.QUEUE_ADD, "pause_$idx")
            }
        }
    }

    private fun cleanForSpeech(text: String): String {
        return text
            .replace(Regex("[*#_`~>|\\[\\]]"), " ")
            .replace(Regex("https?://\\S+"), "ลิงก์")
            .replace(Regex("[\\uD83C-\\uDBFF\\uDC00-\\uDFFF]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun splitIntoNaturalSegments(text: String): List<String> {
        val rawParts = text.split(Regex("(?<=[.!?\\n])\\s+|\\n+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val result = mutableListOf<String>()
        for (part in rawParts) {
            if (part.length <= 160) {
                result.add(part)
            } else {
                var start = 0
                while (start < part.length) {
                    val end = minOf(start + 150, part.length)
                    var cut = end
                    if (end < part.length) {
                        val sp = part.lastIndexOf(' ', end)
                        if (sp > start + 40) cut = sp
                    }
                    result.add(part.substring(start, cut).trim())
                    start = cut
                }
            }
        }
        return result.filter { it.isNotEmpty() }
    }

    fun stop() {
        tts?.stop()
        isSpeaking = false
        mainHandler.post { onStateChanged(false) }
    }

    fun shutdown() {
        tts?.stop()
        tts?.shutdown()
        tts = null
    }
}
