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
import android.webkit.RenderProcessGoneDetail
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
    /** Valid public HTTPS origin sent as Referer/origin so YouTube IFrame embeds are not rejected with Error 153/150. */
    const val TRAILER_BASE_URL = "https://www.themoviedb.org"

    private val KEY_REGEX = Regex("[A-Za-z0-9_-]{6,64}")
    private val WV_TOKEN_RX = Regex(""";\s*wv(?=\))""")
    private val WV_VERSION_RX = Regex("""\bVersion/\d+(?:\.\d+)*\s+""")

    // Circuit breaker for ambient hero trailer WebViews on 2 GB RAM TVs:
    // prevents infinite SandboxedProcessService crash/respawn loops without permanently bricking
    // trailers after benign OS memory kills (didCrash == false).
    @Volatile private var rendererCrashCount = 0
    @Volatile private var rendererKillCount = 0
    @Volatile private var rendererBlockedUntilMs = 0L

    fun canAutoSpawnTrailer(nowMs: Long = android.os.SystemClock.elapsedRealtime()): Boolean =
        rendererCrashCount < 3 && nowMs >= rendererBlockedUntilMs

    fun recordRendererCrash(
        didCrash: Boolean = true,
        nowMs: Long = android.os.SystemClock.elapsedRealtime()
    ) {
        if (didCrash) {
            val count = ++rendererCrashCount
            rendererBlockedUntilMs = when (count) {
                1 -> nowMs + 30_000L
                2 -> nowMs + 120_000L
                else -> Long.MAX_VALUE
            }
        } else {
            val count = ++rendererKillCount
            val cooldownMs = when {
                count <= 1 -> 20_000L
                count == 2 -> 45_000L
                else -> 60_000L
            }
            rendererBlockedUntilMs = maxOf(rendererBlockedUntilMs, nowMs + cooldownMs)
        }
    }

    fun recordTrailerSuccess() {
        rendererCrashCount = 0
        rendererKillCount = 0
        rendererBlockedUntilMs = 0L
    }

    fun isValidTrailerKey(key: String?): Boolean = key != null && KEY_REGEX.matches(key)

    /** Strips Android WebView `; wv` and `Version/4.0` markers that trigger YouTube embedded player blocks. */
    fun sanitizeWebViewUserAgent(rawUa: String?): String {
        val ua = rawUa?.trim().orEmpty()
        if (ua.isEmpty()) return ""
        return ua.replace(WV_TOKEN_RX, "").replace(WV_VERSION_RX, "")
    }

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
        showControls: Boolean = false,
        loop: Boolean = false
    ): String? {
        if (!isValidTrailerKey(trailerKey)) return null
        val muteInit = if (muted) 1 else 0
        val muteArg = if (muted) "g.target.mute();" else "g.target.unMute();g.target.setVolume(100);"
        val safeTimeout = timeoutMs.coerceIn(2500, 15000)
        val controls = if (showControls) 1 else 0
        val fs = if (showControls) 1 else 0
        val loopVars = if (loop) "loop:1,playlist:'$trailerKey'," else ""
        val onEndedJs = if (loop) {
            "try{g.target.seekTo(0);g.target.playVideo();}catch(e){}"
        } else {
            "if(!_ended){_ended=true;try{if(window.AktvTrailer&&AktvTrailer.onEnded){AktvTrailer.onEnded();}}catch(e){}}"
        }
        val playerCss = if (ambientCrop) {
            "#ytWrap{position:absolute;top:50%;left:50%;width:100vw;height:100vh;transform:translate(-50%,-50%);transform-origin:center center;pointer-events:none}#yt{width:100%;height:100%}#edgeFade{position:absolute;inset:0;pointer-events:none;z-index:2;background:linear-gradient(to bottom,#070709 0%,#070709 13%,rgba(7,7,9,0.68) 21%,rgba(7,7,9,0) 35%),linear-gradient(to top,#070709 0%,#070709 14%,rgba(7,7,9,0.68) 24%,rgba(7,7,9,0) 42%)}"
        } else {
            "#ytWrap,#yt{position:absolute;inset:0;width:100vw;height:100vh}#edgeFade{display:none}"
        }
        val fitCoverJs = if (ambientCrop) {
            "function fitCover(){try{var wrap=document.getElementById('ytWrap'),fade=document.getElementById('edgeFade');if(!wrap)return;var vw=window.innerWidth||1280,vh=window.innerHeight||720;var target=16/9,aspect=vw/vh,overscan=1.42;var vTop='linear-gradient(to bottom,#070709 0%,#070709 13%,rgba(7,7,9,0.68) 21%,rgba(7,7,9,0) 35%)';var vBot='linear-gradient(to top,#070709 0%,#070709 14%,rgba(7,7,9,0.68) 24%,rgba(7,7,9,0) 42%)';if(aspect>target*1.15){var coverH=Math.round(vh*overscan);var coverW=Math.min(vw,Math.round(coverH*target));if(coverW>=vw){wrap.style.left='50%';wrap.style.right='auto';wrap.style.width='100vw';wrap.style.height=coverH+'px';wrap.style.transform='translate(-50%,-50%)';}else{wrap.style.left='auto';wrap.style.right='0';wrap.style.width=coverW+'px';wrap.style.height=coverH+'px';wrap.style.transform='translateY(-50%)';}if(fade){var leftEdge=Math.max(0,vw-coverW);var s1=leftEdge+Math.round(coverW*0.08);var s2=leftEdge+Math.round(coverW*0.24);var s3=leftEdge+Math.round(coverW*0.42);var s4=leftEdge+Math.round(coverW*0.60);var r1=Math.round(vw*0.92);var hFade='linear-gradient(to right,#070709 0px,#070709 '+s1+'px,rgba(7,7,9,0.88) '+s2+'px,rgba(7,7,9,0.52) '+s3+'px,rgba(7,7,9,0.16) '+s4+'px,rgba(7,7,9,0) '+Math.round(leftEdge+coverW*0.72)+'px,rgba(7,7,9,0) '+r1+'px,#070709 '+vw+'px)';fade.style.background=vTop+','+vBot+','+hFade;}}else{var s=(aspect>target?aspect/target:target/aspect)*overscan;wrap.style.left='50%';wrap.style.right='auto';wrap.style.width='100vw';wrap.style.height='100vh';wrap.style.transform='translate(-50%,-50%) scale('+s.toFixed(3)+')';if(fade)fade.style.background=vTop+','+vBot;}}catch(e){}}window.addEventListener('resize',fitCover);fitCover();"
        } else {
            "function fitCover(){}"
        }
        val bgHex = if (ambientCrop) "#070709" else "#000"
        return """
            <!DOCTYPE html>
            <html><head><meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1">
            <meta name="referrer" content="strict-origin-when-cross-origin">
            <style>
              html,body{margin:0;padding:0;width:100%;height:100%;background:$bgHex;overflow:hidden}
              $playerCss
            </style></head>
            <body><div id="ytWrap"><div id="yt"></div></div><div id="edgeFade"></div>
            <script>
              var _done=false,_ended=false,_playStarted=false,_timeoutExtended=false,_playTimer=null,_failTimer=null,_hb=null,_startTime=-1,_lastTime=-1,_stallTicks=0,_isBuffering=false;
              window._aktvMuted=${if (muted) "true" else "false"};
              $fitCoverJs
              function syncAudio(p){try{if(window._aktvMuted===true){p.mute();}else if(window._aktvMuted===false){p.unMute();p.setVolume(100);}}catch(e){}}
              function killCaptions(p){try{p.unloadModule("captions")}catch(e){}try{p.unloadModule("cc")}catch(e){}try{p.setOption("captions","track",{})}catch(e){}}
              function notifyBuffering(b){if(_isBuffering===!!b)return;_isBuffering=!!b;try{if(window.AktvTrailer&&AktvTrailer.onBuffering){AktvTrailer.onBuffering(!!b);}}catch(e){}}
              function stopHb(){if(_hb){clearInterval(_hb);_hb=null;}}
              function startHb(p){
                stopHb();
                _hb=setInterval(function(){
                  if(_ended)return stopHb();
                  try{
                    var st=p.getPlayerState();
                    var cur=typeof p.getCurrentTime==='function'?p.getCurrentTime():0;
                    if(st===2||st===3||st===-1||st===5){
                      _stallTicks++;
                      if(_done)notifyBuffering(true);
                    }else if(st===1){
                      if(_lastTime>=0&&Math.abs(cur-_lastTime)<0.08){
                        _stallTicks++;
                        if(_done&&_stallTicks>=2)notifyBuffering(true);
                      }else{
                        _stallTicks=0;
                        if(_done&&_isBuffering)notifyBuffering(false);
                      }
                      _lastTime=cur;
                    }
                  }catch(e){}
                },900);
              }
              function checkReveal(p){
                if(_done||_ended)return;
                try{
                  var st=typeof p.getPlayerState==='function'?p.getPlayerState():1;
                  var cur=typeof p.getCurrentTime==='function'?p.getCurrentTime():0;
                  if(st!==1){_playTimer=null;return;}
                  if(_startTime<0){_startTime=cur;}
                  if(cur>=_startTime+0.15||cur>=1.2){
                    _done=true;_lastTime=cur;_stallTicks=0;_isBuffering=false;
                    if(_failTimer){clearTimeout(_failTimer);_failTimer=null;}
                    AktvTrailer.onPlaying();
                    notifyBuffering(false);
                    startHb(p);
                  }else{
                    _playTimer=setTimeout(function(){checkReveal(p);},350);
                  }
                }catch(e){_playTimer=null;}
              }
              window.onYouTubeIframeAPIReady=function(){
                try{
                  window._ytp=new YT.Player('yt',{
                    host:'https://www.youtube.com',
                    width:'100%',height:'100%',videoId:'$trailerKey',
                    playerVars:{autoplay:1,controls:$controls,modestbranding:1,rel:0,playsinline:1,disablekb:${if (showControls) 0 else 1},fs:$fs,iv_load_policy:3,cc_load_policy:0,cc_lang_pref:'en',${loopVars}mute:$muteInit,origin:'$TRAILER_BASE_URL',widget_referrer:'$TRAILER_BASE_URL'},
                    events:{
                      onReady:function(g){
                        try{
                          fitCover();
                          if(window._aktvMuted===true){g.target.mute();}
                          else if(window._aktvMuted===false){g.target.unMute();g.target.setVolume(100);}
                          else{${muteArg}}
                          killCaptions(g.target);g.target.playVideo();
                        }catch(e){}
                        setTimeout(function(){fitCover();syncAudio(g.target);killCaptions(g.target);},400);
                        setTimeout(function(){killCaptions(g.target);},1200);
                      },
                      onStateChange:function(g){
                        if(g.data===1){
                          _playStarted=true;
                          fitCover();syncAudio(g.target);killCaptions(g.target);
                          if(!_done&&_startTime<0){try{_startTime=g.target.getCurrentTime();}catch(e){_startTime=0;}}
                          if(_playTimer)clearTimeout(_playTimer);
                          var _settleMs=_done?450:${if (ambientCrop) 3200 else 850};
                          _playTimer=setTimeout(function(){
                            _playTimer=null;
                            if(!_done){checkReveal(g.target);}
                            else{
                              _stallTicks=0;
                              try{_lastTime=g.target.getCurrentTime();}catch(e){}
                              notifyBuffering(false);
                              startHb(g.target);
                            }
                          },_settleMs);
                        }
                        else if(g.data===2||g.data===3||g.data===-1||g.data===5){
                          if(_playTimer){clearTimeout(_playTimer);_playTimer=null;}
                          if(_done)notifyBuffering(true);
                        }
                        else if(g.data===0){
                          stopHb();
                          if(_failTimer){clearTimeout(_failTimer);_failTimer=null;}
                          if(_playTimer){clearTimeout(_playTimer);_playTimer=null;}
                          $onEndedJs
                        }
                      },
                      onError:function(g){console.warn('AktvTrailer YT error:'+((g&&g.data)||'unknown'));stopHb();if(_failTimer){clearTimeout(_failTimer);_failTimer=null;}if(_playTimer){clearTimeout(_playTimer);_playTimer=null;}if(!_done){_done=true;AktvTrailer.onFailed();}}
                    }
                  });
                }catch(e){stopHb();if(_failTimer){clearTimeout(_failTimer);_failTimer=null;}if(!_done){_done=true;AktvTrailer.onFailed();}}
              };
              _failTimer=setTimeout(function onLoadTimeout(){if(_done)return;if(_playStarted&&!_timeoutExtended){_timeoutExtended=true;_failTimer=setTimeout(onLoadTimeout,6000);return;}_done=true;stopHb();AktvTrailer.onFailed();},$safeTimeout);
            </script>
            <script src="https://www.youtube.com/iframe_api" onerror="if(!_done){_done=true;AktvTrailer.onFailed();}"></script>
            </body></html>
        """.trimIndent()
    }

    /** Creates a hardware-friendly, non-interactive WebView configured for background trailer previews. */
    @SuppressLint("SetJavaScriptEnabled")
    fun createTrailerWebView(context: Context): WebView = WebView(context).apply {
        setBackgroundColor(Color.parseColor("#070709"))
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
            val cleanUa = sanitizeWebViewUserAgent(userAgentString)
            if (cleanUa.isNotEmpty()) userAgentString = cleanUa
        }
        webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(msg: android.webkit.ConsoleMessage?): Boolean {
                val text = msg?.message().orEmpty()
                if (text.contains("AktvTrailer") || msg?.messageLevel() == android.webkit.ConsoleMessage.MessageLevel.ERROR) {
                    android.util.Log.w("AktvTrailer", "js[${msg?.messageLevel()}]: $text")
                }
                return super.onConsoleMessage(msg)
            }
        }
        runCatching {
            // Keep visible trailer renderer IMPORTANT so TCL TGuardMemoryManager does not kill it
            // in rank 0 while actively playing; waive priority as soon as the WebView is hidden.
            setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, true)
        }
    }

    /** Safely destroys or blanks a trailer WebView without leaking Activity references. */
    fun releaseWebView(wv: WebView?, destroy: Boolean) {
        if (wv == null) return
        try {
            wv.stopLoading()
            wv.loadUrl("about:blank")
            wv.onPause()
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
                    recordTrailerSuccess()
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

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                recordRendererCrash(didCrash = detail?.didCrash() == true)
                settled.set(true)
                val dead = webView
                webView = null
                runCatching {
                    (dead?.parent as? ViewGroup)?.removeView(dead)
                    dead?.destroy()
                }
                activity.runOnUiThread {
                    if (dialog.isShowing) {
                        spinner.visibility = View.GONE
                        statusTv.visibility = View.VISIBLE
                    }
                }
                return true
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
        wv.loadDataWithBaseURL(TRAILER_BASE_URL, html, "text/html", "utf-8", null)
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
