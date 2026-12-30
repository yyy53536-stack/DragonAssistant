package com.dragon.assistant

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.util.DisplayMetrics
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.graphics.Bitmap
import android.os.Build
import android.util.Base64
import android.view.Display
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class DragonAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: DragonAccessibilityService? = null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    private val gestureInFlight = AtomicBoolean(false)

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {
        gestureInFlight.set(false)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun getCurrentPackage(): String {
        return rootInActiveWindow?.packageName?.toString().orEmpty()
    }

    private data class DumpEntry(val priority: Int, val line: String)

    fun dumpScreenSummary(): String {
        val root = rootInActiveWindow ?: return "الشاشة غير متاحة."
        val pkg = root.packageName?.toString() ?: "unknown"
        val (w, h) = screenSize()
        val entries = mutableListOf<DumpEntry>()
        collectNodes(root, entries, 0, w, h, pkg)
        // Priority-first so INPUT boxes and Send/Search buttons NEVER get truncated by long chat histories!
        val lines = entries
            .sortedBy { it.priority }
            .take(140)
            .map { it.line }
        return "التطبيق الحالي: $pkg (أبعاد الشاشة: ${w}x${h})\n" +
            "مهم: لا تخمّن إحداثيات من عندك، اضغط فقط على العناصر الظاهرة أدناه أو استخدم tap_send لزر الإرسال.\n" +
            "العناصر [نوع x,y] النص:\n${lines.joinToString("\n")}"
    }

    private fun collectNodes(
        node: AccessibilityNodeInfo?,
        out: MutableList<DumpEntry>,
        depth: Int,
        screenW: Int,
        screenH: Int,
        pkg: String
    ) {
        if (node == null || out.size >= 380 || depth > 24) return

        val txt = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val viewId = node.viewIdResourceName?.substringAfterLast('/').orEmpty()
        val idLower = viewId.lowercase()
        val label = txt.ifEmpty { desc }

        val importantId = idLower.contains("search") || idLower.contains("send") ||
            idLower.contains("entry") || idLower.contains("clear") ||
            idLower.contains("close") || idLower.contains("recent") ||
            idLower.contains("menu") || idLower.contains("fab") ||
            idLower.contains("editor") || idLower.contains("title") ||
            idLower.contains("back") || idLower.contains("confirm") ||
            idLower.contains("attach") || idLower.contains("voice")

        val isSendLike = idLower.contains("send") ||
            normalizeArabic(label).let { it == "ارسال" || it == "send" || it.contains("ارسال الرساله") }

        if (label.isNotEmpty() || node.isEditable || (node.isClickable && importantId) || (node.isClickable && isSendLike)) {
            val r = Rect()
            node.getBoundsInScreen(r)
            val onScreen = !r.isEmpty &&
                r.right > 0 && r.bottom > 0 &&
                r.left < screenW && r.top < screenH

            if (onScreen && node.isVisibleToUser) {
                val cx = r.centerX().coerceIn(0, screenW - 1)
                val cy = r.centerY().coerceIn(0, screenH - 1)
                val cls = node.className?.toString()?.substringAfterLast('.') ?: "View"

                val isYouTubeVideoCard = pkg.contains("youtube") &&
                    node.isClickable &&
                    r.top > (screenH * 0.16f).toInt() &&
                    r.width() > (screenW * 0.55f).toInt() &&
                    r.height() in 140..(screenH * 0.65f).toInt() &&
                    label.length >= 8

                val tag = when {
                    node.isEditable -> "INPUT"
                    isYouTubeVideoCard -> "VIDEO"
                    cls == "ImageView" || cls == "ImageButton" -> "IMG"
                    node.isClickable -> "BTN"
                    else -> "TXT"
                }

                val priority = when {
                    isSendLike || idLower.contains("send") -> 0
                    node.isEditable -> 1
                    isYouTubeVideoCard -> 2
                    importantId && node.isClickable -> 3
                    node.isClickable && cy > screenH * 0.55 -> 4
                    node.isClickable -> 5
                    else -> 6
                }

                val clipped = label.take(100).replace("\n", " ").replace(Regex("\\s+"), " ")
                val idHint = if ((importantId || isSendLike) && viewId.isNotEmpty()) " [id:$viewId]" else ""
                out.add(DumpEntry(priority, "[$tag $cx,$cy]$idHint $clipped"))
            }
        }

        for (i in 0 until node.childCount) {
            collectNodes(node.getChild(i), out, depth + 1, screenW, screenH, pkg)
        }
    }

    /**
     * Accurately finds the green Send button (works on RTL Arabic & LTR English WhatsApp,
     * Telegram, SMS, etc.) without ever guessing middle-of-screen coordinates.
     */
    fun findSendButtonCenter(): Pair<Int, Int>? {
        val root = rootInActiveWindow ?: return null
        val (w, h) = screenSize()
        val scored = mutableListOf<Pair<Int, Rect>>()
        val inputRect = findEditableNode(root)?.let {
            val r = Rect()
            it.getBoundsInScreen(r)
            if (!r.isEmpty) r else null
        }

        fun scan(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 24) return
            val r = Rect()
            node.getBoundsInScreen(r)
            val onScreen = !r.isEmpty && node.isVisibleToUser && node.isEnabled &&
                r.centerX() in 0 until w && r.centerY() in 0 until h

            if (onScreen && node.isClickable) {
                val idLower = node.viewIdResourceName?.substringAfterLast('/')?.lowercase().orEmpty()
                val desc = normalizeArabic(node.contentDescription?.toString().orEmpty())
                val txt = normalizeArabic(node.text?.toString().orEmpty())
                val cls = node.className?.toString()?.substringAfterLast('.') ?: ""
                val isBtn = cls == "ImageButton" || cls == "ImageView" || cls == "Button" || cls == "FrameLayout"

                var score = 0
                if (idLower == "send" || idLower.endsWith(":id/send") || idLower.contains("conversation_send")) score += 200
                else if (idLower.contains("send")) score += 140

                if (desc == "ارسال" || desc == "send" || txt == "ارسال" || txt == "send") score += 180
                else if (desc.contains("ارسال") || desc.contains("send") || txt.contains("ارسال") || txt.contains("send")) score += 120

                // Strong geometric fallback: clickable ImageButton/View on the exact same row as the text input box,
                // sitting on the outer edge (left edge for RTL Arabic WhatsApp, right edge for LTR).
                if (inputRect != null && isBtn && kotlin.math.abs(r.centerY() - inputRect.centerY()) < 160) {
                    val isOuterLeft = r.centerX() < w * 0.22 && r.centerX() < inputRect.left + 80
                    val isOuterRight = r.centerX() > w * 0.78 && r.centerX() > inputRect.right - 80
                    if ((isOuterLeft || isOuterRight) && r.width() in 40..280 && r.height() in 40..280) {
                        score += 95
                    }
                }

                // Prefer buttons in the bottom half of the screen
                if (score > 0 && r.centerY() > h * 0.45) score += 25
                if (score > 0 && !node.isEditable) scored.add(score to Rect(r))
            }

            for (i in 0 until node.childCount) {
                scan(node.getChild(i), depth + 1)
            }
        }

        scan(root, 0)
        val best = scored.maxByOrNull { it.first }?.second ?: return null
        return best.centerX().coerceIn(0, w - 1) to best.centerY().coerceIn(0, h - 1)
    }

    /**
     * Collects text across the current screen (scrolling forward up to [maxScrolls] pages)
     * so DragonBrain can actually inspect code files inside Acode or long chats.
     */
    fun readScreenFullText(maxScrolls: Int = 2): String {
        val collected = LinkedHashSet<String>()
        val root0 = rootInActiveWindow ?: return "الشاشة غير متاحة."
        collectRawTexts(root0, collected, 0)

        for (i in 0 until maxScrolls) {
            val scrolled = scrollForward()
            if (!scrolled) break
            try { Thread.sleep(650L) } catch (_: Exception) { break }
            val r = rootInActiveWindow ?: break
            val before = collected.size
            collectRawTexts(r, collected, 0)
            if (collected.size == before) break
        }
        return collected.joinToString("\n").take(6500)
    }

    private fun collectRawTexts(
        node: AccessibilityNodeInfo?,
        out: LinkedHashSet<String>,
        depth: Int
    ) {
        if (node == null || out.size >= 400 || depth > 24) return
        val txt = node.text?.toString()?.trim().orEmpty()
        if (txt.isNotEmpty() && txt.length <= 2000) {
            out.add(txt)
        }
        for (i in 0 until node.childCount) {
            collectRawTexts(node.getChild(i), out, depth + 1)
        }
    }

    private fun normalizeArabic(value: String): String {
        return value.lowercase()
            .replace(Regex("[\\u064B-\\u065F\\u0670]"), "") // strip tashkeel
            .replace("أ", "ا").replace("إ", "ا").replace("آ", "ا")
            .replace("ى", "ي").replace("ة", "ه")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    /**
     * Finds a visible clickable target without activating it.
     * Strongly prefers text rows over ImageView avatars (so WhatsApp opens the chat, not Story).
     */
    fun findClickableCenter(query: String): Pair<Int, Int>? {
        val q = normalizeArabic(query)
        if (q.isEmpty()) return null

        val root = rootInActiveWindow ?: return null
        val (w, h) = screenSize()
        val candidates = mutableListOf<Pair<Int, AccessibilityNodeInfo>>()
        collectMatches(root, q, candidates)

        val best = candidates.maxByOrNull { it.first }?.second ?: return null
        val bestRect = Rect()
        best.getBoundsInScreen(bestRect)
        val bestCls = best.className?.toString()?.substringAfterLast('.') ?: ""
        val bestIsImage = bestCls == "ImageView" || bestCls == "ImageButton"

        // Always prefer the exact visible node bounds if it is compact and on-screen.
        // For buttons inside a container, climb to the clickable ancestor ONLY if that ancestor
        // is a compact button (not a giant row/panel that shifts the tap center off-target!).
        var chosen: AccessibilityNodeInfo = best
        if (bestIsImage && !best.isClickable) {
            var p = best.parent
            var steps = 0
            while (p != null && steps < 5) {
                val pr = Rect()
                p.getBoundsInScreen(pr)
                if (p.isClickable && !pr.isEmpty && pr.width() < w * 0.7 && pr.height() < 320) {
                    chosen = p
                    break
                }
                p = p.parent
                steps++
            }
        } else if (!bestIsImage && !best.isClickable) {
            var p = best.parent
            var steps = 0
            while (p != null && steps < 4) {
                val pr = Rect()
                p.getBoundsInScreen(pr)
                if (p.isClickable && !pr.isEmpty && pr.width() < w * 0.55 && pr.height() < 220) {
                    // Only climb if the text is centered inside this compact button
                    if (kotlin.math.abs(pr.centerX() - bestRect.centerX()) < 140 &&
                        kotlin.math.abs(pr.centerY() - bestRect.centerY()) < 90
                    ) {
                        chosen = p
                    }
                    break
                }
                p = p.parent
                steps++
            }
        }

        val targetRect = Rect()
        chosen.getBoundsInScreen(targetRect)
        if (targetRect.isEmpty || !chosen.isVisibleToUser || !chosen.isEnabled) {
            if (bestRect.isEmpty || !best.isVisibleToUser) return null
            return bestRect.centerX().coerceIn(0, w - 1) to bestRect.centerY().coerceIn(0, h - 1)
        }

        return targetRect.centerX().coerceIn(0, w - 1) to targetRect.centerY().coerceIn(0, h - 1)
    }

    private fun collectMatches(
        node: AccessibilityNodeInfo?,
        q: String,
        out: MutableList<Pair<Int, AccessibilityNodeInfo>>
    ) {
        if (node == null || q.isEmpty()) return

        val txt = normalizeArabic(node.text?.toString().orEmpty())
        val desc = normalizeArabic(node.contentDescription?.toString().orEmpty())
        val viewId = node.viewIdResourceName?.substringAfterLast('/')?.lowercase().orEmpty()
        val cls = node.className?.toString()?.substringAfterLast('.') ?: ""

        val isImage = cls == "ImageView" || cls == "ImageButton"

        val score = when {
            txt == q && !isImage -> 120
            txt.contains(q) && !isImage -> 95
            viewId.isNotEmpty() && viewId == q -> 90
            desc == q && !isImage -> 80
            desc.contains(q) && !isImage -> 65
            viewId.isNotEmpty() && viewId.contains(q) -> 60
            desc == q && isImage -> 50
            desc.contains(q) && isImage -> 35
            txt.contains(q) && isImage -> 15
            else -> 0
        }

        if (score > 0 && node.isVisibleToUser) {
            out.add(score to node)
        }

        for (i in 0 until node.childCount) {
            collectMatches(node.getChild(i), q, out)
        }
    }

    private fun screenSize(): Pair<Int, Int> {
        val metrics = DisplayMetrics()

        @Suppress("DEPRECATION")
        windowManagerDefaultDisplay(metrics)

        return metrics.widthPixels.coerceAtLeast(1) to
            metrics.heightPixels.coerceAtLeast(1)
    }

    @Suppress("DEPRECATION")
    private fun windowManagerDefaultDisplay(metrics: DisplayMetrics) {
        (getSystemService(WINDOW_SERVICE) as android.view.WindowManager)
            .defaultDisplay.getRealMetrics(metrics)
    }

    private fun dispatchSafeGesture(
        path: Path,
        durationMs: Long
    ): Boolean {
        if (!gestureInFlight.compareAndSet(false, true)) return false

        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()

        DragonService.instance?.setTouchPassThrough(true)
        try { Thread.sleep(35L) } catch (_: Exception) {}
        val accepted = try {
            dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    DragonService.instance?.setTouchPassThrough(false)
                    gestureInFlight.set(false)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    DragonService.instance?.setTouchPassThrough(false)
                    gestureInFlight.set(false)
                }
            }, null)
        } catch (_: RuntimeException) {
            false
        }

        if (!accepted) gestureInFlight.set(false)
        return accepted
    }

    fun tapAt(x: Int, y: Int): Boolean {
        val (width, height) = screenSize()
        if (x !in 0 until width || y !in 0 until height) return false

        val path = Path().apply {
            moveTo(x.toFloat(), y.toFloat())
        }
        return dispatchSafeGesture(path, 80L)
    }

    fun swipe(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long = 320L
    ): Boolean {
        val (width, height) = screenSize()
        if (!x1.isFinite() || !y1.isFinite() || !x2.isFinite() || !y2.isFinite()) return false
        if (x1 < 0f || x1 >= width || x2 < 0f || x2 >= width ||
            y1 < 0f || y1 >= height || y2 < 0f || y2 >= height
        ) return false
        if (durationMs !in 80L..1500L) return false

        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        return dispatchSafeGesture(path, durationMs)
    }

    fun typeText(text: String): Boolean {
        if (text.length > 4000) return false

        val root = rootInActiveWindow ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        val inputNode = focused?.takeIf { it.isEditable && it.isVisibleToUser }
            ?: findEditableNode(root)
            ?: return false

        if (!inputNode.isEnabled || !inputNode.isEditable || !inputNode.isVisibleToUser) {
            return false
        }

        inputNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        inputNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)

        val args = Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                text
            )
        }
        return inputNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    /** Submits the active search/input field (YouTube, Chrome, Play Store, Settings). */
    fun pressEnterOnInput(): Boolean {
        val root = rootInActiveWindow ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        val inputNode = focused?.takeIf { it.isEditable && it.isVisibleToUser }
            ?: findEditableNode(root)
            ?: return false

        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            if (inputNode.performAction(
                    AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id
                )
            ) {
                return true
            }
        }
        return false
    }

    /** Types text into the active input field and presses IME Enter/Search right away. */
    fun typeTextAndSubmit(text: String): Boolean {
        if (!typeText(text)) return false
        try { Thread.sleep(250L) } catch (_: Exception) {}
        return pressEnterOnInput()
    }

    private fun findEditableNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable && node.isVisibleToUser && node.isEnabled) return node

        for (i in 0 until node.childCount) {
            findEditableNode(node.getChild(i))?.let { return it }
        }
        return null
    }

    fun scrollForward(): Boolean {
        val root = rootInActiveWindow ?: return false
        return findScrollable(root)?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) ?: false
    }

    fun scrollBackward(): Boolean {
        val root = rootInActiveWindow ?: return false
        return findScrollable(root)?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) ?: false
    }

    private fun findScrollable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        val candidates = mutableListOf<Pair<Int, AccessibilityNodeInfo>>()
        collectScrollable(node, candidates)
        return candidates.maxByOrNull { it.first }?.second
    }

    private fun collectScrollable(
        node: AccessibilityNodeInfo?,
        out: MutableList<Pair<Int, AccessibilityNodeInfo>>
    ) {
        if (node == null || out.size >= 80) return
        if (node.isScrollable && node.isVisibleToUser && node.isEnabled) {
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            val area = if (bounds.isEmpty) 0 else bounds.width() * bounds.height()
            if (area > 0) out.add(area to node)
        }
        for (i in 0 until node.childCount) {
            collectScrollable(node.getChild(i), out)
        }
    }

    fun pressBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)
    fun pressHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)
    fun pressRecents(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)

    /**
     * Captures a single lightweight JPEG screenshot on Android 11+ (no continuous streaming,
     * zero MediaProjection popup, tiny token footprint: max 720px wide, quality 55%).
     */
    fun captureScreenBase64Jpeg(maxWidth: Int = 720, quality: Int = 55): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val latch = CountDownLatch(1)
        var encoded: String? = null
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        try {
                            val hw = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                            result.hardwareBuffer.close()
                            if (hw != null) {
                                val soft = hw.copy(Bitmap.Config.ARGB_8888, false)
                                hw.recycle()
                                if (soft != null) {
                                    val scaled = if (soft.width > maxWidth) {
                                        val ratio = maxWidth.toFloat() / soft.width.toFloat()
                                        val newH = (soft.height * ratio).toInt().coerceAtLeast(1)
                                        Bitmap.createScaledBitmap(soft, maxWidth, newH, true).also {
                                            if (it !== soft) soft.recycle()
                                        }
                                    } else {
                                        soft
                                    }
                                    val baos = ByteArrayOutputStream()
                                    scaled.compress(Bitmap.CompressFormat.JPEG, quality, baos)
                                    scaled.recycle()
                                    encoded = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                                }
                            }
                        } catch (_: Throwable) {
                            encoded = null
                        } finally {
                            latch.countDown()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        latch.countDown()
                    }
                }
            )
            latch.await(2500L, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
            return null
        }
        return encoded
    }
}
