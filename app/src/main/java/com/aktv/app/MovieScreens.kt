package com.aktv.app

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.*
import android.view.animation.DecelerateInterpolator
import android.widget.*
import androidx.core.content.res.ResourcesCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import org.json.JSONObject
import java.util.concurrent.Executors

/** Netflix / Apple TV style details page: backdrop, logo, facts, Play, and for series the seasons and episodes. */
class DetailActivity : Activity() {
    companion object {
        fun open(c: Context, t: Movies.Title, provider: String? = null) {
            c.startActivity(Intent(c, DetailActivity::class.java).putExtra("type", t.type).putExtra("imdb", t.imdb)
                .putExtra("tmdb", t.tmdb).putExtra("name", t.name).putExtra("poster", t.poster).putExtra("bg", t.background)
                .putExtra("logo", t.logo).putExtra("year", t.year).putExtra("rating", t.rating).putExtra("runtime", t.runtime)
                .putExtra("desc", t.description).putExtra("genres", t.genres.joinToString("|"))
                .putExtra("cast", t.cast.joinToString("|").take(900)).putExtra("trailerKey", t.trailerKey)
                .apply { if (!provider.isNullOrBlank()) putExtra("provider", provider) })
        }
    }

    private val io = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())
    private val dp by lazy { resources.displayMetrics.density }
    private val fReg by lazy { ResourcesCompat.getFont(this, R.font.sora_regular) ?: Typeface.DEFAULT }
    private val fSemi by lazy { ResourcesCompat.getFont(this, R.font.sora_semibold) ?: Typeface.DEFAULT_BOLD }
    private val fBold by lazy { ResourcesCompat.getFont(this, R.font.sora_bold) ?: Typeface.DEFAULT_BOLD }
    private val fBody by lazy { ResourcesCompat.getFont(this, R.font.manrope) ?: Typeface.DEFAULT }
    private val prefs by lazy { getSharedPreferences("aktv", Context.MODE_PRIVATE) }
    private val pageAccent get() = if (title.isSeries) Accent.BRAND_LIGHT else Accent.BRAND

    private lateinit var title: Movies.Title
    private var episodes = listOf<Movies.Episode>(); private var seasons = listOf<Int>(); private var season = 1
    private lateinit var backdrop: ImageView; private lateinit var logo: ImageView; private lateinit var nameTv: TextView
    private lateinit var facts: TextView; private lateinit var genreLine: TextView; private lateinit var castLine: TextView
    private lateinit var desc: TextView; private lateinit var playBtn: TextView
    private lateinit var myListBtn: TextView; private lateinit var trailerBtn: TextView
    private lateinit var trailerHost: FrameLayout; private lateinit var trailerBadge: TextView; private lateinit var trailerMuteBtn: TextView
    private var trailerWebView: android.webkit.WebView? = null
    private var fullscreenTrailerDialog: Dialog? = null
    private var trailerMuted = false
    private var trailerActive = false
    private var trailerToken = 0
    private var activityResumed = false
    private val trailerPolicy = TrailerFallbackPolicy()
    private val startTrailerRunnable = Runnable { maybeStartDetailTrailer() }
    private lateinit var metadataChips: LinearLayout
    private lateinit var seasonRow: LinearLayout; private lateinit var epList: RecyclerView; private lateinit var body: LinearLayout
    private lateinit var recHeader: TextView; private lateinit var recList: RecyclerView
    private var recommendedTitles = listOf<Movies.Title>()
    private lateinit var loading: ProgressBar
    private var selectedEpisode: Pair<Int, Int>? = null
    private var preferredProvider: String? = null

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        ImmersiveUi.hide(window)
        val i = intent
        preferredProvider = i.getStringExtra("provider")
        title = Movies.Title(i.getStringExtra("imdb") ?: "", i.getIntExtra("tmdb", 0), i.getStringExtra("type") ?: "movie",
            i.getStringExtra("name") ?: "", i.getStringExtra("poster") ?: "", i.getStringExtra("bg") ?: "", i.getStringExtra("logo") ?: "",
            i.getStringExtra("year") ?: "", i.getStringExtra("rating") ?: "",
            (i.getStringExtra("genres") ?: "").split("|").filter { it.isNotEmpty() }, i.getStringExtra("desc") ?: "",
            i.getStringExtra("runtime") ?: "", (i.getStringExtra("cast") ?: "").split("|").filter { it.isNotEmpty() },
            i.getStringExtra("trailerKey") ?: "")
        selectedEpisode = lastEpisode()
        build(); bind()
        io.execute {
            var (t, eps) = try { Movies.details(title.type, title.tmdb) } catch (_: Exception) { null to emptyList() }
            if (t == null && title.isSeries && title.tmdb > 0 && "Anime" in title.genres) {
                val asMovie = try { Movies.details("movie", title.tmdb) } catch (_: Exception) { null to emptyList() }
                if (asMovie.first != null) {
                    t = asMovie.first
                    eps = emptyList()
                }
            }
            val resolvedSeries = (t ?: title).isSeries
            if (resolvedSeries && eps.isEmpty() && title.tmdb > 0) {
                eps = try { ElfuraClient.episodes(title.tmdb) } catch (_: Exception) { emptyList() }
            }
            val recs = if (title.tmdb > 0) try {
                Movies.recommendations(title.type, title.tmdb).filter { it.imdb != title.imdb }.take(20)
            } catch (_: Exception) { emptyList() } else emptyList()
            ui.post {
                if (isFinishing || isDestroyed) return@post
                loading.visibility = View.GONE
                if (t != null) title = t.copy(
                    tmdb = if (t.tmdb > 0) t.tmdb else title.tmdb,
                    genres = if ("Anime" in title.genres && "Anime" !in t.genres) listOf("Anime") + t.genres else t.genres
                )
                episodes = eps; seasons = eps.map { it.season }.distinct().sorted()
                val last = prefs.getInt("last_season_${title.imdb}", seasons.firstOrNull() ?: 1)
                season = if (last in seasons) last else seasons.firstOrNull() ?: 1
                selectedEpisode = lastEpisode()
                bind(); if (title.isSeries) bindSeasons()
                if (recs.isNotEmpty()) {
                    recommendedTitles = recs
                    recHeader.visibility = View.VISIBLE
                    recList.visibility = View.VISIBLE
                    recAdapter.notifyDataSetChanged()
                }
            }
        }
    }

    private fun tv(size: Float, color: Int, face: Typeface) = TextView(this).apply { textSize = size; setTextColor(color); typeface = face }

    private fun build() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root = FrameLayout(this); root.setBackgroundColor(Accent.ABYSS)
        // Gradients fade to the ground colour itself, so a palette change cannot leave an old navy behind.
        val gr = Color.red(Accent.ABYSS); val gg = Color.green(Accent.ABYSS); val gb = Color.blue(Accent.ABYSS)
        // Obsidian cinema ground + JioHotstar full-bleed auto-playing trailer backdrop.
        backdrop = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; alpha = 0f }
        root.addView(backdrop, FrameLayout.LayoutParams(-1, -1))
        trailerHost = FrameLayout(this).apply {
            alpha = 0f
            visibility = View.GONE
        }
        root.addView(trailerHost, FrameLayout.LayoutParams(-1, -1))
        root.addView(View(this).apply {
            background = getDrawable(R.drawable.jio_hero_scrim)
        }, FrameLayout.LayoutParams(-1, -1))

        val compact = resources.configuration.screenHeightDp < 420
        val portrait = resources.displayMetrics.widthPixels < resources.displayMetrics.heightPixels
        val inset = (if (portrait) 20 else if (compact) 28 else 48) * dp
        val textWidth = (resources.displayMetrics.widthPixels * if (portrait) 0.88f else if (compact) 0.73f else 0.62f).toInt()
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(inset.toInt(), ((if (portrait) 84 else if (compact) 92 else 108) * dp).toInt(), inset.toInt(), (32 * dp).toInt()) }
        body.addView(tv(if (compact) 9f else 11f, Accent.BRAND_LIGHT, fSemi).apply {
            text = JioHotstarFormat.heroEyebrow(title); letterSpacing = 0.24f
        },
            LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = (10 * dp).toInt() })
        logo = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_START; adjustViewBounds = true; visibility = View.GONE }
        body.addView(logo, LinearLayout.LayoutParams(minOf(textWidth, (420 * dp).toInt()), ((if (compact) 70 else 104) * dp).toInt()))
        nameTv = tv(if (compact) 28f else 40f, Accent.TEXT, fBold).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }
        body.addView(nameTv, LinearLayout.LayoutParams(textWidth, -2))
        facts = tv(if (compact) 12f else 13f, Accent.TEXT, fSemi)
        body.addView(facts, LinearLayout.LayoutParams(-2, -2).apply { topMargin = (10 * dp).toInt() })
        genreLine = tv(if (compact) 11f else 12f, Accent.BRAND_LIGHT, fSemi).apply { visibility = View.GONE }
        body.addView(genreLine, LinearLayout.LayoutParams(-2, -2).apply { topMargin = (6 * dp).toInt() })
        metadataChips = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        desc = tv(if (compact) 12f else 13.5f, 0xFFDDE1E8.toInt(), fBody).apply {
            maxLines = if (compact) 3 else 4; ellipsize = android.text.TextUtils.TruncateAt.END; setLineSpacing(0f, 1.32f)
        }
        body.addView(desc, LinearLayout.LayoutParams(textWidth, -2).apply { topMargin = (8 * dp).toInt() })
        castLine = tv(if (compact) 10.5f else 11.5f, Accent.DIM, fBody).apply {
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; visibility = View.GONE
        }
        body.addView(castLine, LinearLayout.LayoutParams(textWidth, -2).apply { topMargin = (6 * dp).toInt() })

        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        playBtn = button("▶  Watch Now", primary = true) { stopDetailTrailer(destroy = true); playCurrent() }
        buttons.addView(playBtn)
        myListBtn = button(if (CinemaWatchlist.contains(this, title)) "✓  My List" else "+  My List", primary = false) {
            val added = CinemaWatchlist.toggle(this, title)
            myListBtn.text = if (added) "✓  My List" else "+  My List"
            Toast.makeText(this, if (added) "Added to My List" else "Removed from My List", Toast.LENGTH_SHORT).show()
        }
        buttons.addView(myListBtn, LinearLayout.LayoutParams(-2, -2).apply { marginStart = (10 * dp).toInt() })
        trailerBtn = button("▶  Trailer", primary = false) { openFullscreenTrailer() }.apply {
            visibility = if (JioHotstarFormat.isValidTrailerKey(title.trailerKey)) View.VISIBLE else View.GONE
        }
        buttons.addView(trailerBtn, LinearLayout.LayoutParams(-2, -2).apply { marginStart = (10 * dp).toInt() })
        val altIsOg = preferredProvider != FrostProvider.OG.id
        val altBtn = button(if (altIsOg) "Play OG" else "Play TG", primary = false) {
            stopDetailTrailer(destroy = true)
            playCurrent(if (altIsOg) FrostProvider.OG.id else FrostProvider.FROST.id)
        }
        buttons.addView(altBtn, LinearLayout.LayoutParams(-2, -2).apply { marginStart = (10 * dp).toInt() })
        val serverBtn = button("Servers", primary = false) { showServerPicker() }
        buttons.addView(serverBtn, LinearLayout.LayoutParams(-2, -2).apply { marginStart = (10 * dp).toInt() })
        loading = ProgressBar(this).apply { indeterminateTintList = android.content.res.ColorStateList.valueOf(pageAccent) }
        buttons.addView(loading, LinearLayout.LayoutParams((28 * dp).toInt(), (28 * dp).toInt()).apply { marginStart = (14 * dp).toInt() })
        val buttonScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false; clipChildren = false; clipToPadding = false
            addView(buttons)
        }
        body.addView(buttonScroll, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (26 * dp).toInt() })

        val sc = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; clipChildren = false; clipToPadding = false }
        seasonRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, (8 * dp).toInt(), (40 * dp).toInt(), (8 * dp).toInt()) }
        sc.addView(seasonRow)
        body.addView(sc, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (26 * dp).toInt() })
        epList = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@DetailActivity, RecyclerView.HORIZONTAL, false)
            adapter = epAdapter; itemAnimator = null; clipChildren = false; clipToPadding = false
            overScrollMode = View.OVER_SCROLL_NEVER; setPadding(0, (6 * dp).toInt(), (160 * dp).toInt(), (20 * dp).toInt())
            setItemViewCacheSize(4)
        }
        body.addView(epList, LinearLayout.LayoutParams(-1, -2))
        recHeader = tv(16f, Accent.TEXT, fBold).apply {
            text = "More Like This"
            visibility = View.GONE
        }
        body.addView(recHeader, LinearLayout.LayoutParams(-2, -2).apply { topMargin = (20 * dp).toInt(); bottomMargin = (10 * dp).toInt() })
        recList = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@DetailActivity, RecyclerView.HORIZONTAL, false)
            adapter = recAdapter; itemAnimator = null; clipChildren = false; clipToPadding = false
            overScrollMode = View.OVER_SCROLL_NEVER; setPadding(0, (4 * dp).toInt(), (160 * dp).toInt(), (24 * dp).toInt())
            visibility = View.GONE
            setItemViewCacheSize(4)
        }
        body.addView(recList, LinearLayout.LayoutParams(-1, -2))
        val contentScroll = ScrollView(this).apply { isFillViewport = true; isVerticalScrollBarEnabled = false; addView(body) }
        root.addView(contentScroll, FrameLayout.LayoutParams(-1, -1))
        val toolbar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(inset.toInt(), (8 * dp).toInt(), inset.toInt(), (8 * dp).toInt())
            clipChildren = false; clipToPadding = false; minimumHeight = (72 * dp).toInt()
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.argb(190, gr, gg, gb), Color.TRANSPARENT))
            elevation = 0f
        }
        toolbar.addView(button("‹  Back", false) { finish() })
        toolbar.addView(ImageView(this).apply {
            setImageResource(R.drawable.streamr_crest_only); scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "STREAMR"
        }, LinearLayout.LayoutParams((44 * dp).toInt(), (44 * dp).toInt()).apply { marginStart = (16 * dp).toInt() })
        toolbar.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        trailerBadge = TextView(this).apply {
            text = "●  TRAILER"
            textSize = 10f
            typeface = fBold
            letterSpacing = 0.14f
            setTextColor(Accent.BRAND_LIGHT)
            background = getDrawable(R.drawable.monolith_glass_pill)
            setPadding((10 * dp).toInt(), (4 * dp).toInt(), (10 * dp).toInt(), (4 * dp).toInt())
            visibility = View.GONE
        }
        toolbar.addView(trailerBadge, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = (10 * dp).toInt() })
        trailerMuteBtn = button("🔇  Unmute", primary = false) {
            trailerMuted = !trailerMuted
            trailerMuteBtn.text = if (trailerMuted) "🔇  Unmute" else "🔊  Mute"
            runCatching { trailerWebView?.evaluateJavascript(TrailerFallbackPolicy.buildMuteScript(trailerMuted), null) }
        }.apply {
            textSize = 11.5f
            setPadding((14 * dp).toInt(), (7 * dp).toInt(), (14 * dp).toInt(), (7 * dp).toInt())
            visibility = View.GONE
        }
        toolbar.addView(trailerMuteBtn)
        root.addView(toolbar, FrameLayout.LayoutParams(-1, (76 * dp).toInt(), Gravity.TOP))
        setContentView(root)

        // Staggered entrance: each block rises in a beat after the one above it.
        for (i in 0 until body.childCount) Motion.rise(body.getChildAt(i), delay = 60L + i * 55L, distanceDp = 20f, duration = 480)
        playBtn.requestFocus()
    }

    private fun button(label: String, primary: Boolean, onClick: () -> Unit) = TextView(this).apply {
        text = label; textSize = 14f; typeface = fSemi; gravity = Gravity.CENTER; isFocusable = true; isClickable = true
        setPadding((28 * dp).toInt(), (13 * dp).toInt(), (28 * dp).toInt(), (13 * dp).toInt())
        val fill = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = 14f * dp
            setColor(if (primary) 0xFFF7F5F0.toInt() else 0xCC111115.toInt())
            setStroke((1 * dp).toInt().coerceAtLeast(1), if (primary) 0xFFFFFFFF.toInt() else 0x38F5D69B)
        }
        background = fill
        setTextColor(if (primary) Accent.ABYSS else Accent.TEXT)
        setOnFocusChangeListener { _, f ->
            fill.setColor(if (f) Accent.BRAND else if (primary) 0xFFF7F5F0.toInt() else 0xCC111115.toInt())
            fill.setStroke((if (f) 1.5f * dp else 1f * dp).toInt().coerceAtLeast(1), if (f) 0xFFFFFFFF.toInt() else if (primary) 0xFFFFFFFF.toInt() else 0x38F5D69B)
            setTextColor(if (f || primary) Accent.ABYSS else Accent.TEXT)
            Motion.focus(this, f, scale = 1.05f, liftDp = 0f, glow = Accent.BRAND_LIGHT)
        }
        setOnClickListener { onClick() }
    }

    private fun bind() {
        if (title.background.isNotEmpty()) backdrop.load(title.background) {
            crossfade(true); listener(onSuccess = { _, _ ->
                // Fade in, then a slow Ken Burns settle so the still feels alive.
                if (backdrop.alpha < 1f && Motion.enabled) { backdrop.scaleX = 1.08f; backdrop.scaleY = 1.08f }
                backdrop.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(if (Motion.enabled) 9000 else 0)
                    .setInterpolator(DecelerateInterpolator(1.4f)).start()
            })
        }
        nameTv.text = title.name
        if (title.logo.isNotEmpty()) logo.load(title.logo) {
            listener(onSuccess = { _, _ -> logo.visibility = View.VISIBLE; nameTv.visibility = View.GONE },
                onError = { _, _ -> logo.visibility = View.GONE; nameTv.visibility = View.VISIBLE })
        }
        // Clean JioHotstar middot metadata line + pipe-separated genres + cast
        facts.text = JioHotstarFormat.metadataLine(
            year = title.year,
            runtime = title.runtime,
            genre = "",
            rating = title.rating,
            isSeries = title.isSeries
        )
        val gLine = JioHotstarFormat.genreLine(title.genres)
        genreLine.text = gLine
        genreLine.visibility = if (gLine.isNotEmpty()) View.VISIBLE else View.GONE
        if (title.cast.isNotEmpty()) {
            castLine.text = "Starring: " + title.cast.take(4).joinToString(", ")
            castLine.visibility = View.VISIBLE
        } else {
            castLine.visibility = View.GONE
        }
        metadataChips.removeAllViews()
        desc.text = title.description
        playBtn.text = if (title.isSeries) {
            val (s, e) = lastEpisode(); "▶   Watch  S$s E$e"
        } else "▶   Watch Now"
        myListBtn.text = if (CinemaWatchlist.contains(this, title)) "✓  My List" else "+  My List"
        trailerBtn.visibility = if (JioHotstarFormat.isValidTrailerKey(title.trailerKey)) View.VISIBLE else View.GONE
        ui.removeCallbacks(startTrailerRunnable)
        if (JioHotstarFormat.isValidTrailerKey(title.trailerKey) && !trailerActive && !isFinishing && !isDestroyed) {
            ui.postDelayed(startTrailerRunnable, 900L)
        }
    }

    @android.annotation.SuppressLint("AddJavascriptInterface")
    private fun maybeStartDetailTrailer() {
        val key = title.trailerKey
        if (!activityResumed || isFinishing || isDestroyed || !JioHotstarFormat.isValidTrailerKey(key) || !trailerPolicy.shouldAttempt(key)) return
        if (!JioHotstarFormat.canAutoSpawnTrailer()) return
        val html = JioHotstarFormat.buildYouTubeHtml(key, muted = trailerMuted, ambientCrop = true, loop = true) ?: return
        stopDetailTrailer(destroy = false)
        val token = ++trailerToken
        val wv = trailerWebView ?: JioHotstarFormat.createTrailerWebView(this).also { created ->
            trailerWebView = created
            trailerHost.addView(created, FrameLayout.LayoutParams(-1, -1))
        }
        val settled = java.util.concurrent.atomic.AtomicBoolean(false)
        runCatching { wv.onResume() }
        // Keep WebView host VISIBLE (alpha=0) while loading so Chromium lays it out at full screen dimensions.
        trailerHost.animate().cancel()
        trailerHost.alpha = 0f
        trailerHost.visibility = View.VISIBLE
        runCatching { wv.removeJavascriptInterface("AktvTrailer") }
        wv.addJavascriptInterface(object {
            @android.webkit.JavascriptInterface
            fun onPlaying() {
                ui.post {
                    if (!activityResumed || token != trailerToken || isFinishing || isDestroyed || trailerWebView !== wv) return@post
                    settled.set(true)
                    trailerActive = true
                    trailerPolicy.markSucceeded(key)
                    JioHotstarFormat.recordTrailerSuccess()
                    trailerHost.visibility = View.VISIBLE
                    trailerHost.animate().alpha(1f).setDuration(420).start()
                    trailerBadge.visibility = View.VISIBLE
                    trailerMuteBtn.text = if (trailerMuted) "🔇  Unmute" else "🔊  Mute"
                    trailerMuteBtn.visibility = View.VISIBLE
                }
            }
            @android.webkit.JavascriptInterface
            fun onBuffering(buffering: Boolean) {
                ui.post {
                    if (!activityResumed || token != trailerToken || isFinishing || isDestroyed || trailerWebView !== wv || !trailerActive) return@post
                    trailerHost.animate().cancel()
                    trailerHost.visibility = View.VISIBLE
                    if (buffering) {
                        trailerHost.alpha = 0.01f
                    } else {
                        trailerHost.animate().alpha(1f).setDuration(260).start()
                    }
                }
            }
            @android.webkit.JavascriptInterface
            fun onFailed() {
                ui.post {
                    if (token != trailerToken || trailerWebView !== wv || !settled.compareAndSet(false, true)) return@post
                    trailerPolicy.markFailed(key)
                    stopDetailTrailer(destroy = false)
                }
            }
        }, "AktvTrailer")
        wv.webViewClient = object : android.webkit.WebViewClient() {
            override fun onReceivedError(view: android.webkit.WebView?, req: android.webkit.WebResourceRequest?, err: android.webkit.WebResourceError?) {
                if (req?.isForMainFrame == true && token == trailerToken && settled.compareAndSet(false, true)) {
                    trailerPolicy.markFailed(key)
                    ui.post { if (token == trailerToken) stopDetailTrailer(destroy = false) }
                }
            }
            override fun onReceivedHttpError(view: android.webkit.WebView?, req: android.webkit.WebResourceRequest?, resp: android.webkit.WebResourceResponse?) {
                if (req?.isForMainFrame == true && token == trailerToken && (resp?.statusCode ?: 0) >= 400 && settled.compareAndSet(false, true)) {
                    trailerPolicy.markFailed(key)
                    ui.post { if (token == trailerToken) stopDetailTrailer(destroy = false) }
                }
            }
            override fun onRenderProcessGone(view: android.webkit.WebView?, detail: android.webkit.RenderProcessGoneDetail?): Boolean {
                JioHotstarFormat.recordRendererCrash(didCrash = detail?.didCrash() == true)
                settled.set(true)
                if (trailerWebView === view) trailerWebView = null
                runCatching {
                    (view?.parent as? android.view.ViewGroup)?.removeView(view)
                    view?.destroy()
                }
                ui.post { stopDetailTrailer(destroy = false) }
                return true
            }
        }
        wv.loadDataWithBaseURL(JioHotstarFormat.TRAILER_BASE_URL, html, "text/html", "utf-8", null)
    }

    private fun stopDetailTrailer(destroy: Boolean = true) {
        ui.removeCallbacks(startTrailerRunnable)
        trailerToken++
        trailerActive = false
        trailerBadge.visibility = View.GONE
        trailerMuteBtn.visibility = View.GONE
        trailerHost.animate().cancel()
        trailerHost.alpha = 0f
        trailerHost.visibility = View.GONE
        if (destroy) {
            JioHotstarFormat.releaseWebView(trailerWebView, destroy = true)
            trailerWebView = null
        } else {
            JioHotstarFormat.releaseWebView(trailerWebView, destroy = false)
        }
    }

    private fun dismissFullscreenTrailer() {
        val dlg = fullscreenTrailerDialog
        fullscreenTrailerDialog = null
        runCatching { if (dlg != null && dlg.isShowing) dlg.dismiss() }
    }

    private fun openFullscreenTrailer() {
        val key = title.trailerKey
        if (!JioHotstarFormat.isValidTrailerKey(key)) {
            Toast.makeText(this, "Trailer unavailable for this title", Toast.LENGTH_SHORT).show()
            return
        }
        stopDetailTrailer(destroy = true)
        dismissFullscreenTrailer()
        fullscreenTrailerDialog = JioHotstarFormat.showFullscreenTrailer(this, title, key) {
            fullscreenTrailerDialog = null
            if (activityResumed && !isFinishing && !isDestroyed && JioHotstarFormat.isValidTrailerKey(title.trailerKey)) {
                ui.postDelayed(startTrailerRunnable, 1200L)
            }
        }
    }

    private fun metadataChip(label: String) = TextView(this).apply {
        text = label; textSize = 10f; typeface = fSemi; setTextColor(Accent.DIM)
        setPadding((11 * dp).toInt(), (6 * dp).toInt(), (11 * dp).toInt(), (6 * dp).toInt())
        background = GlassDrawable(dp, 100f, restAlpha = 0.12f, shine = false)
    }

    private fun lastEpisode(): Pair<Int, Int> {
        val s = prefs.getInt("last_season_${title.imdb}", episodes.firstOrNull()?.season ?: 1)
        val e = prefs.getInt("last_ep_${title.imdb}", episodes.firstOrNull { it.season == s }?.episode ?: 1)
        return s to e
    }

    private fun bindSeasons() {
        seasonRow.removeAllViews()
        if (seasons.isEmpty()) return
        seasons.forEach { s ->
            val chip = TextView(this).apply {
                text = "Season $s"; textSize = 14f; typeface = fSemi; isFocusable = true; isClickable = true
                setPadding((20 * dp).toInt(), (9 * dp).toInt(), (20 * dp).toInt(), (9 * dp).toInt())
                background = GlassKit.pill(dp, rest = 0.08f)
                val style = { f: Boolean ->
                    isActivated = s == season
                    setTextColor(if (f || s == season) Accent.TEXT else Accent.DIM)
                }
                style(false); tag = style
                setOnFocusChangeListener { _, f -> style(f); if (f && season != s) { season = s; refreshSeasonChips(); showSeason() } }
                setOnClickListener { season = s; refreshSeasonChips(); showSeason(); epList.post { epList.getChildAt(0)?.requestFocus() } }
            }
            seasonRow.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = (10 * dp).toInt() })
        }
        showSeason()
    }

    @Suppress("UNCHECKED_CAST")
    private fun refreshSeasonChips() {
        for (i in 0 until seasonRow.childCount) { val c = seasonRow.getChildAt(i); (c.tag as? (Boolean) -> Unit)?.invoke(c.isFocused) }
    }

    private var seasonEps = listOf<Movies.Episode>()
    private fun showSeason() {
        seasonEps = episodes.filter { it.season == season }
        epAdapter.notifyDataSetChanged(); epList.scrollToPosition(0)
        epList.alpha = 0f; epList.animate().alpha(1f).setDuration(260).start()
    }

    private val epAdapter = object : RecyclerView.Adapter<VH>() {
        override fun getItemCount() = seasonEps.size
        override fun onCreateViewHolder(p: ViewGroup, t: Int): VH {
            val card = LinearLayout(p.context).apply { orientation = LinearLayout.VERTICAL; isFocusable = true; isClickable = true }
            val img = ImageView(p.context).apply { scaleType = ImageView.ScaleType.CENTER_CROP; id = 1; clipToOutline = true
                background = GradientDrawable().apply { cornerRadius = 12 * dp; setColor(Color.argb(30, 255, 255, 255)) }
                foreground = getDrawable(R.drawable.flix_ring); isDuplicateParentStateEnabled = true }
            card.addView(img, LinearLayout.LayoutParams((240 * dp).toInt(), (135 * dp).toInt()))
            val n = tv(14f, Accent.TEXT, fSemi).apply { id = 2; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
            card.addView(n, LinearLayout.LayoutParams((240 * dp).toInt(), -2).apply { topMargin = (10 * dp).toInt() })
            card.addView(View(p.context).apply { id = 3; setBackgroundColor(pageAccent); visibility = View.GONE },
                LinearLayout.LayoutParams((240 * dp).toInt(), (2 * dp).toInt()).apply { topMargin = (5 * dp).toInt() })
            card.layoutParams = RecyclerView.LayoutParams(-2, -2).apply { marginEnd = (18 * dp).toInt() }
            return VH(card)
        }
        override fun onBindViewHolder(h: VH, i: Int) {
            val e = seasonEps[i]; val v = h.itemView
            val img = v.findViewById<ImageView>(1); img.setImageDrawable(null); if (e.thumb.isNotEmpty()) img.load(e.thumb) { crossfade(true) }
            v.findViewById<TextView>(2).text = "${e.episode}. ${e.name}"
            v.setOnFocusChangeListener { x, f ->
                Motion.focus(x, f, scale = 1.07f, liftDp = 16f, glow = Accent.BRAND_LIGHT)
                (x as LinearLayout).getChildAt(1).let { (it as TextView).setTextColor(if (f) Accent.TEXT else Accent.DIM) }
                if (f) {
                    selectedEpisode = e.season to e.episode
                    desc.text = e.overview.ifEmpty { title.description }
                    updateEpisodeMarkers()
                }
            }
            (v as LinearLayout).getChildAt(1).let { (it as TextView).setTextColor(Accent.DIM) }
            v.findViewById<View>(3).visibility = if (selectedEpisode == (e.season to e.episode)) View.VISIBLE else View.GONE
            v.setOnClickListener { selectedEpisode = e.season to e.episode; play(e.season, e.episode) }
        }
    }

    private fun updateEpisodeMarkers() {
        for (i in 0 until epList.childCount) {
            val child = epList.getChildAt(i)
            val position = epList.getChildAdapterPosition(child)
            val episode = seasonEps.getOrNull(position)
            child.findViewById<View>(3)?.visibility = if (episode != null && selectedEpisode == (episode.season to episode.episode)) View.VISIBLE else View.GONE
        }
    }

    private val recAdapter = object : RecyclerView.Adapter<VH>() {
        override fun getItemCount() = recommendedTitles.size
        override fun onCreateViewHolder(p: ViewGroup, t: Int): VH {
            val card = LinearLayout(p.context).apply { orientation = LinearLayout.VERTICAL; isFocusable = true; isClickable = true }
            val img = ImageView(p.context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP; id = 1; clipToOutline = true
                background = GradientDrawable().apply { cornerRadius = 14 * dp; setColor(Color.argb(30, 56, 189, 248)) }
                foreground = getDrawable(R.drawable.flix_ring_poster); isDuplicateParentStateEnabled = true
            }
            card.addView(img, LinearLayout.LayoutParams((128 * dp).toInt(), (192 * dp).toInt()))
            val name = tv(12f, Accent.TEXT, fSemi).apply { id = 2; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
            card.addView(name, LinearLayout.LayoutParams((128 * dp).toInt(), -2).apply { topMargin = (8 * dp).toInt() })
            card.layoutParams = RecyclerView.LayoutParams(-2, -2).apply { marginEnd = (16 * dp).toInt() }
            return VH(card)
        }
        override fun onBindViewHolder(h: VH, i: Int) {
            val item = recommendedTitles[i]
            val v = h.itemView
            val img = v.findViewById<ImageView>(1)
            img.setImageDrawable(null)
            if (item.poster.isNotEmpty()) img.load(StreamrApp.fastPosterUrl(item.poster, StreamrApp.isMemoryConstrained(v.context))) { crossfade(false) }
            val label = v.findViewById<TextView>(2)
            label.text = item.name
            label.setTextColor(Accent.DIM)
            v.setOnFocusChangeListener { x, f ->
                Motion.focus(x, f, scale = 1.07f, glow = Accent.BRAND_LIGHT)
                label.setTextColor(if (f) Accent.TEXT else Accent.DIM)
            }
            v.setOnClickListener { open(this@DetailActivity, item, preferredProvider) }
        }
    }

    /** Dark bottom sheet over the details page: the server list in the app's own glass, not a system box. */
    private fun showServerPicker() {
        val options = listOf(
            "VidEmbed · Primary" to "Citadel (Hindi/Multi-Audio) · Velvet · Knight",
            "TG FROST" to "Alternate native movie sources",
            "TG OUT" to "Backup native movie sources"
        )
        val providerIds = listOf(FrostProvider.OG.id, FrostProvider.FROST.id, FrostProvider.OUT.id)
        val dialog = Dialog(this)
        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val bg = GradientDrawable().apply {
                setColor(Accent.SURFACE)
                cornerRadii = floatArrayOf(20 * dp, 20 * dp, 20 * dp, 20 * dp, 0f, 0f, 0f, 0f)
                setStroke((1 * dp).toInt().coerceAtLeast(1), 0x38FFFFFF)
            }
            background = bg
            setPadding((24 * dp).toInt(), (18 * dp).toInt(), (24 * dp).toInt(), (24 * dp).toInt())
        }
        sheet.addView(tv(17f, Accent.TEXT, fSemi).apply { text = "Play with server" },
            LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = (14 * dp).toInt() })
        val hairline = (1 * dp).toInt().coerceAtLeast(1)
        val focusRing = (2 * dp).toInt().coerceAtLeast(2)
        options.forEachIndexed { index, (label, sub) ->
            val rowBg = GradientDrawable().apply { cornerRadius = 12 * dp }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                isFocusable = true; isClickable = true
                background = rowBg
                setPadding((16 * dp).toInt(), (12 * dp).toInt(), (16 * dp).toInt(), (12 * dp).toInt())
            }
            row.addView(tv(14f, Accent.TEXT, fSemi).apply { text = label })
            row.addView(tv(11f, Accent.DIM, fBody).apply { text = sub },
                LinearLayout.LayoutParams(-2, -2).apply { topMargin = (2 * dp).toInt() })
            val style = { f: Boolean ->
                rowBg.setColor(if (f) 0xCC1E222B.toInt() else 0xCC121419.toInt())
                rowBg.setStroke(if (f) focusRing else hairline, if (f) 0xFFFFFFFF.toInt() else 0x30FFFFFF)
            }
            style(false)
            row.setOnFocusChangeListener { _, f -> style(f) }
            row.setOnClickListener { dialog.dismiss(); playCurrent(providerIds.getOrNull(index)) }
            sheet.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = (8 * dp).toInt() })
            if (index == 0) row.post { row.requestFocus() }
        }
        val cancel = button("Cancel", primary = false) { dialog.dismiss() }
        sheet.addView(cancel, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (8 * dp).toInt() })
        dialog.setContentView(sheet)
        dialog.window?.let { w ->
            w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
            w.setGravity(Gravity.BOTTOM)
            w.attributes = w.attributes.apply { dimAmount = 0.55f; flags = flags or WindowManager.LayoutParams.FLAG_DIM_BEHIND }
        }
        dialog.show()
    }

    private fun playCurrent(providerOverride: String? = preferredProvider) {
        if (title.isSeries) {
            val (s, e) = selectedEpisode ?: lastEpisode()
            play(s, e, providerOverride)
        } else play(0, 0, providerOverride)
    }

    private fun play(s: Int, e: Int, providerOverride: String? = preferredProvider) {
        if (title.tmdb <= 0) { Toast.makeText(this, "This title can't be played right now", Toast.LENGTH_SHORT).show(); return }
        Movies.saveTitle(prefs, title)
        if (title.isSeries) prefs.edit().putInt("last_season_${title.imdb}", s).putInt("last_ep_${title.imdb}", e).apply()
        MoviePlayerActivity.open(this, title, s, e, episodes, provider = providerOverride)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) ImmersiveUi.hide(window)
    }

    override fun onPause() {
        activityResumed = false
        dismissFullscreenTrailer()
        stopDetailTrailer(destroy = true)
        super.onPause()
    }
    override fun onResume() {
        super.onResume()
        activityResumed = true
        if (::playBtn.isInitialized) bind()
    }
    override fun onBackPressed() { dismissFullscreenTrailer(); stopDetailTrailer(destroy = true); finish() }
    override fun onDestroy() {
        activityResumed = false
        dismissFullscreenTrailer()
        stopDetailTrailer(destroy = true)
        io.shutdownNow()
        ui.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
