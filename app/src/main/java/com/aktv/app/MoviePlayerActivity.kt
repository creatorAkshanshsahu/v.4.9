package com.aktv.app

import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.DefaultTimeBar
import androidx.media3.ui.PlayerView
import androidx.media3.ui.TrackSelectionDialogBuilder
import com.aktv.app.remote.CinemaRemoteKeyMap
import com.aktv.app.sync.AudioSyncProcessor
import com.aktv.app.sync.AudioSyncStore
import com.aktv.app.sync.FramerateDriftHint
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** Native TG Frost VOD. No Gecko session, browser URL scraping or live-TV DRM/token policy. */
class MoviePlayerActivity : Activity() {
    companion object {
        fun open(
            context: Context,
            title: Movies.Title,
            season: Int,
            episode: Int,
            episodes: List<Movies.Episode>,
            provider: String? = null,
            directUrls: List<String> = emptyList(),
            directLabels: List<String> = emptyList()
        ) {
            context.startActivity(playbackIntent(context, title, season, episode, episodes, provider, directUrls, directLabels))
        }
        internal fun playbackIntent(
            context: Context,
            title: Movies.Title,
            season: Int,
            episode: Int,
            episodes: List<Movies.Episode>,
            provider: String? = null,
            directUrls: List<String> = emptyList(),
            directLabels: List<String> = emptyList()
        ) =
            Intent(context, MoviePlayerActivity::class.java)
                .putExtra("tmdb", title.tmdb).putExtra("type", if (title.isSeries) "tv" else "movie")
                .putExtra("season", if (title.isSeries) season else 0).putExtra("episode", if (title.isSeries) episode else 0)
                .putExtra("name", title.name)
                .putExtra("episodes", (if (title.isSeries) episodes else emptyList()).take(2000)
                    .flatMap { listOf(it.season, it.episode) }.toIntArray())
                .apply {
                    if (directUrls.isNotEmpty()) putStringArrayListExtra("direct_urls", ArrayList(directUrls))
                    if (directLabels.isNotEmpty()) putStringArrayListExtra("direct_labels", ArrayList(directLabels))
                    val rt = VodDurationGuard.parseMinutes(title.runtime)
                    if (rt > 0) putExtra("runtime", rt)
                    if (!provider.isNullOrBlank()) putExtra("provider", provider)
                }

        fun openDirect(
            context: Context,
            streamId: Int,
            name: String,
            urls: ArrayList<String>,
            labels: ArrayList<String>,
            isSeries: Boolean = false,
            season: Int = 0,
            episode: Int = 0
        ) {
            val intent = Intent(context, MoviePlayerActivity::class.java)
                .putExtra("tmdb", streamId.coerceAtLeast(1))
                .putExtra("type", if (isSeries) "tv" else "movie")
                .putExtra("season", if (isSeries) season.coerceAtLeast(1) else 0)
                .putExtra("episode", if (isSeries) episode.coerceAtLeast(1) else 0)
                .putExtra("name", name)
                .putStringArrayListExtra("direct_urls", urls)
                .putStringArrayListExtra("direct_labels", labels)
            context.startActivity(intent)
        }
    }

    private val ui = Handler(Looper.getMainLooper())
    private val io = Executors.newFixedThreadPool(2)
    private val resolver = FrostResolver()
    private val prefs by lazy { getSharedPreferences("aktv", Context.MODE_PRIVATE) }
    private val dp by lazy { resources.displayMetrics.density }
    private val television by lazy { NativePlaybackPolicy.isTelevision(this) }
    private val lowMemory by lazy { (getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.isLowRamDevice == true }
    private lateinit var title: FrostTitle
    private var titleName = ""
    private var expectedRuntimeMinutes = 0
    private var pinnedOg = false
    private val expiredFourKHubItemIds = LinkedHashSet<String>()
    private var expiredFourKHubTitle: FrostTitle? = null
    private var directSources = emptyList<FrostSource>()
    private var initialized = false
    private var foreground = false
    private var generation = 0
    private var lookup: Future<*>? = null
    private var episodeLookup: Future<*>? = null
    private var runtimeLookup: Future<*>? = null
    private var episodesLoading = false
    private var episodes = emptyList<Pair<Int, Int>>()
    private var provider = FrostProvider.OG
    private var sources = emptyList<FrostSource>()
    /** OG sources found for this title in this session: they stay in the menu even after another provider runs. */
    private var ogCache = emptyList<FrostSource>()
    private val downSourceIdentities = HashSet<String>()
    private var currentSource: FrostSource? = null
    private var playbackSpeed = 1.0f
    private var cropBlackBars = false
    private var imaxMode = false
    private var loopPlayback = false
    private var vidEmbedDirectory = emptyList<VidEmbedClient.ServerEntry>()
    private var vidEmbedHealth = emptyMap<String, VidEmbedClient.HealthResult>()
    private var nxshaServers = AutoEmbedClient.DEFAULT_NXSHA_SERVERS
    private val activePrecheckJobs = ArrayList<Future<*>>()
    @Volatile private var fullPrecheckStarted = false
    private val constrainedTv by lazy { NativePlaybackPolicy.isConstrainedTv(this) }
    private val recovery = VodRecovery()
    private val spatialAudio by lazy { SpatialAudioEngine(this) }
    private val audioSyncProcessor = AudioSyncProcessor()
    private val driftHint = FramerateDriftHint()
    private var syncPill: TextView? = null
    private var syncDrawerDialog: Dialog? = null
    private var lastResolvedSyncKey: AudioSyncStore.SyncKey? = null
    private var syncManuallyAdjustedKey: AudioSyncStore.SyncKey? = null
    private val sourceRecovery = VodStartupPolicy()
    /** One probe per provider per playback session; retries reuse the order it produced. */
    private val probed = HashSet<FrostProvider>()
    private val softwareRetried = HashSet<FrostProvider>()
    private val asyncCodecRetried = HashSet<String>()
    private var compatible = false
    private var forceAsyncCodec = false
    private var triedExtraFourKHub = false
    private var diagnostics = PlaybackDiagnostics()
    private var trace: PlaybackDiagnostics.Attempt? = null
    private var player: ExoPlayer? = null
    private var surfaceWait: Pair<SurfaceHolder, SurfaceHolder.Callback>? = null
    private var dialog: Dialog? = null
    private var lastPosition = 0L
    private var lastDuration = 0L
    private var desiredPlay = true
    private var frame = false
    private var frameAt = 0L
    private var framePosition = 0L
    private var sourceConfirmed = false
    private var failed = false
    private var startupAt = 0L
    private var attemptAt = 0L
    private var bufferingAt = 0L
    private var savedAt = 0L
    private var lastFailure = ""

    private lateinit var view: PlayerView
    private lateinit var overlay: FrameLayout
    private lateinit var vodScrubBar: DefaultTimeBar
    private lateinit var vodPosLabel: TextView
    private lateinit var vodDurLabel: TextView
    private lateinit var heading: TextView
    private lateinit var episodeLine: TextView
    private lateinit var timeLine: TextView
    /** Cyber HUD telemetry under the clock: resolution, frame rate, codec, dropped frames. */
    private lateinit var hud: TextView
    /** One container correction per address: a mislabelled source is retried once, never in a loop. */
    private val containerRetried = HashSet<String>()
    private val subtitleRetried = HashSet<String>()
    private val bogusClipSkipped = HashSet<String>()
    private val confirmedShortClips = HashSet<String>()
    private val shortClipConfirmation = ShortClipConfirmation()
    private val startedIdentities = HashSet<String>()
    private var selectedQualityTier: Int? = null
    private val serverCheckResults = java.util.concurrent.ConcurrentHashMap<String, String>()
    @Volatile private var serverPrecheckToken = 0
    @Volatile private var serverPrecheckListener: (() -> Unit)? = null
    private lateinit var status: TextView
    private lateinit var spinner: ProgressBar
    private lateinit var nextButton: TextView
    private lateinit var sourcesButton: TextView
    private lateinit var episodesButton: TextView
    private lateinit var autoNextButton: TextView
    private val actionButtons = mutableListOf<View>()

    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        CrashLog.install(this)
        if (constrainedTv || lowMemory) {
            runCatching { coil.Coil.imageLoader(this).memoryCache?.clear() }
        }
        try {
            title = FrostTitle(intent.getIntExtra("tmdb", 0), intent.getStringExtra("type").orEmpty(),
                saved?.getInt("season") ?: intent.getIntExtra("season", 0),
                saved?.getInt("episode") ?: intent.getIntExtra("episode", 0))
        } catch (bad: IllegalArgumentException) {
            Toast.makeText(this, "This movie or episode has no valid TMDB identity.", Toast.LENGTH_LONG).show()
            CrashLog.record(this, bad); finish(); return
        }
        titleName = intent.getStringExtra("name").orEmpty().take(180)
        expectedRuntimeMinutes = (saved?.getInt("runtime") ?: intent.getIntExtra("runtime", 0)).coerceAtLeast(0)
        val explicitProvider = saved?.getString("provider") ?: intent.getStringExtra("provider")
        pinnedOg = saved?.getBoolean("pinned_og") ?: (explicitProvider == FrostProvider.OG.id)
        provider = FrostProvider.values().firstOrNull {
            it.id == (explicitProvider ?: prefs.getString("vod_provider_${title.progressKey}", null))
        } ?: FrostProvider.OG
        episodes = VodProgress.episodes(intent.getIntArrayExtra("episodes"))
        val rawDirectUrls = intent.getStringArrayListExtra("direct_urls").orEmpty()
        val rawDirectLabels = intent.getStringArrayListExtra("direct_labels").orEmpty()
        directSources = rawDirectUrls.mapIndexedNotNull { idx, u ->
            val trimmed = u.trim()
            if (!trimmed.startsWith("http", true)) null
            else FrostSource(
                provider = FrostProvider.OG,
                identity = "xtream_direct:$idx:${title.id}",
                url = trimmed,
                format = if (trimmed.substringBefore('?').endsWith(".m3u8", true)) VodFormat.HLS else VodFormat.MP4,
                quality = "",
                language = "",
                hevc = false,
                headers = mapOf("User-Agent" to XtreamClient.PLAYER_USER_AGENT),
                subtitles = emptyList(),
                credentialOrigin = XtreamClient.XTREAM_ORIGIN_TAG,
                scraperName = rawDirectLabels.getOrNull(idx)?.takeIf { it.isNotBlank() } ?: "StarShare"
            )
        }
        desiredPlay = saved?.getBoolean("play", true) ?: true
        restoreProgress()
        saved?.getLong("position")?.let { lastPosition = it.coerceAtLeast(0) }
        NativePlaybackPolicy.applyWindowHdrMode(this, NativePlaybackPolicy.isDolbyVisionEnabled(this))
        try {
            buildUi()
            initialized = true
        } catch (error: Throwable) {
            // A player that cannot build its own surface closes politely and leaves the reason behind.
            CrashLog.record(this, error)
            Toast.makeText(this, "The player could not open this title.", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    private fun buildUi() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemUi()
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        view = PlayerView(this).apply {
            useController = true
            controllerShowTimeoutMs = 5200
            controllerAutoShow = true
            resizeMode = vodAspectResizeMode()
            setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
            setShowSubtitleButton(true)
            setShowNextButton(false); setShowPreviousButton(false)
            setKeepContentOnPlayerReset(false)
            setShutterBackgroundColor(Color.BLACK)
            setDefaultArtwork(getDrawable(R.drawable.home_hero_cinematic))
            useArtwork = true
        }
        root.addView(view, FrameLayout.LayoutParams(-1, -1))
        // Hide PlayerView's built-in bottom bar & duplicate progress bar so only our single golden vodScrubBar
        // and non-overlapping bottom pill dock render cleanly.
        view.findViewById<View>(androidx.media3.ui.R.id.exo_bottom_bar)?.visibility = View.GONE
        view.findViewById<View>(androidx.media3.ui.R.id.exo_progress)?.visibility = View.GONE
        for (hideId in listOf("exo_time", "exo_basic_controls", "exo_extra_controls")) {
            val resId = resources.getIdentifier(hideId, "id", packageName)
                .takeIf { it != 0 } ?: resources.getIdentifier(hideId, "id", "androidx.media3.ui")
            if (resId != 0) view.findViewById<View>(resId)?.visibility = View.GONE
        }
        // Style center ExoPlayer transport controls with KOSMA tactile 3D glass & metallic bezel rims
        val kosmaPlayRing = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            colors = intArrayOf(0xCC2A2418.toInt(), 0xD912141B.toInt())
            gradientType = GradientDrawable.RADIAL_GRADIENT
            gradientRadius = 42f * dp
            setStroke(px(1).coerceAtLeast(2), 0xCC00E5FF.toInt())
        }
        view.findViewById<View>(androidx.media3.ui.R.id.exo_play_pause)?.background = kosmaPlayRing
        for (idName in listOf("exo_rew_with_amount", "exo_ffwd_with_amount", "exo_rew", "exo_ffwd")) {
            val resId = resources.getIdentifier(idName, "id", packageName)
                .takeIf { it != 0 } ?: resources.getIdentifier(idName, "id", "androidx.media3.ui")
            if (resId != 0) {
                view.findViewById<View>(resId)?.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0xBF10131A.toInt())
                    setStroke(px(1).coerceAtLeast(1), 0x44FFFFFF)
                }
            }
        }
        DolbyVisionEngine.applyToPlayerView(this, view)

        overlay = FrameLayout(this)
        overlay.addView(View(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xD806070A.toInt(), 0x6606070A, Color.TRANSPARENT))
        }, FrameLayout.LayoutParams(-1, px(152), Gravity.TOP))
        overlay.addView(View(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(0xEB06070A.toInt(), 0x7806070A, Color.TRANSPARENT))
        }, FrameLayout.LayoutParams(-1, px(214), Gravity.BOTTOM))

        val screenHdp = resources.displayMetrics.heightPixels / dp
        val compactH = screenHdp < 460f
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        }
        val back = ImageView(this).apply {
            id = View.generateViewId()
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xCC11141C.toInt())
                setStroke(px(1).coerceAtLeast(1), 0x42FFFFFF)
            }
            setImageResource(R.drawable.ic_back)
            scaleType = ImageView.ScaleType.CENTER
            contentDescription = "Back"; isFocusable = true; isClickable = true
            setOnClickListener { finish() }
            setOnFocusChangeListener { v, focused ->
                (v.background as? GradientDrawable)?.apply {
                    setColor(if (focused) 0xFFF8FAFC.toInt() else 0xCC0E1320.toInt())
                    setStroke(px(1).coerceAtLeast(2), if (focused) Accent.BRAND else 0x42FFFFFF)
                }
                (v as ImageView).setColorFilter(if (focused) Accent.ABYSS else Color.WHITE)
                v.animate().scaleX(if (focused) 1.08f else 1f).scaleY(if (focused) 1.08f else 1f).setDuration(130).start()
                if (focused) { setOverlayVisible(true); if (!failed) view.showController() }
            }
        }
        actionButtons += back
        val backSize = px(if (compactH) 40 else 44)
        topBar.addView(back, LinearLayout.LayoutParams(backSize, backSize))
        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(14), 0, px(12), 0)
        }
        topBar.addView(titles, LinearLayout.LayoutParams(0, -2, 1f))
        val rajdhani = androidx.core.content.res.ResourcesCompat.getFont(this@MoviePlayerActivity, R.font.rajdhani_bold)
        val soraBold = androidx.core.content.res.ResourcesCompat.getFont(this@MoviePlayerActivity, R.font.sora_bold)
        val topRightCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.END
        }
        // Panchayat-style top-right pill bar: Download · Audio & Subtitles · Server · Auto Next · Episodes
        val topRight = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        }
        val dlPill = button("Download") { startDownloadCurrent() }
        val subsPill = button("Audio & Subtitles") { showTracks() }
        sourcesButton = button("Server") { showServersPanel() }
        autoNextButton = button("") {
            prefs.edit().putBoolean("vod_auto_next", !prefs.getBoolean("vod_auto_next", true)).apply()
            updateTitle()
        }
        episodesButton = button("Episodes") { showEpisodes() }
        topRight.addView(dlPill)
        topRight.addView(subsPill)
        topRight.addView(sourcesButton)
        topRight.addView(autoNextButton)
        topRight.addView(episodesButton)
        val topRightScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false; clipToPadding = false; addView(topRight)
        }
        topRightCol.addView(topRightScroll, LinearLayout.LayoutParams(-2, -2))
        hud = TextView(this).apply {
            textSize = 10.5f; setTextColor(Accent.BRAND_LIGHT); typeface = rajdhani; letterSpacing = 0.11f
            text = "DOLBY VISION  ·  DOLBY ATMOS"
        }
        topRightCol.addView(hud, LinearLayout.LayoutParams(-2, -2).apply { topMargin = px(5); rightMargin = px(6) })

        heading = TextView(this).apply {
            textSize = if (compactH) 19f else 23f; setTextColor(Accent.TEXT); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            letterSpacing = -0.01f
            typeface = soraBold ?: rajdhani
            includeFontPadding = false
            setShadowLayer(px(10).toFloat(), 0f, px(2).toFloat(), 0xBB000000.toInt())
        }
        titles.addView(heading, LinearLayout.LayoutParams(-1, -2))
        episodeLine = TextView(this).apply {
            textSize = if (compactH) 10.5f else 11.5f; letterSpacing = 0.14f; setTextColor(0xFF94A3B8.toInt()); maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            typeface = rajdhani
            setShadowLayer(px(6).toFloat(), 0f, px(1).toFloat(), 0xAA000000.toInt())
        }
        titles.addView(episodeLine, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(2) })
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.TOP or Gravity.CENTER_VERTICAL
        }
        topRow.addView(topBar, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = px(10) })
        topRow.addView(topRightCol, LinearLayout.LayoutParams(-2, -2))
        overlay.addView(topRow, FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply {
            leftMargin = px(if (compactH) 18 else 28); rightMargin = px(if (compactH) 18 else 26); topMargin = px(if (compactH) 12 else 20)
        })

        // Bottom-left compact cinema telemetry badge (sits cleanly above the golden scrub bar, left of controls)
        val info = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        timeLine = TextView(this).apply {
            textSize = if (compactH) 12.5f else 14f; letterSpacing = 0.06f; setTextColor(0xFFE2E8F0.toInt()); maxLines = 1
            typeface = rajdhani
            setShadowLayer(px(6).toFloat(), 0f, px(1).toFloat(), 0xAA000000.toInt())
        }
        info.addView(timeLine, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = px(10) })
        status = TextView(this).apply {
            textSize = 11f; setTextColor(0xFFF8FAFC.toInt()); maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            background = GradientDrawable().apply {
                cornerRadius = 100f * dp
                setColor(0xBF0F1219.toInt())
                setStroke(px(1).coerceAtLeast(1), 0x2EFFFFFF)
            }
            setPadding(px(12), px(5), px(12), px(5))
        }
        info.addView(status, LinearLayout.LayoutParams(-2, -2))
        val maxInfoWidth = (resources.displayMetrics.widthPixels - px(180)).coerceAtLeast(px(220)).coerceAtMost(px(680))
        overlay.addView(info, FrameLayout.LayoutParams(maxInfoWidth, -2, Gravity.BOTTOM or Gravity.START).apply {
            leftMargin = px(if (compactH) 20 else 30); bottomMargin = px(if (compactH) 98 else 118)
        })

        // Always-visible Panchayat-style golden-amber timeline & timestamps directly inside overlay
        // so the movie progress bar is never hidden behind PlayerView or when selecting a server/seeking!
        val scrubRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(14), px(6), px(14), px(6))
            background = GradientDrawable().apply {
                cornerRadius = 100f * dp
                setColor(0xB80B0E16.toInt())
                setStroke(px(1).coerceAtLeast(1), 0x2EFFFFFF)
            }
        }
        vodPosLabel = TextView(this).apply {
            text = "00:00"; textSize = 12f; setTextColor(0xFFF8FAFC.toInt())
            typeface = rajdhani; letterSpacing = 0.06f; includeFontPadding = false
            minWidth = px(48)
        }
        vodScrubBar = DefaultTimeBar(this, null).apply {
            id = View.generateViewId()
            isFocusable = true; isClickable = true
            setPlayedColor(Accent.BRAND)
            setScrubberColor(0xFFFFFFFF.toInt())
            setBufferedColor(0x66FFFFFF)
            setUnplayedColor(0x33FFFFFF)
            addListener(object : androidx.media3.ui.TimeBar.OnScrubListener {
                override fun onScrubStart(timeBar: androidx.media3.ui.TimeBar, position: Long) {
                    setOverlayVisible(true)
                }
                override fun onScrubMove(timeBar: androidx.media3.ui.TimeBar, position: Long) {
                    vodPosLabel.text = formatClock(position)
                }
                override fun onScrubStop(timeBar: androidx.media3.ui.TimeBar, position: Long, canceled: Boolean) {
                    if (!canceled) player?.seekTo(position.coerceAtLeast(0L))
                    updateWatchTime()
                }
            })
            setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN) {
                    val p = player ?: return@setOnKeyListener false
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_RIGHT -> {
                            p.seekTo((p.currentPosition + 10_000L).coerceAtMost(p.duration.coerceAtLeast(0L)))
                            updateWatchTime()
                            return@setOnKeyListener true
                        }
                        KeyEvent.KEYCODE_DPAD_LEFT -> {
                            p.seekTo((p.currentPosition - 10_000L).coerceAtLeast(0L))
                            updateWatchTime()
                            return@setOnKeyListener true
                        }
                    }
                }
                false
            }
        }
        vodDurLabel = TextView(this).apply {
            text = "00:00"; textSize = 12f; setTextColor(0xFFCBD5E1.toInt())
            typeface = rajdhani; letterSpacing = 0.06f; includeFontPadding = false
            gravity = Gravity.END; minWidth = px(48)
        }
        scrubRow.addView(vodPosLabel, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = px(10) })
        scrubRow.addView(vodScrubBar, LinearLayout.LayoutParams(0, px(26), 1f))
        scrubRow.addView(vodDurLabel, LinearLayout.LayoutParams(-2, -2).apply { marginStart = px(10) })
        overlay.addView(scrubRow, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
            leftMargin = px(if (compactH) 18 else 28)
            rightMargin = px(if (compactH) 18 else 28)
            bottomMargin = px(if (compactH) 60 else 74)
        })

        // Panchayat-style bottom-right utility pill strip: Audio · Quality · IMAX · Screen · Next · Retry
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val audioPill = button("Audio") { showQuickAudioMenu() }.also(row::addView)
        button("Lip-Sync") { showAudioSyncDrawer() }.also {
            syncPill = it
            row.addView(it)
        }
        updateSyncPillLabel()
        val qualityPill = button("Quality") { showQualityDialog() }.also(row::addView)
        lateinit var imaxPill: TextView
        imaxPill = button(if (imaxMode) "IMAX: On" else "IMAX") {
            val msg = toggleImaxMode()
            imaxPill.text = if (imaxMode) "IMAX: On" else "IMAX"
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }.also(row::addView)
        lateinit var aspectBtn: TextView
        aspectBtn = button(vodAspectLabel()) {
            cycleVodAspect()
            aspectBtn.text = vodAspectLabel()
        }.also(row::addView)
        nextButton = button("Next episode") { nextEpisode() }.also(row::addView)
        val retryPill = button("Retry") { desiredPlay = true; begin(provider, fresh = true) }.also(row::addView)
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false; clipToPadding = false; addView(row)
        }
        val bottomDock = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = 100f * dp
                setColor(0xC80C0E14.toInt())
                setStroke(px(1).coerceAtLeast(1), 0x28FFFFFF)
            }
            setPadding(px(10), px(6), px(6), px(6))
            addView(scroll)
        }
        sourcesButton.id = View.generateViewId()
        qualityPill.id = View.generateViewId()
        audioPill.id = View.generateViewId()
        back.nextFocusDownId = vodScrubBar.id
        back.nextFocusRightId = dlPill.id
        dlPill.nextFocusLeftId = back.id
        for (topBtn in listOf(dlPill, subsPill, sourcesButton, autoNextButton, episodesButton)) {
            topBtn.nextFocusDownId = vodScrubBar.id
        }
        vodScrubBar.nextFocusUpId = sourcesButton.id
        vodScrubBar.nextFocusDownId = qualityPill.id
        for (i in 0 until row.childCount) {
            row.getChildAt(i).nextFocusUpId = vodScrubBar.id
        }
        retryPill.nextFocusRightId = retryPill.id
        overlay.addView(bottomDock, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
            leftMargin = px(if (compactH) 18 else 28); rightMargin = px(if (compactH) 18 else 28); bottomMargin = px(if (compactH) 14 else 20)
        })

        // VidRift white rounded "Skip intro" pill above bottom-right of scrub bar.
        val skipIntroBtn = TextView(this).apply {
            text = "Skip intro"
            textSize = 13f
            setTextColor(0xFF0C0C0E.toInt())
            typeface = androidx.core.content.res.ResourcesCompat.getFont(this@MoviePlayerActivity, R.font.sora_semibold)
            setPadding(px(18), px(9), px(18), px(9))
            background = GradientDrawable().apply {
                setColor(0xFFF4F3EF.toInt())
                cornerRadius = 10f * dp
            }
            visibility = View.GONE
            isFocusable = true; isClickable = true
        }
        overlay.addView(skipIntroBtn, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
            rightMargin = px(28); bottomMargin = px(if (compactH) 114 else 138)
        })
        io.submit {
            val intro = VidRiftClient.fetchSkipIntro(title.id, title.isSeries, title.season, title.episode)
            if (intro != null) {
                ui.post {
                    if (isDestroyed) return@post
                    skipIntroBtn.setOnClickListener {
                        player?.seekTo(intro.second)
                        skipIntroBtn.visibility = View.GONE
                    }
                    val pollSkip = object : Runnable {
                        override fun run() {
                            if (isDestroyed) return
                            val pos = player?.currentPosition ?: -1L
                            skipIntroBtn.visibility = if (pos in intro.first..intro.second) View.VISIBLE else View.GONE
                            ui.postDelayed(this, 1000L)
                        }
                    }
                    ui.post(pollSkip)
                }
            }
        }
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        spinner = ProgressBar(this).apply {
            indeterminateTintList = android.content.res.ColorStateList.valueOf(if (title.isSeries) Accent.BRAND_LIGHT else Accent.BRAND)
        }
        root.addView(spinner, FrameLayout.LayoutParams(px(48), px(48), Gravity.CENTER))
        setContentView(root)
        view.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { visibility ->
            setOverlayVisible(visibility == View.VISIBLE || failed || spinner.visibility == View.VISIBLE || actionHasFocus())
            // Keep D-pad focus on Server while connecting, or on play/pause once video frames are rendering.
            if (visibility == View.VISIBLE && television && currentFocus == null) {
                if (!frame) sourcesButton.requestFocus()
                else view.findViewById<View>(androidx.media3.ui.R.id.exo_play_pause)?.requestFocus()
            }
        })
        updateTitle()
        if (television) sourcesButton.requestFocus() else view.requestFocus()
    }

    private fun vodAspectMode(): Int = prefs.getInt("vod_aspect_mode", 0).coerceIn(0, 7)

    private fun vodAspectResizeMode(): Int = when (vodAspectMode()) {
        1 -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        2 -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FILL
        else -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
    }

    private fun vodAspectRatioOverride(): Float? = when (vodAspectMode()) {
        3 -> 16f / 9f
        4 -> 21f / 9f
        5 -> 16f / 10f
        6 -> 4f / 3f
        7 -> 5f / 4f
        else -> null
    }

    private fun vodAspectLabel(): String = when (vodAspectMode()) {
        1 -> "Screen: IMAX Crop"
        2 -> "Screen: Fill"
        3 -> "Screen: 16:9"
        4 -> "Screen: 21:9"
        5 -> "Screen: 16:10"
        6 -> "Screen: 4:3"
        7 -> "Screen: 5:4"
        else -> "Screen: Fit"
    }

    private fun cycleVodAspect() {
        val next = (vodAspectMode() + 1) % 8
        prefs.edit().putInt("vod_aspect_mode", next).apply()
        cropBlackBars = false
        applyAspectOrCrop()
        Toast.makeText(this, vodAspectLabel(), Toast.LENGTH_SHORT).show()
    }

    private fun applyAspectOrCrop() {
        if (!::view.isInitialized) return
        val frameLayout = view.findViewById<androidx.media3.ui.AspectRatioFrameLayout>(androidx.media3.ui.R.id.exo_content_frame)
        val fmt = player?.videoFormat
        val naturalRatio = if (fmt != null && fmt.width > 0 && fmt.height > 0) fmt.width.toFloat() / fmt.height.toFloat() else 0f
        val customRatio = vodAspectRatioOverride()
        if (frameLayout != null && customRatio != null && !cropBlackBars && !imaxMode) {
            frameLayout.setAspectRatio(customRatio)
        } else if (frameLayout != null && naturalRatio > 0f) {
            frameLayout.setAspectRatio(naturalRatio)
        }
        view.resizeMode = when {
            cropBlackBars -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            imaxMode && findImaxVideoTrack() == null -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            else -> vodAspectResizeMode()
        }
    }

    private fun findImaxVideoTrack(): Pair<androidx.media3.common.TrackGroup, Int>? {
        val owner = player ?: return null
        val groups = owner.currentTracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
        val allTracks = ArrayList<Triple<androidx.media3.common.TrackGroup, Int, androidx.media3.common.Format>>()
        for (g in groups) {
            for (i in 0 until g.length) {
                if (g.isTrackSupported(i)) allTracks += Triple(g.mediaTrackGroup, i, g.getTrackFormat(i))
            }
        }
        // Match HDPlay4u Xn IMAX rule: explicit `imax` STABLE-VARIANT-ID, OR open-matte (width/height <= 2.05) taller than scope variant.
        allTracks.firstOrNull { (_, _, f) -> f.id?.contains("imax", true) == true }?.let { return it.first to it.second }
        val tall = allTracks.filter { (_, _, f) ->
            f.width > 0 && f.height > 0 && (f.width.toFloat() / f.height.toFloat()) <= 2.05f &&
                allTracks.any { (_, _, other) -> other !== f && other.height > 0 && other.height < f.height - 48 }
        }.maxByOrNull { it.third.height }
        return tall?.let { it.first to it.second }
    }

    private fun toggleImaxMode(): String {
        imaxMode = !imaxMode
        val owner = player
        val imaxTrack = findImaxVideoTrack()
        if (owner != null && imaxTrack != null) {
            val b = owner.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_VIDEO)
            if (imaxMode) {
                b.addOverride(TrackSelectionOverride(imaxTrack.first, listOf(imaxTrack.second)))
            }
            owner.trackSelectionParameters = b.build()
        } else if (imaxMode) {
            val imaxSource = (ogCache + sources).firstOrNull {
                it.identity != currentSource?.identity &&
                    !downSourceIdentities.contains(it.identity) &&
                    (it.quality.contains("IMAX", true) || it.scraperName.contains("IMAX", true))
            }
            if (imaxSource != null) {
                desiredPlay = true
                pinnedOg = true
                begin(imaxSource.provider, imaxSource)
                return "IMAX · Loading Open Matte"
            }
        }
        applyAspectOrCrop()
        updateWatchTime()
        return when {
            imaxMode && imaxTrack != null -> "IMAX · Open Matte (${imaxTrack.first.getFormat(imaxTrack.second).height}p)"
            imaxMode -> "IMAX · 16:9 Full Frame"
            else -> "IMAX · Off"
        }
    }

    private fun actionHasFocus() = actionButtons.any { it.isFocused && it.isShown }

    private fun setOverlayVisible(visible: Boolean) {
        val keepVisible = visible || actionHasFocus()
        overlay.animate().cancel()
        if (keepVisible) {
            if (overlay.visibility != View.VISIBLE) {
                overlay.alpha = 0f; overlay.translationY = px(12).toFloat(); overlay.visibility = View.VISIBLE
            }
            overlay.animate().alpha(1f).translationY(0f).setDuration(240)
                .setInterpolator(DecelerateInterpolator(1.6f)).start()
        } else {
            overlay.animate().alpha(0f).translationY(px(10).toFloat()).setDuration(220)
                .withEndAction {
                    if (!failed && spinner.visibility != View.VISIBLE && !actionHasFocus()) {
                        overlay.visibility = View.GONE; overlay.alpha = 1f; overlay.translationY = 0f
                    }
                }.start()
        }
    }

    private fun px(value: Int) = (value * dp).toInt()
    private fun button(label: String, click: () -> Unit): TextView {
        val compact = resources.displayMetrics.heightPixels / dp < 460f
        val primary = label.startsWith("Next")
        fun styleButton(tv: TextView, focused: Boolean) {
            tv.setTextColor(if (focused) 0xFF08080C.toInt() else 0xFFF6F8FA.toInt())
            tv.background = GradientDrawable().apply {
                cornerRadius = 100f * dp
                setColor(when {
                    focused -> 0xFFF6F8FA.toInt()
                    primary -> 0x3800E5FF
                    else -> 0xD914151E.toInt()
                })
                setStroke(
                    px(1).coerceAtLeast(1),
                    when {
                        focused -> Accent.BRAND
                        primary -> 0xCC00E5FF.toInt()
                        else -> 0x3DE7EDF4
                    }
                )
            }
        }
        val action = TextView(this).apply {
            id = View.generateViewId()
            text = label; textSize = if (compact) 12f else 13f; gravity = Gravity.CENTER
            isFocusable = true; isClickable = true
            setPadding(px(if (compact) 14 else 18), px(if (compact) 7 else 9), px(if (compact) 14 else 18), px(if (compact) 7 else 9))
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginEnd = px(if (compact) 8 else 10) }
            typeface = androidx.core.content.res.ResourcesCompat.getFont(this@MoviePlayerActivity, R.font.sora_semibold)
            styleButton(this, false)
            setOnFocusChangeListener { v, focused ->
                styleButton(v as TextView, focused)
                v.animate().scaleX(if (focused) 1.06f else 1f).scaleY(if (focused) 1.06f else 1f).setDuration(120).start()
                if (focused) {
                    setOverlayVisible(true)
                    if (!failed) view.showController()
                }
            }
            setOnClickListener { click() }
        }
        actionButtons += action
        return action
    }

    private fun formatClock(ms: Long): String {
        val total = (ms.coerceAtLeast(0) / 1000)
        val h = total / 3600; val m = (total % 3600) / 60; val sec = total % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, sec) else String.format("%02d:%02d", m, sec)
    }

    private fun watchTime(positionMs: Long, durationMs: Long): String =
        "${formatClock(positionMs)}  /  ${formatClock(durationMs)}"

    private fun updateWatchTime() {
        if (!::timeLine.isInitialized) return
        val owner = player
        val duration = owner?.duration?.takeIf { it > 0 } ?: lastDuration.coerceAtLeast(0L)
        val position = owner?.currentPosition?.coerceAtLeast(0) ?: lastPosition.coerceAtLeast(0L)
        val buffered = owner?.bufferedPosition?.coerceAtLeast(0) ?: 0L
        timeLine.text = watchTime(position, duration)
        timeLine.visibility = if (failed) View.GONE else View.VISIBLE
        if (::vodScrubBar.isInitialized) {
            vodScrubBar.setDuration(duration)
            vodScrubBar.setPosition(position)
            vodScrubBar.setBufferedPosition(buffered)
            vodPosLabel.text = formatClock(position)
            vodDurLabel.text = formatClock(duration)
        }
        val imaxActive = imaxMode || currentSource?.quality?.contains("IMAX", true) == true
        if (::hud.isInitialized) hud.text = owner?.let { p ->
            val f = p.videoFormat
            val visionBadge = DolbyVisionEngine.hudBadge(this, f)
            listOfNotNull(
                f?.let { fmt -> if (fmt.width > 0 || fmt.height > 0) resolutionTier(fmt.width, fmt.height).second.uppercase(Locale.US) else null },
                if (imaxActive) "IMAX" else null,
                f?.frameRate?.takeIf { it > 0f }?.let { "${kotlin.math.round(it).toInt()} FPS" },
                NativePlaybackPolicy.videoCodecLabel(f)?.takeUnless { it == "Dolby Vision" && visionBadge != null },
                visionBadge,
                if (spatialAudio.enabled) "DOLBY ATMOS" else null,
                p.videoDecoderCounters?.droppedBufferCount?.takeIf { it > 0 }?.let { "DROP $it" }
            ).joinToString("  ·  ").ifBlank { "LINKING…" }
        } ?: listOfNotNull(
            DolbyVisionEngine.hudBadge(this, null),
            if (spatialAudio.enabled) "DOLBY ATMOS" else null,
            "LINKING…"
        ).joinToString("  ·  ")
    }

    private fun updateTitle() {
        val baseTitle = titleName.ifBlank { "TMDB ${title.id}" }
        heading.text = if (title.isSeries && !baseTitle.contains("S${title.season}", true)) {
            "$baseTitle - S${title.season}:E${title.episode}"
        } else baseTitle
        val dvAtmos = listOfNotNull(
            if (DolbyVisionEngine.isActive(this)) "DOLBY VISION" else null,
            if (spatialAudio.enabled) "DOLBY ATMOS" else null
        ).joinToString(" · ")
        episodeLine.text = if (title.isSeries) {
            listOf("SERIES", "SEASON ${title.season} · EPISODE ${title.episode}", dvAtmos).filter { it.isNotBlank() }.joinToString("  ·  ")
        } else {
            listOf("MOVIE", dvAtmos).filter { it.isNotBlank() }.joinToString("  ·  ")
        }
        episodeLine.visibility = View.VISIBLE
        val showEpisodeControls = title.isSeries && directSources.isEmpty()
        episodesButton.visibility = if (showEpisodeControls) View.VISIBLE else View.GONE
        episodesButton.isEnabled = true
        nextButton.visibility = if (showEpisodeControls) View.VISIBLE else View.GONE
        nextButton.isEnabled = VodProgress.next(title, episodes) != null
        autoNextButton.visibility = if (showEpisodeControls) View.VISIBLE else View.GONE
        autoNextButton.text = "Auto Next ${if (prefs.getBoolean("vod_auto_next", true)) "●" else "○"}"
    }

    private fun message(text: String, loading: Boolean = false) {
        status.text = text
        spinner.visibility = if (loading) View.VISIBLE else View.GONE
        setOverlayVisible(true)
        view.showController()
        if (television && loading && !actionHasFocus()) {
            sourcesButton.requestFocus()
        }
    }

    override fun onStart() {
        super.onStart()
        if (!initialized || isFinishing) return
        foreground = true
        if (directSources.isEmpty()) {
            loadMovieRuntime()
            begin(provider)
            // On 2 GB / 32-bit constrained TVs, keep 100% of RAM & sockets for active movie playback
            // (resolved badges still populate instantly from ogCache, and opening Servers probes the rest on demand).
            if (!constrainedTv && !lowMemory) {
                ui.postDelayed({
                    if (foreground && !isDestroyed && !isFinishing) precheckAllServersIfNeeded()
                }, 6_500L)
            }
            loadEpisodes()
        } else {
            begin(provider)
        }
        ui.post(tick)
    }

    private fun loadMovieRuntime() {
        if (directSources.isNotEmpty() || title.isSeries || expectedRuntimeMinutes > 0 || runtimeLookup != null) return
        val id = title.id
        runtimeLookup = io.submit {
            val mins = try {
                VodDurationGuard.parseMinutes(Movies.details("movie", id).first?.runtime)
            } catch (_: Exception) { 0 }
            ui.post {
                runtimeLookup = null
                if (!foreground || isDestroyed || title.id != id || mins <= 0) return@post
                expectedRuntimeMinutes = mins
            }
        }
    }

    /**
     * When all sources from the current provider are exhausted, adaptively fail over to the next
     * provider (VidEmbed/OG -> TG FROST -> TG OUT) so playback recovers automatically if a server is down.
     */
    private fun nextAlternativeProvider(): FrostProvider? {
        if (directSources.isNotEmpty()) return null
        return recovery.alternative()
    }

    private fun hasUntriedSources(): Boolean =
        !recovery.exhausted() && sources.any { it.identity !in startedIdentities }

    private fun begin(
        nextProvider: FrostProvider,
        selected: FrostSource? = null,
        fresh: Boolean = false,
        overrideSources: List<FrostSource>? = null
    ) {
        captureProgress()
        selectedQualityTier = null
        recovery.reset(); sourceRecovery.reset(); softwareRetried.clear(); asyncCodecRetried.clear(); probed.clear(); diagnostics = PlaybackDiagnostics()
        failed = false; lastFailure = ""; compatible = false; forceAsyncCodec = false; triedExtraFourKHub = false; startupAt = SystemClock.elapsedRealtime()
        containerRetried.clear(); subtitleRetried.clear(); bogusClipSkipped.clear(); confirmedShortClips.clear()
        shortClipConfirmation.disarm(); startedIdentities.clear()
        if (directSources.isNotEmpty()) {
            generation++; lookup?.cancel(true); resolver.cancel()
            provider = FrostProvider.OG; recovery.visit(provider)
            sources = if (selected != null) listOf(selected) + directSources.filter { it.identity != selected.identity } else directSources
            nextSource()
            return
        }
        if (selected == null) resolve(nextProvider, fresh = fresh)
        else {
            generation++; lookup?.cancel(true); resolver.cancel()
            provider = nextProvider; recovery.visit(provider)
            val baseList = overrideSources ?: sources
            sources = (listOf(selected) + baseList.filter { it.identity != selected.identity }) +
                ogCache.filter { c -> c.identity != selected.identity && baseList.none { it.identity == c.identity } }
            nextSource()
        }
    }

    private fun resolve(
        nextProvider: FrostProvider,
        preferred: String? = null,
        avoidIdentity: String? = null,
        fresh: Boolean = false
    ) {
        captureProgress(); releasePlayer(); runCatching { dialog?.dismiss() }
        provider = nextProvider; recovery.visit(provider); currentSource = null
        val request = title
        val token = ++generation
        lookup?.cancel(true); resolver.cancel()
        diagnostics.resolving(if (provider == FrostProvider.FROST) PlaybackDiagnostics.Provider.FROST else PlaybackDiagnostics.Provider.OUT)
        message("Resolving ${provider.label} · native movie sources…", true)
        lookup = io.submit {
            val result = try { Result.success(resolver.resolve(request, nextProvider, fresh)) } catch (error: Exception) { Result.failure(error) }
            ui.post {
                if (!foreground || token != generation || request != title) return@post
                result.fold(onSuccess = { list ->
                    val preferHi = prefs.getString("preferred_audio_lang", "hi").orEmpty().let { it.isBlank() || it.equals("hi", true) || it.equals("hin", true) }
                    val mergedList = if (nextProvider == FrostProvider.OG) {
                        val warmed = AutoEmbedClient.cachedNxshaSources(request, preferHi)
                        (list + warmed).distinctBy { "${it.url}|${it.headers["referer"].orEmpty()}" }
                    } else list
                    if (nextProvider == FrostProvider.OG) {
                        if (mergedList.isNotEmpty()) {
                            ogCache = mergedList
                            seedServerCheckFromCache(mergedList)
                        }
                        if (mergedList.none { it.scraperName.contains("Mahalala", true) }) {
                            AutoEmbedClient.warmMahalalaInBackground(request, preferHi)
                        }
                    }
                    val remembered = prefs.getString("vod_source_${request.progressKey}", null)
                    val rememberedScraper = prefs.getString("vod_scraper_${request.progressKey}", null)
                        ?: if (request.isSeries) prefs.getString("vod_series_scraper_${request.type}_${request.id}", null) else null
                    val favored = preferred ?: remembered?.takeUnless { it == avoidIdentity }
                    val ordered = VodSourceOrder.prioritize(mergedList, favored, avoidIdentity, rememberedScraper)
                    val first = ordered.firstOrNull()
                    val rememberedFirst = preferred == null && first != null && first.identity == favored
                    val isDirectOg = first != null && nextProvider == FrostProvider.OG && (
                        first.credentialOrigin == AutoEmbedClient.PLAYER_SITE ||
                        first.scraperName.startsWith("VidEmbed", true) ||
                        first.scraperName.startsWith("VidRift", true) ||
                        first.scraperName.startsWith("VidLink", true) ||
                        list.size > 1
                    )
                    if (rememberedFirst || isDirectOg || !probed.add(nextProvider)) {
                        sources = ordered
                        startupAt = SystemClock.elapsedRealtime()
                        message("Starting ${first?.label.orEmpty()}…", true)
                        nextSource()
                        return@fold
                    }
                    // Verify TG / OG candidates so dead or decoy streams are skipped before playback starts.
                    message("Checking native sources · ${minOf(ordered.size, VodPreflight.MAX_CANDIDATES)} of ${ordered.size}…", true)
                    val minProbeSec = VodDurationGuard.minProbeSeconds(request.isSeries, expectedRuntimeMinutes)
                    io.submit {
                        val reachable = try { VodPreflight.verify(ordered, minDurationSeconds = minProbeSec) } catch (_: Exception) { emptySet() }
                        ui.post {
                            if (!foreground || token != generation || request != title) return@post
                            sources = VodPreflight.rank(ordered, reachable)
                            startupAt = SystemClock.elapsedRealtime()
                            nextSource()
                        }
                    }
                }, onFailure = { error ->
                    diagnostics.metadataFailed(PlaybackProblems.from(error))
                    val problem = error as? FrostResolveException
                    lastFailure = (problem?.message ?: "Movie source lookup failed.") +
                        if (nextProvider == FrostProvider.OG) "\nOG servers: ${OgNative.lastOutcome()}" else ""
                    when {
                        problem?.status == 429 -> fail(lastFailure)
                        sourceRecovery.retryMetadata(nextProvider, problem?.status, problem?.kind) -> resolve(nextProvider, fresh = true)
                        else -> nextAlternativeProvider()?.let { resolve(it) } ?: fail(lastFailure)
                    }
                })
            }
        }
    }

    private fun forgetFailedSource(source: FrostSource) {
        downSourceIdentities += source.identity
        val key = "vod_source_${title.progressKey}"
        if (prefs.getString(key, null) == source.identity) {
            prefs.edit().remove(key).remove("vod_provider_${title.progressKey}").apply()
        }
    }

    private fun isTrue4kSource(source: FrostSource?): Boolean {
        val q = source?.quality ?: return false
        return q.contains("2160") || Regex("""\b4k\b|\buhd\b""", RegexOption.IGNORE_CASE).containsMatchIn(q)
    }

    private fun isUltraHdSource(source: FrostSource?): Boolean {
        val q = source?.quality ?: return false
        return isTrue4kSource(source) ||
            q.contains("vision", true) ||
            q.contains("hdr", true) || Regex("""\bDV\b""").containsMatchIn(q)
    }

    private fun nextSource() {
        if (!foreground || failed) return
        val prevSource = currentSource
        currentSource?.let(::forgetFailedSource)
        captureProgress(); releasePlayer(); runCatching { dialog?.dismiss() }
        if (startupAt == 0L) startupAt = SystemClock.elapsedRealtime()
        val budgetMs = if (pinnedOg || isTrue4kSource(prevSource)) 120_000L else 60_000L
        if (SystemClock.elapsedRealtime() - startupAt > budgetMs) { fail("No picture within ${budgetMs / 1000} seconds. Try another source or retry."); return }
        val next = sources.firstOrNull { recovery.take(it) }
        val stayingIn4kHub = prevSource?.scraperName?.contains("4k-Hub", true) == true
        if (stayingIn4kHub && (next == null || !next.scraperName.contains("4k-Hub", true)) && !triedExtraFourKHub) {
            val catalog = FourKHubClient.cachedCatalog(title)
            val remaining = catalog.filter { item ->
                startedIdentities.none { it.startsWith("${item.id}_") } &&
                    downSourceIdentities.none { it.startsWith("${item.id}_") }
            }
            if (remaining.isNotEmpty()) {
                triedExtraFourKHub = true
                val reqTitle = title
                message("4k-Hub · Trying next 4k-Hub stream (${remaining.first().sizeLabel.ifBlank { remaining.first().qualityLabel }})…", true)
                io.submit {
                    val fetched = remaining.take(2).flatMap { runCatching { FourKHubClient.resolveItem(it) }.getOrDefault(emptyList()) }
                    ui.post {
                        if (!foreground || isDestroyed || title != reqTitle) return@post
                        if (fetched.isNotEmpty()) {
                            ogCache = (fetched + ogCache).distinctBy { "${it.url}|${it.headers["referer"].orEmpty()}" }
                            sources = fetched + sources.filter { s -> fetched.none { it.identity == s.identity } }
                            val pick = sources.firstOrNull { recovery.take(it) }
                            if (pick != null) {
                                startSource(pick, softwareRetried.contains(pick.provider), forceAsync = asyncCodecRetried.contains(pick.identity))
                                return@post
                            }
                        }
                        val fallback = sources.firstOrNull { recovery.take(it) }
                        if (fallback != null) startSource(fallback, softwareRetried.contains(fallback.provider), forceAsync = asyncCodecRetried.contains(fallback.identity))
                        else nextAlternativeProvider()?.let { resolve(it) } ?: fail(lastFailure.ifBlank { "No playable 4k-Hub stream available." })
                    }
                }
                return
            }
        }
        if (next != null) startSource(next, softwareRetried.contains(next.provider), forceAsync = asyncCodecRetried.contains(next.identity))
        else nextAlternativeProvider()?.let { resolve(it) } ?: fail(lastFailure.ifBlank { "No playable native movie source. Try again later or select another provider." })
    }

    private fun startSource(source: FrostSource, software: Boolean, forceAsync: Boolean = false) {
        if (!foreground) return
        captureProgress(); releasePlayer(); runCatching { dialog?.dismiss() }
        startedIdentities.add(source.identity)
        currentSource = source; compatible = software; forceAsyncCodec = forceAsync; frame = false; frameAt = 0L; framePosition = 0L; sourceConfirmed = false; failed = false
        shortClipConfirmation.disarm()
        val attempt = diagnostics.begin(if (source.provider == FrostProvider.FROST) PlaybackDiagnostics.Provider.FROST else PlaybackDiagnostics.Provider.OUT,
            when (source.format) { VodFormat.DASH -> PlaybackDiagnostics.Media.DASH; VodFormat.HLS -> PlaybackDiagnostics.Media.HLS; VodFormat.MP4 -> PlaybackDiagnostics.Media.FILE },
            PlaybackDiagnostics.Drm.NONE, false, software)
        trace = attempt
        val isUltraHd = isUltraHdSource(source)
        message("${source.label}\n${if (isUltraHd) "Loading 4K stream…" else "Starting native playback${if (software) " · compatible decoder" else ""}…"}", true)
        attemptAt = SystemClock.elapsedRealtime(); bufferingAt = 0
        try {
            val dvOn = NativePlaybackPolicy.isDolbyVisionEnabled(this)
            // Enforce Dolby Atmos Spatial DSP default for every Movie & Series playback.
            if (!getSharedPreferences("aktv", MODE_PRIVATE).contains("spatial_atmos_enabled")) {
                spatialAudio.enabled = true
            }
            val capH = if (isUltraHd) 2160 else 1080
            val baseProfile = NativePlaybackPolicy.profile(television, lowMemory, software, capH)
            val profile = when {
                isUltraHd -> baseProfile.copy(
                    // Try sync MediaCodec first on TV (v5.4.82 fix); switch to async MediaCodec on retry if HEVC 4K stalls.
                    synchronous = if (forceAsync) false else baseProfile.synchronous,
                    softwareFirst = software,
                    preferAvc = false,
                    maxBitrate = Int.MAX_VALUE,
                    maxFrameRate = Int.MAX_VALUE,
                    bufferBytes = if (constrainedTv) 14 * 1024 * 1024 else if (television) 24 * 1024 * 1024 else maxOf(baseProfile.bufferBytes, 64 * 1024 * 1024)
                )
                source.hevc == true || forceAsync -> baseProfile.copy(
                    synchronous = if (forceAsync) false else baseProfile.synchronous,
                    preferAvc = false,
                    maxBitrate = maxOf(baseProfile.maxBitrate, 12_000_000)
                )
                else -> baseProfile
            }
            val preferHindi = getSharedPreferences("aktv", MODE_PRIVATE).getString("preferred_audio_lang", "hi") != "en" ||
                source.language.contains("Hindi", true)
            val selector = FrostMedia.tracks(this, profile, preferHindi, constrainedTv = constrainedTv).apply {
                val b = buildUponParameters()
                if (dvOn) {
                    // Non-DV TVs safely decode DV streams via NativePlaybackPolicy.dolbyVisionFallbackSelector (HEVC/AVC base layer)
                    // while DolbyVisionEngine performs real-time Cinema Dolby Vision HDR mastering on-screen.
                    b.setPreferredVideoMimeTypes(
                        androidx.media3.common.MimeTypes.VIDEO_DOLBY_VISION,
                        androidx.media3.common.MimeTypes.VIDEO_H265,
                        androidx.media3.common.MimeTypes.VIDEO_H264
                    )
                }
                if (isUltraHd) {
                    b.clearVideoSizeConstraints()
                        .setMaxVideoBitrate(Int.MAX_VALUE)
                        .setMaxVideoFrameRate(Int.MAX_VALUE)
                        .setExceedVideoConstraintsIfNecessary(true)
                        .setExceedRendererCapabilitiesIfNecessary(true)
                }
                setParameters(b)
            }
            val loadControl = if (isUltraHd) {
                FrostMedia.ultraHdBuffers(profile, constrainedTv = constrainedTv)
            } else {
                FrostMedia.buffers(profile, fastFirstFrame = source.format == VodFormat.MP4, constrainedTv = constrainedTv)
            }
            // Apply persisted per-(title, server, language) lip-sync offset before creating ExoPlayer.
            val initialSyncKey = currentSyncKey(source)
            lastResolvedSyncKey = initialSyncKey
            syncManuallyAdjustedKey = null
            val savedSyncMs = AudioSyncStore.resolveOffsetMs(this, initialSyncKey)
            audioSyncProcessor.setOffsetMs(savedSyncMs)
            driftHint.reset()
            updateSyncPillLabel()
            val owner = ExoPlayer.Builder(this, NativePlaybackPolicy.renderers(this, profile, audioSyncProcessor))
                .setTrackSelector(selector).setLoadControl(loadControl)
                .setSeekBackIncrementMs(10_000).setSeekForwardIncrementMs(10_000).build()
            player = owner; view.player = owner
            DolbyVisionEngine.applyToPlayerView(this, view)
            runCatching { spatialAudio.attach(owner) }
            owner.setHandleAudioBecomingNoisy(true)
            if (playbackSpeed != 1.0f) owner.setPlaybackSpeed(playbackSpeed)
            owner.repeatMode = if (loopPlayback) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
            owner.addAnalyticsListener(NativePlaybackDiagnostics(attempt))
            owner.addListener(listener(owner, attempt))
            val mediaSource = if (source.credentialOrigin == XtreamClient.XTREAM_ORIGIN_TAG) {
                XtreamClient.vodMediaSource(source.url, source.identity)
            } else {
                FrostMedia.create(source)
            }
            owner.setMediaSource(mediaSource, lastPosition)
            owner.playWhenReady = desiredPlay
            if (!desiredPlay) { attemptAt = 0; startupAt = 0; bufferingAt = 0 }
            prepareOnSurface(owner, attempt)
        } catch (error: Throwable) {
            if (error is OutOfMemoryError) {
                runCatching { coil.Coil.imageLoader(this).memoryCache?.clear() }
                System.gc()
                compatible = true
            }
            attempt.failed(PlaybackProblems.from(error as? Exception ?: RuntimeException(error.javaClass.simpleName)))
            lastFailure = "This movie source could not be opened by the native player."
            ui.post { if (foreground && currentSource === source && !failed) nextSource() }
        }
    }

    private fun prepareOnSurface(owner: ExoPlayer, attempt: PlaybackDiagnostics.Attempt) {
        val surface = view.videoSurfaceView as? SurfaceView
        if (surface == null || surface.holder.surface.isValid) { attempt.surfaceReady(); owner.prepare(); return }
        val holder = surface.holder
        val callback = object : SurfaceHolder.Callback {
            private val gate = SurfaceStartGate(
                active = { foreground && player === owner }, ready = { holder.surface.isValid },
                prepare = {
                    holder.removeCallback(this); surfaceWait = null; attempt.surfaceReady()
                    try { owner.prepare() } catch (error: Exception) {
                        attempt.failed(PlaybackProblems.from(error)); lastFailure = "The video surface or decoder could not start."
                        ui.post { if (player === owner && foreground) nextSource() }
                    }
                })
            override fun surfaceCreated(holder: SurfaceHolder) = gate.signal()
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = gate.signal()
            override fun surfaceDestroyed(holder: SurfaceHolder) = Unit
        }
        surfaceWait = holder to callback
        holder.addCallback(callback)
        if (holder.surface.isValid) callback.surfaceCreated(holder)
    }

    private fun skipIfBogusShortClip(owner: ExoPlayer): Boolean {
        val source = currentSource ?: return false
        val durationMs = owner.duration
        if (source.identity in confirmedShortClips) return false
        if (!VodDurationGuard.isBogusShortClip(title.isSeries, expectedRuntimeMinutes, durationMs, hasUntriedSources())) {
            return false
        }
        if (title.isSeries || expectedRuntimeMinutes >= 25) {
            // Known shape, wrong clip: a series bumper or a minutes-long decoy for a feature.
            if (!bogusClipSkipped.add(source.identity)) return false
            skipShortClipNow(owner, source, durationMs, looped = false)
            return true
        }
        // Unknown-length title: the short clip may be the whole title (music videos), so it gets a
        // confirmation window instead of an instant skip. A clip that loops back on itself is a
        // decoy and skips at once; one that ends first is moved past by the ENDED handler.
        val confirmation = shortClipConfirmation
        if (!confirmation.armed) {
            confirmation.arm(SystemClock.elapsedRealtime(), owner.currentPosition)
            status.text = "Short clip · confirming it's the full title…"
            return false
        }
        return when (confirmation.tick(SystemClock.elapsedRealtime(), owner.currentPosition, frame)) {
            ShortClipConfirmation.Result.CONFIRMED -> {
                confirmation.disarm()
                confirmedShortClips.add(source.identity)
                status.text = "Playing · ${source.label}"
                false
            }
            ShortClipConfirmation.Result.LOOPED -> {
                confirmation.disarm()
                if (!bogusClipSkipped.add(source.identity)) false
                else { skipShortClipNow(owner, source, durationMs, looped = true); true }
            }
            ShortClipConfirmation.Result.WAITING -> false
        }
    }

    private fun skipShortClipNow(owner: ExoPlayer, source: FrostSource, durationMs: Long, looped: Boolean) {
        forgetFailedSource(source)
        lastPosition = 0L
        lastFailure = if (looped) "Skipped looping preview clip · loading full stream…"
            else "Skipped mismatched short clip (${durationMs / 1000}s) · loading full stream…"
        ui.post { if (player === owner && foreground && !failed) nextSource() }
    }

    private fun listener(owner: ExoPlayer, attempt: PlaybackDiagnostics.Attempt) = object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            if (player !== owner) return
            attempt.state(when (state) { Player.STATE_BUFFERING -> "BUFFERING"; Player.STATE_READY -> "READY"; Player.STATE_ENDED -> "ENDED"; else -> "IDLE" })
            if (state == Player.STATE_BUFFERING) { if (bufferingAt == 0L) bufferingAt = SystemClock.elapsedRealtime() } else bufferingAt = 0
            if (state == Player.STATE_READY) {
                if (skipIfBogusShortClip(owner)) return
                if (owner.duration > 0) lastDuration = owner.duration
                if (frame) {
                    spinner.visibility = View.GONE
                    if (!failed && !view.isControllerFullyVisible) {
                        if (actionHasFocus()) view.requestFocus()
                        setOverlayVisible(false)
                    }
                }
                if (desiredPlay && owner.playWhenReady && !owner.isPlaying) owner.play()
            }
            if (state == Player.STATE_ENDED) {
                val endedSource = currentSource
                // A short clip that ends before its confirmation window closes is a decoy, not the
                // title: move on while untried sources remain instead of declaring it finished.
                if (endedSource != null && shortClipConfirmation.armed &&
                    endedSource.identity !in confirmedShortClips && hasUntriedSources()) {
                    shortClipConfirmation.disarm()
                    bogusClipSkipped.add(endedSource.identity)
                    skipShortClipNow(owner, endedSource, owner.duration, looped = false)
                    return
                }
                prefs.edit().putLong(title.progressKey, 0).putLong(title.progressKey + "_duration", lastDuration).apply()
                lastPosition = 0; frame = false; startupAt = 0; attemptAt = 0
                val next = VodProgress.next(title, episodes)
                if (title.isSeries && prefs.getBoolean("vod_auto_next", true) && next != null) changeEpisode(next)
                else { desiredPlay = false; message("Finished · Retry to replay, or choose another episode.") }
            }
        }
        override fun onRenderedFirstFrame() {
            if (player !== owner) return
            if (skipIfBogusShortClip(owner)) return
            frame = true; frameAt = SystemClock.elapsedRealtime(); framePosition = owner.currentPosition; sourceConfirmed = false
            failed = false; startupAt = 0; attemptAt = 0
            bufferingAt = if (owner.playbackState == Player.STATE_BUFFERING) SystemClock.elapsedRealtime() else 0L
            attempt.frameRendered()
            if (owner.playbackState == Player.STATE_READY) spinner.visibility = View.GONE
            if (desiredPlay && !owner.playWhenReady) owner.playWhenReady = true
            status.text = "Picture received · confirming stream stability · ${currentSource?.label.orEmpty()}"
            if (actionHasFocus()) view.requestFocus()
            view.hideController()
            if (!failed && spinner.visibility != View.VISIBLE) setOverlayVisible(false)
        }
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (player !== owner) return
            val userRequest = reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST
            if (userRequest) desiredPlay = playWhenReady
            if (playWhenReady && owner.playbackState == Player.STATE_BUFFERING) bufferingAt = SystemClock.elapsedRealtime()
            if (!frame && playWhenReady) {
                if (attemptAt == 0L) attemptAt = SystemClock.elapsedRealtime()
                if (startupAt == 0L) startupAt = attemptAt
            } else if (!playWhenReady && userRequest) {
                attemptAt = 0; bufferingAt = 0; if (!frame) startupAt = 0
            }
        }
        override fun onTracksChanged(tracks: Tracks) {
            if (player !== owner) return
            val prefLang = prefs.getString("preferred_audio_lang", "hi").orEmpty().ifBlank { "hi" }
            val preferHindi = prefLang.equals("hi", true) || prefLang.equals("hin", true)
            var switchedToHindi = false
            if (preferHindi) {
                val audioGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
                val alreadyHindi = audioGroups.any { g ->
                    (0 until g.length).any { idx ->
                        if (!g.isTrackSelected(idx)) false else {
                            val f = g.getTrackFormat(idx)
                            val lang = f.language.orEmpty()
                            val lbl = f.label.orEmpty()
                            lang.equals("hi", true) || lang.equals("hin", true) || lang.startsWith("hi-", true) ||
                                lbl.contains("hindi", true)
                        }
                    }
                }
                if (!alreadyHindi) {
                    outer@ for (g in audioGroups) {
                        for (idx in 0 until g.length) {
                            if (!g.isTrackSupported(idx)) continue
                            val f = g.getTrackFormat(idx)
                            val lang = f.language.orEmpty()
                            val lbl = f.label.orEmpty()
                            if (lang.equals("hi", true) || lang.equals("hin", true) || lang.startsWith("hi-", true) ||
                                lbl.contains("hindi", true)
                            ) {
                                owner.trackSelectionParameters = owner.trackSelectionParameters.buildUpon()
                                    .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                                    .setPreferredAudioLanguages("hi", "hin", "hi-IN")
                                    .addOverride(TrackSelectionOverride(g.mediaTrackGroup, listOf(idx)))
                                    .build()
                                switchedToHindi = true
                                break@outer
                            }
                        }
                    }
                }
            }
            val selectedLangOverride = if (switchedToHindi) "hi" else selectedAudioLangCode(tracks)
            if (selectedLangOverride != null) {
                val resolvedKey = currentSyncKey(currentSource, selectedLangOverride)
                if (resolvedKey != lastResolvedSyncKey && resolvedKey != syncManuallyAdjustedKey) {
                    applyPersistedSyncOffset(selectedLangOverride)
                }
            }
            val minimum = if (television || isUltraHdSource(currentSource)) C.FORMAT_EXCEEDS_CAPABILITIES else C.FORMAT_HANDLED
            for (type in listOf(C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_AUDIO)) {
                val groups = tracks.groups.filter { it.type == type }
                if (groups.isNotEmpty() && groups.none { it.isSelected } && groups.all { group ->
                        (0 until group.length).all { group.getTrackSupport(it) < minimum }
                    }) {
                    val kind = if (type == C.TRACK_TYPE_VIDEO) "video" else "audio"
                    lastFailure = "This device cannot select this source's $kind codec or DRM. Trying another native source."
                    ui.post { if (player === owner && foreground) nextSource() }
                    break
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            if (player !== owner) return
            val problem = PlaybackProblems.from(error, error.errorCode)
            attempt.failed(problem)
            captureProgress()
            lastFailure = "Native playback failed: ${problem.describe()}"
            val source = currentSource ?: return
            forgetFailedSource(source)
            ui.post {
                if (player !== owner || !foreground) return@post
                if (startupAt == 0L) startupAt = SystemClock.elapsedRealtime()
                // Media3 MergingMediaSource tears down the whole video if any side-loaded SRT/VTT
                // returns 403/404/429 or malformed text — retry the working video stream once without
                // external subtitles before abandoning it.
                if (retryWithoutSubtitles(source)) return@post
                if (problem.http == 429) {
                    // Per-CDN 429 on one mirror must try remaining mirrors/lanes in `sources` first
                    // rather than immediately dumping OG for another provider.
                    nextSource()
                    return@post
                }
                // A source that dies on its first bytes was labelled wrong, not dead: ask for the same
                // address as the other container before spending the viewer's next provider on it.
                if (problem.http == null && retryOtherContainer(source, problem)) return@post
                when {
                    problem.family == PlaybackDiagnostics.Family.DECODER && retryHardwareAsync(source) -> Unit
                    problem.family == PlaybackDiagnostics.Family.DECODER && retrySoftware(source) -> Unit
                    sourceRecovery.refreshNotFound(source.provider, problem.http) ->
                        resolve(source.provider, avoidIdentity = source.identity, fresh = true)
                    recovery.refresh(source.provider, problem.http) -> resolve(source.provider, preferred = source.identity, fresh = true)
                    else -> nextSource()
                }
            }
        }
    }

    private fun retryWithoutSubtitles(source: FrostSource): Boolean {
        if (!foreground || failed || source.subtitles.isEmpty()) return false
        if (!subtitleRetried.add(source.identity)) return false
        lastFailure = "Retrying stream without external subtitles · ${source.label}"
        val cleanSource = FrostSource(
            provider = source.provider,
            identity = source.identity,
            url = source.url,
            format = source.format,
            quality = source.quality,
            language = source.language,
            hevc = source.hevc,
            headers = source.headers,
            subtitles = emptyList(),
            credentialOrigin = source.credentialOrigin,
            scraperName = source.scraperName
        )
        startSource(cleanSource, compatible)
        return true
    }

    /**
     * The same address, opened as the other container, once.
     *
     * TG OUT has served an HLS master labelled `type: "mp4"`; Media3 then feeds a playlist to the MP4
     * extractor, which rejects it on the first bytes. Without this the app burned the source in under a
     * second and moved on - the viewer saw a stream found and instantly skipped.
     */
    private fun retryOtherContainer(source: FrostSource, problem: PlaybackDiagnostics.Problem): Boolean {
        if (!foreground || failed) return false
        val fast = attemptAt > 0 && SystemClock.elapsedRealtime() - attemptAt <= 4_000
        val parseFailure = (problem.code ?: 0) in 3_001..3_999 ||
            problem.detail.contains("ParserException", true) ||
            problem.detail.contains("UnrecognizedInputFormat", true) ||
            problem.detail.contains("ContainerUnsupported", true)
        if (!fast || !parseFailure) return false
        val other = when (source.format) {
            VodFormat.HLS -> VodFormat.MP4
            VodFormat.MP4 -> VodFormat.HLS
            VodFormat.DASH -> return false
        }
        if (!containerRetried.add("${source.identity}|${source.format.name}")) return false
        lastFailure = "Retrying this source as ${other.name} · the stream was labelled ${source.format.name}."
        ui.post { if (foreground && !failed) startSource(source.withFormat(other), compatible) }
        return true
    }

    private fun retryHardwareAsync(source: FrostSource): Boolean {
        if (forceAsyncCodec || compatible) return false
        if (!(television && (isUltraHdSource(source) || source.hevc == true))) return false
        if (!asyncCodecRetried.add(source.identity)) return false
        lastFailure = "Retrying 4K/HEVC hardware async decoder · ${source.label}"
        startSource(source, software = false, forceAsync = true)
        return true
    }

    private fun retrySoftware(source: FrostSource): Boolean {
        if (compatible || !softwareRetried.add(source.provider)) return false
        startSource(source, software = true, forceAsync = false)
        return true
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!foreground) return
            val now = SystemClock.elapsedRealtime()
            val owner = player
            if (!failed && (owner == null || owner.playWhenReady)) {
                val activeSource = currentSource
                if (owner != null && !sourceConfirmed && owner.duration > 0) {
                    if (skipIfBogusShortClip(owner)) {
                        ui.postDelayed(this, 1000)
                        return
                    }
                }
                if (owner != null && frame && desiredPlay && owner.playWhenReady &&
                    owner.playbackState == Player.STATE_READY && !owner.isPlaying) {
                    owner.play()
                }
                if (!sourceConfirmed && frameAt > 0L && activeSource != null && VodSourceConfirmation.shouldRemember(
                        frameRendered = frame,
                        ready = owner?.playbackState == Player.STATE_READY,
                        playing = owner?.isPlaying == true,
                        elapsedSinceFrameMs = now - frameAt,
                        playbackAdvancedMs = (owner?.currentPosition ?: framePosition) - framePosition
                    )) {
                    val edit = prefs.edit()
                        .putString("vod_source_${title.progressKey}", activeSource.identity)
                        .putString("vod_provider_${title.progressKey}", activeSource.provider.id)
                    if (activeSource.scraperName.isNotBlank()) {
                        edit.putString("vod_scraper_${title.progressKey}", activeSource.scraperName)
                        if (title.isSeries) {
                            edit.putString("vod_series_scraper_${title.type}_${title.id}", activeSource.scraperName)
                        }
                    }
                    edit.apply()
                    sourceConfirmed = true
                    status.text = "Playing · ${activeSource.label}"
                }
                val isUhd = isUltraHdSource(activeSource)
                val startupBudgetMs = if (pinnedOg || isUhd) 120_000L else 60_000L
                val firstFrameBudgetMs = when {
                    isUhd -> 45_000L
                    activeSource?.format == VodFormat.MP4 -> 22_000L
                    else -> 16_000L
                }
                val rebufferBudgetMs = if (sourceConfirmed) 45_000L else if (isUhd) 38_000L else 18_000L
                when {
                    startupAt > 0 && now - startupAt >= startupBudgetMs -> fail("No picture within ${startupBudgetMs / 1000} seconds. Retry or choose another provider.")
                    !frame && attemptAt > 0 && now - attemptAt >= firstFrameBudgetMs -> {
                        trace?.timeout()
                        lastFailure = if (isUhd) "4K decoder did not render in ${firstFrameBudgetMs / 1000}s · switching to next available quality."
                            else "No picture from this movie source within ${firstFrameBudgetMs / 1000} seconds."
                        val source = currentSource
                        val allowSoftFallback = source != null && (trace?.canRetryDecoder() == true || (isUhd && trace?.lastLoadStageName() == null))
                        if (source == null || (!retryWithoutSubtitles(source) && !retryHardwareAsync(source) && (!allowSoftFallback || !retrySoftware(source)))) {
                            nextSource()
                        }
                    }
                    frame && bufferingAt > 0 && now - bufferingAt >= rebufferBudgetMs -> {
                        val source = currentSource
                        if (source != null && retryWithoutSubtitles(source)) {
                            // Retried same stream without slow/broken sidecar subtitles.
                        } else {
                            lastFailure = "The movie stream stopped responding."
                            nextSource()
                        }
                    }
                }
            }
            updateWatchTime()
            if (now - savedAt >= 5000) { captureProgress(); savedAt = now }
            ui.postDelayed(this, 1000)
        }
    }

    private fun restoreProgress() {
        lastDuration = prefs.getLong(title.progressKey + "_duration", 0).coerceAtLeast(0)
        lastPosition = VodProgress.resume(prefs.getLong(title.progressKey, 0), lastDuration)
    }
    private fun captureProgress() {
        if (!initialized) return
        val owner = player
        if (owner != null && frame && owner.playbackState != Player.STATE_ENDED) {
            lastPosition = owner.currentPosition.coerceAtLeast(0)
            if (owner.duration > 0) lastDuration = owner.duration
        }
        prefs.edit().putLong(title.progressKey, lastPosition).putLong(title.progressKey + "_duration", lastDuration).apply()
    }

    private fun loadEpisodes() {
        if (!title.isSeries || episodes.isNotEmpty() || episodesLoading) return
        val id = title.id
        episodesLoading = true
        episodeLookup = io.submit {
            val tmdbEps = try { Movies.details("series", id).second.map { it.season to it.episode } } catch (_: Exception) { emptyList() }
            val list = tmdbEps.ifEmpty {
                try { ElfuraClient.episodes(id).map { it.season to it.episode } } catch (_: Exception) { emptyList() }
            }
            ui.post {
                episodesLoading = false
                if (!foreground || isDestroyed || title.id != id) return@post
                episodes = list.distinct().sortedWith(compareBy({ it.first }, { it.second })).take(2000)
                updateTitle()
            }
        }
    }

    private fun nextEpisode() {
        val next = VodProgress.next(title, episodes)
        if (next != null) changeEpisode(next)
        else { loadEpisodes(); Toast.makeText(this, "No following episode in the loaded episode list.", Toast.LENGTH_SHORT).show() }
    }
    private fun changeEpisode(next: FrostTitle) {
        captureProgress(); generation++; lookup?.cancel(true); resolver.cancel(); releasePlayer()
        title = next; currentSource = null; sources = emptyList(); frame = false; desiredPlay = true
        prefs.edit().putInt("last_season_${title.catalogKey}", title.season).putInt("last_ep_${title.catalogKey}", title.episode).apply()
        restoreProgress(); updateTitle(); begin(provider)
    }

    private fun showEpisodes() {
        if (episodes.isEmpty()) { loadEpisodes(); Toast.makeText(this, "Loading the episode list…", Toast.LENGTH_SHORT).show(); return }
        val choices = episodes.map { "Season ${it.first} · Episode ${it.second}" }.toTypedArray()
        val current = episodes.indexOf(title.season to title.episode)
        showDialog(AlertDialog.Builder(this).setTitle("Episodes").setSingleChoiceItems(choices, current) { d, index ->
            d.dismiss(); val episode = episodes[index]; changeEpisode(title.copy(season = episode.first, episode = episode.second))
        }.setNegativeButton("Close", null).create())
    }
    private fun currentServerDisplay(): String {
        val s = currentSource ?: return provider.label
        val name = s.scraperName.removePrefix("VidEmbed · ").trim()
        return name.ifBlank { provider.label }
    }

    private fun currentQualityDisplay(): String {
        val f = player?.videoFormat
        return when {
            f != null && f.height > 0 -> "Auto (${f.height}p)"
            currentSource?.quality?.isNotBlank() == true -> currentSource!!.quality
            else -> "Auto"
        }
    }

    private fun currentAudioDisplay(): String {
        val owner = player
        if (owner != null) {
            val groups = owner.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
            var idx = 0
            for (g in groups) {
                for (i in 0 until g.length) {
                    if (g.isTrackSelected(i)) return formatVodAudioLabel(g.getTrackFormat(i), idx).substringBefore("  ·  ")
                    idx++
                }
            }
        }
        return currentSource?.language?.takeIf { it.isNotBlank() } ?: "Auto"
    }

    private fun currentSubtitleDisplay(): String {
        val owner = player ?: return "Off"
        val groups = owner.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
        for (g in groups) {
            for (i in 0 until g.length) {
                if (g.isTrackSelected(i)) {
                    val fmt = g.getTrackFormat(i)
                    return fmt.label?.takeIf { it.isNotBlank() } ?: fmt.language ?: "On"
                }
            }
        }
        return "Off"
    }

    private fun settingsPanelCard(strokeColor: Int = 0x33E7EDF4.toInt(), fillColor: Int = 0xF50B0C11.toInt(), radiusDp: Float = 20f) =
        GradientDrawable().apply {
            setColor(fillColor)
            cornerRadius = radiusDp * dp
            setStroke((1 * dp).toInt().coerceAtLeast(1), strokeColor)
        }

    private fun makeFocusableScroll(content: View): ScrollView = ScrollView(this).apply {
        isFocusable = false
        isFocusableInTouchMode = false
        descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        isSmoothScrollingEnabled = true
        addView(content)
    }

    private fun wireDialogRowFocus(
        row: View,
        active: Boolean,
        baseStroke: Int,
        baseFill: Int,
        radiusDp: Float = 12f,
        focusFill: Int = 0xFF1E293B.toInt(),
        focusStroke: Int = 0xFFFFFFFF.toInt()
    ) {
        row.isFocusable = true
        row.isFocusableInTouchMode = false
        row.isClickable = true
        fun applyState(focused: Boolean) {
            row.background = settingsPanelCard(
                strokeColor = if (focused) focusStroke else baseStroke,
                fillColor = if (focused) focusFill else baseFill,
                radiusDp = radiusDp
            ).apply {
                if (focused) setStroke(px(2).coerceAtLeast(3), focusStroke)
            }
            row.scaleX = if (focused) 1.015f else 1f
            row.scaleY = if (focused) 1.015f else 1f
        }
        applyState(row.isFocused)
        row.setOnFocusChangeListener { _, focused -> applyState(focused) }
    }

    private fun wireHorizontalStrip(views: List<View>, upTargetId: Int = View.NO_ID) {
        views.forEach { v -> if (v.id == View.NO_ID) v.id = View.generateViewId() }
        views.forEachIndexed { i, v ->
            v.nextFocusLeftId = views[(i - 1 + views.size) % views.size].id
            v.nextFocusRightId = views[(i + 1) % views.size].id
            if (upTargetId != View.NO_ID) v.nextFocusUpId = upTargetId
        }
    }

    private fun focusFirstInteractive(parent: ViewGroup) {
        for (i in 0 until parent.childCount) {
            val child = parent.getChildAt(i)
            if (child.isFocusable && child.visibility == View.VISIBLE) {
                child.post { child.requestFocus() }
                return
            }
        }
    }

    /** VidEmbed-style Stream Settings panel (Servers, Quality, Audio, Subtitle, Playback speed, Aspect, Crop, Loop). */
    private fun showStreamSettings() {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = settingsPanelCard()
            setPadding(px(20), px(18), px(20), px(18))
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, px(12))
        }
        header.addView(TextView(this).apply {
            text = "Stream Settings"; textSize = 18f; setTextColor(Color.WHITE)
            typeface = androidx.core.content.res.ResourcesCompat.getFont(this@MoviePlayerActivity, R.font.sora_bold)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(TextView(this).apply {
            text = "✕"; textSize = 16f; setTextColor(0xFF94A3B8.toInt())
            isFocusable = true; isClickable = true; setPadding(px(10), px(4), px(6), px(4))
            setOnClickListener { dialog?.dismiss() }
        })
        panel.addView(header)
        panel.addView(View(this).apply { setBackgroundColor(0xFF1E293B.toInt()) }, LinearLayout.LayoutParams(-1, px(1).coerceAtLeast(1)))

        fun sectionHeader(label: String) = TextView(this).apply {
            text = label; textSize = 11f; letterSpacing = 0.08f; setTextColor(0xFF64748B.toInt())
            typeface = androidx.core.content.res.ResourcesCompat.getFont(this@MoviePlayerActivity, R.font.sora_semibold)
            setPadding(px(4), px(14), px(4), px(6))
        }

        fun settingRow(titleText: String, valueText: String, onClick: () -> Unit): LinearLayout {
            val rowView = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(px(12), px(12), px(12), px(12))
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = px(4) }
                wireDialogRowFocus(this, active = false, baseStroke = 0x1AFFFFFF, baseFill = Color.TRANSPARENT, radiusDp = 10f)
                setOnClickListener { onClick() }
            }
            rowView.addView(TextView(this).apply {
                text = titleText; textSize = 15f; setTextColor(Color.WHITE)
                typeface = androidx.core.content.res.ResourcesCompat.getFont(this@MoviePlayerActivity, R.font.sora_semibold)
            }, LinearLayout.LayoutParams(0, -2, 1f))
            rowView.addView(TextView(this).apply {
                text = "$valueText  ›"; textSize = 14f; setTextColor(0xFF94A3B8.toInt())
            })
            return rowView
        }

        fun toggleRow(titleText: String, enabled: Boolean, onToggle: (Boolean) -> Unit): LinearLayout {
            var state = enabled
            val rowView = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(px(12), px(12), px(12), px(12))
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = px(4) }
                wireDialogRowFocus(this, active = state, baseStroke = if (state) 0x8038BDF8.toInt() else 0x1AFFFFFF, baseFill = Color.TRANSPARENT, radiusDp = 10f)
            }
            rowView.addView(TextView(this).apply {
                text = titleText; textSize = 15f; setTextColor(Color.WHITE)
                typeface = androidx.core.content.res.ResourcesCompat.getFont(this@MoviePlayerActivity, R.font.sora_semibold)
            }, LinearLayout.LayoutParams(0, -2, 1f))
            val pill = TextView(this).apply {
                text = if (state) "ON" else "OFF"
                textSize = 12f
                setTextColor(if (state) 0xFF04131C.toInt() else 0xFF94A3B8.toInt())
                setPadding(px(12), px(4), px(12), px(4))
                background = GradientDrawable().apply {
                    cornerRadius = 12f * dp
                    setColor(if (state) 0xFF06B6D4.toInt() else 0xFF1E293B.toInt())
                }
            }
            rowView.addView(pill)
            rowView.setOnClickListener {
                state = !state
                pill.text = if (state) "ON" else "OFF"
                pill.setTextColor(if (state) 0xFF04131C.toInt() else 0xFF94A3B8.toInt())
                (pill.background as? GradientDrawable)?.setColor(if (state) 0xFF06B6D4.toInt() else 0xFF1E293B.toInt())
                onToggle(state)
            }
            return rowView
        }

        panel.addView(sectionHeader("STREAM & SERVERS"))
        val firstSettingRow = settingRow("Servers", currentServerDisplay()) { showServersPanel() }
        panel.addView(firstSettingRow)
        panel.addView(settingRow("Quality", currentQualityDisplay()) { showQualityDialog() })
        panel.addView(settingRow("Audio", currentAudioDisplay()) { showQuickAudioMenu() })
        panel.addView(settingRow("Lip-Sync", AudioSyncStore.formatBadge(audioSyncProcessor.getOffsetMs())) { showAudioSyncDrawer() })
        panel.addView(settingRow("Subtitle", currentSubtitleDisplay()) {
            val owner = player
            if (owner == null || owner.currentTracks.groups.none { it.type == C.TRACK_TYPE_TEXT }) {
                Toast.makeText(this, "No subtitles available on this stream.", Toast.LENGTH_SHORT).show()
            } else {
                showDialog(TrackSelectionDialogBuilder(this, "Subtitles", owner, C.TRACK_TYPE_TEXT)
                    .setShowDisableOption(true).build())
            }
        })

        panel.addView(sectionHeader("PLAYBACK"))
        val speedLabel = if (playbackSpeed == 1.0f) "1x" else "${playbackSpeed}x"
        panel.addView(settingRow("Playback speed", speedLabel) { showSpeedMenu() })
        panel.addView(settingRow("Aspect", vodAspectLabel().removePrefix("Screen: ")) {
            cycleVodAspect()
            showStreamSettings()
        })

        panel.addView(sectionHeader("ENHANCEMENTS"))
        panel.addView(toggleRow("IMAX Mode", imaxMode) {
            val msg = toggleImaxMode()
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            showStreamSettings()
        })
        panel.addView(toggleRow("Crop black bars", cropBlackBars) { on ->
            cropBlackBars = on
            applyAspectOrCrop()
        })
        panel.addView(toggleRow("Loop", loopPlayback) { on ->
            loopPlayback = on
            player?.repeatMode = if (on) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        })

        val scroll = makeFocusableScroll(panel)
        val settingsDialog = Dialog(this)
        settingsDialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        settingsDialog.setContentView(scroll)
        settingsDialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        showDialog(settingsDialog)
        settingsDialog.window?.setLayout(minOf(px(440), (resources.displayMetrics.widthPixels * 0.88f).toInt()), -2)
        firstSettingRow.post { firstSettingRow.requestFocus() }
    }

    private fun showSpeedMenu() {
        val speeds = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
        val labels = speeds.map { s ->
            val tag = if (s == 1.0f) "1x (Normal)" else "${s}x"
            if (kotlin.math.abs(playbackSpeed - s) < 0.01f) "✓  $tag" else tag
        }.toTypedArray()
        showDialog(AlertDialog.Builder(this).setTitle("Playback speed")
            .setItems(labels) { _, idx ->
                playbackSpeed = speeds[idx]
                player?.setPlaybackSpeed(playbackSpeed)
                Toast.makeText(this, "Speed: ${if (playbackSpeed == 1.0f) "1x" else "${playbackSpeed}x"}", Toast.LENGTH_SHORT).show()
            }.setNegativeButton("Close", null).create())
    }

    /** VidEmbed-style Servers list (Citadel, MovieBox, Knight, Toulouse, Nantes, Montpellier, Bordeaux, Nice, Rennes, Lyon, Paris, Lille + Test Servers). */
    internal fun resolutionTier(width: Int, height: Int): Pair<Int, String> = when {
        width >= 3200 || height >= 1900 -> 2160 to "4K"
        width >= 1600 || height >= 960 -> 1080 to "1080p"
        width >= 1100 || height >= 640 -> 720 to "720p"
        width >= 760 || height >= 420 -> 480 to "480p"
        else -> 360 to "360p"
    }

    private fun cleanBadgeQuality(q: String): String = when {
        q.contains("2160") || q.contains("2076") || q.contains("4k", true) -> "4K"
        q.contains("1080") || q.contains("1038") -> "1080p"
        q.contains("720") -> "720p"
        q.contains("480") -> "480p"
        q.contains("360") -> "360p"
        else -> q.ifBlank { "HD" }
    }

    private fun seedServerCheckFromCache(cached: List<FrostSource>) {
        if (cached.isEmpty()) return
        cached.firstOrNull { it.scraperName.equals("VidGolf", true) }?.let { s ->
            serverCheckResults["vidgold"] = "AVAIL|${cleanBadgeQuality(s.quality)} · ${s.language}"
        }
        cached.filter { it.scraperName.contains("4k-Hub", true) }.takeIf { it.isNotEmpty() }?.let { list ->
            val has4k = list.any { it.quality.contains("2160") || it.quality.contains("4K", true) }
            val s = list.first()
            serverCheckResults["4khub"] = "AVAIL|${if (has4k) "4K" else cleanBadgeQuality(s.quality)} · ${s.language}"
        }
        cached.firstOrNull { it.scraperName.equals("VidLink", true) }?.let { s ->
            serverCheckResults["vidlink"] = "AVAIL|${cleanBadgeQuality(s.quality)} · ${s.language}"
        }
        cached.firstOrNull { it.scraperName.contains("IMAX", true) || it.scraperName.contains("HDPlay4u", true) }?.let { s ->
            serverCheckResults["hdplay4u"] = "AVAIL|${cleanBadgeQuality(s.quality)} · ${s.language}"
        }
        for (vr in VidRiftClient.SERVERS) {
            val vrCached = cached.filter { it.scraperName.equals(vr.scraperName, true) }
            if (vrCached.isNotEmpty()) {
                serverCheckResults["vr:${vr.id}"] = "AVAIL|${VidRiftClient.summarizeServerSources(vrCached)}"
            }
        }
        for (nx in nxshaServers) {
            val nxCached = cached.filter { it.scraperName.equals(nx.scraper, true) }
            if (nxCached.isNotEmpty()) {
                val top = nxCached.first()
                serverCheckResults["nx:${nx.id}"] = "AVAIL|${cleanBadgeQuality(top.quality)} · ${top.language}"
            }
        }
    }

    private fun cancelActivePrecheck() {
        serverPrecheckToken++
        fullPrecheckStarted = false
        synchronized(activePrecheckJobs) {
            for (job in activePrecheckJobs) {
                if (!job.isDone) job.cancel(true)
            }
            activePrecheckJobs.clear()
        }
    }

    private fun submitPrecheck(task: () -> Unit) {
        if (isFinishing || isDestroyed) return
        runCatching {
            val f = VodIoPool.coordinator.submit(task)
            synchronized(activePrecheckJobs) { activePrecheckJobs += f }
        }
    }

    private fun precheckAllServersIfNeeded(force: Boolean = false) {
        if (directSources.isNotEmpty() || title.id <= 0) return
        if (!force && fullPrecheckStarted) return
        val preserved = if (!force) HashMap(serverCheckResults) else emptyMap()
        cancelActivePrecheck()
        fullPrecheckStarted = true
        val tok = serverPrecheckToken
        val reqTitle = title
        val preferHi = prefs.getString("preferred_audio_lang", "hi").orEmpty().let { it.isBlank() || it.equals("hi", true) || it.equals("hin", true) }
        for (k in listOf("vidgold", "4khub", "vidlink", "hdplay4u", "prov:tgflix", "prov:tgout")) {
            serverCheckResults[k] = preserved[k]?.takeIf { it.startsWith("AVAIL|") } ?: "CHECKING"
        }
        for (vr in VidRiftClient.SERVERS) {
            val vrK = "vr:${vr.id}"
            serverCheckResults[vrK] = preserved[vrK]?.takeIf { it.startsWith("AVAIL|") } ?: "CHECKING"
        }

        fun verifyHostAlive(candidates: List<FrostSource>, waitSec: Long = 3L): List<FrostSource> {
            if (candidates.isEmpty()) return emptyList()
            val reps = candidates.distinctBy { s ->
                runCatching { java.net.URI(s.url.substringBefore('#')).host?.lowercase(Locale.US) }.getOrNull().orEmpty().ifBlank { s.identity }
            }
            val aliveHosts = FrostPreflight.keep(reps, maxWaitSeconds = waitSec)
                .map { s -> runCatching { java.net.URI(s.url.substringBefore('#')).host?.lowercase(Locale.US) }.getOrNull().orEmpty().ifBlank { s.identity } }
                .toSet()
            if (aliveHosts.isEmpty()) return emptyList()
            return candidates.filter { s ->
                val h = runCatching { java.net.URI(s.url.substringBefore('#')).host?.lowercase(Locale.US) }.getOrNull().orEmpty().ifBlank { s.identity }
                h in aliveHosts
            }
        }
        fun cacheVerified(found: List<FrostSource>) {
            if (found.isEmpty()) return
            synchronized(this@MoviePlayerActivity) {
                ogCache = (ogCache + found).distinctBy { "${it.url}|${it.headers["referer"].orEmpty()}" }
            }
        }
        fun cleanQ(q: String): String = cleanBadgeQuality(q)
        fun activeCheck() = tok == serverPrecheckToken && foreground && !isDestroyed && !isFinishing

        // Seed instant results from any sources OgNative.resolve() already verified during initial playback!
        val alreadyCached = synchronized(this@MoviePlayerActivity) { (ogCache + sources).toList() }
        if (!force && alreadyCached.isNotEmpty()) {
            seedServerCheckFromCache(alreadyCached)
        }

        // 1) VidGold verified manifest + disguised .jpg fMP4 segment check
        if (serverCheckResults["vidgold"] == "CHECKING") {
            submitPrecheck {
                if (!activeCheck()) return@submitPrecheck
                val res = VidGolfClient.resolveDetailed(reqTitle)
                val verified = FrostPreflight.keep(res.sources, maxWaitSeconds = 4L)
                if (activeCheck()) {
                    if (verified.isNotEmpty()) {
                        cacheVerified(verified)
                        val s = verified.first()
                        serverCheckResults["vidgold"] = "AVAIL|${cleanQ(s.quality)} · ${s.language}"
                    } else {
                        serverCheckResults["vidgold"] = if (res.turnstileGated) "VERIFY|Turnstile Verification" else "NONE|No Playable Stream"
                    }
                    ui.post { serverPrecheckListener?.invoke() }
                }
            }
        }

        // 2) 4k-Hub verified mirror (Direct + TBOX CloudServer) & quota check
        if (serverCheckResults["4khub"] == "CHECKING") {
            submitPrecheck {
                if (!activeCheck()) return@submitPrecheck
                val resolved4k = verifyHostAlive(FourKHubClient.resolve(reqTitle, preferHi), waitSec = 3L)
                if (activeCheck()) {
                    if (resolved4k.isNotEmpty()) {
                        cacheVerified(resolved4k)
                        val has4k = resolved4k.any { it.quality.contains("2160") || it.quality.contains("4K", true) }
                        val s = resolved4k.first()
                        val topQ = if (has4k) "4K" else cleanQ(s.quality)
                        serverCheckResults["4khub"] = "AVAIL|$topQ · ${s.language}"
                    } else if (FourKHubClient.hadQuotaExceeded(reqTitle)) {
                        serverCheckResults["4khub"] = "NONE|Mirror Quota Exceeded"
                    } else {
                        serverCheckResults["4khub"] = "NONE|No Working Mirror"
                    }
                    ui.post { serverPrecheckListener?.invoke() }
                }
            }
        }

        // 3) All VidRift servers
        for (vr in VidRiftClient.SERVERS) {
            val vrKey = "vr:${vr.id}"
            if (serverCheckResults[vrKey] != "CHECKING") continue
            submitPrecheck {
                if (!activeCheck()) return@submitPrecheck
                val raw = runCatching { VidRiftClient.resolveServer(reqTitle, vr.id, preferHi, forceFresh = force) }.getOrDefault(emptyList())
                val verified = verifyHostAlive(raw, waitSec = 3L)
                if (activeCheck()) {
                    if (verified.isNotEmpty()) {
                        cacheVerified(verified)
                        serverCheckResults[vrKey] = "AVAIL|${VidRiftClient.summarizeServerSources(verified)}"
                    } else if (VidRiftClient.isServerMarkedOffline(reqTitle, vr.id)) {
                        serverCheckResults[vrKey] = "NONE|Offline"
                    } else {
                        serverCheckResults[vrKey] = "NONE|No Stream for This Title"
                    }
                    ui.post { serverPrecheckListener?.invoke() }
                }
            }
        }

        // 4) VidLink & IMAX HD (HDPlay4u)
        for ((key, resolver) in listOf<Pair<String, () -> List<FrostSource>>>(
            "vidlink" to { VidLinkClient.resolveDefault(reqTitle) },
            "hdplay4u" to { HdPlay4uClient.resolve(reqTitle) }
        )) {
            if (serverCheckResults[key] != "CHECKING") continue
            submitPrecheck {
                if (!activeCheck()) return@submitPrecheck
                val verified = verifyHostAlive(runCatching { resolver() }.getOrDefault(emptyList()), waitSec = 3L)
                if (activeCheck()) {
                    if (verified.isNotEmpty()) {
                        cacheVerified(verified)
                        val top = verified.first()
                        serverCheckResults[key] = "AVAIL|${cleanQ(top.quality)} · ${top.language}"
                    } else {
                        serverCheckResults[key] = "NONE|No Stream for This Title"
                    }
                    ui.post { serverPrecheckListener?.invoke() }
                }
            }
        }

        // 5) TG FROST & TG OUT native fallbacks
        for (prov in listOf(FrostProvider.FROST, FrostProvider.OUT)) {
            val pKey = "prov:${prov.id}"
            submitPrecheck {
                if (!activeCheck()) return@submitPrecheck
                val found = verifyHostAlive(runCatching { TgNative.resolve(reqTitle, prov) }.getOrDefault(emptyList()), waitSec = 2L)
                if (activeCheck()) {
                    if (found.isNotEmpty()) {
                        val top = found.first()
                        serverCheckResults[pKey] = "AVAIL|${cleanQ(top.quality)} · ${top.language.ifBlank { "Original" }}"
                    } else {
                        serverCheckResults[pKey] = "NONE|No Stream Available"
                    }
                    ui.post { serverPrecheckListener?.invoke() }
                }
            }
        }

        // 6) Nxsha servers + VidEmbed directory
        submitPrecheck {
            if (!activeCheck()) return@submitPrecheck
            val nx = AutoEmbedClient.fetchNxshaServers(reqTitle)
            val dir = VidEmbedClient.fetchServerDirectory(reqTitle)
            val health = VidEmbedClient.fetchHealth(reqTitle)
            if (!activeCheck()) return@submitPrecheck
            nx.forEach { entry ->
                val st = entry.status.trim().lowercase(Locale.US)
                val offline = st == "offline" || st == "down" || st == "maintenance" || st == "disabled"
                val existing = preserved["nx:${entry.id}"]?.takeIf { it.startsWith("AVAIL|") }
                serverCheckResults["nx:${entry.id}"] = existing ?: if (offline) "NONE|Offline" else "CHECKING"
            }
            dir.forEach { entry ->
                val reachable = health[entry.id]?.reachable != false
                val existing = preserved["ve:${entry.id}"]?.takeIf { it.startsWith("AVAIL|") }
                serverCheckResults["ve:${entry.id}"] = existing ?: if (!reachable) "NONE|Offline" else "CHECKING"
            }
            ui.post {
                if (!activeCheck()) return@post
                nxshaServers = nx
                vidEmbedDirectory = dir
                vidEmbedHealth = health
                serverPrecheckListener?.invoke()
            }
            for (entry in nx) {
                val nxKey = "nx:${entry.id}"
                if (serverCheckResults[nxKey] != "CHECKING" || !activeCheck()) continue
                val r = runCatching {
                    AutoEmbedClient.resolveNxshaServer(reqTitle, entry, preferHi, allowTmdbFetch = false, interactive = false)
                }.getOrNull()
                val verified = if (r != null) verifyHostAlive(r.sources, waitSec = 2L) else emptyList()
                if (!activeCheck()) return@submitPrecheck
                if (verified.isNotEmpty()) {
                    cacheVerified(verified)
                    val top = verified.first()
                    serverCheckResults[nxKey] = "AVAIL|${cleanQ(top.quality)} · ${top.language}"
                } else if (r?.embedUrl != null) {
                    serverCheckResults[nxKey] = "VERIFY|Embed Stream on Tap"
                } else {
                    serverCheckResults[nxKey] = "NONE|No Stream for Title"
                }
                ui.post { serverPrecheckListener?.invoke() }
            }
            for (entry in dir) {
                val veKey = "ve:${entry.id}"
                if (serverCheckResults[veKey] != "CHECKING" || !activeCheck()) continue
                val fetched = verifyHostAlive(
                    runCatching { VidEmbedClient.resolveEmbedServer(entry, reqTitle) }.getOrDefault(emptyList()),
                    waitSec = 2L
                )
                if (!activeCheck()) return@submitPrecheck
                if (fetched.isNotEmpty()) {
                    cacheVerified(fetched)
                    val top = fetched.first()
                    serverCheckResults[veKey] = "AVAIL|${cleanQ(top.quality)} · ${top.language.ifBlank { "Original" }}"
                } else {
                    serverCheckResults[veKey] = "NONE|No Stream for Title"
                }
                ui.post { serverPrecheckListener?.invoke() }
            }
        }
    }

    private fun showQualityDialog() {
        val owner = player
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = settingsPanelCard()
            setPadding(px(18), px(16), px(18), px(16))
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, px(12))
        }
        header.addView(TextView(this).apply {
            text = "Quality & Playback"; textSize = 18f; setTextColor(Color.WHITE)
            typeface = androidx.core.content.res.ResourcesCompat.getFont(this@MoviePlayerActivity, R.font.sora_bold)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        val closeQualityBtn = TextView(this).apply {
            id = View.generateViewId()
            text = "✕"; textSize = 16f; setTextColor(0xFF94A3B8.toInt())
            setPadding(px(10), px(6), px(10), px(6))
            wireDialogRowFocus(this, active = false, baseStroke = 0x22FFFFFF, baseFill = Color.TRANSPARENT, radiusDp = 8f)
            setOnClickListener { dialog?.dismiss() }
        }
        header.addView(closeQualityBtn)
        container.addView(header)

        val preferHi = prefs.getString("preferred_audio_lang", "hi").orEmpty().let { it.isBlank() || it.equals("hi", true) || it.equals("hin", true) }
        val warmedNx = AutoEmbedClient.cachedNxshaSources(title, preferHi)
        if (warmedNx.isNotEmpty()) {
            ogCache = (ogCache + warmedNx).distinctBy { "${it.url}|${it.headers["referer"].orEmpty()}" }
        }
        val trackMapByTier = LinkedHashMap<Int, LinkedHashMap<androidx.media3.common.TrackGroup, MutableList<Int>>>()
        owner?.currentTracks?.groups?.filter { it.type == C.TRACK_TYPE_VIDEO }?.forEach { g ->
            for (i in 0 until g.length) {
                val fmt = g.getTrackFormat(i)
                if (fmt.width > 0 || fmt.height >= 240) {
                    val (tier, _) = resolutionTier(fmt.width, fmt.height)
                    val groupMap = trackMapByTier.getOrPut(tier) { LinkedHashMap() }
                    groupMap.getOrPut(g.mediaTrackGroup) { ArrayList() }.add(i)
                }
            }
        }
        val activeScraper = currentSource?.scraperName?.trim().orEmpty()
        val serverVariants = if (activeScraper.isBlank()) {
            emptyList()
        } else {
            (ogCache + sources)
                .filter {
                    !downSourceIdentities.contains(it.identity) &&
                        !FourKHubClient.isExpiredSignedUrl(it.url) &&
                        it.scraperName.equals(activeScraper, true)
                }
                .distinctBy { "${it.language}|${it.quality}|${it.url}" }
        }
        val qualityOptions = mutableListOf<Pair<String, Int>>("Auto (Best)" to Int.MAX_VALUE)
        val variantTiers = serverVariants.mapNotNull { v ->
            when {
                v.quality.contains("2160") || v.quality.contains("2076") || v.quality.contains("4k", true) -> 2160
                v.quality.contains("1080") || v.quality.contains("1038") -> 1080
                v.quality.contains("720") -> 720
                v.quality.contains("480") -> 480
                v.quality.contains("360") -> 360
                else -> null
            }
        }.distinct().sortedDescending()
        val sortedTiers = when {
            trackMapByTier.size >= 2 -> (trackMapByTier.keys + variantTiers).distinct().sortedDescending()
            variantTiers.size >= 2 -> (trackMapByTier.keys + variantTiers).distinct().sortedDescending()
            trackMapByTier.isNotEmpty() -> trackMapByTier.keys.sortedDescending()
            else -> listOf(2160, 1080, 720, 480, 360)
        }
        for (tier in sortedTiers) {
            val label = when (tier) {
                2160 -> "4K"
                1080 -> "1080p"
                720 -> "720p"
                480 -> "480p"
                else -> "360p · Data saver"
            }
            qualityOptions += label to tier
        }

        val listBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        val interactiveRows = ArrayList<View>()
        if (serverVariants.size > 1) {
            listBox.addView(TextView(this).apply {
                text = "SOURCE ($activeScraper)"
                textSize = 11f; letterSpacing = 0.08f; setTextColor(0xFF94A3B8.toInt())
                setPadding(px(4), px(4), px(4), px(6))
                typeface = androidx.core.content.res.ResourcesCompat.getFont(this@MoviePlayerActivity, R.font.sora_bold)
            })
            for (variant in serverVariants) {
                val active = currentSource?.identity == variant.identity
                val isMkv = FrostMedia.isMatroskaSource(variant)
                val cleanQual = variant.quality.replace(Regex("""\s*·\s*(?:MKV|MP4)\b""", RegexOption.IGNORE_CASE), "").trim()
                val langPrefix = variant.language.takeIf { it.isNotBlank() && !cleanQual.contains(it, true) }?.let { "$it : " }.orEmpty()
                val titleText = "$langPrefix${cleanQual.ifBlank { "Auto" }}"
                val protoLabel = if (isMkv) "MKV" else variant.format.name
                val subText = "$protoLabel${if (variant.hevc == true) " · HEVC" else ""}"
                val row = LinearLayout(this).apply {
                    id = View.generateViewId()
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                    setPadding(px(14), px(10), px(14), px(10))
                    layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = px(6) }
                    wireDialogRowFocus(
                        this,
                        active = active,
                        baseStroke = if (active) Accent.BRAND else 0x2CE7EDF4.toInt(),
                        baseFill = if (active) 0xFF0B1C28.toInt() else Accent.SURFACE,
                        radiusDp = 12f
                    )
                    setOnClickListener {
                        dialog?.dismiss()
                        if (!active) {
                            downSourceIdentities.remove(variant.identity)
                            softwareRetried.remove(variant.provider)
                            asyncCodecRetried.remove(variant.identity)
                            desiredPlay = true
                            pinnedOg = variant.provider == FrostProvider.OG
                            startupAt = SystemClock.elapsedRealtime()
                            val chosenLang = variant.language.lowercase()
                            val siblingList = (listOf(variant) + serverVariants
                                .filter { it.identity != variant.identity }
                                .sortedWith(
                                    compareByDescending<FrostSource> { it.language.equals(chosenLang, true) }
                                        .thenByDescending { if (preferHi) it.language.contains("hindi", true) else it.language.contains("original", true) || it.language.contains("english", true) }
                                        .thenByDescending { if (it.quality.contains("1080")) 2 else if (it.quality.contains("2160") || it.quality.contains("4k", true)) 1 else 0 }
                                ))
                            begin(variant.provider, variant, overrideSources = siblingList)
                        }
                    }
                }
                val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                col.addView(TextView(this).apply {
                    text = titleText; textSize = 13.5f
                    setTextColor(if (active) Accent.BRAND else Color.WHITE)
                    typeface = androidx.core.content.res.ResourcesCompat.getFont(this@MoviePlayerActivity, R.font.sora_semibold)
                })
                col.addView(TextView(this).apply {
                    text = subText; textSize = 11f; setTextColor(0xFF94A3B8.toInt())
                })
                row.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
                if (active) row.addView(TextView(this).apply { text = "✓"; textSize = 15f; setTextColor(Accent.BRAND) })
                listBox.addView(row)
                interactiveRows += row
            }
            listBox.addView(TextView(this).apply {
                text = "VIDEO RESOLUTION"
                textSize = 11f; letterSpacing = 0.08f; setTextColor(0xFF94A3B8.toInt())
                setPadding(px(4), px(8), px(4), px(6))
                typeface = androidx.core.content.res.ResourcesCompat.getFont(this@MoviePlayerActivity, R.font.sora_bold)
            })
        }
        if (directSources.isEmpty() && activeScraper.contains("4k-Hub", true)) {
            val hubRow = LinearLayout(this).apply {
                id = View.generateViewId()
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(px(14), px(10), px(14), px(10))
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = px(8) }
                wireDialogRowFocus(
                    this,
                    active = true,
                    baseStroke = Accent.BRAND,
                    baseFill = 0xFF0B1C28.toInt(),
                    radiusDp = 12f
                )
                setOnClickListener {
                    dialog?.dismiss()
                    showFourKHubStreamsDialog()
                }
            }
            val hCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            hCol.addView(TextView(this).apply {
                text = "4k-Hub · Select Other 4K / 1080p Stream"
                textSize = 13.5f; setTextColor(Accent.BRAND)
                typeface = androidx.core.content.res.ResourcesCompat.getFont(this@MoviePlayerActivity, R.font.sora_semibold)
            })
            hCol.addView(TextView(this).apply {
                text = "Choose any file size (FSL R2 / Pixel / HubCloud)"
                textSize = 11f; setTextColor(0xFF94A3B8.toInt())
            })
            hubRow.addView(hCol, LinearLayout.LayoutParams(0, -2, 1f))
            hubRow.addView(TextView(this).apply { text = "›"; textSize = 18f; setTextColor(Accent.BRAND) })
            listBox.addView(hubRow)
            interactiveRows += hubRow
        }
        for ((label, maxH) in qualityOptions) {
            val active = if (maxH == Int.MAX_VALUE) selectedQualityTier == null else selectedQualityTier == maxH
            val row = LinearLayout(this).apply {
                id = View.generateViewId()
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(px(14), px(11), px(14), px(11))
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = px(6) }
                wireDialogRowFocus(
                    this,
                    active = active,
                    baseStroke = if (active) Accent.BRAND else 0x2CE7EDF4.toInt(),
                    baseFill = if (active) 0xFF1E1B12.toInt() else 0xFF13151C.toInt(),
                    radiusDp = 12f
                )
                setOnClickListener {
                    dialog?.dismiss()
                    if (trackMapByTier.size < 2 && maxH != Int.MAX_VALUE && serverVariants.size > 1) {
                        val currentLang = currentSource?.language.orEmpty()
                        val needle = if (maxH >= 2160) "2160" else "${maxH}"
                        val matchingVariant = serverVariants
                            .filter { it.quality.contains(needle, true) || (maxH >= 2160 && it.quality.contains("4k", true)) }
                            .sortedByDescending { if (currentLang.isNotBlank() && it.language.equals(currentLang, true)) 1 else 0 }
                            .firstOrNull()
                        if (matchingVariant != null && matchingVariant.identity != currentSource?.identity) {
                            selectedQualityTier = maxH
                            downSourceIdentities.remove(matchingVariant.identity)
                            softwareRetried.remove(matchingVariant.provider)
                            asyncCodecRetried.remove(matchingVariant.identity)
                            desiredPlay = true
                            pinnedOg = matchingVariant.provider == FrostProvider.OG
                            startupAt = SystemClock.elapsedRealtime()
                            val siblingList = listOf(matchingVariant) + serverVariants.filter { it.identity != matchingVariant.identity }
                            begin(matchingVariant.provider, matchingVariant, overrideSources = siblingList)
                            return@setOnClickListener
                        }
                    }
                    if (owner != null && player === owner) {
                        val b = owner.trackSelectionParameters.buildUpon()
                        b.clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                        b.clearVideoSizeConstraints()
                        b.setMaxVideoBitrate(Int.MAX_VALUE)
                        if (maxH == Int.MAX_VALUE) {
                            selectedQualityTier = null
                            b.setForceHighestSupportedBitrate(false)
                        } else {
                            selectedQualityTier = maxH
                            val groupMap = trackMapByTier[maxH]
                            if (!groupMap.isNullOrEmpty()) {
                                // Lock the exact TrackSelectionOverride so 4K (3840x2076 @ 10.6M) plays
                                // instead of ExoPlayer picking 1080p (1920x1038 @ 12.1M).
                                b.setForceHighestSupportedBitrate(true)
                                for ((group, indices) in groupMap) {
                                    b.addOverride(TrackSelectionOverride(group, indices))
                                }
                            } else {
                                b.setMaxVideoSize(Int.MAX_VALUE, if (maxH >= 2160) 2400 else maxH + 40)
                            }
                        }
                        owner.trackSelectionParameters = b.build()
                    }
                    updateWatchTime()
                    ui.postDelayed({ if (!isDestroyed) updateWatchTime() }, 550L)
                    Toast.makeText(this@MoviePlayerActivity, "Quality: $label", Toast.LENGTH_SHORT).show()
                }
            }
            row.addView(TextView(this).apply {
                text = label; textSize = 14f
                setTextColor(if (active) Accent.BRAND else Color.WHITE)
                typeface = androidx.core.content.res.ResourcesCompat.getFont(this@MoviePlayerActivity, R.font.sora_semibold)
            }, LinearLayout.LayoutParams(0, -2, 1f))
            if (active) row.addView(TextView(this).apply { text = "✓"; textSize = 15f; setTextColor(Accent.BRAND) })
            listBox.addView(row)
            interactiveRows += row
        }

        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(0, px(10), 0, 0)
        }
        val speeds = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
        val speedBtn = TextView(this).apply {
            text = "Speed: ${playbackSpeed}x"; textSize = 12f; gravity = Gravity.CENTER; setTextColor(Color.WHITE)
            setPadding(px(8), px(9), px(8), px(9))
            wireDialogRowFocus(this, active = playbackSpeed != 1.0f, baseStroke = 0x2CE7EDF4.toInt(), baseFill = 0xFF13141B.toInt(), radiusDp = 12f)
            setOnClickListener {
                val next = speeds[(speeds.indexOf(playbackSpeed) + 1) % speeds.size]
                playbackSpeed = next
                player?.setPlaybackSpeed(next)
                text = "Speed: ${next}x"
            }
        }
        val imaxBtn = TextView(this).apply {
            fun syncImaxUi() {
                val avail = findImaxVideoTrack() != null || (ogCache + sources).any { it.quality.contains("IMAX", true) || it.scraperName.contains("IMAX", true) }
                text = when {
                    imaxMode -> "IMAX: On"
                    avail -> "IMAX: Ready"
                    else -> "IMAX: Crop"
                }
                setTextColor(if (imaxMode || avail) Accent.BRAND_LIGHT else Color.WHITE)
            }
            syncImaxUi()
            textSize = 12f; gravity = Gravity.CENTER
            setPadding(px(8), px(9), px(8), px(9))
            wireDialogRowFocus(this, active = imaxMode, baseStroke = if (imaxMode) Accent.BRAND else 0x2CE7EDF4.toInt(), baseFill = if (imaxMode) 0xFF0E1B30.toInt() else 0xFF0E1320.toInt(), radiusDp = 12f)
            setOnClickListener {
                val msg = toggleImaxMode()
                syncImaxUi()
                Toast.makeText(this@MoviePlayerActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }
        val atmosBtn = TextView(this).apply {
            text = if (spatialAudio.enabled) "Atmos: On" else "Atmos: Off"
            textSize = 12f; gravity = Gravity.CENTER; setTextColor(if (spatialAudio.enabled) Accent.BRAND else Color.WHITE)
            setPadding(px(8), px(9), px(8), px(9))
            wireDialogRowFocus(this, active = spatialAudio.enabled, baseStroke = 0x2CE7EDF4.toInt(), baseFill = 0xFF13141B.toInt(), radiusDp = 12f)
            setOnClickListener {
                spatialAudio.enabled = !spatialAudio.enabled
                text = if (spatialAudio.enabled) "Atmos: On" else "Atmos: Off"
                setTextColor(if (spatialAudio.enabled) Accent.BRAND else Color.WHITE)
                Toast.makeText(this@MoviePlayerActivity, spatialAudio.statusLabel(player), Toast.LENGTH_SHORT).show()
            }
        }
        val aspectBtn = TextView(this).apply {
            text = vodAspectLabel().removePrefix("Screen: ")
            textSize = 12f; gravity = Gravity.CENTER; setTextColor(Color.WHITE)
            setPadding(px(8), px(9), px(8), px(9))
            wireDialogRowFocus(this, active = vodAspectMode() != 0, baseStroke = 0x2CE7EDF4.toInt(), baseFill = 0xFF13141B.toInt(), radiusDp = 12f)
            setOnClickListener {
                cycleVodAspect()
                text = vodAspectLabel().removePrefix("Screen: ")
            }
        }
        val visionBtn = TextView(this).apply {
            val dvSupported = NativePlaybackPolicy.supportsDolbyVision()
            var dvEnabled = NativePlaybackPolicy.isDolbyVisionEnabled(this@MoviePlayerActivity)
            fun syncLabel() {
                text = if (dvEnabled) "Vision: On" else "Vision: Off"
                setTextColor(if (dvEnabled) Accent.BRAND else Color.WHITE)
            }
            syncLabel()
            textSize = 12f; gravity = Gravity.CENTER; setPadding(px(8), px(9), px(8), px(9))
            wireDialogRowFocus(this, active = dvEnabled, baseStroke = 0x2CE7EDF4.toInt(), baseFill = 0xFF13141B.toInt(), radiusDp = 12f)
            setOnClickListener {
                dvEnabled = !dvEnabled
                NativePlaybackPolicy.setDolbyVisionEnabled(this@MoviePlayerActivity, dvEnabled)
                NativePlaybackPolicy.applyWindowHdrMode(this@MoviePlayerActivity, dvEnabled)
                DolbyVisionEngine.applyToPlayerView(this@MoviePlayerActivity, view)
                syncLabel()
                player?.let { p ->
                    val b = p.trackSelectionParameters.buildUpon()
                    if (dvEnabled) {
                        b.setPreferredVideoMimeTypes(
                            androidx.media3.common.MimeTypes.VIDEO_DOLBY_VISION,
                            androidx.media3.common.MimeTypes.VIDEO_H265,
                            androidx.media3.common.MimeTypes.VIDEO_H264
                        )
                    } else {
                        b.setPreferredVideoMimeTypes(androidx.media3.common.MimeTypes.VIDEO_H265, androidx.media3.common.MimeTypes.VIDEO_H264)
                    }
                    p.trackSelectionParameters = b.build()
                }
                updateTitle()
                updateWatchTime()
                val msg = if (dvEnabled) {
                    DolbyVisionEngine.statusDescription(this@MoviePlayerActivity, player?.videoFormat)
                } else "Dolby Vision disabled"
                Toast.makeText(this@MoviePlayerActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }
        val footerBtns = listOf(speedBtn, imaxBtn, aspectBtn, atmosBtn, visionBtn)
        val lastRowId = interactiveRows.lastOrNull()?.id ?: View.NO_ID
        wireHorizontalStrip(footerBtns, upTargetId = lastRowId)
        footerBtns.forEachIndexed { idx, btn ->
            footer.addView(btn, LinearLayout.LayoutParams(0, -2, 1f).apply {
                if (idx < footerBtns.lastIndex) marginEnd = px(5)
            })
        }
        if (interactiveRows.isNotEmpty()) {
            interactiveRows.first().nextFocusUpId = closeQualityBtn.id
            closeQualityBtn.nextFocusDownId = interactiveRows.first().id
            interactiveRows.last().nextFocusDownId = speedBtn.id
            for (k in 0 until interactiveRows.size - 1) {
                interactiveRows[k].nextFocusDownId = interactiveRows[k + 1].id
                interactiveRows[k + 1].nextFocusUpId = interactiveRows[k].id
            }
        }

        container.addView(makeFocusableScroll(listBox), LinearLayout.LayoutParams(-1, minOf(px(360), (resources.displayMetrics.heightPixels * 0.55f).toInt())))
        container.addView(footer)

        val qualityDialog = Dialog(this)
        qualityDialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        qualityDialog.setContentView(container)
        qualityDialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        showDialog(qualityDialog)
        (interactiveRows.firstOrNull() ?: speedBtn).let { first -> first.post { first.requestFocus() } }
    }

    private fun showFourKHubStreamsDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = settingsPanelCard()
            setPadding(px(18), px(16), px(18), px(16))
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, px(12))
        }
        header.addView(TextView(this).apply {
            text = "4k-Hub · Select Stream"; textSize = 18f; setTextColor(Color.WHITE)
            typeface = androidx.core.content.res.ResourcesCompat.getFont(this@MoviePlayerActivity, R.font.sora_bold)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        val closeBtn = TextView(this).apply {
            text = "✕"; textSize = 16f; setTextColor(0xFF94A3B8.toInt())
            setPadding(px(10), px(6), px(10), px(6))
            wireDialogRowFocus(this, active = false, baseStroke = 0x22FFFFFF, baseFill = Color.TRANSPARENT, radiusDp = 8f)
            setOnClickListener { dialog?.dismiss() }
        }
        header.addView(closeBtn)
        container.addView(header)

        val listBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        val loadingRow = TextView(this).apply {
            text = "Loading direct 4k-Hub streams…"; textSize = 14f; setTextColor(0xFFCBD5E1.toInt())
            setPadding(px(8), px(14), px(8), px(14))
        }
        listBox.addView(loadingRow)
        container.addView(makeFocusableScroll(listBox), LinearLayout.LayoutParams(-1, minOf(px(420), (resources.displayMetrics.heightPixels * 0.62f).toInt())))

        val hubDialog = Dialog(this)
        hubDialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        hubDialog.setContentView(container)
        hubDialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        showDialog(hubDialog)

        val reqTitle = title
        if (expiredFourKHubTitle != reqTitle) {
            expiredFourKHubTitle = reqTitle
            expiredFourKHubItemIds.clear()
        }
        val preferHi = prefs.getString("preferred_audio_lang", "hi").orEmpty().let { it.isBlank() || it.equals("hi", true) || it.equals("hin", true) }
        io.submit {
            val catalog = runCatching { FourKHubClient.fetchCatalog(reqTitle) }.getOrDefault(emptyList())
                .sortedWith(
                    compareBy<FourKHubClient.HubCatalogItem> { it.id in expiredFourKHubItemIds }
                        .thenByDescending {
                            if (preferHi) it.language.contains("hindi", true) || it.language.contains("multi", true)
                            else it.language.contains("english", true) || it.language.contains("multi", true)
                        }
                )
            ui.post {
                if (!foreground || isDestroyed || title != reqTitle || dialog !== hubDialog) return@post
                listBox.removeAllViews()
                if (catalog.isEmpty()) {
                    listBox.addView(TextView(this@MoviePlayerActivity).apply {
                        text = "No direct 4k-Hub streams found for this title."
                        textSize = 14f; setTextColor(0xFFF87171.toInt()); setPadding(px(8), px(12), px(8), px(12))
                    })
                }
                for (item in catalog) {
                    val active = currentSource?.identity?.startsWith("${item.id}_") == true
                    val isKnownExpired = item.id in expiredFourKHubItemIds
                    val row = LinearLayout(this@MoviePlayerActivity).apply {
                        id = View.generateViewId()
                        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                        setPadding(px(14), px(11), px(14), px(11))
                        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = px(7) }
                        wireDialogRowFocus(
                            this,
                            active = active,
                            baseStroke = when {
                                active -> Accent.BRAND
                                isKnownExpired -> 0x55F87171
                                else -> 0x2CE7EDF4.toInt()
                            },
                            baseFill = when {
                                active -> 0xFF0B1C28.toInt()
                                isKnownExpired -> 0xFF1A1114.toInt()
                                else -> 0xFF13141B.toInt()
                            },
                            radiusDp = 12f
                        )
                        setOnClickListener {
                            dialog?.dismiss()
                            desiredPlay = true
                            pinnedOg = true
                            startupAt = SystemClock.elapsedRealtime()
                            message("Connecting 4k-Hub · ${item.sizeLabel.ifBlank { item.qualityLabel }}…", true)
                            io.submit {
                                val resolvedMirrors = runCatching { FourKHubClient.resolveItem(item) }.getOrDefault(emptyList())
                                if (resolvedMirrors.isNotEmpty()) {
                                    ui.post {
                                        if (!this@MoviePlayerActivity.foreground || isDestroyed || title != reqTitle) return@post
                                        downSourceIdentities.removeAll { it.startsWith("${item.id}_") }
                                        softwareRetried.remove(FrostProvider.OG)
                                        asyncCodecRetried.removeAll { it.startsWith("${item.id}_") }
                                        ogCache = (resolvedMirrors + ogCache).distinctBy { "${it.url}|${it.headers["referer"].orEmpty()}" }
                                        val otherHub = ogCache.filter { it.scraperName.contains("4k-Hub", true) && resolvedMirrors.none { m -> m.identity == it.identity } }
                                        begin(FrostProvider.OG, resolvedMirrors.first(), overrideSources = resolvedMirrors + otherHub)
                                    }
                                    return@submit
                                }
                                // Probe remaining 4k-Hub catalog sizes automatically so user isn't forced to tap each expired mirror manually.
                                expiredFourKHubItemIds += item.id
                                var fallbackItem: FourKHubClient.HubCatalogItem? = null
                                var fallbackMirrors: List<FrostSource> = emptyList()
                                val candidates = catalog.filter { it.id != item.id && it.id !in expiredFourKHubItemIds }
                                for (alt in candidates) {
                                    ui.post {
                                        if (this@MoviePlayerActivity.foreground && !isDestroyed && title == reqTitle) {
                                            message("Checking 4k-Hub · ${alt.sizeLabel.ifBlank { alt.qualityLabel }}…", true)
                                        }
                                    }
                                    val found = runCatching { FourKHubClient.resolveItem(alt) }.getOrDefault(emptyList())
                                    if (found.isNotEmpty()) {
                                        fallbackItem = alt
                                        fallbackMirrors = found
                                        break
                                    }
                                    expiredFourKHubItemIds += alt.id
                                }
                                val chosenItem = fallbackItem
                                val chosenMirrors = fallbackMirrors
                                ui.post {
                                    if (!this@MoviePlayerActivity.foreground || isDestroyed || title != reqTitle) return@post
                                    if (chosenItem != null && chosenMirrors.isNotEmpty()) {
                                        downSourceIdentities.removeAll { it.startsWith("${chosenItem.id}_") }
                                        softwareRetried.remove(FrostProvider.OG)
                                        asyncCodecRetried.removeAll { it.startsWith("${chosenItem.id}_") }
                                        ogCache = (chosenMirrors + ogCache).distinctBy { "${it.url}|${it.headers["referer"].orEmpty()}" }
                                        val otherHub = ogCache.filter { it.scraperName.contains("4k-Hub", true) && chosenMirrors.none { m -> m.identity == it.identity } }
                                        Toast.makeText(
                                            this@MoviePlayerActivity,
                                            "Switched to working 4k-Hub ${chosenItem.sizeLabel.ifBlank { chosenItem.qualityLabel }}",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                        begin(FrostProvider.OG, chosenMirrors.first(), overrideSources = chosenMirrors + otherHub)
                                    } else {
                                        pinnedOg = false
                                        spinner.visibility = View.GONE
                                        Toast.makeText(
                                            this@MoviePlayerActivity,
                                            "All 4k-Hub mirrors quota-exceeded for this title — pick another server.",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                        showServersPanel()
                                    }
                                }
                            }
                        }
                    }
                    val col = LinearLayout(this@MoviePlayerActivity).apply { orientation = LinearLayout.VERTICAL }
                    col.addView(TextView(this@MoviePlayerActivity).apply {
                        text = item.displayTitle; textSize = 13.5f
                        setTextColor(when {
                            active -> Accent.BRAND
                            isKnownExpired -> 0xFFFCA5A5.toInt()
                            else -> Color.WHITE
                        })
                        typeface = androidx.core.content.res.ResourcesCompat.getFont(this@MoviePlayerActivity, R.font.sora_semibold)
                    })
                    col.addView(TextView(this@MoviePlayerActivity).apply {
                        text = if (isKnownExpired) {
                            "4k-Hub Mirror Quota Exceeded · Pick another server below"
                        } else {
                            "4k-Hub Direct · ${if (item.hevc) "HEVC" else "H.264"} · Auto-checks backup sizes if expired"
                        }
                        textSize = 11f
                        setTextColor(if (isKnownExpired) 0xFFF87171.toInt() else 0xFF94A3B8.toInt())
                    })
                    row.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
                    if (active) row.addView(TextView(this@MoviePlayerActivity).apply { text = "✓"; textSize = 15f; setTextColor(Accent.BRAND) })
                    listBox.addView(row)
                }
                val altRow = LinearLayout(this@MoviePlayerActivity).apply {
                    id = View.generateViewId()
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                    setPadding(px(14), px(11), px(14), px(11))
                    layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(4) }
                    wireDialogRowFocus(
                        this,
                        active = false,
                        baseStroke = 0x5500E5FF,
                        baseFill = 0xFF13151C.toInt(),
                        radiusDp = 12f
                    )
                    setOnClickListener {
                        dialog?.dismiss()
                        pinnedOg = false
                        showServersPanel()
                    }
                }
                altRow.addView(TextView(this@MoviePlayerActivity).apply {
                    text = "Switch Server  ·  VidGold  ·  Mahalala  ·  VidLink"
                    textSize = 13f; setTextColor(Accent.BRAND_LIGHT)
                    typeface = androidx.core.content.res.ResourcesCompat.getFont(this@MoviePlayerActivity, R.font.sora_semibold)
                })
                listBox.addView(altRow)
                focusFirstInteractive(listBox)
            }
        }
    }

    private fun showServersPanel() {
        precheckAllServersIfNeeded()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = settingsPanelCard()
            setPadding(px(18), px(16), px(18), px(16))
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, px(12))
        }
        header.addView(TextView(this).apply {
            text = "Servers  ·  Quality & Audio"; textSize = 18f; setTextColor(Color.WHITE)
            typeface = androidx.core.content.res.ResourcesCompat.getFont(this@MoviePlayerActivity, R.font.sora_bold)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        val testBtn = TextView(this).apply {
            text = "Refresh"; textSize = 12f; setTextColor(0xFF08080C.toInt())
            typeface = androidx.core.content.res.ResourcesCompat.getFont(this@MoviePlayerActivity, R.font.sora_semibold)
            setPadding(px(14), px(6), px(14), px(6))
            isFocusable = true; isClickable = true
            background = GradientDrawable().apply { cornerRadius = 100f * dp; setColor(Accent.BRAND) }
        }
        header.addView(testBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = px(10) })
        header.addView(TextView(this).apply {
            text = "✕"; textSize = 16f; setTextColor(0xFF94A3B8.toInt())
            isFocusable = true; isClickable = true; setPadding(px(8), px(4), px(4), px(4))
            setOnClickListener { dialog?.dismiss() }
        })
        container.addView(header)

        val listBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        container.addView(makeFocusableScroll(listBox), LinearLayout.LayoutParams(-1, minOf(px(440), (resources.displayMetrics.heightPixels * 0.65f).toInt())))

        fun addServerCard(
            titleText: String,
            subText: String,
            active: Boolean,
            isDown: Boolean,
            badgeText: String = "Available",
            badgeTone: Int = 0, // 0=available/emerald, 1=checking/gold, 2=down/red, 3=verify/amber
            onClick: () -> Unit
        ) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                isFocusable = true; isClickable = true
                setPadding(px(14), px(12), px(14), px(12))
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = px(8) }
                background = settingsPanelCard(
                    strokeColor = if (active) Accent.BRAND else if (isDown) 0xFF7F1D1D.toInt() else 0x2CE7EDF4.toInt(),
                    fillColor = if (active) 0xFF0E1B30.toInt() else 0xFF0E1320.toInt(),
                    radiusDp = 14f
                )
                setOnFocusChangeListener { v, focused ->
                    (v.background as? GradientDrawable)?.setStroke(px(1).coerceAtLeast(2),
                        if (focused) 0xFFFFFFFF.toInt() else if (active) Accent.BRAND else if (isDown) 0xFF7F1D1D.toInt() else 0x2CE7EDF4.toInt())
                }
                setOnClickListener { onClick() }
            }
            val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            left.addView(TextView(this).apply {
                text = titleText; textSize = 15f
                setTextColor(if (active) Accent.BRAND else if (isDown) 0xFF9AA3AE.toInt() else Color.WHITE)
                typeface = androidx.core.content.res.ResourcesCompat.getFont(this@MoviePlayerActivity, R.font.sora_semibold)
            })
            left.addView(TextView(this).apply {
                text = subText; textSize = 12f; typeface = Typeface.MONOSPACE
                setTextColor(if (isDown) 0xFFF87171.toInt() else 0xFF94A3B8.toInt())
            })
            card.addView(left, LinearLayout.LayoutParams(0, -2, 1f))
            when {
                active -> card.addView(TextView(this).apply { text = "✓ Active"; textSize = 12f; setTextColor(Accent.BRAND) })
                isDown || badgeTone == 2 -> card.addView(TextView(this).apply {
                    text = badgeText; textSize = 11f; setTextColor(0xFFFCA5A5.toInt())
                    setPadding(px(8), px(3), px(8), px(3))
                    background = GradientDrawable().apply {
                        cornerRadius = 6f * dp; setColor(0xFF450A0A.toInt())
                        setStroke(px(1), 0xFF991B1B.toInt())
                    }
                })
                badgeTone == 1 -> card.addView(TextView(this).apply { text = badgeText; textSize = 11f; setTextColor(Accent.GOLD) })
                badgeTone == 3 -> card.addView(TextView(this).apply { text = badgeText; textSize = 11f; setTextColor(Accent.GOLD) })
                else -> card.addView(TextView(this).apply {
                    text = badgeText; textSize = 11f; setTextColor(0xFF34D399.toInt())
                    setPadding(px(8), px(3), px(8), px(3))
                    background = GradientDrawable().apply {
                        cornerRadius = 6f * dp; setColor(0x1E10B981)
                        setStroke(px(1), 0x5534D399)
                    }
                })
            }
            listBox.addView(card)
        }

        fun formatCleanQual(q: String): String = when {
            q.contains("2160") || q.contains("2076") || q.contains("4k", true) -> "4K"
            q.contains("1080") || q.contains("1038") -> "1080p"
            q.contains("720") -> "720p"
            q.contains("480") -> "480p"
            q.contains("360") -> "360p"
            else -> q
        }

        fun renderDirectory(entries: List<VidEmbedClient.ServerEntry>, health: Map<String, VidEmbedClient.HealthResult>) {
            listBox.removeAllViews()
            val preferHiDir = prefs.getString("preferred_audio_lang", "hi").orEmpty().let { it.isBlank() || it.equals("hi", true) || it.equals("hin", true) }
            val warmedDir = AutoEmbedClient.cachedNxshaSources(title, preferHiDir)
            if (warmedDir.isNotEmpty()) {
                ogCache = (ogCache + warmedDir).distinctBy { "${it.url}|${it.headers["referer"].orEmpty()}" }
            }
            val resolved = (ogCache + sources).distinctBy { it.identity }
            if (directSources.isEmpty() && resolved.none { it.scraperName.equals("VidGolf", true) }) {
                val vgState = serverCheckResults["vidgold"].orEmpty()
                val (vgSub, vgBadge, vgTone) = when {
                    vgState.startsWith("AVAIL|") -> Triple(vgState.removePrefix("AVAIL|"), "✓ Stream Available", 0)
                    vgState.startsWith("VERIFY|") -> Triple("Browser Turnstile verification required for this title", "Verification", 3)
                    vgState.startsWith("NONE|") -> Triple(vgState.removePrefix("NONE|"), "Unavailable", 2)
                    vgState == "CHECKING" -> Triple("Checking cached 4K / 1080p HLS streams…", "Checking…", 1)
                    else -> Triple("Hindi / Multi  ·  4K / 1080p  ·  HLS Native", "Checking…", 1)
                }
                addServerCard(
                    "VidGold",
                    vgSub,
                    currentSource?.scraperName?.equals("VidGolf", true) == true,
                    vgTone == 2,
                    badgeText = vgBadge,
                    badgeTone = vgTone
                ) {
                    dialog?.dismiss()
                    desiredPlay = true
                    pinnedOg = true
                    startupAt = SystemClock.elapsedRealtime()
                    message("Connecting VidGold…", true)
                    val reqTitle = title
                    io.submit {
                        val result = VidGolfClient.resolveDetailed(reqTitle)
                        val fetched = result.sources
                        ui.post {
                            if (!this@MoviePlayerActivity.foreground || isDestroyed || title != reqTitle) return@post
                            if (fetched.isNotEmpty()) {
                                ogCache = (fetched + ogCache).distinctBy { "${it.url}|${it.headers["referer"].orEmpty()}" }
                                begin(FrostProvider.OG, fetched.first(), overrideSources = fetched)
                            } else {
                                downSourceIdentities += "vidgolf"
                                val note = if (result.turnstileGated) {
                                    "VidGold requires browser Turnstile verification for this title — trying next native server…"
                                } else {
                                    "VidGold has no cached stream for this title — trying next native server…"
                                }
                                Toast.makeText(this@MoviePlayerActivity, note, Toast.LENGTH_LONG).show()
                                val fallback = (ogCache + sources).firstOrNull {
                                    !it.scraperName.equals("VidGolf", true) && !downSourceIdentities.contains(it.identity)
                                }
                                pinnedOg = false
                                if (fallback != null) {
                                    begin(fallback.provider, fallback)
                                } else {
                                    begin(FrostProvider.OG, fresh = true)
                                }
                            }
                        }
                    }
                }
            }
            if (directSources.isEmpty()) {
                val hubState = serverCheckResults["4khub"].orEmpty()
                val (hubSub, hubBadge, hubTone) = when {
                    hubState.startsWith("AVAIL|") -> Triple(hubState.removePrefix("AVAIL|"), "✓ Stream Available", 0)
                    hubState.startsWith("NONE|") -> Triple(hubState.removePrefix("NONE|"), "Unavailable", 2)
                    hubState == "CHECKING" -> Triple("Checking 4kHdHub Direct & TBOX 4K mirrors…", "Checking…", 1)
                    else -> Triple("Direct 4kHdHub · Pick any 4K / 1080p file size", "Checking…", 1)
                }
                addServerCard(
                    "4k-Hub · Browse All 4K / 1080p Files",
                    hubSub,
                    currentSource?.scraperName?.contains("4k-Hub", true) == true,
                    hubTone == 2,
                    badgeText = hubBadge,
                    badgeTone = hubTone
                ) {
                    dialog?.dismiss()
                    showFourKHubStreamsDialog()
                }

                // All VidRift servers (BigBang 3-source 4K, Rigel 4K & Hindi, Polaris, Orion, Titan, Atlas, Lyra, Hindi, Evion, Vexon, Vela)
                for (vr in VidRiftClient.SERVERS) {
                    val vrKey = "vr:${vr.id}"
                    val vrCached = resolved.filter { it.scraperName.equals(vr.scraperName, true) && !downSourceIdentities.contains(it.identity) }
                    val vrState = serverCheckResults[vrKey].orEmpty()
                    val active = currentSource?.scraperName?.equals(vr.scraperName, true) == true
                    val (vrSub, vrBadge, vrTone) = when {
                        vrCached.isNotEmpty() -> Triple("${VidRiftClient.summarizeServerSources(vrCached)}  ·  ${vr.protocol}", "✓ Stream Available", 0)
                        vrState.startsWith("AVAIL|") -> Triple("${vrState.removePrefix("AVAIL|")}  ·  ${vr.protocol}", "✓ Stream Available", 0)
                        vrState.startsWith("NONE|") -> Triple("${vrState.removePrefix("NONE|")}  ·  ${vr.protocol}", "Unavailable", 2)
                        else -> Triple("${vr.defaultHint}  ·  Checking…", "Checking…", 1)
                    }
                    addServerCard(
                        vr.scraperName,
                        vrSub,
                        active,
                        vrTone == 2 && !active,
                        badgeText = vrBadge,
                        badgeTone = vrTone
                    ) {
                        dialog?.dismiss()
                        desiredPlay = true
                        pinnedOg = true
                        startupAt = SystemClock.elapsedRealtime()
                        val cachedVariants = (ogCache + sources).filter { it.scraperName.equals(vr.scraperName, true) }
                        if (cachedVariants.isNotEmpty()) {
                            downSourceIdentities.removeAll { id -> cachedVariants.any { it.identity == id } }
                            softwareRetried.remove(FrostProvider.OG)
                            begin(FrostProvider.OG, cachedVariants.first(), overrideSources = cachedVariants)
                        } else {
                            message("Connecting ${vr.scraperName}…", true)
                            val reqTitle = title
                            io.submit {
                                val fetched = runCatching {
                                    VidRiftClient.resolveServer(reqTitle, vr.id, preferHiDir, forceFresh = false)
                                }.getOrDefault(emptyList())
                                ui.post {
                                    if (!this@MoviePlayerActivity.foreground || isDestroyed || title != reqTitle) return@post
                                    if (fetched.isNotEmpty()) {
                                        ogCache = (fetched + ogCache).distinctBy { "${it.url}|${it.headers["referer"].orEmpty()}" }
                                        serverCheckResults[vrKey] = "AVAIL|${VidRiftClient.summarizeServerSources(fetched)}"
                                        begin(FrostProvider.OG, fetched.first(), overrideSources = fetched)
                                    } else {
                                        spinner.visibility = View.GONE
                                        serverCheckResults[vrKey] = "NONE|No Stream for This Title"
                                        Toast.makeText(this@MoviePlayerActivity, "${vr.scraperName} has no stream for this title.", Toast.LENGTH_SHORT).show()
                                        showServersPanel()
                                    }
                                }
                            }
                        }
                    }
                }
            }
            val groupedResolved = resolved
                .filter { src ->
                    !(FourKHubClient.isExpiredSignedUrl(src.url) && currentSource?.identity != src.identity) &&
                        (directSources.isNotEmpty() || (!src.scraperName.startsWith("VidRift · ", true) && !src.scraperName.contains("4k-Hub", true)))
                }
                .groupBy { it.scraperName.ifBlank { it.provider.label }.lowercase(Locale.US) }
            for ((_, group) in groupedResolved) {
                val src = group.firstOrNull { currentSource?.identity == it.identity } ?: group.first()
                val active = group.any { currentSource?.identity == it.identity }
                val isDown = group.all { downSourceIdentities.contains(it.identity) }
                val name = src.scraperName.removePrefix("VidEmbed · ").replace("VidGolf", "VidGold", true).ifBlank { src.provider.label }
                val audio = src.language.ifBlank { "Multi / Original" }
                val isMkv = FrostMedia.isMatroskaSource(src)
                val rawQual = src.quality.replace(Regex("""\s*·\s*(?:MKV|MP4)\b""", RegexOption.IGNORE_CASE), "").trim().ifBlank { "Auto" }
                val qual = formatCleanQual(rawQual)
                val proto = if (isMkv) "MKV" else src.format.name
                val variantsNote = if (group.size > 1) "  ·  ${group.size} Tiers" else ""
                val detail = "$audio  ·  $qual  ·  $proto$variantsNote" + if (isDown) "  ·  Failed" else ""
                addServerCard(name, detail, active, isDown, badgeText = if (isDown) "Down" else "✓ Stream Available", badgeTone = if (isDown) 2 else 0) {
                    dialog?.dismiss()
                    group.forEach { downSourceIdentities.remove(it.identity); asyncCodecRetried.remove(it.identity) }
                    softwareRetried.remove(src.provider)
                    desiredPlay = true
                    pinnedOg = src.provider == FrostProvider.OG
                    startupAt = SystemClock.elapsedRealtime()
                    val sameServerSiblings = listOf(src) + (ogCache + sources).filter {
                        it.identity != src.identity && it.scraperName.equals(src.scraperName, true)
                    }
                    begin(src.provider, src, overrideSources = sameServerSiblings)
                }
            }

            val resolvedNames = resolved.map { it.scraperName.lowercase() }
            val activeName = currentServerDisplay()

            for (nx in nxshaServers) {
                if (resolvedNames.any { it.equals(nx.name.lowercase()) }) continue
                val active = activeName.equals(nx.name, true)
                val statusLower = nx.status.trim().lowercase()
                val isMarkedOffline = statusLower == "offline" || statusLower == "down" ||
                    statusLower == "maintenance" || statusLower == "disabled"
                val isDown = downSourceIdentities.contains(nx.id) || isMarkedOffline
                val nxKey = "nx:${nx.id}"
                val nxState = serverCheckResults[nxKey].orEmpty()
                val (nxSub, nxBadge, nxTone) = when {
                    isMarkedOffline -> Triple("${nx.language}  ·  Offline", "Unavailable", 2)
                    nxState.startsWith("AVAIL|") -> Triple(nxState.removePrefix("AVAIL|"), "✓ Stream Available", 0)
                    nxState.startsWith("VERIFY|") -> Triple("${nx.language}  ·  ${nxState.removePrefix("VERIFY|")}", "Embed Stream", 3)
                    nxState.startsWith("NONE|") -> Triple("${nx.language}  ·  ${nxState.removePrefix("NONE|")}", "Unavailable", 2)
                    nxState == "CHECKING" -> Triple("${nx.language}  ·  Checking stream…", "Checking…", 1)
                    else -> Triple("${nx.language}  ·  ${formatCleanQual(nx.quality)}  ·  Checking…", if (isDown) "Unavailable" else "Checking…", if (isDown) 2 else 1)
                }
                addServerCard(
                    nx.name,
                    nxSub,
                    active,
                    (isDown || nxTone == 2) && !active,
                    badgeText = nxBadge,
                    badgeTone = nxTone
                ) {
                    dialog?.dismiss()
                    desiredPlay = true
                    pinnedOg = true
                    startupAt = SystemClock.elapsedRealtime()
                    message("Connecting ${nx.name}…", true)
                    val preferHi = prefs.getString("preferred_audio_lang", "hi").orEmpty().let { it.isBlank() || it.equals("hi", true) || it.equals("hin", true) }
                    val reqTitle = title
                    io.submit {
            val res = AutoEmbedClient.resolveNxshaServer(reqTitle, nx, preferHi, interactive = true)
                        ui.post {
                            if (!this@MoviePlayerActivity.foreground || isDestroyed || title != reqTitle) return@post
                            if (res.sources.isNotEmpty()) {
                                downSourceIdentities.removeAll { it == nx.id || it.startsWith("${nx.id}_") }
                                softwareRetried.remove(FrostProvider.OG)
                                ogCache = (res.sources + ogCache).distinctBy { "${it.url}|${it.headers["referer"].orEmpty()}" }
                                begin(FrostProvider.OG, res.sources.first(), overrideSources = res.sources)
                            } else {
                                sniffAutoEmbedIntoNative(
                                    embedUrl = res.embedUrl ?: AutoEmbedClient.nxshaEmbedUrlFor(reqTitle, nx.name, preferHi),
                                    serverId = nx.id,
                                    label = nx.name,
                                    lang = nx.language,
                                    quality = nx.quality,
                                    autoPlay = true
                                )
                            }
                        }
                    }
                }
            }

            for (entry in entries) {
                if (resolvedNames.any { it.contains(entry.name.lowercase()) }) continue
                val active = activeName.equals(entry.name, true)
                val h = health[entry.id]
                val veState = serverCheckResults["ve:${entry.id}"].orEmpty()
                val (statusText, veBadge, veTone) = when {
                    h?.reachable == false -> Triple("Offline  ·  ${entry.protocol}", "Unavailable", 2)
                    veState.startsWith("AVAIL|") -> Triple("${veState.removePrefix("AVAIL|")}  ·  ${entry.protocol}", "✓ Stream Available", 0)
                    veState.startsWith("NONE|") -> Triple("${veState.removePrefix("NONE|")}  ·  ${entry.protocol}", "Unavailable", 2)
                    else -> Triple("Checking stream…  ·  ${entry.protocol}", "Checking…", 1)
                }
                addServerCard(entry.name, statusText, active, veTone == 2 && !active, badgeText = veBadge, badgeTone = veTone) {
                    dialog?.dismiss()
                    desiredPlay = true
                    pinnedOg = true
                    startupAt = SystemClock.elapsedRealtime()
                    message("Connecting ${entry.name}…", true)
                    io.submit {
                        val fetched = VidEmbedClient.resolveEmbedServer(entry, title)
                        ui.post {
                            if (!this@MoviePlayerActivity.foreground || isDestroyed) return@post
                            if (fetched.isNotEmpty()) {
                                ogCache = (fetched + ogCache).distinctBy { it.identity }
                                begin(FrostProvider.OG, fetched.first())
                            } else {
                                spinner.visibility = View.GONE
                                Toast.makeText(this@MoviePlayerActivity, "${entry.name} has no stream for this title.", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }
            }

            for ((label, prov) in listOf("TG FROST (Native Fallback)" to FrostProvider.FROST, "TG OUT (Native Fallback)" to FrostProvider.OUT)) {
                val active = provider == prov && currentSource?.provider == prov
                val pState = serverCheckResults["prov:${prov.id}"].orEmpty()
                val (pSub, pBadge, pTone) = when {
                    pState.startsWith("AVAIL|") -> Triple("${pState.removePrefix("AVAIL|")}  ·  Native Fallback", "✓ Stream Available", 0)
                    pState.startsWith("NONE|") -> Triple(pState.removePrefix("NONE|"), "Unavailable", 2)
                    else -> Triple("Checking native fallback…", "Checking…", 1)
                }
                addServerCard(label, pSub, active, pTone == 2 && !active, badgeText = pBadge, badgeTone = pTone) {
                    dialog?.dismiss(); desiredPlay = true; pinnedOg = false; begin(prov, fresh = true)
                }
            }
        }

        renderDirectory(vidEmbedDirectory, vidEmbedHealth)
        io.submit {
            val nx = AutoEmbedClient.fetchNxshaServers(title)
            val dir = if (vidEmbedDirectory.isEmpty()) VidEmbedClient.fetchServerDirectory(title) else vidEmbedDirectory
            ui.post {
                if (!foreground || isDestroyed) return@post
                val changed = nx != nxshaServers || dir != vidEmbedDirectory
                nxshaServers = nx
                vidEmbedDirectory = dir
                if (changed && listBox.findFocus() == null) {
                    renderDirectory(dir, vidEmbedHealth)
                    focusFirstInteractive(listBox)
                }
            }
        }

        testBtn.setOnClickListener {
            testBtn.text = "Refreshing…"
            precheckAllServersIfNeeded(force = true)
            io.submit {
                val freshOg = OgNative.resolve(title, fresh = true)
                val dir = vidEmbedDirectory.ifEmpty { VidEmbedClient.fetchServerDirectory(title) }
                val health = VidEmbedClient.fetchHealth(title)
                ui.post {
                    if (!foreground || isDestroyed) return@post
                    if (freshOg.isNotEmpty()) {
                        ogCache = (freshOg + ogCache).distinctBy { it.identity }
                        downSourceIdentities.clear()
                    }
                    vidEmbedDirectory = dir
                    vidEmbedHealth = health
                    testBtn.text = "Refresh"
                    renderDirectory(dir, health)
                }
            }
        }

        val serversDialog = Dialog(this)
        serversDialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        serversDialog.setContentView(container)
        serversDialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        serverPrecheckListener = {
            if (serversDialog.isShowing && !isDestroyed) {
                val focusedChild = listBox.findFocus()
                val focusedIdx = (0 until listBox.childCount).firstOrNull { listBox.getChildAt(it) === focusedChild || listBox.getChildAt(it).hasFocus() } ?: -1
                renderDirectory(vidEmbedDirectory, vidEmbedHealth)
                if (focusedIdx >= 0 && focusedIdx < listBox.childCount) {
                    listBox.getChildAt(focusedIdx).requestFocus()
                }
            }
        }
        serversDialog.setOnDismissListener { serverPrecheckListener = null }
        showDialog(serversDialog)
        serversDialog.window?.setLayout(minOf(px(460), (resources.displayMetrics.widthPixels * 0.88f).toInt()), -2)
        focusFirstInteractive(listBox)
    }

    private fun showSources() {
        if (directSources.isNotEmpty()) {
            val items = directSources.mapIndexed { idx, s ->
                val active = if (currentSource?.identity == s.identity) "Now playing · " else ""
                "$active${idx + 1}. ${s.label}"
            }.toTypedArray()
            showDialog(AlertDialog.Builder(this).setTitle("StarShare stream format")
                .setItems(items) { _, index ->
                    directSources.getOrNull(index)?.let { chosen ->
                        desiredPlay = true
                        begin(FrostProvider.OG, chosen)
                    }
                }.setNegativeButton("Close", null).create())
            return
        }
        val labels = mutableListOf(
            "Reload VidEmbed · Citadel / Velvet (#1 · Hindi & Multi-Audio)",
            "Try TG FROST (native)",
            "Try TG OUT (native)"
        )
        // The OG sources this title already produced stay listable: picking another provider used to replace
        // the list, so the only OG entry disappeared exactly when it was needed again.
        val ogFound = (ogCache.ifEmpty { OgNative.cached(title) }).distinctBy { it.identity }
        val firstFound = labels.size
        labels.addAll(ogFound.mapIndexed { index, source -> "${index + 1}. ${source.label}" })
        val firstSource = labels.size
        val listed = sources.filter { source -> ogFound.none { it.identity == source.identity } }
        labels.addAll(listed.mapIndexed { index, source -> "${index + 1}. ${source.label}" })
        // Native only. The site-server entries and the browser-engine switch were removed with the engine: on a
        // television that engine is what took the app down, so every entry here plays in this player.
        val request = title
        showDialog(AlertDialog.Builder(this).setTitle("Movie source / server")
            .setItems(labels.toTypedArray()) { _, index ->
                if (title != request) return@setItems
                desiredPlay = true
                when {
                    index == 0 -> { pinnedOg = true; begin(FrostProvider.OG, fresh = true) }
                    index == 1 -> { pinnedOg = false; begin(FrostProvider.FROST, fresh = true) }
                    index == 2 -> { pinnedOg = false; begin(FrostProvider.OUT, fresh = true) }
                    index >= firstSource -> listed.getOrNull(index - firstSource)?.let {
                        pinnedOg = (it.provider == FrostProvider.OG)
                        begin(it.provider, it)
                    }
                    else -> ogFound.getOrNull(index - firstFound)?.let {
                        pinnedOg = true
                        begin(it.provider, it)
                    }
                }
            }.setNegativeButton("Close", null).create())
    }

    private fun formatVodAudioLabel(format: Format, fallbackIndex: Int): String {
        val rawLang = format.language?.trim().orEmpty()
        val langName = when {
            rawLang.isBlank() || rawLang.equals("und", true) -> ""
            rawLang.equals("hi", true) || rawLang.equals("hin", true) -> "Hindi"
            rawLang.equals("en", true) || rawLang.equals("eng", true) -> "English"
            else -> runCatching {
                Locale.forLanguageTag(rawLang).getDisplayLanguage(Locale.ENGLISH)
                    .takeIf { it.isNotBlank() && !it.equals(rawLang, true) }
            }.getOrNull() ?: rawLang.uppercase(Locale.ROOT)
        }
        val titleLabel = format.label?.trim().orEmpty()
        val primary = when {
            langName.isNotBlank() && titleLabel.isNotBlank() && !titleLabel.equals(langName, true) -> "$langName ($titleLabel)"
            langName.isNotBlank() -> langName
            titleLabel.isNotBlank() -> titleLabel
            else -> "Track ${fallbackIndex + 1}"
        }
        val channels = when (format.channelCount) {
            1 -> "Mono"; 2 -> "Stereo"; 6 -> "5.1"; 8 -> "7.1"
            else -> if (format.channelCount > 0) "${format.channelCount}ch" else ""
        }
        val codec = NativePlaybackPolicy.audioCodecLabel(format.sampleMimeType.orEmpty())
        val details = listOf(codec, channels).filter { it.isNotBlank() }.joinToString(" · ")
        return if (details.isNotBlank()) "$primary  ·  $details" else primary
    }

    private fun showQuickAudioMenu() {
        val owner = player
        val audioGroups = owner?.currentTracks?.groups?.filter { it.type == C.TRACK_TYPE_AUDIO }.orEmpty()
        val items = ArrayList<Pair<String, () -> Unit>>()
        var counter = 0
        for (group in audioGroups) {
            for (i in 0 until group.length) {
                if (!group.isTrackSupported(i)) { counter++; continue }
                val fmt = group.getTrackFormat(i)
                val selected = group.isTrackSelected(i)
                val label = "${if (selected) "✓  " else ""}${formatVodAudioLabel(fmt, counter)}"
                val mediaGroup = group.mediaTrackGroup
                val trackIdx = i
                items += label to {
                    if (owner != null && player === owner) {
                        val langCode = fmt.language?.trim()?.lowercase(Locale.ROOT).orEmpty()
                        val trackDisplay = formatVodAudioLabel(fmt, trackIdx).substringBefore("  ·  ")
                        val chosenPref = when {
                            langCode.startsWith("hi") || trackDisplay.contains("hindi", true) -> "hi"
                            langCode.startsWith("en") || trackDisplay.contains("english", true) -> "en"
                            langCode.isNotBlank() && langCode != "und" -> langCode
                            else -> trackDisplay.lowercase(Locale.ROOT)
                        }
                        prefs.edit().putString("preferred_audio_lang", chosenPref).apply()
                        val b = owner.trackSelectionParameters.buildUpon()
                            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                            .addOverride(TrackSelectionOverride(mediaGroup, listOf(trackIdx)))
                        when (chosenPref) {
                            "hi" -> b.setPreferredAudioLanguages("hi", "hin", "hi-IN")
                            "en" -> b.setPreferredAudioLanguages("en", "eng")
                            else -> if (langCode.isNotBlank() && langCode != "und") b.setPreferredAudioLanguage(langCode)
                        }
                        owner.trackSelectionParameters = b.build()
                        applyPersistedSyncOffset(chosenPref)
                        Toast.makeText(this, "Audio: $trackDisplay", Toast.LENGTH_SHORT).show()
                    }
                }
                counter++
            }
        }
        // Separate-URL language streams (e.g. AutoEmbed Hindi, VidEmbed Hindi, English, Tamil, Telugu).
        val langStreams = (ogCache + sources).filter { it.language.isNotBlank() }
            .distinctBy { "${it.language}|${it.scraperName}" }
        for (src in langStreams) {
            val active = currentSource?.identity == src.identity
            val prefix = if (active) "✓  " else ""
            items += "$prefix${src.language}  ·  ${src.scraperName}" to {
                if (!active) {
                    desiredPlay = true
                    pinnedOg = src.provider == FrostProvider.OG
                    begin(src.provider, src)
                }
            }
        }
        items.add("Lip-Sync Calibration  ·  ${AudioSyncStore.formatBadge(audioSyncProcessor.getOffsetMs())}" to {
            showAudioSyncDrawer()
        })
        if (items.isEmpty()) {
            Toast.makeText(this, "No selectable audio tracks yet.", Toast.LENGTH_SHORT).show()
            return
        }
        showDialog(AlertDialog.Builder(this).setTitle("Audio track / language")
            .setItems(items.map { it.first }.toTypedArray()) { _, idx -> items[idx].second() }
            .setNegativeButton("Close", null).create())
    }

    private fun normalizeAudioLang(lang: String?, label: String?): String? {
        val cleanLang = lang?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val cleanLabel = label?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return when {
            cleanLang.startsWith("hi") || cleanLabel.contains("hindi") -> "hi"
            cleanLang.startsWith("en") || cleanLabel.contains("english") -> "en"
            cleanLang.isNotBlank() && cleanLang != "und" -> cleanLang
            else -> null
        }
    }

    private fun selectedAudioLangCode(tracks: Tracks): String? {
        for (group in tracks.groups) {
            if (group.type != C.TRACK_TYPE_AUDIO) continue
            for (idx in 0 until group.length) {
                if (!group.isTrackSelected(idx)) continue
                val fmt = group.getTrackFormat(idx)
                normalizeAudioLang(fmt.language, fmt.label)?.let { return it }
            }
        }
        return null
    }

    private fun currentAudioLangCode(source: FrostSource? = currentSource): String {
        val activeFmt = player?.audioFormat
        normalizeAudioLang(activeFmt?.language, activeFmt?.label)?.let { return it }
        player?.currentTracks?.let { selectedAudioLangCode(it)?.let { code -> return code } }
        val srcLang = source?.language?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (srcLang.contains("hindi")) return "hi"
        if (srcLang.contains("english")) return "en"
        return prefs.getString("preferred_audio_lang", "hi").orEmpty().ifBlank { "hi" }
    }

    private fun currentSyncKey(source: FrostSource? = currentSource, langOverride: String? = null): AudioSyncStore.SyncKey {
        val serverKey = source?.scraperName?.takeIf { it.isNotBlank() } ?: source?.provider?.id ?: provider.id
        val lang = langOverride?.takeIf { it.isNotBlank() } ?: currentAudioLangCode(source)
        return AudioSyncStore.SyncKey(
            titleId = "${title.type}:${title.id}",
            serverKey = serverKey,
            languageCode = lang
        )
    }

    private fun applyPersistedSyncOffset(langOverride: String? = null) {
        val key = currentSyncKey(currentSource, langOverride)
        lastResolvedSyncKey = key
        syncManuallyAdjustedKey = null
        val resolved = AudioSyncStore.resolveOffsetMs(this, key)
        audioSyncProcessor.setOffsetMs(resolved)
        driftHint.reset()
        updateSyncPillLabel()
    }

    private fun updateSyncPillLabel() {
        val pill = syncPill ?: return
        val offset = audioSyncProcessor.getOffsetMs()
        pill.text = when {
            offset == 0L -> "Lip-Sync"
            offset > 0L -> "Sync +${offset}ms"
            else -> "Sync ${offset}ms"
        }
        pill.setTextColor(if (offset != 0L) 0xFFF5B942.toInt() else Color.WHITE)
    }

    /**
     * Right-anchored live +/-25 ms Lip-Sync Calibration drawer (mirrors wireframe 03 panel 4).
     * Leaves dimAmount = 0f so 4K video continues playing live while nudging audio timing.
     */
    private fun showAudioSyncDrawer() {
        val syncKey = currentSyncKey(currentSource)
        val langDisplay = when (syncKey.languageCode) {
            "hi" -> "Hindi"
            "en" -> "English"
            else -> syncKey.languageCode.uppercase(Locale.ROOT)
        }
        val rajdhani = androidx.core.content.res.ResourcesCompat.getFont(this, R.font.rajdhani_bold)
        val soraBold = androidx.core.content.res.ResourcesCompat.getFont(this, R.font.sora_bold)
        val soraSemi = androidx.core.content.res.ResourcesCompat.getFont(this, R.font.sora_semibold)
        val manrope = androidx.core.content.res.ResourcesCompat.getFont(this, R.font.manrope_var)

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = 18f * dp
                setColor(0xEB06080E.toInt())
                setStroke(px(1).coerceAtLeast(1), 0x66F5B942.toInt())
            }
            setPadding(px(20), px(18), px(20), px(18))
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = "Lip-Sync Calibration"
            textSize = 18f
            setTextColor(0xFFF8FAFC.toInt())
            typeface = soraBold
        }, LinearLayout.LayoutParams(0, -2, 1f))
        val closeBtn = TextView(this).apply {
            text = "✕"; textSize = 16f; setTextColor(0xFF94A3B8.toInt())
            isFocusable = true; isClickable = true; setPadding(px(8), px(4), px(4), px(4))
            setOnClickListener { syncDrawerDialog?.dismiss() }
        }
        header.addView(closeBtn)
        panel.addView(header)

        panel.addView(TextView(this).apply {
            text = "${titleName.ifBlank { "Now Playing" }}  ·  ${syncKey.serverKey}  ·  Track $langDisplay"
            textSize = 11.5f
            setTextColor(0xFF94A3B8.toInt())
            typeface = manrope
            maxLines = 2
            setPadding(0, px(4), 0, px(12))
        })

        val readoutBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = 14f * dp
                setColor(0xFF0E1320.toInt())
                setStroke(px(1).coerceAtLeast(1), 0x44F5B942)
            }
            setPadding(px(16), px(14), px(16), px(14))
        }
        val offsetReadout = TextView(this).apply {
            textSize = 36f
            typeface = rajdhani
            letterSpacing = 0.05f
            gravity = Gravity.CENTER
            includeFontPadding = false
        }
        val offsetCaption = TextView(this).apply {
            textSize = 11.5f
            typeface = manrope
            gravity = Gravity.CENTER
            setPadding(0, px(4), 0, 0)
        }
        readoutBox.addView(offsetReadout)
        readoutBox.addView(offsetCaption)
        panel.addView(readoutBox, LinearLayout.LayoutParams(-1, -2))

        val driftBanner = TextView(this).apply {
            text = "Repeated nudges detected — possible 23.976 vs 24.000 fps progressive drift."
            textSize = 11f
            typeface = manrope
            setTextColor(0xFFF59E0B.toInt())
            background = GradientDrawable().apply {
                cornerRadius = 10f * dp
                setColor(0x22F59E0B)
                setStroke(px(1).coerceAtLeast(1), 0x55F59E0B)
            }
            setPadding(px(10), px(7), px(10), px(7))
            visibility = View.GONE
        }
        panel.addView(driftBanner, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(10) })

        fun renderOffsetUi() {
            val offsetMs = audioSyncProcessor.getOffsetMs()
            val outputLatencyMs = AudioSyncStore.getOutputLatencyMs(this)
            offsetReadout.text = when {
                offsetMs > 0L -> "+$offsetMs ms"
                else -> "$offsetMs ms"
            }
            offsetReadout.setTextColor(if (offsetMs == 0L) 0xFF22C55E.toInt() else 0xFFF5B942.toInt())
            val frames = kotlin.math.abs(offsetMs) / (1000.0 / 24.0)
            val baseCaption = when {
                offsetMs == 0L -> "In sync · 0.0 frames @ 24 fps"
                offsetMs > 0L -> String.format(Locale.US, "Audio delayed %.1f frames @ 24 fps", frames)
                else -> String.format(Locale.US, "Audio advanced %.1f frames @ 24 fps", frames)
            }
            offsetCaption.text = if (outputLatencyMs != 0L) {
                val signedLatency = if (outputLatencyMs > 0L) "+${outputLatencyMs}ms" else "${outputLatencyMs}ms"
                "$baseCaption · incl. $signedLatency global"
            } else {
                baseCaption
            }
            offsetCaption.setTextColor(if (offsetMs == 0L) 0xFF94A3B8.toInt() else 0xFFE2E8F0.toInt())
            updateSyncPillLabel()
        }

        fun applyDelta(deltaMs: Long) {
            val next = (audioSyncProcessor.getOffsetMs() + deltaMs)
                .coerceIn(AudioSyncProcessor.MIN_OFFSET_MS, AudioSyncProcessor.MAX_OFFSET_MS)
            audioSyncProcessor.setOffsetMs(next)
            syncManuallyAdjustedKey = syncKey
            if (driftHint.recordAdjustment(deltaMs)) {
                driftBanner.visibility = View.VISIBLE
            }
            renderOffsetUi()
        }

        fun resetOffset() {
            audioSyncProcessor.setOffsetMs(0L)
            syncManuallyAdjustedKey = syncKey
            driftHint.reset()
            driftBanner.visibility = View.GONE
            renderOffsetUi()
        }

        renderOffsetUi()

        val nudgeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, px(12), 0, px(12))
        }
        fun makeNudgeButton(label: String, active: Boolean, onClick: () -> Unit) = TextView(this).apply {
            text = label
            textSize = 13f
            typeface = soraSemi
            gravity = Gravity.CENTER
            setTextColor(if (active) 0xFF06080E.toInt() else 0xFFF8FAFC.toInt())
            setPadding(px(10), px(10), px(10), px(10))
            wireDialogRowFocus(
                this,
                active = active,
                baseStroke = if (active) 0xFF00E5FF.toInt() else 0x2E38BDF8.toInt(),
                baseFill = if (active) 0xFF00E5FF.toInt() else 0xFF151C2E.toInt(),
                radiusDp = 12f,
                focusFill = if (active) 0xFF00E5FF.toInt() else 0xFF1E293B.toInt(),
                focusStroke = if (active) 0xFFFFFFFF.toInt() else 0xFF00E5FF.toInt()
            )
            setOnClickListener { onClick() }
        }
        val minusBtn = makeNudgeButton("◄ -25 ms", active = false) { applyDelta(-AudioSyncProcessor.STEP_MS) }
        val resetBtn = makeNudgeButton("0 Reset", active = false) { resetOffset() }
        val plusBtn = makeNudgeButton("+25 ms ►", active = true) { applyDelta(AudioSyncProcessor.STEP_MS) }
        nudgeRow.addView(minusBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = px(6) })
        nudgeRow.addView(resetBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = px(6) })
        nudgeRow.addView(plusBtn, LinearLayout.LayoutParams(0, -2, 1f))
        panel.addView(nudgeRow)

        val saveTitleBtn = TextView(this).apply {
            text = "✓  Save for This Title + Server + $langDisplay"
            textSize = 12.5f
            typeface = soraSemi
            gravity = Gravity.CENTER
            setTextColor(0xFF22C55E.toInt())
            setPadding(px(12), px(11), px(12), px(11))
            wireDialogRowFocus(this, active = false, baseStroke = 0x6622C55E.toInt(), baseFill = 0x1A22C55E.toInt(), radiusDp = 12f)
            setOnClickListener {
                val totalMs = audioSyncProcessor.getOffsetMs()
                val latencyMs = AudioSyncStore.getOutputLatencyMs(this@MoviePlayerActivity)
                val baseMs = AudioSyncStore.baseOffsetFromTotal(totalMs, latencyMs)
                AudioSyncStore.saveTitleOffset(this@MoviePlayerActivity, syncKey, baseMs)
                syncManuallyAdjustedKey = null
                lastResolvedSyncKey = syncKey
                val detail = if (latencyMs != 0L) " (base ${AudioSyncStore.formatBadge(baseMs)})" else ""
                Toast.makeText(this@MoviePlayerActivity, "Saved ${AudioSyncStore.formatBadge(totalMs)}$detail for $langDisplay", Toast.LENGTH_SHORT).show()
            }
        }
        panel.addView(saveTitleBtn, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = px(8) })

        val saveServerBtn = TextView(this).apply {
            text = "Save as Default for ${syncKey.serverKey} ($langDisplay)"
            textSize = 12f
            typeface = manrope
            gravity = Gravity.CENTER
            setTextColor(0xFFE2E8F0.toInt())
            setPadding(px(12), px(9), px(12), px(9))
            wireDialogRowFocus(this, active = false, baseStroke = 0x2E38BDF8.toInt(), baseFill = 0xFF0E1320.toInt(), radiusDp = 12f)
            setOnClickListener {
                val totalMs = audioSyncProcessor.getOffsetMs()
                val latencyMs = AudioSyncStore.getOutputLatencyMs(this@MoviePlayerActivity)
                val baseMs = AudioSyncStore.baseOffsetFromTotal(totalMs, latencyMs)
                AudioSyncStore.saveServerOffset(this@MoviePlayerActivity, syncKey.serverKey, syncKey.languageCode, baseMs)
                syncManuallyAdjustedKey = null
                lastResolvedSyncKey = syncKey
                Toast.makeText(this@MoviePlayerActivity, "Server default saved: ${AudioSyncStore.formatBadge(baseMs)}", Toast.LENGTH_SHORT).show()
            }
        }
        panel.addView(saveServerBtn, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = px(10) })

        panel.addView(TextView(this).apply {
            text = "D-pad ◄/► nudges ±25 ms · 0 resets · Applies to PCM / FFmpeg-decoded audio (stereo, 5.1 & 7.1)."
            textSize = 10.5f
            typeface = manrope
            setTextColor(0xFF7E92AE.toInt())
            gravity = Gravity.CENTER
        })

        val drawer = Dialog(this).apply {
            requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
            setContentView(panel)
            window?.apply {
                setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
                clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                setDimAmount(0f)
                setGravity(Gravity.END or Gravity.CENTER_VERTICAL)
                attributes = attributes.apply {
                    x = px(20)
                }
            }
            setOnKeyListener { _, keyCode, event ->
                if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                when (val action = CinemaRemoteKeyMap.map(keyCode, CinemaRemoteKeyMap.Context.SYNC_DRAWER)) {
                    is CinemaRemoteKeyMap.Action.AdjustAudioSyncMs -> {
                        applyDelta(action.deltaMs)
                        true
                    }
                    CinemaRemoteKeyMap.Action.ResetAudioSync -> {
                        resetOffset()
                        true
                    }
                    CinemaRemoteKeyMap.Action.DismissOrBack -> {
                        dismiss()
                        true
                    }
                    CinemaRemoteKeyMap.Action.TogglePlayPause -> {
                        player?.let {
                            val next = !it.playWhenReady
                            desiredPlay = next
                            it.playWhenReady = next
                        }
                        true
                    }
                    CinemaRemoteKeyMap.Action.OpenAudioMenu -> {
                        dismiss()
                        showQuickAudioMenu()
                        true
                    }
                    CinemaRemoteKeyMap.Action.ShowPlaybackDiagnostics -> {
                        dismiss()
                        showDetails()
                        true
                    }
                    else -> false
                }
            }
        }
        syncDrawerDialog = drawer
        showDialog(drawer)
        drawer.window?.setLayout(minOf(px(360), (resources.displayMetrics.widthPixels * 0.44f).toInt()), -2)
        plusBtn.post { plusBtn.requestFocus() }
    }

    private fun showTracks() {
        val owner = player ?: run { showServersPanel(); return }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = settingsPanelCard()
            setPadding(px(18), px(16), px(18), px(16))
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, px(12))
        }
        header.addView(TextView(this).apply {
            text = "Audio & Subtitles"; textSize = 18f; setTextColor(Color.WHITE)
            typeface = androidx.core.content.res.ResourcesCompat.getFont(this@MoviePlayerActivity, R.font.sora_bold)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(TextView(this).apply {
            text = "✕"; textSize = 16f; setTextColor(0xFF94A3B8.toInt())
            isFocusable = true; isClickable = true; setPadding(px(8), px(4), px(4), px(4))
            setOnClickListener { dialog?.dismiss() }
        })
        container.addView(header)

        val listBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        fun addSectionTitle(titleTxt: String) {
            listBox.addView(TextView(this).apply {
                text = titleTxt; textSize = 12f; setTextColor(0xFF94A3B8.toInt())
                typeface = androidx.core.content.res.ResourcesCompat.getFont(this@MoviePlayerActivity, R.font.sora_semibold)
                setPadding(px(4), px(6), px(4), px(6))
            })
        }
        fun addOptionRow(label: String, sub: String?, active: Boolean, onClick: () -> Unit) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(px(14), px(10), px(14), px(10))
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = px(6) }
                wireDialogRowFocus(
                    this,
                    active = active,
                    baseStroke = if (active) Accent.BRAND else 0x2CE7EDF4.toInt(),
                    baseFill = if (active) 0xFF0B1C28.toInt() else Accent.SURFACE,
                    radiusDp = 12f
                )
                setOnClickListener { dialog?.dismiss(); onClick() }
            }
            val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            left.addView(TextView(this).apply {
                text = label; textSize = 14f
                setTextColor(if (active) Accent.BRAND else Color.WHITE)
                typeface = androidx.core.content.res.ResourcesCompat.getFont(this@MoviePlayerActivity, R.font.sora_semibold)
            })
            if (!sub.isNullOrBlank()) {
                left.addView(TextView(this).apply {
                    text = sub; textSize = 11f; typeface = Typeface.MONOSPACE; setTextColor(0xFF9AA3AE.toInt())
                })
            }
            row.addView(left, LinearLayout.LayoutParams(0, -2, 1f))
            if (active) row.addView(TextView(this).apply { text = "✓"; textSize = 15f; setTextColor(Accent.BRAND) })
            listBox.addView(row)
        }

        // 1. Audio Tracks (in-stream + alternate language servers)
        addSectionTitle("AUDIO")
        val audioGroups = owner.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        var audioCount = 0
        for (group in audioGroups) {
            for (i in 0 until group.length) {
                val fmt = group.getTrackFormat(i)
                val selected = group.isTrackSelected(i)
                val label = formatVodAudioLabel(fmt, audioCount)
                val mediaGroup = group.mediaTrackGroup
                val trackIdx = i
                addOptionRow(label.substringBefore("  ·  "), label.substringAfter("  ·  ", ""), selected) {
                    if (player === owner) {
                        val langCode = fmt.language?.trim()?.lowercase(Locale.ROOT).orEmpty()
                        val trackDisplay = label.substringBefore("  ·  ")
                        val chosenPref = when {
                            langCode.startsWith("hi") || trackDisplay.contains("hindi", true) -> "hi"
                            langCode.startsWith("en") || trackDisplay.contains("english", true) -> "en"
                            langCode.isNotBlank() && langCode != "und" -> langCode
                            else -> trackDisplay.lowercase(Locale.ROOT)
                        }
                        prefs.edit().putString("preferred_audio_lang", chosenPref).apply()
                        val b = owner.trackSelectionParameters.buildUpon()
                            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                            .addOverride(TrackSelectionOverride(mediaGroup, listOf(trackIdx)))
                        when (chosenPref) {
                            "hi" -> b.setPreferredAudioLanguages("hi", "hin", "hi-IN")
                            "en" -> b.setPreferredAudioLanguages("en", "eng")
                            else -> if (langCode.isNotBlank() && langCode != "und") b.setPreferredAudioLanguage(langCode)
                        }
                        owner.trackSelectionParameters = b.build()
                        applyPersistedSyncOffset(chosenPref)
                    }
                }
                audioCount++
            }
        }
        addSectionTitle("LIP-SYNC")
        addOptionRow("Lip-Sync Calibration", AudioSyncStore.formatBadge(audioSyncProcessor.getOffsetMs()), audioSyncProcessor.getOffsetMs() != 0L) {
            showAudioSyncDrawer()
        }
        val langHintRx = Regex("(?i)(hindi|tamil|telugu|english|multi|dual|original|french|arabic|spanish|dub)")
        val langServers = (ogCache + sources + OgNative.cached(title))
            .filter { (it.language.isNotBlank() || langHintRx.containsMatchIn(it.scraperName)) && !downSourceIdentities.contains(it.identity) }
            .distinctBy { it.identity }
        for (src in langServers) {
            val active = currentSource?.identity == src.identity
            val sName = src.scraperName.removePrefix("VidEmbed · ").ifBlank { src.provider.label }
            val langTitle = src.language.ifBlank { sName }
            addOptionRow("$langTitle (Server)", "$sName  ·  ${src.quality.ifBlank { "Auto" }}", active) {
                if (!active) {
                    desiredPlay = true
                    pinnedOg = src.provider == FrostProvider.OG
                    begin(src.provider, src)
                }
            }
        }
        if (audioCount == 0 && langServers.isEmpty()) {
            addOptionRow("Default Audio", currentAudioDisplay(), true) {}
        }

        // 2. Subtitles
        addSectionTitle("SUBTITLES")
        val textGroups = owner.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
        val anySubSelected = textGroups.any { g -> (0 until g.length).any { g.isTrackSelected(it) } }
        val subsDisabled = owner.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT) || !anySubSelected
        addOptionRow("Off", null, subsDisabled) {
            if (player === owner) {
                owner.trackSelectionParameters = owner.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                    .build()
            }
        }
        var subIdx = 0
        for (group in textGroups) {
            for (i in 0 until group.length) {
                val fmt = group.getTrackFormat(i)
                val selected = !subsDisabled && group.isTrackSelected(i)
                val subLabel = listOfNotNull(
                    fmt.label?.takeIf { it.isNotBlank() },
                    fmt.language?.takeIf { it.isNotBlank() }?.uppercase(Locale.ROOT)
                ).distinct().joinToString(" · ").ifBlank { "Subtitle ${subIdx + 1}" }
                val mediaGroup = group.mediaTrackGroup
                val trackIdx = i
                addOptionRow(subLabel, null, selected) {
                    if (player === owner) {
                        owner.trackSelectionParameters = owner.trackSelectionParameters.buildUpon()
                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                            .addOverride(TrackSelectionOverride(mediaGroup, listOf(trackIdx)))
                            .build()
                    }
                }
                subIdx++
            }
        }

        container.addView(makeFocusableScroll(listBox), LinearLayout.LayoutParams(-1, minOf(px(420), (resources.displayMetrics.heightPixels * 0.62f).toInt())))
        val tracksDialog = Dialog(this)
        tracksDialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        tracksDialog.setContentView(container)
        tracksDialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        showDialog(tracksDialog)
        focusFirstInteractive(listBox)
    }
    private fun startDownloadCurrent() {
        val all = (listOfNotNull(currentSource) + ogCache + sources).distinctBy { it.identity }
        // DownloadManager stores single media files reliably; prefer a direct progressive MP4/MKV source
        // (e.g. VidRift Orion or StreamFlix) over adaptive DASH/HLS playlists when available.
        val src = all.firstOrNull { it.format == VodFormat.MP4 } ?: all.firstOrNull()
        if (src == null) {
            Toast.makeText(this, "Wait for stream to load before downloading.", Toast.LENGTH_SHORT).show()
            return
        }
        val entry = VodDownloads.enqueue(this, titleName.ifBlank { "Video" }, title, "", src)
        if (entry != null) {
            Toast.makeText(this, "Downloading ${entry.name} (${src.quality.ifBlank { src.format.name }})", Toast.LENGTH_LONG).show()
        } else {
            Toast.makeText(this, "Download manager unavailable on this device.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showDetails() {
        val text = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 13f; typeface = Typeface.MONOSPACE
            setPadding(px(18), px(12), px(18), px(12))
            text = "${AppBuildInfo.label(this@MoviePlayerActivity)}\nTG Frost · native Media3 VOD\nAndroid ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT}\n" +
                "${Build.MANUFACTURER.take(40)} ${Build.MODEL.take(48)} · ${Build.SUPPORTED_ABIS.firstOrNull().orEmpty()}\n" +
                "App process: ${if (android.os.Process.is64Bit()) "64-bit" else "32-bit"}\n" +
                "TMDB ${title.id} · ${title.type} · S${title.season} E${title.episode}\n" +
                "TV reported codec-limit fallback: $television\n" +
                "No Gecko, live offsets or Jio authentication is used.\n" +
                (if (OgNative.lastReport().isNotBlank()) "\nOG servers:\n${OgNative.lastReport()}\n" else "") +
                "\n${diagnostics.report()}"
        }
        showDialog(AlertDialog.Builder(this).setTitle("Movie playback details")
            .setView(ScrollView(this).apply { addView(text) }).setPositiveButton("Close", null).create())
    }
    private fun showDialog(value: Dialog) {
        dialog?.dismiss(); dialog = value
        value.setOnDismissListener {
            if (dialog === value) dialog = null
            if (syncDrawerDialog === value) syncDrawerDialog = null
        }
        value.show()
        value.window?.setLayout((resources.displayMetrics.widthPixels * 0.88f).toInt(), -2)
    }

    private fun fail(reason: String) {
        captureProgress(); generation++; lookup?.cancel(true); resolver.cancel(); releasePlayer()
        failed = true; startupAt = 0; attemptAt = 0; bufferingAt = 0
        message("$reason\n${diagnostics.summary()}\nChoose Change source to try another stream, or Retry to reload.")
        view.hideController()
        setOverlayVisible(true)
        sourcesButton.requestFocus()
    }
    private var snifferWebView: android.webkit.WebView? = null

    @android.annotation.SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    private fun sniffAutoEmbedIntoNative(
        embedUrl: String,
        serverId: String,
        label: String,
        lang: String,
        quality: String,
        autoPlay: Boolean
    ) {
        val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        var captured = false
        ui.post {
            if (!foreground || isDestroyed) return@post
            val contentRoot = findViewById<android.view.ViewGroup>(android.R.id.content)
            runCatching {
                snifferWebView?.let { old -> (old.parent as? android.view.ViewGroup)?.removeView(old); old.destroy() }
            }
            lateinit var wv: android.webkit.WebView

            fun deliverUrl(rawUrl: String, hdrsInput: Map<String, String>? = null, foundLang: String = lang, foundQual: String = quality) {
                val u = rawUrl.trim()
                val lower = u.lowercase()
                if (!lower.startsWith("http://") && !lower.startsWith("https://")) return
                if (lower.endsWith(".ts") || lower.endsWith(".m4s") || lower.contains(".vtt") ||
                    lower.endsWith(".js") || lower.endsWith(".css") || lower.endsWith(".png") || lower.endsWith(".jpg")
                ) return
                if (captured) return
                captured = true
                val hdrs = hdrsInput?.toMutableMap() ?: mutableMapOf()
                hdrs.putIfAbsent("User-Agent", ua)
                hdrs.putIfAbsent("Referer", embedUrl)
                hdrs.putIfAbsent("Origin", AutoEmbedClient.PLAYER_SITE)
                val fmt = if (lower.contains(".mp4") && !lower.contains(".m3u8")) VodFormat.MP4 else VodFormat.HLS
                val src = FrostSource(
                    provider = FrostProvider.OG,
                    identity = "${serverId}_${u.hashCode()}",
                    url = u,
                    format = fmt,
                    quality = foundQual.ifBlank { "Auto" },
                    language = foundLang.ifBlank { lang },
                    hevc = false,
                    headers = hdrs,
                    subtitles = emptyList(),
                    credentialOrigin = AutoEmbedClient.PLAYER_SITE,
                    scraperName = label
                )
                ui.post {
                    if (!this@MoviePlayerActivity.foreground || isDestroyed) return@post
                    ogCache = (listOf(src) + ogCache).distinctBy { it.identity }
                    runCatching {
                        (wv.parent as? android.view.ViewGroup)?.removeView(wv)
                        wv.destroy()
                    }
                    if (snifferWebView === wv) snifferWebView = null
                    if (autoPlay) begin(FrostProvider.OG, src)
                }
            }

            val hookJs = """
                (function() {
                    if (window.__aktvHooked) return;
                    window.__aktvHooked = true;
                    function scanText(txt) {
                        if (!txt || typeof txt !== 'string') return;
                        try {
                            var j = JSON.parse(txt);
                            var direct = j && (j.url || j.file || j.src || j.stream || j.source || (j.data && j.data.url));
                            if (typeof direct === 'string' && direct.indexOf('http') === 0) {
                                window.AktvSniffer.onStream(direct, (j.lang || j.language || '') + '', (j.quality || '') + '');
                                return;
                            }
                            var arr = j && (j.sources || j.streams || j.playlist || (j.data && j.data.sources));
                            if (Array.isArray(arr)) {
                                for (var i = 0; i < arr.length; i++) {
                                    var it = arr[i];
                                    var u = (it && (it.url || it.file || it.src || it.stream)) || '';
                                    if (u.indexOf('http') === 0) {
                                        window.AktvSniffer.onStream(u, (it.label || it.lang || it.language || '') + '', (it.quality || '') + '');
                                        return;
                                    }
                                }
                            }
                        } catch(e) {}
                        var m = txt.match(/https?:\/\/[^\s"'<>\\]+?\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?/i);
                        if (m && m[0]) window.AktvSniffer.onStream(m[0], '', '');
                    }
                    var origFetch = window.fetch;
                    if (origFetch) {
                        window.fetch = function() {
                            return origFetch.apply(this, arguments).then(function(resp) {
                                try {
                                    var c = resp.clone();
                                    c.text().then(scanText).catch(function(){});
                                } catch(e) {}
                                return resp;
                            });
                        };
                    }
                    var origOpen = XMLHttpRequest.prototype.open;
                    XMLHttpRequest.prototype.open = function() {
                        this.addEventListener('load', function() {
                            try { scanText(this.responseText); } catch(e) {}
                        });
                        return origOpen.apply(this, arguments);
                    };
                    var autoClicks = 0;
                    setInterval(function() {
                        try {
                            var v = document.querySelector('video');
                            if (v && (v.currentSrc || v.src)) {
                                var s = v.currentSrc || v.src;
                                if (s.indexOf('http') === 0) window.AktvSniffer.onStream(s, '', '');
                            } else if (autoClicks < 20) {
                                autoClicks++;
                                var btn = document.querySelector('button[aria-label*="play" i], button[class*="play" i], .vjs-big-play-button, [data-testid*="play" i]');
                                if (btn && typeof btn.click === 'function') btn.click();
                            }
                        } catch(e) {}
                    }, 900);
                })();
            """.trimIndent()

            wv = android.webkit.WebView(this).apply {
                alpha = 0.01f
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    mediaPlaybackRequiresUserGesture = false
                    mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                    userAgentString = ua
                }
                addJavascriptInterface(object {
                    @android.webkit.JavascriptInterface
                    fun onStream(url: String, sLang: String, sQual: String) {
                        deliverUrl(url, null, sLang.ifBlank { lang }, sQual.ifBlank { quality })
                    }
                }, "AktvSniffer")
                webViewClient = object : android.webkit.WebViewClient() {
                    override fun onPageStarted(view: android.webkit.WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                        view?.evaluateJavascript(hookJs, null)
                    }
                    override fun onPageFinished(view: android.webkit.WebView?, url: String?) {
                        view?.evaluateJavascript(hookJs, null)
                    }
                    override fun shouldInterceptRequest(
                        view: android.webkit.WebView?,
                        request: android.webkit.WebResourceRequest?
                    ): android.webkit.WebResourceResponse? {
                        val u = request?.url?.toString().orEmpty()
                        val lower = u.lowercase()
                        val isMedia = (lower.contains(".m3u8") || lower.contains(".mp4") || lower.contains("/hls/") ||
                            lower.contains("master.txt") || lower.contains("hakunaymatata.com"))
                        if (isMedia) {
                            deliverUrl(u, request?.requestHeaders)
                        }
                        return super.shouldInterceptRequest(view, request)
                    }
                }
            }
            snifferWebView = wv
            contentRoot?.addView(wv, FrameLayout.LayoutParams(1, 1))
            wv.loadUrl(embedUrl)
            ui.postDelayed({
                if (!captured && snifferWebView === wv) {
                    runCatching {
                        (wv.parent as? android.view.ViewGroup)?.removeView(wv)
                        wv.destroy()
                    }
                    snifferWebView = null
                    downSourceIdentities += serverId
                    if (autoPlay && foreground && !isDestroyed) {
                        spinner.visibility = View.GONE
                        Toast.makeText(this, "$label did not return a playable stream.", Toast.LENGTH_SHORT).show()
                    }
                }
            }, 26_000L)
        }
    }

    private fun releasePlayer() {
        runCatching { spatialAudio.detach() }
        surfaceWait?.let { (holder, callback) -> runCatching { holder.removeCallback(callback) } }; surfaceWait = null
        val old = player; player = null
        if (::view.isInitialized) view.player = null
        runCatching { old?.release() }
        lastResolvedSyncKey = null
        syncManuallyAdjustedKey = null
        frame = false; frameAt = 0L; framePosition = 0L; sourceConfirmed = false; attemptAt = 0; bufferingAt = 0
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!initialized) return super.dispatchKeyEvent(event)
        // Dialogs own Back/DPAD while open; otherwise Back on a TV remote closes the whole player.
        if (dialog?.isShowing == true) return super.dispatchKeyEvent(event)
        if (VodPlayerRemoteKeyPolicy.focusedActionOwns(event.keyCode, actionHasFocus()))
            return super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_BACK -> { finish(); return true }
                KeyEvent.KEYCODE_MENU -> { showStreamSettings(); return true }
                KeyEvent.KEYCODE_INFO -> { showDetails(); return true }
                KeyEvent.KEYCODE_MEDIA_AUDIO_TRACK -> { showQuickAudioMenu(); return true }
                KeyEvent.KEYCODE_MEDIA_PLAY -> { desiredPlay = true; player?.play(); return true }
                KeyEvent.KEYCODE_MEDIA_PAUSE -> { desiredPlay = false; player?.pause(); return true }
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE -> {
                    player?.let {
                        val next = !it.playWhenReady
                        desiredPlay = next
                        it.playWhenReady = next
                    }
                    view.showController(); return true
                }
                KeyEvent.KEYCODE_MEDIA_NEXT -> { if (title.isSeries) nextEpisode(); return true }
                KeyEvent.KEYCODE_MEDIA_REWIND -> { player?.seekBack(); view.showController(); return true }
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { player?.seekForward(); view.showController(); return true }
                // Netflix transport: left/right always steps ∓10s, whether the controller is up or not,
                // so seeking never means climbing to the ±10s buttons. A focused action button or an
                // open dialog still owns the keys via the guards above; up/down still moves focus.
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (player == null || !frame) {
                        setOverlayVisible(true)
                        if (::sourcesButton.isInitialized) sourcesButton.requestFocus()
                        return true
                    }
                    if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) player?.seekBack() else player?.seekForward()
                    view.showController(); return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    if (player == null && ::sourcesButton.isInitialized) {
                        showServersPanel()
                        return true
                    }
                    val focusedId = currentFocus?.id ?: View.NO_ID
                    val onExoSub = focusedId == androidx.media3.ui.R.id.exo_subtitle ||
                        focusedId == androidx.media3.ui.R.id.exo_settings ||
                        focusedId == androidx.media3.ui.R.id.exo_fullscreen
                    if (!onExoSub) {
                        player?.let {
                            val next = !it.playWhenReady
                            desiredPlay = next
                            it.playWhenReady = next
                        }
                        view.showController()
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun hideSystemUi() = ImmersiveUi.hide(window)
    override fun onWindowFocusChanged(hasFocus: Boolean) { super.onWindowFocusChanged(hasFocus); if (hasFocus) hideSystemUi() }
    override fun onSaveInstanceState(out: Bundle) {
        if (initialized) {
            captureProgress()
            out.putInt("season", title.season); out.putInt("episode", title.episode)
            out.putInt("runtime", expectedRuntimeMinutes); out.putBoolean("pinned_og", pinnedOg)
            out.putLong("position", lastPosition); out.putBoolean("play", desiredPlay); out.putString("provider", provider.id)
        }
        super.onSaveInstanceState(out)
    }
    override fun finish() {
        // Detach the SurfaceView before revealing the detail screen, including on older TV firmware.
        if (initialized) {
            captureProgress(); foreground = false; generation++
            cancelActivePrecheck()
            lookup?.cancel(true); runtimeLookup?.cancel(true); runtimeLookup = null; resolver.cancel(); runCatching { dialog?.dismiss() }; releasePlayer()
            runCatching { snifferWebView?.destroy() }; snifferWebView = null
            ui.removeCallbacksAndMessages(null)
        }
        super.finish()
        overridePendingTransition(0, 0)
    }
    override fun onStop() {
        foreground = false; generation++
        cancelActivePrecheck()
        if (initialized) captureProgress()
        lookup?.cancel(true); episodeLookup?.cancel(true); runtimeLookup?.cancel(true); runtimeLookup = null
        episodesLoading = false; resolver.cancel()
        runCatching { dialog?.dismiss() }; releasePlayer(); ui.removeCallbacksAndMessages(null)
        super.onStop()
    }
    override fun onDestroy() { runCatching { dialog?.dismiss() }; dialog = null; syncDrawerDialog = null; cancelActivePrecheck(); resolver.cancel(); io.shutdownNow(); ui.removeCallbacksAndMessages(null); super.onDestroy() }
}
