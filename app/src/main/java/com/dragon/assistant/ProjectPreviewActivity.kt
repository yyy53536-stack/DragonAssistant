package com.dragon.assistant

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.File

class ProjectPreviewActivity : Activity() {

    companion object {
        const val EXTRA_FILE_PATH = "extra_file_path"
        const val EXTRA_TITLE = "extra_title"

        @Volatile
        var lastConsoleErrors: String = ""

        @Volatile
        var lastLoadedPath: String = ""
    }

    private var webView: WebView? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor("#0B0D12")
        window.navigationBarColor = Color.parseColor("#0B0D12")

        val filePath = intent.getStringExtra(EXTRA_FILE_PATH).orEmpty()
        val titleStr = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "معاينة المشروع" }
        val file = if (filePath.isNotEmpty()) File(filePath) else null

        lastConsoleErrors = ""
        lastLoadedPath = filePath

        val d = resources.displayMetrics.density
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B0D12"))
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }

        // Top slim bar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#141821"))
            setPadding((12 * d).toInt(), (10 * d).toInt(), (12 * d).toInt(), (10 * d).toInt())
        }

        val closeBtn = Button(this).apply {
            text = "إغلاق ✕"
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#3F1D24"))
            setPadding((12 * d).toInt(), (6 * d).toInt(), (12 * d).toInt(), (6 * d).toInt())
            setOnClickListener { finish() }
        }
        val titleTv = TextView(this).apply {
            text = titleStr
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#FFC107"))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val acodeBtn = Button(this).apply {
            text = "فتح بـ Acode"
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#0E7490"))
            setPadding((12 * d).toInt(), (6 * d).toInt(), (12 * d).toInt(), (6 * d).toInt())
            setOnClickListener {
                val launch = packageManager.getLaunchIntentForPackage("com.foxdebug.acode")
                    ?: packageManager.getLaunchIntentForPackage("com.foxdebug.acodefree")
                if (launch != null) {
                    startActivity(launch)
                } else {
                    Toast.makeText(this@ProjectPreviewActivity, "تطبيق Acode غير مثبت.", Toast.LENGTH_SHORT).show()
                }
            }
        }
        topBar.addView(closeBtn)
        topBar.addView(titleTv)
        topBar.addView(acodeBtn)
        root.addView(topBar)

        val errBuf = mutableListOf<String>()
        val wv = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            setBackgroundColor(Color.parseColor("#0B0D12"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            webViewClient = WebViewClient()
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(cm: ConsoleMessage?): Boolean {
                    if (cm != null && cm.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                        val line = "Line ${cm.lineNumber()}: ${cm.message()}"
                        if (errBuf.size < 10) errBuf.add(line)
                        lastConsoleErrors = errBuf.joinToString("\n")
                    }
                    return true
                }
            }
        }
        webView = wv
        root.addView(wv)
        setContentView(root)

        if (file != null && file.exists()) {
            val html = runCatching { file.readText(Charsets.UTF_8) }.getOrDefault("")
            wv.loadDataWithBaseURL(Uri.fromFile(file.parentFile).toString() + "/", html, "text/html", "UTF-8", null)
        } else {
            wv.loadData(
                "<html dir='rtl'><body style='background:#0B0D12;color:#fff;font-family:sans-serif;padding:24px;text-align:center'><h2>الملف غير موجود</h2></body></html>",
                "text/html",
                "UTF-8"
            )
        }
    }

    override fun onDestroy() {
        runCatching {
            webView?.stopLoading()
            webView?.destroy()
        }
        webView = null
        super.onDestroy()
    }
}
