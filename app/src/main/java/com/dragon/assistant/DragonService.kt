package com.dragon.assistant

import android.Manifest
import android.animation.ValueAnimator
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.app.Notification
import android.content.BroadcastReceiver
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.AlarmClock
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.view.animation.DecelerateInterpolator
import android.widget.TextView
import java.util.concurrent.Executors
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.hypot

class DragonService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var memory: DragonMemory
    private lateinit var brain: DragonBrain
    private lateinit var voice: DragonVoice
    private var dragonView: DragonView? = null
    private var overlayRoot: FrameLayout? = null
    private var tapHandle: View? = null
    private var bubbleView: TextView? = null
    private var textInputPanel: LinearLayout? = null
    private var textInputField: EditText? = null
    private var cursorView: MouseCursorView? = null
    private lateinit var handleParams: WindowManager.LayoutParams

    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private var speechRecognizer: SpeechRecognizer? = null
    private var isListening = false
    @Volatile private var agentRunning = false
    @Volatile private var agentCancelRequested = false
    private var cachedAppNames: String = ""

    private val hideBubbleRunnable = Runnable { bubbleView?.visibility = View.GONE }
    private val hideCursorRunnable = Runnable { cursorView?.hideCursor() }

    companion object {
        @Volatile
        var instance: DragonService? = null

        const val ACTION_STOP = "com.dragon.assistant.action.STOP"
        private const val NOTIFICATION_ID = 1
        private const val NOTIFICATION_CHANNEL_ID = "dragon_assistant_channel"
    }

    /** مؤشر ماوس كمبيوتر حقيقي (سهم أبيض بحدود سوداء + حلقة ضغط ذهبية) */
    private class MouseCursorView(context: Context) : View(context) {
        private val d = resources.displayMetrics.density
        private var cx = -100f
        private var cy = -100f
        private var visible = false
        private var ripple = 0f
        private val arrow = Path().apply {
            moveTo(0f, 0f)
            lineTo(0f, 22f * d)
            lineTo(5.5f * d, 16.5f * d)
            lineTo(9.5f * d, 24.5f * d)
            lineTo(13f * d, 23f * d)
            lineTo(9f * d, 15f * d)
            lineTo(16f * d, 15f * d)
            close()
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f * d
            strokeJoin = Paint.Join.ROUND
            color = Color.BLACK
        }
        private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f * d
            color = Color.parseColor("#FFB300")
        }

        fun moveToAndClick(tx: Float, ty: Float, onArrived: () -> Unit) {
            // Convert true physical screen coordinates to this overlay view's exact local coords
            // so the visible arrow tip lands pixel-perfect on the real tap point (0px drift on MIUI!).
            val loc = IntArray(2)
            getLocationOnScreen(loc)
            val localTx = tx - loc[0]
            val localTy = ty - loc[1]
            if (cx < 0f) {
                cx = width / 2f
                cy = height / 2f
            }
            val sx = cx
            val sy = cy
            visible = true
            var arrivalSent = false
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 320L
                interpolator = DecelerateInterpolator()
                addUpdateListener { anim ->
                    val f = anim.animatedValue as Float
                    cx = sx + (localTx - sx) * f
                    cy = sy + (localTy - sy) * f
                    ripple = if (f > 0.7f) (f - 0.7f) / 0.3f else 0f
                    invalidate()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (!arrivalSent) {
                            arrivalSent = true
                            cx = localTx
                            cy = localTy
                            ripple = 1f
                            invalidate()
                            onArrived()
                        }
                    }
                })
                start()
            }
        }

        fun hideCursor() {
            visible = false
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (!visible) return
            if (ripple > 0f) {
                ripplePaint.alpha = ((1f - ripple) * 230).toInt()
                canvas.drawCircle(cx, cy, (10f + ripple * 26f) * d, ripplePaint)
            }
            canvas.save()
            canvas.translate(cx, cy)
            canvas.drawPath(arrow, fillPaint)
            canvas.drawPath(arrow, strokePaint)
            canvas.restore()
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        startAsForeground()

        // Fail closed: never create overlay windows if the user revoked the permission.
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }

        memory = DragonMemory(this)
        brain = DragonBrain(memory)
        voice = DragonVoice(this, memory)

        /*
         * SAFETY FIX:
         * Use one non-touchable full-screen overlay instead of separate full-screen
         * dragon and cursor windows plus a separate bubble window. Android 12+
         * combines the opacity of overlapping application overlays when deciding
         * whether pass-through touches are trusted. Keep this single pass-through
         * window below the platform's default 0.8 obscuring-opacity threshold.
         */
        val overlayParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            alpha = 0.75f
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        val dragon = DragonView(this)
        val cursor = MouseCursorView(this)
        dragonView = dragon
        cursorView = cursor
        val root = FrameLayout(this).apply {
            addView(
                dragon,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            addView(
                cursor,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
        }
        overlayRoot = root
        try {
            windowManager.addView(root, overlayParams)
        } catch (_: RuntimeException) {
            stopSelf()
            return
        }

        val (screenW, screenH) = getRealScreenSize()
        val density = resources.displayMetrics.density
        val hitSize = (72 * density).toInt()
        val padX = (6 * density).toInt()
        val padTop = (28 * density).toInt()
        val padBottom = (8 * density).toInt()

        handleParams = WindowManager.LayoutParams(
            hitSize,
            hitSize,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = screenW - hitSize - padX
            y = screenH - hitSize - padBottom
        }

        dragonView?.setRestPosition(
            handleParams.x + hitSize / 2f,
            handleParams.y + hitSize / 2f
        )

        setupBubble(screenW, density)
        loadInstalledAppNames()

        val dragThreshold = 12f * density
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var isDragging = false
        var longPressTriggered = false
        val longPressRunnable = Runnable {
            if (!isDragging) {
                longPressTriggered = true
                showTextInput()
            }
        }

        val handle = View(this).apply {
            setOnTouchListener { _, event ->
                if (isSelfTouching) return@setOnTouchListener false
                val (sw, sh) = getRealScreenSize()
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downRawX = event.rawX
                        downRawY = event.rawY
                        startX = handleParams.x
                        startY = handleParams.y
                        isDragging = false
                        longPressTriggered = false
                        handler.removeCallbacks(longPressRunnable)
                        handler.postDelayed(longPressRunnable, 550L)
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = event.rawX - downRawX
                        val dy = event.rawY - downRawY
                        if (!isDragging && hypot(dx, dy) >= dragThreshold) {
                            isDragging = true
                            handler.removeCallbacks(longPressRunnable)
                        }
                        if (isDragging) {
                            handleParams.x = (startX + dx.toInt()).coerceIn(0, sw - hitSize)
                            handleParams.y = (startY + dy.toInt()).coerceIn(0, sh - hitSize)
                            windowManager.updateViewLayout(this, handleParams)
                            dragonView?.setRestPosition(
                                handleParams.x + hitSize / 2f,
                                handleParams.y + hitSize / 2f
                            )
                        }
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        handler.removeCallbacks(longPressRunnable)
                        if (isDragging) {
                            val centerX = handleParams.x + hitSize / 2f
                            val centerY = handleParams.y + hitSize / 2f
                            handleParams.x = if (centerX < sw / 2f) padX else (sw - hitSize - padX)
                            handleParams.y = if (centerY < sh / 2f) padTop else (sh - hitSize - padBottom)
                            windowManager.updateViewLayout(this, handleParams)
                            dragonView?.setRestPosition(
                                handleParams.x + hitSize / 2f,
                                handleParams.y + hitSize / 2f
                            )
                        } else if (!longPressTriggered && event.actionMasked == MotionEvent.ACTION_UP) {
                            if (agentRunning) {
                                agentCancelRequested = true
                                voice.stop()
                                cursorView?.hideCursor()
                                showBubble("تمام، وقّفت المهمة الحالية.", 2500L)
                            } else {
                                dragonView?.triggerFlight()
                                startListening()
                            }
                        }
                        isDragging = false
                        true
                    }
                    else -> false
                }
            }
        }
        tapHandle = handle
        try {
            windowManager.addView(handle, handleParams)
        } catch (_: RuntimeException) {
            stopSelf()
            return
        }
    }

    /** Opens a real editable overlay panel; this path never starts speech recognition. */
    private fun showTextInput() {
        handler.post {
            if (textInputPanel != null || !Settings.canDrawOverlays(this)) return@post
            val density = resources.displayMetrics.density
            val panel = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding((16 * density).toInt(), (14 * density).toInt(), (16 * density).toInt(), (12 * density).toInt())
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#F21B1920"))
                    cornerRadius = 20f * density
                    setStroke((1.5f * density).toInt(), Color.parseColor("#FFFFB300"))
                }
            }
            val title = TextView(this).apply {
                text = "اكتب أمرك للتنين"
                setTextColor(Color.WHITE)
                textSize = 16f
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, (10 * density).toInt())
            }
            val input = EditText(this).apply {
                hint = "اكتب ما تريد أن أنفذه..."
                setTextColor(Color.WHITE)
                setHintTextColor(Color.LTGRAY)
                textSize = 16f
                minLines = 2
                maxLines = 4
                gravity = Gravity.TOP or Gravity.START
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                imeOptions = EditorInfo.IME_ACTION_SEND
                setPadding((10 * density).toInt(), (8 * density).toInt(), (10 * density).toInt(), (8 * density).toInt())
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#FF302D35"))
                    cornerRadius = 12f * density
                    setStroke((1 * density).toInt(), Color.parseColor("#FF77717F"))
                }
            }
            val buttons = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            val cancel = Button(this).apply { text = "إلغاء" }
            val send = Button(this).apply { text = "إرسال" }
            buttons.addView(cancel, LinearLayout.LayoutParams(0, (48 * density).toInt(), 1f).apply { marginEnd = (6 * density).toInt() })
            buttons.addView(send, LinearLayout.LayoutParams(0, (48 * density).toInt(), 1f).apply { marginStart = (6 * density).toInt() })
            panel.addView(title, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            panel.addView(input, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            panel.addView(buttons, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = (8 * density).toInt() })

            val params = WindowManager.LayoutParams(
                (resources.displayMetrics.widthPixels - 32 * density).toInt(),
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.CENTER
                softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            }
            try {
                windowManager.addView(panel, params)
                textInputPanel = panel
                textInputField = input
                input.requestFocus()
                val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
                input.post { imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT) }
                val submit = {
                    val command = input.text?.toString()?.trim().orEmpty()
                    closeTextInput()
                    if (command.isNotEmpty()) runAgentLoop(command)
                }
                send.setOnClickListener { submit() }
                cancel.setOnClickListener { closeTextInput() }
                input.setOnEditorActionListener { _, actionId, _ ->
                    if (actionId == EditorInfo.IME_ACTION_SEND) { submit(); true } else false
                }
            } catch (_: RuntimeException) {
                textInputPanel = null
                textInputField = null
                showBubble("تعذر فتح لوحة الكتابة. تحقق من صلاحية الظهور فوق التطبيقات.", 4500L)
            }
        }
    }

    private fun closeTextInput() {
        val field = textInputField
        if (field != null) {
            runCatching {
                val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
                imm.hideSoftInputFromWindow(field.windowToken, 0)
            }
        }
        removeViewSafely(textInputPanel)
        textInputPanel = null
        textInputField = null
    }

    private fun loadInstalledAppNames() {
        executor.execute {
            runCatching {
                val pm = packageManager
                val apps = pm.getInstalledApplications(0)
                    .filter { pm.getLaunchIntentForPackage(it.packageName) != null }
                    .mapNotNull { pm.getApplicationLabel(it)?.toString()?.trim() }
                    .distinct()
                    .take(90)
                cachedAppNames = apps.joinToString(", ")
            }
        }
    }

    private fun getRealScreenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val dm = resources.displayMetrics
            dm.widthPixels to dm.heightPixels
        }
    }

    private fun setupBubble(screenW: Int, density: Float) {
        val bg = GradientDrawable().apply {
            setColor(Color.parseColor("#F2161419"))
            cornerRadius = 18f * density
            setStroke((1.5f * density).toInt(), Color.parseColor("#FFB300"))
        }
        bubbleView = TextView(this).apply {
            background = bg
            setTextColor(Color.WHITE)
            textSize = 14.5f
            maxWidth = (screenW * 0.88f).toInt()
            gravity = Gravity.CENTER
            setPadding(
                (20 * density).toInt(),
                (14 * density).toInt(),
                (20 * density).toInt(),
                (14 * density).toInt()
            )
            visibility = View.GONE
        }
        // Bubble is a child of the single shared overlay window, not a new
        // overlapping TYPE_APPLICATION_OVERLAY window.
        val bubbleLayoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL
        ).apply {
            topMargin = (52 * density).toInt()
        }
        val root = overlayRoot ?: return
        val bubble = bubbleView ?: return
        root.addView(bubble, bubbleLayoutParams)
    }

    private fun showCursorAt(cx: Int, cy: Int, onArrived: () -> Unit = {}) {
        handler.post {
            handler.removeCallbacks(hideCursorRunnable)
            val cursor = cursorView
            if (cursor == null) {
                onArrived()
                return@post
            }
            cursor.moveToAndClick(cx.toFloat(), cy.toFloat()) {
                onArrived()
                handler.postDelayed(hideCursorRunnable, 1500L)
            }
        }
    }

    /** Move the visible pointer first, then send the accessibility tap at that point. */
    private fun tapWithVisibleCursor(
        accessibility: DragonAccessibilityService,
        x: Int,
        y: Int
    ): Boolean {
        val completed = CountDownLatch(1)
        var success = false
        showCursorAt(x, y) {
            success = accessibility.tapAt(x, y)
            completed.countDown()
        }
        return try {
            completed.await(1200L, TimeUnit.MILLISECONDS) && success
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    private fun showBubble(text: String, durationMs: Long = 9000L) {
        handler.post {
            handler.removeCallbacks(hideBubbleRunnable)
            bubbleView?.text = text
            bubbleView?.visibility = View.VISIBLE
            if (durationMs > 0) handler.postDelayed(hideBubbleRunnable, durationMs)
        }
    }

    private fun startListening() {
        voice.stop()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            showBubble("فعّل صلاحية الميكروفون من التطبيق أولاً!", 4000L)
            return
        }
        if (isListening) {
            speechRecognizer?.stopListening()
            isListening = false
            return
        }
        if (speechRecognizer == null) {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) { showBubble("عم أسمعك...", 0L) }
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() { showBubble("عم فكّر...", 0L) }
                    override fun onError(error: Int) {
                        isListening = false
                        val msg = when (error) {
                            SpeechRecognizer.ERROR_NO_MATCH -> "ما فهمت الكلام، احكي بوضوح أو جرّب الضغط المطوّل للكتابة."
                            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "ما سمعت صوت، جرّب اضغط مرة تانية."
                            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "تعذر الاتصال بخدمة التعرف على الصوت، تأكد من الإنترنت."
                            SpeechRecognizer.ERROR_AUDIO -> "في مشكلة بالمايك حالياً."
                            else -> "ما سمعتك (خطأ $error)، جرّب مرة تانية."
                        }
                        showBubble(msg, 3500L)
                    }
                    override fun onResults(results: Bundle?) {
                        isListening = false
                        val heard = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull().orEmpty()
                        if (heard.isNotEmpty()) runAgentLoop(heard)
                        else showBubble("ما سمعت شيء، جرب مرة تانية.", 3000L)
                    }
                    override fun onPartialResults(partialResults: Bundle?) {
                        val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull().orEmpty()
                        if (partial.isNotEmpty()) {
                            showBubble("عم أسمعك: $partial", 0L)
                        }
                    }
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
            }
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ar-SA")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ar")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2400L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1900L)
        }
        isListening = true
        speechRecognizer?.startListening(intent)
    }

    private fun runAgentLoop(heard: String) {
        if (agentRunning) {
            agentCancelRequested = true
            try { Thread.sleep(150L) } catch (_: Exception) {}
        }
        agentRunning = true
        agentCancelRequested = false
        showBubble("سمعتك: $heard", 0L)
        executor.execute {
            try {
            val history = StringBuilder()
            var extraContext = ""
            var finalReply = "تم"
            val maxSteps = 10
            var consecutiveFailures = 0
            var totalFailures = 0
            val seenActions = mutableMapOf<String, Int>()
            val failedList = mutableListOf<String>()
            var activePlan = ""
            var escalateToSmartModel = false
            var pendingScreenshot: String? = null
            var lastScreenFingerprint = ""
            var sameScreenCount = 0

            for (step in 1..maxSteps) {
                if (agentCancelRequested) {
                    finalReply = "تم إيقاف المهمة."
                    break
                }
                val screenText = DragonAccessibilityService.instance?.dumpScreenSummary()
                    ?: "ملاحظة: خدمة إمكانية الوصول غير مفعلة."
                // Hybrid Vision: capture a lightweight JPEG ONLY when explicitly requested,
                // after a failure/stuck step, or on YouTube/Acode where text-only nodes can miss visuals.
                val curPkg = DragonAccessibilityService.instance?.getCurrentPackage()?.lowercase().orEmpty()
                val autoVision = (escalateToSmartModel && (curPkg.contains("youtube") || curPkg.contains("acode") || consecutiveFailures >= 1))
                val shotToSend = pendingScreenshot ?: if (autoVision) {
                    DragonAccessibilityService.instance?.captureScreenBase64Jpeg(720, 55)
                } else null
                pendingScreenshot = null

                val res = brain.processCommand(
                    heard,
                    screenText,
                    history.toString(),
                    cachedAppNames,
                    extraContext,
                    activePlan,
                    failedList.joinToString("\n"),
                    escalateToSmartModel || shotToSend != null,
                    shotToSend
                )
                if (res.plan.isNotBlank()) activePlan = res.plan
                escalateToSmartModel = false
                finalReply = res.reply.ifEmpty { finalReply }

                if (res.action != "reply") {
                    showBubble("خطوة $step: ${res.reply.ifEmpty { res.thought.ifEmpty { res.action } }}", 0L)
                }

                if (agentCancelRequested) {
                    finalReply = "تم إيقاف المهمة."
                    break
                }

                // Loop-guard 1: stop immediately if the agent tries the exact same step 3 times
                if (res.action != "reply" && res.action != "scroll_down" && res.action != "scroll_up") {
                    val actionKey = "${res.action}|${res.param1.trim().lowercase()}|${res.param2.trim()}"
                    val count = (seenActions[actionKey] ?: 0) + 1
                    seenActions[actionKey] = count
                    if (count >= 3) {
                        finalReply = "وقّفت المهمة لأني جرّبت نفس الخطوة 3 مرات وما نفعت."
                        break
                    }
                }

                val executed = if (res.action == "see_screen") {
                    val acc = DragonAccessibilityService.instance
                    if (acc == null) {
                        "accessibility_unavailable"
                    } else {
                        val shot = acc.captureScreenBase64Jpeg(720, 55)
                        if (shot != null) {
                            pendingScreenshot = shot
                            "screenshot_ready"
                        } else {
                            "failed"
                        }
                    }
                } else if (res.action == "read_screen") {
                    val acc = DragonAccessibilityService.instance
                    if (acc == null) {
                        "accessibility_unavailable"
                    } else {
                        val scrolls = res.param1.toIntOrNull()?.coerceIn(0, 3) ?: 2
                        extraContext = acc.readScreenFullText(scrolls)
                        val pkgNow = acc.getCurrentPackage().lowercase()
                        when {
                            pkgNow.contains("acode") && extraContext.length < 120 -> "screen_read_limited_webview"
                            extraContext.isNotBlank() -> "screen_read_ok(${extraContext.length})"
                            else -> "not_found"
                        }
                    }
                } else {
                    executeAction(res)
                }

                val thoughtTag = if (res.thought.isNotBlank()) " [خطة: ${res.thought.take(90)}]" else ""
                history.append("خطوة $step: ${res.action}(${res.param1},${res.param2}) -> $executed$thoughtTag\n")

                val failed = executed == "failed" || executed.endsWith("_failed") ||
                    executed == "not_found" || executed == "invalid_xy" ||
                    executed == "invalid_swipe" || executed == "no_input_field" ||
                    executed == "timer_error" || executed == "alarm_error" ||
                    executed == "accessibility_unavailable" || executed == "app_not_found" ||
                    executed == "app_launch_failed"

                if (executed == "timer_requested") finalReply = "أرسلت طلب ضبط المؤقت إلى تطبيق الساعة."
                if (executed == "alarm_requested") finalReply = "أرسلت طلب ضبط المنبه إلى تطبيق الساعة."

                if (failed) {
                    consecutiveFailures++
                    totalFailures++
                    escalateToSmartModel = true
                    failedList.add("- ${res.action}(${res.param1}) -> $executed")
                    val hardStop = executed == "accessibility_unavailable" ||
                        executed == "timer_error" || executed == "alarm_error" ||
                        consecutiveFailures >= 2 || totalFailures >= 4
                    if (hardStop) {
                        finalReply = when (executed) {
                            "not_found" -> "ما لقيت العنصر المطلوب على الشاشة بعد عدة محاولات."
                            "no_input_field" -> "ما لقيت خانة كتابة صالحة على الشاشة."
                            "accessibility_unavailable" -> "خدمة التحكم بالشاشة غير مفعّلة حالياً."
                            "app_not_found" -> "ما لقيت التطبيق المطلوب بين التطبيقات المثبتة."
                            "app_launch_failed" -> "لقيت التطبيق لكن تعذر تشغيله."
                            else -> "تعذر تنفيذ الخطوة ($executed)، لذلك أوقفت العملية."
                        }
                        break
                    }
                    // Self-recovery: hint the brain to try search, scroll, or another visible element
                    history.append("ملاحظة: الخطوة فشلت ($executed). جرّب طريقة أخرى مثل البحث أو التمرير أو اختيار عنصر مختلف من الشاشة الحالية.\n")
                    try { Thread.sleep(650L) } catch (_: Exception) { break }
                    continue
                } else {
                    consecutiveFailures = 0
                }

                if (res.done || res.action == "reply") {
                    break
                }
                val waitMs = when (res.action) {
                    "web_search" -> 1100L
                    "preview_project" -> 900L
                    "write_project", "github_list", "github_read", "github_write", "github_delete", "read_preview_errors" -> 180L
                    "launch_app" -> 900L
                    "timer", "alarm" -> 650L
                    "home", "recents" -> 650L
                    "read_screen", "see_screen" -> 120L
                    else -> 420L
                }
                try { Thread.sleep(waitMs) } catch (_: Exception) { break }

                // Loop-guard 2: stop if the screen stays frozen across 3 non-scroll steps
                if (res.action != "type" && res.action != "read_screen" && res.action != "launch_app") {
                    val afterFp = DragonAccessibilityService.instance?.dumpScreenSummary()?.take(260).orEmpty()
                    if (afterFp.isNotEmpty() && afterFp == lastScreenFingerprint) {
                        sameScreenCount++
                        escalateToSmartModel = true
                        history.append("تنبيه: الشاشة لم تتغيّر بعد الخطوة السابقة — جرّب عنصراً آخر أو طريقة مختلفة.\n")
                        if (sameScreenCount >= 3) {
                            finalReply = "الشاشة ما عم تتغيّر، فوقّفت المهمة بدل ما ضل عيد."
                            break
                        }
                    } else {
                        sameScreenCount = 0
                        lastScreenFingerprint = afterFp
                    }
                }
            }

            val finalPkg = DragonAccessibilityService.instance?.getCurrentPackage().orEmpty()
            val lastStepSummary = history.toString().lines().lastOrNull { it.isNotBlank() }.orEmpty().take(200)
            memory.addConversationTurn(heard, finalReply, finalPkg, lastStepSummary)
            showBubble(finalReply, 13000L)
            if (memory.voiceEnabled && !agentCancelRequested) {
                voice.speakNatural(finalReply) { err ->
                    showBubble("$finalReply\n($err)", 10000L)
                }
            }
            } finally {
                agentRunning = false
                agentCancelRequested = false
            }
        }
    }

    private fun normalizeAppLabel(value: String): String {
        return value.lowercase()
            .replace("أ", "ا").replace("إ", "ا").replace("آ", "ا")
            .replace("ى", "ي").replace("ة", "ه")
            .replace(Regex("[^\\p{L}\\p{N}]"), "")
    }

    private fun launchAppByName(requestedName: String): String {
        val cleaned = requestedName.trim()
            .replace(Regex("^(?:افتح|شغل|شغّل)\\s+"), "")
            .replace(Regex("^(?:لي|لى|لنا|تطبيق|برنامج)\\s+"), "")
            .replace(Regex("^(?:تطبيق|برنامج)\\s+"), "")
            .trim()
        val wantedRaw = normalizeAppLabel(cleaned)
        if (wantedRaw.isBlank()) return "app_not_found"
        val wanted = wantedRaw.removePrefix("ال").ifBlank { wantedRaw }

        val aliasGroups = listOf(
            listOf("واتساب", "واتس", "واتساباصلي", "whatsapp") to listOf("com.whatsapp", "com.whatsapp.w4b"),
            listOf("اكود", "ايكود", "كود", "acode") to listOf("com.foxdebug.acode", "com.foxdebug.acodefree"),
            listOf("يوتيوب", "youtube") to listOf("com.google.android.youtube"),
            listOf("كروم", "جوجلكروم", "chrome") to listOf("com.android.chrome"),
            listOf("تيليجرام", "تلغرام", "تلجرام", "telegram") to listOf("org.telegram.messenger"),
            listOf("انستا", "انستقرام", "انستغرام", "instagram") to listOf("com.instagram.android"),
            listOf("فيسبوك", "فيس", "facebook") to listOf("com.facebook.katana", "com.facebook.lite"),
            listOf("ماسنجر", "messenger") to listOf("com.facebook.orca", "com.facebook.mlite"),
            listOf("تيكتوك", "تيك", "tiktok") to listOf("com.zhiliaoapp.musically", "com.ss.android.ugc.trill"),
            listOf("سناب", "سنابشات", "snapchat") to listOf("com.snapchat.android"),
            listOf("اعدادات", "ضبط", "settings") to listOf("com.android.settings"),
            listOf("كاميرا", "camera") to listOf("com.android.camera", "com.google.android.GoogleCamera"),
            listOf("معرض", "صور", "استوديو", "gallery") to listOf("com.miui.gallery", "com.google.android.apps.photos"),
            listOf("ملفات", "مديرملفات", "files") to listOf("com.mi.android.globalFileexplorer", "com.google.android.apps.nbu.files"),
            listOf("متجر", "جوجلبلاي", "بلايستور", "playstore", "play") to listOf("com.android.vending"),
            listOf("ساعه", "منبه", "clock") to listOf("com.android.deskclock", "com.google.android.deskclock"),
            listOf("حاسبه", "calculator") to listOf("com.miui.calculator", "com.google.android.calculator"),
            listOf("خرائط", "ماب", "maps") to listOf("com.google.android.apps.maps"),
            listOf("جيميل", "بريد", "ايميل", "gmail") to listOf("com.google.android.gm"),
            listOf("هاتف", "اتصال", "phone") to listOf("com.google.android.dialer", "com.android.contacts"),
            listOf("رسائل", "messages", "sms") to listOf("com.google.android.apps.messaging", "com.android.mms"),
            listOf("جيتهاب", "قيتهاب", "github") to listOf("com.github.android"),
            listOf("امتي", "متمانجر", "mtmanager") to listOf("bin.mt.plus", "bin.mt.plus.canary")
        )

        val officialPrefixes = setOf(
            "com.whatsapp", "com.foxdebug.acode", "com.google.android.", "com.android.",
            "org.telegram.messenger", "com.instagram.android", "com.facebook.katana",
            "com.facebook.orca", "com.miui.", "com.mi.android.", "com.github.android",
            "com.zhiliaoapp.musically", "com.snapchat.android", "bin.mt.plus"
        )
        val junkWords = listOf("clone", "dual", "plugin", "helper", "addon", "widget", "service", "lite", "beta", "canary", "test")

        val pm = packageManager
        val apps = runCatching {
            pm.getInstalledApplications(PackageManager.GET_META_DATA)
                .filter { pm.getLaunchIntentForPackage(it.packageName) != null }
        }.getOrDefault(emptyList())

        val candidatePackages = aliasGroups.firstOrNull { (keys, _) ->
            keys.any { k ->
                val nk = normalizeAppLabel(k).removePrefix("ال")
                nk == wanted || nk == wantedRaw
            }
        }?.second

        val match = if (candidatePackages != null) {
            // Respect priority order inside candidatePackages (main official app ALWAYS beats W4B/Lite/Free)
            candidatePackages.firstNotNullOfOrNull { pkg -> apps.firstOrNull { it.packageName == pkg } }
        } else {
            apps.mapNotNull { info ->
                val labelRaw = normalizeAppLabel(pm.getApplicationLabel(info).toString())
                val label = labelRaw.removePrefix("ال").ifBlank { labelRaw }
                val pkgLower = info.packageName.lowercase()

                var score = when {
                    labelRaw == wantedRaw || label == wanted -> 1000
                    pkgLower == wantedRaw -> 950
                    label.startsWith(wanted) && wanted.length >= 2 -> 760 - label.length
                    wanted.length >= 3 && label.contains(wanted) -> 520 - label.length
                    label.length >= 4 && wanted.contains(label) -> 260 + label.length
                    else -> 0
                }
                if (score <= 0) return@mapNotNull null

                if (officialPrefixes.any { pkgLower.startsWith(it) || pkgLower == it }) score += 120
                if (junkWords.any { w -> pkgLower.contains(w) && !wantedRaw.contains(w) }) score -= 140
                score to info
            }.maxByOrNull { it.first }?.second
        } ?: return "app_not_found"

        val launchIntent = pm.getLaunchIntentForPackage(match.packageName)
            ?: return "app_not_found"
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return if (runCatching { startActivity(launchIntent) }.isSuccess) {
            "app_launched(${match.packageName})"
        } else {
            "app_launch_failed"
        }
    }



    @Volatile
    var isSelfTouching: Boolean = false

    fun setTouchPassThrough(enabled: Boolean) {
        isSelfTouching = enabled
        handler.post {
            val handle = tapHandle ?: return@post
            val lp = handle.layoutParams as? WindowManager.LayoutParams ?: return@post
            val newFlags = if (enabled) {
                lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            } else {
                lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            }
            if (newFlags != lp.flags) {
                lp.flags = newFlags
                runCatching { windowManager.updateViewLayout(handle, lp) }
            }
        }
    }

    private fun openGoogleSearch(query: String): String {
        val q = query.trim()
        if (q.isEmpty()) return "failed"
        return try {
            val uri = android.net.Uri.parse("https://www.google.com/search?q=" + android.net.Uri.encode(q))
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            memory.lastActionSummary = "بحث جوجل: $q"
            "search_opened"
        } catch (_: Exception) {
            "failed"
        }
    }

    private fun executeAction(res: BrainAction): String {
        val acc = DragonAccessibilityService.instance
        return when (res.action) {
            "web_search" -> openGoogleSearch(res.param1)
            "write_project" -> {
                val pr = DragonTools.generateAndSaveProject(
                    context = this,
                    memory = memory,
                    projectName = res.param1.ifBlank { "dragon-app" },
                    spec = res.param2.ifBlank { res.reply },
                    existingErrors = ProjectPreviewActivity.lastConsoleErrors
                )
                if (pr.ok) "project_saved:${pr.message}" else "failed:${pr.message}"
            }
            "preview_project" -> {
                val file = DragonTools.resolveProjectFile(this, res.param1, memory.lastProjectPath)
                if (file != null && file.exists()) {
                    val i = Intent(this, ProjectPreviewActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        putExtra(ProjectPreviewActivity.EXTRA_FILE_PATH, file.absolutePath)
                        putExtra(ProjectPreviewActivity.EXTRA_TITLE, file.parentFile?.name ?: "معاينة")
                    }
                    startActivity(i)
                    "preview_opened:${file.name}"
                } else {
                    "not_found"
                }
            }
            "read_preview_errors" -> {
                val errs = ProjectPreviewActivity.lastConsoleErrors
                if (errs.isBlank()) "no_js_errors" else "js_errors:$errs"
            }
            "open_in_acode" -> {
                val launched = launchAppByName("Acode")
                launched
            }
            "github_list" -> {
                val repo = res.param1.ifBlank { memory.githubRepo }
                DragonTools.githubList(repo, res.param2, memory.githubToken)
            }
            "github_read" -> {
                val repo = res.param1.ifBlank { memory.githubRepo }
                DragonTools.githubReadFile(repo, res.param2, memory.githubToken)
            }
            "github_write" -> {
                val repo = memory.githubRepo
                DragonTools.githubWriteFile(repo, res.param1, res.param2, "Updated by DragonAssistant", memory.githubToken)
            }
            "github_delete" -> {
                val repo = memory.githubRepo
                DragonTools.githubDeleteFile(repo, res.param1, res.param2.ifBlank { "Deleted by DragonAssistant" }, memory.githubToken)
            }
            "launch_app" -> launchAppByName(res.param1)
            "remember" -> {
                if (res.param1.isNotEmpty() && res.param2.isNotEmpty()) {
                    memory.saveAlias(res.param1, res.param2)
                }
                "saved"
            }
            "timer" -> {
                val rawNum = Regex("\\d+").find(res.param1)?.value?.toIntOrNull() ?: 60
                val low = res.param1.lowercase()
                val secs = when {
                    low.contains("ساع") || low.contains("hour") -> rawNum * 3600
                    low.contains("دقيق") || low.contains("دقاي") || low.contains("min") -> rawNum * 60
                    else -> rawNum
                }
                val label = res.param2.ifEmpty { "تذكير التنين" }
                if (secs !in 1..86400) return "timer_error"
                val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                    putExtra(AlarmClock.EXTRA_LENGTH, secs)
                    putExtra(AlarmClock.EXTRA_MESSAGE, label)
                    putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (runCatching { startActivity(intent) }.isSuccess) "timer_requested" else "timer_error"
            }
            "alarm" -> {
                val hour = res.param1.toIntOrNull() ?: 7
                val min = res.param2.toIntOrNull() ?: 0
                if (hour !in 0..23 || min !in 0..59) return "alarm_error"
                val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                    putExtra(AlarmClock.EXTRA_HOUR, hour)
                    putExtra(AlarmClock.EXTRA_MINUTES, min)
                    putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (runCatching { startActivity(intent) }.isSuccess) "alarm_requested" else "alarm_error"
            }
            "tap_send" -> {
                if (acc == null) return "accessibility_unavailable"
                val pt = acc.findSendButtonCenter()
                    ?: acc.findClickableCenter("إرسال")
                    ?: acc.findClickableCenter("Send")
                if (pt != null) {
                    if (tapWithVisibleCursor(acc, pt.first, pt.second)) {
                        "sent_clicked(${pt.first},${pt.second})"
                    } else "tap_failed"
                } else "not_found"
            }
            "tap" -> {
                if (acc == null) return "accessibility_unavailable"
                val lowerP1 = res.param1.trim().lowercase()
                val isSendTap = lowerP1 == "ارسال" || lowerP1 == "إرسال" || lowerP1 == "send" || lowerP1.contains("id:send")
                val pt = if (isSendTap) {
                    acc.findSendButtonCenter() ?: acc.findClickableCenter(res.param1)
                } else {
                    acc.findClickableCenter(res.param1)
                }
                if (pt != null) {
                    if (tapWithVisibleCursor(acc, pt.first, pt.second)) {
                        "clicked(${pt.first},${pt.second})"
                    } else "tap_failed"
                } else "not_found"
            }
            "tap_xy" -> {
                if (acc == null) return "accessibility_unavailable"
                val x = res.param1.toIntOrNull()
                val y = res.param2.toIntOrNull()
                if (x != null && y != null) {
                    if (tapWithVisibleCursor(acc, x, y)) "tapped($x,$y)" else "tap_failed"
                } else "invalid_xy"
            }
            "swipe" -> {
                if (acc == null) return "accessibility_unavailable"
                val p1 = res.param1.split(",").mapNotNull { it.trim().toFloatOrNull() }
                val p2 = res.param2.split(",").mapNotNull { it.trim().toFloatOrNull() }
                if (p1.size == 2 && p2.size == 2 && acc != null) {
                    showCursorAt(p2[0].toInt(), p2[1].toInt())
                    if (acc.swipe(p1[0], p1[1], p2[0], p2[1])) "swiped" else "swipe_failed"
                } else "invalid_swipe"
            }
            "type" -> if (acc == null) "accessibility_unavailable" else if (acc.typeText(res.param1)) "typed" else "no_input_field"
            "type_submit" -> {
                if (acc == null) "accessibility_unavailable"
                else if (acc.typeTextAndSubmit(res.param1)) "typed_and_submitted"
                else if (acc.typeText(res.param1)) "typed_only"
                else "no_input_field"
            }
            "press_enter" -> if (acc == null) "accessibility_unavailable" else if (acc.pressEnterOnInput()) "enter_ok" else "enter_failed"
            "scroll_down" -> if (acc == null) "accessibility_unavailable" else if (acc.scrollForward()) "scrolled" else "failed"
            "scroll_up" -> if (acc == null) "accessibility_unavailable" else if (acc.scrollBackward()) "scrolled" else "failed"
            "wait" -> {
                val ms = res.param1.toLongOrNull()?.coerceIn(300L, 3000L) ?: 1000L
                try { Thread.sleep(ms) } catch (_: Exception) {}
                "waited(${ms}ms)"
            }
            "back" -> if (acc == null) "accessibility_unavailable" else if (acc.pressBack()) "back_ok" else "failed"
            "home" -> if (acc == null) "accessibility_unavailable" else if (acc.pressHome()) "home_ok" else "failed"
            "recents" -> if (acc == null) "accessibility_unavailable" else if (acc.pressRecents()) "recents_ok" else "failed"
            else -> "replied"
        }
    }

    private fun startAsForeground() {
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            "Dragon Assistant",
            NotificationManager.IMPORTANCE_LOW
        )
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)

        val stopIntent = Intent(this, DragonStopReceiver::class.java)
        val stopPendingIntent = PendingIntent.getBroadcast(
            this,
            1001,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopAction = Notification.Action.Builder(
            android.R.drawable.ic_menu_close_clear_cancel,
            "إيقاف فوري",
            stopPendingIntent
        ).build()

        val notification = Notification.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle("التنين المساعد نشط")
            .setContentText("يمكنك إيقاف التنين فوراً من هذا الإشعار")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .addAction(stopAction)
            .build()

        when {
            Build.VERSION.SDK_INT >= 34 -> startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
            Build.VERSION.SDK_INT >= 29 -> startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
            else -> startForeground(NOTIFICATION_ID, notification)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_NOT_STICKY
    }

    private fun removeViewSafely(view: View?) {
        if (view == null || !::windowManager.isInitialized) return
        runCatching { windowManager.removeViewImmediate(view) }
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        handler.removeCallbacksAndMessages(null)
        runCatching { speechRecognizer?.cancel() }
        runCatching { speechRecognizer?.destroy() }
        speechRecognizer = null
        isListening = false
        runCatching { voice.release() }
        runCatching { executor.shutdownNow() }
        runCatching { dragonView?.stopAnimation() }

        // Remove the touch handle and the one shared visual overlay independently.
        closeTextInput()
        removeViewSafely(tapHandle)
        removeViewSafely(overlayRoot)

        tapHandle = null
        overlayRoot = null
        bubbleView = null
        cursorView = null
        dragonView = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}


/** Explicit notification action that stops the service without starting it again. */
class DragonStopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        context.stopService(Intent(context, DragonService::class.java))
    }
}
