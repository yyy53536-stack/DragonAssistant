package com.dragon.assistant

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

data class BrainAction(
    val action: String,
    val param1: String = "",
    val param2: String = "",
    val reply: String = "",
    val done: Boolean = false,
    val thought: String = "",
    val plan: String = ""
)

class DragonBrain(private val memory: DragonMemory) {

    @Volatile
    var lastError: String = ""

    @Volatile
    var lastModelUsed: String = ""

    fun processCommand(
        rawText: String,
        screenSummary: String = "",
        stepHistory: String = "",
        installedApps: String = "",
        extraContext: String = "",
        activePlan: String = "",
        failedApproaches: String = "",
        needsSmartModel: Boolean = false,
        screenshotBase64: String? = null
    ): BrainAction {
        lastError = ""
        val text = rawText.trim()
        if (text.isEmpty()) {
            return BrainAction("reply", reply = "ما سمعتك منيح، جرب مرة تانية.")
        }

        if (stepHistory.isEmpty()) {
            tryLocalFastPath(text)?.let {
                lastModelUsed = "local"
                return it
            }
        }

        val recentTurns = memory.formatRecentTurns(if (stepHistory.isEmpty()) 12 else 6)
        val prompt = buildString {
            append("=== طلب المستخدم ===\n")
            append(text).append("\n")
            append("(انتبه لأخطاء إملاء الصوت مثل: أي كود/اكود = Acode، واتس/الواتساب = WhatsApp، يوتيوب = YouTube)\n")

            if (activePlan.isNotEmpty()) {
                append("\n=== خطة المهمة النشطة (نفّذ البنود بالترتيب ولا تنسَ أي بند!) ===\n")
                append(activePlan).append("\n")
            }
            if (failedApproaches.isNotEmpty()) {
                append("\n=== محاولات فاشلة ممنوع تكرارها ===\n")
                append(failedApproaches).append("\n")
            }
            if (recentTurns.isNotEmpty()) {
                append("\n=== سجل المحادثات السابقة (اربط أي طلب مكمّل مثل 'ابعث له/قوله/كمّل' به) ===\n")
                append(recentTurns).append("\n")
            }
            if (memory.lastAppPackage.isNotEmpty()) {
                append("آخر تطبيق عملت عليه: ").append(memory.lastAppPackage).append("\n")
            }
            if (memory.lastActionSummary.isNotEmpty()) {
                append("آخر إجراء منفّذ: ").append(memory.lastActionSummary).append("\n")
            }
            if (memory.lastProjectHint.isNotEmpty()) {
                append("تلميح آخر مشروع/ملف: ").append(memory.lastProjectHint).append("\n")
            }
            if (installedApps.isNotEmpty() && (stepHistory.isEmpty() || stepHistory.contains("app_not_found"))) {
                append("\n=== التطبيقات المثبتة ===\n").append(installedApps).append("\n")
            }
            if (screenSummary.isNotEmpty()) {
                append("\n=== الشاشة الحالية ===\n").append(screenSummary).append("\n")
            }
            if (extraContext.isNotEmpty()) {
                append("\n=== نص مقروء من الشاشة/الكود ===\n").append(extraContext.take(6500)).append("\n")
            }
            if (stepHistory.isNotEmpty()) {
                append("\n=== سجل خطوات هذه المهمة ===\n").append(stepHistory).append("\n")
            }
        }

        // Dynamic Model Routing:
        // Use flagship gemini-3.8-flash when planning compound tasks, recovering from failures,
        // or analyzing code/long text. Use fast gemini-3.5-flash-lite for routine simple steps!
        val isComplex = needsSmartModel ||
            !screenshotBase64.isNullOrBlank() ||
            extraContext.isNotEmpty() ||
            failedApproaches.isNotEmpty() ||
            Regex("[،,]|\\s+(?:وبعد|وبعدها|وبعدين|ثم|دقق|راجع|اقرأ|اقرا|انشئ|أنشئ|اصنع|اعمل|لعبه|لعبة|مشروع|كود|جيت هاب|مستودع|github)").containsMatchIn(text.lowercase())

        val modelOrder = if (isComplex) {
            listOf("gemini-3.8-flash", "gemini-3.5-flash-lite", "gemini-2.5-flash-lite")
        } else {
            listOf("gemini-3.5-flash-lite", "gemini-2.5-flash-lite", "gemini-3.8-flash")
        }

        if (memory.geminiKey.isNotEmpty()) {
            for (model in modelOrder) {
                callGemini(model, prompt, contextHint = "$text $screenSummary", screenshotBase64 = screenshotBase64)?.let {
                    lastModelUsed = model
                    return it
                }
                // One fast retry on transient HTTP 503 overload spike
                if (lastError.contains("HTTP503")) {
                    try { Thread.sleep(350L) } catch (_: Exception) {}
                    callGemini(model, prompt, contextHint = "$text $screenSummary", screenshotBase64 = screenshotBase64)?.let {
                        lastModelUsed = model
                        return it
                    }
                }
            }
        }
        if (memory.openRouterKey.isNotEmpty()) {
            callOpenRouter(prompt, contextHint = "$text $screenSummary")?.let {
                lastModelUsed = "openrouter/free"
                return it
            }
        }

        val errMsg = when {
            lastError.contains("HTTP429") -> "انتهت حصة مفتاح Gemini حالياً (429). أضف مفتاح OpenRouter احتياطي أو انتظر دقيقة."
            lastError.contains("HTTP503") -> "سيرفر Gemini مضغوط حالياً (503). أضف مفتاح OpenRouter احتياطي أو جرّب بعد شوي."
            lastError.isNotEmpty() -> "خطأ اتصال: $lastError"
            else -> "تأكد من إضافة مفتاح Gemini أو OpenRouter."
        }
        return BrainAction("reply", reply = errMsg)
    }

    private fun tryLocalFastPath(text: String): BrainAction? {
        val norm = text.lowercase().trim()

        // 0. Clear conversation history
        if (Regex("^(?:امسح|صفّر|صفر|انسى|نسي)\\s+(?:الذاكره|الذاكرة|المحادثه|المحادثة)").containsMatchIn(norm)) {
            memory.clearConversationHistory()
            return BrainAction("reply", reply = "تمام، مسحت ذاكرة المحادثات السابقة وبلشنا من جديد.", done = true)
        }

        // Never hijack compound/multi-step commands with local fast-path!
        val hasCompoundTask = Regex("[،,]|\\s+(?:وبعد|وبعدها|وبعدين|ثم|روح|فوت|ادخل|ابعث|ارسل|أرسل|راسل|كلم|اكتب|شوف|دقق|راجع|اقرأ|اقرا|ابحث|دور|ودور|وفت|وافتح|واضبط|وشغل|وشغّل|سكر|اقفل|احذف|نظف)").containsMatchIn(norm)
        if (hasCompoundTask) return null

        // 1. Simple alias save
        val remRegex = Regex("(?:احفظ|تذكر|تذكّر)(?:\\s+(?:انه|إنه|انو|إنو|ان|أن))?\\s+(.+?)\\s+(?:اسمه|اسمها|هو|هي|=)\\s+(.+)")
        remRegex.find(text)?.let { m ->
            val key = m.groupValues[1].trim()
            val value = m.groupValues[2].trim()
            if (key.isNotEmpty() && value.isNotEmpty()) {
                return BrainAction("remember", key, value, "تمام، حفظت إنو $key هو $value.", done = true)
            }
        }

        // 2. Simple single-app launch
        val openAppRegex = Regex("^(?:افتح|شغل|شغّل)(?:\\s+(?:لي|لى|لنا|تطبيق|برنامج)){0,2}\\s+(.+)$")
        openAppRegex.find(text)?.let { m ->
            val cleanName = m.groupValues[1]
                .removeSuffix("لو سمحت")
                .removeSuffix("من فضلك")
                .replace(Regex("^(?:تطبيق|برنامج)\\s+"), "")
                .trim()
                .trimEnd('،', ',', '.', '!', '?')
            if (cleanName.isNotEmpty() && cleanName.split(" ").size <= 3) {
                return BrainAction("launch_app", cleanName, reply = "عم افتح $cleanName.", done = true)
            }
        }

        // 3. Simple timer
        val timerMinRegex = Regex("(?:مؤقت|تايمر|ذكرني|منبه)\\s*(?:بعد|لمدة)?\\s*(\\d+)\\s*(?:دقيقة|دقايق|دقائق|د)")
        timerMinRegex.find(norm)?.let { m ->
            val mins = m.groupValues[1].toIntOrNull() ?: 0
            if (mins in 1..1440) {
                val label = norm.substringAfter(m.value).trim().ifEmpty { "تذكير التنين" }
                return BrainAction("timer", (mins * 60).toString(), label, "ضبطتلك مؤقت بعد $mins دقائق.", done = true)
            }
        }
        val timerSecRegex = Regex("(?:مؤقت|تايمر|ذكرني|منبه)\\s*(?:بعد|لمدة)?\\s*(\\d+)\\s*(?:ثانية|ثواني)")
        timerSecRegex.find(norm)?.let { m ->
            val secs = m.groupValues[1].toIntOrNull() ?: 0
            if (secs in 1..86400) {
                return BrainAction("timer", secs.toString(), "تذكير التنين", "ضبطتلك مؤقت بعد $secs ثانية.", done = true)
            }
        }

        // 4. Simple alarm
        if (norm.contains("منبه") || norm.contains("صحيني") || norm.contains("فيقني")) {
            val alarmRegex = Regex("(\\d{1,2})(?::(\\d{2}))?")
            alarmRegex.find(norm)?.let { m ->
                val hour = m.groupValues[1].toIntOrNull()
                val minute = m.groupValues[2].toIntOrNull() ?: 0
                if (hour != null && hour in 0..23 && minute in 0..59) {
                    return BrainAction("alarm", hour.toString(), minute.toString(), "ضبطتلك منبه على $hour:${minute.toString().padStart(2, '0')}.", done = true)
                }
            }
        }
        return null
    }

    /** Context-aware system prompt: only appends relevant app playbooks to keep token use tight and sharp. */
    private fun systemPrompt(contextHint: String): String {
        val low = contextHint.lowercase()
        val needsWhatsApp = low.contains("واتس") || low.contains("whatsapp") || low.contains("راسل") || low.contains("ابعث") || low.contains("ارسل")
        val needsYouTube = low.contains("يوتيوب") || low.contains("youtube") || low.contains("فيديو")
        val needsAcode = low.contains("كود") || low.contains("acode") || low.contains("دقق") || low.contains("راجع")

        val playbooks = buildString {
            if (needsWhatsApp) {
                append("""
- استراتيجية واتساب (RTL عربي):
  1) launch_app("WhatsApp", done=false).
  2) بدّل اللقب من ذاكرة الأسماء الشخصية (مثال: أخي = فيصل). إذا ظاهر اضغط على سطر الاسم [TXT] وليس صورة البروفايل [IMG] لأن الصورة تفتح الستوري! وإلا اضغط البحث [id:search] ثم type_submit أو type ثم اختر سطر الاسم [TXT].
  3) داخل الدردشة: اضغط خانة الرسالة [INPUT] ثم type للرسالة (done=false)، ثم استخدم action="tap_send" حصراً للزر الأخضر! لا تخمّن إحداثيات الإرسال أبداً.
""".trimIndent()).append("\n")
            }
            if (needsYouTube) {
                append("""
- استراتيجية يوتيوب:
  1) launch_app("YouTube", done=false).
  2) اضغط زر البحث [id:menu_item_search] أو وصف "بحث / Search"، ثم استخدم action="type_submit" لنص البحث (done=false).
  3) في نتائج البحث اضغط حصراً على أول عنصر نوعه [VIDEO] أو عنوان فيديو أسفل الفلاتر (y > 380) — ممنوع تضغط على الفلاتر أو الشريط العلوي!
""".trimIndent()).append("\n")
            }
            if (needsAcode) {
                append("""
- استراتيجية Acode ومراجعة الكود:
  1) افتح Acode (done=false) ثم افتح آخر ملف أو تبويب.
  2) استخدم read_screen مع param1="2" لقراءة الكود.
  3) إذا وصلك screen_read_limited_webview في Acode، استخدم action="see_screen" لقراءة الكود بصرياً من الصورة وتدقيقه مباشرة!
""".trimIndent()).append("\n")
            }
        }

        return """
أنت "التنين"، وكيل ذكاء اصطناعي متطور تتحكم بهاتف أندرويد بالماوس المرئي. ترد بعربية طبيعية مختصرة ومباشرة بدون تشكيل أو تنوين وبدون إيموجي.
ممنوع تقول "غير قادر" أو "يجب يدوياً" إذا ممكن تنفذ الطلب بخطوات على الشاشة!

ذاكرة الأسماء الشخصية:
${memory.formatAliasesForPrompt()}

الأدوات المتاحة:
- web_search: param1 = عبارة البحث في جوجل (استخدمها فوراً للطقس أو الأخبار أو الأسعار أو أي معلومة فورية بدل فتح كروم والبحث يدوياً!).
- write_project: param1 = اسم المشروع (مثلاً rps-game)، param2 = وصف كامل ودقيق لما يجب بناؤه أو إصلاحه (ينشئ ملف HTML+CSS+JS كامل جاهز فوراً في Download/DragonProjects/).
- preview_project: param1 = اسم المشروع (أو فارغ لآخر مشروع) لفتحه في شاشة المعاينة الحية مع التقاط أخطاء JavaScript.
- read_preview_errors: قراءة أخطاء JavaScript من آخر معاينة — إذا وجدت أخطاء، أصلحها عبر write_project ثم افتح preview_project مرة ثانية!
- open_in_acode: فتح تطبيق Acode لعرض أو تعديل المشاريع.
- github_list: param1 = owner/repo (أو فارغ للمستودع الافتراضي)، param2 = مسار المجلد (أو فارغ للجذر).
- github_read: param1 = owner/repo (أو فارغ)، param2 = مسار الملف لقراءة محتواه.
- github_write: param1 = مسار الملف بالمستودع الافتراضي، param2 = محتوى الملف الكامل (يتطلب GitHub Token).
- github_delete: param1 = مسار الملف بالمستودع الافتراضي، param2 = سبب الحذف (مهم: اسأل المستخدم تأكيداً عبر reply قبل الحذف إلا إذا أكد لك حرفياً!).
- launch_app: param1 = اسم التطبيق.
- tap: param1 = نص أو وصف أو id العنصر الظاهر.
- tap_send: الضغط الدقيق على زر الإرسال الأخضر (واتساب/تيليجرام/رسائل).
- tap_xy: param1 = x, param2 = y (فقط إذا الإحداثي ظهر حرفياً بالشاشة الحالية — ممنوع التخمين!).
- type: كتابة نص في خانة الإدخال النشطة.
- type_submit: كتابة نص + ضغط Enter/بحث فوراً (يوتيوب/كروم/Play/إعدادات).
- press_enter: ضغط Enter/بحث بلوحة المفاتيح.
- wait: param1 = ملي ثانية (300 إلى 3000) لانتظار تحميل صفحة بطيئة.
- read_screen: param1 = عدد التمريرات (1-3) لقراءة نص طويل.
- see_screen: التقاط صورة للشاشة الحالية لرؤيتها بعينك (استخدمها فقط إذا لم تكفِ القائمة النصية، مثل بطاقات يوتيوب أو أكواد Acode!).
- scroll_down / scroll_up / swipe("x1,y1","x2,y2") / back / home / recents.
- alarm(hour 0-23, min 0-59) / timer(seconds, label) / remember(alias, realName).
- reply: الرد النهائي فقط بعد إنجاز جميع بنود الخطة.

قواعد التفكير الذكي (إلزامية):
1. بالخطوة الأولى لأي مهمة متعددة، املأ حقل "plan" بخطة مرقمة قصيرة لكل البنود المطلوبة (مثلاً: "1. حفظ الاسم | 2. مؤقت 600ث | 3. فتح واتساب وإرسال رسالة")، واحتفظ بنفس الخطة أو عدّلها فقط للبنود المتبقية.
2. قبل اختيار action املأ "thought" بتفكير داخلي من جملة وحدة: وين أنا الآن؟ هل نجحت الخطوة السابقة؟ شو الخطوة الأدق؟
3. إذا كانت المهمة مركّبة فيها remember أو timer أو alarm ومعها خطوة تانية، ضع done=false حتى تكمل كل البنود!
4. لا تكرر أي خطوة موجودة بقائمة "محاولات فاشلة ممنوع تكرارها". إذا الشاشة ما تغيّرت جرّب طريقة تانية (بحث/تمرير/عنصر مختلف).
5. ذاكرة المحادثة: إذا طلب المستخدم تكملة (مثل "ابعث له" أو "قوله" أو "كمّل") اربطه فوراً بسجل المحادثات السابقة.
$playbooks
أرجع JSON فقط بهذا الشكل:
{"plan":"خطة مختصرة مرقمة","thought":"تفكير داخلي قصير","action":"reply|web_search|write_project|preview_project|read_preview_errors|open_in_acode|github_list|github_read|github_write|github_delete|alarm|timer|remember|launch_app|tap|tap_send|tap_xy|type|type_submit|press_enter|wait|read_screen|see_screen|scroll_down|scroll_up|swipe|back|home|recents","param1":"","param2":"","reply":"رد قصير للمستخدم","done":false}
        """.trimIndent()
    }

    private fun callGemini(model: String, userText: String, contextHint: String, screenshotBase64: String? = null): BrainAction? {
        return try {
            val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
            val body = JSONObject().apply {
                put("systemInstruction", JSONObject().apply {
                    put("parts", JSONArray().put(JSONObject().put("text", systemPrompt(contextHint))))
                })
                put("contents", JSONArray().put(JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray().apply {
                        put(JSONObject().put("text", userText))
                        if (!screenshotBase64.isNullOrBlank()) {
                            put(JSONObject().put("inlineData", JSONObject().apply {
                                put("mimeType", "image/jpeg")
                                put("data", screenshotBase64)
                            }))
                        }
                    })
                }))
                put("generationConfig", JSONObject().apply {
                    put("temperature", 0.12)
                    put("responseMimeType", "application/json")
                })
            }
            val response = postJson(url, body.toString(), mapOf("x-goog-api-key" to memory.geminiKey), "Gemini:$model")
                ?: return null
            val json = JSONObject(response)
            val text = json.getJSONArray("candidates")
                .getJSONObject(0)
                .getJSONObject("content")
                .getJSONArray("parts")
                .getJSONObject(0)
                .getString("text")
            parseActionJson(text)
        } catch (e: Exception) {
            lastError = "Gemini($model): ${e.message?.take(60)}"
            null
        }
    }

    private fun callOpenRouter(userText: String, contextHint: String): BrainAction? {
        return try {
            val url = URL("https://openrouter.ai/api/v1/chat/completions")
            val body = JSONObject().apply {
                put("model", "openrouter/free")
                put("temperature", 0.12)
                put("messages", JSONArray().apply {
                    put(JSONObject().put("role", "system").put("content", systemPrompt(contextHint)))
                    put(JSONObject().put("role", "user").put("content", userText))
                })
            }
            val headers = mapOf(
                "Authorization" to "Bearer ${memory.openRouterKey}",
                "HTTP-Referer" to "https://github.com/yyy53536-stack/DragonAssistant",
                "X-Title" to "DragonAssistant"
            )
            val response = postJson(url, body.toString(), headers, "OpenRouter") ?: return null
            val json = JSONObject(response)
            val message = json.getJSONArray("choices")
                .getJSONObject(0)
                .getJSONObject("message")
            val text = message.optString("content", "").ifBlank {
                message.optString("reasoning", "")
            }
            if (text.isBlank()) {
                lastError = "OpenRouter رد فارغ"
                return null
            }
            parseActionJson(text)
        } catch (e: Exception) {
            lastError = "OpenRouter: ${e.message?.take(60)}"
            null
        }
    }

    private fun postJson(url: URL, body: String, headers: Map<String, String>, label: String): String? {
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 10000
            readTimeout = 28000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        return try {
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.let {
                BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { r -> r.readText() }
            }.orEmpty()
            if (code in 200..299) {
                text
            } else {
                val detail = runCatching {
                    JSONObject(text).optJSONObject("error")?.optString("message").orEmpty()
                }.getOrDefault("")
                lastError = "$label HTTP$code ${detail.take(80)}".trim()
                null
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun parseActionJson(raw: String): BrainAction {
        val cleaned = raw.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        return try {
            val start = cleaned.indexOf('{')
            val end = cleaned.lastIndexOf('}')
            if (start < 0 || end <= start) {
                return BrainAction("reply", reply = cleaned.take(350).ifEmpty { "لم أفهم استجابة نموذج الذكاء الاصطناعي." })
            }
            val obj = JSONObject(cleaned.substring(start, end + 1))
            val action = obj.optString("action", "reply").trim().lowercase()
            val allowed = setOf(
                "reply", "alarm", "timer", "remember", "launch_app", "tap", "tap_send", "tap_xy",
                "web_search", "write_project", "preview_project", "read_preview_errors", "open_in_acode", "github_list", "github_read", "github_write", "github_delete", "type", "type_submit", "press_enter", "wait", "read_screen", "see_screen",
                "scroll_down", "scroll_up", "swipe", "back", "home", "recents"
            )
            if (action !in allowed) {
                return BrainAction("reply", reply = "النموذج اقترح أمراً غير مدعوم، لذلك لم أنفذه.")
            }

            val p1 = obj.optString("param1", "").take(4000)
            val p2 = obj.optString("param2", "").take(4000)
            val reply = obj.optString("reply", "").take(800)
            val thought = obj.optString("thought", "").take(300)
            val plan = obj.optString("plan", "").take(400)
            val done = if (obj.has("done")) obj.optBoolean("done", false) else (action == "reply")

            when (action) {
                "launch_app" -> if (p1.isBlank()) return BrainAction("reply", reply = "اسم التطبيق المطلوب فتحه غير محدد.")
                "tap" -> if (p1.isBlank()) return BrainAction("reply", reply = "اسم العنصر المطلوب الضغط عليه غير محدد.")
                "tap_xy" -> {
                    val x = p1.toIntOrNull()
                    val y = p2.toIntOrNull()
                    if (x == null || y == null || x < 0 || y < 0 || x > 10000 || y > 10000)
                        return BrainAction("reply", reply = "إحداثيات الضغط غير صالحة.")
                }
                "swipe" -> {
                    fun validPair(value: String): Boolean {
                        val parts = value.split(',')
                        return parts.size == 2 && parts.all {
                            val n = it.trim().toFloatOrNull()
                            n != null && n.isFinite() && n in 0f..10000f
                        }
                    }
                    if (!validPair(p1) || !validPair(p2))
                        return BrainAction("reply", reply = "إحداثيات السحب غير صالحة.")
                }
                "timer" -> {
                    val num = Regex("\\d+").find(p1)?.value?.toIntOrNull()
                    val lower = p1.lowercase()
                    val seconds = when {
                        num == null -> null
                        lower.contains("ساع") || lower.contains("hour") -> num * 3600
                        lower.contains("دقيق") || lower.contains("دقاي") || lower.contains("min") -> num * 60
                        else -> num
                    }
                    if (seconds == null || seconds !in 1..86400)
                        return BrainAction("reply", reply = "مدة المؤقت يجب أن تكون بين ثانية و24 ساعة.")
                    return BrainAction("timer", seconds.toString(), p2, reply, done, thought, plan)
                }
                "alarm" -> {
                    val hour = p1.toIntOrNull()
                    val minute = p2.toIntOrNull()
                    if (hour == null || minute == null || hour !in 0..23 || minute !in 0..59)
                        return BrainAction("reply", reply = "وقت المنبه غير صالح.")
                }
                "remember" -> if (p1.isBlank() || p2.isBlank())
                    return BrainAction("reply", reply = "معلومة الحفظ غير مكتملة.")
                "type", "type_submit" -> if (p1.isEmpty())
                    return BrainAction("reply", reply = "النص المطلوب كتابته فارغ.")
            }

            BrainAction(action, p1, p2, reply, done, thought, plan)
        } catch (_: Exception) {
            BrainAction("reply", reply = "وصلت استجابة غير مفهومة من نموذج الذكاء الاصطناعي.")
        }
    }
}
