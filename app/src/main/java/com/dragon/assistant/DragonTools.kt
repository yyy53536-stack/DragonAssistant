package com.dragon.assistant

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

object DragonTools {

    data class ProjectResult(
        val ok: Boolean,
        val filePath: String,
        val contentUri: String,
        val message: String
    )

    private fun slugify(name: String): String {
        val cleaned = name.trim()
            .lowercase()
            .replace(Regex("[^a-z0-9\\u0600-\\u06FF_-]+"), "-")
            .trim('-')
        return if (cleaned.isEmpty()) "project-${System.currentTimeMillis() % 10000}" else cleaned.take(40)
    }

    fun generateAndSaveProject(
        context: Context,
        memory: DragonMemory,
        projectName: String,
        spec: String,
        existingErrors: String = ""
    ): ProjectResult {
        val key = memory.geminiKey
        if (key.isEmpty()) {
            return ProjectResult(false, "", "", "لا يوجد مفتاح Gemini لإنشاء الكود.")
        }

        val existingCode = readSavedProjectCode(context, projectName, memory.lastProjectPath)
        val prompt = buildString {
            append("أنت مهندس برمجيات محترف تصنع تطبيق/لعبة ويب كاملة تعمل 100% على شاشة الموبايل (Portrait RTL أو مناسب للعربية).\n")
            append("اكتب ملف HTML واحد كامل ومتكامل (HTML + CSS + JavaScript داخل نفس الملف، بدون أي مكتبات خارجية أو روابط CDN).\n")
            append("أرجع الكود فقط بدون أي شرح أو نص خارج الكود.\n\n")
            append("اسم المشروع: ").append(projectName.ifBlank { "dragon-app" }).append("\n")
            append("المطلوب: ").append(spec).append("\n")
            if (existingErrors.isNotBlank()) {
                append("\nأخطاء يجب إصلاحها في النسخة السابقة:\n").append(existingErrors.take(1500)).append("\n")
            }
            if (existingCode.isNotBlank() && existingErrors.isNotBlank()) {
                append("\nالكود السابق (صححه بالكامل وأعد كتابته):\n").append(existingCode.take(10000)).append("\n")
            }
        }

        val rawCode = callGeminiForCode(key, prompt)
            ?: return ProjectResult(false, "", "", "تعذر توليد الكود من Gemini حالياً.")

        val html = stripCodeFences(rawCode)
        if (!html.contains("<html", ignoreCase = true) && !html.contains("<!doctype", ignoreCase = true) && !html.contains("<body", ignoreCase = true)) {
            return ProjectResult(false, "", "", "الكود الناتج غير مكتمل، حاول إعادة الطلب.")
        }

        val slug = slugify(projectName)
        return saveHtmlProject(context, memory, slug, html)
    }

    fun saveHtmlProject(
        context: Context,
        memory: DragonMemory,
        slug: String,
        html: String
    ): ProjectResult {
        // Always keep a fast internal copy for instant WebView preview + error fixing.
        val internalDir = File(context.filesDir, "dragon_projects/$slug")
        internalDir.mkdirs()
        val internalFile = File(internalDir, "index.html")
        internalFile.writeText(html, Charsets.UTF_8)

        var publicUri = ""
        var displayPath = internalFile.absolutePath

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val resolver = context.contentResolver
                val relPath = "${Environment.DIRECTORY_DOWNLOADS}/DragonProjects/$slug/"
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, "index.html")
                    put(MediaStore.Downloads.MIME_TYPE, "text/html")
                    put(MediaStore.Downloads.RELATIVE_PATH, relPath)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    resolver.openOutputStream(uri)?.use { out ->
                        out.write(html.toByteArray(Charsets.UTF_8))
                    }
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                    publicUri = uri.toString()
                    displayPath = "Download/DragonProjects/$slug/index.html"
                }
            }
        }

        memory.lastProjectPath = internalFile.absolutePath
        memory.lastProjectHint = "آخر مشروع: $slug ($displayPath)"
        return ProjectResult(
            ok = true,
            filePath = internalFile.absolutePath,
            contentUri = publicUri,
            message = "تم حفظ المشروع في $displayPath (${html.length} حرف)"
        )
    }

    fun resolveProjectFile(context: Context, nameOrEmpty: String, lastPath: String): File? {
        if (nameOrEmpty.isBlank() && lastPath.isNotBlank()) {
            val f = File(lastPath)
            if (f.exists()) return f
        }
        val slug = slugify(nameOrEmpty)
        val candidate = File(context.filesDir, "dragon_projects/$slug/index.html")
        if (candidate.exists()) return candidate
        if (lastPath.isNotBlank()) {
            val f = File(lastPath)
            if (f.exists()) return f
        }
        return null
    }

    private fun readSavedProjectCode(context: Context, name: String, lastPath: String): String {
        val f = resolveProjectFile(context, name, lastPath) ?: return ""
        return runCatching { f.readText(Charsets.UTF_8) }.getOrDefault("")
    }

    private fun stripCodeFences(raw: String): String {
        var s = raw.trim()
        if (s.startsWith("```")) {
            s = s.replaceFirst(Regex("^```[a-zA-Z0-9]*\\s*"), "")
            s = s.replaceFirst(Regex("\\s*```\\s*$"), "")
        }
        return s.trim()
    }

    private fun callGeminiForCode(key: String, prompt: String): String? {
        val models = listOf("gemini-3.8-flash", "gemini-3.5-flash-lite", "gemini-2.5-flash-lite")
        for (model in models) {
            try {
                val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
                val body = JSONObject().apply {
                    put("contents", JSONArray().put(JSONObject().apply {
                        put("parts", JSONArray().put(JSONObject().put("text", prompt)))
                    }))
                    put("generationConfig", JSONObject().apply {
                        put("temperature", 0.35)
                        put("maxOutputTokens", 8192)
                    })
                }
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 10000
                    readTimeout = 45000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("x-goog-api-key", key)
                }
                val code: Int
                val resp: String
                try {
                    OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body.toString()) }
                    code = conn.responseCode
                    val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                    resp = stream?.let { BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { r -> r.readText() } } ?: ""
                } finally {
                    conn.disconnect()
                }
                if (code !in 200..299) continue
                val parts = JSONObject(resp)
                    .getJSONArray("candidates")
                    .getJSONObject(0)
                    .getJSONObject("content")
                    .getJSONArray("parts")
                val text = parts.getJSONObject(0).optString("text", "")
                if (text.isNotBlank()) return text
            } catch (_: Exception) {
            }
        }
        return null
    }

    // ===== Official GitHub REST API (Pure Kotlin, zero dependencies) =====

    fun githubList(repo: String, path: String, token: String): String {
        val cleanRepo = repo.trim().trim('/')
        if (!cleanRepo.contains('/')) return "error: حدّد اسم المستودع بصيغة owner/repo"
        val cleanPath = path.trim().trim('/')
        val apiUrl = if (cleanPath.isEmpty()) {
            "https://api.github.com/repos/$cleanRepo/contents"
        } else {
            "https://api.github.com/repos/$cleanRepo/contents/$cleanPath"
        }
        val (code, body) = githubRequest("GET", apiUrl, null, token)
        if (code !in 200..299) {
            return "error: HTTP$code تعذر قراءة المستودع ($cleanRepo/$cleanPath)"
        }
        return try {
            val arr = JSONArray(body)
            val lines = mutableListOf<String>()
            for (i in 0 until minOf(arr.length(), 40)) {
                val obj = arr.getJSONObject(i)
                val type = if (obj.optString("type") == "dir") "[مجلد]" else "[ملف]"
                val name = obj.optString("name")
                val size = obj.optLong("size", 0L)
                lines.add("$type $name" + if (size > 0) " (${size}B)" else "")
            }
            if (lines.isEmpty()) "المجلد فارغ." else lines.joinToString("\n")
        } catch (_: Exception) {
            "تم جلب المحتوى: ${body.take(800)}"
        }
    }

    fun githubReadFile(repo: String, path: String, token: String): String {
        val cleanRepo = repo.trim().trim('/')
        val cleanPath = path.trim().trim('/')
        if (!cleanRepo.contains('/') || cleanPath.isEmpty()) {
            return "error: حدّد المستودع ومسار الملف."
        }
        val apiUrl = "https://api.github.com/repos/$cleanRepo/contents/$cleanPath"
        val (code, body) = githubRequest("GET", apiUrl, null, token)
        if (code !in 200..299) {
            return "error: HTTP$code تعذر قراءة الملف ($cleanPath)"
        }
        return try {
            val obj = JSONObject(body)
            val b64 = obj.optString("content", "").replace("\n", "")
            val decoded = String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8)
            decoded.take(5500)
        } catch (_: Exception) {
            "error: تعذر فك تشفير محتوى الملف."
        }
    }

    fun githubWriteFile(
        repo: String,
        path: String,
        content: String,
        commitMsg: String,
        token: String
    ): String {
        if (token.isBlank()) return "error: يلزم إضافة GitHub Token في إعدادات التطبيق للإنشاء أو التعديل."
        val cleanRepo = repo.trim().trim('/')
        val cleanPath = path.trim().trim('/')
        if (!cleanRepo.contains('/') || cleanPath.isEmpty()) {
            return "error: حدّد المستودع ومسار الملف."
        }
        val apiUrl = "https://api.github.com/repos/$cleanRepo/contents/$cleanPath"
        val existingSha = getFileSha(apiUrl, token)
        val encoded = Base64.encodeToString(content.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val payload = JSONObject().apply {
            put("message", commitMsg.ifBlank { "Updated by DragonAssistant" })
            put("content", encoded)
            if (existingSha != null) put("sha", existingSha)
        }
        val (code, _) = githubRequest("PUT", apiUrl, payload.toString(), token)
        return if (code in 200..299) {
            "ok: تم حفظ الملف $cleanPath في $cleanRepo"
        } else {
            "error: HTTP$code فشل حفظ الملف على GitHub"
        }
    }

    fun githubDeleteFile(
        repo: String,
        path: String,
        commitMsg: String,
        token: String
    ): String {
        if (token.isBlank()) return "error: يلزم إضافة GitHub Token في إعدادات التطبيق لحذف الملفات."
        val cleanRepo = repo.trim().trim('/')
        val cleanPath = path.trim().trim('/')
        if (!cleanRepo.contains('/') || cleanPath.isEmpty()) {
            return "error: حدّد المستودع ومسار الملف."
        }
        val apiUrl = "https://api.github.com/repos/$cleanRepo/contents/$cleanPath"
        val sha = getFileSha(apiUrl, token) ?: return "error: الملف $cleanPath غير موجود في $cleanRepo"
        val payload = JSONObject().apply {
            put("message", commitMsg.ifBlank { "Delete $cleanPath via DragonAssistant" })
            put("sha", sha)
        }
        val (code, _) = githubRequest("DELETE", apiUrl, payload.toString(), token)
        return if (code in 200..299) {
            "ok: تم حذف الملف $cleanPath من $cleanRepo"
        } else {
            "error: HTTP$code فشل حذف الملف على GitHub"
        }
    }

    private fun getFileSha(apiUrl: String, token: String): String? {
        val (code, body) = githubRequest("GET", apiUrl, null, token)
        if (code !in 200..299) return null
        return runCatching { JSONObject(body).optString("sha", "").ifEmpty { null } }.getOrNull()
    }

    private fun githubRequest(
        method: String,
        apiUrl: String,
        jsonBody: String?,
        token: String
    ): Pair<Int, String> {
        return try {
            val conn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 10000
                readTimeout = 20000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "DragonAssistant-Android/3.0")
                if (token.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer ${token.trim()}")
                }
                if (jsonBody != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
            }
            try {
                if (jsonBody != null) {
                    OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(jsonBody) }
                }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val text = stream?.let { BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { r -> r.readText() } } ?: ""
                code to text
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            -1 to (e.message ?: "network_error")
        }
    }
}
