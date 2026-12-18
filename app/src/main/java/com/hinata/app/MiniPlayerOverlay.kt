package com.hinata.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

/**
 * Game-Safe Draggable Mini Floating YouTube Player.
 * Uses FLAG_NOT_FOCUSABLE so touches outside this small box pass straight to Free Fire / games.
 */
class MiniPlayerOverlay(
    private val context: Context,
    private val windowManager: WindowManager
) {
    private var rootView: LinearLayout? = null
    private var headerView: LinearLayout? = null
    private var webView: WebView? = null
    private var titleView: TextView? = null
    private var minBtn: TextView? = null
    private var params: WindowManager.LayoutParams? = null
    private var isMinimized: Boolean = false

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()

    private fun overlayType(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun show(query: String) {
        val cleanQuery = query.trim().ifEmpty { "hindi romantic song" }
        val searchUrl = "https://m.youtube.com/results?search_query=" + Uri.encode(cleanQuery)

        if (rootView != null && webView != null) {
            titleView?.text = "🎵 ${cleanQuery.take(20)}"
            if (isMinimized) toggleMinimize()
            loadAndAutoTapFirstVideo(webView!!, searchUrl)
            return
        }

        val widthPx = dp(224)
        val heightPx = dp(152)
        val dm = context.resources.displayMetrics

        val lp = WindowManager.LayoutParams(
            widthPx,
            heightPx,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (dm.widthPixels - widthPx - dp(10)).coerceAtLeast(dp(8))
            y = dp(90)
        }
        params = lp

        val bg = GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setColor(Color.parseColor("#F0100B1E"))
            setStroke(dp(1), Color.parseColor("#8B5CF6"))
        }

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = bg
            elevation = dp(10).toFloat()
            clipToOutline = true
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(4), dp(6), dp(4))
            setBackgroundColor(Color.parseColor("#1D1336"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(28)
            )
        }

        val title = TextView(context).apply {
            text = "🎵 ${cleanQuery.take(20)}"
            textSize = 11f
            setTextColor(Color.parseColor("#F8FAFC"))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val minimize = TextView(context).apply {
            text = "—"
            textSize = 11f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#4C1D95"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(20), dp(20)).apply {
                marginEnd = dp(5)
            }
            setOnClickListener { toggleMinimize() }
        }

        val close = TextView(context).apply {
            text = "✕"
            textSize = 10f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#E11D48"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(20), dp(20))
            setOnClickListener { close() }
        }

        header.addView(title)
        header.addView(minimize)
        header.addView(close)

        // Drag support on header bar
        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f
        header.setOnTouchListener { _, event ->
            val curLp = params ?: return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = curLp.x
                    initY = curLp.y
                    touchX = event.rawX
                    touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - touchX
                    val dy = event.rawY - touchY
                    if (abs(dx) > 4 || abs(dy) > 4) {
                        val metrics = context.resources.displayMetrics
                        val maxX = (metrics.widthPixels - curLp.width).coerceAtLeast(0)
                        val maxY = (metrics.heightPixels - curLp.height - dp(24)).coerceAtLeast(dp(24))
                        curLp.x = (initX + dx.toInt()).coerceIn(0, maxX)
                        curLp.y = (initY + dy.toInt()).coerceIn(dp(20), maxY)
                        try { windowManager.updateViewLayout(container, curLp) } catch (_: Exception) {}
                    }
                    true
                }
                else -> false
            }
        }

        val wv = WebView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            setBackgroundColor(Color.BLACK)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.userAgentString = "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
            webChromeClient = WebChromeClient()
        }

        container.addView(header)
        container.addView(wv)

        rootView = container
        headerView = header
        webView = wv
        titleView = title
        minBtn = minimize
        isMinimized = false

        try {
            windowManager.addView(container, lp)
            loadAndAutoTapFirstVideo(wv, searchUrl)
        } catch (_: Exception) {
            close()
        }
    }

    private fun loadAndAutoTapFirstVideo(wv: WebView, searchUrl: String) {
        var clickedFirst = false
        wv.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                val u = url.orEmpty()
                if (!clickedFirst && u.contains("results?search_query")) {
                    clickedFirst = true
                    view?.postDelayed({
                        val js = "(function(){ var a=document.querySelector('a[href*=\"/watch?v=\"]'); if(a){ a.click(); } })();"
                        try { view.evaluateJavascript(js, null) } catch (_: Exception) {}
                    }, 1200L)
                } else if (u.contains("/watch")) {
                    view?.postDelayed({
                        val js = "(function(){ var v=document.querySelector('video'); if(v){ v.muted=false; v.play().catch(function(){}); } })();"
                        try { view.evaluateJavascript(js, null) } catch (_: Exception) {}
                    }, 1000L)
                }
            }
        }
        wv.loadUrl(searchUrl)
    }

    private fun toggleMinimize() {
        val rv = rootView ?: return
        val lp = params ?: return
        val wv = webView ?: return
        isMinimized = !isMinimized
        if (isMinimized) {
            wv.visibility = View.GONE
            lp.width = dp(164)
            lp.height = dp(30)
            minBtn?.text = "▢"
        } else {
            wv.visibility = View.VISIBLE
            lp.width = dp(224)
            lp.height = dp(152)
            minBtn?.text = "—"
        }
        try { windowManager.updateViewLayout(rv, lp) } catch (_: Exception) {}
    }

    fun isShowing(): Boolean = rootView != null

    fun close() {
        try { headerView?.setOnTouchListener(null) } catch (_: Exception) {}
        headerView = null
        webView?.let { wv ->
            try {
                wv.stopLoading()
                wv.loadUrl("about:blank")
                wv.onPause()
                (wv.parent as? android.view.ViewGroup)?.removeView(wv)
                wv.destroy()
            } catch (_: Exception) {}
        }
        webView = null
        rootView?.let { rv ->
            try { windowManager.removeView(rv) } catch (_: Exception) {}
        }
        rootView = null
        titleView = null
        minBtn = null
        params = null
        isMinimized = false
    }
}
