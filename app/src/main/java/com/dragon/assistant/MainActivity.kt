package com.dragon.assistant

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var memory: DragonMemory
    private lateinit var badgeOverlay: TextView
    private lateinit var badgeMic: TextView
    private lateinit var badgeAccess: TextView
    private lateinit var badgeKeys: TextView
    private lateinit var voiceToggleBtn: Button
    private lateinit var memoryCountText: TextView
    private lateinit var aliasListContainer: LinearLayout
    private lateinit var voiceButtons: MutableMap<String, Button>
    private lateinit var engineButtons: MutableMap<String, Button>
    private lateinit var edgeVoiceButtons: MutableMap<String, Button>
    private lateinit var voiceStatusText: TextView
    private lateinit var voiceTester: DragonVoice
    private lateinit var statusFooter: TextView

    private var pendingDragonStart = false
    private val availableEngines = listOf(
        "android" to "أندرويد\nمضمون 100%",
        "edge" to "Edge Neural\nعصبي مجاني",
        "gemini" to "Gemini TTS\nحصة محدودة"
    )
    private val edgeVoices = listOf(
        "ar-SY-LaithNeural" to "ليث\nسوري",
        "ar-SY-AmanyNeural" to "أماني\nسورية",
        "ar-JO-TaimNeural" to "تيم\nأردني",
        "ar-SA-HamedNeural" to "حامد\nسعودي",
        "ar-EG-ShakirNeural" to "شاكر\nمصري",
        "ar-LB-RamiNeural" to "رامي\nلبناني"
    )
    private val availableVoices = listOf("Puck", "Charon", "Fenrir", "Kore", "Aoede", "Zephyr")
    private val voiceHints = mapOf(
        "Puck" to "حيوي",
        "Charon" to "عميق",
        "Fenrir" to "قوي",
        "Kore" to "هادئ",
        "Aoede" to "ناعم",
        "Zephyr" to "سلس"
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        memory = DragonMemory(this)
        voiceTester = DragonVoice(this, memory)
        voiceButtons = mutableMapOf()
        engineButtons = mutableMapOf()
        edgeVoiceButtons = mutableMapOf()

        // Make status/navigation bars match the dark obsidian canvas
        window.statusBarColor = Color.parseColor("#0B0D12")
        window.navigationBarColor = Color.parseColor("#0B0D12")

        val d = resources.displayMetrics.density
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0B0D12"))
            isVerticalScrollBarEnabled = false
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding((18 * d).toInt(), (24 * d).toInt(), (18 * d).toInt(), (30 * d).toInt())
        }

        // ===== HERO HEADER =====
        val heroCard = makeCard("#141821", "#3A2D12", d).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding((18 * d).toInt(), (22 * d).toInt(), (18 * d).toInt(), (18 * d).toInt())
        }
        heroCard.addView(TextView(this).apply {
            text = "🐉  التنين المساعد"
            textSize = 26f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#FFC107"))
            gravity = Gravity.CENTER
        })
        heroCard.addView(TextView(this).apply {
            text = "الإصدار 3.0  •  وكيل ذكي مفكّر + صانع مشاريع + GitHub"
            textSize = 12.5f
            setTextColor(Color.parseColor("#9CA3AF"))
            gravity = Gravity.CENTER
            setPadding(0, (6 * d).toInt(), 0, (14 * d).toInt())
        })

        // Live 2x2 status badge grid
        val badgeRow1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val badgeRow2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, (8 * d).toInt(), 0, 0)
        }
        badgeOverlay = makeBadge(d)
        badgeMic = makeBadge(d)
        badgeAccess = makeBadge(d)
        badgeKeys = makeBadge(d)
        badgeRow1.addView(badgeOverlay, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = (6 * d).toInt() })
        badgeRow1.addView(badgeMic, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = (6 * d).toInt() })
        badgeRow2.addView(badgeAccess, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = (6 * d).toInt() })
        badgeRow2.addView(badgeKeys, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = (6 * d).toInt() })
        heroCard.addView(badgeRow1, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        heroCard.addView(badgeRow2, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(heroCard, marginBottom(d, 14))

        // ===== PRIMARY LAUNCH / STOP BAR =====
        val actionRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val startBtn = makePillButton("تشغيل التنين 🐉", "#D97706", "#F59E0B", d, bold = true) {
            handleStartDragon()
        }
        val stopBtn = makePillButton("إيقاف", "#232936", "#374151", d) {
            stopService(Intent(this, DragonService::class.java))
            statusFooter.text = "تم إرسال أمر إيقاف التنين."
            Toast.makeText(this, "تم إيقاف التنين", Toast.LENGTH_SHORT).show()
        }
        actionRow.addView(startBtn, LinearLayout.LayoutParams(0, (52 * d).toInt(), 2.2f).apply { marginEnd = (8 * d).toInt() })
        actionRow.addView(stopBtn, LinearLayout.LayoutParams(0, (52 * d).toInt(), 1f).apply { marginStart = (8 * d).toInt() })
        root.addView(actionRow, marginBottom(d, 18))

        // ===== PERMISSIONS CARD =====
        val permCard = makeCard("#141821", "#232936", d)
        permCard.addView(makeSectionTitle("الصلاحيات الأساسية", d))
        permCard.addView(
            makePillButton("1. الظهور فوق التطبيقات", "#1E2430", "#2C3546", d) {
                if (!Settings.canDrawOverlays(this)) {
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                } else {
                    Toast.makeText(this, "صلاحية الظهور مفعّلة ✓", Toast.LENGTH_SHORT).show()
                }
            },
            marginBottom(d, 8)
        )
        permCard.addView(
            makePillButton("2. الميكروفون والإشعارات", "#1E2430", "#2C3546", d) {
                val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
                if (Build.VERSION.SDK_INT >= 33) perms.add(Manifest.permission.POST_NOTIFICATIONS)
                requestPermissions(perms.toTypedArray(), 101)
            },
            marginBottom(d, 8)
        )
        permCard.addView(
            makePillButton("3. التحكم بالشاشة (Accessibility)", "#3B1D5E", "#5B21B6", d) {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                Toast.makeText(this, "اختر التنين المساعد وفعّل خدمة التحكم بالشاشة", Toast.LENGTH_LONG).show()
            }
        )
        root.addView(permCard, marginBottom(d, 14))

        // ===== VOICE STUDIO CARD =====
        val voiceCard = makeCard("#141821", "#232936", d)
        voiceCard.addView(makeSectionTitle("استوديو الصوت — جرّب وقارن المحركات", d))

        voiceToggleBtn = makePillButton("", "#0F5132", "#198754", d) {
            memory.voiceEnabled = !memory.voiceEnabled
            refreshVoiceUi()
        }
        voiceCard.addView(voiceToggleBtn, marginBottom(d, 10))

        // Engine selector row
        voiceCard.addView(TextView(this).apply {
            text = "1) اختر محرك الصوت الافتراضي للتنين:"
            textSize = 12f
            setTextColor(Color.parseColor("#9CA3AF"))
            setPadding(0, 0, 0, (6 * d).toInt())
        })
        val engineRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        availableEngines.forEachIndexed { idx, (engKey, engLabel) ->
            val btn = makePillButton(engLabel, "#1B202B", "#2D3545", d) {}.apply {
                textSize = 11.5f
                setPadding((6 * d).toInt(), (9 * d).toInt(), (6 * d).toInt(), (9 * d).toInt())
                setOnClickListener {
                    memory.voiceEngine = engKey
                    refreshVoiceUi()
                }
            }
            engineButtons[engKey] = btn
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (idx < availableEngines.lastIndex) marginEnd = (6 * d).toInt()
            }
            engineRow.addView(btn, lp)
        }
        voiceCard.addView(engineRow, marginBottom(d, 12))

        // Android / Edge tuning sliders (rate & pitch)
        val rateLabel = TextView(this).apply {
            text = "السرعة: ${"%.2f".format(memory.androidSpeechRate)}x"
            textSize = 12f
            setTextColor(Color.parseColor("#D1D5DB"))
        }
        voiceCard.addView(rateLabel)
        val rateSeek = SeekBar(this).apply {
            max = 70
            progress = ((memory.androidSpeechRate - 0.75f) * 100f).toInt().coerceIn(0, 70)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    val v = 0.75f + progress / 100f
                    memory.androidSpeechRate = v
                    rateLabel.text = "السرعة: ${"%.2f".format(v)}x"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        voiceCard.addView(rateSeek, marginBottom(d, 6))

        val pitchLabel = TextView(this).apply {
            text = "النبرة: ${"%.2f".format(memory.androidSpeechPitch)}x"
            textSize = 12f
            setTextColor(Color.parseColor("#D1D5DB"))
        }
        voiceCard.addView(pitchLabel)
        val pitchSeek = SeekBar(this).apply {
            max = 60
            progress = ((memory.androidSpeechPitch - 0.75f) * 100f).toInt().coerceIn(0, 60)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    val v = 0.75f + progress / 100f
                    memory.androidSpeechPitch = v
                    pitchLabel.text = "النبرة: ${"%.2f".format(v)}x"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        voiceCard.addView(pitchSeek, marginBottom(d, 10))

        // Edge Neural Arabic voice selector (2 rows x 3)
        voiceCard.addView(TextView(this).apply {
            text = "2) أصوات Edge Neural العربية (مجانية):"
            textSize = 12f
            setTextColor(Color.parseColor("#9CA3AF"))
            setPadding(0, 0, 0, (6 * d).toInt())
        })
        for (rowIdx in 0..1) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (colIdx in 0..2) {
                val (vId, vLabel) = edgeVoices[rowIdx * 3 + colIdx]
                val btn = makePillButton(vLabel, "#1B202B", "#2D3545", d) {}.apply {
                    textSize = 11.5f
                    setPadding((6 * d).toInt(), (8 * d).toInt(), (6 * d).toInt(), (8 * d).toInt())
                    setOnClickListener {
                        memory.edgeVoiceName = vId
                        memory.voiceEngine = "edge"
                        refreshVoiceUi()
                    }
                }
                edgeVoiceButtons[vId] = btn
                val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (colIdx < 2) marginEnd = (6 * d).toInt()
                }
                row.addView(btn, lp)
            }
            voiceCard.addView(row, marginBottom(d, 6))
        }

        // Gemini voice selector (kept for when Gemini quota is available)
        voiceCard.addView(TextView(this).apply {
            text = "3) أصوات Gemini TTS (عند توفر الحصة):"
            textSize = 12f
            setTextColor(Color.parseColor("#9CA3AF"))
            setPadding(0, (4 * d).toInt(), 0, (6 * d).toInt())
        })
        for (rowIdx in 0..1) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (colIdx in 0..2) {
                val vName = availableVoices[rowIdx * 3 + colIdx]
                val hint = voiceHints[vName].orEmpty()
                val btn = makePillButton("$vName\n$hint", "#1B202B", "#2D3545", d) {}.apply {
                    textSize = 11.5f
                    setPadding((6 * d).toInt(), (7 * d).toInt(), (6 * d).toInt(), (7 * d).toInt())
                    setOnClickListener {
                        memory.voiceName = vName
                        memory.voiceEngine = "gemini"
                        refreshVoiceUi()
                    }
                }
                voiceButtons[vName] = btn
                val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (colIdx < 2) marginEnd = (6 * d).toInt()
                }
                row.addView(btn, lp)
            }
            voiceCard.addView(row, marginBottom(d, 6))
        }

        // Live comparison buttons
        val testSample = "أهلاً بك يا صديقي، أنا التنين المساعد. هذا اختبار حي لجودة النطق العربي، اختر الصوت اللي بيعجبك أكثر."
        val testRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnTestAndroid = makePillButton("جرّب أندرويد 🔊", "#0F5132", "#16A34A", d) {
            voiceStatusText.text = "جاري تشغيل أندرويد (${voiceTester.getActiveLocalVoiceLabel()})..."
            Thread {
                voiceTester.speakWithEngine(testSample, "android") { err ->
                    runOnUiThread { voiceStatusText.text = err }
                }
            }.start()
        }.apply { textSize = 12f }
        val btnTestEdge = makePillButton("جرّب Edge 🎙️", "#0E7490", "#06B6D4", d) {
            val label = edgeVoices.firstOrNull { it.first == memory.edgeVoiceName }?.second?.replace("\n", " ") ?: memory.edgeVoiceName
            voiceStatusText.text = "جاري الاتصال بـ Edge ($label)..."
            Thread {
                voiceTester.speakWithEngine(testSample, "edge") { err ->
                    runOnUiThread { voiceStatusText.text = err }
                }
            }.start()
        }.apply { textSize = 12f }
        val btnStopTest = makePillButton("إيقاف ⏹", "#3F1D24", "#B91C1C", d) {
            voiceTester.stop()
            voiceStatusText.text = "تم إيقاف الصوت."
        }.apply { textSize = 12f }

        testRow.addView(btnTestAndroid, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.15f).apply { marginEnd = (6 * d).toInt() })
        testRow.addView(btnTestEdge, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.15f).apply { marginEnd = (6 * d).toInt() })
        testRow.addView(btnStopTest, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.7f))
        voiceCard.addView(testRow, marginBottom(d, 8))

        voiceStatusText = TextView(this).apply {
            text = "اضغط على «جرّب أندرويد» أو «جرّب Edge» للمقارنة مباشرة."
            textSize = 11.5f
            setTextColor(Color.parseColor("#93C5FD"))
            gravity = Gravity.CENTER
            setPadding((6 * d).toInt(), (4 * d).toInt(), (6 * d).toInt(), (2 * d).toInt())
        }
        voiceCard.addView(voiceStatusText)
        root.addView(voiceCard, marginBottom(d, 14))

        // ===== API KEYS CARD =====
        val keysCard = makeCard("#141821", "#232936", d)
        keysCard.addView(makeSectionTitle("مفاتيح الذكاء الاصطناعي", d))

        keysCard.addView(makeFieldLabel("Google Gemini API Key", d))
        val geminiInput = makeStyledInput("AIza...", memory.geminiKey, true, d)
        keysCard.addView(geminiInput, marginBottom(d, 10))

        keysCard.addView(makeFieldLabel("OpenRouter API Key (احتياطي مجاني)", d))
        val openRouterInput = makeStyledInput("sk-or-...", memory.openRouterKey, true, d)
        keysCard.addView(openRouterInput, marginBottom(d, 10))

        keysCard.addView(makeFieldLabel("مستودع GitHub الافتراضي (owner/repo — اختياري)", d))
        val githubRepoInput = makeStyledInput("yyy53536-stack/DragonAssistant", memory.githubRepo, false, d)
        keysCard.addView(githubRepoInput, marginBottom(d, 8))

        keysCard.addView(makeFieldLabel("GitHub Token (اختياري للإنشاء/التعديل/الحذف)", d))
        val githubTokenInput = makeStyledInput("ghp_...", memory.githubToken, true, d)
        keysCard.addView(githubTokenInput, marginBottom(d, 10))

        var keysVisible = false
        val keyBtnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val saveKeysBtn = makePillButton("حفظ المفاتيح", "#166534", "#22C55E", d, bold = true) {
            memory.geminiKey = geminiInput.text.toString().trim()
            memory.openRouterKey = openRouterInput.text.toString().trim()
            memory.githubRepo = githubRepoInput.text.toString().trim()
            memory.githubToken = githubTokenInput.text.toString().trim()
            refreshBadges()
            Toast.makeText(this, "تم حفظ المفاتيح محلياً ✓", Toast.LENGTH_SHORT).show()
        }
        val toggleVisBtn = makePillButton("إظهار", "#1E2430", "#374151", d) {}
        toggleVisBtn.setOnClickListener {
            keysVisible = !keysVisible
            val type = if (keysVisible) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            } else {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            geminiInput.inputType = type
            openRouterInput.inputType = type
            githubTokenInput.inputType = type
            geminiInput.setSelection(geminiInput.text.length)
            openRouterInput.setSelection(openRouterInput.text.length)
            githubTokenInput.setSelection(githubTokenInput.text.length)
            toggleVisBtn.text = if (keysVisible) "إخفاء" else "إظهار"
        }
        keyBtnRow.addView(saveKeysBtn, LinearLayout.LayoutParams(0, (46 * d).toInt(), 2f).apply { marginEnd = (8 * d).toInt() })
        keyBtnRow.addView(toggleVisBtn, LinearLayout.LayoutParams(0, (46 * d).toInt(), 1f).apply { marginStart = (8 * d).toInt() })
        keysCard.addView(keyBtnRow)
        root.addView(keysCard, marginBottom(d, 14))

        // ===== MEMORY MANAGER CARD =====
        val memCard = makeCard("#141821", "#232936", d)
        memCard.addView(makeSectionTitle("الذاكرة الشخصية وسياق المحادثة", d))

        val aliasInputRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val aliasKey = makeStyledInput("اللقب (مثال: أخي)", "", false, d)
        val aliasVal = makeStyledInput("الاسم (مثال: فيصل)", "", false, d)
        aliasInputRow.addView(aliasKey, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = (6 * d).toInt() })
        aliasInputRow.addView(aliasVal, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = (6 * d).toInt() })
        memCard.addView(aliasInputRow, marginBottom(d, 8))

        memCard.addView(
            makePillButton("إضافة للذاكرة +", "#3730A3", "#4F46E5", d) {
                val k = aliasKey.text.toString().trim()
                val v = aliasVal.text.toString().trim()
                if (k.isNotEmpty() && v.isNotEmpty()) {
                    memory.saveAlias(k, v)
                    aliasKey.setText("")
                    aliasVal.setText("")
                    refreshMemoryUi()
                    Toast.makeText(this, "تم حفظ $k = $v", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "اكتب اللقب والاسم أولاً", Toast.LENGTH_SHORT).show()
                }
            },
            marginBottom(d, 10)
        )

        aliasListContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        memCard.addView(aliasListContainer, marginBottom(d, 10))

        memoryCountText = TextView(this).apply {
            textSize = 12.5f
            setTextColor(Color.parseColor("#9CA3AF"))
            setPadding(0, (4 * d).toInt(), 0, (8 * d).toInt())
        }
        memCard.addView(memoryCountText)

        memCard.addView(
            makePillButton("مسح ذاكرة المحادثات المؤقتة", "#3F1D24", "#7F1D1D", d) {
                memory.clearConversationHistory()
                refreshMemoryUi()
                Toast.makeText(this, "تم مسح سجل المحادثات", Toast.LENGTH_SHORT).show()
            }
        )
        root.addView(memCard, marginBottom(d, 14))

        // ===== FOOTER =====
        statusFooter = TextView(this).apply {
            text = "تلميح: اضغط على التنين كبسة وحدة لتتكلم أو لإيقافه، واضغط ضغطة مطوّلة للكتابة."
            textSize = 12f
            setTextColor(Color.parseColor("#6B7280"))
            gravity = Gravity.CENTER
            setPadding((10 * d).toInt(), (4 * d).toInt(), (10 * d).toInt(), (10 * d).toInt())
        }
        root.addView(statusFooter)

        scroll.addView(root)
        setContentView(scroll)

        refreshVoiceUi()
        refreshMemoryUi()
        refreshBadges()
    }

    override fun onResume() {
        super.onResume()
        refreshBadges()
        refreshMemoryUi()
    }

    private fun handleStartDragon() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "فعّل صلاحية الظهور فوق التطبيقات أولاً", Toast.LENGTH_SHORT).show()
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingDragonStart = true
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 102)
            return
        }
        startDragonService()
    }

    private fun refreshBadges() {
        val hasOverlay = Settings.canDrawOverlays(this)
        val hasMic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val hasAccess = DragonAccessibilityService.instance != null
        val hasKey = memory.geminiKey.isNotEmpty() || memory.openRouterKey.isNotEmpty()

        applyBadge(badgeOverlay, "الظهور", hasOverlay)
        applyBadge(badgeMic, "الميكروفون", hasMic)
        applyBadge(badgeAccess, "تحكم الشاشة", hasAccess)
        applyBadge(badgeKeys, "مفتاح AI", hasKey)
    }

    private fun applyBadge(tv: TextView, label: String, ok: Boolean) {
        val d = resources.displayMetrics.density
        tv.text = if (ok) "● $label: فعّال" else "○ $label: ناقص"
        tv.setTextColor(Color.parseColor(if (ok) "#4ADE80" else "#FBBF24"))
        tv.background = GradientDrawable().apply {
            setColor(Color.parseColor(if (ok) "#11291B" else "#2B2110"))
            cornerRadius = 10f * d
            setStroke((1 * d).toInt(), Color.parseColor(if (ok) "#1F5E38" else "#6B4E16"))
        }
    }

    override fun onDestroy() {
        runCatching { voiceTester.release() }
        super.onDestroy()
    }

    private fun refreshVoiceUi() {
        val d = resources.displayMetrics.density
        voiceToggleBtn.text = if (memory.voiceEnabled) {
            "نطق الردود: مفعّل 🎙️  (المحرك: ${
                when (memory.voiceEngine) {
                    "edge" -> "Edge Neural"
                    "gemini" -> "Gemini TTS"
                    else -> "أندرويد / Google"
                }
            })"
        } else {
            "نطق الردود: مكتوم 🔇 (كتابة فقط)"
        }
        voiceToggleBtn.background = GradientDrawable().apply {
            setColor(Color.parseColor(if (memory.voiceEnabled) "#0F5132" else "#2A2F3B"))
            cornerRadius = 12f * d
            setStroke((1 * d).toInt(), Color.parseColor(if (memory.voiceEnabled) "#22C55E" else "#4B5563"))
        }

        val currentEngine = memory.voiceEngine
        engineButtons.forEach { (eng, btn) ->
            val selected = eng == currentEngine
            btn.background = GradientDrawable().apply {
                setColor(Color.parseColor(if (selected) "#0C4A6E" else "#1B202B"))
                cornerRadius = 12f * d
                setStroke((if (selected) 1.5f else 1f).let { (it * d).toInt() }, Color.parseColor(if (selected) "#38BDF8" else "#2D3545"))
            }
            btn.setTextColor(Color.parseColor(if (selected) "#E0F2FE" else "#D1D5DB"))
        }

        val currentEdge = memory.edgeVoiceName
        edgeVoiceButtons.forEach { (vId, btn) ->
            val selected = vId == currentEdge && currentEngine == "edge"
            btn.background = GradientDrawable().apply {
                setColor(Color.parseColor(if (selected) "#134E4A" else "#1B202B"))
                cornerRadius = 12f * d
                setStroke((if (selected) 1.5f else 1f).let { (it * d).toInt() }, Color.parseColor(if (selected) "#2DD4BF" else "#2D3545"))
            }
            btn.setTextColor(Color.parseColor(if (selected) "#CCFBF1" else "#D1D5DB"))
        }

        val currentGemini = memory.voiceName
        voiceButtons.forEach { (name, btn) ->
            val selected = name == currentGemini && currentEngine == "gemini"
            btn.background = GradientDrawable().apply {
                setColor(Color.parseColor(if (selected) "#78350F" else "#1B202B"))
                cornerRadius = 12f * d
                setStroke((if (selected) 1.5f else 1f).let { (it * d).toInt() }, Color.parseColor(if (selected) "#F59E0B" else "#2D3545"))
            }
            btn.setTextColor(Color.parseColor(if (selected) "#FDE68A" else "#D1D5DB"))
        }
    }

    private fun refreshMemoryUi() {
        val d = resources.displayMetrics.density
        aliasListContainer.removeAllViews()
        val aliases = memory.getAliases()
        if (aliases.isEmpty()) {
            aliasListContainer.addView(TextView(this).apply {
                text = "لا يوجد أسماء محفوظة بعد — أضف مثلاً: أخي = فيصل"
                textSize = 12.5f
                setTextColor(Color.parseColor("#6B7280"))
                setPadding((4 * d).toInt(), (4 * d).toInt(), (4 * d).toInt(), (4 * d).toInt())
            })
        } else {
            aliases.forEach { (k, v) ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#1B202B"))
                        cornerRadius = 10f * d
                        setStroke((1 * d).toInt(), Color.parseColor("#2A3242"))
                    }
                    setPadding((12 * d).toInt(), (8 * d).toInt(), (8 * d).toInt(), (8 * d).toInt())
                }
                row.addView(
                    TextView(this).apply {
                        text = "$k  ←  $v"
                        textSize = 13.5f
                        setTextColor(Color.parseColor("#FDE68A"))
                    },
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                )
                row.addView(
                    TextView(this).apply {
                        text = "حذف ✕"
                        textSize = 12f
                        setTextColor(Color.parseColor("#F87171"))
                        setPadding((10 * d).toInt(), (4 * d).toInt(), (10 * d).toInt(), (4 * d).toInt())
                        setOnClickListener {
                            memory.deleteAlias(k)
                            refreshMemoryUi()
                        }
                    }
                )
                aliasListContainer.addView(row, marginBottom(d, 6))
            }
        }
        val turns = memory.getConversationCount()
        memoryCountText.text = "سجل المحادثات المحفوظ حالياً: $turns / 12 رسائل"
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refreshBadges()
        if (requestCode == 102 && pendingDragonStart) {
            pendingDragonStart = false
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED && Settings.canDrawOverlays(this)) {
                startDragonService()
            } else {
                statusFooter.text = "لم يتم تشغيل التنين — تأكد من صلاحية الميكروفون والظهور."
            }
        }
    }

    private fun startDragonService() {
        try {
            val serviceIntent = Intent(this, DragonService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }
            statusFooter.text = "التنين نشط الآن! يمكنك إغلاق التطبيق والتحدث معه مباشرة."
            Toast.makeText(this, "انطلق التنين 🐉", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            statusFooter.text = "تعذر تشغيل التنين: ${e.localizedMessage ?: "خطأ غير معروف"}"
        }
    }

    private fun makeCard(bgHex: String, strokeHex: String, d: Float): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = 18f * d
                setStroke((1 * d).toInt(), Color.parseColor(strokeHex))
            }
            setPadding((14 * d).toInt(), (14 * d).toInt(), (14 * d).toInt(), (14 * d).toInt())
        }
    }

    private fun makeBadge(d: Float): TextView {
        return TextView(this).apply {
            textSize = 11.5f
            gravity = Gravity.CENTER
            setPadding((8 * d).toInt(), (7 * d).toInt(), (8 * d).toInt(), (7 * d).toInt())
        }
    }

    private fun makeSectionTitle(title: String, d: Float): TextView {
        return TextView(this).apply {
            text = title
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F3F4F6"))
            setPadding(0, 0, 0, (10 * d).toInt())
        }
    }

    private fun makeFieldLabel(textStr: String, d: Float): TextView {
        return TextView(this).apply {
            text = textStr
            textSize = 12f
            setTextColor(Color.parseColor("#9CA3AF"))
            setPadding((2 * d).toInt(), 0, (2 * d).toInt(), (4 * d).toInt())
        }
    }

    private fun makeStyledInput(hintStr: String, initial: String, isSecret: Boolean, d: Float): EditText {
        return EditText(this).apply {
            hint = hintStr
            setText(initial)
            textSize = 13.5f
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#6B7280"))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0F131B"))
                cornerRadius = 10f * d
                setStroke((1 * d).toInt(), Color.parseColor("#2A3242"))
            }
            setPadding((12 * d).toInt(), (11 * d).toInt(), (12 * d).toInt(), (11 * d).toInt())
            if (isSecret) {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
        }
    }

    private fun makePillButton(
        label: String,
        bgHex: String,
        strokeHex: String,
        d: Float,
        bold: Boolean = false,
        onClick: () -> Unit = {}
    ): Button {
        return Button(this).apply {
            text = label
            textSize = 13.5f
            isAllCaps = false
            if (bold) typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = 12f * d
                setStroke((1 * d).toInt(), Color.parseColor(strokeHex))
            }
            setPadding((12 * d).toInt(), (11 * d).toInt(), (12 * d).toInt(), (11 * d).toInt())
            setOnClickListener { onClick() }
        }
    }

    private fun marginBottom(d: Float, dp: Int): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            bottomMargin = (dp * d).toInt()
        }
    }
}
