package com.alice.companion

import android.content.Context
import org.json.JSONObject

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
    private const val LEGACY_PREF_NAME = "alice_prefs"
    private const val KEY_CFG = "cfg_json"
    private const val KEY_HISTORY = "history_json"

    fun saveConfigJson(context: Context, json: String) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CFG, json)
            .remove(KEY_HISTORY)
            .apply()
    }

    fun getSavedApiKey(context: Context): String {
        val cfg = loadConfig(context)
        if (cfg.apiKey.isNotBlank()) return cfg.apiKey.trim()

        // Fallback check on legacy v1 SharedPreferences if present
        return try {
            val legacy = context.getSharedPreferences(LEGACY_PREF_NAME, Context.MODE_PRIVATE)
            val raw = legacy.getString(KEY_CFG, null) ?: legacy.getString("config", null)
            if (!raw.isNullOrBlank()) {
                JSONObject(raw).optString("apiKey", "").trim()
            } else {
                legacy.getString("apiKey", "")?.trim() ?: ""
            }
        } catch (_: Exception) {
            ""
        }
    }

    fun loadConfig(context: Context): AliceConfig {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_CFG, null)
            ?: context.getSharedPreferences(LEGACY_PREF_NAME, Context.MODE_PRIVATE).getString(KEY_CFG, null)
            ?: return AliceConfig()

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

    fun clearLegacyHistory(context: Context) {
        try {
            context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit().remove(KEY_HISTORY).apply()
            context.getSharedPreferences(LEGACY_PREF_NAME, Context.MODE_PRIVATE)
                .edit().remove(KEY_HISTORY).apply()
        } catch (_: Exception) {}
    }
}
