package com.alice.companion

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

object AliceAiClient {

    fun askAlice(cfg: AliceConfig, historyJson: String, userText: String): Pair<String?, String?> {
        val key = cfg.apiKey.trim()
        if (key.length < 10) {
            return Pair(null, "ยังไม่ได้ใส่ API Key ฟรีในหน้าตั้งค่าค่ะ")
        }

        val sysPrompt = "คุณชื่อ \"อลิส\" เป็นเพื่อนสนิทผู้หญิงและผู้ช่วย AI ส่วนตัวของ \"${cfg.userName}\" " +
            "พูดภาษาไทยด้วยภาษาพูดที่เป็นธรรมชาติ อบอุ่น ลื่นไหล เหมือนมนุษย์คุยกันจริงๆ " +
            "ห้ามใช้เครื่องหมายดอกจัน (*), เครื่องหมาย #, ขีดรายการ bullet หรืออีโมจิ เพราะข้อความจะถูกอ่านออกเสียงทันที " +
            "ตอบกระชับ อ่อนโยน ชัดเจน และตอบได้ทุกเรื่องที่ผู้ใช้ถาม"

        return when {
            key.startsWith("gsk_") -> callGroq(key, cfg.model, sysPrompt, historyJson, userText)
            key.startsWith("sk-or-") -> callOpenAiCompat(
                "https://openrouter.ai/api/v1/chat/completions", key, "openrouter/free", sysPrompt, historyJson, userText
            )
            else -> callGemini(key, cfg.model, sysPrompt, historyJson, userText)
        }
    }

    private fun callGroq(key: String, cfgModel: String, sysPrompt: String, historyJson: String, userText: String): Pair<String?, String?> {
        val primary = if (cfgModel.startsWith("openai/")) cfgModel else "openai/gpt-oss-120b"
        val res1 = callOpenAiCompat("https://api.groq.com/openai/v1/chat/completions", key, primary, sysPrompt, historyJson, userText)
        if (res1.first != null || primary == "openai/gpt-oss-20b") return res1
        return callOpenAiCompat("https://api.groq.com/openai/v1/chat/completions", key, "openai/gpt-oss-20b", sysPrompt, historyJson, userText)
    }

    private fun callOpenAiCompat(
        endpoint: String,
        key: String,
        model: String,
        sysPrompt: String,
        historyJson: String,
        userText: String
    ): Pair<String?, String?> {
        val messages = JSONArray().apply {
            put(JSONObject().put("role", "system").put("content", sysPrompt))
            try {
                val arr = JSONArray(historyJson)
                val start = maxOf(0, arr.length() - 8)
                for (i in start until arr.length()) {
                    val item = arr.getJSONObject(i)
                    val role = if (item.optString("sender") == "alice") "assistant" else "user"
                    val txt = item.optString("text", "").trim()
                    if (txt.isNotEmpty() && !txt.startsWith("อลิสยังเชื่อมต่อ")) {
                        put(JSONObject().put("role", role).put("content", txt))
                    }
                }
            } catch (_: Exception) {}
            put(JSONObject().put("role", "user").put("content", userText))
        }

        val payload = JSONObject().apply {
            put("model", model)
            put("messages", messages)
            put("temperature", 0.78)
            put("max_tokens", 600)
        }.toString()

        val (body, err) = postJson(endpoint, payload, mapOf("Authorization" to "Bearer $key"))
        if (err != null || body == null) return Pair(null, err ?: "Network Error")
        return try {
            val d = JSONObject(body)
            val txt = d.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")?.optString("content")
            if (!txt.isNullOrBlank()) Pair(txt.trim(), null) else Pair(null, "ไม่ได้รับข้อความตอบกลับ")
        } catch (e: Exception) {
            Pair(null, e.message ?: "Parse error")
        }
    }

    private fun callGemini(key: String, cfgModel: String, sysPrompt: String, historyJson: String, userText: String): Pair<String?, String?> {
        val model = if (cfgModel.startsWith("gemini")) cfgModel else "gemini-2.5-flash"
        val contents = JSONArray().apply {
            put(JSONObject().apply {
                put("role", "user")
                put("parts", JSONArray().put(JSONObject().put("text", userText)))
            })
        }
        val payload = JSONObject().apply {
            put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", sysPrompt))))
            put("contents", contents)
        }.toString()

        val attempts = listOf(
            Pair("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent", mapOf("x-goog-api-key" to key)),
            Pair("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$key", emptyMap())
        )
        var firstErr: String? = null
        for ((url, headers) in attempts) {
            val (body, err) = postJson(url, payload, headers)
            if (err == null && body != null) {
                return try {
                    val d = JSONObject(body)
                    val txt = d.optJSONArray("candidates")?.optJSONObject(0)
                        ?.optJSONObject("content")?.optJSONArray("parts")?.optJSONObject(0)?.optString("text")
                    if (!txt.isNullOrBlank()) Pair(txt.trim(), null) else Pair(null, "ไม่ได้รับคำตอบ")
                } catch (e: Exception) {
                    Pair(null, e.message)
                }
            } else if (firstErr == null) {
                firstErr = err
            }
        }
        return Pair(null, firstErr ?: "เชื่อมต่อไม่สำเร็จ")
    }

    fun postJson(endpoint: String, payloadJson: String, extraHeaders: Map<String, String>): Pair<String?, String?> {
        return try {
            val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 20000
                readTimeout = 30000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                extraHeaders.forEach { (k, v) -> setRequestProperty(k, v) }
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(payloadJson) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = if (stream != null) BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() } else ""
            conn.disconnect()
            if (code in 200..299) Pair(body, null) else Pair(null, "HTTP $code: ${body.take(180)}")
        } catch (e: Exception) {
            Pair(null, e.message ?: "Network Error")
        }
    }
}
