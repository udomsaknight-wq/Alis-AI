package com.alice.companion

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class AliceConfig(
    val userName: String = "คุณอุดมศักดิ์",
    val apiKey: String = "",
    val model: String = "auto",
    val bgMode: String = "wakeword",
    val voiceOn: Boolean = true,
    val rate: Float = 0.98f,
    val pitch: Float = 1.08f
)

object AliceStorage {
    private const val PREF_NAME = "alice_v2_prefs"
    private const val KEY_CFG = "cfg_json"
    private const val KEY_HISTORY = "history_json"

    fun saveConfigJson(context: Context, json: String) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_CFG, json).apply()
    }

    fun loadConfig(context: Context): AliceConfig {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_CFG, null) ?: return AliceConfig()
        return try {
            val o = JSONObject(raw)
            AliceConfig(
                userName = o.optString("userName", "คุณอุดมศักดิ์").ifBlank { "เพื่อน" },
                apiKey = o.optString("apiKey", "").trim(),
                model = o.optString("model", "auto"),
                bgMode = o.optString("bgMode", "wakeword"),
                voiceOn = o.optBoolean("voiceOn", true),
                rate = o.optDouble("rate", 0.98).toFloat().coerceIn(0.75f, 1.35f),
                pitch = o.optDouble("pitch", 1.08).toFloat().coerceIn(0.8f, 1.35f)
            )
        } catch (_: Exception) {
            AliceConfig()
        }
    }

    fun appendHistory(context: Context, sender: String, text: String) {
        try {
            val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            val arr = JSONArray(prefs.getString(KEY_HISTORY, "[]") ?: "[]")
            val ts = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
            arr.put(JSONObject().apply {
                put("sender", sender)
                put("text", text)
                put("ts", ts)
            })
            val trimmed = JSONArray()
            val start = maxOf(0, arr.length() - 60)
            for (i in start until arr.length()) {
                trimmed.put(arr.get(i))
            }
            prefs.edit().putString(KEY_HISTORY, trimmed.toString()).apply()
        } catch (_: Exception) {}
    }

    fun getHistoryJson(context: Context): String {
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_HISTORY, "[]") ?: "[]"
    }

    fun clearHistory(context: Context) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_HISTORY, "[]").apply()
    }
}
