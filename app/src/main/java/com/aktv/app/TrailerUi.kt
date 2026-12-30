package com.aktv.app

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat

/**
 * Shared JioHotstar-inspired trailer playback and cinematic UI helpers for TV, Mobile, and Cinema flavors.
 * Keeps WebView setup, safe YouTube embed generation, fullscreen trailer playback, and metadata formatting
 * consistent while remaining lightweight on 2 GB RAM Android TV devices.
 */
object JioHotstarFormat {
    private val KEY_REGEX = Regex("[A-Za-z0-9_-]{6,64}")

    fun isValidTrailerKey(key: String?): Boolean = key != null && KEY_REGEX.matches(key)

    /** Formats a clean JioHotstar middot metadata line: `2026  •  2h 14m  •  Sci-Fi  •  ★ 8.4`. */
    fun metadataLine(
        year: String = "",
        runtime: String = "",
        genre: String = "",
        rating: String = "",
        isSeries: Boolean = false
    ): String = buildList {
        year.trim().takeIf { it.isNotEmpty() }?.let { add(it) }
        runtime.trim().takeIf { it.isNotEmpty() }?.let { add(it) }
        genre.trim().takeIf { it.isNotEmpty() }?.let { add(it) }
        rating.trim().takeIf { it.isNotEmpty() && it != "0" && it != "0.0" }?.let { add("★ $it") }
        if (isEmpty()) add(if (isSeries) "Series" else "Movie")
    }.joinToString("  •  ")

    /** Formats pipe-separated JioHotstar genre tags: `Action  |  Sci-Fi  |  Thriller`. */
    fun genreLine(genres: List<String>, maxCount: Int = 4): String =
        genres.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(maxCount).joinToString("  |  ")

    /** Compact certification/format badge matching JioHotstar hero eyebrow pills. */
    fun heroEyebrow(title: Movies.Title): String {
        val ratingVal = title.rating.toDoubleOrNull() ?: 0.0
        return when {
            title.isSeries -> "SERIES"
            ratingVal >= 8.0 -> "BLOCKBUSTER"
            title.year == "2026" || title.year == "2025" -> "NEW RELEASE"
            else -> "FEATURE FILM"
        }
    }

    /**
     * Generates a clean, caption-free, edge-bleed YouTube iframe trailer HTML document.
     * Returns null if [trailerKey] fails strict validation so untrusted strings are never interpolated.
     */
    fun buildYouTubeHtml(
        trailerKey: String,
        muted: Boolean,
        timeoutMs: Int = 6500,
        ambientCrop: Boolean = true,
        showControls: Boolean = false
    ): String? {
        if (!isValidTrailerKey(trailerKey)) return null
        val muteInit = if (muted) 1 else 0
        val muteArg = if (muted) "g.target.mute();" else "g.target.unMute();g.target.setVolume(100);"
        val safeTimeout = timeoutMs.coerceIn(2500, 15000)
        val controls = if (showControls) 1 else 0
        val fs = if (showControls) 1 else 0
        val playerCss = if (ambientCrop) {
            "#yt{position:absolute;top:50%;left:50%;width:120vw;height:120vh;transform:translate(-50%,-50%);pointer-events:none}"
        } else {
            "#yt{position:absolute;inset:0;width:100vw;height:100vh}"
        }
        return """
            <!DOCTYPE html>
            <html><head><meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1">
            <style>
              html,body{margin:0;padding:0;width:100%;height:100%;background:#000;overflow:hidden}
              $playerCss
            </style></head>
            <body><div id="yt"></div>
            <script>
              var _done=false;
              window._aktvMuted=${if (muted) "true" else "false"};
              function killCaptions(p){try{p.unloadModule("captions")}catch(e){}try{p.unloadModule("cc")}catch(e){}try{p.setOption("captions","track",{})}catch(e){}}
              window.onYouTubeIframeAPIReady=function(){
                try{
                  window._ytp=new YT.Player('yt',{
                    width:'100%',height:'100%',videoId:'$trailerKey',
                    playerVars:{autoplay:1,controls:$controls,modestbranding:1,rel:0,playsinline:1,disablekb:${if (showControls) 0 else 1},fs:$fs,iv_load_policy:3,cc_load_policy:0,cc_lang_pref:'en',loop:1,playlist:'$trailerKey',mute:$muteInit},
                    events:{
                      onReady:function(g){
                        try{
                          if(window._aktvMuted===true){g.target.mute();}
                          else if(window._aktvMuted===false){g.target.unMute();g.target.setVolume(100);}
                          else{${muteArg}}
                          killCaptions(g.target);g.target.playVideo();
                        }catch(e){}
                        setTimeout(function(){killCaptions(g.target);},400);
                        setTimeout(function(){killCaptions(g.target);},1200);
                      },
                      onStateChange:function(g){
                        if(g.data===1){killCaptions(g.target);if(!_done){_done=true;AktvTrailer.onPlaying();}}
                        else if(g.data===0){try{g.target.seekTo(0);g.target.playVideo();}catch(e){}}
                      },
                      onError:function(){if(!_done){_done=true;AktvTrailer.onFailed();}}
                    }
                  });
                }catch(e){if(!_done){_done=true;AktvTrailer.onFailed();}}
              };
              setTimeout(function(){if(!_done){_done=true;AktvTrailer.onFailed();}},$safeTimeout);
            </script>
            <script src="https://www.youtube.com/iframe_api" onerror="if(!_done){_done=true;AktvTrailer.onFailed();}"></script>
            </body></html>
        """.trimIndent()
    }

    /** Creates a hardware-friendly, non-interactive WebView configured for background trailer previews. */
    @SuppressLint("SetJavaScriptEnabled")
    fun createTrailerWebView(context: Context): WebView = WebView(context).apply {
        setBackgroundColor(Color.BLACK)
        isFocusable = false
        isFocusableInTouchMode = false
        isClickable = false
        setOnTouchListener { _, _ -> true }
        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            useWideViewPort = true
            loadWithOverviewMode = true
            cacheMode = WebSettings.LOAD_DEFAULT
        }
        webChromeClient = WebChromeClient()
    }

    /** Safely destroys or blanks a trailer WebView without leaking Activity references. */
    fun releaseWebView(wv: WebView?, destroy: Boolean) {
        if (wv == null) return
        try {
            wv.stopLoading()
            wv.onPause()
            wv.loadUrl("about:blank")
            if (destroy) {
                wv.clearHistory()
                wv.removeJavascriptInterface("AktvTrailer")
                (wv.parent as? ViewGroup)?.removeView(wv)
                wv.destroy()
            }
        } catch (_: Throwable) {}
    }

    /** Opens a JioHotstar-style fullscreen trailer modal with sound ON, full frame (no crop), controls, and clean BACK exit. */
    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    fun showFullscreenTrailer(
        activity: Activity,
        title: Movies.Title,
        trailerKey: String,
        onClosed: (() -> Unit)? = null
    ): Dialog? {
        if (activity.isFinishing || activity.isDestroyed) return null
        val html = buildYouTubeHtml(
            trailerKey,
            muted = false,
            timeoutMs = 9000,
            ambientCrop = false,
            showControls = true
        ) ?: return null
        val dp = activity.resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()
        val fBold = ResourcesCompat.getFont(activity, R.font.sora_bold) ?: Typeface.DEFAULT_BOLD
        val fSemi = ResourcesCompat.getFont(activity, R.font.sora_semibold) ?: Typeface.DEFAULT_BOLD

        var muted = false
        var webView: WebView?

        val root = FrameLayout(activity).apply {
            setBackgroundColor(Color.BLACK)
        }
        val spinner = ProgressBar(activity).apply {
            isIndeterminate = true
            indeterminateTintList = android.content.res.ColorStateList.valueOf(Accent.BRAND)
        }
        val statusTv = TextView(activity).apply {
            text = "Trailer unavailable right now"
            setTextColor(Accent.TEXT)
            textSize = 15f
            typeface = fSemi
            visibility = View.GONE
        }

        val wv = createTrailerWebView(activity).apply {
            alpha = 0f
            // Allow touch controls (scrub/pause) on phones without trapping D-pad focus inside the iframe on TV.
            setOnTouchListener(null)
        }
        webView = wv
        root.addView(wv, FrameLayout.LayoutParams(-1, -1))
        root.addView(spinner, FrameLayout.LayoutParams(px(48), px(48), Gravity.CENTER))
        root.addView(statusTv, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))

        // Top overlay scrim + JioHotstar title & controls
        val topScrim = View(activity).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xD9070709.toInt(), 0x55070709, 0x00070709)
            )
        }
        root.addView(topScrim, FrameLayout.LayoutParams(-1, px(110), Gravity.TOP))

        val dialog = Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val topBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(24), px(20), px(24), px(12))
        }
        val closeBtn = makeModalPill(activity, dp, "‹  Back", fSemi) { dialog.dismiss() }
        val titleStack = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(16), 0, px(16), 0)
        }
        titleStack.addView(TextView(activity).apply {
            text = "OFFICIAL TRAILER"
            textSize = 10f
            typeface = fBold
            letterSpacing = 0.22f
            setTextColor(Accent.BRAND_LIGHT)
        })
        titleStack.addView(TextView(activity).apply {
            text = title.name
            textSize = 18f
            typeface = fBold
            setTextColor(Accent.TEXT)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        lateinit var muteBtn: TextView
        muteBtn = makeModalPill(activity, dp, "🔊  Mute", fSemi) {
            muted = !muted
            muteBtn.text = if (muted) "🔇  Unmute" else "🔊  Mute"
            runCatching {
                webView?.evaluateJavascript(TrailerFallbackPolicy.buildMuteScript(muted), null)
            }
        }
        topBar.addView(closeBtn)
        topBar.addView(titleStack, LinearLayout.LayoutParams(0, -2, 1f))
        topBar.addView(muteBtn)
        root.addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        val settled = java.util.concurrent.atomic.AtomicBoolean(false)
        wv.addJavascriptInterface(object {
            @JavascriptInterface
            fun onPlaying() {
                activity.runOnUiThread {
                    if (!dialog.isShowing) return@runOnUiThread
                    settled.set(true)
                    spinner.visibility = View.GONE
                    statusTv.visibility = View.GONE
                    wv.animate().alpha(1f).setDuration(280).start()
                }
            }

            @JavascriptInterface
            fun onFailed() {
                activity.runOnUiThread {
                    if (!dialog.isShowing || !settled.compareAndSet(false, true)) return@runOnUiThread
                    spinner.visibility = View.GONE
                    statusTv.visibility = View.VISIBLE
                }
            }
        }, "AktvTrailer")
        wv.webViewClient = object : WebViewClient() {
            override fun onReceivedError(view: WebView?, req: WebResourceRequest?, err: WebResourceError?) {
                if (req?.isForMainFrame == true && settled.compareAndSet(false, true)) {
                    activity.runOnUiThread {
                        if (dialog.isShowing) {
                            spinner.visibility = View.GONE
                            statusTv.visibility = View.VISIBLE
                        }
                    }
                }
            }

            override fun onReceivedHttpError(view: WebView?, req: WebResourceRequest?, resp: WebResourceResponse?) {
                if (req?.isForMainFrame == true && (resp?.statusCode ?: 0) >= 400 && settled.compareAndSet(false, true)) {
                    activity.runOnUiThread {
                        if (dialog.isShowing) {
                            spinner.visibility = View.GONE
                            statusTv.visibility = View.VISIBLE
                        }
                    }
                }
            }
        }

        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.BLACK))
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
            addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        dialog.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_BACK) {
                dialog.dismiss()
                true
            } else false
        }
        dialog.setOnDismissListener {
            releaseWebView(webView, destroy = true)
            webView = null
            onClosed?.invoke()
        }
        dialog.show()
        wv.loadDataWithBaseURL("https://www.youtube-nocookie.com", html, "text/html", "utf-8", null)
        closeBtn.post { closeBtn.requestFocus() }
        return dialog
    }

    private fun makeModalPill(
        context: Context,
        dp: Float,
        label: String,
        face: Typeface,
        onClick: () -> Unit
    ): TextView = TextView(context).apply {
        text = label
        textSize = 12.5f
        typeface = face
        setTextColor(Accent.TEXT)
        gravity = Gravity.CENTER
        isFocusable = true
        isClickable = true
        val bg = GradientDrawable().apply {
            cornerRadius = 10f * dp
            setColor(0x99111115.toInt())
            setStroke((1 * dp).toInt().coerceAtLeast(1), 0x44FFFFFF)
        }
        background = bg
        setPadding((16 * dp).toInt(), (9 * dp).toInt(), (16 * dp).toInt(), (9 * dp).toInt())
        setOnFocusChangeListener { _, f ->
            bg.setColor(if (f) 0xFFF7F5F0.toInt() else 0x99111115.toInt())
            bg.setStroke((if (f) 2 else 1) * dp.toInt().coerceAtLeast(1), if (f) Accent.BRAND else 0x44FFFFFF)
            setTextColor(if (f) Accent.ABYSS else Accent.TEXT)
        }
        setOnClickListener { onClick() }
    }

    /** Signature JioHotstar left-edge rail scrim: seamless obsidian fade behind the collapsible icon rail. */
    fun makeRailScrim(expanded: Boolean): GradientDrawable = GradientDrawable(
        GradientDrawable.Orientation.LEFT_RIGHT,
        if (expanded) {
            intArrayOf(0xFA070709.toInt(), 0xE8070709.toInt(), 0x99070709.toInt(), 0x00070709)
        } else {
            intArrayOf(0xCC070709.toInt(), 0x66070709, 0x00070709)
        }
    )
}
