package com.dragon.assistant

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

class DragonMemory(context: Context) {

    private val prefs = context.getSharedPreferences("dragon_memory", Context.MODE_PRIVATE)

    var geminiKey: String
        get() = prefs.getString("gemini_key", "") ?: ""
        set(value) = prefs.edit().putString("gemini_key", value.trim()).apply()

    var openRouterKey: String
        get() = prefs.getString("openrouter_key", "") ?: ""
        set(value) = prefs.edit().putString("openrouter_key", value.trim()).apply()

    var voiceEnabled: Boolean
        get() = prefs.getBoolean("voice_enabled", true)
        set(value) = prefs.edit().putBoolean("voice_enabled", value).apply()

    var voiceName: String
        get() = prefs.getString("voice_name", "Puck") ?: "Puck"
        set(value) = prefs.edit().putString("voice_name", value.trim().ifEmpty { "Puck" }).apply()

    var voiceEngine: String
        get() = prefs.getString("voice_engine", "edge") ?: "edge"
        set(value) {
            val clean = value.trim().lowercase()
            val valid = if (clean in listOf("android", "edge", "gemini")) clean else "android"
            prefs.edit().putString("voice_engine", valid).apply()
        }

    var edgeVoiceName: String
        get() = prefs.getString("edge_voice_name", "ar-JO-TaimNeural") ?: "ar-JO-TaimNeural"
        set(value) = prefs.edit().putString("edge_voice_name", value.trim().ifEmpty { "ar-JO-TaimNeural" }).apply()

    var androidSpeechRate: Float
        get() = prefs.getFloat("android_speech_rate", 1.04f).coerceIn(0.75f, 1.45f)
        set(value) = prefs.edit().putFloat("android_speech_rate", value.coerceIn(0.75f, 1.45f)).apply()

    var androidSpeechPitch: Float
        get() = prefs.getFloat("android_speech_pitch", 0.98f).coerceIn(0.75f, 1.35f)
        set(value) = prefs.edit().putFloat("android_speech_pitch", value.coerceIn(0.75f, 1.35f)).apply()

    var githubToken: String
        get() = prefs.getString("github_token", "") ?: ""
        set(value) = prefs.edit().putString("github_token", value.trim()).apply()

    var githubRepo: String
        get() = prefs.getString("github_repo", "") ?: ""
        set(value) = prefs.edit().putString("github_repo", value.trim().trim('/')).apply()

    var lastProjectPath: String
        get() = prefs.getString("last_project_path", "") ?: ""
        set(value) = prefs.edit().putString("last_project_path", value.trim()).apply()

    var lastProjectHint: String
        get() = prefs.getString("last_project_hint", "") ?: ""
        set(value) = prefs.edit().putString("last_project_hint", value.trim().take(300)).apply()

    var lastAppPackage: String
        get() = prefs.getString("last_app_pkg", "") ?: ""
        set(value) = prefs.edit().putString("last_app_pkg", value.trim().take(120)).apply()

    var lastActionSummary: String
        get() = prefs.getString("last_action_summary", "") ?: ""
        set(value) = prefs.edit().putString("last_action_summary", value.trim().take(350)).apply()

    fun getAliases(): Map<String, String> {
        val raw = prefs.getString("aliases_json", "{}") ?: "{}"
        val map = linkedMapOf<String, String>()
        try {
            val obj = JSONObject(raw)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.optString(k, "")
                if (v.isNotEmpty()) map[k] = v
            }
        } catch (_: Exception) {
        }
        return map
    }

    fun saveAlias(alias: String, value: String) {
        val k = alias.trim()
        val v = value.trim()
        if (k.isEmpty() || v.isEmpty()) return
        val obj = JSONObject(prefs.getString("aliases_json", "{}") ?: "{}")
        obj.put(k, v)
        prefs.edit().putString("aliases_json", obj.toString()).apply()
    }

    fun deleteAlias(alias: String) {
        val obj = JSONObject(prefs.getString("aliases_json", "{}") ?: "{}")
        obj.remove(alias.trim())
        prefs.edit().putString("aliases_json", obj.toString()).apply()
    }

    fun formatAliasesForPrompt(): String {
        val aliases = getAliases()
        if (aliases.isEmpty()) return "لا يوجد أسماء محفوظة بعد."
        return aliases.entries.joinToString("\n") { "- ${it.key} = ${it.value}" }
    }

    fun getConversationCount(): Int {
        return runCatching {
            JSONArray(prefs.getString("recent_turns_json", "[]") ?: "[]").length()
        }.getOrDefault(0)
    }

    fun addConversationTurn(
        userText: String,
        assistantReply: String,
        appPackage: String = "",
        actionSummary: String = ""
    ) {
        val arr = runCatching {
            JSONArray(prefs.getString("recent_turns_json", "[]") ?: "[]")
        }.getOrDefault(JSONArray())

        arr.put(JSONObject().apply {
            put("u", userText.trim().take(300))
            put("a", assistantReply.trim().take(380))
            if (appPackage.isNotBlank()) put("pkg", appPackage.trim().take(100))
            if (actionSummary.isNotBlank()) put("act", actionSummary.trim().take(200))
            put("t", System.currentTimeMillis())
        })

        // Keep the last 12 turns so multi-message requests never lose context.
        val trimmed = JSONArray()
        val start = maxOf(0, arr.length() - 12)
        for (i in start until arr.length()) {
            trimmed.put(arr.getJSONObject(i))
        }

        val editor = prefs.edit().putString("recent_turns_json", trimmed.toString())
        if (appPackage.isNotBlank()) editor.putString("last_app_pkg", appPackage.trim().take(120))
        if (actionSummary.isNotBlank()) editor.putString("last_action_summary", actionSummary.trim().take(350))
        editor.apply()
    }

    fun clearConversationHistory() {
        prefs.edit()
            .remove("recent_turns_json")
            .remove("last_action_summary")
            .remove("last_app_pkg")
            .apply()
    }

    fun formatRecentTurns(maxTurns: Int = 12): String {
        val arr = runCatching {
            JSONArray(prefs.getString("recent_turns_json", "[]") ?: "[]")
        }.getOrDefault(JSONArray())
        if (arr.length() == 0) return ""
        val sb = StringBuilder()
        val start = maxOf(0, arr.length() - maxTurns)
        for (i in start until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val u = obj.optString("u", "")
            val a = obj.optString("a", "")
            val pkg = obj.optString("pkg", "")
            val act = obj.optString("act", "")
            if (u.isNotEmpty()) sb.append("${i - start + 1}. المستخدم: ").append(u)
            if (a.isNotEmpty()) sb.append("\n   التنين: ").append(a)
            if (pkg.isNotEmpty()) sb.append(" [تطبيق: ").append(pkg).append("]")
            if (act.isNotEmpty()) sb.append(" [تنفيذ: ").append(act).append("]")
            sb.append("\n")
        }
        return sb.toString().trim()
    }
}
