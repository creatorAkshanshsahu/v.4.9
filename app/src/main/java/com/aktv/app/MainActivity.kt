package com.aktv.app

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Bundle
import android.os.Build
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.TypefaceSpan
import android.view.*
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AlertDialog
import androidx.core.content.res.ResourcesCompat
import androidx.media3.common.*
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.drm.*
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.media3.ui.TrackSelectionDialogBuilder
import coil.dispose
import androidx.recyclerview.widget.*
import java.lang.ref.WeakReference
import java.util.Locale
import coil.load
import coil.imageLoader
import coil.request.ImageRequest
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future

open class VH(v: View) : RecyclerView.ViewHolder(v)

/** The TG TV API answered with a non-2xx status. */
class ApiException(val code: Int) : IOException("HTTP $code")

class MainActivity : AppCompatActivity() {
    /** V1 = live TV, v2 = the 24/7 catalogue. [key] is unique across both, so favourites and glow colours never collide. */
    data class Channel(
        val id: String, val name: String, val category: String, val logo: String,
        val v2: Boolean = false, val jio: Boolean = false,
        // Pinned channels are played from the playlist only; no other provider is ever tried.
        val pinned: Boolean = false,
        // The site's own player page for this channel (the Sony section's slugs). When the playlist has
        // no stream for the tile, this page plays it inside the app instead of leaving the tile silent.
        val page: String? = null,
        // A Stalker portal channel: [cmd] is the handle the portal trades for a playable URL on every
        // tune. It has no site provider, no playlist entry and no guide.
        val portal: Boolean = false,
        val cmd: String = "",
        // Which Stalker portal issued this channel: 0 = maxTV (the default), 1 = Fusion (the
        // viewer's own subscription, entered in Portal Settings and never shipped in the APK).
        val portalId: Int = 0,
        // A plain M3U playlist channel: [stream] is the address the playlist itself lists, so a tune needs
        // neither a provider lookup nor a portal handshake, and there is no guide to ask for.
        // The playlist's own declarations for the entry travel along: its channel number (for the TG
        // metadata fallback), player hints and DRM endpoint.
        val m3u: Boolean = false,
        val stream: String = "",
        val tvg: String = "",
        val ua: String = "",
        val cookie: String = "",
        val licenseType: String = "",
        val licenseKey: String = "",
        // A StarShare / Xtream Codes live channel: resolved locally to MPEG-TS + HLS candidate streams.
        val xtream: Boolean = false
    ) {
        // Accurate broadcast quality badge derived from raw naming without changing constructor ABI.
        @Transient var qualityTag: String = ""
        @Transient var sonySports: Boolean = false
        @Transient var subtitleHint: String = ""
        @Transient var directStreams: List<TgStream> = emptyList()
        @Volatile @Transient var sourceLabel: String = ""
        @Transient var cachedLogo: String? = null
        @Transient var cachedFallbackLogo: String? = null
        val key: String get() = when {
            v2 -> "v2:$id"; jio -> "jio:$id"; portal -> if (portalId == 1) "st2:$id" else "st:$id"; xtream -> "xt:$id"; sonySports -> "ss:$id"; m3u -> "m3u:$id"; else -> id
        }
        /** A channel the playlist does not carry at all: only its own page can play it. */
        val pageOnly: Boolean get() = page != null && !jio && !v2 && !xtream && !sonySports
    }
    sealed class Tile {
        data class Ch(val c: Channel) : Tile()
        data class Mv(val m: Movies.Title) : Tile()
        data class Action(val label: String, val active: Boolean = false, val onClick: () -> Unit) : Tile()
        object Hint : Tile()
        /** Loading placeholder: a breathing poster card until the shelf arrives. */
        object Skeleton : Tile()
    }
    class Row(val title: String, var tiles: List<Tile>, val landscape: Boolean = false)

    // movie, series & OG Elfura shelves (filled the first time the tab opens)
    private val vodRows = arrayOf(listOf<Row>(), listOf<Row>()); private val vodLoading = booleanArrayOf(false, false)   // [0] Movies, [1] Series
    private val vodError = arrayOfNulls<String>(2)
    private var ogRows = listOf<Row>()
    private var ogLoading = false
    private var ogError: String? = null
    @Volatile private var homeRecRows = listOf<Row>()
    @Volatile private var movieRecRows = listOf<Row>()
    @Volatile private var seriesRecRows = listOf<Row>()
    @Volatile private var recSignature = ""
    @Volatile private var recLoading = false
    private val RECENT = "Recently watched"; private val CONTINUE = "Continue watching"
    private lateinit var heroBackdrop: ImageView; private lateinit var heroPreview: View; private lateinit var previewPv: PlayerView
    private var previewPlayer: ExoPlayer? = null; private var previewToken = 0
    private var trailerWebView: android.webkit.WebView? = null
    private var trailerMuted = false
    private var trailerActive = false
    private var trailerLoading = false
    private var trailerPending = false
    private var trailerLoadingUntilMs = 0L
    private var activeTrailerTitleKey = ""
    private var activeTrailerKey = ""
    private var trailerBufferStallTarget: Movies.Title? = null
    private val trailerBufferWatchdog = Runnable {
        val stalled = trailerBufferStallTarget ?: return@Runnable
        trailerBufferStallTarget = null
        if (isFinishing || isDestroyed || heroCollapsed || searchShown || layer.visibility == View.VISIBLE) return@Runnable
        if ((heroTile as? Tile.Mv)?.m?.let { titleIdentity(it) == titleIdentity(stalled) } != true) return@Runnable
        android.util.Log.w("AktvTrailer", "bufferStallWatchdog fired title=${stalled.name} -> next hero")
        stopPreview(destroyWebView = true)
        advanceHeroFromTrailer(stalled)
    }
    private val trailerFallbackPolicy = TrailerFallbackPolicy()
    private val voiceSearchLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val spoken = VoiceSearchHelper.extractBestQuery(result.data)
            if (!spoken.isNullOrBlank()) {
                applyVoiceSearchQuery(spoken)
            } else {
                Toast.makeText(this, VoiceSearchHelper.emptyResultMessage(), Toast.LENGTH_SHORT).show()
            }
        }
    }
    private var previewJob: Future<*>? = null
    private var previewStall: Runnable? = null
    private val previewIo = Executors.newSingleThreadExecutor { r -> Thread(r, "aktv-hero-preview").apply { isDaemon = true } }
    private val previewUrlCache = object : LinkedHashMap<String, FrostSource?>(24, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FrostSource?>): Boolean = size > 24
    }
    // ➜ CHANNEL UPDATE LINKS: the app re-reads both lists from here every launch
    private val SITE = TgServers.SITE
    private val BASE = "$SITE/api/public/channels"            // V1 live TV
    private val BASE_V2 = "$SITE/api/public/v2/channels"      // V2 24/7
    private val GUIDE = "$SITE/api/public/guide"              // programme details (V1)
    // TG TV: updated livetvbytg endpoint.
    private val PLAYLIST_URL = "https://livetvbytg.lovable.app/api/public/playlist.m3u"
    private val UA = "Mozilla/5.0 (Linux; Android 9; TV) AppleWebKit/537.36 Chrome/110 Safari/537.36"
    private val io = Executors.newFixedThreadPool(6) { r -> Thread(r, "aktv-io").apply { isDaemon = true } }

    /**
     * Work queued for a pool this activity may already have shut down must never reach the crash handler.
     *
     * A delayed callback - the JioTV retry, a prefetch, an update check - can be posted from a
     * `runOnUiThread` block that was queued *before* `onDestroy` cleared the handler: it then arrives after
     * the pools are gone and `execute` throws `RejectedExecutionException` on the main thread. On a
     * television that is "the app closed by itself, right after opening".
     */
    private fun submit(service: java.util.concurrent.ExecutorService, block: () -> Unit) {
        if (isFinishing || isDestroyed) return
        try {
            service.execute(block)
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // The run is over; the work was optional.
        }
    }
    private val prefs by lazy { getSharedPreferences("aktv", Context.MODE_PRIVATE) }
    private val dp by lazy { resources.displayMetrics.density }
    /** True while the startup-failure screen owns the window: nothing else may touch a view it did not build. */
    private var crashScreen = false
    private var launchInteraction = false
    private var castReceiver: CastReceiver? = null
    private val CRASH_MARK = "Crash ·"
    private val ui = Handler(Looper.getMainLooper())
    private val fRegular by lazy { ResourcesCompat.getFont(this, R.font.sora_regular) ?: Typeface.DEFAULT }
    private val fSemi by lazy { ResourcesCompat.getFont(this, R.font.sora_semibold) ?: Typeface.DEFAULT_BOLD }
    private val fBold by lazy { ResourcesCompat.getFont(this, R.font.sora_bold) ?: Typeface.DEFAULT_BOLD }

    private var all = listOf<Channel>(); private var allV2 = listOf<Channel>(); private var allJio = listOf<Channel>(); private var shown = listOf<Channel>()
    private var jioFeaturedCached = listOf<Channel>()
    private var jioCategoryRowsCached = listOf<Row>()
    // O(1) key->Channel lookup index rebuilt whenever a channel list changes (eliminates O(N*M) UI thread scans).
    @Volatile private var channelIndex: Map<String, Channel> = emptyMap()
    // Aggregated Indian Sports (NO English / foreign feeds), sorted cleanly across all loaded providers.
    private var indianSportsAllCached = listOf<Channel>()
    private var indianSportsRowsCached = listOf<Row>()
    private val indianSportsRunning = java.util.concurrent.atomic.AtomicBoolean(false)
    private val indianSportsPending = java.util.concurrent.atomic.AtomicBoolean(false)
    private var lastIndianSportsSig: List<String> = emptyList()
    private var lastCaptionPruneMs = 0L
    private var lastVodDlNotifyMs = 0L
    private var auroraViewCached: AuroraView? = null
    // Right-side visual spotlight card inside the hero for JioTV, maxTV, Fusion, StarShare, Sports & ZEE5.
    private var heroChannelSpotlight: FrameLayout? = null
    private var heroChannelSpotlightLogo: ImageView? = null
    private var heroChannelSpotlightMono: TextView? = null
    private var heroChannelSpotlightProvider: TextView? = null
    private var heroChannelSpotlightMeta: TextView? = null
    private var heroChannelCarouselItems: List<Channel> = emptyList()
    private val heroChannelCarouselCards = mutableListOf<View>()
    // Tracks which view set currently owns R.id.heroCarouselStrip ("movie" vs "channel") to prevent stale cards after tab switches.
    private var heroCarouselMode: String = ""
    @Volatile private var providerListsSnapshot: List<Pair<String, List<Channel>>> = emptyList()
    private val vodDownloadListener: (Boolean) -> Unit = { force ->
        if (!isFinishing && !isDestroyed && vodTab) {
            val now = SystemClock.uptimeMillis()
            if (force || now - lastVodDlNotifyMs >= 1_200L) {
                lastVodDlNotifyMs = now
                scheduleRefreshRowsKeepFocus(requestFocus = false, delayMs = if (force) 120L else 350L)
            }
        }
    }
    // maxTV: the Stalker portal playlist. Pre-cached on disk and sliced off the UI thread.
    private var allPortal = listOf<Channel>(); private var portalLoaded = false; private var portalInFlight = false; private var portalRetried = false
    private var portalGenreRetried = false; private var portalGenreToken = 0
    private var portalFilterMode = XtreamClient.FILTER_ENGLISH_HINDI
    private var portalVisibleCached = listOf<Channel>()
    private var portalFeaturedCached = listOf<Channel>()
    private var portalCategoryRowsCached = listOf<Row>()
    private var portalMsg = "Loading maxTV playlist…"; private var portalGenres = mapOf<String, String>()
    // Fusion: the viewer's own Stalker portal. Same shape as maxTV, separate lists, so a tune,
    // favourite or recent can never mix the two subscriptions up.
    private var allPortal2 = listOf<Channel>(); private var portal2Loaded = false; private var portal2InFlight = false; private var portal2Retried = false
    private var portal2GenreRetried = false; private var portal2GenreToken = 0
    private var portal2VisibleCached = listOf<Channel>()
    private var portal2FeaturedCached = listOf<Channel>()
    private var portal2RowsCached = listOf<Row>()
    private var portal2Msg = ""; private var portal2Genres = mapOf<String, String>()
    private var portalDialog: AlertDialog? = null
    private val portalIo = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "aktv-portal-io").apply { isDaemon = true }
    }
    // TG TV: a plain M3U playlist with a section of its own, fetched the first time that tab opens.
    private var allPlaylist = listOf<Channel>(); private var playlistLoaded = false; private var playlistInFlight = false
    private var playlistMsg = "Loading TG TV channels…"
    // Sony & Sports (tab = 11): SonyLIV (sliv3.json) + Allinone Sports3 (Sports_data.json) native streams.
    private var allSonySports = listOf<Channel>()
    private var sonySportsLoaded = false
    private var sonySportsInFlight = false
    private var sonySportsMsg = "Loading SonyLIV & Live Sports…"
    // ZEE5 (tab = 12): allinonereborn2.online/z5 ClearKey DASH channels, played via the Sony & Sports native path.
    private var allZee5 = listOf<Channel>()
    private var zee5Loaded = false
    private var zee5InFlight = false
    private var zee5Msg = "Loading ZEE5…"
    // StarShare / Xtream Codes IPTV section (tab = 9): credentials live privately in aktv_xtream prefs.
    // Filtered channel lists & category rows are prebuilt on background threads so UI-thread tab switches take <1ms.
    private val xtreamPrefs by lazy { getSharedPreferences("aktv_xtream", Context.MODE_PRIVATE) }
    private var allXtream = listOf<Channel>()
    private var xtreamVisibleCached = listOf<Channel>()
    private var xtreamFeaturedCached = listOf<Channel>()
    private var xtreamLiveRowsCached = listOf<Row>()
    private var xtreamVodRows = listOf<Row>()
    private var xtreamSeriesRows = listOf<Row>()
    private var xtreamVodMap = mapOf<Int, XtreamVodItem>()
    private var xtreamSeriesMap = mapOf<Int, XtreamSeriesItem>()
    private var xtreamMode = 0 // 0 = Live TV, 1 = Movies (VOD), 2 = Series
    private var xtreamFilterMode = XtreamClient.FILTER_INDIAN_HINDI
    private var xtreamLiveLoaded = false; private var xtreamVodLoaded = false; private var xtreamSeriesLoaded = false
    private var xtreamInFlight = false
    private var xtreamPromptedThisRun = false
    private var xtreamMsg = ""
    private var xtreamAuthInfo: XtreamAuthInfo? = null
    private var xtreamDialog: AlertDialog? = null
    /** The site's second list (its "tata" playlist): its own section, played by the same native resolver. */
    private var tataJio = listOf<Channel>()
    private var tataMsg = "Loading TATA channels…"
    /** The channel whose page player was opened by the fallback, so a retry never bounces into it twice. */
    private var pageFallbackFor: String? = null
    private var v1CatalogLoaded = false; private var v2CatalogLoaded = false; private var jioCatalogLoaded = false
    private var jioInFlight = false
    /** The section gets one silent retry before it is allowed to say it failed. */
    private var jioRetried = false
    /** The second list has its own loader and its own retry. */
    private var tataLoaded = false
    private var rows = listOf<Row>()
    private var adapterRows = listOf<Row>()
    private var pendingAdapterCommit: Pair<List<Row>, (() -> Unit)?>? = null
    private var coalescedRefreshFocus = false
    private val coalescedRefreshRunnable = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            if (rowsView.isComputingLayout || rowsView.scrollState != RecyclerView.SCROLL_STATE_IDLE) {
                ui.postDelayed(this, 180)
                return
            }
            val req = coalescedRefreshFocus
            coalescedRefreshFocus = false
            refreshRowsKeepFocus(requestFocus = req)
        }
    }
    private val applyPendingAdapterCommitRunnable = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            if (rowsView.isComputingLayout) {
                ui.post(this)
                return
            }
            val pending = pendingAdapterCommit ?: return
            pendingAdapterCommit = null
            adapterRows = pending.first
            inner.clear()
            rowAdapter.notifyDataSetChanged()
            pending.second?.invoke()
        }
    }
    private val inner = HashMap<Int, TileAdapter>()
    /** Bound channel captions by channel key; weak so a recycled tile never leaks through the guide. */
    private val captionLive = HashMap<String, MutableList<WeakReference<TextView>>>()
    private var captionLoopStarted = false
    private var heroPulse: ObjectAnimator? = null
    private var trendingTitles = emptyList<Movies.Title>(); private var trendingLoading = false; private var trendingFailed = false
    private var favs = setOf<String>(); private var heroTile: Tile? = null
    private val accents = ConcurrentHashMap<String, Int>()
    private var tab = 0; private var current = -1
    private val spatialAudio by lazy { SpatialAudioEngine(this) }
    private var player: ExoPlayer? = null
    private var lastRefresh = 0L; private var v1Msg = "Loading channels…"; private var jioMsg = "Loading JioTV channels…"

    // Only the native player owns live TV playback. Resolve jobs are cancelled/guarded when zapping.
    private var playToken = 0
    private var resolveJob: Future<*>? = null
    private val playbackIo = Executors.newFixedThreadPool(2)
    private val sourceWarmupGate = LiveSourceWarmupGate()
    private var pendingWarmupChannel: Channel? = null
    private var sourceWarmupRunning = false
    private val sourceWarmupRunnable = Runnable { runSourceWarmup() }
    private var nativeSources = emptyList<TgStream>()
    private var serverIdx = 0
    private var nativeProviders = listOf(LiveProvider.TG)
    private var nextNativeProvider = 1
    private var nativePassFresh = false
    private var currentNativeProvider = LiveProvider.JJTV
    private var requestedNativeProvider: Pair<String, LiveProvider>? = null
    private val providerWindow = NativeProviderWindow()
    private val decoderRetries = NativeDecoderRetries()
    private val authRecovery = PlaybackAuthRecovery()
    private val freshCredentialProviders = HashSet<LiveProvider>()
    private val recovery = PlaybackRecovery()
    /** maxTV / Fusion / StarShare: reconnect to the same subscription when its play token expires mid-watch. */
    private val relink = SubscriptionRelink()
    /** True once the current tune has shown a picture (or confirmed audio); gates [relink]. */
    private var subscriptionPlayed = false
    /** The portal session that issued the playing link; its watchdog keeps that link alive. */
    @Volatile private var tunePortal: StalkerPortal? = null
    private val portalWatchdog = object : Runnable {
        override fun run() {
            val portal = tunePortal ?: return
            if (!playbackActive || layer.visibility != View.VISIBLE) return
            playbackIo.submit { runCatching { portal.watchdog() } }
            ui.postDelayed(this, StalkerPortal.WATCHDOG_INTERVAL_MS)
        }
    }
    /** A tune walks its candidates in order and never replays one: the tried-set only grows. */
    private val chainTried = mutableSetOf<String>()
    /** The channel the viewer tapped, kept while its portal twins play so it can go last. */
    private var tuneOrigin: Channel? = null
    private var portalFirstGen = 0
    private val portalFirstWaitMs = 10_000L
    // A transient refusal gets two paced, fresh-metadata retries inside the existing 60 s budget.
    private var refusalRetryCount = 0
    private var okLong = false
    private var renderedFrame = false
    private var streamReachedStable = false
    private val television get() = NativePlaybackPolicy.isTelevision(this)

    /**
     * The previous run ended by itself, so this one starts with the expensive, optional things off: no
     * entrance animation, no hero previews, no browser engine, no background prefetch. The app has to be
     * usable after a crash, not repeat it.
     */
    private val safeMode by lazy { runCatching { CrashLog.report(this) != null }.getOrDefault(false) }
    private var compatiblePlayback = false
    private var playbackActive = false
    /** A channel is on screen or being resolved, so Back closes the player instead of the app. */
    private var playerSession = false
    private val startupBudget = PlaybackStartupBudget()
    private var playbackHealth: PlaybackHealth? = null
    private val channelPlaybackResults = LinkedHashMap<String, ChannelPlaybackResult>()
    private var healthScanActive = false
    private var healthScanComplete = false
    private var healthScanChannels = emptyList<Channel>()
    private var healthScanIndex = -1
    private var healthScanOriginalShown = emptyList<Channel>()
    private var healthScanOriginalCurrentKey: String? = null
    private var healthScanOriginalShownCat = ""
    private var healthScanAudioStartedAt = 0L
    private var healthScanAudioStartPosition = 0L
    private val healthScanTimeout = Runnable { onHealthScanTimeout() }
    private val healthScanAdvance = Runnable { advanceHealthScan() }
    private var surfaceWait: Pair<SurfaceHolder, SurfaceHolder.Callback>? = null
    private var diagnostics = PlaybackDiagnostics()
    private var activeAttempt: PlaybackDiagnostics.Attempt? = null
    private var diagnosticsDialog: AlertDialog? = null
    private var sourceMenu: AlertDialog? = null
    private var diagnosticsText: TextView? = null
    private val drmProbeIo = Executors.newSingleThreadExecutor()
    private var drmProbeRunning = false
    private var drmProbeStatus = "ClearKey self-test: not run (MENU > Playback details > Check DRM)."
    private val appVersion by lazy { packageManager.getPackageInfo(packageName, 0).versionName ?: "unknown" }
    // In-app update (GitHub release). One check and one download at a time, never blocking playback.
    private var updateChecking = false
    /** How often a running app asks GitHub again. The check itself keeps a 20-minute floor. */
    private val updateTicker = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            // This fires a few seconds after launch: a throw here closed the app at start.
            runCatching { checkForUpdates(interactive = false) }
                .onFailure { CrashLog.record(this@MainActivity, it, "update ticker") }
            ui.postDelayed(this, UPDATE_TICK_MS)
        }
    }
    private var updateNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private var updateDownloading = false
    private var pendingUpdate: UpdateRelease? = null
    // HD smoothness: picture size is capped to what this box can decode, and lowered by itself if frames start dropping
    private var trackSel: androidx.media3.exoplayer.trackselection.DefaultTrackSelector? = null
    private var silenceHintedFor: ExoPlayer? = null
    private var picture: NativePictureController? = null
    private val lowEnd by lazy {
        (getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).isLowRamDevice || android.os.Build.SUPPORTED_64_BIT_ABIS.isEmpty()
    }
    private val constrainedDevice by lazy {
        lowEnd || NativePlaybackPolicy.isConstrainedTv(this) || StreamrApp.isMemoryConstrained(this)
    }
    private fun startCap(): Int {
        val ch = shown.getOrNull(current)
        val saved = if (ch != null) prefs.getInt("q_${ch.key}", 0) else 0
        val ceiling = if (lowEnd || television) 720 else 1080
        return if (saved > 0) minOf(saved, ceiling) else ceiling
    }
    private fun stablePicture(ch: Channel?): Boolean = ch != null && prefs.getBoolean("stable_picture_${ch.key}",
        (television && !ch.v2 && ch.id == "1108") || prefs.getInt("q_${ch.key}", 0) > 0)

    private lateinit var rowsView: RecyclerView; private lateinit var status: TextView
    private lateinit var layer: View; private lateinit var pv: PlayerView; private lateinit var spinner: ProgressBar
    private lateinit var segLive: TextView; private lateinit var segJio: TextView; private lateinit var segPortal: TextView
    private lateinit var segSites: TextView; private lateinit var segSeries: TextView
    private lateinit var segStar: TextView; private lateinit var segFusion: TextView
    // TV top bar: Live TV, JioTV, maxTV, Fusion, Movies (with OG), Series, StarShare
    /** Visible sections in top-bar order. Internal tab ids are unchanged, so the screen code below is untouched. */
    private val tabIds = intArrayOf(0, 2, 6, 10, 3, 4, 9)
    private var phoneTabIds = intArrayOf(0, 2, 6, 10, 3, 4, 9)
    private fun posOf(tabId: Int) = tabIds.indexOf(if (tabId == 8) 3 else tabId).takeIf { it >= 0 } ?: 0
    private val segs by lazy { listOf(segLive, segJio, segPortal, segFusion, segSites, segSeries, segStar) }
    private lateinit var phoneSegs: List<TextView>; private lateinit var phoneSearchBtn: TextView
    /** Tiles bound before this instant play the staggered entrance (set when the shelves are rebuilt). */
    private var entranceUntil = 0L
    private val segBgs by lazy { List(segs.size) { Ui.pill(dp, Color.TRANSPARENT, 18f) } }
    private val phoneSegBgs by lazy { List(phoneSegs.size + 1) { Ui.pill(dp, Color.TRANSPARENT, 18f) } }
    private var lastRowsFocus: View? = null
    private val compact by lazy { resources.configuration.screenHeightDp < 420 }
    private lateinit var searchBtn: TextView; private lateinit var intro: AkIntroView
    private lateinit var heroText: View; private lateinit var heroDot: View; private lateinit var heroBadge: TextView
    private lateinit var heroTitle: TextView; private lateinit var heroSubheading: TextView; private lateinit var heroChips: LinearLayout; private lateinit var heroTagline: View
    private lateinit var heroCard2: View; private lateinit var hero2Backdrop: ImageView
    private lateinit var hero2Badge: TextView; private lateinit var hero2Title: TextView; private lateinit var hero2Play: TextView
    private lateinit var heroPlayLabel: TextView
    private lateinit var flixChips: LinearLayout
    private lateinit var flixBellBadge: View
    private lateinit var flixSortBtn: ImageView; private lateinit var flixFilterBtn: ImageView
    private var hero2Tile: Tile? = null; private var hero2Key = ""
    private var flixChip: FlixChip? = null; private var flixTabName = "Live TV"
    private var flixSort = FlixView.SORT_DEFAULT
    private var flixFilter = false
    private var aboutDialog: AlertDialog? = null
    private lateinit var heroOrb: View; private lateinit var heroLogo: ImageView; private lateinit var heroMono: TextView
    private lateinit var heroProg: TextView; private lateinit var heroProgress: ProgressBar
    private lateinit var heroDesc: TextView; private lateinit var heroNext: TextView
    private val orbBg by lazy { GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(0xFF191013.toInt(), 0xFF1D1712.toInt(), 0xFF0D0C0A.toInt())) }
    private lateinit var infoCard: View; private lateinit var infoLogo: ImageView; private lateinit var infoName: TextView
    private lateinit var infoCat: TextView; private lateinit var playerScrim: View; private lateinit var playerClock: View
    private lateinit var playerTopBar: View; private lateinit var playerTopTitle: TextView
    private lateinit var playerHud: TextView
    private lateinit var infoMono: TextView; private lateinit var infoNow: TextView; private lateinit var infoProgress: ProgressBar
    private lateinit var infoProgressRow: View; private lateinit var infoStart: TextView; private lateinit var infoEnd: TextView
    private lateinit var infoDesc: TextView; private lateinit var infoScheduleNext: TextView; private lateinit var infoNext: TextView
    private lateinit var infoActions: View; private lateinit var infoSourceAction: TextView; private lateinit var infoAudioAction: TextView; private lateinit var infoAtmosAction: TextView; private lateinit var infoQualityAction: TextView; private lateinit var infoMuteAction: TextView; private lateinit var infoAspectAction: TextView; private lateinit var infoRetryAction: TextView
    private lateinit var infoGuideAction: TextView
    private var playerMuted = false
    private lateinit var playStatus: TextView; private var currentGuideNow: Programme? = null
    private var currentGuideData: Guide? = null
    private lateinit var programmeGuidePanel: ViewGroup; private lateinit var programmeGuideScrim: View
    private lateinit var programmeGuideClose: TextView; private lateinit var programmeGuideChannel: TextView
    private lateinit var programmeGuideStatus: TextView; private lateinit var programmeGuideEntries: LinearLayout
    private lateinit var programmeGuideCredit: TextView; private var programmeGuideShown = false
    private var programmeGuideCurrentChannel: String? = null
    // channel guide
    private val FAV = "Favorites"
    private lateinit var home: ViewGroup; private var homeFocusMode = 0; private var lastHomeFocus: View? = null
    private lateinit var guide: ViewGroup; private lateinit var guideScrim: View; private lateinit var guideDivider: View
    // The site's right-hand channel pane: always on screen while a channel plays, not a drawer.
    private lateinit var catList: RecyclerView; private lateinit var chList: RecyclerView
    private lateinit var chCol: View; private lateinit var chHeader: TextView; private lateinit var channelSearch: EditText
    private var guideShown = false; private var shownCat = ""
    private val guideWaiters = HashMap<String, MutableList<(Guide?) -> Unit>>()
    private var guideCats = listOf<String>(); private var catCounts = mapOf<String, Int>()
    private var guideCat = ""; private var guideChannels = listOf<Channel>(); private var categoryChannels = listOf<Channel>()
    // search
    private lateinit var searchLayer: View; private lateinit var searchQuery: TextView; private lateinit var searchKeys: LinearLayout
    private lateinit var searchResults: RecyclerView; private lateinit var searchCount: TextView; private lateinit var searchEmpty: TextView
    private var searchShown = false; private val searchBuf = StringBuilder(); private var results = listOf<Channel>()

    override fun onCreate(b: Bundle?) {
        // Installed before anything else, the framework's own setup included: a run that dies while starting
        // must leave a note, or the next launch has nothing to tell the viewer.
        runCatching { CrashLog.install(this) }
        try {
            super.onCreate(b)
        } catch (t: Throwable) {
            // A broken theme or window is still a start crash; it must be readable, not a closed app.
            runCatching { CrashLog.record(this, t) }
            runCatching { showCrashScreen(noteFor("super.onCreate", t)) }
            return
        }
        // A crash loop must not be silent. A stack left by the last run goes on screen *before* any work that
        // could die again — a television has no log, and "it closes by itself" is not a diagnosis.
        val previousCrash = runCatching { CrashLog.report(this) }.getOrNull()
        val dyingAtLaunch = runCatching { CrashLog.launchStreak(this) >= 3 }.getOrDefault(false)
        if (previousCrash != null && (previousCrash.contains(CRASH_MARK) || dyingAtLaunch)) {
            runCatching { showCrashScreen(previousCrash) }.onFailure { finish() }
            return
        }
        runCatching { CrashLog.beginSession(this) }
        VodDownloads.addListener(vodDownloadListener)
        try {
            startUp()
        } catch (t: Throwable) {
            // Anything thrown while building the shelf becomes a readable screen instead of a closed app.
            runCatching { CrashLog.record(this, t) }
            runCatching { showCrashScreen(noteFor("onCreate", t)) }.onFailure { finish() }
        }
        handleIncomingSearchIntent(intent)
    }

    private fun noteFor(where: String, error: Throwable) =
        "Crash · $where · ${Thread.currentThread().name}\n" + android.util.Log.getStackTraceString(error)

    private fun startUp() {
        // A resolver that cannot be built is a channel list that stays empty, not an app that closes.
        runCatching { TgServers.init(applicationContext) }
        // Old releases remembered web/backup engines and guessed HTTP profiles. Do not carry those forward.
        if (!prefs.getBoolean("native_only_v2", false)) {
            val edit = prefs.edit()
            prefs.all.keys.filter { it.startsWith("eng_") || it.startsWith("p_") }.forEach { edit.remove(it) }
            edit.putBoolean("native_only_v2", true).apply()
        }
        setContentView(R.layout.activity_main)
        loadChannelPlaybackResults()
        rowsView = findViewById(R.id.rows); status = findViewById(R.id.status)
        layer = findViewById(R.id.playerLayer); pv = findViewById(R.id.playerView); spinner = findViewById(R.id.spinner)
        segLive = findViewById(R.id.segLive); segJio = findViewById(R.id.segJio); segPortal = findViewById(R.id.segPortal)
        segFusion = findViewById(R.id.segFusion)
        segSites = findViewById(R.id.segSites); segSeries = findViewById(R.id.segSeries)
        segStar = findViewById(R.id.segStar)
        searchBtn = findViewById(R.id.searchBtn)
        xtreamFilterMode = xtreamPrefs.getInt("filter_mode", XtreamClient.FILTER_INDIAN_HINDI)
        portalFilterMode = prefs.getInt("portal_filter_mode_v2", XtreamClient.FILTER_ENGLISH_HINDI)
        restoreWorkingMaxTvDefaultsIfNeeded()
        findViewById<View>(R.id.navProfile)?.apply {
            isClickable = true; isFocusable = true
            setOnClickListener { showAboutSheet() }
            setOnFocusChangeListener { v, f -> focusAnim(v, f) }
        }
        val basePhoneSegs = listOf<TextView>(
            findViewById(R.id.phoneLive),
            findViewById(R.id.phoneJio),
            findViewById(R.id.phonePortal),
            findViewById(R.id.phoneFusion),
            findViewById(R.id.phoneMovies),
            findViewById(R.id.phoneSeries),
            findViewById(R.id.phoneStar)
        ).toMutableList()
        phoneSearchBtn = findViewById(R.id.phoneSearch)
        findViewById<View>(R.id.phoneBrand)?.apply {
            isClickable = true
            setOnClickListener { showAboutSheet() }
        }
        (basePhoneSegs.lastOrNull()?.parent as? LinearLayout)?.let { strip ->
            val template = basePhoneSegs.last()
            fun extraPhonePill(label: String) = TextView(this).apply {
                id = View.generateViewId()
                text = label
                textSize = 12f
                typeface = template.typeface
                gravity = template.gravity
                isFocusable = true
                isClickable = true
                setPadding(template.paddingLeft, template.paddingTop, template.paddingRight, template.paddingBottom)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    template.layoutParams?.height ?: LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = (6 * dp).toInt()
                }
            }
            val sonyPill = extraPhonePill("Sony & Sports")
            val zee5Pill = extraPhonePill("ZEE5")
            val myListPill = extraPhonePill("My List")
            val searchIdx = strip.indexOfChild(phoneSearchBtn)
            for (extra in listOf(sonyPill, zee5Pill, myListPill)) {
                val idx = strip.indexOfChild(phoneSearchBtn)
                if (idx >= 0) strip.addView(extra, idx) else strip.addView(extra)
                basePhoneSegs += extra
            }
            phoneTabIds = intArrayOf(0, 2, 6, 10, 3, 4, 9, 11, 12, 8)
        }
        phoneSegs = basePhoneSegs
        heroText = findViewById(R.id.heroText); heroDot = findViewById(R.id.heroDot); heroBadge = findViewById(R.id.heroBadge)
        heroTitle = findViewById(R.id.heroTitle); heroSubheading = findViewById(R.id.heroSubheading)
        heroChips = findViewById(R.id.heroChips); heroTagline = findViewById(R.id.heroTagline)
        heroOrb = findViewById(R.id.heroOrb); heroLogo = findViewById(R.id.heroLogo); heroMono = findViewById(R.id.heroMono)
        heroProg = findViewById(R.id.heroProg); heroProgress = findViewById(R.id.heroProgress)
        heroDesc = findViewById(R.id.heroDesc); heroNext = findViewById(R.id.heroNext)
        heroCard2 = findViewById(R.id.heroCard2); hero2Backdrop = findViewById(R.id.hero2Backdrop)
        hero2Badge = findViewById(R.id.hero2Badge); hero2Title = findViewById(R.id.hero2Title); hero2Play = findViewById(R.id.hero2Play)
        heroPlayLabel = findViewById(R.id.heroPlayLabel)
        flixChips = findViewById(R.id.flixChips)
        flixBellBadge = findViewById(R.id.flixBellBadge)
        flixSortBtn = findViewById(R.id.flixSortBtn); flixFilterBtn = findViewById(R.id.flixFilterBtn)
        findViewById<TextView>(R.id.flixUserSub).text = "v$appVersion"
        infoCard = findViewById(R.id.infoCard); infoLogo = findViewById(R.id.infoLogo); infoName = findViewById(R.id.infoName)
        infoCat = findViewById(R.id.infoCat); playerScrim = findViewById(R.id.playerScrim); playerClock = findViewById(R.id.playerClock)
        playerTopBar = findViewById(R.id.playerTopBar); playerTopTitle = findViewById(R.id.playerTopTitle)
        playerHud = findViewById(R.id.playerHud)
        findViewById<View>(R.id.playerBack).apply {
            setOnClickListener { closePlayer() }
            setOnFocusChangeListener { v, focused -> v.animate().scaleX(if (focused) 1.08f else 1f).scaleY(if (focused) 1.08f else 1f).setDuration(160).start() }
        }
        infoMono = findViewById(R.id.infoMono); infoNow = findViewById(R.id.infoNow); infoProgress = findViewById(R.id.infoProgress)
        infoProgressRow = findViewById(R.id.infoProgressRow); infoStart = findViewById(R.id.infoStart); infoEnd = findViewById(R.id.infoEnd)
        infoDesc = findViewById(R.id.infoDesc); infoScheduleNext = findViewById(R.id.infoScheduleNext)
        infoNext = findViewById(R.id.infoNext); playStatus = findViewById(R.id.playStatus); infoActions = findViewById(R.id.infoActions)
        infoSourceAction = findViewById(R.id.infoSourceAction); infoAudioAction = findViewById(R.id.infoAudioAction); infoAtmosAction = findViewById(R.id.infoAtmosAction); infoQualityAction = findViewById(R.id.infoQualityAction); infoMuteAction = findViewById(R.id.infoMuteAction); infoAspectAction = findViewById(R.id.infoAspectAction); infoRetryAction = findViewById(R.id.infoRetryAction)
        infoGuideAction = findViewById(R.id.infoGuideAction)
        infoSourceAction.setOnClickListener { showNativeSourceMenu() }
        infoAudioAction.setOnClickListener { showAudioMenu() }
        infoAtmosAction.text = if (spatialAudio.enabled) "ATMOS: ON" else "ATMOS: OFF"
        infoAtmosAction.setOnClickListener {
            spatialAudio.enabled = !spatialAudio.enabled
            infoAtmosAction.text = if (spatialAudio.enabled) "ATMOS: ON" else "ATMOS: OFF"
            if (::infoCard.isInitialized && infoCard.alpha > 0.1f) showInfo()
            Toast.makeText(this, spatialAudio.statusLabel(player), Toast.LENGTH_SHORT).show()
        }
        infoQualityAction.setOnClickListener { showPictureMenu() }
        updateMuteActionLabel()
        infoMuteAction.setOnClickListener {
            playerMuted = !playerMuted
            player?.volume = if (playerMuted) 0f else 1f
            updateMuteActionLabel()
            if (infoActions.visibility == View.VISIBLE && !healthScanActive) {
                ui.removeCallbacks(hideInfo)
                ui.postDelayed(hideInfo, 8000)
            }
            Toast.makeText(this, if (playerMuted) "Sound muted" else "Sound on", Toast.LENGTH_SHORT).show()
        }
        infoAspectAction.text = channelAspectShortLabel()
        infoAspectAction.setOnClickListener {
            cycleChannelAspect()
            if (infoActions.visibility == View.VISIBLE && !healthScanActive) {
                ui.removeCallbacks(hideInfo)
                ui.postDelayed(hideInfo, 8000)
            }
        }
        infoRetryAction.setOnClickListener { reloadStream() }
        infoGuideAction.setOnClickListener { showProgrammeGuide() }
        // Liquid-glass player controls: frosted ink at rest, STREAMR aurora + white rim on focus, springy lift.
        listOf(infoGuideAction, infoSourceAction, infoAudioAction, infoAtmosAction, infoQualityAction, infoMuteAction, infoAspectAction, infoRetryAction).forEach { action ->
            action.background = getDrawable(R.drawable.player_action)
            action.setTextColor(getColorStateList(R.color.player_action_text))
            action.setOnFocusChangeListener { v, focused ->
                (v as? TextView)?.setTextColor(if (focused) 0xFF08080C.toInt() else Accent.TEXT)
                v.animate().scaleX(if (focused) 1.06f else 1f).scaleY(if (focused) 1.06f else 1f).setDuration(120).start()
                if (focused && infoActions.visibility == View.VISIBLE && !healthScanActive) {
                    ui.removeCallbacks(hideInfo)
                    ui.postDelayed(hideInfo, 8000)
                }
            }
        }
        // Aura Cinema Live TV Now-Playing dock: smoked obsidian glass + champagne-bronze-coral progress bar.
        infoCard.background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = 22f * dp
            setColor(0xD9111115.toInt())
            setStroke((1 * dp).toInt().coerceAtLeast(1), 0x38F5D69B)
        }
        infoProgress.progressDrawable = android.graphics.drawable.ClipDrawable(
            android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Accent.BRAND, Accent.BRAND_DEEP, Accent.VIOLET)
            ).apply {
                cornerRadius = 100f * dp
            },
            Gravity.START,
            android.graphics.drawable.ClipDrawable.HORIZONTAL
        )
        infoProgress.background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = 100f * dp
            setColor(0x2EFFFFFF)
        }
        infoProgress.progressTintList = null; infoProgress.progressBackgroundTintList = null
        pv.setOnClickListener {
            if (guideShown || programmeGuideShown || healthScanActive) return@setOnClickListener
            if (infoCard.alpha > 0.5f) hideInfo.run() else showInfo()
        }
        programmeGuidePanel = findViewById(R.id.programmeGuidePanel)
        programmeGuideScrim = findViewById(R.id.programmeGuideScrim)
        programmeGuideClose = findViewById(R.id.programmeGuideClose)
        programmeGuideChannel = findViewById(R.id.programmeGuideChannel)
        programmeGuideStatus = findViewById(R.id.programmeGuideStatus)
        programmeGuideEntries = findViewById(R.id.programmeGuideEntries)
        programmeGuideCredit = findViewById(R.id.programmeGuideCredit)
        programmeGuideClose.setOnClickListener { closeProgrammeGuide() }
        programmeGuideScrim.setOnClickListener { closeProgrammeGuide() }
        val scheduleWidth = minOf(440f * dp, (resources.displayMetrics.widthPixels - 32f * dp).coerceAtLeast(280f * dp)).toInt()
        (programmeGuidePanel.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.width = scheduleWidth; lp.gravity = Gravity.END; lp.setMargins((16 * dp).toInt(), (16 * dp).toInt(), (16 * dp).toInt(), (16 * dp).toInt())
            programmeGuidePanel.layoutParams = lp
        }

        // Phones have no MENU/OK remote keys: make the visible source/status lines actionable.
        infoNext.setOnClickListener { if (!guideShown) showNativeSourceMenu() }
        playStatus.setOnClickListener { showPlaybackDetails() }
        searchLayer = findViewById(R.id.searchLayer); searchQuery = findViewById(R.id.searchQuery); searchKeys = findViewById(R.id.searchKeys)
        searchResults = findViewById(R.id.searchResults); searchCount = findViewById(R.id.searchCount); searchEmpty = findViewById(R.id.searchEmpty)
        intro = findViewById(R.id.splash)
        heroBackdrop = findViewById(R.id.heroBackdrop); heroPreview = findViewById(R.id.heroPreview); previewPv = findViewById(R.id.heroPreviewPv)

        // Use selective translucent panels, not blur/backdrop filters; this stays cheap on 32-bit TVs.
        auroraViewCached = findViewById<AuroraView>(R.id.aurora)?.also {
            if (constrainedDevice) {
                it.paused = true
                it.animate = false
                it.visibility = View.GONE
            }
        }
        if (constrainedDevice) {
            // Avoid software blur mask on every hero redraw while video plays behind heroTitle.
            heroTitle.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
            // Keep recycled view + Glide bitmap footprint lean on 2 GB 32-bit TVs.
            tilePool.setMaxRecycledViews(0, 12)
            tilePool.setMaxRecycledViews(1, 14)
            tilePool.setMaxRecycledViews(3, 8)
            tilePool.setMaxRecycledViews(4, 4)
            tilePool.setMaxRecycledViews(5, 4)
        }
        layoutHero()
        segs.forEachIndexed { i, tv -> tv.background = segBgs[i] }
        heroOrb.background = orbBg
        // Clean JioHotstar directional scrim (left + bottom + top dissolve into #070709).
        findViewById<View>(R.id.heroTreatment)?.background = getDrawable(R.drawable.jio_hero_scrim)
        infoCard.background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = 18f * dp
            setColor(0xDC0D0F14.toInt())
            setStroke((1 * dp).toInt().coerceAtLeast(1), 0x2EFFFFFF)
        }
        infoCard.elevation = 0f
        playerScrim.background = getDrawable(R.drawable.scrim_player)
        findViewById<TextView>(R.id.playerLive)?.apply {
            setCompoundDrawablesRelativeWithIntrinsicBounds(PulseDotDrawable(dp, Accent.ABYSS, 8f), null, null, null)
            compoundDrawablePadding = (4 * dp).toInt()
        }
        findViewById<View>(R.id.infoLogoBox).background = GlassKit.card(dp, 16f).apply { shine = false }
        val playerDock = findViewById<View>(R.id.playerInfoDock)
        val phoneWidth = resources.configuration.screenWidthDp < 600
        val dockLp = playerDock.layoutParams as FrameLayout.LayoutParams
        if (phoneWidth) {
            val margin = (16 * dp).toInt()
            dockLp.width = (resources.displayMetrics.widthPixels - 2 * margin).coerceAtLeast(1)
            dockLp.setMargins(margin, 0, margin, margin); dockLp.marginStart = margin; dockLp.marginEnd = margin
            playerDock.layoutParams = dockLp
            val card = infoCard as LinearLayout
            card.orientation = LinearLayout.VERTICAL; card.minimumWidth = 0
            card.setPadding((14 * dp).toInt(), (12 * dp).toInt(), (14 * dp).toInt(), (12 * dp).toInt())
            (card.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                lp.width = LinearLayout.LayoutParams.MATCH_PARENT; lp.height = LinearLayout.LayoutParams.WRAP_CONTENT; lp.weight = 0f
                card.layoutParams = lp
            }
            findViewById<View>(R.id.infoLogoBox).visibility = View.GONE
            (card.getChildAt(1).layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                lp.marginStart = 0; lp.width = LinearLayout.LayoutParams.MATCH_PARENT; lp.weight = 0f
                card.getChildAt(1).layoutParams = lp
            }
            infoName.maxWidth = dockLp.width - (28 * dp).toInt()
            listOf(infoGuideAction, infoSourceAction, infoAudioAction, infoAtmosAction, infoQualityAction, infoMuteAction, infoAspectAction, infoRetryAction).forEach { action ->
                action.textSize = 9f; action.setPadding((8 * dp).toInt(), 0, (8 * dp).toInt(), 0)
                (action.layoutParams as? LinearLayout.LayoutParams)?.let { lp -> lp.marginEnd = (4 * dp).toInt(); action.layoutParams = lp }
            }
        } else {
            dockLp.width = (resources.displayMetrics.widthPixels * 0.84f).toInt()
            dockLp.setMargins((40 * dp).toInt(), 0, 0, (28 * dp).toInt())
            dockLp.marginStart = (40 * dp).toInt(); dockLp.marginEnd = 0
            playerDock.layoutParams = dockLp
            findViewById<View>(R.id.infoHint).visibility = View.GONE
        }
        findViewById<TextView>(R.id.infoHint).text = SpannableStringBuilder().apply {
            key(this, "▶", "All channels"); append("     ")
            key(this, "GUIDE", "Schedule"); append("     "); key(this, "Hold OK", "Reload"); append("     ")
            key(this, "◀", "Next server"); append("     "); key(this, "Back", "Exit")
        }
        val track = ColorStateList.valueOf(Color.argb(46, 255, 255, 255))
        heroProgress.progressBackgroundTintList = track; infoProgress.progressBackgroundTintList = track
        // Programme progress reads as a lacquered crimson bar, not the old mint.
        val played = ColorStateList.valueOf(Accent.BRAND)
        heroProgress.progressTintList = played; infoProgress.progressTintList = played
        // The live programme bar is a segmented neon strip (its own gradient, so no tint).
        infoProgress.progressDrawable = SegmentedBarDrawable(dp)
        infoProgress.progressTintList = null; infoProgress.progressBackgroundTintList = null

        // search pill in the top bar
        searchBtn.background = searchBg
        searchBtn.setOnFocusChangeListener { _, _ -> styleSegs() }
        searchBtn.setOnClickListener { openSearch() }
        findViewById<TextView>(R.id.searchVoiceBtn)?.apply {
            setOnClickListener { launchVoiceSearch() }
            setOnFocusChangeListener { v, f -> focusAnim(v, f) }
        }
        findViewById<ImageView>(R.id.mobileSearchVoice)?.apply {
            setOnClickListener { launchVoiceSearch() }
            setOnFocusChangeListener { v, f -> focusAnim(v, f) }
        }
        // Flix home: bell removed per UX polish; updates available inside About/Profile sheet.
        findViewById<View>(R.id.flixBellBox)?.visibility = View.GONE
        findViewById<View>(R.id.flixBell)?.visibility = View.GONE
        val heroClip = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, 20f * dp)
            }
        }
        findViewById<View>(R.id.heroMedia)?.apply {
            clipToOutline = false
            setOnFocusChangeListener { v, f -> focusAnim(v, f) }
            setOnClickListener { heroTile?.let { performHeroPrimary(it) } }
        }
        heroCard2.apply {
            outlineProvider = heroClip; clipToOutline = true
            setOnFocusChangeListener { v, f -> focusAnim(v, f) }
            setOnClickListener { hero2Tile?.let { performHeroPrimary(it) } }
        }
        flixSortBtn.apply {
            setOnClickListener {
                flixSort = when (flixSort) { FlixView.SORT_DEFAULT -> FlixView.SORT_AZ; FlixView.SORT_AZ -> FlixView.SORT_RATING; else -> FlixView.SORT_DEFAULT }
                styleFlixView(); refreshRowsKeepFocus(requestFocus = false)
            }
            setOnFocusChangeListener { v, f -> focusAnim(v, f) }
        }
        flixFilterBtn.apply {
            setOnClickListener {
                flixFilter = !flixFilter
                styleFlixView(); refreshRowsKeepFocus(requestFocus = false)
            }
            setOnFocusChangeListener { v, f -> focusAnim(v, f) }
        }
        phoneSegs.forEachIndexed { i, tv ->
            tv.background = phoneSegBgs[i]
            tv.setOnClickListener { switchTab(phoneTabIds[i]) }
            tv.setOnFocusChangeListener { _, _ -> styleSegs() }
        }
        phoneSearchBtn.background = phoneSegBgs[phoneSegs.size]
        phoneSearchBtn.setOnClickListener { openSearch() }
        phoneSearchBtn.setOnFocusChangeListener { _, _ -> styleSegs() }
        setupLumaTvChrome()

        home = findViewById(R.id.home); homeFocusMode = home.descendantFocusability
        guide = findViewById(R.id.guide); guideScrim = findViewById(R.id.guideScrim); guideDivider = findViewById(R.id.guideDivider)
        catList = findViewById(R.id.catList); chList = findViewById(R.id.chList)
        chCol = findViewById(R.id.chCol); chHeader = findViewById(R.id.chHeader); channelSearch = findViewById(R.id.channelSearch)
        guide.background = GlassKit.panel(dp, 28f, density = 0.26f)
        guide.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        listOf(catList to catAdapter, chList to chAdapter).forEach { (rv, ad) ->
            rv.layoutManager = LinearLayoutManager(this); rv.adapter = ad; rv.itemAnimator = null
            rv.overScrollMode = View.OVER_SCROLL_NEVER
        }
        searchResults.layoutManager = LinearLayoutManager(this); searchResults.adapter = searchAdapter
        searchResults.itemAnimator = null; searchResults.overScrollMode = View.OVER_SCROLL_NEVER
        searchQuery.background = getDrawable(R.drawable.search_field)
        buildKeys(); renderQuery()

        favs = prefs.getStringSet("favs", emptySet())!!.toSet()
        rowsView.layoutManager = SnapLayoutManager(this, RecyclerView.VERTICAL); rowsView.adapter = rowAdapter
        rowsView.itemAnimator = null; rowsView.setItemViewCacheSize(if (constrainedDevice) 2 else 3)
        (rowsView.layoutManager as LinearLayoutManager).initialPrefetchItemCount = 2
        rowsView.overScrollMode = View.OVER_SCROLL_NEVER
        rowsView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                val idle = newState == RecyclerView.SCROLL_STATE_IDLE
                (auroraViewCached ?: findViewById<AuroraView>(R.id.aurora)?.also { auroraViewCached = it })?.animate = false
                if (!idle) {
                    // Eliminate scroll jank: pause hero trailer/EPG/warmup background churn while flinging shelves
                    stopPreview(destroyWebView = false)
                    ui.removeCallbacks(heroGuideRunnable)
                    ui.removeCallbacks(sourceWarmupRunnable)
                } else {
                    if (BuildConfig.MOBILE) {
                        val firstPos = (recyclerView.layoutManager as? LinearLayoutManager)?.findFirstVisibleItemPosition() ?: 0
                        if (firstPos >= 1 && !heroCollapsed) {
                            scheduleHeroCollapsed(true)
                        } else if (!recyclerView.canScrollVertically(-1) && heroCollapsed) {
                            scheduleHeroCollapsed(false)
                        }
                    }
                    if (vodTab && !heroCollapsed && (!constrainedDevice || !filmCardHoldsHero())) {
                        (heroTile as? Tile.Mv)?.m?.let { scheduleMoviePreview(it) }
                    }
                }
            }
        })
        rowsView.viewTreeObserver.addOnGlobalFocusChangeListener { old, new ->
            dimRows()
            if (new != null && isInside(new, rowsView)) {
                lastRowsFocus = new
                // Defer hero collapse until scrolling settles so mid-scroll layout jumps never occur
                val pos = rowsView.findContainingItemView(new)?.let { rowsView.getChildAdapterPosition(it) } ?: 0
                scheduleHeroCollapsed(pos >= 1)
            }
            val ni = segs.indexOfFirst { it === new }
            if (ni >= 0) {
                // tabs open only on OK now: moving across the bar no longer switches tab, so walking right from
                // Movies past Series to the search button still searches Movies (each section keeps its own search)
                val fromSeg = segs.any { it === old } || old === searchBtn
                if (!fromSeg && tabIds[ni] != tab) segs[posOf(tab)].post { if (segs[ni].isFocused) segs[posOf(tab)].requestFocus() }   // focus fell onto the bar by accident
            }
        }
        channelSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val q = s?.toString()?.trim().orEmpty()
                guideChannels = if (q.isEmpty()) categoryChannels else categoryChannels.filter {
                    it.name.contains(q, ignoreCase = true) || it.category.contains(q, ignoreCase = true)
                }
                chHeader.text = "$guideCat  ${guideChannels.size}"
                chAdapter.notifyDataSetChanged()
                chList.scrollToPosition(0)
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        segs.forEachIndexed { i, tv ->
            tv.setOnClickListener { switchTab(tabIds[i]) }
            tv.setOnFocusChangeListener { _, _ -> styleSegs() }
        }
        // One guarded setup: a failure here leaves a usable app with a message, not a closed one.
        runCatching {
            layoutHero(); styleSegs(); fillHero(null); loadChannels()
            run {
                // Warm disk-cached StarShare & maxTV playlists completely off the UI thread so cold boot is instant
                // and clicking StarShare or maxTV never runs regex filtering on the UI thread.
                submit(io) {
                    runCatching {
                        val starAcc = xtreamAccount()
                        if (starAcc.isConfigured) {
                            val cached = XtreamClient.loadLiveCache(xtreamCacheDir(), starAcc.cacheKey)
                            if (cached.isNotEmpty()) {
                                val mapped = cached.map { ch ->
                                    Channel(
                                        id = ch.streamId,
                                        name = ChannelBranding.cleanChannelName(ch.name, ch.categoryName),
                                        category = ChannelBranding.cleanCategory(ch.categoryName, ch.name),
                                        logo = ChannelBranding.resolveLogo(ch.logo, ch.streamId, ch.name),
                                        xtream = true
                                    ).apply { qualityTag = ChannelBranding.qualityDesignation(ch.name, ch.categoryName) }
                                }
                                val slice = computeChannelSlice(mapped, xtreamFilterMode, maxPerRow = 100)
                                seedAccents(slice.second)
                                runOnUiThread {
                                    if (!isFinishing && !isDestroyed && allXtream.isEmpty()) {
                                        allXtream = mapped
                                        xtreamVisibleCached = slice.first
                                        xtreamFeaturedCached = slice.second
                                        xtreamLiveRowsCached = slice.third
                                        rebuildChannelIndexAsync()
                                        if (tab == 9) refreshRows() else if (tab == 0) scheduleRefreshRowsKeepFocus(delayMs = 280L)
                                    }
                                }
                            }
                        }
                    }
                    runCatching {
                        val pAcc = stalkerAccount()
                        val (cachedList, cachedGenres) = StalkerProtocol.loadCache(portalCacheDir(), pAcc.cacheKey)
                        if (cachedList.isNotEmpty()) {
                            val mapped = mapStalkerChannels(pAcc, cachedList, cachedGenres)
                            val slice = computePortalSlice(mapped, portalFilterMode, maxPerRow = 100)
                            seedAccents(slice.second)
                            runOnUiThread {
                                if (!isFinishing && !isDestroyed && allPortal.isEmpty()) {
                                    allPortal = mapped
                                    portalGenres = cachedGenres
                                    portalVisibleCached = slice.first
                                    portalFeaturedCached = slice.second
                                    portalCategoryRowsCached = slice.third
                                    rebuildChannelIndexAsync()
                                    if (tab == 6) refreshRows() else if (tab == 0) scheduleRefreshRowsKeepFocus(delayMs = 280L)
                                }
                            }
                        }
                    }
                    runCatching {
                        val cachedJio = TgServers.cachedJioCatalogue()
                        if (cachedJio.isNotEmpty()) {
                            val channels = cachedJio.filter { PortalLanguages.keepsJio(it) }.map { e ->
                                Channel(e.id, e.name, e.category.ifBlank { "Other" }, e.logo, v2 = false, jio = true)
                            }
                            if (channels.isNotEmpty()) runOnUiThread {
                                if (!isFinishing && !isDestroyed && allJio.isEmpty()) applyJio(channels, fromCache = true)
                            }
                        }
                    }
                    runCatching {
                        val pAcc2 = stalkerAccount2() ?: return@runCatching
                        val (cachedList2, cachedGenres2) = StalkerProtocol.loadCache(portalCacheDir(), pAcc2.cacheKey)
                        if (cachedList2.isNotEmpty()) {
                            val mapped2 = mapStalkerChannels(pAcc2, cachedList2, cachedGenres2, portalId = 1)
                            val slice2 = computePortalSlice(mapped2, portalFilterMode, maxPerRow = 100)
                            seedAccents(slice2.second)
                            runOnUiThread {
                                if (!isFinishing && !isDestroyed && allPortal2.isEmpty()) {
                                    allPortal2 = mapped2
                                    portal2Genres = cachedGenres2
                                    portal2VisibleCached = slice2.first
                                    portal2FeaturedCached = slice2.second
                                    portal2RowsCached = slice2.third
                                    rebuildChannelIndexAsync()
                                    if (tab == 6 || tab == 10) refreshRows() else if (tab == 0) scheduleRefreshRowsKeepFocus(delayMs = 280L)
                                }
                            }
                        }
                    }
                    runCatching {
                        val cachedM3u = readCache("playlist_m3u.txt")
                        if (!cachedM3u.isNullOrBlank()) {
                            val channels = M3uPlaylist.parse(cachedM3u).map { e ->
                                Channel(
                                    id = e.id, name = e.name, category = e.group, logo = e.logo,
                                    m3u = true, stream = e.url, tvg = e.tvgId, ua = e.userAgent,
                                    cookie = e.cookie, licenseType = e.licenseType, licenseKey = e.licenseKey
                                )
                            }
                            if (channels.isNotEmpty()) runOnUiThread {
                                if (!isFinishing && !isDestroyed && allPlaylist.isEmpty()) applyPlaylist(channels)
                            }
                        }
                    }
                    runCatching {
                        val cachedSony = readCache("sony_sliv3.json").orEmpty()
                        val cachedSports = readCache("sports3_data.json").orEmpty()
                        if (cachedSony.isNotBlank() || cachedSports.isNotBlank()) {
                            val entries = AllinoneMediaClient.parseSportsJson(cachedSports).filter { it.isLiveEvent } +
                                AllinoneMediaClient.parseSonyJson(cachedSony) +
                                AllinoneMediaClient.parseSportsJson(cachedSports).filterNot { it.isLiveEvent }
                            val mapped = mapSonySportsEntries(entries)
                            if (mapped.isNotEmpty()) {
                                seedAccents(mapped)
                                runOnUiThread {
                                    if (!isFinishing && !isDestroyed && allSonySports.isEmpty()) applySonySports(mapped)
                                }
                            }
                        }
                    }
                }
                // On constrained 2 GB RAM TVs, secondary tabs lazy-load on first open in switchTab()
                // so cold launch stays lean instead of spawning 10+ concurrent catalog parsers.
                if (!constrainedDevice) {
                    ui.postDelayed({ if (!isFinishing && !isDestroyed && !jioCatalogLoaded && !jioInFlight) loadJioChannels() }, 450)
                    ui.postDelayed({
                        if (isFinishing || isDestroyed) return@postDelayed
                        if (!portalLoaded && !portalInFlight) loadPortalChannels()
                        if (stalkerAccount2() != null && !portal2Loaded && !portal2InFlight) loadPortal2Channels()
                        if (xtreamAccount().isConfigured && !xtreamLiveLoaded && !xtreamInFlight) loadXtreamCurrentMode(force = false)
                    }, 1_400)
                    ui.postDelayed({
                        if (isFinishing || isDestroyed) return@postDelayed
                        if (!sonySportsLoaded && !sonySportsInFlight) loadSonySportsChannels()
                        if (!zee5Loaded && !zee5InFlight) loadZee5Channels()
                        if (!playlistLoaded && !playlistInFlight) loadPlaylistChannels()
                        if (tataJio.isEmpty() && !tataLoaded) loadTataChannels()
                    }, 2_600)
                }
            }
        }.onFailure { playMsg("Something in the home screen did not start. Everything else is still usable.") }

        // Cyber-neon motion entrance (`streamr-cyber-logo-full-motion.mp4`), skippable by tap or any remote key.
        home.alpha = 1f; home.translationY = 0f
        val warmReturn = !IntroPolicy.shouldPlay(prefs.getLong("last_launch_ms", 0), System.currentTimeMillis())
        prefs.edit().putLong("last_launch_ms", System.currentTimeMillis()).apply()
        if (!safeMode && !crashScreen && !warmReturn) {
            intro.visibility = View.VISIBLE
            intro.bringToFront()
            intro.onReveal = { home.alpha = 1f; home.translationY = 0f }
            intro.onDone = {
                intro.visibility = View.GONE
                ui.post {
                    if (isFinishing || isDestroyed || currentFocus != null) return@post
                    focusAfterIntro()
                }
            }
            intro.start()
        } else {
            intro.onReveal = null
            intro.onDone = null
            intro.visibility = View.GONE
            intro.skip()
            ui.post {
                if (isFinishing || currentFocus != null) return@post
                focusAfterIntro()
            }
        }
        Movies.diskDir = File(filesDir, "tmdb").apply { mkdirs() }
        Movies.timingListener = { event -> android.util.Log.i("AKTV-VOD", "${event.stage} ${event.elapsedMs}ms cache=${event.cacheHit}") }
        loadHomeTrending()
        // Pre-build Movies and Series shelves in background only on non-constrained devices;
        // on 2 GB TVs they load lazily when the user opens Movies/Series.
        if (!safeMode && !constrainedDevice) ui.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            runCatching {
                if (vodRows[0].isEmpty() && !vodLoading[0]) loadVod(3)
                if (vodRows[1].isEmpty() && !vodLoading[1]) loadVod(4)
            }.onFailure { CrashLog.record(this, it, "prefetch") }
        }, 1_800)
        // A new APK published on GitHub is installed from inside the app, without a manual reinstall.
        ui.postDelayed({ if (!isFinishing && !isDestroyed) checkForUpdates(interactive = false) }, 3_500)
        watchNetworkForUpdates()
        runCatching {
            val allow = prefs.getBoolean("site_browser", SiteBrowserGate.defaultFor(this))
                .takeIf { prefs.contains("site_browser") }
            SiteBrowserGate.load(this, if (safeMode) false else allow)
        }
        ui.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            runCatching { offerExitReport() }.onFailure { CrashLog.record(this, it, "exit report") }
        }, 15_000)
        // The version in the rail is also a touch route to the update check, for the phone layout.
        findViewById<TextView>(R.id.navVersion).apply {
            text = appVersion
            isClickable = true
            setOnClickListener {
                Toast.makeText(this@MainActivity, "Checking GitHub for a newer build…", Toast.LENGTH_SHORT).show()
                checkForUpdates(interactive = true)
            }
        }
    }

    /** First focus lands on the shelf when it has tiles, otherwise on the tab strip. */
    private fun focusAfterIntro() {
        if (rowsHaveTiles()) rowsView.requestFocus()
        else if (findViewById<View>(R.id.phoneNavScroll).visibility == View.VISIBLE) phoneSegs.getOrNull(posOf(tab))?.requestFocus()
        else segs[posOf(tab)].requestFocus()
    }

    private fun rowsHaveTiles() = rows.any { row -> row.tiles.any { it is Tile.Ch || it is Tile.Mv } }

    /** "Play on TV" from the mobile app: the phone picks, this TV resolves and plays. */
    private fun onCastCommand(command: CastProtocol.Command) {
        if (isFinishing || isDestroyed || crashScreen) return
        if (command.kind == CastProtocol.KIND_VOD) {
            val title = Movies.Title("", command.tmdb, if (command.type == "tv") "series" else "movie",
                command.label.ifBlank { "From phone" }, "", "", "", "", "", emptyList(), "")
            val provider = command.provider.takeIf { it.isNotBlank() }
            Toast.makeText(this, "Playing from phone · ${title.name}", Toast.LENGTH_SHORT).show()
            MoviePlayerActivity.open(this, title, command.season, command.episode, emptyList(), provider = provider)
            return
        }
        playCastLive(command.provider, command.id, command.label.ifBlank { "From phone" }, triesLeft = 40)
    }

    private fun castPool(provider: String): List<Channel> = when (provider) {
        "tg" -> all
        "tgv2" -> allV2
        "jio" -> allJio
        "tata" -> tataJio
        "portal" -> visiblePortalChannels().ifEmpty { allPortal }
        "portal2" -> visiblePortal2Channels().ifEmpty { allPortal2 }
        "xtream" -> visibleXtreamChannels().ifEmpty { allXtream }
        "sonysports" -> allSonySports
        "m3u" -> allPlaylist
        else -> emptyList()
    }

    private fun ensureCastPool(provider: String) {
        when (provider) {
            "tg", "tgv2" -> loadChannels()
            "jio" -> loadJioChannels()
            "tata" -> if (tataJio.isEmpty()) loadTataChannels()
            "portal" -> if (!portalLoaded) loadPortalChannels()
            "portal2" -> if (!portal2Loaded) loadPortal2Channels()
            "xtream" -> if (!xtreamAccount().isConfigured) showStarShareDialog() else loadXtreamCurrentMode(force = false)
            "sonysports" -> if (!sonySportsLoaded && !sonySportsInFlight) loadSonySportsChannels()
            "m3u" -> if (!playlistLoaded) loadPlaylistChannels()
        }
    }

    private fun playCastLive(provider: String, id: String, label: String, triesLeft: Int) {
        if (isFinishing || isDestroyed) return
        val pool = castPool(provider)
        val index = pool.indexOfFirst { it.id == id || it.key.endsWith(id) }
        if (index < 0) {
            if (triesLeft <= 0) {
                Toast.makeText(this, "Couldn't find $label on this TV", Toast.LENGTH_SHORT).show()
                return
            }
            ensureCastPool(provider)
            ui.postDelayed({ playCastLive(provider, id, label, triesLeft - 1) }, 500)
            return
        }
        shown = pool
        shownCat = pool[index].category
        Toast.makeText(this, "Playing from phone · $label", Toast.LENGTH_SHORT).show()
        play(index)
    }

    // ---------- crash screen ----------

    /**
     * The reason the last run died, on the screen, with the text already on the clipboard.
     *
     * A television has no log to inspect, and a crash loop closes the app before any dialog can be read. This
     * is deliberately built by hand out of plain views: it must survive whatever took the shelf down.
     */
    private fun showCrashScreen(note: String) {
        crashScreen = true
        runCatching { ImmersiveUi.show(window) }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Accent.ABYSS)
            setPadding(px(56), px(40), px(56), px(36))
        }
        column.addView(TextView(this).apply {
            text = "STREAMR stopped on the last start"
            setTextColor(Accent.TEXT); textSize = 26f; typeface = fBold
        })
        column.addView(TextView(this).apply {
            text = "Photograph this screen and send it over — the full report is below, and it is also on the " +
                "clipboard. Continue opens the app anyway; if it stops again, this screen returns with the new report."
            setTextColor(Accent.DIM); textSize = 14f; setPadding(0, px(8), 0, px(10))
        })
        // The line a photograph can actually capture: the exception and its message, at reading size.
        causeLine(note)?.let { cause ->
            column.addView(TextView(this).apply {
                text = cause
                setTextColor(Accent.BRAND); textSize = 17f; typeface = fSemi
                setPadding(0, 0, 0, px(10))
            })
        }
        val body = TextView(this).apply {
            text = note.take(12_000)
            setTextColor(0xFFD6DCE5.toInt()); textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        column.addView(ScrollView(this).apply { addView(body) }, LinearLayout.LayoutParams(-1, 0, 1f))

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; setPadding(0, px(16), 0, 0)
        }
        val continueButton = TextView(this).apply {
            text = "Continue to STREAMR"; textSize = 15f; typeface = fBold; isFocusable = true; isClickable = true
            gravity = Gravity.CENTER; setTextColor(Accent.ABYSS); setPadding(px(26), px(13), px(26), px(13))
            background = Ui.pill(dp, Accent.TEXT, 12f)
            setOnClickListener {
                runCatching { CrashLog.acknowledge(this@MainActivity, note) }
                startActivity(Intent(this@MainActivity, MainActivity::class.java))
                finish()
            }
        }
        val copyButton = TextView(this).apply {
            text = "Copy report"; textSize = 15f; typeface = fSemi; isFocusable = true; isClickable = true
            gravity = Gravity.CENTER; setTextColor(Accent.TEXT); setPadding(px(26), px(13), px(26), px(13))
            background = Ui.pill(dp, 0x33FFFFFF, 12f)
            setOnClickListener { copyReport(note) }
        }
        row.addView(continueButton, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = px(12) })
        row.addView(copyButton, LinearLayout.LayoutParams(-2, -2))
        column.addView(row)
        setContentView(column)
        copyReport(note)
        continueButton.requestFocus()
    }

    /** The first line of a stack that names what went wrong, or null when the note has no stack. */
    private fun causeLine(note: String): String? = note.lineSequence()
        .map { it.trim() }
        .firstOrNull { line ->
            line.length in 4..200 && !line.startsWith("at ") &&
                (line.contains("Exception") || line.contains("Error") || line.contains("Throwable"))
        }

    private fun copyReport(note: String) {
        runCatching {
            (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                .setPrimaryClip(ClipData.newPlainText("STREAMR last exit", note.take(12_000)))
        }
        Toast.makeText(this, "Report copied — paste it into the chat", Toast.LENGTH_LONG).show()
    }

    private fun px(value: Int) = (value * dp).toInt()

    // ---------- helpers ----------
    private fun key(sb: SpannableStringBuilder, k: String, label: String) {
        val s = sb.length; sb.append(k)
        sb.setSpan(ForegroundColorSpan(Accent.TEXT), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(TypefaceSpan(fSemi), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.append("  ").append(label)
    }
    private fun keyHint(k: String, label: String) = SpannableStringBuilder().also { key(it, k, label) }

    /** Hero button: [primary] is the white pill (Watch / Details), the rest are soft grey pills. */
    private fun heroMetaChip(text: String) = TextView(this).apply {
        this.text = text; textSize = if (compact) 9f else 10f; typeface = fSemi; setTextColor(Accent.TEXT)
        isFocusable = false; setPadding((10 * dp).toInt(), (6 * dp).toInt(), (10 * dp).toInt(), (6 * dp).toInt())
        background = GlassDrawable(dp, 100f, restAlpha = 0.14f, shine = false)
        layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginEnd = (7 * dp).toInt() }
    }

    private fun showHomeChannelDetails(channel: Channel) {
        val guide = Epg.cached(channel.id)
        val text = buildString {
            append(channel.category)
            if (channel.v2) append("  ·  Always on")
            guide?.now?.let { append("\n\nNOW  ·  ${it.title}") }
            guide?.next?.let { append("\nNEXT  ·  ${it.title}") }
            if (guide?.now == null && guide?.next == null) append("\n\nProgramme details will appear when the guide has a listing.")
        }
        AlertDialog.Builder(this).setTitle(channel.name).setMessage(text).setPositiveButton("Done", null).show()
    }

    private fun chip(text: CharSequence, primary: Boolean = false) = TextView(this).apply {
        this.text = text; textSize = if (compact) 12f else 15f; typeface = fBold
        isFocusable = true; isClickable = true
        setPadding((24 * dp).toInt(), ((if (compact) 8 else 12) * dp).toInt(), (24 * dp).toInt(), ((if (compact) 8 else 12) * dp).toInt())
        // Cyber-neon hero buttons (Rails.tsx): primary Play is cyber magenta (`bg-primary`) with white type;
        // secondary actions are cyber glass with a 25% cyan hairline, ringed electric cyan on focus.
        // Aurora Glass: primary Play is magenta glass, secondary is clear glass; both melt into the
        // magenta -> violet -> cyan aurora on focus with a light sweep and a springy lift.
        background = if (primary) GlassDrawable(dp, 14f, glassTint = Accent.BRAND, restAlpha = 0.92f, activeAlpha = 0.92f,
            focusAlpha = 0.92f, focusFill = Accent.aurora()) else GlassKit.pill(dp, 14f, rest = 0.14f)
        setTextColor(Accent.TEXT)
        setOnFocusChangeListener { v, focused -> Motion.focus(v, focused, scale = 1.06f, liftDp = 10f, glow = Accent.BRAND_LIGHT) }
        nextFocusDownId = R.id.rows; nextFocusLeftId = segs[posOf(tab)].id
        layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginEnd = (12 * dp).toInt() }
    }

    private fun applyJioTvHeroInsets() {
        if (BuildConfig.MOBILE) return
        val dm = resources.displayMetrics
        val railInsetPx = (64f * dp).toInt()
        findViewById<View>(R.id.heroArea)?.let { ha ->
            ha.layoutParams = ha.layoutParams.apply {
                height = (dm.heightPixels * 0.53f).toInt().coerceIn((250f * dp).toInt(), (310f * dp).toInt())
            }
            (ha.layoutParams as? ViewGroup.MarginLayoutParams)?.apply {
                marginStart = 0
                marginEnd = 0
                topMargin = 0
                bottomMargin = 0
            }
        }
        findViewById<View>(R.id.heroMedia)?.apply {
            clipToOutline = false
            outlineProvider = null
            background = android.graphics.drawable.ColorDrawable(Accent.ABYSS)
            foreground = null
            nextFocusLeftId = View.NO_ID
        }
        findViewById<View>(R.id.heroTreatment)?.background = getDrawable(R.drawable.jio_hero_scrim)
        if (::heroText.isInitialized) {
            heroText.setPadding(railInsetPx, (12f * dp).toInt(), (292f * dp).toInt(), (18f * dp).toInt())
        }
        findViewById<View>(R.id.heroRightDock)?.let { dock ->
            (dock.layoutParams as? FrameLayout.LayoutParams)?.apply {
                marginEnd = (24f * dp).toInt()
                bottomMargin = (18f * dp).toInt()
            }
        }
        (rowsView.layoutParams as? ViewGroup.MarginLayoutParams)?.apply {
            marginStart = railInsetPx - (6f * dp).toInt()
            marginEnd = 0
        }
        rowsView.setPadding(0, (2f * dp).toInt(), (20f * dp).toInt(), 0)
        rowsView.clipToPadding = false
        // Keep the top chrome hidden on TV so HomeChrome.apply() never brings back legacy bars.
        findViewById<View>(R.id.navRail)?.visibility = View.GONE
        findViewById<View>(R.id.phoneNavScroll)?.visibility = View.GONE
        findViewById<View>(R.id.topBar)?.visibility = View.GONE
        findViewById<View>(R.id.sectionHeader)?.visibility = View.GONE
        findViewById<View>(R.id.flixChipScroll)?.visibility = View.GONE
    }

    private fun layoutHero() {
        val dm = resources.displayMetrics
        HomeChrome.apply(findViewById(R.id.home), dm.widthPixels, dm.heightPixels, dp, vodTab)
        if (!BuildConfig.MOBILE) {
            // Re-apply full-bleed JioHotstar hero geometry and left-rail clearance after HomeChrome.apply().
            applyJioTvHeroInsets()
            val searchWidth = minOf(340f, dm.widthPixels / dp * 0.43f)
            findViewById<View>(R.id.searchInputColumn)?.layoutParams?.width = (searchWidth * dp).toInt()
        } else {
            applyMobileLayoutGeometry(dm.widthPixels, dm.heightPixels)
        }
        findViewById<View>(R.id.home).requestLayout()
    }

    /** Tabs that show a channel list; 3, 4 and 8 (and StarShare VOD modes) are poster shelves. */
    private val channelsTab get() = tab <= 2 || tab == 5 || tab == 6 || tab == 7 || tab == 10 || tab == 11 || (tab == 9 && xtreamMode == 0)
    private val vodTab get() = tab == 3 || tab == 4 || tab == 8 || (tab == 9 && xtreamMode != 0)
    private fun vodRowsFor(t: Int) = when (t) {
        3 -> movieRecRows + vodRows[0] + ogRows
        4 -> seriesRecRows + vodRows[1]
        8 -> ogRows
        9 -> if (xtreamMode == 1) xtreamVodRows else if (xtreamMode == 2) xtreamSeriesRows else emptyList()
        else -> emptyList<Row>()
    }

    private fun loadRecommendationsIfNeeded(force: Boolean = false) {
        val recent = Movies.recent(prefs).filter { it.tmdb > 0 }
        if (recent.isEmpty()) {
            if (homeRecRows.isNotEmpty() || movieRecRows.isNotEmpty() || seriesRecRows.isNotEmpty()) {
                homeRecRows = emptyList(); movieRecRows = emptyList(); seriesRecRows = emptyList(); recSignature = ""
            }
            return
        }
        val sig = recent.take(5).joinToString(",") { "${it.type}:${it.tmdb}" }
        if (!force && (sig == recSignature || recLoading)) return
        recLoading = true
        submit(io) {
            val homePairs = runCatching { Movies.buildPersonalRows(recent, null) }.getOrDefault(emptyList())
            val mvPairs = runCatching { Movies.buildPersonalRows(recent, "movie") }.getOrDefault(emptyList())
            val tvPairs = runCatching { Movies.buildPersonalRows(recent, "series") }.getOrDefault(emptyList())
            runOnUiThread {
                recLoading = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                recSignature = sig
                homeRecRows = homePairs.map { (name, items) -> Row(name, items.map { Tile.Mv(it) }) }
                movieRecRows = mvPairs.map { (name, items) -> Row(name, items.map { Tile.Mv(it) }) }
                seriesRecRows = tvPairs.map { (name, items) -> Row(name, items.map { Tile.Mv(it) }) }
                if (tab == 0 || tab == 3 || tab == 4) {
                    scheduleRefreshRowsKeepFocus(requestFocus = false)
                }
            }
        }
    }

    private fun sectionAccent() = if (tab == 1) Accent.BRAND_LIGHT else Accent.BRAND

    /**
     * Flix tab states: on the dark pill the active section is plain white type and focus adds a white
     * ring; on the light phone strip the active pill is navy and idle pills are navy ink on glass.
     */
    private fun navStyle(tv: TextView, bg: GradientDrawable, focused: Boolean, active: Boolean, onLight: Boolean = false) {
        val ring = (2 * dp).toInt().coerceAtLeast(2)
        val white = 0xFFFFFFFF.toInt()
        if (onLight) {
            when {
                focused && active -> {
                    bg.setColor(FlixColors.PILL)
                    bg.setStroke(ring, FlixColors.PILL)
                    tv.setTextColor(white)
                }
                focused -> {
                    bg.setColor(FlixColors.CHIP_SELECTED)
                    bg.setStroke(ring, FlixColors.PILL)
                    tv.setTextColor(FlixColors.INK)
                }
                active -> {
                    bg.setColor(FlixColors.PILL)
                    bg.setStroke(0, Color.TRANSPARENT)
                    tv.setTextColor(white)
                }
                else -> {
                    bg.setColor(Color.TRANSPARENT)
                    bg.setStroke(0, Color.TRANSPARENT)
                    tv.setTextColor(FlixColors.INK)
                }
            }
        } else when {
            focused -> {
                // Luma TV focus pill: frost-white #EEF7FB with deep ink text.
                bg.colors = null
                bg.setColor(0xFFEEF7FB.toInt())
                bg.setStroke((1.5f * dp).toInt().coerceAtLeast(1), Ui.alpha(Accent.BRAND, 0.90f))
                tv.setTextColor(FlixColors.INK)
            }
            active -> {
                // Luma TV active nav glass pill: soft ice-blue tint + hairline border.
                bg.colors = null
                bg.setColor(Ui.alpha(Accent.VIOLET, 0.22f))
                bg.setStroke((1 * dp).toInt().coerceAtLeast(1), Ui.alpha(Accent.BRAND, 0.35f))
                tv.setTextColor(0xFFEFF9FF.toInt())
            }
            else -> {
                bg.colors = null
                bg.setColor(Color.TRANSPARENT)
                bg.setStroke(0, Color.TRANSPARENT)
                tv.setTextColor(FlixColors.TAB_IDLE)
            }
        }
        tv.clipToOutline = true
        tv.defaultFocusHighlightEnabled = false
        val scale = if (focused) 1.06f else 1f
        if (tv.scaleX != scale && Motion.enabled) tv.animate().scaleX(scale).scaleY(scale).setDuration(if (focused) 280 else 200)
            .setInterpolator(if (focused) android.view.animation.OvershootInterpolator(1.4f) else DecelerateInterpolator(1.6f)).start()
        else if (!Motion.enabled) { tv.scaleX = scale; tv.scaleY = scale }
    }

    private val searchBg by lazy { Ui.pill(dp, Color.TRANSPARENT, 18f) }

    /** The search glyph sits in the dark pill: invisible at rest, ringed white on focus. */
    private fun roundStyle(tv: TextView, bg: GradientDrawable) {
        val on = tv.isFocused
        bg.colors = null
        if (on) { bg.orientation = GradientDrawable.Orientation.LEFT_RIGHT; bg.colors = Accent.aurora() } else bg.setColor(Color.TRANSPARENT)
        bg.setStroke(if (on) (1.5f * dp).toInt().coerceAtLeast(1) else 0, if (on) Ui.alpha(Color.WHITE, 0.85f) else Color.TRANSPARENT)
        tv.clipToOutline = true
        tv.defaultFocusHighlightEnabled = false
        tv.animate().scaleX(if (on) 1.08f else 1f).scaleY(if (on) 1.08f else 1f).setDuration(220).start()
    }

    /** Returns focus from the top bar to the last card the viewer was on, or the shelf itself. */
    private fun backToShelf() {
        val back = lastRowsFocus
        if (back?.takeIf { it.isAttachedToWindow && isInside(it, rowsView) }?.requestFocus() != true) rowsView.requestFocus()
    }

    private fun styleSegs() {
        searchBtn.contentDescription = when (tab) {
            3 -> "Search movies"; 4 -> "Search series"; 8 -> "Search OG catalogue"; 9 -> "Search StarShare"; else -> "Search channels"
        }
        segs.forEachIndexed { i, tv -> navStyle(tv, segBgs[i], tv.isFocused, tabIds[i] == tab) }
        roundStyle(searchBtn, searchBg)
        phoneSegs.forEachIndexed { i, tv -> navStyle(tv, phoneSegBgs[i], tv.isFocused, phoneTabIds.getOrNull(i) == tab, false) }
        phoneSearchBtn.contentDescription = when (tab) {
            3 -> "Search movies"; 4 -> "Search series"; 8 -> "Search OG catalogue"; 9 -> "Search StarShare"; 11 -> "Search Sony & Sports"; else -> "Search channels"
        }
        navStyle(phoneSearchBtn, phoneSegBgs[phoneSegs.size], phoneSearchBtn.isFocused, false, false)
        flixTabName = when (tab) {
            0 -> "Live TV"; 1 -> "Always on"; 2 -> "JioTV"; 3 -> "Movies"; 4 -> "Series"; 5 -> "TATA"; 6 -> "maxTV"
            7 -> "TG TV"; 8 -> "OG & Platforms"; 9 -> "StarShare"; 10 -> "Fusion"; 11 -> "Sony & Sports"; 12 -> "ZEE5"; else -> "Live TV"
        }
        findViewById<TextView>(R.id.sectionTitle).text = FlixView.headerFor(flixTabName, flixChip, vodTab)
        findViewById<TextView>(R.id.sectionKicker).apply {
            text = when (tab) {
                0 -> "LIVE, RIGHT NOW"
                1 -> "PLAY ANYTIME · 24/7"; 2 -> "JIOTV PLAYLIST · NATIVE CLEARKEY"
                3 -> "YOUR NEXT MOVIE NIGHT"; 4 -> "STORIES THAT KEEP GOING"; 6 -> "MAXTV PORTAL · NATIVE PLAYBACK"
                10 -> "FUSION PORTAL · NATIVE PLAYBACK"
                11 -> "SONYLIV & LIVE SPORTS · NATIVE PLAYBACK"
                12 -> "ZEE5 · NATIVE CLEARKEY"
                7 -> "TG TV PLAYLIST · NATIVE PLAYBACK"
                8 -> "THEOGPIRATEBOT · NETFLIX · PRIME · HOTSTAR · ANIME"
                9 -> "STARSHARE · XTREAM CODES · NATIVE PLAYBACK"
                else -> "TATA PLAYLIST · NATIVE CLEARKEY"
            }
            setTextColor(sectionAccent())
        }
        val count = when (tab) {
            0 -> all.size; 1 -> allV2.size; 2 -> allJio.size; 5 -> tataJio.size; 6 -> visiblePortalChannels().size; 7 -> allPlaylist.size
            10 -> visiblePortal2Channels().size
            11 -> allSonySports.size
            12 -> allZee5.size
            9 -> if (xtreamMode == 0) visibleXtreamChannels().size else vodRowsFor(9).sumOf { it.tiles.size }
            else -> vodRowsFor(tab).sumOf { it.tiles.size }
        }
        findViewById<TextView>(R.id.librarySummary).text = if (count > 0) "$count ${if (channelsTab) "channels" else "titles"}  ·  Native playback" else "LIVE + ON DEMAND"
        styleFlixView()
        styleLumaSidebar()
        styleMobileChrome()
        if (BuildConfig.MOBILE || lumaTopPills.isEmpty()) {
            findViewById<View>(R.id.heroMedia)?.nextFocusUpId = segs[posOf(tab)].id
            heroCard2.nextFocusUpId = segs[posOf(tab)].id
        }
    }

    private data class SidebarEntry(val row: LinearLayout, val label: TextView, val indicator: View, val tabId: Int?)
    private data class TopSpatialPill(val view: View, val tabId: Int?)
    private data class MobileBottomItem(val container: LinearLayout, val iconTv: TextView, val labelTv: TextView, val tabId: Int)
    private val lumaSidebarEntries = mutableListOf<SidebarEntry>()
    private val lumaTopPills = mutableListOf<TopSpatialPill>()
    private val mobileBottomItems = mutableListOf<MobileBottomItem>()
    private var mobileChromeReady = false
    private var syncingMobileSearch = false
    private var lumaSideBrandText: View? = null
    private var lumaHeroExpanded = true
    private var heroCarouselItems: List<Movies.Title> = emptyList()
    private val heroCarouselCards = mutableListOf<View>()

    private fun setLumaHeroExpanded(expanded: Boolean) {
        if (BuildConfig.MOBILE) return
        lumaHeroExpanded = expanded
        if (expanded && heroCollapsed) {
            scheduleHeroCollapsed(false, immediate = true)
        }
    }

    private fun setupMobileChrome() {
        if (!BuildConfig.MOBILE || mobileChromeReady) return
        mobileChromeReady = true
        findViewById<View>(R.id.home)?.background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(0xFF191920.toInt(), 0xFF111115.toInt(), 0xFF070709.toInt())
        )
        findViewById<View>(R.id.heroMedia)?.apply {
            Ui.clipRounded(this, 22f)
            background = GradientDrawable().apply {
                cornerRadius = 22f * dp
                setColor(0xFF111115.toInt())
                setStroke((1 * dp).toInt().coerceAtLeast(1), 0x36FFFFFF)
            }
        }
        findViewById<TextView>(R.id.heroMyListBtn)?.apply {
            visibility = View.VISIBLE
            setBackgroundResource(R.drawable.jio_glass_btn)
            setOnClickListener {
                heroTile?.let { t ->
                    when (t) {
                        is Tile.Ch -> {
                            toggleFav(t.c)
                            val saved = t.c.key in favs
                            text = if (saved) "✓" else "+"
                            Toast.makeText(this@MainActivity, if (saved) "Added to My List" else "Removed from My List", Toast.LENGTH_SHORT).show()
                        }
                        is Tile.Mv -> {
                            val added = CinemaWatchlist.toggle(this@MainActivity, t.m)
                            if (added) Movies.saveTitle(prefs, t.m)
                            text = if (added) "✓" else "+"
                            Toast.makeText(
                                this@MainActivity,
                                if (added) "Added ${t.m.name} to My List" else "Removed ${t.m.name} from My List",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                        else -> Unit
                    }
                }
            }
        }
        // Build floating spatial-glass bottom navigation dock for Mobile
        findViewById<LinearLayout>(R.id.mobileBottomNav)?.apply {
            visibility = View.VISIBLE
            removeAllViews()
            background = GradientDrawable().apply {
                cornerRadius = 28f * dp
                setColor(0xE6111115.toInt())
                setStroke((1 * dp).toInt().coerceAtLeast(1), 0x33FFFFFF)
            }
            mobileBottomItems.clear()
            val tabs = listOf(
                Triple("◉", "Live TV", 0),
                Triple("▶", "Movies", 3),
                Triple("▣", "Series", 4),
                Triple("⚡", "Sports", 11),
                Triple("★", "My List", 8)
            )
            for ((glyph, label, targetTab) in tabs) {
                val iconTv = TextView(this@MainActivity).apply {
                    text = glyph
                    textSize = 14f
                    gravity = Gravity.CENTER
                    includeFontPadding = false
                    typeface = fBold
                }
                val labelTv = TextView(this@MainActivity).apply {
                    text = label
                    textSize = 10.5f
                    gravity = Gravity.CENTER
                    includeFontPadding = false
                    typeface = fSemi
                }
                val box = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    isClickable = true
                    isFocusable = false
                    setPadding((6 * dp).toInt(), (5 * dp).toInt(), (6 * dp).toInt(), (5 * dp).toInt())
                    addView(iconTv, LinearLayout.LayoutParams(-2, -2))
                    addView(labelTv, LinearLayout.LayoutParams(-2, -2).apply { topMargin = (2 * dp).toInt() })
                    setOnClickListener {
                        if (tab == targetTab) {
                            rowsView.stopScroll()
                            rowsView.scrollToPosition(0)
                            scheduleHeroCollapsed(false, immediate = true)
                        } else {
                            switchTab(targetTab)
                        }
                    }
                }
                mobileBottomItems += MobileBottomItem(box, iconTv, labelTv, targetTab)
                addView(box, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
            }
        }
        // Wire soft-keyboard touch search input (hide duplicate TV header voice pill when mobile search bar is active)
        findViewById<View>(R.id.searchVoiceBtn)?.visibility = View.GONE
        val mobileInput = findViewById<EditText>(R.id.mobileSearchInput)
        val mobileClear = findViewById<TextView>(R.id.mobileSearchClear)
        val mobileClose = findViewById<TextView>(R.id.mobileSearchClose)
        findViewById<View>(R.id.mobileSearchRow)?.visibility = View.VISIBLE
        mobileClose?.apply {
            visibility = View.VISIBLE
            setOnClickListener { closeSearch() }
        }
        mobileClear?.setOnClickListener {
            mobileInput?.setText("")
        }
        mobileInput?.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (syncingMobileSearch) return
                val text = s?.toString().orEmpty().take(60)
                mobileClear?.visibility = if (text.isNotEmpty()) View.VISIBLE else View.GONE
                searchBuf.setLength(0)
                searchBuf.append(text)
                renderQuery()
                updateResults()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        applyMobileLayoutGeometry(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
        styleMobileChrome()
    }

    private fun applyMobileLayoutGeometry(wPx: Int, hPx: Int) {
        if (!BuildConfig.MOBILE) return
        val portrait = hPx > wPx
        findViewById<View>(R.id.phoneNavScroll)?.visibility = View.VISIBLE
        findViewById<View>(R.id.phoneNav)?.apply {
            background = GradientDrawable().apply {
                cornerRadius = 100f * dp
                setColor(0xB8111115.toInt())
                setStroke((1 * dp).toInt().coerceAtLeast(1), 0x2AFFFFFF)
            }
            setPadding((8 * dp).toInt(), (4 * dp).toInt(), (8 * dp).toInt(), (4 * dp).toInt())
        }
        findViewById<View>(R.id.heroArea)?.let { ha ->
            val ratio = if (portrait) 0.34f else 0.42f
            ha.layoutParams = ha.layoutParams.apply {
                height = (hPx * ratio).toInt().coerceAtLeast((185f * dp).toInt())
            }
            (ha.layoutParams as? ViewGroup.MarginLayoutParams)?.apply {
                marginStart = 0
                marginEnd = 0
                topMargin = (6 * dp).toInt()
            }
        }
        findViewById<TextView>(R.id.heroDesc)?.apply {
            layoutParams?.width = ViewGroup.LayoutParams.MATCH_PARENT
            maxLines = if (portrait) 2 else 2
        }
        rowsView.setPadding(0, (6 * dp).toInt(), 0, (82 * dp).toInt())
        // Responsive vertical mobile search layout (hiding TV D-pad A-Z button grid)
        findViewById<LinearLayout>(R.id.searchBody)?.apply {
            orientation = LinearLayout.VERTICAL
            (layoutParams as? ViewGroup.MarginLayoutParams)?.setMargins(
                (16 * dp).toInt(), (16 * dp).toInt(), (16 * dp).toInt(), (16 * dp).toInt()
            )
        }
        findViewById<View>(R.id.searchInputColumn)?.layoutParams?.apply {
            width = ViewGroup.LayoutParams.MATCH_PARENT
            height = ViewGroup.LayoutParams.WRAP_CONTENT
        }
        findViewById<View>(R.id.searchQuery)?.visibility = View.GONE
        findViewById<View>(R.id.searchKeys)?.visibility = View.GONE
        findViewById<View>(R.id.searchResultsColumn)?.apply {
            (layoutParams as? LinearLayout.LayoutParams)?.apply {
                width = ViewGroup.LayoutParams.MATCH_PARENT
                height = 0
                weight = 1f
                marginStart = 0
                topMargin = (8 * dp).toInt()
            }
        }
        if (movieSearchList.parent != null) {
            val cols = if (portrait) 3 else 5
            val curLm = movieSearchList.layoutManager
            if (curLm !is androidx.recyclerview.widget.GridLayoutManager || curLm.spanCount != cols) {
                movieSearchList.layoutManager = androidx.recyclerview.widget.GridLayoutManager(this, cols)
                movieSearchList.layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    0,
                    1f
                )
            }
        }
    }

    private fun styleMobileChrome() {
        if (!BuildConfig.MOBILE) return
        phoneSegs.forEachIndexed { i, tv ->
            val active = phoneTabIds.getOrNull(i) == tab
            val bg = phoneSegBgs[i]
            bg.cornerRadius = 100f * dp
            bg.setColor(if (active) 0xFFF7F5F0.toInt() else Color.TRANSPARENT)
            bg.setStroke(if (active) (1 * dp).toInt().coerceAtLeast(1) else 0, if (active) Accent.BRAND else Color.TRANSPARENT)
            tv.setTextColor(if (active) Accent.ABYSS else 0xFFEDE9E2.toInt())
        }
        phoneSegBgs[phoneSegs.size].apply {
            cornerRadius = 100f * dp
            setColor(0x26FFFFFF)
            setStroke((1 * dp).toInt().coerceAtLeast(1), 0x38F5D69B)
        }
        phoneSearchBtn.setTextColor(0xFFFFFFFF.toInt())
        for (item in mobileBottomItems) {
            val active = item.tabId == tab || (item.tabId == 11 && tab in setOf(2, 6, 9, 10, 11, 12))
            val bg = (item.container.background as? GradientDrawable)
                ?: GradientDrawable().apply { cornerRadius = 22f * dp }.also { item.container.background = it }
            bg.setColor(if (active) 0x26E8B86D else Color.TRANSPARENT)
            item.iconTv.setTextColor(if (active) Accent.BRAND else 0xFFA8A59E.toInt())
            item.labelTv.setTextColor(if (active) 0xFFFFFFFF.toInt() else 0xFFA8A59E.toInt())
        }
    }

    private fun setupLumaTvChrome() {
        // 1. Unified studio entrance uses AkIntroView (R.id.splash); keep duplicate overlay hidden.
        findViewById<View>(R.id.lumaIntroLayer)?.visibility = View.GONE

        val sideNav = findViewById<LinearLayout>(R.id.lumaSideNav) ?: return
        if (BuildConfig.MOBILE) {
            sideNav.visibility = View.GONE
            findViewById<View>(R.id.lumaHeroTopOverlay)?.visibility = View.GONE
            setupMobileChrome()
            return
        }
        // Hide legacy top bars so the JioHotstar left collapsible vertical icon rail owns navigation cleanly.
        findViewById<View>(R.id.navRail)?.visibility = View.GONE
        findViewById<View>(R.id.phoneNavScroll)?.visibility = View.GONE
        findViewById<View>(R.id.topBar)?.visibility = View.GONE
        findViewById<View>(R.id.sectionHeader)?.visibility = View.GONE
        findViewById<View>(R.id.flixChipScroll)?.visibility = View.GONE
        findViewById<LinearLayout>(R.id.lumaHeroTopOverlay)?.apply {
            removeAllViews()
            visibility = View.GONE
        }
        lumaTopPills.clear()

        // Signature JioHotstar deep obsidian-slate canvas (zero continuous redraw overhead on 2 GB TVs).
        findViewById<View>(R.id.home)?.background = android.graphics.drawable.ColorDrawable(Accent.ABYSS)

        val railCollapsedPx = (56f * dp).toInt()
        applyJioTvHeroInsets()
        findViewById<TextView>(R.id.heroBadge)?.apply {
            background = null
            setPadding(0, 0, 0, 0)
            setTextColor(0xFFEDE9E2.toInt())
        }

        // Build JioHotstar-style Collapsible Left Vertical Icon Navigation Rail
        sideNav.removeAllViews()
        lumaSidebarEntries.clear()
        sideNav.visibility = View.VISIBLE
        sideNav.orientation = LinearLayout.VERTICAL
        sideNav.gravity = Gravity.START
        sideNav.clipChildren = false
        sideNav.clipToPadding = false
        sideNav.background = JioHotstarFormat.makeRailScrim(expanded = false)
        sideNav.setPadding((8f * dp).toInt(), (10f * dp).toInt(), (8f * dp).toInt(), (10f * dp).toInt())
        (sideNav.layoutParams as? FrameLayout.LayoutParams)?.apply {
            width = railCollapsedPx
            height = ViewGroup.LayoutParams.MATCH_PARENT
            gravity = Gravity.START or Gravity.TOP
            setMargins(0, 0, 0, 0)
        }

        // Top STREAMR 'S' Crest + expanding wordmark
        val brandRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((6f * dp).toInt(), (2f * dp).toInt(), (4f * dp).toInt(), (6f * dp).toInt())
        }
        brandRow.addView(ImageView(this).apply {
            setImageResource(R.drawable.streamr_crest_only)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "STREAMR"
        }, LinearLayout.LayoutParams((28f * dp).toInt(), (28f * dp).toInt()))
        val brandText = TextView(this).apply {
            text = "STREAMR"
            textSize = 14f
            letterSpacing = 0.18f
            setTextColor(0xFFFFFFFF.toInt())
            typeface = androidx.core.content.res.ResourcesCompat.getFont(this@MainActivity, R.font.rajdhani_bold)
            visibility = View.GONE
            setPadding((10f * dp).toInt(), 0, 0, 0)
        }
        lumaSideBrandText = brandText
        brandRow.addView(brandText)
        sideNav.addView(brandRow, LinearLayout.LayoutParams(-1, -2))

        // Scrollable nav column clipped strictly to its bounds so icons never overlap the bottom profile avatar
        val railScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isFocusable = false
            clipChildren = true
            clipToPadding = true
        }
        val railItems = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = true
            clipToPadding = true
        }
        data class RailSpec(val iconRes: Int, val label: String, val tabId: Int?, val action: () -> Unit)
        val specs = listOf(
            RailSpec(R.drawable.ic_luma_search, "Search", null) { openSearch() },
            RailSpec(R.drawable.ic_mic, "Voice", null) { launchVoiceSearch() },
            RailSpec(R.drawable.ic_luma_home, "Home", tabIds[0]) { switchTab(tabIds[0]) },
            RailSpec(R.drawable.ic_luma_movies, "Movies", tabIds[4]) { switchTab(tabIds[4]) },
            RailSpec(R.drawable.ic_luma_series, "Series", tabIds[5]) { switchTab(tabIds[5]) },
            RailSpec(R.drawable.ic_luma_jiotv, "JioTV", tabIds[1]) { switchTab(tabIds[1]) },
            RailSpec(R.drawable.ic_luma_maxtv, "maxTV", tabIds[2]) { switchTab(tabIds[2]) },
            RailSpec(R.drawable.ic_luma_fusion, "Fusion", tabIds[3]) { switchTab(tabIds[3]) },
            RailSpec(R.drawable.ic_luma_starshare, "StarShare", tabIds[6]) { switchTab(tabIds[6]) },
            RailSpec(R.drawable.ic_luma_sports, "Sports", 11) { switchTab(11) },
            RailSpec(R.drawable.ic_luma_zee5, "ZEE5", 12) { switchTab(12) },
            RailSpec(R.drawable.ic_luma_bookmark, "My List", 8) { switchTab(8) }
        )
        for (spec in specs) {
            val row = LinearLayout(this).apply {
                id = View.generateViewId()
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isFocusable = true
                isClickable = true
                setPadding((4f * dp).toInt(), (5f * dp).toInt(), (8f * dp).toInt(), (5f * dp).toInt())
                contentDescription = spec.label
            }
            val indicator = View(this).apply {
                background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = 100f * dp
                    setColor(Accent.BRAND)
                }
                visibility = View.INVISIBLE
            }
            row.addView(indicator, LinearLayout.LayoutParams((3f * dp).toInt(), (18f * dp).toInt()).apply { marginEnd = (6f * dp).toInt() })
            val icon = ImageView(this).apply {
                setImageResource(spec.iconRes)
                scaleType = ImageView.ScaleType.FIT_CENTER
                setColorFilter(0xFFCBD5E1.toInt())
            }
            row.addView(icon, LinearLayout.LayoutParams((19f * dp).toInt(), (19f * dp).toInt()))
            val lbl = TextView(this).apply {
                text = spec.label
                textSize = 12.5f
                maxLines = 1
                typeface = androidx.core.content.res.ResourcesCompat.getFont(this@MainActivity, R.font.sora_semibold)
                setTextColor(0xFFF7F5F0.toInt())
                setPadding((12f * dp).toInt(), 0, (4f * dp).toInt(), 0)
                visibility = View.GONE
            }
            row.addView(lbl)
            row.setOnClickListener { spec.action() }
            if (spec.label == "Voice") {
                row.isLongClickable = true
                row.setOnLongClickListener {
                    showRemoteMicSetupDialog()
                    true
                }
            }
            row.setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) setLumaHeroExpanded(true)
                styleLumaSidebar()
                if (hasFocus) railScroll.requestChildRectangleOnScreen(row, android.graphics.Rect(0, 0, row.width, row.height), false)
            }
            lumaSidebarEntries += SidebarEntry(row, lbl, indicator, spec.tabId)
            railItems.addView(row, LinearLayout.LayoutParams(-1, (32f * dp).toInt()).apply { bottomMargin = (1f * dp).toInt() })
        }
        railScroll.addView(railItems, FrameLayout.LayoutParams(-1, -2))
        sideNav.addView(railScroll, LinearLayout.LayoutParams(-1, 0, 1f))

        // Subtle profile button pinned at bottom of rail
        val profileRow = LinearLayout(this).apply {
            id = View.generateViewId()
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isClickable = true
            setPadding((6f * dp).toInt(), (6f * dp).toInt(), (6f * dp).toInt(), (4f * dp).toInt())
            contentDescription = "About and profile"
        }
        profileRow.addView(TextView(this).apply {
            text = "AS"
            textSize = 10.5f
            gravity = Gravity.CENTER
            typeface = fBold
            setTextColor(Accent.ABYSS)
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(Accent.BRAND_LIGHT)
            }
        }, LinearLayout.LayoutParams((26f * dp).toInt(), (26f * dp).toInt()))
        val profLbl = TextView(this).apply {
            text = "Akshansh"
            textSize = 12f
            maxLines = 1
            typeface = fSemi
            setTextColor(0xFFEDE9E2.toInt())
            setPadding((10f * dp).toInt(), 0, 0, 0)
            visibility = View.GONE
        }
        profileRow.addView(profLbl)
        profileRow.setOnClickListener { showAboutSheet() }
        profileRow.setOnFocusChangeListener { _, _ -> styleLumaSidebar() }
        val profIndicator = View(this).apply { visibility = View.INVISIBLE }
        lumaSidebarEntries += SidebarEntry(profileRow, profLbl, profIndicator, -99)
        sideNav.addView(profileRow, LinearLayout.LayoutParams(-1, (38f * dp).toInt()).apply { topMargin = (4f * dp).toInt() })

        // Wire JioHotstar Hero action buttons (Watchlist '+' & 'Trailer & Info')
        findViewById<TextView>(R.id.heroMyListBtn)?.apply {
            visibility = View.VISIBLE
            setOnClickListener {
                heroTile?.let { t ->
                    when (t) {
                        is Tile.Ch -> {
                            toggleFav(t.c)
                            val saved = t.c.key in favs
                            text = if (saved) "✓" else "+"
                            Toast.makeText(this@MainActivity, if (saved) "Added to My List" else "Removed from My List", Toast.LENGTH_SHORT).show()
                        }
                        is Tile.Mv -> {
                            val added = CinemaWatchlist.toggle(this@MainActivity, t.m)
                            if (added) Movies.saveTitle(prefs, t.m)
                            text = if (added) "✓" else "+"
                            Toast.makeText(
                                this@MainActivity,
                                if (added) "Added ${t.m.name} to My List" else "Removed ${t.m.name} from My List",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                        else -> Unit
                    }
                }
            }
            setOnFocusChangeListener { v, f -> focusAnim(v, f) }
        }
        findViewById<TextView>(R.id.heroTrailerBtn)?.apply {
            setOnClickListener {
                val mv = (heroTile as? Tile.Mv)?.m ?: return@setOnClickListener
                stopPreview()
                DetailActivity.open(this@MainActivity, mv, provider = if (tab == 8) FrostProvider.OG.id else null)
            }
            setOnFocusChangeListener { v, f -> focusAnim(v, f) }
        }

        findViewById<View>(R.id.heroMedia)?.setOnFocusChangeListener { _, f ->
            if (f) {
                styleLumaSidebar()
                if (vodTab && !heroCollapsed && !trailerActive && !trailerLoading && !trailerPending) {
                    (heroTile as? Tile.Mv)?.m?.let { scheduleMoviePreview(it) }
                }
            }
            // Highlight Watch Now pill instead of zooming the entire full-bleed hero backdrop.
            if (::heroPlayLabel.isInitialized) {
                heroPlayLabel.isSelected = f
                Motion.focus(heroPlayLabel, f, scale = 1.05f, liftDp = 6f, glow = Accent.BRAND_LIGHT)
            }
        }

        styleLumaSidebar()
    }

    private fun lumaSideNavVisible(): Boolean =
        findViewById<View>(R.id.lumaSideNav)?.visibility == View.VISIBLE && lumaSidebarEntries.isNotEmpty()

    private fun focusLumaSidebar(): Boolean {
        val target = lumaSidebarEntries.firstOrNull { it.tabId == tab }?.row
            ?: lumaSidebarEntries.firstOrNull()?.row
            ?: return false
        return target.requestFocus()
    }

    private var lumaExpandedState: Boolean? = null
    private fun styleLumaSidebar() {
        val sideNav = findViewById<LinearLayout>(R.id.lumaSideNav)
        val anyFocused = lumaSidebarEntries.any { it.row.isFocused }
        if (sideNav != null && sideNav.visibility == View.VISIBLE && lumaExpandedState != anyFocused) {
            lumaExpandedState = anyFocused
            sideNav.background = JioHotstarFormat.makeRailScrim(expanded = anyFocused)
            (sideNav.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                lp.width = ((if (anyFocused) 188f else 56f) * dp).toInt()
                sideNav.layoutParams = lp
            }
            lumaSideBrandText?.visibility = if (anyFocused) View.VISIBLE else View.GONE
            for (entry in lumaSidebarEntries) {
                entry.label.visibility = if (anyFocused) View.VISIBLE else View.GONE
            }
        }
        for (entry in lumaSidebarEntries) {
            val active = entry.tabId != null && entry.tabId == tab
            val focused = entry.row.isFocused
            entry.indicator.visibility = if (active || focused) View.VISIBLE else View.INVISIBLE
            entry.indicator.background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = 100f * dp
                setColor(if (focused) 0xFFFFFFFF.toInt() else Accent.BRAND)
            }
            val bg = (entry.row.background as? android.graphics.drawable.GradientDrawable)
                ?: android.graphics.drawable.GradientDrawable().apply { cornerRadius = 10f * dp }.also { entry.row.background = it }
            bg.setColor(when {
                focused -> 0x2EFFFFFF
                active && anyFocused -> 0x22E8B86D
                else -> Color.TRANSPARENT
            })
            bg.setStroke(
                if (focused) (1 * dp).toInt().coerceAtLeast(1) else 0,
                if (focused) 0x55FFFFFF else Color.TRANSPARENT
            )
            entry.label.setTextColor(when {
                focused -> 0xFFFFFFFF.toInt()
                active -> Accent.BRAND_LIGHT
                else -> 0xFFCBD5E1.toInt()
            })
            val iconView = (0 until entry.row.childCount).firstNotNullOfOrNull { idx -> entry.row.getChildAt(idx) as? ImageView }
            iconView?.setColorFilter(when {
                focused -> 0xFFFFFFFF.toInt()
                active -> Accent.BRAND_LIGHT
                else -> 0xFFB0B7C3.toInt()
            })
        }
        val activeTopPill = lumaTopPills.firstOrNull { it.tabId == tab }?.view ?: lumaTopPills.firstOrNull()?.view
        if (activeTopPill != null) {
            findViewById<View>(R.id.heroMedia)?.nextFocusUpId = activeTopPill.id
            findViewById<View>(R.id.heroMyListBtn)?.nextFocusUpId = activeTopPill.id
            findViewById<View>(R.id.heroMuteBtn)?.nextFocusUpId = activeTopPill.id
        }
        for (pill in lumaTopPills) {
            val active = pill.tabId != null && pill.tabId == tab
            val focused = pill.view.isFocused
            val isStandalone = pill.tabId == null || pill.tabId == -99
            val bg = (pill.view.background as? android.graphics.drawable.GradientDrawable)
                ?: android.graphics.drawable.GradientDrawable().apply { cornerRadius = 100f * dp }.also { pill.view.background = it }
            bg.setColor(when {
                focused -> 0xFFF7F5F0.toInt()
                active -> 0x33E8B86D
                isStandalone -> 0xB3111115.toInt()
                else -> Color.TRANSPARENT
            })
            bg.setStroke(
                if (focused || active || isStandalone) (1 * dp).toInt().coerceAtLeast(1) else 0,
                when {
                    focused -> Accent.BRAND
                    active -> 0x80F5D69B.toInt()
                    isStandalone -> 0x2EF5D69B
                    else -> Color.TRANSPARENT
                }
            )
            val fgColor = when {
                focused -> Accent.ABYSS
                active -> 0xFFFFFFFF.toInt()
                else -> 0xFFCBD5E1.toInt()
            }
            when (val v = pill.view) {
                is TextView -> v.setTextColor(fgColor)
                is ImageView -> v.setColorFilter(fgColor)
            }
        }
    }

    private fun titleIdentity(t: Movies.Title?): String = if (t == null) "" else "${t.type}:${t.tmdb}"

    private fun visibleHeroActionRow(): List<View> = buildList {
        findViewById<View>(R.id.heroMedia)?.takeIf { it.visibility == View.VISIBLE && it.isFocusable }?.let { add(it) }
        findViewById<View>(R.id.heroMyListBtn)?.takeIf { it.visibility == View.VISIBLE && it.isFocusable }?.let { add(it) }
        findViewById<View>(R.id.heroTrailerBtn)?.takeIf { it.visibility == View.VISIBLE && it.isFocusable }?.let { add(it) }
        val strip = findViewById<View>(R.id.heroCarouselStrip)
        if (strip != null && strip.visibility == View.VISIBLE) {
            val activeStripCards = if (tab in setOf(2, 6, 9, 10, 11, 12)) heroChannelCarouselCards else heroCarouselCards
            activeStripCards.filterTo(this) { it.visibility == View.VISIBLE && it.isFocusable }
        }
    }

    /** Returns the hero & 5-card carousel title pool matching the active tab (never leaks Movies into Series). */
    private fun heroPoolForCurrentTab(): List<Movies.Title> = when (tab) {
        0 -> trendingTitles
        3 -> (vodRows[0].ifEmpty { movieRecRows } + ogRows)
            .flatMap { it.tiles }.mapNotNull { (it as? Tile.Mv)?.m }
            .distinctBy { titleIdentity(it) }
            .filter { it.tmdb > 0 && !it.isSeries && !it.imdb.startsWith("dl:") }
            .take(20)
            .ifEmpty { trendingTitles.filter { !it.isSeries } }
        4 -> (vodRows[1].ifEmpty { seriesRecRows })
            .flatMap { it.tiles }.mapNotNull { (it as? Tile.Mv)?.m }
            .distinctBy { titleIdentity(it) }
            .filter { it.tmdb > 0 && it.isSeries && !it.imdb.startsWith("dl:") }
            .take(20)
        8 -> ogRows
            .flatMap { it.tiles }.mapNotNull { (it as? Tile.Mv)?.m }
            .distinctBy { titleIdentity(it) }
            .filter { it.tmdb > 0 && !it.imdb.startsWith("dl:") }
            .take(20)
        else -> trendingTitles
    }

    /** Builds the JioHotstar bottom-right mini widescreen thumbnail carousel inside the hero stage. */
    private fun updateHeroCarousel(activeTitle: Movies.Title?) {
        val strip = findViewById<LinearLayout>(R.id.heroCarouselStrip) ?: return
        val sourcePool = heroPoolForCurrentTab()
        if (BuildConfig.MOBILE || compact || activeTitle == null || sourcePool.size < 2 || tab !in setOf(0, 3, 4, 8)) {
            strip.visibility = View.GONE
            return
        }
        val activeMatchesTab = when (tab) {
            3 -> !activeTitle.isSeries
            4 -> activeTitle.isSeries
            else -> true
        }
        val activeKey = titleIdentity(activeTitle)
        val activeIdx = sourcePool.indexOfFirst { titleIdentity(it) == activeKey }
        val pool = when {
            !activeMatchesTab -> sourcePool.take(5)
            activeIdx in 0..4 -> sourcePool.take(5)
            else -> (listOf(activeTitle) + sourcePool.filter { titleIdentity(it) != activeKey }).take(5)
        }
        val sameList = heroCarouselMode == "movie" &&
            heroCarouselItems.size == pool.size &&
            heroCarouselItems.indices.all { titleIdentity(heroCarouselItems[it]) == titleIdentity(pool[it]) }
        if (!sameList) {
            heroCarouselMode = "movie"
            heroCarouselItems = pool
            heroCarouselCards.clear()
            strip.removeAllViews()
            val cardW = (68f * dp).toInt()
            val cardH = (39f * dp).toInt()
            for (item in pool) {
                val frame = FrameLayout(this).apply {
                    isFocusable = true
                    isClickable = true
                    clipToOutline = true
                    contentDescription = item.name
                    Ui.clipRounded(this, 6f)
                }
                val thumb = ImageView(this).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                }
                val thumbUrl = StreamrApp.fastLandscapeCardUrl(item.background.ifBlank { item.poster })
                if (thumbUrl.isNotBlank()) thumb.load(thumbUrl) { crossfade(false); size(160, 92) }
                frame.addView(thumb, FrameLayout.LayoutParams(-1, -1))
                val bar = View(this).apply {
                    tag = "progressBar"
                    setBackgroundColor(Accent.BRAND)
                    visibility = View.INVISIBLE
                }
                frame.addView(bar, FrameLayout.LayoutParams(-1, (2.5f * dp).toInt().coerceAtLeast(2), Gravity.BOTTOM))
                frame.setOnClickListener {
                    heroFilmFocus = true
                    setHero(Tile.Mv(item), immediate = true)
                    scheduleHeroRotation(reset = false)
                }
                frame.setOnFocusChangeListener { v, focused ->
                    if (focused) {
                        heroFilmFocus = true
                        setHero(Tile.Mv(item), immediate = true)
                    }
                    // Read live heroTile so blur never resets highlight back to a stale initial title.
                    val liveKey = titleIdentity((heroTile as? Tile.Mv)?.m)
                    styleHeroCarousel(liveKey, focusedCard = if (focused) v else null)
                }
                heroCarouselCards += frame
                strip.addView(frame, LinearLayout.LayoutParams(cardW, cardH).apply { marginStart = (6f * dp).toInt() })
            }
        }
        strip.visibility = View.VISIBLE
        styleHeroCarousel(activeKey)
    }

    private fun styleHeroCarousel(activeKey: String, focusedCard: View? = null) {
        for (i in heroCarouselCards.indices) {
            val card = heroCarouselCards[i] as? FrameLayout ?: continue
            val item = heroCarouselItems.getOrNull(i) ?: continue
            val selected = titleIdentity(item) == activeKey
            val focused = focusedCard === card || card.isFocused
            val ring = (card.foreground as? GradientDrawable) ?: GradientDrawable().also {
                it.cornerRadius = 6f * dp
                it.setColor(Color.TRANSPARENT)
                card.foreground = it
            }
            ring.setStroke(
                ((if (focused || selected) 2f else 1f) * dp).toInt().coerceAtLeast(1),
                when {
                    focused -> 0xFFFFFFFF.toInt()
                    selected -> Accent.BRAND_LIGHT
                    else -> 0x44FFFFFF
                }
            )
            card.alpha = if (selected || focused) 1f else 0.62f
            card.scaleX = if (focused) 1.12f else if (selected) 1.05f else 1f
            card.scaleY = if (focused) 1.12f else if (selected) 1.05f else 1f
            card.findViewWithTag<View>("progressBar")?.visibility = if (selected) View.VISIBLE else View.INVISIBLE
        }
    }

    private fun providerHeroLabel(tabId: Int = tab, ch: Channel? = null): String = when {
        ch?.sourceLabel?.isNotBlank() == true -> ch.sourceLabel.uppercase(Locale.ROOT)
        tabId == 2 || ch?.jio == true -> "JIOTV"
        tabId == 6 || (ch?.portal == true && ch.portalId == 0) -> "MAXTV"
        tabId == 10 || (ch?.portal == true && ch.portalId == 1) -> "FUSION"
        tabId == 9 || ch?.xtream == true -> "STARSHARE"
        tabId == 11 || ch?.sonySports == true -> "INDIAN SPORTS"
        tabId == 12 -> "ZEE5"
        tabId == 5 -> "TATA"
        tabId == 7 || ch?.m3u == true -> "TG TV"
        tabId == 1 || ch?.v2 == true -> "24/7 LIVE"
        else -> "LIVE TV"
    }

    private fun providerChannelCount(tabId: Int = tab): Int = when (tabId) {
        1 -> allV2.size
        2 -> allJio.size
        5 -> tataJio.size
        6 -> visiblePortalChannels().size
        7 -> allPlaylist.size
        9 -> visibleXtreamChannels().size
        10 -> visiblePortal2Channels().size
        11 -> indianSportsAllCached.ifEmpty { allSonySports }.size
        12 -> allZee5.size
        else -> all.size
    }

    private fun providerFeaturedPool(tabId: Int = tab): List<Channel> = when (tabId) {
        2 -> jioFeaturedCached.ifEmpty { featuredChannels(allJio) }
        6 -> portalFeaturedCached
        9 -> xtreamFeaturedCached
        10 -> portal2FeaturedCached
        11 -> indianSportsAllCached.ifEmpty { allSonySports }
        12 -> allZee5
        5 -> featuredChannels(tataJio)
        7 -> featuredChannels(allPlaylist)
        1 -> featuredChannels(allV2)
        else -> featuredChannels(all)
    }.take(5)

    private fun ensureHeroChannelSpotlight(): FrameLayout? {
        if (BuildConfig.MOBILE || compact) return null
        heroChannelSpotlight?.let { return it }
        val host = findViewById<FrameLayout>(R.id.heroMedia) ?: return null

        val card = FrameLayout(this).apply {
            visibility = View.GONE
            clipToOutline = true
            Ui.clipRounded(this, 16f)
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xE01A1D28.toInt(), 0xE6101118.toInt(), 0xF0090A0F.toInt())
            ).apply {
                cornerRadius = 16f * dp
                setStroke((1.2f * dp).toInt().coerceAtLeast(1), 0x44E8B86D)
            }
        }
        val providerPill = TextView(this).apply {
            textSize = 9.5f
            typeface = fBold
            letterSpacing = 0.14f
            setTextColor(Accent.BRAND_LIGHT)
            setPadding((9f * dp).toInt(), (4f * dp).toInt(), (9f * dp).toInt(), (4f * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 999f * dp
                setColor(0x66070709)
                setStroke((1f * dp).toInt().coerceAtLeast(1), 0x55E8B86D)
            }
            maxLines = 1
        }
        val metaPill = TextView(this).apply {
            textSize = 9.5f
            typeface = fBold
            letterSpacing = 0.08f
            setTextColor(0xFFF7F5F0.toInt())
            setPadding((8f * dp).toInt(), (4f * dp).toInt(), (8f * dp).toInt(), (4f * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 999f * dp
                setColor(0x88E8B86D.toInt())
            }
            maxLines = 1
        }
        val logoIv = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
        }
        val monoTv = TextView(this).apply {
            gravity = Gravity.CENTER
            textSize = 36f
            typeface = fBold
            setTextColor(0xFFF7F5F0.toInt())
            visibility = View.GONE
        }
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((12f * dp).toInt(), (10f * dp).toInt(), (12f * dp).toInt(), 0)
            addView(providerPill)
            addView(View(this@MainActivity), LinearLayout.LayoutParams(0, 1, 1f))
            addView(metaPill)
        }
        card.addView(topRow, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        card.addView(logoIv, FrameLayout.LayoutParams((132f * dp).toInt(), (74f * dp).toInt(), Gravity.CENTER).apply {
            topMargin = (8f * dp).toInt()
        })
        card.addView(monoTv, FrameLayout.LayoutParams((76f * dp).toInt(), (76f * dp).toInt(), Gravity.CENTER).apply {
            topMargin = (8f * dp).toInt()
        })
        val lp = FrameLayout.LayoutParams((238f * dp).toInt(), (132f * dp).toInt(), Gravity.END or Gravity.BOTTOM).apply {
            marginEnd = (24f * dp).toInt()
            bottomMargin = (70f * dp).toInt()
        }
        host.addView(card, lp)

        heroChannelSpotlight = card
        heroChannelSpotlightLogo = logoIv
        heroChannelSpotlightMono = monoTv
        heroChannelSpotlightProvider = providerPill
        heroChannelSpotlightMeta = metaPill
        return card
    }

    private fun hideChannelHeroExtras() {
        heroChannelSpotlight?.visibility = View.GONE
    }

    private fun updateChannelHeroSpotlight(ch: Channel?, accent: Int) {
        val showOnTab = tab in setOf(2, 6, 9, 10, 11, 12) || ch != null
        val card = ensureHeroChannelSpotlight() ?: return
        if (!showOnTab || BuildConfig.MOBILE || compact) {
            card.visibility = View.GONE
            return
        }
        card.visibility = View.VISIBLE
        val prov = providerHeroLabel(tab, ch)
        heroChannelSpotlightProvider?.text = prov
        val count = providerChannelCount(tab)
        val badgeText = when {
            ch != null -> ch.qualityTag.ifBlank { ChannelBranding.qualityDesignation(ch.name, ch.category) }
            count > 0 -> "$count CH"
            tab == 9 && !xtreamAccount().isConfigured -> "SIGN IN"
            else -> "LIVE"
        }
        heroChannelSpotlightMeta?.text = badgeText
        (card.background as? GradientDrawable)?.apply {
            colors = intArrayOf(Ui.mix(0xE6141620.toInt(), accent, 0.30f), 0xEB0E1017.toInt(), 0xF507080C.toInt())
            setStroke((1.2f * dp).toInt().coerceAtLeast(1), Ui.alpha(Ui.mix(accent, Accent.BRAND_LIGHT, 0.45f), 0.55f))
        }
        val logoIv = heroChannelSpotlightLogo ?: return
        val monoTv = heroChannelSpotlightMono ?: return
        if (ch == null) {
            logoIv.dispose()
            logoIv.visibility = View.VISIBLE
            monoTv.visibility = View.GONE
            logoIv.setImageResource(R.drawable.streamr_crest_only)
            return
        }
        val url = resolveChannelLogo(ch)
        if (url.isBlank()) {
            logoIv.dispose()
            logoIv.setImageDrawable(null)
            logoIv.visibility = View.GONE
            styleSpotlightMono(monoTv, ch, accent)
        } else {
            monoTv.visibility = View.GONE
            logoIv.visibility = View.VISIBLE
            logoIv.load(url) {
                crossfade(false)
                size(264, 148)
                listener(onError = { _, _ ->
                    if ((heroTile as? Tile.Ch)?.c?.key == ch.key) {
                        logoIv.visibility = View.GONE
                        styleSpotlightMono(monoTv, ch, accent)
                    }
                })
            }
        }
    }

    private fun styleSpotlightMono(monoTv: TextView, ch: Channel, accent: Int) {
        monoTv.visibility = View.VISIBLE
        monoTv.text = initials(ch.name)
        monoTv.background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(Ui.mix(accent, Color.WHITE, 0.2f), Accent.partner(accent))
        ).apply {
            shape = GradientDrawable.OVAL
            setStroke((1f * dp).toInt().coerceAtLeast(1), 0x66FFFFFF)
        }
    }

    /** Populates the interactive bottom-right quick-switch strip for JioTV, maxTV, Fusion, StarShare, Sports & ZEE5. */
    private fun updateChannelHeroCarousel(activeChannel: Channel?) {
        val strip = findViewById<LinearLayout>(R.id.heroCarouselStrip) ?: return
        if (BuildConfig.MOBILE || compact || tab !in setOf(2, 6, 9, 10, 11, 12)) {
            strip.visibility = View.GONE
            return
        }
        val pool = providerFeaturedPool(tab)
        if (pool.size < 2) {
            strip.visibility = View.GONE
            return
        }
        val same = heroCarouselMode == "channel" &&
            heroChannelCarouselItems.size == pool.size &&
            heroChannelCarouselItems.indices.all { heroChannelCarouselItems[it].key == pool[it].key }
        if (!same) {
            heroCarouselMode = "channel"
            heroChannelCarouselItems = pool
            heroChannelCarouselCards.clear()
            strip.removeAllViews()
            val cardW = (52f * dp).toInt()
            val cardH = (32f * dp).toInt()
            for (ch in pool) {
                val ac = accentOf(ch)
                val frame = FrameLayout(this).apply {
                    isFocusable = true
                    isClickable = true
                    clipToOutline = true
                    contentDescription = ch.name
                    Ui.clipRounded(this, 6f)
                    background = GradientDrawable(
                        GradientDrawable.Orientation.TL_BR,
                        intArrayOf(Ui.mix(0xFF141620.toInt(), ac, 0.35f), 0xFF0A0B10.toInt())
                    )
                }
                val chLogo = resolveChannelLogo(ch)
                if (chLogo.isNotBlank()) {
                    val iv = ImageView(this).apply {
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        val pad = (4f * dp).toInt()
                        setPadding(pad, pad, pad, pad)
                    }
                    iv.load(chLogo) { crossfade(false); size(120, 72) }
                    frame.addView(iv, FrameLayout.LayoutParams(-1, -1))
                } else {
                    frame.addView(TextView(this).apply {
                        text = initials(ch.name)
                        textSize = 11f
                        typeface = fBold
                        gravity = Gravity.CENTER
                        setTextColor(0xFFF7F5F0.toInt())
                    }, FrameLayout.LayoutParams(-1, -1))
                }
                val bar = View(this).apply {
                    tag = "progressBar"
                    setBackgroundColor(Accent.BRAND)
                    visibility = View.INVISIBLE
                }
                frame.addView(bar, FrameLayout.LayoutParams(-1, (2.5f * dp).toInt().coerceAtLeast(2), Gravity.BOTTOM))
                frame.setOnClickListener {
                    heroFilmFocus = false
                    setHero(Tile.Ch(ch), immediate = true)
                    styleChannelHeroCarousel(ch.key, focusedCard = it)
                }
                frame.setOnFocusChangeListener { v, focused ->
                    if (focused) {
                        heroFilmFocus = false
                        setHero(Tile.Ch(ch), immediate = true)
                    }
                    val liveKey = (heroTile as? Tile.Ch)?.c?.key.orEmpty()
                    styleChannelHeroCarousel(liveKey, focusedCard = if (focused) v else null)
                }
                heroChannelCarouselCards += frame
                strip.addView(frame, LinearLayout.LayoutParams(cardW, cardH).apply { marginStart = (4f * dp).toInt() })
            }
        }
        strip.visibility = View.VISIBLE
        styleChannelHeroCarousel(activeChannel?.key.orEmpty())
    }

    private fun styleChannelHeroCarousel(activeKey: String, focusedCard: View? = null) {
        for (i in heroChannelCarouselCards.indices) {
            val card = heroChannelCarouselCards[i] as? FrameLayout ?: continue
            val item = heroChannelCarouselItems.getOrNull(i) ?: continue
            val selected = item.key == activeKey
            val focused = focusedCard === card || card.isFocused
            val ring = (card.foreground as? GradientDrawable) ?: GradientDrawable().also {
                it.cornerRadius = 6f * dp
                it.setColor(Color.TRANSPARENT)
                card.foreground = it
            }
            ring.setStroke(
                ((if (focused || selected) 2f else 1f) * dp).toInt().coerceAtLeast(1),
                when {
                    focused -> 0xFFFFFFFF.toInt()
                    selected -> Accent.BRAND_LIGHT
                    else -> 0x44FFFFFF
                }
            )
            card.alpha = if (selected || focused) 1f else 0.72f
            card.scaleX = if (focused) 1.12f else if (selected) 1.05f else 1f
            card.scaleY = if (focused) 1.12f else if (selected) 1.05f else 1f
            card.findViewWithTag<View>("progressBar")?.visibility = if (selected) View.VISIBLE else View.INVISIBLE
        }
    }

    /** A restrained scale lift and bright focus ring, with no blur pass on low-memory TV hardware. */
    /** The design file's focus state: 1.06 scale on a 250 ms fast-out-slow-in curve, lifted off the shelf. */
    private val focusInterpolator = android.view.animation.PathInterpolator(0.2f, 0.8f, 0.2f, 1f)
    private fun focusAnim(x: View, f: Boolean, color: Int = Accent.BRAND_LIGHT) {
        val isHero = x.id == R.id.heroMedia || x.id == R.id.heroCard2
        val targetScale = when {
            isHero -> 1.015f
            lowEnd -> 1.03f
            else -> 1.05f
        }
        val lift = if (isHero) 4f else if (lowEnd) 6f else 10f
        Motion.focus(x, f, scale = targetScale, liftDp = lift, glow = color)
    }
    /**
     * Rows without focus step back so the active row reads first. Only the row's title steps back:
     * fading the whole row put it in an offscreen layer that clipped the tiles' glow into a hard dark band over the channels.
     */
    private fun dimRows() {
        val inRows = rowsView.hasFocus()
        for (i in 0 until rowsView.childCount) {
            val c = rowsView.getChildAt(i)
            val a = if (!inRows || c.hasFocus()) 1f else 0.45f
            for (id in intArrayOf(R.id.rowTitle, R.id.rowCount)) {
                val t = c.findViewById<View>(id) ?: continue
                if (t.alpha != a) {
                    if (constrainedDevice) {
                        t.animate().cancel()
                        t.alpha = a
                    } else {
                        t.animate().alpha(a).setDuration(120).start()
                    }
                }
            }
        }
    }
    private fun focusRowAt(pos: Int) {
        val holder = rowsView.findViewHolderForAdapterPosition(pos) ?: return
        val rv = holder.itemView.findViewById<RecyclerView>(R.id.rowList) ?: return
        val lm = rv.layoutManager as? LinearLayoutManager ?: return
        val first = lm.findFirstCompletelyVisibleItemPosition().coerceAtLeast(0)
        (lm.findViewByPosition(first) ?: rv.getChildAt(0))?.requestFocus()
    }
    private fun isInside(v: View, parent: View): Boolean {
        var p: ViewParent? = v.parent
        while (p != null) { if (p === parent) return true; p = p.parent }
        return false
    }
    private val WHITESPACE_REGEX = Regex("\\s+")
    private val INITIALS_PREFIX_RX = Regex("""^\s*(?:\[?[A-Za-z]{2,3}\]?\s*[:|\-/]\s*)""")
    private val INITIALS_QUALITY_RX = Regex("""^(?:4K|UHD|FHD|HD|SD|HEVC|VIP|RAW)\b[\s:|/-]*""", RegexOption.IGNORE_CASE)
    private val INITIALS_SKIP_RX = Regex("""^(4K|UHD|FHD|HD|SD|HEVC)$""", RegexOption.IGNORE_CASE)
    private fun accentOf(key: String) = accents[key] ?: Accent.BRAND
    private fun accentOf(ch: Channel): Int = accents[ch.key] ?: Accent.fromName(ch.name).also {
        if (accents.size < 4096) accents[ch.key] = it
    }
    private fun extractAccent(key: String, d: android.graphics.drawable.Drawable, cb: (Int) -> Unit) {
        accents[key]?.let { cb(it); return }
        Accent.from(d) { c -> if (accents.size < 4096) accents[key] = c; cb(c) }
    }
    private fun str(o: JSONObject, k: String) = if (o.isNull(k)) "" else o.optString(k, "")
    private fun initials(n: String): String {
        val cleaned = n.trim()
            .replace(INITIALS_PREFIX_RX, "")
            .replace(INITIALS_QUALITY_RX, "")
            .trim()
            .ifBlank { n.trim() }
        val w = cleaned.split(WHITESPACE_REGEX).filter { it.isNotEmpty() && !INITIALS_SKIP_RX.matches(it) }
            .ifEmpty { cleaned.split(WHITESPACE_REGEX).filter { it.isNotEmpty() } }
        return (if (w.size >= 2) "${w[0].first()}${w[1].first()}" else cleaned.take(2)).uppercase()
    }
    private fun resolveChannelLogo(ch: Channel): String {
        ch.cachedLogo?.let { return it }
        return ChannelBranding.resolveLogo(ch.logo, ch.id, ch.name).also { ch.cachedLogo = it }
    }

    private fun resolveChannelFallbackLogo(ch: Channel): String {
        ch.cachedFallbackLogo?.let { return it }
        return ChannelBranding.lookupVerifiedLogo(ch.name)
            .ifBlank { ExternalEpg.logoFor(ch.id, ch.name) }
            .also { ch.cachedFallbackLogo = it }
    }

    /** Channel logo, or a coloured monogram when the channel has no logo (all of V2). */
    private fun bindLogo(img: ImageView, mono: TextView, ch: Channel) {
        val url = resolveChannelLogo(ch)
        val fallback = ChannelBranding.lookupVerifiedLogo(ch.name).ifBlank { ExternalEpg.logoFor(ch.id, ch.name) }
        if (url.isBlank()) {
            img.setImageDrawable(null); img.visibility = View.GONE
            mono.visibility = View.VISIBLE; mono.text = initials(ch.name); mono.setTextColor(accentOf(ch))
        } else {
            mono.visibility = View.GONE; img.visibility = View.VISIBLE
            img.load(url) {
                crossfade(true)
                listener(onError = { _, _ ->
                    if (url != fallback && fallback.isNotBlank()) {
                        img.load(fallback) {
                            crossfade(true)
                            listener(onError = { _, _ ->
                                img.setImageDrawable(null); img.visibility = View.GONE
                                mono.visibility = View.VISIBLE; mono.text = initials(ch.name); mono.setTextColor(accentOf(ch))
                            })
                        }
                    } else {
                        img.setImageDrawable(null); img.visibility = View.GONE
                        mono.visibility = View.VISIBLE; mono.text = initials(ch.name); mono.setTextColor(accentOf(ch))
                    }
                })
            }
        }
    }

    /**
     * GET with quick retries: the API answers 502 now and then when its upstream blinks, and
     * that used to surface straight away as a failed channel.
     */
    private val mainHttpClient by lazy {
        okhttp3.OkHttpClient.Builder()
            .dns(CatalogDns(fallbackDns = GoogleDohDns()))
            .connectTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(18, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(24, java.util.concurrent.TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private fun get(u: String, tries: Int = 3, ua: String = UA, accept: String = "application/json"): String {
        var last: Exception? = null
        for (n in 1..tries) {
            try {
                val req = okhttp3.Request.Builder()
                    .url(u)
                    .header("User-Agent", ua)
                    .header("Accept", accept)
                    .build()
                mainHttpClient.newCall(req).execute().use { resp ->
                    val code = resp.code
                    if (code in 200..299) return resp.body?.string().orEmpty()
                    last = ApiException(code)
                    if (code in 400..499 && code != 408 && code != 429) return@use
                }
                if (last is ApiException && (last as ApiException).code in 400..499 &&
                    (last as ApiException).code != 408 && (last as ApiException).code != 429
                ) break
            } catch (e: IOException) { last = e }
            if (n < tries) Thread.sleep(600L * n)
        }
        throw last ?: IOException("no response")
    }
    private fun why(e: Throwable): String = when {
        e is ApiException && e.code == 404 -> "no live stream for this channel right now"
        e is ApiException && e.code == 400 -> "unknown channel"
        e is ApiException && e.code >= 500 -> "the TG TV server is busy (HTTP ${e.code}), try again in a moment"
        e is ApiException -> "HTTP ${e.code}"
        e is java.net.UnknownHostException -> "the server's address did not resolve (DNS)"
        e is java.net.SocketTimeoutException -> "the server did not answer in time"
        e is java.net.ConnectException -> "the server refused the connection"
        else -> e.message ?: e.javaClass.simpleName
    }

    // ---------- data ----------
    private fun cacheFile(n: String) = File(filesDir, n)
    private fun readCache(n: String): String? = try { cacheFile(n).takeIf { it.exists() }?.readText() } catch (e: Exception) { null }
    private fun writeCache(n: String, s: String) { try { cacheFile(n).writeText(s) } catch (_: Exception) {} }

    private fun parseV1(json: String): List<Channel> {
        val arr = JSONObject(json).getJSONArray("channels")
        val raw = (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = str(o, "id"); val name = str(o, "name").trim()
            if (id.isEmpty() || name.isEmpty()) null
            else Channel(id, name, str(o, "category").ifBlank { "Other" }, str(o, "logo"))
        }
        // The feed prepends ephemeral event streams that bury the stable channels, match no portal
        // and vanish overnight. They stay out — unless they are all there is, in which case filtering
        // would nuke the section on a heuristic.
        return raw.filterNot { PortalFallback.isEventStream(it.id) }.ifEmpty { raw }
    }
    private fun parseGioJson(json: String): List<Channel> {
        val body = json.trim().removePrefix("\uFEFF")
        val arr = JSONArray(if (body.startsWith('[')) body else "[$body]")
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = str(o, "id")
            val name = str(o, "name").trim()
            if (id.isEmpty() || name.isEmpty() || !id.matches(Regex("[0-9]{1,10}")) || name.contains("join telegram", true)) null
            else Channel(id, name, str(o, "category").ifBlank { "Other" }, str(o, "logo"))
        }
    }
    private fun mergeLiveCatalogs(gioList: List<Channel>, v1List: List<Channel>): List<Channel> {
        if (gioList.isEmpty()) return v1List
        if (v1List.isEmpty()) return gioList
        val out = LinkedHashMap<String, Channel>(gioList.size + v1List.size)
        for (c in gioList) out.putIfAbsent(c.id, c)
        for (c in v1List) out.putIfAbsent(c.id, c)
        return out.values.toList()
    }
    private fun parseV2(json: String): List<Channel> {
        val arr = JSONObject(json).getJSONArray("channels")
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = str(o, "id"); val name = str(o, "name").trim()
            if (id.isEmpty() || name.isEmpty()) null
            else {
                val first = name.first().uppercaseChar()
                Channel(id, name, str(o, "category").ifBlank { if (first.isLetter()) first.toString() else "#" }, str(o, "logo"), true)
            }
        }.sortedBy { it.name.lowercase() }
    }
    /** Channels without a logo to sample get a stable colour from their name, capped so 35k playlists stay 0ms. */
    private fun seedAccents(list: List<Channel>) {
        var seeded = 0
        for (c in list) {
            if (c.logo.isBlank() && accents.size < 4096) {
                accents[c.key] = Accent.fromName(c.name)
                if (++seeded >= 300) break
            }
        }
    }

    private fun applyV1(list: List<Channel>) {
        v1CatalogLoaded = true
        if (list == all) return
        all = list; seedAccents(list); updateStatus()
        list.firstOrNull()?.let { TgServers.refreshSite(it.id) }
        if (tab == 0) { refreshRows(); if (intro.visibility != View.VISIBLE && currentFocus == null) rowsView.requestFocus() }
        if (searchShown) updateResults()
    }
    private fun applyV2(list: List<Channel>) {
        v2CatalogLoaded = true
        if (list == allV2) return
        allV2 = list; seedAccents(list); updateStatus()
        if (tab == 1) { refreshRows(); if (intro.visibility != View.VISIBLE && currentFocus == null) rowsView.requestFocus() }
        if (searchShown) updateResults()
    }
    private fun updateStatus() {
        val msg = when { tab == 0 && all.isEmpty() -> v1Msg; tab == 1 && allV2.isEmpty() -> "Loading 24/7 channels…"
            tab == 2 && allJio.isEmpty() -> jioMsg
            tab == 5 && tataJio.isEmpty() -> tataMsg
            tab == 6 && allPortal.isEmpty() -> portalMsg
            tab == 10 && allPortal2.isEmpty() -> portal2Msg
            tab == 11 && allSonySports.isEmpty() -> sonySportsMsg
            tab == 12 && allZee5.isEmpty() -> zee5Msg
            tab == 7 && allPlaylist.isEmpty() -> playlistMsg
            tab == 9 && xtreamNeedsStatus() -> xtreamMsg
            tab == 8 && ogRows.isEmpty() -> {
                if (ogLoading) "Loading OG catalogue…"
                else ogError?.let { "Couldn't load OG catalogue ($it). Select this tab again to retry." }
                    ?: "Couldn't load OG catalogue. Select this tab again to retry."
            }
            (tab == 3 || tab == 4) && vodRowsFor(tab).isEmpty() -> {
                val idx = tab - 3; val w = if (tab == 4) "series" else "movies"
                if (vodLoading[idx]) "Loading $w…"
                else vodError[idx]?.let { "Couldn't load $w ($it). Select this tab again to retry." }
                    ?: "Couldn't load $w. Select this tab again to retry."
            }
            else -> "" }
        status.text = msg; status.visibility = if (msg.isEmpty()) View.GONE else View.VISIBLE
        updateFlixBadge()
    }

    /** Populate the home-only trending strip from the existing TMDB catalogue without blocking the intro or live list. */
    private fun loadHomeTrending() {
        if (trendingLoading || trendingTitles.isNotEmpty()) return
        trendingLoading = true
        submit(io) {
            // Paint cached catalog immediately so Home Trending never stalls waiting for TMDB network shelves.
            val diskCached = try { ElfuraClient.catalog(Movies.diskDir).movies.take(20) } catch (_: Exception) { emptyList() }
            if (diskCached.isNotEmpty()) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed && trendingTitles.isEmpty()) {
                        trendingTitles = diskCached
                        if (tab == 0) refreshRowsKeepFocus(requestFocus = false)
                    }
                }
            }
            val loaded = try { Movies.shelf(Movies.MOVIE_SHELVES.first()).take(20) } catch (_: Exception) { emptyList() }
                .ifEmpty { diskCached }
            runOnUiThread {
                trendingLoading = false
                trendingFailed = loaded.isEmpty()
            if (!isFinishing && !isDestroyed) {
                if (loaded.isNotEmpty()) trendingTitles = loaded
                if (tab == 0) {
                    scheduleRefreshRowsKeepFocus()
                    // The shelf painted on a fallback hero; the films replace it as soon as they exist,
                    // unless a card already owns the hero because the viewer is browsing.
                    val focus = currentFocus
                    if (loaded.isNotEmpty() && !heroCollapsed && (focus == null || !isInside(focus, rowsView))) {
                        setHero(Tile.Mv(loaded.first()), immediate = true)
                        if (loaded.size > 1) setHero2(Tile.Mv(loaded[1]), immediate = true)
                    }
                    scheduleHeroRotation(reset = true)
                }
            }
            }
        }
    }

    /** Loads saved channel caches and network lists strictly off the main UI thread so startup never stalls. */
    private fun loadChannels() {
        lastRefresh = System.currentTimeMillis()
        v1Msg = "Loading channels…"; updateStatus()
        submit(io) {
            val cachedGioRaw = readCache("giotv_jstr4web.json")
            if (!cachedGioRaw.isNullOrBlank()) TgServers.seedJjtvCatalog(cachedGioRaw)
            val cachedGio = cachedGioRaw?.let { runCatching { parseGioJson(it) }.getOrNull() }.orEmpty()
            val cachedV1 = readCache("v1.json")?.let { runCatching { parseV1(it) }.getOrNull() }.orEmpty()
            val cachedM3u = if (cachedV1.isEmpty()) {
                readCache("playlist_m3u.txt")?.let { body ->
                    runCatching {
                        M3uPlaylist.parse(body).map { e ->
                            Channel(e.tvgId.ifBlank { e.id }, e.name, e.group.ifBlank { "Other" }, e.logo)
                        }
                    }.getOrNull()
                }.orEmpty()
            } else emptyList()
            val initialMerged = mergeLiveCatalogs(cachedGio, cachedV1.ifEmpty { cachedM3u })
            if (initialMerged.isNotEmpty()) {
                runOnUiThread { if (!isFinishing && !isDestroyed && all.isEmpty()) applyV1(initialMerged) }
            }
            readCache("v2.json")?.let { cached ->
                runCatching { parseV2(cached) }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { v2Cached ->
                    runOnUiThread { if (!isFinishing && !isDestroyed && allV2.isEmpty()) applyV2(v2Cached) }
                }
            }

            var gioList: List<Channel> = cachedGio
            var v1List: List<Channel> = cachedV1.ifEmpty { cachedM3u }
            var lastErr: Exception? = null
            try {
                val gioJson = get("${JjtvResolver.SITE}/jstr4web.json")
                val parsed = parseGioJson(gioJson)
                if (parsed.isNotEmpty()) {
                    writeCache("giotv_jstr4web.json", gioJson)
                    TgServers.seedJjtvCatalog(gioJson)
                    gioList = parsed
                    val mergedNow = mergeLiveCatalogs(gioList, v1List)
                    runOnUiThread { if (!isFinishing && !isDestroyed) applyV1(mergedNow) }
                }
            } catch (e: Exception) { lastErr = e }
            try {
                val j = get(BASE, tries = 1); val parsed = parseV1(j)
                if (parsed.isNotEmpty()) {
                    writeCache("v1.json", j)
                    v1List = parsed
                }
            } catch (e: Exception) {
                if (lastErr == null) lastErr = e
                // livetvbytg may return 502 on /api/public/channels while /api/public/playlist.m3u carries the full channel catalog.
                runCatching {
                    val m3uBody = get(PLAYLIST_URL, tries = 2, accept = "*/*")
                    if (m3uBody.isNotBlank()) {
                        writeCache("playlist_m3u.txt", m3uBody)
                        val parsedM3u = M3uPlaylist.parse(m3uBody).map { e ->
                            Channel(e.tvgId.ifBlank { e.id }, e.name, e.group.ifBlank { "Other" }, e.logo)
                        }
                        if (parsedM3u.isNotEmpty()) v1List = parsedM3u
                    }
                }
            }
            val merged = mergeLiveCatalogs(gioList, v1List)
            if (merged.isNotEmpty()) {
                runOnUiThread { if (!isFinishing && !isDestroyed) applyV1(merged) }
            } else {
                val err = lastErr ?: IOException("empty channel list")
                runOnUiThread {
                    if (!isFinishing && !isDestroyed && all.isEmpty()) {
                        v1Msg = "Channels didn't load (${why(err)}). Check the connection and reopen the app."
                        updateStatus()
                    }
                }
            }
        }
        submit(io) {
            try {
                val j = get(BASE_V2, tries = 1); val list = parseV2(j)
                if (list.isEmpty()) throw IOException("empty list")
                writeCache("v2.json", j)
                runOnUiThread { if (!isFinishing && !isDestroyed) applyV2(list) }
            } catch (_: Exception) {}
        }
    }

    private fun pool() = when (tab) { 1 -> allV2; 2 -> allJio; 5 -> tataJio; 6 -> visiblePortalChannels(); 7 -> allPlaylist; 9 -> visibleXtreamChannels(); 10 -> visiblePortal2Channels(); 11 -> allSonySports; 12 -> allZee5; else -> all }

    /** Loads the JioTV m3u8 playlist and builds a channel catalogue from it. */
    /**
     * The site's second list, loaded on its own thread. It used to run after the JioTV list in the same
     * coroutine, so a slow JioTV fetch kept the TATA tab empty for the whole of it.
     */
    private fun loadTataChannels() {
        if (tataLoaded) return
        tataLoaded = true
        submit(io) {
            try {
                val tata = TgServers.tataCatalogue().map { e ->
                    Channel(e.id, e.name, e.category.ifBlank { "Other" }, e.logo, v2 = false, jio = true)
                }
                runOnUiThread { if (tata.isNotEmpty()) applyTata(tata) else tataMsg = "TATA list is empty."; if (tab == 5) updateStatus() }
            } catch (e: Exception) {
                runOnUiThread {
                    tataLoaded = false
                    if (tataJio.isEmpty()) {
                        tataMsg = "TATA didn't load (${why(e)}). Select this tab again to retry."
                        if (tab == 5) updateStatus()
                    }
                }
            }
        }
    }

    private fun loadJioChannels() {
        if (jioCatalogLoaded || jioInFlight) return
        jioInFlight = true
        jioMsg = "Loading JioTV channels…"; updateStatus()
        submit(io) {
            // The list that answered last time is on disk: put the section up from it immediately, then let the
            // network replace it. This is what made 4.9.61 feel instant and this section feel slow.
            if (allJio.isEmpty()) {
                    val cached = try { TgServers.cachedJioCatalogue() } catch (_: Exception) { emptyList() }
                    if (cached.isNotEmpty()) {
                        val channels = cached.filter { PortalLanguages.keepsJio(it) }.map { e ->
                            Channel(e.id, e.name, e.category.ifBlank { "Other" }, e.logo, v2 = false, jio = true)
                        }
                        if (channels.isNotEmpty()) {
                            seedAccents(channels)
                            runOnUiThread { applyJio(channels, fromCache = true) }
                        }
                    }
                }
                // The site's two lists are independent: one being refused must not take the other with it.
                try {
                    val entries = TgServers.jioCatalogue()
                    val channels = entries.filter { PortalLanguages.keepsJio(it) }.map { e ->
                        Channel(e.id, e.name, e.category.ifBlank { "Other" }, e.logo, v2 = false, jio = true)
                    }
                    require(channels.isNotEmpty()) { "empty JioTV playlist" }
                    seedAccents(channels)
                    runOnUiThread { applyJio(channels) }
            } catch (e: Exception) {
                runOnUiThread {
                    jioInFlight = false
                    if (allJio.isEmpty() && !jioRetried) {
                        // One quiet retry, because a TV link that is barely moving drops the first request.
                        jioRetried = true; jioCatalogLoaded = false
                        jioMsg = "Loading JioTV channels…"; updateStatus()
                        jioInFlight = false
                        if (!isFinishing && !isDestroyed) ui.postDelayed({ loadJioChannels() }, 5_000)
                    } else if (allJio.isEmpty()) {
                        jioMsg = "JioTV channels didn't load (${why(e)}). Check the connection and reopen the app."
                        updateStatus()
                    }
                }
            }
        }
    }

    private fun applyTata(list: List<Channel>) {
        if (list == tataJio) return
        tataJio = list; seedAccents(list); rebuildChannelIndexAsync()
        if (tab == 5) { refreshRows(); updateStatus() } else updateStatus()
        if (searchShown) updateResults()
    }

    /** Quick playlist switcher across all Live TV sources (Allinone, 24/7, JioTV, TATA, maxTV, TG TV, StarShare). */
    private fun playlistSwitcherRow(): Row = Row(
        title = "Playlists",
        tiles = listOf(
            Tile.Action("Allinone Live\nMain live shelf", active = tab == 0) { switchTab(0) },
            Tile.Action("Sony & Sports\nSonyLIV + Live Sports", active = tab == 11) { switchTab(11) },
            Tile.Action("ZEE5\nZee channels · native", active = tab == 12) { switchTab(12) },
            Tile.Action("maxTV Playlist\nStalker live TV", active = tab == 6) { switchTab(6) },
            Tile.Action("Fusion Playlist\nYour own portal", active = tab == 10) { switchTab(10) },
            Tile.Action("StarShare\nXtream Live + VOD", active = tab == 9) { switchTab(9) },
            Tile.Action("JioTV Playlist\nNative ClearKey", active = tab == 2) { switchTab(2) },
            Tile.Action("TATA Playlist\nTATA Play channels", active = tab == 5) { switchTab(5) },
            Tile.Action("TG TV Playlist\nM3U direct streams", active = tab == 7) { switchTab(7) },
            Tile.Action("24/7 Channels\nAlways-on shelf", active = tab == 1) { switchTab(1) },
            Tile.Action("Downloads\nOffline movies & series") { showDownloadsDialog() }
        )
    )

    private fun showDownloadsDialog() {
        val entries = VodDownloads.list(this)
        if (entries.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Downloads")
                .setMessage("No downloaded movies or episodes yet. Open any movie or episode and tap Download in the player.")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        val labels = entries.map { e ->
            val tag = if (e.isSeries) "S${e.season}E${e.episode}" else "Movie"
            "${e.name} ($tag · ${e.quality.ifBlank { e.format }}) — ${e.statusLabel()}"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Downloads (${entries.size})")
            .setItems(labels) { _, which ->
                val entry = entries[which]
                when {
                    entry.isReadyVerified() -> {
                        val m = Movies.Title(
                            imdb = "dl:${entry.id}", tmdb = entry.tmdb, type = entry.type,
                            name = entry.name, poster = entry.poster, background = entry.poster,
                            logo = "", year = "Downloaded", rating = entry.quality,
                            genres = listOf(entry.server.ifBlank { "Offline" }), description = entry.filePath
                        )
                        MoviePlayerActivity.open(
                            this, m, season = entry.season, episode = entry.episode,
                            episodes = emptyList(), provider = FrostProvider.OG.id,
                            directUrls = listOf(android.net.Uri.fromFile(entry.file()).toString()),
                            directLabels = listOf("Downloaded · ${entry.quality.ifBlank { "Offline" }}")
                        )
                    }
                    entry.isFailed || entry.status == VodDownloads.STATUS_COMPLETED -> {
                        AlertDialog.Builder(this)
                            .setTitle(entry.name)
                            .setMessage("Download failed${if (entry.error.isNotBlank()) ": ${entry.error}" else "."}\n\nRetry using the saved source or remove this entry?")
                            .setPositiveButton("Retry") { _, _ ->
                                if (VodDownloads.retry(this, entry)) {
                                    Toast.makeText(this, "Retrying ${entry.name}…", Toast.LENGTH_SHORT).show()
                                } else {
                                    Toast.makeText(this, "Open the movie and tap Download again.", Toast.LENGTH_SHORT).show()
                                }
                                if (vodTab) refreshRows()
                            }
                            .setNeutralButton("Delete") { _, _ ->
                                VodDownloads.remove(this, entry.id)
                                if (vodTab) refreshRows()
                            }
                            .setNegativeButton("Close", null)
                            .show()
                    }
                    else -> {
                        AlertDialog.Builder(this)
                            .setTitle(entry.name)
                            .setMessage(entry.statusLabel())
                            .setNeutralButton("Cancel download") { _, _ ->
                                VodDownloads.cancel(this, entry.id)
                                if (vodTab) refreshRows()
                            }
                            .setPositiveButton("Keep running", null)
                            .show()
                    }
                }
            }
            .setNeutralButton("Clear All") { _, _ ->
                entries.forEach { VodDownloads.remove(this, it.id) }
                Toast.makeText(this, "Downloads cleared", Toast.LENGTH_SHORT).show()
                if (vodTab) refreshRows()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    /** The site's second list, on its own tab: the site's order, then one row per category it declares. */
    private fun tataRows(list: List<Channel>): List<Row> = buildList {
        add(playlistSwitcherRow())
        if (list.isEmpty()) return@buildList
        add(Row("TATA · Playlist", featuredChannels(list).map { Tile.Ch(it) }))
        add(Row(FAV, favTiles()))
        addAll(recentRow())
        addAll(list.groupBy { it.category }.toSortedMap().map { (name, items) -> Row("TATA · $name", items.take(100).map { Tile.Ch(it) }) })
    }

    /**
     * Pure background helper that filters & groups large IPTV playlists (StarShare / maxTV) completely off
     * the UI thread so `switchTab` and `refreshRows` run in O(1) on the main thread.
     */
    private fun computeChannelSlice(
        raw: List<Channel>,
        mode: Int,
        maxPerRow: Int = 100
    ): Triple<List<Channel>, List<Channel>, List<Row>> {
        if (raw.isEmpty()) return Triple(emptyList(), emptyList(), emptyList())
        val primary = raw.filter { XtreamClient.keepsByFilter(it.name, it.category, mode) }
        val visible = if (primary.isNotEmpty() || mode == XtreamClient.FILTER_ALL) {
            primary
        } else {
            raw.filter { XtreamClient.keepsEnglishOrHindi(it.name, it.category) }.ifEmpty { raw }
        }
        val featured = featuredChannels(visible).take(40)
        val grouped = visible.groupBy { XtreamClient.displayCategoryName(it.category) }
        val orderedCats = grouped.keys.sortedWith(compareBy({ XtreamClient.categoryRank(it) }, { it.lowercase() }))
        val builtRows = ArrayList<Row>(orderedCats.size.coerceAtMost(80) + 1)
        val indSports = IndianSports.filterAndSort(
            items = raw,
            nameOf = { it.name },
            categoryOf = { it.category },
            qualityOf = { it.qualityTag }
        )
        if (indSports.isNotEmpty()) {
            builtRows += Row("Indian Sports (No English)", indSports.take(120).map { Tile.Ch(it) })
        }
        for (cat in orderedCats.take(80)) {
            val items = grouped[cat].orEmpty()
            if (items.isNotEmpty()) {
                builtRows += Row(cat, items.take(maxPerRow).map { Tile.Ch(it) })
            }
        }
        return Triple(visible, featured, builtRows)
    }

    private fun portalCacheDir() = File(filesDir, "portal")

    /**
     * Pure background helper for maxTV Stalker channels: uses `PortalLanguages.keeps` in English & Hindi
     * mode (matching the working maxTV catalogue filter) and preserves portal genre rows cleanly off-UI.
     */
    private fun computePortalSlice(
        raw: List<Channel>,
        mode: Int,
        maxPerRow: Int = 100
    ): Triple<List<Channel>, List<Channel>, List<Row>> {
        if (raw.isEmpty()) return Triple(emptyList(), emptyList(), emptyList())
        val primary = when (mode) {
            XtreamClient.FILTER_ALL -> raw
            XtreamClient.FILTER_INDIAN_HINDI -> raw.filter { XtreamClient.keepsByFilter(it.name, it.category, mode) }
            else -> raw.filter { PortalLanguages.keeps(it.name, it.category) }
        }
        val visible = primary.ifEmpty { raw.filter { PortalLanguages.keeps(it.name, it.category) }.ifEmpty { raw } }
        val featured = featuredChannels(visible).take(40)
        val grouped = LinkedHashMap<String, MutableList<Channel>>()
        for (ch in visible) {
            val cat = ch.category.trim().ifEmpty { "maxTV" }
            grouped.getOrPut(cat) { ArrayList() }.add(ch)
        }
        val orderedCats = grouped.keys.sortedWith(compareBy({ XtreamClient.categoryRank(it) }, { it.lowercase() }))
        val builtRows = ArrayList<Row>(orderedCats.size.coerceAtMost(80) + 1)
        val indSports = IndianSports.filterAndSort(
            items = raw,
            nameOf = { it.name },
            categoryOf = { it.category },
            qualityOf = { it.qualityTag }
        )
        if (indSports.isNotEmpty()) {
            builtRows += Row("Indian Sports (No English)", indSports.take(120).map { Tile.Ch(it) })
        }
        for (cat in orderedCats.take(80)) {
            val items = grouped[cat].orEmpty()
            if (items.isNotEmpty()) {
                builtRows += Row(cat, items.take(maxPerRow).map { Tile.Ch(it) })
            }
        }
        return Triple(visible, featured, builtRows)
    }

    private fun mapStalkerChannels(
        account: StalkerAccount,
        listed: List<StalkerChannel>,
        genres: Map<String, String>,
        portalId: Int = 0
    ): List<Channel> = listed.map { c ->
        val rawLogo = c.logo.trim()
        val explicitLogo = when {
            rawLogo.isBlank() -> ""
            rawLogo.startsWith("http://", true) || rawLogo.startsWith("https://", true) -> rawLogo
            rawLogo.startsWith("/") -> account.origin + rawLogo
            "/" in rawLogo -> "${account.origin}/$rawLogo"
            else -> "${account.origin}/stalker_portal/misc/logos/320/$rawLogo"
        }
        val rawCat = StalkerProtocol.categoryFor(genres, c.genre, c.name)
        Channel(
            id = c.id,
            name = ChannelBranding.cleanChannelName(c.name, rawCat),
            category = ChannelBranding.cleanCategory(rawCat, c.name),
            logo = ChannelBranding.resolveLogo(explicitLogo, c.id, c.name),
            portal = true,
            cmd = c.cmd,
            portalId = portalId
        ).apply { qualityTag = ChannelBranding.qualityDesignation(c.name, rawCat) }
    }

    /** Fast O(1) UI-thread accessor — filtering always happens off the main thread. */
    private fun visiblePortalChannels(): List<Channel> = portalVisibleCached
    private fun visiblePortal2Channels(): List<Channel> = portal2VisibleCached

    private fun togglePortalFilter() {
        portalFilterMode = (portalFilterMode + 1) % 3
        prefs.edit().putInt("portal_filter_mode_v2", portalFilterMode).apply()
        Toast.makeText(this, "maxTV filter: ${XtreamClient.filterLabel(portalFilterMode)}", Toast.LENGTH_SHORT).show()
        val snapshot = allPortal
        val snapshot2 = allPortal2
        val targetMode = portalFilterMode
        submit(portalIo) {
            val slice = computePortalSlice(snapshot, targetMode, maxPerRow = 250)
            seedAccents(slice.second)
            val slice2 = computePortalSlice(snapshot2, targetMode, maxPerRow = 250)
            seedAccents(slice2.second)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                portalVisibleCached = slice.first
                portalFeaturedCached = slice.second
                portalCategoryRowsCached = slice.third
                portal2VisibleCached = slice2.first
                portal2FeaturedCached = slice2.second
                portal2RowsCached = slice2.third
                if (tab == 6 || tab == 10) { refreshRows(); rowsView.scrollToPosition(0) }
                else if (tab == 0) refreshRowsKeepFocus(requestFocus = false)
            }
        }
    }

    /**
     * The maxTV section: a Stalker portal playlist. Runs on its dedicated `portalIo` executor so startup
     * catalogue downloads never starve it, and caches on disk for instant cold start.
     */
    private fun loadPortalChannels(force: Boolean = false) {
        if (force) { portalRetried = false; portalGenreRetried = false }
        if ((portalLoaded && !force) || portalInFlight) return
        portalGenreToken++
        portalInFlight = true
        portalMsg = "Loading maxTV channels…"
        if (tab == 6) updateStatus()
        submit(portalIo) {
            val account = stalkerAccount()
            // Paint disk-cached maxTV playlist first if memory is empty.
            if (allPortal.isEmpty() && !force) {
                val (cachedList, cachedGenres) = StalkerProtocol.loadCache(portalCacheDir(), account.cacheKey)
                if (cachedList.isNotEmpty()) {
                    val mapped = mapStalkerChannels(account, cachedList, cachedGenres)
                    val slice = computePortalSlice(mapped, portalFilterMode, maxPerRow = 250)
                    seedAccents(slice.second)
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed && allPortal.isEmpty()) {
                            allPortal = mapped
                            portalGenres = cachedGenres
                            portalVisibleCached = slice.first
                            portalFeaturedCached = slice.second
                            portalCategoryRowsCached = slice.third
                            if (tab == 6) refreshRows() else if (tab == 0) refreshRowsKeepFocus(requestFocus = false)
                        }
                    }
                }
            }
            try {
                val portal = newPortal()
                val listed = portal.channels()
                rememberPortalEndpoint(portal)
                val genres = runCatching { portal.genres() }.getOrDefault(emptyMap())
                if (listed.isNotEmpty()) {
                    StalkerProtocol.saveCache(portalCacheDir(), account.cacheKey, listed, genres)
                }
                val channels = mapStalkerChannels(account, listed, genres)
                val slice = computePortalSlice(channels, portalFilterMode, maxPerRow = 250)
                seedAccents(slice.second)
                // The genre table is a tiny call next to a ~20 MB catalogue: when it alone comes back
                // empty, one cheap re-fetch saves the tab from a single giant fallback row.
                if (listed.isNotEmpty() && genres.isEmpty() && !portalGenreRetried) {
                    portalGenreRetried = true
                    schedulePortalGenreRefetch(account, listed, portalGenreToken)
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    portalInFlight = false; portalLoaded = channels.isNotEmpty()
                    portalGenres = genres
                    portalMsg = if (channels.isEmpty()) "maxTV returned no channels. Tap Portal Settings to check URL/MAC." else ""
                    applyPortal(channels, slice)
                }
            } catch (e: Exception) {
                // Drop any stale remembered endpoint so the next attempt performs full Stalker endpoint discovery.
                prefs.edit().remove("portal_endpoint").apply()
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    portalInFlight = false; portalLoaded = false
                    if (allPortal.isEmpty() && !portalRetried) {
                        portalRetried = true
                        portalMsg = "Loading maxTV channels…"
                        if (tab == 6) updateStatus()
                        ui.postDelayed({
                            if (!isFinishing && !isDestroyed && !portalLoaded && !portalInFlight) loadPortalChannels()
                        }, 4_000)
                    } else if (allPortal.isEmpty()) {
                        portalMsg = "maxTV didn't load (${portalReason(e)}). Select this tab again or tap Refresh to retry."
                        if (tab == 6) { refreshRows(); updateStatus() }
                    }
                }
            }
        }
    }

    /**
     * One cheap `get_genres` re-fetch for a catalogue that arrived without its genre table, so a
     * transient failure still ends in genre shelves instead of one giant row. The catalogue itself is
     * reused, never re-downloaded; a newer load or a changed portal invalidates the attempt.
     */
    private fun schedulePortalGenreRefetch(account: StalkerAccount, listed: List<StalkerChannel>, token: Int) {
        ui.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            if (token != portalGenreToken || portalGenres.isNotEmpty() || stalkerAccount() != account) return@postDelayed
            submit(portalIo) {
                val refetched = runCatching { newPortal().genres() }.getOrDefault(emptyMap())
                if (refetched.isEmpty()) return@submit
                StalkerProtocol.saveCache(portalCacheDir(), account.cacheKey, listed, refetched)
                val remapped = mapStalkerChannels(account, listed, refetched)
                val slice = computePortalSlice(remapped, portalFilterMode, maxPerRow = 250)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (token != portalGenreToken || stalkerAccount() != account) return@runOnUiThread
                    portalGenres = refetched
                    applyPortal(remapped, slice)
                }
            }
        }, 6_000)
    }

    private fun applyPortal(list: List<Channel>, precomputed: Triple<List<Channel>, List<Channel>, List<Row>>) {
        allPortal = list
        portalVisibleCached = precomputed.first
        portalFeaturedCached = precomputed.second
        portalCategoryRowsCached = precomputed.third
        rebuildChannelIndexAsync()
        updateStatus()
        if (tab == 6) {
            refreshRows()
            if (intro.visibility != View.VISIBLE && currentFocus == null) rowsView.requestFocus()
        } else if (tab == 0) {
            scheduleRefreshRowsKeepFocus(delayMs = 280L)
        }
        if (searchShown) updateResults()
    }

    /**
     * Fusion, the viewer's own Stalker subscription: the same catalogue flow as maxTV, with its own
     * disk cache (the cache key covers portal + MAC), its own remembered endpoint and its own genre
     * retry state. A missing account means "never set up", which is a status line, not an error.
     */
    private fun loadPortal2Channels(force: Boolean = false) {
        if (force) { portal2Retried = false; portal2GenreRetried = false }
        if (stalkerAccount2() == null) {
            portal2InFlight = false; portal2Loaded = false
            portal2Msg = "Fusion is not set up. Open Portal Settings to add it."
            if (tab == 6 || tab == 10) updateStatus()
            return
        }
        if ((portal2Loaded && !force) || portal2InFlight) return
        portal2GenreToken++
        portal2InFlight = true
        portal2Msg = "Loading Fusion channels…"
        if (tab == 6 || tab == 10) updateStatus()
        submit(portalIo) {
            val account = stalkerAccount2() ?: return@submit
            // Paint disk-cached Fusion playlist first if memory is empty.
            if (allPortal2.isEmpty() && !force) {
                val (cachedList, cachedGenres) = StalkerProtocol.loadCache(portalCacheDir(), account.cacheKey)
                if (cachedList.isNotEmpty()) {
                    val mapped = mapStalkerChannels(account, cachedList, cachedGenres, portalId = 1)
                    val slice = computePortalSlice(mapped, portalFilterMode, maxPerRow = 250)
                    seedAccents(slice.second)
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed && allPortal2.isEmpty()) {
                            allPortal2 = mapped
                            portal2Genres = cachedGenres
                            portal2VisibleCached = slice.first
                            portal2FeaturedCached = slice.second
                            portal2RowsCached = slice.third
                            if (tab == 6 || tab == 10) refreshRows() else if (tab == 0) refreshRowsKeepFocus(requestFocus = false)
                        }
                    }
                }
            }
            try {
                val portal = newPortal(account, "portal2_endpoint")
                val listed = portal.channels()
                rememberPortalEndpoint(portal, "portal2_endpoint")
                val genres = runCatching { portal.genres() }.getOrDefault(emptyMap())
                if (listed.isNotEmpty()) {
                    StalkerProtocol.saveCache(portalCacheDir(), account.cacheKey, listed, genres)
                }
                val channels = mapStalkerChannels(account, listed, genres, portalId = 1)
                val slice = computePortalSlice(channels, portalFilterMode, maxPerRow = 250)
                seedAccents(slice.second)
                if (listed.isNotEmpty() && genres.isEmpty() && !portal2GenreRetried) {
                    portal2GenreRetried = true
                    schedulePortal2GenreRefetch(account, listed, portal2GenreToken)
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    portal2InFlight = false; portal2Loaded = channels.isNotEmpty()
                    portal2Genres = genres
                    portal2Msg = if (channels.isEmpty()) "Fusion returned no channels. Tap Portal Settings to check URL/MAC." else ""
                    applyPortal2(channels, slice)
                }
            } catch (e: Exception) {
                prefs.edit().remove("portal2_endpoint").apply()
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    portal2InFlight = false; portal2Loaded = false
                    if (allPortal2.isEmpty() && !portal2Retried) {
                        portal2Retried = true
                        portal2Msg = "Loading Fusion channels…"
                        if (tab == 6 || tab == 10) updateStatus()
                        ui.postDelayed({
                            if (!isFinishing && !isDestroyed && !portal2Loaded && !portal2InFlight) loadPortal2Channels()
                        }, 4_000)
                    } else if (allPortal2.isEmpty()) {
                        portal2Msg = "Fusion didn't load (${portalReason(e)}). Select this tab again or tap Refresh to retry."
                        if (tab == 6 || tab == 10) { refreshRows(); updateStatus() }
                    }
                }
            }
        }
    }

    /** Fusion's cheap genre-table rescue: same single re-fetch as maxTV, invalidated the same way. */
    private fun schedulePortal2GenreRefetch(account: StalkerAccount, listed: List<StalkerChannel>, token: Int) {
        ui.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            if (token != portal2GenreToken || portal2Genres.isNotEmpty() || stalkerAccount2() != account) return@postDelayed
            submit(portalIo) {
                val refetched = runCatching { newPortal(account, "portal2_endpoint").genres() }.getOrDefault(emptyMap())
                if (refetched.isEmpty()) return@submit
                StalkerProtocol.saveCache(portalCacheDir(), account.cacheKey, listed, refetched)
                val remapped = mapStalkerChannels(account, listed, refetched, portalId = 1)
                val slice = computePortalSlice(remapped, portalFilterMode, maxPerRow = 250)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (token != portal2GenreToken || stalkerAccount2() != account) return@runOnUiThread
                    portal2Genres = refetched
                    applyPortal2(remapped, slice)
                }
            }
        }, 6_000)
    }

    private fun applyPortal2(list: List<Channel>, precomputed: Triple<List<Channel>, List<Channel>, List<Row>>) {
        allPortal2 = list
        portal2VisibleCached = precomputed.first
        portal2FeaturedCached = precomputed.second
        portal2RowsCached = precomputed.third
        rebuildChannelIndexAsync()
        updateStatus()
        if (tab == 6 || tab == 10) {
            refreshRows()
            if (intro.visibility != View.VISIBLE && currentFocus == null) rowsView.requestFocus()
        } else if (tab == 0) {
            scheduleRefreshRowsKeepFocus(delayMs = 280L)
        }
        if (searchShown) updateResults()
    }

    /** The Fusion tab: the viewer's own portal, with the same controls + shelves shape as maxTV. */
    private fun fusionRows(channels: List<Channel>): List<Row> = buildList {
        val acc = stalkerAccount2()
        val hostLabel = acc?.origin?.removePrefix("http://")?.removePrefix("https://") ?: "Not set up"
        add(
            Row(
                title = "Fusion · Playlist Controls",
                tiles = listOf(
                    Tile.Action(
                        label = "Filter: ${XtreamClient.filterLabel(portalFilterMode)}\n" +
                            if (channels.isNotEmpty()) "${portal2VisibleCached.size} of ${channels.size} channels · ${portal2Genres.size} genres" else "Tap to switch filter",
                        active = portalFilterMode != XtreamClient.FILTER_ALL
                    ) { togglePortalFilter() },
                    Tile.Action(
                        label = "Refresh Fusion\n" + if (portal2InFlight) "Refreshing…" else "Reload portal playlist"
                    ) {
                        portal2Loaded = false
                        loadPortal2Channels(force = true)
                    },
                    Tile.Action(
                        label = "Portal Settings\n$hostLabel" + (acc?.let { " · ${it.mac}" } ?: "")
                    ) { showMaxTvDialog() }
                )
            )
        )
        add(playlistSwitcherRow())
        if (channels.isEmpty() && portal2InFlight) {
            add(Row("Loading…", List(8) { Tile.Skeleton }))
        }
        if (portal2FeaturedCached.isNotEmpty()) {
            add(Row("Fusion · Featured Playlist", portal2FeaturedCached.take(30).map { Tile.Ch(it) }))
        }
        add(Row(FAV, favTiles()))
        addAll(recentRow())
        addAll(portal2RowsCached)
    }

    /** The maxTV playlist section: controls + playlist switcher + prebuilt genre shelves (0ms UI thread). */
    private fun portalRows(channels: List<Channel>): List<Row> = buildList {
        val visible = portalVisibleCached
        val acc = stalkerAccount()
        val hostLabel = acc.origin.removePrefix("http://").removePrefix("https://")
        add(
            Row(
                title = "maxTV · Playlist Controls",
                tiles = listOf(
                    Tile.Action(
                        label = "Filter: ${XtreamClient.filterLabel(portalFilterMode)}\n" +
                            if (channels.isNotEmpty()) "${visible.size} of ${channels.size} channels · ${portalGenres.size} genres" else "Tap to switch filter",
                        active = portalFilterMode != XtreamClient.FILTER_ALL
                    ) { togglePortalFilter() },
                    Tile.Action(
                        label = "Refresh maxTV\n" + if (portalInFlight) "Refreshing…" else "Reload portal playlist"
                    ) {
                        portalLoaded = false
                        loadPortalChannels(force = true)
                    },
                    Tile.Action(
                        label = "Portal Settings\n$hostLabel · ${acc.mac}"
                    ) { showMaxTvDialog() },
                    Tile.Action(
                        label = if (stalkerAccount2() != null) "Fusion\n${portal2VisibleCached.size} channels · tap to refresh"
                        else "Fusion\nNot set up · tap to add"
                    ) {
                        if (stalkerAccount2() != null) { portal2Loaded = false; loadPortal2Channels(force = true) }
                        else showMaxTvDialog()
                    }
                )
            )
        )
        add(playlistSwitcherRow())
        if (portalFeaturedCached.isNotEmpty()) {
            add(Row("maxTV · Featured Playlist", portalFeaturedCached.take(30).map { Tile.Ch(it) }))
        }
        add(Row(FAV, favTiles()))
        addAll(recentRow())
        addAll(portalCategoryRowsCached)
        if (portal2FeaturedCached.isNotEmpty()) {
            add(Row("Fusion · Featured Playlist", portal2FeaturedCached.take(30).map { Tile.Ch(it) }))
        }
        addAll(portal2RowsCached.map { Row("Fusion · ${it.title}", it.tiles) })
    }

    /**
     * The TG TV section: one plain M3U file, fetched the first time the tab opens. Nothing is resolved per
     * channel — every entry already carries the address the player opens.
     */
    private fun loadPlaylistChannels() {
        if (playlistLoaded || playlistInFlight) return
        playlistInFlight = true
        playlistMsg = "Loading TG TV channels…"
        if (tab == 7) updateStatus()
        submit(io) {
            try {
                // A playlist is not JSON: ask for anything and take the text as it comes.
                val body = get(PLAYLIST_URL, accept = "*/*")
                if (body.isNotBlank()) writeCache("playlist_m3u.txt", body)
                val channels = M3uPlaylist.parse(body).map { e ->
                    Channel(
                        id = e.id, name = e.name, category = e.group, logo = e.logo,
                        m3u = true, stream = e.url, tvg = e.tvgId, ua = e.userAgent,
                        cookie = e.cookie, licenseType = e.licenseType, licenseKey = e.licenseKey
                    )
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    playlistInFlight = false; playlistLoaded = true
                    playlistMsg = if (channels.isEmpty()) "The TG TV playlist lists no playable channels." else playlistMsg
                    applyPlaylist(channels)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    playlistInFlight = false; playlistLoaded = false
                    if (allPlaylist.isEmpty()) {
                        playlistMsg = "TG TV didn't load (${why(e)}). Select this tab again to retry."
                        if (tab == 7) updateStatus()
                    }
                }
            }
        }
    }

    private fun applyPlaylist(list: List<Channel>) {
        if (list == allPlaylist) return
        allPlaylist = list; seedAccents(list); rebuildChannelIndexAsync(); updateStatus()
        if (tab == 7) { refreshRows(); if (intro.visibility != View.VISIBLE && currentFocus == null) rowsView.requestFocus() }
        if (searchShown) updateResults()
    }

    /** The playlist section: its best channels first, then one row per group the file names. */
    private fun playlistRows(channels: List<Channel>): List<Row> = buildList {
        add(playlistSwitcherRow())
        if (channels.isNotEmpty()) add(Row("TG TV · Featured", featuredChannels(channels).map { Tile.Ch(it) }))
        add(Row(FAV, favTiles()))
        addAll(recentRow())
        if (channels.isEmpty()) return@buildList
        for ((name, items) in M3uPlaylist.sections(channels) { it.category }) {
            add(Row(name, items.map { Tile.Ch(it) }))
        }
    }

    /**
     * A playlist channel opens its own address first, armed with the file's declarations for it (user
     * agent, cookie, DRM). When the entry names a TG channel number and the playlist address does not
     * start, the normal provider cascade takes over: TG's live server configuration, then the JioTV
     * playlist, which shares TG's numeric namespace.
     */
    private fun playPlaylistChannel(ch: Channel, fresh: Boolean = false) {
        ++playToken
        resolveJob?.cancel(true)
        nativeProviders = TgPlaylist.fallbackProviders(ch.tvg); nextNativeProvider = 0; nativePassFresh = fresh
        currentNativeProvider = LiveProvider.TG
        providerWindow.enter(SystemClock.elapsedRealtime())
        releasePlayer(); applyTuningIndicator()
        infoNext.text = "TG TV · opening the playlist stream"
        infoNext.visibility = View.VISIBLE
        nativeSources = listOf(
            TgPlaylist.toStream(
                M3uChannel(
                    id = ch.id, name = ch.name, group = ch.category, logo = ch.logo, url = ch.stream,
                    tvgId = ch.tvg, userAgent = ch.ua, cookie = ch.cookie,
                    licenseType = ch.licenseType, licenseKey = ch.licenseKey
                )
            )
        )
        serverIdx = 0
        startNative()
    }

    private fun mapSonySportsEntries(entries: List<AllinoneMediaClient.Entry>): List<Channel> =
        entries.map { e ->
            Channel(
                id = e.id,
                name = e.name,
                category = e.category,
                logo = e.logo
            ).also { ch ->
                ch.sonySports = true
                ch.directStreams = e.streams
                ch.subtitleHint = e.subtitle
                ch.qualityTag = if (e.isLiveEvent) "LIVE HD" else ChannelBranding.qualityDesignation(e.name, e.category)
            }
        }

    private fun loadSonySportsChannels(force: Boolean = false) {
        if (sonySportsInFlight || (sonySportsLoaded && !force)) return
        sonySportsInFlight = true
        sonySportsMsg = "Loading SonyLIV & Live Sports…"
        if (tab == 11) updateStatus()
        submit(io) {
            var sonyRaw = ""
            var sportsRaw = ""
            var firstErr: Exception? = null
            try {
                sonyRaw = get(AllinoneMediaClient.SONY_CATALOG_URL, accept = "application/json, text/plain, */*")
                if (sonyRaw.isNotBlank()) writeCache("sony_sliv3.json", sonyRaw)
            } catch (e: Exception) {
                firstErr = e
                sonyRaw = readCache("sony_sliv3.json").orEmpty()
            }
            try {
                sportsRaw = get(AllinoneMediaClient.SPORTS_DATA_URL, accept = "application/json, text/plain, */*")
                if (sportsRaw.isNotBlank()) writeCache("sports3_data.json", sportsRaw)
            } catch (e: Exception) {
                if (firstErr == null) firstErr = e
                sportsRaw = readCache("sports3_data.json").orEmpty()
            }
            val sonyEntries = runCatching { AllinoneMediaClient.parseSonyJson(sonyRaw) }.getOrDefault(emptyList())
            val sportsEntries = runCatching { AllinoneMediaClient.parseSportsJson(sportsRaw) }.getOrDefault(emptyList())
            val combined = sportsEntries.filter { it.isLiveEvent } + sonyEntries + sportsEntries.filterNot { it.isLiveEvent }
            val mapped = mapSonySportsEntries(combined)
            seedAccents(mapped)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                sonySportsInFlight = false
                sonySportsLoaded = mapped.isNotEmpty()
                if (mapped.isNotEmpty()) {
                    applySonySports(mapped)
                } else {
                    sonySportsMsg = firstErr?.let { "Sony & Sports didn't load (${why(it)}). Select this tab again to retry." }
                        ?: "No SonyLIV or live sports streams available right now."
                    if (tab == 11) updateStatus()
                }
            }
        }
    }

    private fun applySonySports(list: List<Channel>) {
        if (list == allSonySports) return
        allSonySports = list; seedAccents(list); rebuildChannelIndexAsync(); updateStatus()
        if (tab == 11) {
            refreshRows()
            if (intro.visibility != View.VISIBLE && currentFocus == null) rowsView.requestFocus()
        } else if (tab == 0) {
            scheduleRefreshRowsKeepFocus(delayMs = 280L)
        }
        if (searchShown) updateResults()
    }

    private fun sonySportsRows(channels: List<Channel>): List<Row> = buildList {
        add(playlistSwitcherRow())
        if (channels.isEmpty() && indianSportsAllCached.isEmpty() && sonySportsInFlight) {
            add(Row("Loading Indian Sports & SonyLIV…", List(8) { Tile.Skeleton }))
            return@buildList
        }
        if (indianSportsRowsCached.isNotEmpty()) {
            addAll(indianSportsRowsCached)
        }
        val sonyLive = channels.filter {
            it.category.startsWith("SonyLIV", ignoreCase = true) &&
                !IndianSports.isEnglishOrForeignSports(it.name, it.category)
        }
        if (sonyLive.isNotEmpty()) add(Row("SonyLIV · All Channels", sonyLive.map { Tile.Ch(it) }))
        add(Row(FAV, favTiles()))
        addAll(recentRow())
    }

    private fun loadZee5Channels(force: Boolean = false) {
        if (zee5InFlight || (zee5Loaded && !force)) return
        zee5InFlight = true
        zee5Msg = "Loading ZEE5…"
        if (tab == 12) updateStatus()
        submit(io) {
            var html = ""
            var err: Exception? = null
            try {
                html = get(AllinoneMediaClient.ZEE5_SITE, accept = "text/html,*/*")
                if (html.isNotBlank()) writeCache("zee5_page.html", html)
            } catch (e: Exception) {
                err = e
                html = readCache("zee5_page.html").orEmpty()
            }
            val mapped = mapSonySportsEntries(runCatching { AllinoneMediaClient.parseZee5Html(html) }.getOrDefault(emptyList()))
            seedAccents(mapped)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                zee5InFlight = false
                zee5Loaded = mapped.isNotEmpty()
                if (mapped.isNotEmpty()) {
                    allZee5 = mapped; updateStatus()
                    if (tab == 12) refreshRows()
                    if (searchShown) updateResults()
                } else {
                    zee5Msg = err?.let { "ZEE5 didn't load (${why(it)}). Select this tab again to retry." } ?: "No ZEE5 channels available right now."
                    if (tab == 12) updateStatus()
                }
            }
        }
    }

    private fun zee5Rows(channels: List<Channel>): List<Row> = buildList {
        add(playlistSwitcherRow())
        if (channels.isEmpty() && zee5InFlight) {
            add(Row("Loading ZEE5…", List(8) { Tile.Skeleton }))
            return@buildList
        }
        if (channels.isNotEmpty()) add(Row("ZEE5 · All Channels", channels.map { Tile.Ch(it) }))
        add(Row(FAV, favTiles()))
        addAll(recentRow())
        for ((catName, items) in channels.groupBy { it.category }) {
            if (items.size > 1 && !catName.equals("ZEE5", true)) add(Row(catName, items.map { Tile.Ch(it) }))
        }
    }

    private fun playSonySportsChannel(ch: Channel) {
        ++playToken
        resolveJob?.cancel(true)
        val streams = ch.directStreams.ifEmpty {
            (allSonySports + allZee5).firstOrNull { it.key == ch.key }?.directStreams.orEmpty()
        }
        nativeProviders = emptyList(); nextNativeProvider = 0; nativePassFresh = false
        currentNativeProvider = LiveProvider.TG
        providerWindow.enter(SystemClock.elapsedRealtime())
        releasePlayer(); spinner.visibility = View.GONE
        if (streams.isEmpty()) {
            nativeSources = emptyList()
            if (!advancePlayChain(ch)) fail("${ch.name} has no active stream right now.")
            return
        }
        nativeSources = streams
        val saved = prefs.getString("source_${ch.key}", null)
        val rememberedIdx = streams.indexOfFirst { sourceKey(it) == saved }
        serverIdx = if (rememberedIdx in streams.indices) rememberedIdx else 0
        infoNext.text = "Sony & Sports · ${streams[serverIdx].label}"
        infoNext.visibility = View.VISIBLE
        if (activeSwitchNotice == null) playMsg(null)
        startNative()
    }

    /** TG metadata is looked up by the playlist's own channel number, not the row's stable id. */
    private fun metaId(ch: Channel) = if (ch.m3u && ch.tvg.isNotBlank()) ch.tvg else ch.id

    /** A portal client that starts from the address that last answered, when there is one. */
    private fun newPortal(
        account: StalkerAccount = stalkerAccount(),
        endpointKey: String = "portal_endpoint"
    ) = StalkerPortal(
        account,
        knownEndpoint = prefs.getString(endpointKey, null)
    )

    // ---------- StarShare / Xtream Codes IPTV ----------
    private fun xtreamUsingCustomOverride(): Boolean =
        !xtreamPrefs.getString("username", "").isNullOrBlank() &&
            !xtreamPrefs.getString("password", "").isNullOrBlank()

    private fun xtreamAccount(): XtreamAccount = runCatching {
        if (xtreamUsingCustomOverride()) {
            return@runCatching XtreamClient.parseInput(
                xtreamPrefs.getString("server", XtreamClient.DEFAULT_SERVER).orEmpty(),
                xtreamPrefs.getString("username", "").orEmpty(),
                xtreamPrefs.getString("password", "").orEmpty()
            )
        }
        val inbuilt = XtreamAccount.INBUILT
        if (inbuilt.isConfigured && !xtreamPrefs.getBoolean("signed_out_inbuilt", false)) {
            return@runCatching inbuilt
        }
        XtreamAccount(XtreamClient.DEFAULT_SERVER, "", "")
    }.getOrElse { XtreamAccount(XtreamClient.DEFAULT_SERVER, "", "") }

    private fun xtreamEffectiveAccount(base: XtreamAccount = xtreamAccount()): XtreamAccount {
        val info = xtreamAuthInfo
        val canonUser = info?.canonicalUsername?.takeIf { it.isNotBlank() }
            ?: xtreamPrefs.getString("canon_user_${base.cacheKey}", null)?.takeIf { it.isNotBlank() }
            ?: base.username
        val canonPass = info?.canonicalPassword?.takeIf { it.isNotBlank() }
            ?: base.password
        return base.copy(username = canonUser, password = canonPass)
    }

    private fun xtreamWorkingOrigin(account: XtreamAccount = xtreamAccount()): String =
        xtreamAuthInfo?.workingOrigin
            ?: xtreamPrefs.getString("working_origin_${account.cacheKey}", null)?.takeIf { it.startsWith("http", true) }
            ?: account.normalizedOrigin

    private fun xtreamAllowedFormats(account: XtreamAccount = xtreamAccount()): List<String> =
        xtreamAuthInfo?.allowedFormats
            ?: xtreamPrefs.getString("allowed_formats_${account.cacheKey}", null)?.split(',')?.filter { it.isNotBlank() }.orEmpty()
                .ifEmpty { listOf("ts", "m3u8") }

    /** Fast O(1) UI-thread accessor — filtering always runs on `io` via `computeChannelSlice`. */
    private fun visibleXtreamChannels(): List<Channel> = xtreamVisibleCached

    private fun xtreamNeedsStatus(): Boolean {
        if (!xtreamAccount().isConfigured) return false
        return when (xtreamMode) {
            0 -> xtreamVisibleCached.isEmpty()
            1 -> xtreamVodRows.isEmpty()
            else -> xtreamSeriesRows.isEmpty()
        } && xtreamMsg.isNotBlank()
    }

    private fun xtreamCacheDir() = File(filesDir, "xtream")

    private fun clearXtreamState() {
        allXtream = emptyList()
        xtreamVisibleCached = emptyList()
        xtreamFeaturedCached = emptyList()
        xtreamLiveRowsCached = emptyList()
        xtreamVodRows = emptyList()
        xtreamSeriesRows = emptyList()
        xtreamVodMap = emptyMap()
        xtreamSeriesMap = emptyMap()
        xtreamLiveLoaded = false
        xtreamVodLoaded = false
        xtreamSeriesLoaded = false
    }

    private fun switchXtreamMode(mode: Int) {
        if (xtreamMode == mode && tab == 9) return
        xtreamMode = mode
        layoutHero()
        loadXtreamCurrentMode(force = false)
        refreshRows()
        rowsView.scrollToPosition(0)
    }

    private fun toggleXtreamFilter() {
        xtreamFilterMode = (xtreamFilterMode + 1) % 3
        xtreamPrefs.edit().putInt("filter_mode", xtreamFilterMode).apply()
        Toast.makeText(this, "StarShare filter: ${XtreamClient.filterLabel(xtreamFilterMode)}", Toast.LENGTH_SHORT).show()
        val liveSnapshot = allXtream
        val vodSnapshot = xtreamVodMap.values.toList()
        val seriesSnapshot = xtreamSeriesMap.values.toList()
        val targetMode = xtreamFilterMode
        submit(io) {
            val slice = computeChannelSlice(liveSnapshot, targetMode, maxPerRow = 250)
            seedAccents(slice.second)
            val newVod = if (vodSnapshot.isNotEmpty()) buildXtreamVodRows(vodSnapshot, targetMode) else emptyList()
            val newSeries = if (seriesSnapshot.isNotEmpty()) buildXtreamSeriesRows(seriesSnapshot, targetMode) else emptyList()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                xtreamVisibleCached = slice.first
                xtreamFeaturedCached = slice.second
                xtreamLiveRowsCached = slice.third
                if (vodSnapshot.isNotEmpty()) xtreamVodRows = newVod
                if (seriesSnapshot.isNotEmpty()) xtreamSeriesRows = newSeries
                if (tab == 9) { refreshRows(); rowsView.scrollToPosition(0) }
                else if (tab == 0) refreshRowsKeepFocus(requestFocus = false)
            }
        }
    }

    private fun loadXtreamCurrentMode(force: Boolean = false) {
        val account = xtreamAccount()
        if (!account.isConfigured) {
            xtreamMsg = "Sign in with your StarShare username & password to load channels."
            if (tab == 9) updateStatus()
            return
        }
        if (xtreamInFlight && !force) return

        val alreadyLoaded = !force && when (xtreamMode) {
            0 -> xtreamLiveLoaded && allXtream.isNotEmpty()
            1 -> xtreamVodLoaded && xtreamVodRows.isNotEmpty()
            else -> xtreamSeriesLoaded && xtreamSeriesRows.isNotEmpty()
        }
        if (alreadyLoaded) return

        val targetMode = xtreamMode
        xtreamInFlight = true
        xtreamMsg = when {
            targetMode == 0 && allXtream.isNotEmpty() -> ""
            targetMode == 0 -> "Loading StarShare Live TV channels…"
            targetMode == 1 -> "Loading StarShare VOD Movies…"
            else -> "Loading StarShare Series…"
        }
        if (tab == 9) updateStatus()

        submit(io) {
            // Paint disk-cached live channels from the background thread first (never blocking the main UI thread).
            if (targetMode == 0 && allXtream.isEmpty() && !force) {
                runCatching {
                    val cached = XtreamClient.loadLiveCache(xtreamCacheDir(), account.cacheKey)
                    if (cached.isNotEmpty()) {
                        val mapped = cached.map { ch ->
                            Channel(
                                id = ch.streamId,
                                name = ChannelBranding.cleanChannelName(ch.name, ch.categoryName),
                                category = ChannelBranding.cleanCategory(ch.categoryName, ch.name),
                                logo = ChannelBranding.resolveLogo(ch.logo, ch.streamId, ch.name),
                                xtream = true
                            ).apply { qualityTag = ChannelBranding.qualityDesignation(ch.name, ch.categoryName) }
                        }
                        val slice = computeChannelSlice(mapped, xtreamFilterMode, maxPerRow = 250)
                        seedAccents(slice.second)
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed && allXtream.isEmpty()) {
                                allXtream = mapped
                                xtreamVisibleCached = slice.first
                                xtreamFeaturedCached = slice.second
                                xtreamLiveRowsCached = slice.third
                                if (tab == 9) refreshRows() else if (tab == 0) refreshRowsKeepFocus(requestFocus = false)
                            }
                        }
                    }
                }
            }

            try {
                val auth = xtreamAuthInfo ?: XtreamClient.authenticate(account).also { info ->
                    xtreamAuthInfo = info
                    xtreamPrefs.edit()
                        .putString("working_origin_${account.cacheKey}", info.workingOrigin)
                        .putString("allowed_formats_${account.cacheKey}", info.allowedFormats.joinToString(","))
                        .putString("canon_user_${account.cacheKey}", info.canonicalUsername)
                        .apply()
                }
                val authedAccount = xtreamEffectiveAccount(account)
                val origin = auth.workingOrigin
                when (targetMode) {
                    0 -> {
                        val live = XtreamClient.fetchLiveCatalogue(authedAccount, origin)
                        XtreamClient.saveLiveCache(xtreamCacheDir(), account.cacheKey, live)
                        val mapped = live.map { ch ->
                            Channel(
                                id = ch.streamId,
                                name = ChannelBranding.cleanChannelName(ch.name, ch.categoryName),
                                category = ChannelBranding.cleanCategory(ch.categoryName, ch.name),
                                logo = ChannelBranding.resolveLogo(ch.logo, ch.streamId, ch.name),
                                xtream = true
                            ).apply { qualityTag = ChannelBranding.qualityDesignation(ch.name, ch.categoryName) }
                        }
                        val slice = computeChannelSlice(mapped, xtreamFilterMode, maxPerRow = 250)
                        seedAccents(slice.second)
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            xtreamInFlight = false; xtreamLiveLoaded = mapped.isNotEmpty()
                            allXtream = mapped
                            xtreamVisibleCached = slice.first
                            xtreamFeaturedCached = slice.second
                            xtreamLiveRowsCached = slice.third
                            xtreamMsg = if (mapped.isEmpty()) "StarShare returned no live channels." else ""
                            rebuildChannelIndexAsync()
                            if (tab == 9) { refreshRows(); if (intro.visibility != View.VISIBLE && currentFocus == null) rowsView.requestFocus() }
                            else if (tab == 0) scheduleRefreshRowsKeepFocus(delayMs = 280L)
                            if (searchShown) updateResults()
                        }
                    }
                    1 -> {
                        val vods = XtreamClient.fetchVodCatalogue(authedAccount, origin)
                        val byId = vods.associateBy { it.streamId }
                        val vodRowsBuilt = buildXtreamVodRows(vods, xtreamFilterMode)
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            xtreamInFlight = false; xtreamVodLoaded = true
                            xtreamVodMap = byId
                            xtreamVodRows = vodRowsBuilt
                            xtreamMsg = if (vodRowsBuilt.isEmpty()) "StarShare returned no VOD movies." else ""
                            if (tab == 9) { refreshRows(); if (intro.visibility != View.VISIBLE && currentFocus == null) rowsView.requestFocus() }
                            if (searchShown) updateResults()
                        }
                    }
                    else -> {
                        val series = XtreamClient.fetchSeriesCatalogue(authedAccount, origin)
                        val byId = series.associateBy { it.seriesId }
                        val seriesRowsBuilt = buildXtreamSeriesRows(series, xtreamFilterMode)
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            xtreamInFlight = false; xtreamSeriesLoaded = true
                            xtreamSeriesMap = byId
                            xtreamSeriesRows = seriesRowsBuilt
                            xtreamMsg = if (seriesRowsBuilt.isEmpty()) "StarShare returned no series." else ""
                            if (tab == 9) { refreshRows(); if (intro.visibility != View.VISIBLE && currentFocus == null) rowsView.requestFocus() }
                            if (searchShown) updateResults()
                        }
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    xtreamInFlight = false
                    val detail = XtreamClient.redactUrl(e.message ?: why(e))
                    xtreamMsg = "StarShare didn't load ($detail). Tap Account to check server/credentials."
                    if (tab == 9) { refreshRows(); updateStatus() }
                }
            }
        }
    }

    private fun buildXtreamVodRows(items: List<XtreamVodItem>, mode: Int = xtreamFilterMode): List<Row> {
        val filtered = items.filter { XtreamClient.keepsByFilter(it.name, it.categoryName, mode) }
        val source = filtered.ifEmpty { items }
        val grouped = source.groupBy { XtreamClient.displayCategoryName(it.categoryName) }
        val orderedCats = grouped.keys.sortedWith(compareBy({ XtreamClient.categoryRank(it) }, { it.lowercase() }))
        return orderedCats.take(60).mapNotNull { cat ->
            val tiles = grouped[cat].orEmpty().take(80).map { v ->
                Tile.Mv(
                    Movies.Title(
                        imdb = "xtream_vod:${v.streamId}:${v.containerExtension}",
                        tmdb = v.streamId,
                        type = "movie",
                        name = v.name,
                        poster = v.poster,
                        background = v.poster,
                        logo = "",
                        year = v.year,
                        rating = v.rating,
                        genres = listOf(cat),
                        description = "StarShare VOD · $cat · ${v.containerExtension.uppercase()} direct stream"
                    )
                )
            }
            if (tiles.isEmpty()) null else Row(cat, tiles)
        }
    }

    private fun buildXtreamSeriesRows(items: List<XtreamSeriesItem>, mode: Int = xtreamFilterMode): List<Row> {
        val filtered = items.filter { XtreamClient.keepsByFilter(it.name, it.categoryName, mode) }
        val source = filtered.ifEmpty { items }
        val grouped = source.groupBy { XtreamClient.displayCategoryName(it.categoryName) }
        val orderedCats = grouped.keys.sortedWith(compareBy({ XtreamClient.categoryRank(it) }, { it.lowercase() }))
        return orderedCats.take(60).mapNotNull { cat ->
            val tiles = grouped[cat].orEmpty().take(80).map { s ->
                Tile.Mv(
                    Movies.Title(
                        imdb = "xtream_series:${s.seriesId}",
                        tmdb = s.seriesId,
                        type = "series",
                        name = s.name,
                        poster = s.poster,
                        background = s.poster,
                        logo = "",
                        year = s.year,
                        rating = s.rating,
                        genres = listOf(cat),
                        description = s.plot.ifBlank { "StarShare Series · $cat" }
                    )
                )
            }
            if (tiles.isEmpty()) null else Row(cat, tiles)
        }
    }

    private fun xtreamControlRow(): Row {
        val configured = xtreamAccount().isConfigured
        if (!configured) {
            val actions = listOf(
                Tile.Action("▶  Sign in to StarShare\nEnter username & password", active = true) { showStarShareDialog() },
                Tile.Action("Preset · livebox.pro:8080\nTap to sign in") {
                    xtreamPrefs.edit().putString("server", "http://livebox.pro:8080").apply()
                    showStarShareDialog()
                },
                Tile.Action("Preset · starshare.fans:8080\nTap to sign in") {
                    xtreamPrefs.edit().putString("server", "http://starshare.fans:8080").apply()
                    showStarShareDialog()
                }
            )
            return Row("StarShare · Connect Your Account", actions)
        }
        val hostShort = xtreamWorkingOrigin().removePrefix("http://").removePrefix("https://")
        val controls = listOf(
            Tile.Action(
                "Live TV" + (if (xtreamVisibleCached.isNotEmpty()) "\n${xtreamVisibleCached.size} channels" else if (xtreamInFlight && xtreamMode == 0) "\nLoading…" else ""),
                active = xtreamMode == 0
            ) { switchXtreamMode(0) },
            Tile.Action("Movies (VOD)", active = xtreamMode == 1) { switchXtreamMode(1) },
            Tile.Action("Series", active = xtreamMode == 2) { switchXtreamMode(2) },
            Tile.Action(
                "Filter: ${XtreamClient.filterLabel(xtreamFilterMode)}\nTap to cycle",
                active = xtreamFilterMode != XtreamClient.FILTER_ALL
            ) { toggleXtreamFilter() },
            Tile.Action("Account & Server\n$hostShort") { showStarShareDialog() },
            Tile.Action("Refresh Catalogue\nRe-sync with server") {
                xtreamAuthInfo = null
                loadXtreamCurrentMode(force = true)
            }
        )
        return Row("StarShare · Controls", controls)
    }

    private fun xtreamRows(): List<Row> = buildList {
        add(xtreamControlRow())
        add(playlistSwitcherRow())
        if (!xtreamAccount().isConfigured) return@buildList
        when (xtreamMode) {
            0 -> {
                if (xtreamFeaturedCached.isNotEmpty()) {
                    add(Row("StarShare · Featured Hindi & Sports", xtreamFeaturedCached.map { Tile.Ch(it) }))
                    add(Row(FAV, favTiles()))
                    addAll(recentRow())
                    addAll(xtreamLiveRowsCached)
                }
            }
            1 -> addAll(xtreamVodRows)
            else -> addAll(xtreamSeriesRows)
        }
    }

    private fun playXtreamChannel(ch: Channel) {
        val base = xtreamAccount()
        if (!base.isConfigured) {
            if (!advancePlayChain(ch)) fail("StarShare account is not signed in.")
            return
        }
        val account = xtreamEffectiveAccount(base)
        ++playToken
        resolveJob?.cancel(true)
        nativeProviders = emptyList(); nextNativeProvider = 0
        currentNativeProvider = LiveProvider.JIOM3U
        providerWindow.enter(SystemClock.elapsedRealtime())
        releasePlayer(); applyTuningIndicator()
        infoNext.text = "StarShare · opening native stream"
        infoNext.visibility = View.VISIBLE
        val prefLang = prefs.getString("preferred_audio_lang", "hi").orEmpty().ifBlank { "hi" }
        val preferHindi = prefLang.startsWith("hi", true) || ch.name.contains("Hindi", true)
        val siblingsPool = allXtream.map { XtreamClient.SiblingCandidate(it.id, it.name, it.qualityTag) }
        val streams = XtreamClient.liveStreamsWithSiblings(
            account = account,
            streamId = ch.id,
            channelName = ch.name,
            siblingsPool = siblingsPool,
            allowedFormats = xtreamAllowedFormats(base),
            workingOrigin = xtreamWorkingOrigin(base),
            preferHindi = preferHindi
        )
        val saved = prefs.getString("source_${ch.key}", null)
        val hasTs = streams.any { it.type == "ts" }
        val rememberedIdx = streams.indexOfFirst {
            sourceKey(it) == saved && (!hasTs || it.type == "ts")
        }.takeIf { it >= 0 } ?: 0
        nativeSources = streams
        serverIdx = rememberedIdx
        startNative()
    }

    private fun playXtreamVod(title: Movies.Title) {
        val base = xtreamAccount()
        if (!base.isConfigured) { showStarShareDialog(); return }
        val account = xtreamEffectiveAccount(base)
        stopPreview()
        val parts = title.imdb.removePrefix("xtream_vod:").split(':')
        val streamId = parts.firstOrNull()?.toIntOrNull() ?: title.tmdb
        val ext = parts.getOrNull(1)?.ifBlank { "mp4" } ?: "mp4"
        val (urls, labels) = XtreamClient.vodSourcesFor(account, streamId, ext, xtreamWorkingOrigin(base))
        MoviePlayerActivity.openDirect(this, streamId, title.name, urls, labels)
    }

    private fun openXtreamSeriesEpisodes(title: Movies.Title) {
        val base = xtreamAccount()
        if (!base.isConfigured) { showStarShareDialog(); return }
        val account = xtreamEffectiveAccount(base)
        stopPreview()
        val seriesId = title.imdb.removePrefix("xtream_series:").toIntOrNull() ?: title.tmdb
        Toast.makeText(this, "Loading episodes for ${title.name}…", Toast.LENGTH_SHORT).show()
        submit(io) {
            try {
                val episodes = XtreamClient.fetchSeriesEpisodes(account, seriesId, xtreamWorkingOrigin(base))
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (episodes.isEmpty()) {
                        Toast.makeText(this, "No episodes listed for ${title.name}.", Toast.LENGTH_LONG).show()
                        return@runOnUiThread
                    }
                    val labels = episodes.map { ep ->
                        "S${ep.season.toString().padStart(2, '0')}E${ep.episode.toString().padStart(2, '0')} · ${ep.title}"
                    }.toTypedArray()
                    AlertDialog.Builder(this)
                        .setTitle(title.name)
                        .setItems(labels) { _, idx ->
                            val ep = episodes[idx]
                            val (urls, sourceLabels) = XtreamClient.seriesEpisodeSourcesFor(
                                account = account,
                                episodeId = ep.episodeId,
                                containerExtension = ep.containerExtension,
                                workingOrigin = xtreamWorkingOrigin(base)
                            )
                            MoviePlayerActivity.openDirect(
                                context = this,
                                streamId = ep.episodeId.toIntOrNull() ?: seriesId,
                                name = "${title.name} · S${ep.season}E${ep.episode}",
                                urls = urls,
                                labels = sourceLabels,
                                isSeries = true,
                                season = ep.season,
                                episode = ep.episode
                            )
                        }
                        .setNegativeButton("Close", null)
                        .show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    Toast.makeText(this, "Couldn't load episodes: ${XtreamClient.redactUrl(e.message ?: why(e))}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun showStarShareDialog() {
        if (isFinishing || isDestroyed) return
        xtreamDialog?.dismiss()
        val px = { v: Int -> (v * dp).toInt() }
        val customOverride = xtreamUsingCustomOverride()
        val inbuilt = XtreamAccount.INBUILT
        val existing = xtreamAccount()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(22), px(18), px(22), px(14))
            background = GlassKit.panel(dp, 24f, density = 0.30f)
        }

        container.addView(TextView(this).apply {
            text = "StarShare / Xtream Account"
            textSize = 18f; typeface = fBold; setTextColor(Accent.TEXT)
        })
        container.addView(TextView(this).apply {
            val statusNote = when {
                !customOverride && inbuilt.isConfigured && existing.isConfigured ->
                    "Using inbuilt StarShare account (${inbuilt.normalizedOrigin})${xtreamAuthInfo?.let { " · ${it.summary()}" }.orEmpty()}. Enter credentials below only if you want to override it."
                xtreamAuthInfo != null ->
                    "Connected: ${xtreamAuthInfo!!.summary()} (${xtreamAuthInfo!!.workingOrigin})"
                else ->
                    "Sign in with your StarShare username & password (or paste an M3U link). Saved privately on this device only."
            }
            text = statusNote
            textSize = 11.5f; setTextColor(if (existing.isConfigured) Accent.SIGNAL else Accent.DIM)
            setPadding(0, px(4), 0, px(10))
        })

        fun inputField(hintText: String, initial: String, password: Boolean = false): EditText = EditText(this).apply {
            hint = hintText
            setText(initial)
            setHintTextColor(Accent.FAINT)
            setTextColor(Accent.TEXT)
            textSize = 13.5f
            isSingleLine = true
            setPadding(px(12), px(9), px(12), px(9))
            background = Ui.pill(dp, Accent.SURFACE, 12f).apply {
                setStroke(px(1).coerceAtLeast(1), 0x33FFFFFF)
            }
            inputType = if (password) {
                android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            } else {
                android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI or
                    android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            }
            setOnFocusChangeListener { v, f ->
                (v.background as? GradientDrawable)?.setStroke(px(if (f) 2 else 1).coerceAtLeast(1), if (f) Accent.SIGNAL else 0x33FFFFFF)
            }
        }

        val serverInput = inputField("Server URL (e.g. http://livebox.pro:8080)", existing.server.ifBlank { XtreamClient.DEFAULT_SERVER })
        val userInput = inputField("Username", if (customOverride) existing.username else "")
        val passInput = inputField(
            if (!customOverride && inbuilt.isConfigured) "Password (inbuilt active — enter only to override)" else "Password",
            if (customOverride) existing.password else "",
            password = true
        )

        // Quick 1-tap server preset row for TV remote & touch.
        val presetScroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
        }
        val presetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, px(8))
        }
        for ((label, presetUrl) in XtreamClient.SERVER_PRESETS) {
            val pill = TextView(this).apply {
                text = label; textSize = 11f; typeface = fSemi; setTextColor(Accent.TEXT)
                isFocusable = true; isClickable = true
                setPadding(px(11), px(6), px(11), px(6))
                background = Ui.pill(dp, 0xCC111115.toInt(), 14f).apply { setStroke(px(1).coerceAtLeast(1), 0x44F5D69B) }
                setOnFocusChangeListener { v, f ->
                    (v.background as? GradientDrawable)?.apply {
                        setColor(if (f) Accent.BRAND else 0xCC111115.toInt())
                        setStroke(px(if (f) 2 else 1).coerceAtLeast(1), if (f) Accent.SIGNAL else 0x44F5D69B)
                    }
                }
                setOnClickListener {
                    serverInput.setText(presetUrl)
                    userInput.requestFocus()
                }
            }
            presetRow.addView(pill, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = px(8) })
        }
        presetScroll.addView(presetRow)
        container.addView(presetScroll)

        container.addView(serverInput, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = px(8) })
        container.addView(userInput, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = px(8) })

        val passRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        }
        passRow.addView(passInput, LinearLayout.LayoutParams(0, -2, 1f))
        var passVisible = false
        val showPassBtn = TextView(this).apply {
            text = "Show"; textSize = 11.5f; typeface = fSemi; setTextColor(Accent.TEXT)
            isFocusable = true; isClickable = true
            setPadding(px(12), px(9), px(12), px(9))
            background = Ui.pill(dp, Accent.SURFACE, 12f).apply { setStroke(px(1).coerceAtLeast(1), 0x4400ECF7) }
            setOnFocusChangeListener { v, f ->
                (v.background as? GradientDrawable)?.setStroke(px(if (f) 2 else 1).coerceAtLeast(1), if (f) Accent.SIGNAL else 0x4400ECF7)
            }
            setOnClickListener {
                passVisible = !passVisible
                passInput.inputType = android.text.InputType.TYPE_CLASS_TEXT or (
                    if (passVisible) android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                    else android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                )
                passInput.setSelection(passInput.text?.length ?: 0)
                text = if (passVisible) "Hide" else "Show"
            }
        }
        passRow.addView(showPassBtn, LinearLayout.LayoutParams(-2, -2).apply { marginStart = px(8) })
        container.addView(passRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = px(10) })

        val feedback = TextView(this).apply {
            textSize = 11.5f; setTextColor(Accent.BRAND_LIGHT); visibility = View.GONE
            setPadding(0, 0, 0, px(8))
        }
        container.addView(feedback)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }

        fun actionPill(label: String, primary: Boolean, onClick: () -> Unit): TextView = TextView(this).apply {
            text = label; textSize = 12.5f; typeface = fSemi; setTextColor(Accent.TEXT)
            isFocusable = true; isClickable = true
            setPadding(px(16), px(9), px(16), px(9))
            background = Ui.pill(dp, if (primary) Accent.BRAND else 0xCC111115.toInt(), 14f).apply {
                if (!primary) setStroke(px(1).coerceAtLeast(1), 0x44FFFFFF)
            }
            setOnFocusChangeListener { v, f ->
                (v.background as? GradientDrawable)?.setStroke(
                    px(if (f) 2 else if (primary) 0 else 1).coerceAtLeast(if (f) 2 else 0),
                    if (f) Accent.SIGNAL else 0x44FFFFFF
                )
            }
            setOnClickListener { onClick() }
        }

        val dlg = AlertDialog.Builder(this)
            .setView(android.widget.ScrollView(this).apply {
                isFocusable = false
                isFocusableInTouchMode = false
                descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
                addView(container)
            })
            .create()
        dlg.window?.setBackgroundDrawableResource(android.R.color.transparent)
        xtreamDialog = dlg

        if (customOverride && inbuilt.isConfigured) {
            btnRow.addView(actionPill("Use Inbuilt", primary = false) {
                xtreamPrefs.edit()
                    .remove("server").remove("username").remove("password")
                    .putBoolean("signed_out_inbuilt", false)
                    .apply()
                xtreamAuthInfo = null
                clearXtreamState()
                dlg.dismiss()
                loadXtreamCurrentMode(force = true)
                if (tab == 9) refreshRows()
                Toast.makeText(this, "Switched back to inbuilt StarShare account.", Toast.LENGTH_SHORT).show()
            }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = px(8) })
        } else if (existing.isConfigured) {
            btnRow.addView(actionPill("Sign Out", primary = false) {
                xtreamPrefs.edit().clear().putBoolean("signed_out_inbuilt", true).apply()
                runCatching { xtreamCacheDir().deleteRecursively() }
                xtreamAuthInfo = null
                clearXtreamState()
                xtreamMsg = ""
                dlg.dismiss()
                if (tab == 9) refreshRows()
                Toast.makeText(this, "StarShare signed out on this device.", Toast.LENGTH_SHORT).show()
            }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = px(8) })
        } else if (inbuilt.isConfigured && xtreamPrefs.getBoolean("signed_out_inbuilt", false)) {
            btnRow.addView(actionPill("Use Inbuilt", primary = false) {
                xtreamPrefs.edit().putBoolean("signed_out_inbuilt", false).apply()
                dlg.dismiss()
                loadXtreamCurrentMode(force = true)
                if (tab == 9) refreshRows()
            }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = px(8) })
        }

        btnRow.addView(actionPill("Cancel", primary = false) { dlg.dismiss() },
            LinearLayout.LayoutParams(-2, -2).apply { marginEnd = px(8) })

        var connecting = false
        val connectBtn = actionPill("Connect & Load", primary = true) {
            if (connecting) return@actionPill
            val parsed = XtreamClient.parseInput(
                serverInput.text?.toString().orEmpty(),
                userInput.text?.toString().orEmpty(),
                passInput.text?.toString().orEmpty()
            )
            if (!parsed.isConfigured) {
                feedback.text = "Please enter your Server URL, Username, and Password."
                feedback.setTextColor(Accent.BRAND_LIGHT)
                feedback.visibility = View.VISIBLE
                return@actionPill
            }
            connecting = true
            feedback.text = "Connecting to ${parsed.normalizedOrigin}…"
            feedback.setTextColor(Accent.SIGNAL)
            feedback.visibility = View.VISIBLE
            submit(io) {
                try {
                    val auth = XtreamClient.authenticate(parsed)
                    runOnUiThread {
                        connecting = false
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        xtreamAuthInfo = auth
                        xtreamPrefs.edit()
                            .putString("server", parsed.server)
                            .putString("username", parsed.username)
                            .putString("password", parsed.password)
                            .putBoolean("signed_out_inbuilt", false)
                            .putString("working_origin_${parsed.cacheKey}", auth.workingOrigin)
                            .putString("allowed_formats_${parsed.cacheKey}", auth.allowedFormats.joinToString(","))
                            .apply()
                        clearXtreamState()
                        dlg.dismiss()
                        Toast.makeText(this, "StarShare connected (${auth.summary()})", Toast.LENGTH_LONG).show()
                        if (tab != 9) switchTab(9) else {
                            loadXtreamCurrentMode(force = true)
                            refreshRows()
                        }
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        connecting = false
                        if (!dlg.isShowing) return@runOnUiThread
                        feedback.text = XtreamClient.redactUrl(e.message ?: "Connection failed")
                        feedback.setTextColor(Accent.BRAND_LIGHT)
                        feedback.visibility = View.VISIBLE
                    }
                }
            }
        }
        btnRow.addView(connectBtn, LinearLayout.LayoutParams(-2, -2))
        container.addView(btnRow)

        dlg.show()
        dlg.window?.setLayout((resources.displayMetrics.widthPixels * 0.78f).toInt().coerceAtMost(px(560)), -2)
        if (existing.username.isBlank()) userInput.requestFocus() else connectBtn.requestFocus()
    }

    private fun rememberPortalEndpoint(portal: StalkerPortal, key: String = "portal_endpoint") {
        val endpoint = portal.workingEndpoint ?: return
        if (prefs.getString(key, null) != endpoint) prefs.edit().putString(key, endpoint).apply()
    }

    /**
     * Restores the working Android maxTV device identity (`http://new.maxtv.be/stalker_portal/c/` +
     * `00:1A:79:EE:03:9F`) if an earlier build (`5.4.33`) migrated prefs to the web embed MAC (`00:1A:79:BA:DF:D7`).
     */
    private fun restoreWorkingMaxTvDefaultsIfNeeded() {
        if (prefs.getBoolean("portal_restored_ee_03_9f_v1", false)) { resetMaxTvToMax4kOnce(); return }
        val savedMac = prefs.getString("portal_mac", null)?.trim()
        val savedUrl = prefs.getString("portal_url", null)?.trim()
        val hadBrokenMigration = prefs.getBoolean("portal_migrated_ba_df_d7", false)
        val isBrokenMac = savedMac != null && savedMac.equals("00:1A:79:BA:DF:D7", ignoreCase = true)
        val isBrokenUrl = savedUrl != null && (
            savedUrl.equals("http://new.maxtv.be/c/", ignoreCase = true) ||
                savedUrl.equals("http://new.maxtv.be/c", ignoreCase = true)
            )
        val edit = prefs.edit()
            .putBoolean("portal_restored_ee_03_9f_v1", true)
            .remove("portal_migrated_ba_df_d7")
        if (hadBrokenMigration || isBrokenMac || isBrokenUrl) {
            edit.remove("portal_endpoint")
            if (hadBrokenMigration || isBrokenMac) edit.remove("portal_mac")
            if (hadBrokenMigration || isBrokenUrl) edit.remove("portal_url")
            runCatching { portalCacheDir().listFiles()?.forEach { it.delete() } }
        }
        edit.apply()
        resetMaxTvToMax4kOnce()
    }

    /** One-time move of upgraded TVs onto the tv.max4k.us portal identity shipped in build 216. */
    private fun resetMaxTvToMax4kOnce() {
        if (prefs.getBoolean("maxtv_max4k_1224_v1", false)) return
        val savedUrl = prefs.getString("portal_url", null)?.trim().orEmpty()
        val edit = prefs.edit().putBoolean("maxtv_max4k_1224_v1", true)
        if (savedUrl.isNotEmpty() && !savedUrl.equals(StalkerAccount.DEFAULT_PORTAL, true)) {
            edit.remove("portal_url").remove("portal_mac").remove("portal_serial").remove("portal_device").remove("portal_endpoint")
            runCatching { portalCacheDir().listFiles()?.forEach { it.delete() } }
        }
        edit.apply()
    }

    /** The portal address and device identity, with the viewer's own values overriding the shipped defaults. */
    private fun stalkerAccount(): StalkerAccount {
        fun stored(key: String, fallback: String) = prefs.getString(key, null)?.trim()?.takeIf { it.isNotEmpty() } ?: fallback
        return StalkerAccount(
            portal = stored("portal_url", StalkerAccount.DEFAULT_PORTAL),
            mac = stored("portal_mac", StalkerAccount.DEFAULT_MAC),
            serial = stored("portal_serial", StalkerAccount.DEFAULT_SERIAL),
            deviceId = stored("portal_device", StalkerAccount.DEFAULT_DEVICE)
        )
    }

    /**
     * Fusion: the viewer's own Stalker subscription, shipped as the default at their explicit request —
     * the same pattern as the bundled maxTV subscription — and overridable in Portal Settings. Stored
     * values win; blanks fall back to the shipped set, never to nothing.
     */
    private fun stalkerAccount2(): StalkerAccount? {
        fun stored(key: String, fallback: String) = prefs.getString(key, null)?.trim()?.takeIf { it.isNotEmpty() } ?: fallback
        return StalkerAccount(
            portal = stored("portal2_url", StalkerAccount.FUSION_DEFAULT_PORTAL),
            mac = stored("portal2_mac", StalkerAccount.FUSION_DEFAULT_MAC),
            serial = stored("portal2_serial", StalkerAccount.FUSION_DEFAULT_SERIAL),
            deviceId = stored("portal2_device", StalkerAccount.FUSION_DEFAULT_DEVICE)
        )
    }

    private fun portalName(id: Int) = if (id == 1) "Fusion" else "maxTV"

    private fun showMaxTvDialog() {
        if (isFinishing || isDestroyed) return
        portalDialog?.dismiss()
        val px = { v: Int -> (v * dp).toInt() }
        val current = stalkerAccount()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(22), px(20), px(22), px(18))
            background = GlassKit.panel(dp, 24f, density = 0.30f)
        }
        container.addView(TextView(this).apply {
            text = "MAXTV · STALKER PORTAL PLAYLIST"
            textSize = 10.5f; letterSpacing = 0.14f; typeface = fBold; setTextColor(Accent.SIGNAL)
        })
        container.addView(TextView(this).apply {
            text = "Portal URL & MAC Address"
            textSize = 18f; typeface = fBold; setTextColor(Accent.TEXT)
            setPadding(0, px(4), 0, px(8))
        })
        fun field(hintText: String, value: String): EditText = EditText(this).apply {
            setText(value); hint = hintText
            setTextColor(Accent.TEXT); setHintTextColor(Accent.FAINT)
            textSize = 13.5f; typeface = fRegular; isSingleLine = true
            setPadding(px(14), px(10), px(14), px(10))
            background = Ui.pill(dp, Accent.SURFACE, 12f).apply {
                setStroke(px(1).coerceAtLeast(1), 0x4400ECF7)
            }
            setOnFocusChangeListener { v, f ->
                (v.background as? GradientDrawable)?.setStroke(px(if (f) 2 else 1).coerceAtLeast(1), if (f) Accent.SIGNAL else 0x4400ECF7)
            }
        }
        val urlInput = field("Portal URL (e.g. http://new.maxtv.be/stalker_portal/c/)", current.portal)
        val macInput = field("MAC Address (e.g. 00:1A:79:EE:03:9F)", current.mac)
        container.addView(urlInput, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = px(8) })
        container.addView(macInput, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = px(12) })
        container.addView(TextView(this).apply {
            text = "FUSION · INCLUDED SUBSCRIPTION"
            textSize = 10.5f; letterSpacing = 0.14f; typeface = fBold; setTextColor(Accent.SIGNAL)
        })
        container.addView(TextView(this).apply {
            text = "Its channels fill the Fusion tab, and any Live TV tap plays from here when it carries the same channel."
            textSize = 12f; typeface = fRegular; setTextColor(Accent.FAINT)
            setPadding(0, px(2), 0, px(8))
        })
        val current2 = stalkerAccount2()
        val url2Input = field("Fusion URL (e.g. http://host/stalker_portal/c/)", current2?.portal.orEmpty())
        val mac2Input = field("Fusion MAC (e.g. 00:1A:79:00:00:00)", current2?.mac.orEmpty())
        val serial2Input = field("Serial / SN (optional, from the subscription slip)", current2?.serial.orEmpty())
        val device2Input = field("Device ID (optional, from the subscription slip)", current2?.deviceId.orEmpty())
        container.addView(url2Input, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = px(8) })
        container.addView(mac2Input, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = px(8) })
        container.addView(serial2Input, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = px(8) })
        container.addView(device2Input, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = px(12) })

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        fun pillBtn(label: String, primary: Boolean, onClick: () -> Unit): TextView = TextView(this).apply {
            text = label; textSize = 12.5f; typeface = fSemi; setTextColor(Accent.TEXT)
            isFocusable = true; isClickable = true
            setPadding(px(15), px(9), px(15), px(9))
            background = Ui.pill(dp, if (primary) Accent.BRAND else 0xCC111115.toInt(), 14f).apply {
                if (!primary) setStroke(px(1).coerceAtLeast(1), 0x44FFFFFF)
            }
            setOnFocusChangeListener { v, f ->
                (v.background as? GradientDrawable)?.setStroke(
                    px(if (f) 2 else if (primary) 0 else 1).coerceAtLeast(if (f) 2 else 0),
                    if (f) Accent.SIGNAL else 0x44FFFFFF
                )
            }
            setOnClickListener { onClick() }
        }
        val dlg = AlertDialog.Builder(this)
            .setView(android.widget.ScrollView(this).apply {
                isFocusable = false
                isFocusableInTouchMode = false
                descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
                addView(container)
            })
            .create()
        dlg.window?.setBackgroundDrawableResource(android.R.color.transparent)
        portalDialog = dlg

        btnRow.addView(pillBtn("Reset Default", primary = false) {
            prefs.edit().remove("portal_url").remove("portal_mac").remove("portal_endpoint")
                .remove("portal2_url").remove("portal2_mac").remove("portal2_serial").remove("portal2_device").remove("portal2_endpoint").apply()
            allPortal = emptyList(); portalVisibleCached = emptyList(); portalFeaturedCached = emptyList(); portalCategoryRowsCached = emptyList()
            portalLoaded = false
            allPortal2 = emptyList(); portal2VisibleCached = emptyList(); portal2FeaturedCached = emptyList(); portal2RowsCached = emptyList()
            portal2Loaded = false
            dlg.dismiss()
            loadPortalChannels(force = true)
            loadPortal2Channels(force = true)
            if (tab == 6 || tab == 10) refreshRows()
        }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = px(8) })
        btnRow.addView(pillBtn("Cancel", primary = false) { dlg.dismiss() },
            LinearLayout.LayoutParams(-2, -2).apply { marginEnd = px(8) })
        btnRow.addView(pillBtn("Save & Reload", primary = true) {
            val newUrl = urlInput.text?.toString()?.trim().orEmpty().ifBlank { StalkerAccount.DEFAULT_PORTAL }
            val newMac = macInput.text?.toString()?.trim().orEmpty().uppercase(Locale.ROOT).ifBlank { StalkerAccount.DEFAULT_MAC }
            val edit = prefs.edit()
                .putString("portal_url", newUrl)
                .putString("portal_mac", newMac)
                .remove("portal_endpoint")
            // Blanks fall back to the shipped Fusion set, the way maxTV blanks fall back to its own.
            val newUrl2 = url2Input.text?.toString()?.trim().orEmpty().ifBlank { StalkerAccount.FUSION_DEFAULT_PORTAL }
            val newMac2 = mac2Input.text?.toString()?.trim().orEmpty().uppercase(Locale.ROOT).ifBlank { StalkerAccount.FUSION_DEFAULT_MAC }
            val newSerial2 = serial2Input.text?.toString()?.trim().orEmpty().ifBlank { StalkerAccount.FUSION_DEFAULT_SERIAL }
            val newDevice2 = device2Input.text?.toString()?.trim().orEmpty().ifBlank { StalkerAccount.FUSION_DEFAULT_DEVICE }
            edit.putString("portal2_url", newUrl2)
                .putString("portal2_mac", newMac2)
                .putString("portal2_serial", newSerial2)
                .putString("portal2_device", newDevice2)
                .remove("portal2_endpoint")
            edit.apply()
            allPortal = emptyList(); portalVisibleCached = emptyList(); portalFeaturedCached = emptyList(); portalCategoryRowsCached = emptyList()
            portalLoaded = false
            allPortal2 = emptyList(); portal2VisibleCached = emptyList(); portal2FeaturedCached = emptyList(); portal2RowsCached = emptyList()
            portal2Loaded = false
            dlg.dismiss()
            loadPortalChannels(force = true)
            loadPortal2Channels(force = true)
            if (tab == 6 || tab == 10) refreshRows()
        })
        container.addView(btnRow)
        dlg.show()
        dlg.window?.setLayout((resources.displayMetrics.widthPixels * 0.78f).toInt().coerceAtMost(px(540)), -2)
    }

    /** A portal failure in the viewer's words: the portal's own refusal when it gave one. */
    private fun portalReason(error: Throwable): String = when (error) {
        is StalkerException -> error.portalDetail.ifBlank { error.status?.let { "HTTP $it" } ?: "no answer" }
        else -> why(error)
    }

    private fun applyJio(list: List<Channel>, fromCache: Boolean = false) {
        if (!fromCache) { jioCatalogLoaded = true; jioInFlight = false }
        if (list == allJio) return
        allJio = list; updateStatus()
        submit(io) {
            val feat = featuredChannels(list)
            val catRows = list.groupBy { it.category }.toSortedMap().map { (name, items) ->
                Row(name, items.take(120).map { Tile.Ch(it) })
            }
            val jioIndSports = IndianSports.filterAndSort(
                items = list,
                nameOf = { it.name },
                categoryOf = { it.category },
                qualityOf = { it.qualityTag }
            )
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                jioFeaturedCached = feat
                jioCategoryRowsCached = if (jioIndSports.isNotEmpty()) {
                    listOf(Row("JioTV · Indian Sports (No English)", jioIndSports.take(80).map { Tile.Ch(it) })) + catRows
                } else catRows
                rebuildChannelIndexAsync()
                if (tab == 2) {
                    refreshRows()
                    if (intro.visibility != View.VISIBLE && currentFocus == null) rowsView.requestFocus()
                } else if (fromCache && tab == 0) {
                    scheduleRefreshRowsKeepFocus(delayMs = 280L)
                }
                if (searchShown) updateResults()
            }
        }
    }
    /** Rebuilds the O(1) channel key index and sorted Indian Sports (NO English) cache off the UI thread. */
    private fun rebuildChannelIndexAsync(snapshotFromCaller: Boolean = true) {
        if (snapshotFromCaller) {
            providerListsSnapshot = listOf(
                "Live" to all,
                "24/7" to allV2,
                "JioTV" to allJio,
                "TATA" to tataJio,
                "maxTV" to allPortal,
                "Fusion" to allPortal2,
                "StarShare" to allXtream,
                "SonyLIV" to allSonySports,
                "ZEE5" to allZee5,
                "TG TV" to allPlaylist
            )
        }
        indianSportsPending.set(true)
        if (!indianSportsRunning.compareAndSet(false, true)) return
        submit(io) {
            try {
                while (indianSportsPending.getAndSet(false)) {
                    val lists = providerListsSnapshot
                    val idx = HashMap<String, Channel>(4096)
                    val sportsCandidates = ArrayList<Channel>(256)
                    val seenSports = HashSet<String>(256)
                    for ((providerLabel, list) in lists) {
                        for (ch in list) {
                            idx[ch.key] = ch
                            if (IndianSports.isIndianSportsChannel(ch.name, ch.category, ch.subtitleHint)) {
                                val srcName = when {
                                    ch.sonySports -> if (ch.category.startsWith("Live Sports", true)) "Live Sports" else "SonyLIV"
                                    ch.xtream -> "StarShare"
                                    ch.portal -> if (ch.portalId == 1) "Fusion" else "maxTV"
                                    ch.jio -> providerLabel
                                    ch.m3u -> "TG TV"
                                    else -> providerLabel
                                }
                                val dedupe = "${srcName}|${IndianSports.dedupeKey(ch.name)}"
                                if (seenSports.add(dedupe)) {
                                    if (ch.sourceLabel.isBlank()) ch.sourceLabel = srcName
                                    sportsCandidates.add(ch)
                                }
                            }
                        }
                    }
                    val sortedSports = IndianSports.filterAndSort(
                        items = sportsCandidates,
                        nameOf = { it.name },
                        categoryOf = { it.category },
                        qualityOf = { it.qualityTag },
                        subtitleOf = { it.subtitleHint }
                    )
                    val groupedRows = buildList {
                        val byGroup = sortedSports.groupBy { IndianSports.groupOf(it.name, it.category) }
                        for (grp in IndianSports.Group.values()) {
                            val items = byGroup[grp].orEmpty()
                            if (items.isNotEmpty()) {
                                add(Row("${grp.label} · Indian", items.take(80).map { Tile.Ch(it) }))
                            }
                        }
                        if (sortedSports.isNotEmpty()) {
                            add(Row("All Indian Sports · Sorted (No English)", sortedSports.take(150).map { Tile.Ch(it) }))
                        }
                    }
                    val newSig = sortedSports.map { it.key }
                    channelIndex = idx
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        val changed = newSig != lastIndianSportsSig
                        lastIndianSportsSig = newSig
                        indianSportsAllCached = sortedSports
                        indianSportsRowsCached = groupedRows
                        if (changed && (tab == 11 || tab == 0)) {
                            scheduleRefreshRowsKeepFocus(requestFocus = false, delayMs = 240L)
                        }
                    }
                }
            } finally {
                indianSportsRunning.set(false)
                // Close race window if an update arrived right after the while condition returned false.
                if (indianSportsPending.get() && !isFinishing && !isDestroyed) {
                    rebuildChannelIndexAsync(snapshotFromCaller = false)
                }
            }
        }
    }

    /** The channel behind a stored key in O(1) time (fallback scan only during early cold boot). */
    private fun channelFor(key: String): Channel? =
        channelIndex[key]
            ?: pool().firstOrNull { it.key == key }
            ?: allJio.firstOrNull { it.key == key }
            ?: tataJio.firstOrNull { it.key == key }
            ?: allV2.firstOrNull { it.key == key }
            ?: allPortal.firstOrNull { it.key == key }
            ?: allPortal2.firstOrNull { it.key == key }
            ?: allSonySports.firstOrNull { it.key == key }
            ?: allZee5.firstOrNull { it.key == key }
            ?: allPlaylist.firstOrNull { it.key == key }
            ?: allXtream.firstOrNull { it.key == key }

    private fun favTiles(): List<Tile> {
        val l = favs.mapNotNull { channelFor(it) }.map { Tile.Ch(it) }
        return if (l.isEmpty()) listOf(Tile.Hint) else l
    }

    /** Channels played lately (newest first), across the tab's list and the playlist. */
    private fun recentRow(): List<Row> {
        val keys = prefs.getString("recent_ch", "")!!.split(",").filter { it.isNotEmpty() }
        val l = keys.mapNotNull { channelFor(it) }.map { Tile.Ch(it) }
        return if (l.isEmpty()) emptyList() else listOf(Row(RECENT, l))
    }
    private fun rememberChannel(c: Channel) {
        val keys = listOf(c.key) + prefs.getString("recent_ch", "")!!.split(",").filter { it.isNotEmpty() && it != c.key }
        prefs.edit().putString("recent_ch", keys.take(20).joinToString(",")).apply()
    }
    private fun featuredChannels(channels: List<Channel>): List<Channel> {
        if (channels.isEmpty()) return emptyList()
        val buckets = Array(6) { ArrayList<Channel>(16) }
        val sample = if (channels.size > 1200) channels.subList(0, 1200) else channels
        for (ch in sample) {
            val n = ch.name.lowercase(Locale.ROOT)
            val c = ch.category.lowercase(Locale.ROOT)
            val rank = when {
                "news" in n || "news" in c -> 0
                "sport" in n || "sport" in c || "cricket" in n || "cricket" in c || "football" in n || "tennis" in n -> 1
                "entertain" in c || "movie" in c || "drama" in c || "serial" in c || "entertain" in n || "movie" in n -> 2
                "kids" in c || "child" in c || "cartoon" in c || "kids" in n || "cartoon" in n -> 3
                "music" in c || "music" in n -> 4
                else -> 5
            }
            buckets[rank].add(ch)
        }
        val out = ArrayList<Channel>(24)
        for (bucket in buckets) {
            bucket.sortWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
            for (ch in bucket) {
                out.add(ch)
                if (out.size >= 24) return out
            }
        }
        return out
    }

    private fun liveRows(channels: List<Channel>, alwaysOn: Boolean = false): List<Row> {
        val trend: List<Tile> = when {
            trendingTitles.isNotEmpty() -> trendingTitles.map { Tile.Mv(it) }
            trendingFailed -> listOf(Tile.Hint)
            else -> List(8) { Tile.Skeleton }
        }
        return buildList {
            if (channels.isNotEmpty()) add(Row(if (alwaysOn) "Always-on Channels" else "Live Channels", featuredChannels(channels).map { Tile.Ch(it) }))
            add(playlistSwitcherRow())
            if (!alwaysOn && portalFeaturedCached.isNotEmpty()) {
                add(Row("maxTV · Playlist", portalFeaturedCached.take(24).map { Tile.Ch(it) }))
            }
            if (!alwaysOn && portal2FeaturedCached.isNotEmpty()) {
                add(Row("Fusion · Playlist", portal2FeaturedCached.take(24).map { Tile.Ch(it) }))
            }
            if (!alwaysOn && xtreamFeaturedCached.isNotEmpty()) {
                add(Row("StarShare · Playlist", xtreamFeaturedCached.take(24).map { Tile.Ch(it) }))
            }
            if (!alwaysOn && indianSportsAllCached.isNotEmpty()) {
                add(Row("Indian Sports · Sorted (No English)", indianSportsAllCached.take(40).map { Tile.Ch(it) }))
            }
            if (!alwaysOn && allSonySports.isNotEmpty()) {
                add(Row("SonyLIV & Live Sports", allSonySports.take(24).map { Tile.Ch(it) }))
            }
            if (!alwaysOn) add(Row("Trending Now", trend, landscape = trendingTitles.isNotEmpty()))
            if (!alwaysOn && homeRecRows.isNotEmpty()) addAll(homeRecRows)
            add(Row(FAV, favTiles()))
            addAll(recentRow())
            addAll(channels.groupBy { it.category }.toSortedMap().map { (name, items) -> Row(name, items.take(120).map { Tile.Ch(it) }) })
        }
    }

    /**
     * The JioTV tab is the playlist section. Its own native lookup answers 451 for everything now, so a
     * tap traces the same channel across the working portals first and only then tries Jio's own lookup.
     */
    private fun jioRows(channels: List<Channel>): List<Row> {
        val jioFavs = favs.mapNotNull { channelFor(it) }
            .filter { PortalLanguages.keeps(it.name, it.category) }
            .map { Tile.Ch(it) }
            .ifEmpty { listOf(Tile.Hint) }
        val jioRecent = prefs.getString("recent_ch", "")!!.split(",")
            .filter { it.isNotEmpty() }
            .mapNotNull { channelFor(it) }
            .filter { PortalLanguages.keeps(it.name, it.category) }
            .map { Tile.Ch(it) }
        return buildList {
            add(playlistSwitcherRow())
            if (channels.isEmpty() && jioInFlight) {
                add(Row("Loading…", List(8) { Tile.Skeleton }))
            }
            if (channels.isNotEmpty()) add(Row("JioTV · Featured", jioFeaturedCached.ifEmpty { featuredChannels(channels) }.map { Tile.Ch(it) }))
            add(Row(FAV, jioFavs))
            if (jioRecent.isNotEmpty()) add(Row(RECENT, jioRecent))
            if (jioCategoryRowsCached.isNotEmpty()) addAll(jioCategoryRowsCached)
            else addAll(channels.groupBy { it.category }.toSortedMap().map { (name, items) -> Row(name, items.take(120).map { Tile.Ch(it) }) })
        }
    }

    private fun downloadsRow(): List<Row> {
        val entries = VodDownloads.list(this)
        if (entries.isEmpty()) return emptyList()
        val tiles = entries.map { e ->
            val title = Movies.Title(
                imdb = "dl:${e.id}",
                tmdb = e.tmdb,
                type = e.type,
                name = if (e.isSeries) "${e.name} · S${e.season}E${e.episode}" else e.name,
                poster = e.poster,
                background = e.poster,
                logo = "",
                year = e.badgeLabel(),
                rating = e.quality.ifBlank { e.format },
                genres = listOf(e.server.ifBlank { "Offline" }),
                description = e.statusLabel()
            )
            Tile.Mv(title)
        }
        return listOf(Row("Downloads", tiles))
    }

    private fun continueRow(): List<Row> {
        val recent = Movies.recent(prefs)
        val l = when (tab) {
            8 -> recent
            4 -> recent.filter { it.type == "series" }
            else -> recent.filter { it.type == "movie" }
        }.map { Tile.Mv(it) }
        return downloadsRow() + if (l.isEmpty()) emptyList() else listOf(Row(CONTINUE, l))
    }
    /**
     * Loads the shelves of one VOD tab (2 = Movies, 3 = Series) in parallel and shows each one the moment it (and those above it) are ready.
     * A title is shown only in the first shelf that has it, so the same poster no longer repeats down the page.
     */
    private fun catalogFailureLabel(error: Exception): String {
        val message = error.message.orEmpty()
        if (message.matches(Regex("HTTP [0-9]{3}"))) return message.replace(' ', '_')
        return when (error) {
            is javax.net.ssl.SSLException -> "TLS"
            is java.net.UnknownHostException -> "DNS"
            is java.net.SocketTimeoutException -> "timeout"
            is java.net.ConnectException -> "connect"
            else -> "network"
        }
    }

    private fun loadOgCatalog(force: Boolean = false) {
        if (ogLoading || (!force && ogRows.isNotEmpty())) return
        ogLoading = true; ogError = null; updateStatus()
        VodIoPool.coordinator.execute {
            val platformShelves = Movies.PLATFORM_SHELVES
            val platformResults = arrayOfNulls<List<Movies.Title>>(platformShelves.size)
            var elfuraCat: ElfuraClient.Catalog? = null
            val firstError = java.util.concurrent.atomic.AtomicReference<String?>(null)
            val lock = Any()

            fun publishSnapshot(finished: Boolean) {
                val snapshot = synchronized(lock) {
                    buildList {
                        elfuraCat?.let { cat ->
                            if (cat.movies.isNotEmpty()) add(Row("Trending Movies · OG", cat.movies.map { Tile.Mv(it) }))
                            if (cat.series.isNotEmpty()) add(Row("Trending Series · OG", cat.series.map { Tile.Mv(it) }))
                            if (cat.anime.isNotEmpty()) add(Row("Anime · OG", cat.anime.map { Tile.Mv(it) }))
                        }
                        platformShelves.forEachIndexed { idx, shelf ->
                            val titles = platformResults[idx].orEmpty()
                            if (titles.isNotEmpty()) add(Row(shelf.title, titles.map { Tile.Mv(it) }))
                        }
                    }
                }
                runOnUiThread {
                    if (finished) ogLoading = false
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    val hadRows = ogRows.isNotEmpty()
                    if (snapshot.isNotEmpty() || finished) {
                        ogRows = snapshot
                    }
                    if (finished && snapshot.isEmpty()) {
                        ogError = firstError.get() ?: "empty"
                    } else if (snapshot.isNotEmpty()) {
                        ogError = null
                    }
                    if ((tab == 3 || tab == 8) && (snapshot.isNotEmpty() || finished)) {
                        if (tab == 3 && vodRows[0].isNotEmpty()) refreshRowsKeepFocus(requestFocus = false)
                        else refreshRows()
                        if (!hadRows && snapshot.isNotEmpty() && segs.none { it.isFocused } &&
                            phoneSegs.none { it.isFocused } && !searchBtn.isFocused && !searchShown
                        ) {
                            rowsView.requestFocus()
                        }
                    }
                    updateStatus()
                }
            }

            try {
                val tasks = ArrayList<() -> Unit>(platformShelves.size + 1)
                tasks.add {
                    try {
                        val cat = ElfuraClient.catalog(Movies.diskDir, force = force)
                        synchronized(lock) { elfuraCat = cat }
                        if (!cat.isEmpty) publishSnapshot(finished = false)
                    } catch (e: Exception) {
                        firstError.compareAndSet(null, catalogFailureLabel(e))
                    }
                }
                platformShelves.forEachIndexed { idx, shelf ->
                    tasks.add {
                        try {
                            val items = Movies.shelf(shelf)
                            synchronized(lock) { platformResults[idx] = items }
                            if (idx < 3 && items.isNotEmpty()) publishSnapshot(finished = false)
                        } catch (e: Exception) {
                            firstError.compareAndSet(null, catalogFailureLabel(e))
                        }
                    }
                }
                VodIoPool.mapParallel(tasks, timeoutMs = 20_000L, maxConcurrency = 3) { fn -> fn() }
            } finally {
                publishSnapshot(finished = true)
            }
        }
    }

    private fun loadVod(t: Int) {
        if (t == 8) { loadOgCatalog(); return }
        if (t == 3 && ogRows.isEmpty() && !ogLoading) loadOgCatalog()
        val idx = t - 3
        if (idx !in 0..1 || vodLoading[idx] || vodRows[idx].isNotEmpty()) return
        vodLoading[idx] = true; vodError[idx] = null; updateStatus()
        val shelves = Movies.shelves(if (idx == 1) "series" else "movie")
        VodIoPool.coordinator.execute {
            val n = shelves.size
            val res = arrayOfNulls<List<Movies.Title>>(n); val done = BooleanArray(n)
            val firstError = java.util.concurrent.atomic.AtomicReference<String?>(null)
            var published = 0
            val publish = {
                runOnUiThread {
                    synchronized(res) {
                        var k = published
                        while (k < n && done[k]) k++
                        if (k > published) {
                            published = k
                            val fresh = dedupeShelves(shelves, res, k, vodRows[idx])
                            val before = vodRows[idx].size; vodRows[idx] = fresh
                            if (tab == t) {
                                if (before == 0) {
                                    refreshRows()
                                    if (segs.none { it.isFocused } && !searchBtn.isFocused && !searchShown) rowsView.requestFocus()
                                } else {
                                    scheduleRefreshRowsKeepFocus(requestFocus = false)
                                }
                            }
                            updateStatus()
                        }
                    }
                }
            }
            VodIoPool.mapParallel(shelves.indices.toList(), timeoutMs = 35_000L, maxConcurrency = 3) { i ->
                val sh = shelves[i]
                try { val l = Movies.shelf(sh); if (l.isNotEmpty()) synchronized(res) { res[i] = l } }
                catch (error: Exception) { firstError.compareAndSet(null, catalogFailureLabel(error)) }
                synchronized(res) { done[i] = true }
                publish()
            }
            runOnUiThread {
                vodLoading[idx] = false
                if (vodRows[idx].isEmpty()) vodError[idx] = firstError.get() ?: "empty"
                updateStatus()
            }
        }
    }

    /** Builds balanced shelves (16-24 items) for the first [upTo] shelves: unique unseen titles first, then topped up so rows never shrink to 2-3 items. */
    private fun dedupeShelves(shelves: List<Movies.Shelf>, res: Array<List<Movies.Title>?>, upTo: Int, old: List<Row>): List<Row> {
        val out = ArrayList<Row>()
        val byTitle = old.associateBy { it.title }
        val seen = HashSet<String>()
        for (i in 0 until upTo) {
            val l = res[i] ?: continue
            val unseen = l.filter { seen.add(it.imdb) }.take(24)
            val keep = if (unseen.size >= 14 || l.size <= unseen.size) {
                unseen
            } else {
                val chosenIds = unseen.map { it.imdb }.toHashSet()
                val extras = l.filter { it.imdb !in chosenIds }.take(18 - unseen.size)
                unseen + extras
            }
            if (keep.isEmpty()) continue
            val tiles = keep.map { Tile.Mv(it) }
            val title = shelves[i].title
            out.add(byTitle[title]?.takeIf { it.tiles == tiles } ?: Row(title, tiles))
        }
        return out
    }

    private fun scheduleRefreshRowsKeepFocus(requestFocus: Boolean = false, delayMs: Long = 160L) {
        if (isFinishing || isDestroyed) return
        if (requestFocus) coalescedRefreshFocus = true
        ui.removeCallbacks(coalescedRefreshRunnable)
        ui.postDelayed(coalescedRefreshRunnable, delayMs)
    }

    private fun commitRowsSafely(nextRows: List<Row>, afterCommit: (() -> Unit)? = null) {
        val snapshot = nextRows.map { r -> Row(r.title, ArrayList(r.tiles), r.landscape) }
        rows = snapshot
        if (rowsView.isComputingLayout) {
            pendingAdapterCommit = snapshot to afterCommit
            ui.removeCallbacks(applyPendingAdapterCommitRunnable)
            ui.post(applyPendingAdapterCommitRunnable)
        } else {
            pendingAdapterCommit = null
            ui.removeCallbacks(applyPendingAdapterCommitRunnable)
            adapterRows = snapshot
            inner.clear()
            rowAdapter.notifyDataSetChanged()
            afterCommit?.invoke()
        }
    }

    private fun refreshRows() {
        try {
            buildRows()
        } catch (t: Throwable) {
            // Row building runs on the main thread after every list arrives; a throw here closed the app.
            CrashLog.record(this, t, "rows")
            commitRowsSafely(emptyList())
            playMsg("This section could not be drawn. Another section will still work.")
        }
    }

    private fun buildRows() {
        val computed = when (tab) {
            0 -> liveRows(all)
            1 -> liveRows(allV2, alwaysOn = true)
            2 -> jioRows(allJio)
            5 -> tataRows(tataJio)
            6 -> portalRows(allPortal)
            7 -> playlistRows(allPlaylist)
            9 -> xtreamRows()
            10 -> fusionRows(allPortal2)
            11 -> sonySportsRows(allSonySports)
            12 -> zee5Rows(allZee5)
            else -> { loadVod(tab); continueRow() + vodRowsFor(tab).ifEmpty { loadingRowsFor(tab) } }
        }
        val finalRows = viewRows(computed)
        setHeroCollapsed(false)
        entranceUntil = SystemClock.uptimeMillis() + 900
        commitRowsSafely(finalRows) {
            setHero(openingHeroTile(), immediate = true)
            setHero2(secondHeroTile(), immediate = true)
            scheduleHeroRotation(reset = true)
            updateStatus(); styleSegs()
            // Captions paint over finished shelves: a throw here must never reach the rows' own catch.
            runCatching { prefetchGuideForRows() }
            renderFlixChips()
            // First paint owns initial focus: with no interaction yet, the shelf takes focus instead of
            // leaving the viewer parked on the tab strip above an open playlist.
            if (!launchInteraction && layer.visibility != View.VISIBLE && !searchShown &&
                (currentFocus == null || currentFocus in segs || currentFocus in phoneSegs) && rowsHaveTiles()
            ) {
                rowsView.requestFocus()
            }
        }
    }

    private fun toggleFav(c: Channel) {
        val s = favs.toMutableSet(); val added = s.add(c.key); if (!added) s.remove(c.key)
        favs = s; prefs.edit().putStringSet("favs", s).apply()
        Toast.makeText(this, if (added) "Added to favorites" else "Removed from favorites", Toast.LENGTH_SHORT).show()
        for ((ri, ad) in inner) {
            val idx = adapterRows.getOrNull(ri)?.tiles?.indexOfFirst { it is Tile.Ch && it.c.key == c.key } ?: -1
            if (idx >= 0 && !rowsView.isComputingLayout) ad.notifyItemChanged(idx, "fav")
        }
        val favRow = rows.indexOfFirst { it.title == FAV }
        if (favRow >= 0) {
            scheduleRefreshRowsKeepFocus(requestFocus = false, delayMs = 60L)
        }
        (heroTile as? Tile.Ch)?.let { if (it.c.key == c.key) fillHero(it) }
    }

    private fun switchTab(t: Int) {
        try {
            if (t == tab) {
                if ((t == 3 || t == 4) && vodRows[t - 3].isEmpty() && !vodLoading[t - 3]) loadVod(t)
                if (t == 8 && ogRows.isEmpty() && !ogLoading) loadOgCatalog(force = true)
                if (t == 9) {
                    if (!xtreamAccount().isConfigured) showStarShareDialog()
                    else loadXtreamCurrentMode(force = true)
                    return
                }
                // A section that failed while loading is retried by selecting it again.
                if (t == 2 && !jioCatalogLoaded && !jioInFlight) { jioRetried = false; loadJioChannels() }
                if (t == 5 && tataJio.isEmpty() && !tataLoaded) loadTataChannels()
                if (t == 6 && !portalLoaded) loadPortalChannels(force = true)
                if (t == 6 && stalkerAccount2() != null && !portal2Loaded) loadPortal2Channels(force = true)
                if (t == 10) { if (stalkerAccount2() != null) loadPortal2Channels(force = true) else showMaxTvDialog() }
                if (t == 11 && !sonySportsInFlight) { loadSonySportsChannels(force = true); return }
                if (t == 12 && !zee5InFlight) { loadZee5Channels(force = true); return }
                if (t == 7 && !playlistLoaded && !playlistInFlight) loadPlaylistChannels()
                if (t == 0 && trendingTitles.isEmpty()) loadHomeTrending()
                return
            }
            // A list is fetched the first time its section is opened, never blocking the UI thread.
            if (t == 2 && !jioCatalogLoaded) loadJioChannels()
            if (t == 5 && tataJio.isEmpty()) loadTataChannels()
            if (t == 6 && !portalLoaded) loadPortalChannels()
            if (t == 6 && stalkerAccount2() != null && !portal2Loaded) loadPortal2Channels()
            if (t == 10) loadPortal2Channels()
            if (t == 11 && !sonySportsLoaded && !sonySportsInFlight) loadSonySportsChannels()
            if (t == 12 && !zee5Loaded && !zee5InFlight) loadZee5Channels()
            if (t == 7 && !playlistLoaded) loadPlaylistChannels()
            if (t == 0 && trendingTitles.isEmpty()) loadHomeTrending()
            if (t == 9) {
                if (xtreamAccount().isConfigured) loadXtreamCurrentMode(force = false)
                else if (!xtreamPromptedThisRun) {
                    xtreamPromptedThisRun = true
                    ui.postDelayed({ if (!isFinishing && !isDestroyed && tab == 9 && !xtreamAccount().isConfigured) showStarShareDialog() }, 240)
                }
            }
            // Instant tab switch without glitch animation overhead
            val dir = if (t > tab) 1 else -1
            ui.removeCallbacks(heroRotate)
            tab = t; layoutHero(); stopPreview(destroyWebView = false)
            flixChip = null; flixSort = FlixView.SORT_DEFAULT; flixFilter = false
            rowsView.animate().cancel()
            refreshRows()
            rowsView.scrollToPosition(0)
            val animScale = runCatching {
                android.provider.Settings.Global.getFloat(contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
            }.getOrDefault(1f)
            if (!constrainedDevice && animScale > 0f && rowsView.isAttachedToWindow) {
                val shift = 14 * dp * dir
                rowsView.alpha = 0.55f
                rowsView.translationY = shift
                rowsView.animate().alpha(1f).translationY(0f).setDuration(160).setInterpolator(DecelerateInterpolator(1.8f)).start()
            } else {
                rowsView.alpha = 1f
                rowsView.translationY = 0f
            }
        } catch (err: Throwable) {
            CrashLog.record(this, err, "switchTab:$t")
            playMsg("Could not switch to this section right now.")
        }
    }

    // ---------- hero ----------
    private var pendingHero2Tile: Tile? = null
    private var pendingPrefetchUrls: List<String> = emptyList()
    private val heroRunnable = Runnable {
        if (isFinishing || isDestroyed || heroCollapsed) return@Runnable
        applyHero(heroTile)
        pendingHero2Tile?.let { fillHero2(it) }
        pendingHero2Tile = null
        val urls = pendingPrefetchUrls
        pendingPrefetchUrls = emptyList()
        urls.forEach { prefetch(it) }
    }

    // Home turns its hero over through the trending shelf; the decision lives in HeroRotation.
    private var heroSpot = 0
    private val heroRotate = Runnable { rotateHero() }
    private var heroCollapsed = false
    // True while a film card holds the hero. A focused channel card does not: home keeps turning its films.
    private var heroFilmFocus = false

    /** The film card under the remote owns the hero; a channel card never does. */
    private fun filmCardHoldsHero(): Boolean {
        val f = currentFocus ?: return false
        return heroFilmFocus && isInside(f, rowsView)
    }

    private fun isTrailerBusy(): Boolean =
        trailerActive ||
            previewPlayer != null ||
            trailerPending ||
            (trailerLoading && SystemClock.elapsedRealtime() < trailerLoadingUntilMs)

    private fun scheduleHeroRotation(reset: Boolean = false) {
        ui.removeCallbacks(heroRotate)
        if (reset) heroSpot = 0
        if (HeroRotation.allowed(tab, trendingTitles.size, heroCollapsed, browsingShelf = filmCardHoldsHero(),
                playing = layer.visibility == View.VISIBLE, searching = searchShown, trailerPlaying = isTrailerBusy())) {
            ui.postDelayed(heroRotate, HeroRotation.PERIOD_MS)
        }
    }

    private fun rotateHero() {
        if (isFinishing || isDestroyed) return
        val browsing = filmCardHoldsHero()
        if (!HeroRotation.allowed(tab, trendingTitles.size, heroCollapsed, browsing,
                playing = layer.visibility == View.VISIBLE, searching = searchShown, trailerPlaying = isTrailerBusy())) {
            // Keep timer alive while browsing/trailer-busy so rotation resumes only after trailer stops.
            if (!heroCollapsed && tab == HeroRotation.HOME && !searchShown && layer.visibility != View.VISIBLE) {
                ui.postDelayed(heroRotate, HeroRotation.PERIOD_MS)
            } else heroSpot = 0
            return
        }
        heroSpot = HeroRotation.next(heroSpot, trendingTitles.size)
        setHero(Tile.Mv(trendingTitles[heroSpot]))
        setHero2(Tile.Mv(trendingTitles[HeroRotation.next(heroSpot, trendingTitles.size)]))
        ui.postDelayed(heroRotate, HeroRotation.PERIOD_MS)
    }

    /** Advances to the next hero carousel card when the active hero trailer finishes playing. */
    private fun advanceHeroFromTrailer(current: Movies.Title) {
        if (isFinishing || isDestroyed || heroCollapsed || searchShown || layer.visibility == View.VISIBLE) return
        if (heroCarouselMode == "movie" && heroCarouselItems.size > 1) {
            val curKey = titleIdentity(current)
            val idx = heroCarouselItems.indexOfFirst { titleIdentity(it) == curKey }.coerceAtLeast(0)
            val next = heroCarouselItems[(idx + 1) % heroCarouselItems.size]
            heroSpot = (idx + 1) % heroCarouselItems.size
            setHero(Tile.Mv(next), immediate = true)
            scheduleHeroRotation(reset = false)
            return
        }
        val pool = heroPoolForCurrentTab()
        if (tab in setOf(0, 3, 4, 8) && pool.size > 1) {
            val curKey = titleIdentity(current)
            val curIdx = pool.indexOfFirst { titleIdentity(it) == curKey }.let { if (it >= 0) it else heroSpot }
            heroSpot = HeroRotation.next(curIdx, pool.size)
            setHero(Tile.Mv(pool[heroSpot]), immediate = true)
            if (tab == HeroRotation.HOME) setHero2(Tile.Mv(pool[HeroRotation.next(heroSpot, pool.size)]))
            scheduleHeroRotation(reset = false)
        }
    }

    /**
     * A trending film on the home section, the first channel on the channel sections. Home never opens on a
     * channel: until the films land it shows the brand treatment, then the first film replaces it.
     */
    private fun openingHeroTile(): Tile? = when (tab) {
        0 -> trendingTitles.firstOrNull()?.let { Tile.Mv(it) } ?: rows.firstOrNull()?.tiles?.firstOrNull()
        1, 2, 5, 7 -> featuredChannels(pool()).firstOrNull()?.let { Tile.Ch(it) } ?: rows.firstOrNull()?.tiles?.firstOrNull()
        3 -> heroPoolForCurrentTab().firstOrNull()?.let { Tile.Mv(it) } ?: rows.firstOrNull()?.tiles?.firstOrNull { it is Tile.Mv && !it.m.isSeries }
        4 -> heroPoolForCurrentTab().firstOrNull()?.let { Tile.Mv(it) } ?: rows.firstOrNull()?.tiles?.firstOrNull { it is Tile.Mv && it.m.isSeries }
        8 -> heroPoolForCurrentTab().firstOrNull()?.let { Tile.Mv(it) } ?: rows.firstOrNull()?.tiles?.firstOrNull { it is Tile.Mv }
        6 -> portalFeaturedCached.firstOrNull()?.let { Tile.Ch(it) } ?: rows.firstOrNull()?.tiles?.firstOrNull()
        10 -> portal2FeaturedCached.firstOrNull()?.let { Tile.Ch(it) } ?: rows.firstOrNull()?.tiles?.firstOrNull()
        11 -> indianSportsAllCached.firstOrNull()?.let { Tile.Ch(it) } ?: allSonySports.firstOrNull()?.let { Tile.Ch(it) } ?: rows.firstOrNull()?.tiles?.firstOrNull()
        12 -> allZee5.firstOrNull()?.let { Tile.Ch(it) } ?: rows.firstOrNull()?.tiles?.firstOrNull()
        9 -> when {
            !xtreamAccount().isConfigured -> null
            xtreamMode == 0 -> xtreamFeaturedCached.firstOrNull()?.let { Tile.Ch(it) } ?: rows.firstOrNull()?.tiles?.firstOrNull()
            else -> vodRowsFor(9).firstOrNull()?.tiles?.firstOrNull { it is Tile.Mv }
        }
        else -> rows.firstOrNull()?.tiles?.firstOrNull()
    }
    // ---------- flix home ----------
    /** The shelves as the sort/filter pill leaves them; the default view is the identity. */
    private fun viewRows(base: List<Row>): List<Row> = FlixView.apply(base, flixSort, flixFilter, favs, vodTab)

    private fun updateFlixHeader() {
        findViewById<TextView>(R.id.sectionTitle).text = FlixView.headerFor(flixTabName, flixChip, vodTab)
    }

    /** The sort/filter pill: gold answers an active view, pale answers rest. */
    private fun styleFlixView() {
        val pale = 0xB3FFFFFF.toInt()
        flixSortBtn.imageTintList = ColorStateList.valueOf(if (flixSort == FlixView.SORT_DEFAULT) pale else FlixColors.GOLD)
        flixSortBtn.contentDescription = when (flixSort) {
            FlixView.SORT_AZ -> "Sort: A to Z"; FlixView.SORT_RATING -> "Sort: top rated"; else -> "Sort shelves"
        }
        flixFilterBtn.imageTintList = ColorStateList.valueOf(if (flixFilter) FlixColors.GOLD else pale)
        flixFilterBtn.contentDescription = if (flixFilter) "Filter on" else "Filter shelves"
    }

    /** The chip strip under the heroes: the tab's own destinations, kept across rebuilds. */
    private fun renderFlixChips() {
        val chips = FlixChips.chipsFor(tab, rows, vodTab)
        val keepId = flixChip?.id?.takeIf { id -> chips.any { it.id == id } }
        flixChip = chips.firstOrNull { it.id == keepId }
        val focusedId = (currentFocus?.tag as? String)?.takeIf { it.startsWith("flix:") }?.drop(5)
        flixChips.removeAllViews()
        if (!BuildConfig.MOBILE || chips.isEmpty()) { findViewById<View>(R.id.flixChipScroll).visibility = View.GONE; return }
        findViewById<View>(R.id.flixChipScroll).visibility = View.VISIBLE
        val selected = flixChip
        for (chip in chips) {
            val sel = chip == selected
            val tv = TextView(this).apply {
                text = "${chip.glyph}  ${chip.label}"
                textSize = if (compact) 11f else 12.5f
                typeface = fSemi
                isFocusable = true; isClickable = true
                clipToOutline = true
                defaultFocusHighlightEnabled = false
                tag = "flix:${chip.id}"
                setTextColor(if (sel) FlixColors.INK else FlixColors.PAPER)
                // Luma TV genre pill chips: frost-white #E6F2F8 when selected, subtle glass at rest.
                val restPill = Ui.pill(dp, FlixColors.CHIP, 999f).apply {
                    setStroke((1 * dp).toInt().coerceAtLeast(1), Ui.alpha(Color.WHITE, 0.12f))
                }
                val activePill = Ui.pill(dp, FlixColors.CHIP_SELECTED, 999f).apply {
                    setStroke((1 * dp).toInt().coerceAtLeast(1), FlixColors.CHIP_SELECTED)
                }
                background = if (sel) activePill else restPill
                setPadding((18 * dp).toInt(), (9 * dp).toInt(), (18 * dp).toInt(), (9 * dp).toInt())
                nextFocusUpId = R.id.heroMedia; nextFocusDownId = R.id.rows
                setOnFocusChangeListener { v, f ->
                    background = if (sel || f) activePill else restPill
                    setTextColor(if (sel || f) FlixColors.INK else FlixColors.PAPER)
                    focusAnim(v, f)
                }
                setOnClickListener {
                    flixChip = chip
                    renderFlixChips()
                    updateFlixHeader()
                    (rowsView.layoutManager as? LinearLayoutManager)
                        ?.scrollToPositionWithOffset(chip.row.coerceAtMost(rows.size - 1).coerceAtLeast(0), 0)
                    flixChips.findViewWithTag<View>("flix:${chip.id}")?.requestFocus()
                }
                layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginEnd = (10 * dp).toInt() }
            }
            flixChips.addView(tv)
            if (chip.id == focusedId) tv.requestFocus()
        }
        updateFlixHeader()
    }

    /** The wide card's feature: the runner-up wherever the hero's own feature comes from. */
    private fun secondHeroTile(): Tile? = when (tab) {
        0 -> trendingTitles.getOrNull(1)?.let { Tile.Mv(it) }
        1, 2, 5, 7 -> featuredChannels(pool()).getOrNull(1)?.let { Tile.Ch(it) }
            ?: rows.firstOrNull()?.tiles?.getOrNull(1)
        3, 4, 8 -> heroPoolForCurrentTab().getOrNull(1)?.let { Tile.Mv(it) }
        6 -> portalFeaturedCached.getOrNull(1)?.let { Tile.Ch(it) }
            ?: rows.firstOrNull()?.tiles?.getOrNull(1)
        10 -> portal2FeaturedCached.getOrNull(1)?.let { Tile.Ch(it) }
            ?: rows.firstOrNull()?.tiles?.getOrNull(1)
        9 -> when {
            !xtreamAccount().isConfigured -> null
            xtreamMode == 0 -> xtreamFeaturedCached.getOrNull(1)?.let { Tile.Ch(it) }
                ?: rows.firstOrNull()?.tiles?.getOrNull(1)
            else -> vodRowsFor(9).firstOrNull()?.tiles?.filterIsInstance<Tile.Mv>()?.getOrNull(1)
        }
        else -> rows.firstOrNull()?.tiles?.getOrNull(1)
    }

    private fun setHero2(t: Tile?, immediate: Boolean = false) {
        hero2Tile = t
        if (heroCollapsed) return
        if (immediate) {
            pendingHero2Tile = null
            fillHero2(t)
        } else {
            pendingHero2Tile = t
        }
    }

    /** The wide card: the next feature beside the hero, filled the same way, without the extras. */
    private fun fillHero2(t: Tile?) {
        val key = when (t) {
            is Tile.Ch -> "ch:" + t.c.key
            is Tile.Mv -> "mv:" + t.m.imdb
            else -> "brand"
        }
        hero2Key = key
        if (t !is Tile.Mv) {
            hero2Backdrop.setImageDrawable(null)
            hero2Backdrop.visibility = View.GONE
        }
        when (t) {
            is Tile.Ch -> {
                hero2Badge.text = (if (t.c.v2) "24/7   ·   " else "") + t.c.category
                hero2Title.text = t.c.name
                hero2Play.text = "▶   Play Live"
            }
            is Tile.Mv -> {
                hero2Badge.text = listOfNotNull(
                    t.m.year.takeIf { it.isNotEmpty() },
                    t.m.genres.firstOrNull()?.takeIf { it.isNotBlank() },
                    t.m.rating.takeIf { it.isNotEmpty() }?.let { "★ $it" }
                ).joinToString("  ·  ")
                hero2Title.text = t.m.name
                hero2Play.text = if (t.m.imdb.startsWith("xtream_series:")) "▶   Episodes" else "▶   Play"
                val artwork = t.m.background.ifBlank { t.m.poster }
                if (artwork.isBlank()) {
                    hero2Backdrop.setImageDrawable(null)
                    hero2Backdrop.visibility = View.GONE
                } else {
                    hero2Backdrop.visibility = View.VISIBLE
                    hero2Backdrop.load(artwork) {
                        crossfade(360)
                        listener(onError = { _, _ ->
                            if (hero2Key == key) {
                                hero2Backdrop.setImageDrawable(null)
                                hero2Backdrop.visibility = View.GONE
                            }
                        })
                    }
                }
            }
            else -> {
                hero2Badge.text = when (tab) {
                    2 -> jioMsg.ifBlank { "JIOTV" }
                    6 -> portalMsg.ifBlank { "MAXTV" }
                    10 -> portal2Msg.ifBlank { "FUSION" }
                    9 -> xtreamMsg.ifBlank { "STARSHARE" }
                    else -> "LIVE · FILMS · SERIES"
                }
                hero2Title.text = when (tab) {
                    2 -> "JioTV"
                    6 -> "maxTV"
                    10 -> "Fusion"
                    9 -> "StarShare"
                    else -> "STREAMR"
                }
                hero2Play.text = if (tab == 9 && !xtreamAccount().isConfigured) "▶  Sign in to StarShare" else ""
            }
        }
        hero2Play.visibility = if (hero2Play.text.isNullOrBlank()) View.GONE else View.VISIBLE
    }

    /** The hero cards are big tiles: one press runs the feature's primary action, whatever it is. */
    private fun performHeroPrimary(t: Tile?) {
        when (t) {
            is Tile.Ch -> {
                // The hero can show a playlist tile; it must then play that tile, not the TG catalogue's first row.
                val pool = when {
                    t.c.v2 -> allV2
                    t.c.jio -> if (tab == 5 && tataJio.isNotEmpty()) tataJio else allJio
                    t.c.xtream -> visibleXtreamChannels()
                    t.c.sonySports -> allSonySports
                    t.c.portal -> if (t.c.portalId == 1) visiblePortal2Channels() else visiblePortalChannels()
                    t.c.m3u -> allPlaylist
                    else -> all
                }
                shown = pool.ifEmpty { listOf(t.c) }; shownCat = t.c.category
                play(shown.indexOfFirst { it.key == t.c.key }.coerceAtLeast(0))
            }
            is Tile.Mv -> {
                stopPreview()
                val m = t.m
                when {
                    m.imdb.startsWith("xtream_vod:") -> playXtreamVod(m)
                    m.imdb.startsWith("xtream_series:") -> openXtreamSeriesEpisodes(m)
                    else -> {
                        val preferred = if (tab == 8) FrostProvider.OG.id else FrostProvider.OG.id
                        // First-click play for both movies and series (S1E1 for series if no prior progress).
                        if (m.tmdb > 0) {
                            Movies.saveTitle(prefs, m)
                            MoviePlayerActivity.open(
                                this@MainActivity, m,
                                season = if (m.isSeries) 1 else 0,
                                episode = if (m.isSeries) 1 else 0,
                                episodes = emptyList(),
                                provider = preferred
                            )
                        } else DetailActivity.open(this@MainActivity, m, provider = preferred)
                    }
                }
            }
            else -> if (tab == 9) showStarShareDialog()
        }
    }

    /** The cards hold the title, facts/category badge, live programme info (when available), and the play row. */
    private fun applyFlixHeroTrim() {
        val ch = (heroTile as? Tile.Ch)?.c
        val spotlightMode = !BuildConfig.MOBILE && !compact && (tab in setOf(2, 6, 9, 10, 11, 12) || ch != null)
        val hasLogo = ch != null && resolveChannelLogo(ch).isNotBlank()
        heroMono.visibility = if (ch != null && !hasLogo && !spotlightMode) View.VISIBLE else View.GONE
        heroDot.visibility = if (heroTile != null || tab == 9) View.VISIBLE else View.GONE
        if (ch == null) {
            heroProg.visibility = View.GONE
            heroProgress.visibility = View.GONE
        }
        heroBadge.setTextColor(0xFFEDE9E2.toInt())
        heroPulse?.cancel(); heroPulse = null
        heroPlayLabel.text = when (val t = heroTile) {
            is Tile.Ch -> "▶   Watch Live"
            is Tile.Mv -> if (t.m.imdb.startsWith("xtream_series:")) "▶   Episodes" else "▶   Watch Now"
            else -> if (tab == 9 && !xtreamAccount().isConfigured) "▶   Sign in" else "▶   Watch Now"
        }
    }

    /** The counters under a poster: rating gold-starred, then the year. */
    private fun posterMetaText(m: Movies.Title): String {
        val parts = ArrayList<String>()
        m.rating.takeIf { it.isNotEmpty() }?.let { parts += "★ $it" }
        m.year.takeIf { it.isNotEmpty() }?.let { parts += it }
        if (parts.isEmpty()) m.genres.firstOrNull()?.takeIf { it.isNotBlank() }?.let { parts += it }
        return parts.joinToString("  |  ")
    }

    /** The bell's red dot: a release is waiting that a silent check held for the shelf. */
    private fun updateFlixBadge() {
        if (isFinishing || isDestroyed) return
        runCatching { flixBellBadge.visibility = if (pendingUpdate != null) View.VISIBLE else View.GONE }
    }

    /** The profile chip: this build, the update answer, Remote Mic status, and the accounts that need attention. */
    private fun showAboutSheet() {
        if (isFinishing || isDestroyed) return
        aboutDialog?.dismiss()
        val micEnabled = RemoteVoiceKeyService.isEnabled(this)
        val dp = resources.displayMetrics.density
        val padH = (24f * dp).toInt()
        val padV = (12f * dp).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padV, padH, (4f * dp).toInt())
        }
        val infoView = TextView(this).apply {
            text = "Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT} · ${Build.MODEL.take(48)}\n" +
                "StarShare: ${if (xtreamAccount().isConfigured) "signed in" else "not signed in"}\n" +
                "maxTV: ${if (stalkerAccount().portal.isNotBlank()) "portal saved" else "no portal saved"}\n" +
                "Fusion: ${if (stalkerAccount2() != null) "subscription on board" else "not on board"}\n" +
                "Remote Mic: ${if (micEnabled) "enabled in Accessibility" else "not enabled (uses Google Assistant)"}"
            textSize = 14f
            setTextColor(0xFFE5E7EB.toInt())
            setLineSpacing(4f * dp, 1f)
        }
        container.addView(infoView)
        val micBtn = TextView(this).apply {
            text = if (micEnabled) "Remote Mic Settings (Enabled)" else "Enable Remote Mic Button"
            textSize = 13.5f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            isFocusable = true
            isClickable = true
            setTextColor(if (micEnabled) 0xFFFFFFFF.toInt() else 0xFF0A0C10.toInt())
            setPadding((16f * dp).toInt(), (10f * dp).toInt(), (16f * dp).toInt(), (10f * dp).toInt())
            val bg = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = 8f * dp
                setColor(if (micEnabled) 0xFF1F2937.toInt() else Accent.BRAND)
                setStroke(
                    if (micEnabled) (1.5f * dp).toInt() else 0,
                    if (micEnabled) 0xFF4B5563.toInt() else android.graphics.Color.TRANSPARENT
                )
            }
            background = bg
            setOnFocusChangeListener { v, hasFocus ->
                bg.setColor(
                    when {
                        micEnabled && hasFocus -> 0xFF374151.toInt()
                        micEnabled -> 0xFF1F2937.toInt()
                        hasFocus -> Accent.BRAND_LIGHT
                        else -> Accent.BRAND
                    }
                )
                bg.setStroke(
                    when {
                        hasFocus -> (2.5f * dp).toInt()
                        micEnabled -> (1.5f * dp).toInt()
                        else -> 0
                    },
                    when {
                        hasFocus -> 0xFFFFFFFF.toInt()
                        micEnabled -> 0xFF4B5563.toInt()
                        else -> android.graphics.Color.TRANSPARENT
                    }
                )
                v.animate().scaleX(if (hasFocus) 1.03f else 1f).scaleY(if (hasFocus) 1.03f else 1f).setDuration(120).start()
            }
            setOnClickListener {
                aboutDialog?.dismiss()
                RemoteVoiceKeyService.openAccessibilitySettings(this@MainActivity)
            }
        }
        container.addView(micBtn, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (14f * dp).toInt() })
        aboutDialog = AlertDialog.Builder(this)
            .setTitle("STREAMR $appVersion")
            .setView(container)
            .setPositiveButton("Check update") { _, _ -> checkForUpdates(interactive = true, force = true) }
            .setNeutralButton("StarShare") { _, _ -> showStarShareDialog() }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showRemoteMicSetupDialog() {
        if (isFinishing || isDestroyed) return
        val enabled = RemoteVoiceKeyService.isEnabled(this)
        val msg = if (enabled) {
            "STREAMR Remote Mic Button is ON.\n\n" +
                "Pressing the Jio remote mic button while inside STREAMR opens in-app voice search. " +
                "Every other app keeps Google Assistant."
        } else {
            "STREAMR Remote Mic Button is currently OFF.\n\n" +
                "Turn on \"STREAMR Remote Mic Button\" in TV Accessibility settings so your Jio remote mic button " +
                "opens STREAMR voice search while STREAMR is open (Google Assistant stays unchanged everywhere else)."
        }
        AlertDialog.Builder(this)
            .setTitle("Remote Mic Button · ${if (enabled) "ON" else "OFF"}")
            .setMessage(msg)
            .setPositiveButton(if (enabled) "Accessibility Settings" else "Open Accessibility") { _, _ ->
                RemoteVoiceKeyService.openAccessibilitySettings(this)
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private var pendingHeroCollapseTarget: Boolean? = null
    private val settledHeroCollapseRunnable = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            val target = pendingHeroCollapseTarget ?: return
            if (rowsView.scrollState != RecyclerView.SCROLL_STATE_IDLE || rowsView.isComputingLayout) {
                ui.postDelayed(this, 130L)
                return
            }
            pendingHeroCollapseTarget = null
            setHeroCollapsed(target)
        }
    }

    private fun scheduleHeroCollapsed(collapse: Boolean, immediate: Boolean = false) {
        if (collapse) {
            // Stop preview/timer CPU work immediately when scrolling down, before layout settles.
            stopPreview(destroyWebView = false)
            ui.removeCallbacks(heroRunnable)
            ui.removeCallbacks(heroGuideRunnable)
            ui.removeCallbacks(heroRotate)
        }
        if (collapse == heroCollapsed) {
            pendingHeroCollapseTarget = null
            ui.removeCallbacks(settledHeroCollapseRunnable)
            return
        }
        if (immediate && !rowsView.isComputingLayout && rowsView.scrollState == RecyclerView.SCROLL_STATE_IDLE) {
            pendingHeroCollapseTarget = null
            ui.removeCallbacks(settledHeroCollapseRunnable)
            setHeroCollapsed(collapse)
            return
        }
        pendingHeroCollapseTarget = collapse
        ui.removeCallbacks(settledHeroCollapseRunnable)
        ui.postDelayed(settledHeroCollapseRunnable, if (collapse) 190L else 120L)
    }

    /** Folds the hero away once scrolling has completely settled, preventing mid-scroll layout jumps. */
    private fun setHeroCollapsed(c: Boolean) {
        if (c == heroCollapsed) return
        heroCollapsed = c
        val media = findViewById<View>(R.id.heroMedia); val area = findViewById<View>(R.id.heroArea)
        media.animate().cancel(); area.animate().cancel()
        rowsView.stopScroll()
        if (c) {
            stopPreview(destroyWebView = false); ui.removeCallbacks(heroRunnable); ui.removeCallbacks(heroGuideRunnable); ui.removeCallbacks(heroRotate)
            area.alpha = 0f
            media.alpha = 0f
            area.visibility = View.GONE
        } else {
            area.visibility = View.VISIBLE
            area.alpha = 1f
            media.alpha = 1f
            fillHero(heroTile)
            fillHero2(hero2Tile)
            scheduleHeroRotation()
        }
    }
    private fun prefetch(url: String) {
        if (url.isEmpty() || layer.visibility == View.VISIBLE) return
        imageLoader.enqueue(ImageRequest.Builder(this).data(url).build())
    }
    private fun setHero(t: Tile?, immediate: Boolean = false) {
        // Allow channel hero on all TV channel sections (and when user focuses a channel card on Home).
        if (t is Tile.Ch && !HeroRotation.channelHero(tab) && immediate) return
        heroTile = t; ui.removeCallbacks(heroRunnable)
        if (heroCollapsed && !immediate) return                 // hero is folded away: nothing to redraw while scrolling down
        if (immediate) fillHero(t) else ui.postDelayed(heroRunnable, 200)   // debounce fast scrolling
    }
    private fun applyHero(t: Tile?) {
        heroText.animate().cancel()
        heroText.animate().alpha(0f).translationX(-14 * dp).setDuration(150).withEndAction {
            fillHero(t); heroText.translationX = 20 * dp
            heroText.animate().alpha(1f).translationX(0f).setDuration(380).setInterpolator(DecelerateInterpolator(1.7f)).start()
        }.start()
    }
    /** Tints the dark hero treatment with the selected section's cyber accent. */
    private fun glowHero(c: Int, partner: Int) {
        orbBg.colors = intArrayOf(Ui.mix(0xFF111115.toInt(), partner, 0.16f), Ui.mix(0xFF191920.toInt(), c, 0.18f), Accent.ABYSS)
        // The living aurora behind the glass leans toward the focused item, so the screen reacts to selection.
        if (!constrainedDevice) {
            val aurora = auroraViewCached ?: findViewById<AuroraView>(R.id.aurora)?.also { auroraViewCached = it }
            aurora?.tintTo(Ui.mix(c, partner, 0.25f))
        }
        heroProgress.progressTintList = ColorStateList.valueOf(Accent.LIVE)
    }
    /** Keep the hero card ground clean (no pre-artwork) until real artwork loads. */
    private fun showCinematicFallback(forTile: Tile?) {
        heroBackdrop.animate().cancel(); heroOrb.animate().cancel()
        if (forTile !is Tile.Mv) {
            heroBackdrop.setImageDrawable(null)
            heroBackdrop.visibility = View.GONE
        }
        heroOrb.alpha = if (forTile is Tile.Mv) 0.30f else 0.72f
        heroPreview.visibility = View.GONE
        val nextKey = (forTile as? Tile.Mv)?.m?.let { titleIdentity(it) }.orEmpty()
        val switchingTitle = activeTrailerTitleKey.isNotEmpty() && activeTrailerTitleKey != nextKey
        if (forTile !is Tile.Mv || switchingTitle) {
            stopPreview(destroyWebView = true)
        } else if (!trailerActive && !trailerLoading && !trailerPending) {
            stopPreview(destroyWebView = false)
        }
    }

    /** Use the selected film's real TMDB backdrop (falling back to poster if backdrop fails) for a crisp hero. */
    private fun showHeroArtwork(title: Movies.Title) {
        val primary = title.background.ifBlank { title.poster }.let {
            if (lowEnd || television) it.replace("/w1280/", "/w780/") else it
        }
        val fallback = title.poster.takeIf { it.isNotBlank() && it != title.background }?.let {
            if (lowEnd || television) it.replace("/w500/", "/w342/") else it
        }
        if (primary.isBlank()) {
            heroBackdrop.setImageDrawable(null)
            heroBackdrop.visibility = View.GONE
            return
        }
        heroBackdrop.animate().cancel()
        heroBackdrop.visibility = View.VISIBLE; heroBackdrop.alpha = 1f
        if (constrainedDevice) {
            heroBackdrop.scaleX = 1f; heroBackdrop.scaleY = 1f
        } else {
            val pushIn = 1.035f
            heroBackdrop.scaleX = pushIn; heroBackdrop.scaleY = pushIn
        }
        heroBackdrop.load(primary) {
            crossfade(if (constrainedDevice) 0 else 280)
            listener(onSuccess = { _, _ ->
                if (!constrainedDevice && (heroTile as? Tile.Mv)?.m?.imdb == title.imdb && !heroCollapsed) {
                    heroBackdrop.animate().alpha(1f).scaleX(1f).scaleY(1f)
                        .setDuration(600).setInterpolator(DecelerateInterpolator(1.4f)).start()
                }
            }, onError = { _, _ ->
                if ((heroTile as? Tile.Mv)?.m?.imdb != title.imdb) return@listener
                if (fallback != null) {
                    heroBackdrop.load(fallback) {
                        crossfade(false)
                        listener(onError = { _, _ ->
                            if ((heroTile as? Tile.Mv)?.m?.imdb == title.imdb) {
                                heroBackdrop.setImageDrawable(null)
                                heroBackdrop.visibility = View.GONE
                            }
                        })
                    }
                } else {
                    heroBackdrop.setImageDrawable(null)
                    heroBackdrop.visibility = View.GONE
                }
            })
        }
        heroOrb.animate().alpha(0.24f).setDuration(if (constrainedDevice) 0 else 360).setInterpolator(DecelerateInterpolator()).start()
    }
    private fun fillHero(t: Tile?) {
        heroPulse?.cancel(); heroPulse = null; heroDot.alpha = 1f
        heroChips.removeAllViews()
        heroBadge.setPadding(0, 0, 0, 0)
        heroBadge.setTextColor(Accent.DIM)
        heroBadge.background = null
        showCinematicFallback(t)
        // The site's hero has no strapline above the title, so nothing reintroduces one here.
        heroTagline.visibility = View.GONE
        heroSubheading.text = ""
        when (t) {
            is Tile.Ch -> {
                heroLogo.alpha = 1f
                heroDot.visibility = View.VISIBLE
                val provLabel = providerHeroLabel(tab, t.c)
                (heroDot as? TextView)?.text = if (t.c.v2) "24/7  •  LIVE" else "$provLabel  •  LIVE NOW"
                heroDot.backgroundTintList = ColorStateList.valueOf(if (t.c.v2) Accent.BRAND_LIGHT else Accent.BRAND)
                (heroDot as? TextView)?.setTextColor(Accent.BRAND_LIGHT)   // over artwork: brighter stop
                val heroQuality = t.c.qualityTag.ifBlank { ChannelBranding.qualityDesignation(t.c.name, t.c.category) }
                val totalCh = providerChannelCount(tab)
                heroBadge.text = buildList {
                    if (t.c.v2) add("24/7")
                    if (t.c.category.isNotBlank()) add(t.c.category)
                    add(heroQuality)
                    if (totalCh > 0 && tab in setOf(2, 6, 9, 10, 11, 12)) add("$totalCh channels")
                }.joinToString("  •  ")
                heroTitle.text = t.c.name
                heroChips.addView(chip("▶   Play Live", true).apply { setOnClickListener { performHeroPrimary(t) } })
                heroChips.addView(chip("Details").apply { setOnClickListener { showHomeChannelDetails(t.c) } })
                if (tab == 9 || t.c.xtream) {
                    heroChips.addView(chip("Account").apply { setOnClickListener { showStarShareDialog() } })
                }
                val channelLogo = resolveChannelLogo(t.c)
                if (!BuildConfig.MOBILE && !compact) {
                    heroLogo.visibility = View.GONE
                    heroMono.visibility = View.GONE
                } else if (channelLogo.isBlank()) {
                    heroLogo.visibility = View.GONE; heroMono.visibility = View.VISIBLE
                    heroMono.text = initials(t.c.name); heroMono.textSize = if (heroMono.text.length > 1) 62f else 84f
                    heroMono.setTextColor(accentOf(t.c.key))
                } else {
                    heroMono.visibility = View.GONE; heroLogo.visibility = View.VISIBLE
                    heroLogo.load(channelLogo) {
                        if (!constrainedDevice) allowHardware(false)
                        crossfade(!constrainedDevice)
                        listener(
                            onSuccess = { _, r ->
                                if (!constrainedDevice) {
                                    extractAccent(t.c.key, r.drawable) { c -> if ((heroTile as? Tile.Ch)?.c?.key == t.c.key) glowHero(c, Accent.partner(c)) }
                                }
                            },
                            onError = { _, _ ->
                                heroLogo.visibility = View.GONE; heroMono.visibility = View.VISIBLE
                                heroMono.text = initials(t.c.name); heroMono.textSize = if (heroMono.text.length > 1) 62f else 84f
                                heroMono.setTextColor(accentOf(t.c.key))
                            }
                        )
                    }
                }
                glowHero(accentOf(t.c), Accent.partner(accentOf(t.c)))
                scheduleHeroGuide(t.c)
            }
            is Tile.Mv -> {
                val accent = sectionAccent()
                heroDot.visibility = View.VISIBLE
                (heroDot as? TextView)?.apply {
                    text = JioHotstarFormat.heroEyebrow(t.m)
                    setTextColor(Accent.BRAND_LIGHT); backgroundTintList = ColorStateList.valueOf(Accent.BRAND_LIGHT)
                }
                heroTitle.text = t.m.name
                heroTitle.visibility = View.VISIBLE
                showHeroArtwork(t.m)
                heroSubheading.text = ""
                // Clean JioHotstar middot metadata line: `2026  •  2h 14m  •  Sci-Fi  •  ★ 8.4`.
                heroBadge.text = JioHotstarFormat.metadataLine(
                    year = t.m.year,
                    runtime = t.m.runtime,
                    genre = t.m.genres.firstOrNull().orEmpty(),
                    rating = t.m.rating,
                    isSeries = t.m.isSeries
                )
                val isXtreamVod = t.m.imdb.startsWith("xtream_vod:")
                val isXtreamSeries = t.m.imdb.startsWith("xtream_series:")
                heroPlayLabel.text = if (isXtreamSeries) "▶   Episodes" else "▶   Watch Now"
                findViewById<TextView>(R.id.heroMyListBtn)?.apply {
                    visibility = View.VISIBLE
                    text = if (CinemaWatchlist.contains(this@MainActivity, t.m)) "✓" else "+"
                }
                findViewById<TextView>(R.id.heroTrailerBtn)?.apply {
                    visibility = if (!isXtreamVod && !isXtreamSeries && !BuildConfig.MOBILE) View.VISIBLE else View.GONE
                    text = "ⓘ   Trailer & Info"
                }
                heroChips.addView(chip(if (isXtreamSeries) "▶   Episodes" else "▶   Play", true).apply { setOnClickListener { performHeroPrimary(t) } })
                if (isXtreamVod || isXtreamSeries) {
                    heroChips.addView(chip("Account").apply { setOnClickListener { showStarShareDialog() } })
                } else {
                    heroChips.addView(chip("More Info").apply { setOnClickListener {
                        stopPreview(); DetailActivity.open(this@MainActivity, t.m, provider = if (tab == 8) FrostProvider.OG.id else null)
                    } })
                }
                heroMono.visibility = View.GONE; heroLogo.setImageDrawable(null); heroLogo.visibility = View.GONE
                if (t.m.logo.isNotBlank()) {
                    heroLogo.visibility = View.VISIBLE; heroLogo.alpha = 0f
                    heroLogo.load(t.m.logo) {
                        crossfade(220)
                        listener(
                            onSuccess = { _, _ ->
                                if ((heroTile as? Tile.Mv)?.m?.imdb == t.m.imdb) {
                                    heroTitle.visibility = View.GONE
                                    heroLogo.animate().alpha(1f).setDuration(260).start()
                                }
                            },
                            onError = { _, _ ->
                                if ((heroTile as? Tile.Mv)?.m?.imdb == t.m.imdb) {
                                    heroLogo.visibility = View.GONE
                                    heroTitle.visibility = View.VISIBLE
                                }
                            }
                        )
                    }
                }
                heroProg.visibility = View.GONE; heroProgress.visibility = View.GONE; heroNext.visibility = View.GONE
                heroDesc.text = t.m.description
                heroDesc.visibility = if (!compact && t.m.description.isNotBlank()) View.VISIBLE else View.GONE
                ui.removeCallbacks(heroGuideRunnable)
                glowHero(accent, if (t.m.isSeries) 0xFF5A2338.toInt() else 0xFF8A1A1C.toInt())
                updateHeroCarousel(t.m)
                scheduleMoviePreview(t.m)
            }
            else -> {
                if (tab == 9) {
                    val configured = xtreamAccount().isConfigured
                    heroDot.visibility = View.VISIBLE
                    (heroDot as? TextView)?.apply {
                        text = if (configured) "STARSHARE" else "XTREAM LOGIN"
                        setTextColor(Accent.SIGNAL)
                    }
                    heroBadge.text = xtreamAuthInfo?.summary() ?: "livebox.pro:8080  ·  starshare.fans:8080"
                    heroTitle.text = "StarShare IPTV"
                    heroSubheading.text = ""
                    heroDesc.text = if (configured) {
                        xtreamMsg.ifBlank { "Connected to ${xtreamWorkingOrigin()}. Loading your StarShare shelves…" }
                    } else {
                        "Sign in with your StarShare username & password to watch Live TV, Movies & Series natively. Credentials stay private on this device."
                    }
                    heroDesc.visibility = if (!compact) View.VISIBLE else View.GONE
                    heroChips.addView(chip(if (configured) "Account & Server" else "▶   Sign in to StarShare", true).apply {
                        setOnClickListener { performHeroPrimary(t) }
                    })
                    if (configured) {
                        heroChips.addView(chip("Reload").apply { setOnClickListener { loadXtreamCurrentMode(force = true) } })
                    }
                    heroMono.visibility = View.GONE; heroLogo.visibility = View.VISIBLE; heroLogo.setImageResource(R.drawable.streamr_crest_only)
                    glowHero(Accent.BRAND, Accent.SIGNAL); scheduleHeroGuide(null)
                } else {
                    heroDot.visibility = View.GONE
                    heroBadge.text = when (tab) {
                        2 -> jioMsg.ifBlank { "JIOTV" }
                        6 -> portalMsg.ifBlank { "MAXTV" }
                        10 -> portal2Msg.ifBlank { "FUSION" }
                        11 -> sonySportsMsg.ifBlank { "SONYLIV & LIVE SPORTS" }
                        else -> "LIVE · FILMS · SERIES"
                    }
                    heroTitle.text = when (tab) {
                        2 -> "JioTV"
                        6 -> "maxTV"
                        10 -> "Fusion"
                        11 -> "Sony & Sports"
                        else -> "STREAMR"
                    }
                    heroSubheading.text = "A clearer view of what’s next."
                    heroMono.visibility = View.GONE; heroLogo.visibility = View.VISIBLE; heroLogo.setImageResource(R.drawable.streamr_crest_only)
                    glowHero(Accent.BRAND, Accent.BRAND_DEEP); scheduleHeroGuide(null)
                }
            }
        }
        // Hide trailer badge & carousel when displaying non-movie channel hero
        findViewById<View>(R.id.heroTrailerBadge)?.visibility = View.GONE
        if (t !is Tile.Mv) {
            findViewById<View>(R.id.heroTrailerBtn)?.visibility = View.GONE
            heroTitle.visibility = View.VISIBLE
            findViewById<TextView>(R.id.heroMyListBtn)?.apply {
                visibility = if (t is Tile.Ch) View.VISIBLE else View.GONE
                text = if (t is Tile.Ch && t.c.key in favs) "✓" else "+"
            }
            val ch = (t as? Tile.Ch)?.c
            val chAccent = if (ch != null) accentOf(ch) else Accent.BRAND
            updateChannelHeroSpotlight(ch, chAccent)
            updateChannelHeroCarousel(ch)
            // Keep clean left stack on TV channel heroes by moving the logo into the right-side spotlight card.
            if (!BuildConfig.MOBILE && !compact && (tab in setOf(2, 6, 9, 10, 11, 12) || ch != null)) {
                heroLogo.visibility = View.GONE
                heroMono.visibility = View.GONE
            }
        } else {
            hideChannelHeroExtras()
        }
        applyFlixHeroTrim()
    }

    // ---------- programme details ----------
    private fun guideHasSchedule(g: Guide?) = g != null && (g.now != null || g.next != null || g.upcoming.isNotEmpty())

    private fun fetchGuide(c: Channel, cb: (Guide?) -> Unit) {
        if (c.v2 || c.page != null) { cb(null); return }
        Epg.cached(c.id)?.let { cb(it); return }
        val leader = synchronized(guideWaiters) {
            val existing = guideWaiters[c.id]
            if (existing != null) { existing.add(cb); false }
            else { guideWaiters[c.id] = mutableListOf(cb); true }
        }
        if (!leader) return
        submit(io) {
            val community = try { ExternalEpg.guide(applicationContext, c.id, c.name) } catch (_: Exception) { null }
            val xtreamEpg = if (!guideHasSchedule(community) && c.xtream) {
                runCatching {
                    val base = xtreamAccount()
                    if (base.isConfigured) {
                        val acc = xtreamEffectiveAccount(base)
                        XtreamClient.fetchShortEpg(acc, c.id, xtreamWorkingOrigin(base))
                    } else null
                }.getOrNull()
            } else null
            // The site's own guide only knows the site's channels; a playlist channel is never in it.
            val tgFallback = if (guideHasSchedule(community) || guideHasSchedule(xtreamEpg) || c.jio || c.portal || c.m3u || c.xtream || c.sonySports) null
                else try { Epg.parse(get("$GUIDE/${c.id}", 2)) } catch (_: Exception) { null }
            val guide = community?.takeIf(::guideHasSchedule)
                ?: xtreamEpg?.takeIf(::guideHasSchedule)
                ?: tgFallback?.takeIf(::guideHasSchedule)
                ?: community ?: xtreamEpg ?: tgFallback
                ?: Guide(null, null, emptyList(), "No schedule currently published")
            Epg.put(c.id, guide)
            val callbacks = synchronized(guideWaiters) { guideWaiters.remove(c.id).orEmpty() }
            runOnUiThread { callbacks.forEach { it(guide) } }
        }
    }

    /**
     * Now-playing titles under every tile: walk the rows in screen order and resolve each site
     * channel's guide entry. The community feed is an in-memory index, so this is cheap; misses fall
     * back to one cached HTTP lookup each, coalesced by fetchGuide when focus beats the prefetch.
     */
    private fun prefetchGuideForRows() {
        val batch = ArrayList<Channel>(24)
        val seen = HashSet<String>()
        outer@ for (row in rows) for (tile in row.tiles) {
            val ch = (tile as? Tile.Ch)?.c ?: continue
            if (ch.v2 || ch.page != null || !seen.add(ch.id)) continue
            val cached = Epg.cached(ch.id)
            if (cached != null) {
                Epg.captionFor(cached.now)?.let { updateLiveCaption(ch.key, it) }
            } else {
                batch.add(ch)
                if (batch.size >= 24) break@outer
            }
        }
        if (batch.isNotEmpty()) {
            submit(io) {
                val updates = ArrayList<Pair<String, String>>(batch.size)
                for (ch in batch) {
                    val community = try { ExternalEpg.guide(applicationContext, ch.id, ch.name) } catch (_: Exception) { null }
                    val tgFallback = if (guideHasSchedule(community) || ch.jio || ch.portal || ch.m3u || ch.xtream || ch.sonySports) null
                        else try { Epg.parse(get("$GUIDE/${ch.id}", 2)) } catch (_: Exception) { null }
                    val guide = community?.takeIf(::guideHasSchedule)
                        ?: tgFallback?.takeIf(::guideHasSchedule)
                        ?: community ?: tgFallback
                        ?: Guide(null, null, emptyList(), "No schedule currently published")
                    Epg.put(ch.id, guide)
                    Epg.captionFor(guide.now)?.let { updates.add(ch.key to it) }
                }
                if (updates.isNotEmpty()) {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            for ((key, title) in updates) updateLiveCaption(key, title)
                        }
                    }
                }
            }
        }
        if (!captionLoopStarted) {
            captionLoopStarted = true
            ui.postDelayed(captionRefresh, 300_000L)
        }
    }

    /** Programme boundaries roll over while browsing: re-resolve the rows every five minutes. */
    private val captionRefresh = object : Runnable {
        override fun run() {
            if (!isFinishing && !isDestroyed) {
                // Playback owns the screen and the network: nothing to repaint, nothing to fetch.
                if (layer.visibility != View.VISIBLE) prefetchGuideForRows()
                ui.postDelayed(this, 300_000L)
            }
        }
    }

    /** Repaint every bound caption still showing this channel (recycled views carry a new tag). */
    private fun updateLiveCaption(key: String, title: String) {
        val watchers = captionLive[key] ?: return
        val it = watchers.iterator()
        while (it.hasNext()) {
            val tv = it.next().get()
            if (tv == null) { it.remove(); continue }
            if (tv.tag == key) tv.text = title
        }
        if (watchers.isEmpty()) captionLive.remove(key)
    }

    /** One shared pulse: an alpha animator runs on the render thread, with no per-frame UI work. */
    private fun startDotPulse(dot: View): ObjectAnimator {
        dot.alpha = 1f
        return ObjectAnimator.ofFloat(dot, View.ALPHA, 1f, 0.2f).apply {
            duration = 850
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            start()
        }
    }
    private fun span(sb: SpannableStringBuilder, from: Int, color: Int) {
        sb.setSpan(ForegroundColorSpan(color), from, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(TypefaceSpan(fSemi), from, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
    private fun epgEnd(p: Programme) = if (p.stop > 0) Epg.time(p.stop) else p.stopText

    /** "NOW   Show title   9:30 PM – 10:00 PM" */
    private fun progLine(label: String, p: Programme, range: Boolean = true): CharSequence {
        val sb = SpannableStringBuilder()
        var s = sb.length; sb.append(label); span(sb, s, Accent.DIM)
        sb.append("   ")
        s = sb.length; sb.append(p.title); span(sb, s, Accent.TEXT)
        val r = if (range) Epg.range(p) else Epg.startOf(p)
        if (r.isNotBlank()) { sb.append("   "); s = sb.length; sb.append(r); sb.setSpan(ForegroundColorSpan(Accent.DIM), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
        return sb
    }
    private val heroGuideRunnable = Runnable {
        val c = (heroTile as? Tile.Ch)?.c ?: return@Runnable
        fetchGuide(c) { g -> if ((heroTile as? Tile.Ch)?.c?.key == c.key) applyHeroGuide(g) }
    }
    private fun scheduleHeroGuide(c: Channel?) {
        ui.removeCallbacks(heroGuideRunnable)
        if (c == null) { applyHeroGuide(null); return }
        if (c.v2) {
            applyHeroGuide(null)
            heroDesc.text = "Always-on channel with several servers; if one stalls the player switches by itself."
            heroDesc.visibility = View.VISIBLE; return
        }
        val g = Epg.cached(c.id)
        if (g != null) applyHeroGuide(g) else { applyHeroGuide(null); ui.postDelayed(heroGuideRunnable, 320) }
    }
    private fun applyHeroGuide(g: Guide?) {
        val n = g?.now; val nx = g?.next
        heroProg.visibility = if (n != null) View.VISIBLE else View.GONE
        heroProgress.visibility = heroProg.visibility
        if (n != null) { heroProg.text = progLine("NOW", n); heroProgress.progress = (Epg.progress(n) * 1000).toInt() }
        val channel = (heroTile as? Tile.Ch)?.c
        val fallback = when {
            channel != null -> buildList {
                add(providerHeroLabel(tab, channel))
                if (channel.subtitleHint.isNotBlank()) add(channel.subtitleHint)
                else if (channel.category.isNotBlank()) add(channel.category)
                val q = channel.qualityTag.ifBlank { ChannelBranding.qualityDesignation(channel.name, channel.category) }
                add("$q native stream")
                val cnt = providerChannelCount(tab)
                if (cnt > 0 && tab in setOf(2, 6, 9, 10, 11, 12)) add("$cnt channels ready")
            }.joinToString("  •  ")
            tab == 2 -> "JioTV playlist  •  Native ClearKey playback  •  Indian Sports sorted (No English)"
            tab == 6 -> "maxTV Stalker portal  •  Live TV  •  Indian Sports sorted (No English)"
            tab == 10 -> "Fusion portal  •  Live TV  •  Indian Sports sorted (No English)"
            tab == 9 -> "StarShare Xtream IPTV  •  Live TV, Movies & Series  •  Indian Sports (No English)"
            tab == 11 -> "Every Indian sports channel sorted across all providers (No English)"
            else -> "Live TV, curated for your next moment."
        }
        val d = n?.desc?.takeIf { it.isNotBlank() } ?: fallback
        heroDesc.text = d
        heroDesc.visibility = if (compact || vodTab) View.GONE else View.VISIBLE
        heroNext.visibility = if (nx != null && !compact) View.VISIBLE else View.GONE
        if (nx != null) heroNext.text = progLine("NEXT", nx, range = false)
    }

    // ---------- player overlay ----------
    private val guideProgressTick = object : Runnable {
        override fun run() {
            val active = currentGuideNow
            if (active != null && layer.visibility == View.VISIBLE && infoCard.alpha > 0.02f) {
                infoProgress.progress = (Epg.progress(active) * 1000).toInt()
                ui.postDelayed(this, 60_000)
            }
        }
    }
    private val hideInfo = Runnable {
        if (programmeGuideShown || healthScanActive) return@Runnable
        ui.removeCallbacks(guideProgressTick)
        infoCard.animate().alpha(0f).translationY(14 * dp).setDuration(450).withEndAction { infoActions.visibility = View.GONE }.start()
        playerScrim.animate().alpha(0f).setDuration(450).start()
        playerClock.animate().alpha(0f).setDuration(450).start()
        playerTopBar.animate().alpha(0f).setDuration(450).start()
        playerHud.animate().alpha(0f).setDuration(450).start()
    }
    private fun showInfo() {
        ui.removeCallbacks(hideInfo)
        infoActions.visibility = View.VISIBLE
        infoCard.animate().alpha(1f).translationY(0f).setDuration(260).setInterpolator(DecelerateInterpolator(2f)).start()
        playerScrim.animate().alpha(1f).setDuration(260).start()
        playerClock.animate().alpha(1f).setDuration(260).start()
        playerTopBar.animate().alpha(1f).setDuration(260).start()
        playerHud.text = hudTelemetry(); playerHud.animate().alpha(1f).setDuration(260).start()
        ui.removeCallbacks(guideProgressTick); ui.postDelayed(guideProgressTick, 60_000)
        if (!healthScanActive) ui.postDelayed(hideInfo, 5000)
    }
    private fun bindInfo(ch: Channel) {
        val infoQuality = ch.qualityTag.ifBlank { ChannelBranding.qualityDesignation(ch.name, ch.category) }
        infoName.text = ch.name
        infoCat.text = "${if (ch.v2) "V2 · 24/7" else ch.category} · $infoQuality   ${current + 1} of ${shown.size}"
        // The site's top bar names the channel the same way its guide numbers it.
        playerTopTitle.text = "${current + 1} · ${ch.name}"
        // Smooth instant update on channel zap (no text glitch jitter)
        playerHud.text = "LINKING…"
        bindLogo(infoLogo, infoMono, ch)
        val ac = accentOf(ch.key)
        spinner.indeterminateTintList = ColorStateList.valueOf(ac)
        // The segmented HUD bar carries its own acid -> magenta -> cyan gradient.
        currentGuideNow = null; currentGuideData = null; programmeGuideCurrentChannel = ch.key
        infoProgressRow.visibility = View.GONE; infoDesc.visibility = View.GONE
        infoScheduleNext.visibility = View.GONE; infoNext.visibility = View.GONE
        if (ch.v2) {
            infoNow.text = "24/7 live channel · programme schedule unavailable"
            infoNow.visibility = View.VISIBLE
        } else {
            infoNow.text = "NOW PLAYING  ·  Loading live programme guide…"
            infoNow.visibility = View.VISIBLE
            fetchGuide(ch) { g -> if (shown.getOrNull(current)?.key == ch.key) fillInfoGuide(g) }
        }
        showInfo()
        if (television) infoGuideAction.requestFocus()
    }
    private fun fillInfoGuide(g: Guide?) {
        val ch = shown.getOrNull(current)
        val n = g?.now
        currentGuideData = g
        currentGuideNow = n
        if (n == null) {
            if (ch != null) infoName.text = ch.name
            infoNow.text = if (g?.next != null) "UP NEXT  ·  ${g.next.title}"
                else "${ch?.let(::providerMode) ?: "Live TV"} · Live broadcast"
            infoNow.visibility = View.VISIBLE; infoProgressRow.visibility = View.GONE; infoDesc.visibility = View.GONE
            infoScheduleNext.visibility = if (g?.next == null) View.GONE else View.VISIBLE
            if (g?.next != null) infoScheduleNext.text = "Starts ${Epg.startOf(g.next)}"
        } else {
            if (ch != null) infoName.text = ch.name
            infoNow.text = "NOW PLAYING  ·  ${n.title}"
            infoNow.visibility = View.VISIBLE
            if (ch != null) playerTopTitle.text = "${current + 1} · ${ch.name}  ·  ${n.title}"
            infoStart.text = Epg.startOf(n)
            infoEnd.text = epgEnd(n)
            infoProgress.progress = (Epg.progress(n) * 1000).toInt(); infoProgressRow.visibility = View.VISIBLE
            infoDesc.text = n.desc.trim()
            infoDesc.visibility = if (n.desc.isBlank()) View.GONE else View.VISIBLE
            val next = g?.next
            infoScheduleNext.visibility = if (next == null) View.GONE else View.VISIBLE
            if (next != null) infoScheduleNext.text = "Up next:  ${next.title}"
        }
        if (programmeGuideShown && programmeGuideCurrentChannel == shown.getOrNull(current)?.key) {
            shown.getOrNull(current)?.let { renderProgrammeGuide(g, it, loading = false) }
        }
    }

    private fun showProgrammeGuide() {
        val ch = shown.getOrNull(current) ?: return
        if (guideShown) closeGuide()
        ui.removeCallbacks(hideInfo)
        programmeGuideShown = true; programmeGuideCurrentChannel = ch.key
        programmeGuideScrim.visibility = View.VISIBLE; programmeGuideScrim.alpha = 0f
        programmeGuidePanel.visibility = View.VISIBLE; programmeGuidePanel.alpha = 0f; programmeGuidePanel.translationX = 24 * dp
        programmeGuideScrim.animate().alpha(1f).setDuration(180).start()
        programmeGuidePanel.animate().alpha(1f).translationX(0f).setDuration(220).setInterpolator(DecelerateInterpolator(2f)).start()
        renderProgrammeGuide(currentGuideData, ch, loading = !ch.v2 && currentGuideData == null)
        programmeGuideClose.requestFocus()
        if (!ch.v2 && currentGuideData == null) fetchGuide(ch) { guideData ->
            if (programmeGuideShown && programmeGuideCurrentChannel == ch.key) renderProgrammeGuide(guideData, ch, loading = false)
        }
    }

    private fun renderProgrammeGuide(g: Guide?, ch: Channel, loading: Boolean) {
        programmeGuideChannel.text = ch.name
        programmeGuideEntries.removeAllViews()
        if (ch.v2) {
            programmeGuideStatus.text = "This always-on channel does not publish a programme schedule."
            programmeGuideCredit.text = "Live playback is unaffected. V2 channels currently have no schedule feed."
            return
        }
        val available = g?.now != null || g?.next != null || !g?.upcoming.isNullOrEmpty()
        programmeGuideStatus.text = when {
            loading -> "Checking the channel schedule…"
            !available -> "No current or upcoming listings are available for this channel."
            g?.now == null -> "Now on air is not listed. Upcoming programmes are shown below."
            else -> "Now on air and the next programmes"
        }
        if (g?.now != null) programmeGuideEntries.addView(programmeEntry("NOW ON", g.now, true))
        if (g?.next != null) programmeGuideEntries.addView(programmeEntry("UP NEXT", g.next, false))
        g?.upcoming.orEmpty().forEachIndexed { index, programme ->
            programmeGuideEntries.addView(programmeEntry(if (g?.next == null && index == 0) "UP NEXT" else "LATER", programme, false))
        }
        programmeGuideCredit.text = if (guideHasSchedule(g))
            "Schedule source: ${g?.source}. Listings are informational; the live stream stays native."
            else "Checked the TG guide and the community JioTV XMLTV fallback. Live playback is unaffected."
    }

    private fun programmeEntry(label: String, p: Programme, currentProgramme: Boolean): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((14 * dp).toInt(), (12 * dp).toInt(), (14 * dp).toInt(), (12 * dp).toInt())
            background = GlassDrawable(dp, 18f, restAlpha = if (currentProgramme) 0.14f else 0.07f, shine = false)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = (10 * dp).toInt() }
        }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val badge = TextView(this).apply {
            text = label; textSize = 9f; typeface = fSemi; setTextColor(if (currentProgramme) Accent.BRAND_LIGHT else Accent.BRAND)
            letterSpacing = 0.08f
        }
        val time = TextView(this).apply {
            text = Epg.range(p); textSize = 10f; typeface = fSemi; setTextColor(Accent.DIM); gravity = Gravity.END
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        }
        top.addView(badge, LinearLayout.LayoutParams(0, -2, 1f)); top.addView(time, LinearLayout.LayoutParams(0, -2, 1.5f))
        card.addView(top)
        card.addView(TextView(this).apply {
            text = p.title; textSize = 16f; typeface = fSemi; setTextColor(Accent.TEXT); maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0, (7 * dp).toInt(), 0, 0)
        })
        if (p.desc.isNotBlank()) card.addView(TextView(this).apply {
            text = p.desc; textSize = 11f; setTextColor(Accent.DIM); maxLines = 3; ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, (5 * dp).toInt(), 0, 0)
        })
        if (currentProgramme) card.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000; progress = (Epg.progress(p) * 1000).toInt(); progressTintList = ColorStateList.valueOf(Accent.ION)
            progressBackgroundTintList = ColorStateList.valueOf(0x55FFFFFF); minimumHeight = (3 * dp).toInt()
        }, LinearLayout.LayoutParams(-1, (3 * dp).toInt()).apply { topMargin = (10 * dp).toInt() })
        return card
    }

    private fun closeProgrammeGuide() {
        if (!programmeGuideShown) return
        programmeGuideShown = false; programmeGuideCurrentChannel = null
        programmeGuidePanel.animate().cancel(); programmeGuideScrim.animate().cancel()
        programmeGuidePanel.animate().alpha(0f).translationX(24 * dp).setDuration(170).withEndAction {
            if (!programmeGuideShown) programmeGuidePanel.visibility = View.GONE
        }.start()
        programmeGuideScrim.animate().alpha(0f).setDuration(170).withEndAction {
            if (!programmeGuideShown) programmeGuideScrim.visibility = View.GONE
        }.start()
        if (layer.visibility == View.VISIBLE && !guideShown) {
            showInfo()
            infoGuideAction.requestFocus()
        }
    }

    private fun resetProgrammeGuide() {
        programmeGuideShown = false; programmeGuideCurrentChannel = null
        if (::programmeGuidePanel.isInitialized) {
            programmeGuidePanel.animate().cancel(); programmeGuideScrim.animate().cancel()
            programmeGuidePanel.visibility = View.GONE; programmeGuideScrim.visibility = View.GONE
            programmeGuidePanel.alpha = 1f; programmeGuidePanel.translationX = 0f; programmeGuideScrim.alpha = 1f
        }
    }

    private fun programmeGuideKey(e: KeyEvent): Boolean {
        if (e.action != KeyEvent.ACTION_DOWN) return false
        when (e.keyCode) {
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_GUIDE -> { closeProgrammeGuide(); return true }
            KeyEvent.KEYCODE_CHANNEL_UP -> { closeProgrammeGuide(); play(current - 1); return true }
            KeyEvent.KEYCODE_CHANNEL_DOWN -> { closeProgrammeGuide(); play(current + 1); return true }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> return true
        }
        return false
    }
    private var activeSwitchNotice: String? = null

    private fun applyTuningIndicator() {
        val notice = activeSwitchNotice
        if (notice != null) {
            spinner.visibility = View.VISIBLE
            playMsg(notice)
        } else {
            spinner.visibility = View.GONE
            playMsg(null)
        }
    }

    private fun playMsg(msg: String?) {
        if (msg == null) playStatus.visibility = View.GONE else { playStatus.text = msg; playStatus.visibility = View.VISIBLE }
    }

    // ---------- native live playback ----------
    /** User picked a channel (or zapped): Live TV and JioTV trace the portals first, the rest play direct. */
    private fun play(index: Int) {
        if (shown.isEmpty()) return
        stopPreview(destroyWebView = true)
        if (drmProbeRunning) { playMsg("The local DRM check is still running. Please wait, or restart the app if the system service is stuck."); return }
        current = (index + shown.size) % shown.size
        healthScanAudioStartedAt = 0L; healthScanAudioStartPosition = 0L
        requestedNativeProvider = null
        val ch = shown[current]
        // Play the tapped channel's own source first (Live TV plays Live TV, JioTV plays JioTV).
        // Other subscriptions (maxTV, Fusion, StarShare) remain automatic fallback via advancePlayChain().
        beginPlay(ch)
    }

    /** One tune on one channel: the player layer comes up and the channel resolves on it. */
    private fun beginPlay(ch: Channel, deferResolve: Boolean = false, origin: Channel? = null) {
        pageFallbackFor = null
        // Nothing carries a site page any more: every channel plays on the native player.
        val page = ch.page
        if (page != null) { rememberChannel(ch); playOnSourcePage(ch, page); return }
        stopPreview(destroyWebView = true); rememberChannel(ch); recovery.reset(); beginNativeSession(ch)
        if (lowEnd || NativePlaybackPolicy.isConstrainedTv(this)) {
            runCatching { imageLoader.memoryCache?.clear() }
        }
        findViewById<AuroraView>(R.id.aurora)?.animate = false
        tuneOrigin = origin
        if (!deferResolve) chainTried.add(ch.key)
        playerSession = true
        if (BuildConfig.MOBILE) {
            runCatching { requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE }
        }
        home.visibility = View.INVISIBLE
        heroText.animate().cancel(); heroBackdrop.animate().cancel(); rowsView.animate().cancel()
        ui.removeCallbacks(heroRunnable); ui.removeCallbacks(heroGuideRunnable); ui.removeCallbacks(heroRotate)
        nativeSources = emptyList(); serverIdx = 0
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); layer.keepScreenOn = true
        if (layer.visibility != View.VISIBLE) { layer.animate().cancel(); layer.alpha = 1f; layer.visibility = View.VISIBLE }
        ImmersiveUi.hide(window)
        activeSwitchNotice = null
        playMsg(null); bindInfo(ch)
        if (deferResolve) waitForPortalFirst(ch) else resolveAndStart(ch)
        if (healthScanActive) {
            ui.removeCallbacks(healthScanTimeout); ui.removeCallbacks(healthScanAdvance)
            ui.postDelayed(healthScanTimeout, ChannelPlaybackScan.CHANNEL_DEADLINE_MS)
            infoNext.text = "CHECKING ${healthScanIndex + 1}/${healthScanChannels.size} · Resolving native stream"
            infoNext.visibility = View.VISIBLE
            showInfo()
        }
    }

    /** Resolve the last working native provider first; never wait for a web player or bundled playlist. */
    private fun resolveAndStart(ch: Channel, fresh: Boolean = false) {
        // A portal channel has no site provider and no playlist entry: the portal itself issues its URL.
        if (ch.portal) { resolvePortalChannel(ch); return }
        if (ch.xtream) { playXtreamChannel(ch); return }
        if (ch.sonySports) { playSonySportsChannel(ch); return }
        // A playlist channel carries its own address: hand it to the player, resolving nothing.
        if (ch.m3u) { playPlaylistChannel(ch, fresh); return }
        val token = ++playToken
        resolveJob?.cancel(true)
        nativeSources = emptyList(); serverIdx = 0
        nativeProviders = providerOrder(ch); nextNativeProvider = 1; nativePassFresh = fresh
        val provider = nativeProviders.first()
        enterNativeProvider(ch, provider)
        releasePlayer(); applyTuningIndicator()
        infoNext.text = "${providerMode(ch)} · ${providerName(provider)}"
        infoNext.visibility = View.VISIBLE
        resolveJob = playbackIo.submit {
            try {
                val sources = LiveMetadataRequests.fetch(provider, ch.id, fresh = fresh, v2 = ch.v2)
                runOnUiThread {
                    if (token != playToken || layer.visibility != View.VISIBLE) return@runOnUiThread
                    nativeSources = sources
                    val saved = prefs.getString("source_${ch.key}", null)
                    val rememberedIndex = sources.indexOfFirst { sourceKey(it) == saved }
                    serverIdx = RequestProfileFallback.initialIndex(sources, rememberedIndex)
                    if (sources.isEmpty()) advanceNative("No native stream was advertised") else startNative()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (token == playToken && layer.visibility == View.VISIBLE) {
                        diagnostics.metadataFailed(PlaybackProblems.from(e), metadataFailureReason(provider, ch, e))
                        nativeSources = emptyList()
                        advanceNative(metadataFailureReason(provider, ch, e))
                    }
                }
            }
        }
    }

    /**
     * One portal exchange per tune: `create_link` for this channel's handle, then the same native player
     * every other channel uses. The link is never cached - portals expire them within minutes.
     */
    private fun resolvePortalChannel(ch: Channel) {
        // A Fusion tile carries the viewer's own subscription; without it there is nothing to ask.
        val account = if (ch.portalId == 1) stalkerAccount2() else stalkerAccount()
        if (account == null) {
            if (!advancePlayChain(ch)) fail("Fusion is not set up yet. Open Portal Settings to add it.")
            return
        }
        val endpointKey = if (ch.portalId == 1) "portal2_endpoint" else "portal_endpoint"
        val token = ++playToken
        resolveJob?.cancel(true)
        nativeSources = emptyList(); serverIdx = 0
        // No site provider exists for this channel, so the provider machinery is left empty on purpose.
        nativeProviders = emptyList(); nextNativeProvider = 0
        currentNativeProvider = LiveProvider.JIOM3U
        providerWindow.enter(SystemClock.elapsedRealtime())
        releasePlayer(); applyTuningIndicator()
        infoNext.text = "${portalName(ch.portalId)} · asking the portal for this channel"
        infoNext.visibility = View.VISIBLE
        resolveJob = playbackIo.submit {
            try {
                val portal = newPortal(account, endpointKey)
                val url = portal.link(ch.cmd)
                rememberPortalEndpoint(portal, endpointKey)
                runOnUiThread {
                    if (token != playToken || layer.visibility != View.VISIBLE) return@runOnUiThread
                    val portalList = XtreamClient.portalStreamsFor(url)
                        .ifEmpty { listOf(portalStream(url, portalName(ch.portalId), account.origin)) }
                    nativeSources = portalList
                    serverIdx = 0
                    // Keep the portal session alive the way a MAG box does while it plays.
                    tunePortal = portal
                    ui.removeCallbacks(portalWatchdog); ui.postDelayed(portalWatchdog, 20_000)
                    startNative()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (token != playToken || layer.visibility != View.VISIBLE) return@runOnUiThread
                    nativeSources = emptyList()
                    if (!advancePlayChain(ch)) fail("${portalName(ch.portalId)}: ${portalReason(e)}")
                }
            }
        }
    }

    /**
     * A portal stream is not a browser embed: it carries the set-top box user agent the portal expects and
     * suppresses browser Referer/Origin headers that CDNs behind a portal reject.
     */
    private fun portalStream(url: String, name: String, origin: String = stalkerAccount().origin) = TgStream(
        label = name,
        url = url,
        type = when {
            url.contains(".mpd", true) -> "dash"
            url.contains(".mp4", true) -> "mp4"
            // Portal live links are MPEG-TS inside HLS, and many carry no extension at all.
            else -> "hls"
        },
        headers = mapOf("User-Agent" to StalkerProtocol.MAG_USER_AGENT),
        requestOrigin = origin,
        omitReferrer = true,
        omitOrigin = true
    )

    private fun requestedProvider(ch: Channel) = requestedNativeProvider?.takeIf { it.first == ch.key }?.second
    private fun providerOrder(ch: Channel) = ChannelProviderOrder.playbackOrder(
        ch.id, ch.v2, ch.jio, prefs.getString("source_provider_${ch.key}", null), requestedProvider(ch),
        ch.pinned, ch.page != null
    )
    private fun providerMode(ch: Channel) = if (requestedProvider(ch) == null) "Auto" else "Selected"
    private fun savedCompatibility(ch: Channel, provider: LiveProvider): Boolean = prefs.getBoolean(
        "native_compat_${ch.key}_${provider.name}",
        prefs.getString("source_provider_${ch.key}", null) == provider.website && prefs.getBoolean("native_compat_${ch.key}", false))
    private fun enterNativeProvider(ch: Channel, provider: LiveProvider) {
        currentNativeProvider = provider
        diagnostics.resolving(when (provider) {
            LiveProvider.JJTV -> PlaybackDiagnostics.Provider.JJTV
            LiveProvider.JIOM3U -> PlaybackDiagnostics.Provider.JIOM3U
            else -> PlaybackDiagnostics.Provider.TG
        })
        compatiblePlayback = savedCompatibility(ch, provider) || decoderRetries.used(provider)
        providerWindow.enter(SystemClock.elapsedRealtime())
    }
    private fun providerName(provider: LiveProvider) = LiveProviders.displayName(provider)
    private fun sourceKey(source: TgStream) = LiveProviders.sourceKey(source)
    private fun rememberNativeSource(ch: Channel, source: TgStream) {
        prefs.edit().putString("source_${ch.key}", sourceKey(source))
            .putString("source_provider_${ch.key}", source.requestOrigin).apply()
    }

    /** Load another advertised native source only after the current list fails. Keep one player engine. */
    private fun loadMoreNative(ch: Channel, fresh: Boolean, reason: String) {
        val providerIndex = nextNativeProvider
        val provider = nativeProviders.getOrNull(providerIndex) ?: run { advanceNative(reason); return }
        nextNativeProvider = providerIndex + 1
        enterNativeProvider(ch, provider)
        val token = ++playToken
        resolveJob?.cancel(true)
        spinner.visibility = View.GONE
        infoNext.text = "${providerMode(ch)} · ${providerName(provider)}"
        infoNext.visibility = View.VISIBLE
        playMsg(null)
        resolveJob = playbackIo.submit {
            var failureReason = reason
            val extra = try { LiveMetadataRequests.fetch(provider, metaId(ch), fresh = fresh, v2 = ch.v2) } catch (error: Exception) {
                runOnUiThread { if (token == playToken) diagnostics.metadataFailed(PlaybackProblems.from(error), metadataFailureReason(provider, ch, error)) }
                failureReason = metadataFailureReason(provider, ch, error)
                emptyList()
            }
            runOnUiThread {
                if (token != playToken || layer.visibility != View.VISIBLE) return@runOnUiThread
                if (extra.isEmpty()) advanceNative(failureReason)
                else {
                    val first = nativeSources.size
                    nativeSources = nativeSources + extra
                    serverIdx = first
                    startNative()
                }
            }
        }
    }

    // Tight low-latency live edge lock + fast startup without sacrificing buffer resilience.
    private fun liveCfg() = MediaItem.LiveConfiguration.Builder().setTargetOffsetMs(6_000)
        .setMinOffsetMs(2_500).setMaxOffsetMs(20_000).setMinPlaybackSpeed(1f).setMaxPlaybackSpeed(1f).build()

    /** Shared by full-screen playback and previews so headers, type, redirects and DRM cannot drift apart. */
    private fun nativeMediaSource(source: TgStream, trace: PlaybackDiagnostics.Attempt? = null): MediaSource {
        if (XtreamClient.isXtreamStream(source)) {
            return XtreamClient.liveMediaSource(source, liveCfg())
        }
        val data = Streams.factory(source)
        val tsExtractors: androidx.media3.extractor.ExtractorsFactory = androidx.media3.extractor.DefaultExtractorsFactory()
            .setTsExtractorMode(androidx.media3.extractor.ts.TsExtractor.MODE_MULTI_PMT)
            .setTsExtractorFlags(DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES)
            .setTsExtractorTimestampSearchBytes(1800 * 188)
        val factory: MediaSource.Factory = when (source.type) {
            "hls" -> HlsMediaSource.Factory(data)
                .setExtractorFactory(DefaultHlsExtractorFactory(DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES, true))
                .setAllowChunklessPreparation(false)
                .setLoadErrorHandlingPolicy(NativeLoadErrorPolicy())
            "ts" -> ProgressiveMediaSource.Factory(data, tsExtractors).setLoadErrorHandlingPolicy(NativeLoadErrorPolicy())
            "mp4", "flv" -> ProgressiveMediaSource.Factory(data).setLoadErrorHandlingPolicy(NativeLoadErrorPolicy())
            else -> DashMediaSource.Factory(data).setLoadErrorHandlingPolicy(NativeLoadErrorPolicy())
        }
        val item = MediaItem.Builder().setUri(source.url)
            .apply {
                if (source.type != "ts" && source.type != "mp4" && source.type != "flv") {
                    setLiveConfiguration(liveCfg())
                }
            }
            .setMimeType(when (source.type) {
                "hls" -> MimeTypes.APPLICATION_M3U8
                "ts" -> MimeTypes.VIDEO_MP2T
                "mp4" -> MimeTypes.VIDEO_MP4
                "flv" -> MimeTypes.VIDEO_FLV
                else -> MimeTypes.APPLICATION_MPD
            })
        source.drm?.let { drm ->
            val license = ClearKey.license(drm)
            if (license != null) {
                // The website overrides manifest DRM with its supplied ClearKeys. Supplying a local
                // licence alone is insufficient for Widevine-only MPDs or missing default_KID tags.
                (factory as? DashMediaSource.Factory)?.setManifestParser(ClearKeyDashManifestParser(drm))
                val manager = DefaultDrmSessionManager.Builder()
                    .setUuidAndExoMediaDrmProvider(C.CLEARKEY_UUID,
                        trace?.let { ObservedMediaDrm.provider(it) } ?: FrameworkMediaDrm.DEFAULT_PROVIDER)
                    .setMultiSession(true).setPlayClearSamplesWithoutKeys(true)
                    .build(LocalMediaDrmCallback(license))
                factory.setDrmSessionManagerProvider { manager }
            } else {
                val type = drm.optString("type")
                val licenseUrl = drm.optString("licenseUrl", drm.optString("license_url"))
                when {
                    // Playlist ClearKey: the provider serves the key document itself over GET. No
                    // Widevine licence is invented for it and no key is stored on the device.
                    type.contains("clear", true) && licenseUrl.startsWith("https://") -> {
                        val manager = DefaultDrmSessionManager.Builder()
                            .setUuidAndExoMediaDrmProvider(C.CLEARKEY_UUID,
                                trace?.let { ObservedMediaDrm.provider(it) } ?: FrameworkMediaDrm.DEFAULT_PROVIDER)
                            .setMultiSession(true).setPlayClearSamplesWithoutKeys(true)
                            .build(ClearKeyLicenseCallback(licenseUrl, keyRequestHeaders(source)))
                        factory.setDrmSessionManagerProvider { manager }
                    }
                    !type.equals("widevine", true) || !licenseUrl.startsWith("https://") ->
                        throw IOException("TG TV did not provide usable DRM for this source")
                    else -> {
                        val headers = HashMap<String, String>()
                        drm.optJSONObject("headers")?.let { h -> h.keys().forEach { headers[it] = h.optString(it) } }
                        item.setDrmConfiguration(MediaItem.DrmConfiguration.Builder(C.WIDEVINE_UUID)
                            .setLicenseUri(licenseUrl).setLicenseRequestHeaders(headers).build())
                    }
                }
            }
        }
        return factory.createMediaSource(item.build())
    }

    /**
     * Headers for the playlist's key document: the same browser-style User-Agent and site origin the
     * playlist itself was read with. Channel cookies are deliberately not attached - the key endpoint
     * lives on the playlist host, not on the CDN that issued that cookie.
     */
    private fun keyRequestHeaders(source: TgStream): Map<String, String> {
        val headers = LinkedHashMap<String, String>()
        source.headers.forEach { (name, value) ->
            if (!name.equals("Cookie", true) && !name.equals("Origin", true) && !name.equals("Referer", true))
                headers[name] = value
        }
        headers["Origin"] = source.requestOrigin.trimEnd('/')
        headers["Referer"] = source.requestOrigin.trimEnd('/') + "/"
        if (headers.keys.none { it.equals("User-Agent", true) }) headers["User-Agent"] = TgHttp.USER_AGENT
        return headers
    }

    private fun startNative() {
        val source = nativeSources.getOrNull(serverIdx) ?: return
        spinner.visibility = View.GONE
        val channel = shown.getOrNull(current) ?: return
        val sourceLabel = if (LiveProviders.provider(source) == LiveProvider.TG && source.requestOrigin == TgResolver.SITE)
            "TG TV · ${source.label}" else source.label
        val probeStatus = starProbeStatus(currentNativeProvider, channel, nativeSources)
        infoNext.text = (if (healthScanActive) "CHECKING ${healthScanIndex + 1}/${healthScanChannels.size} · " else "CONNECTING · ") +
            "${providerMode(channel)} · $sourceLabel · server ${serverIdx + 1} of ${nativeSources.size}" +
            (if (nativeSources.size > 1) "   ·   SOURCE chooses server · LEFT cycles" else "") + (probeStatus?.let { "   ·   $it" } ?: "")
        infoNext.visibility = View.VISIBLE
        // A local copy keeps the null check stable for the three-way DRM classification below.
        val sourceDrm = source.drm
        val trace = diagnostics.begin(
            if (source.requestOrigin == JjtvResolver.SITE) PlaybackDiagnostics.Provider.JJTV
            else if (source.requestOrigin == JioM3uResolver.SITE || XtreamClient.isXtreamStream(source) || XtreamClient.isPortalStream(source)) PlaybackDiagnostics.Provider.JIOM3U
            else PlaybackDiagnostics.Provider.TG,
            when (source.type) {
                "hls" -> PlaybackDiagnostics.Media.HLS
                "mp4", "ts" -> PlaybackDiagnostics.Media.FILE
                else -> PlaybackDiagnostics.Media.DASH
            },
            when {
                sourceDrm == null -> PlaybackDiagnostics.Drm.NONE
                ClearKey.license(sourceDrm) != null -> PlaybackDiagnostics.Drm.CLEARKEY
                // A playlist ClearKey endpoint (key document over GET) is ClearKey, not Widevine.
                sourceDrm.optString("type").contains("clear", true) &&
                    sourceDrm.optString("licenseUrl", sourceDrm.optString("license_url")).startsWith("https://") ->
                    PlaybackDiagnostics.Drm.CLEARKEY
                else -> PlaybackDiagnostics.Drm.WIDEVINE
            },
            source.omitReferrer, compatiblePlayback)
        diagnostics.metadataStatus(probeStatus)
        try { attach(nativeMediaSource(source, trace), trace) }
        catch (error: Exception) { trace.failed(PlaybackProblems.from(error)); advanceNative("This source could not be opened by the native player") }
    }

    private fun attach(ms: MediaSource, trace: PlaybackDiagnostics.Attempt) {
        releasePlayer()
        stopPreview()
        val channel = shown.getOrNull(current)
        // A stale "compatible" flag saved by an older build must not put StarShare/portal TS on software decoding.
        val singleRenditionLive = channel != null && (channel.portal || channel.xtream)
        val baseProfile = NativePlaybackPolicy.profile(television, lowEnd, compatiblePlayback && !singleRenditionLive, startCap())
        val profile = if (singleRenditionLive) {
            // Single-rendition IPTV MPEG-TS/HLS (StarShare / maxTV): do not disable async MediaCodec queueing
            // or cap bitrate/resolution at 720p/3Mbps, which stalls or blacks out 1080p/4K H.264 channels.
            baseProfile.copy(
                height = 2160,
                synchronous = false,
                softwareFirst = false,
                allowReportedCapabilityExceedance = true,
                maxBitrate = Int.MAX_VALUE,
                maxFrameRate = Int.MAX_VALUE
            )
        } else baseProfile
        val stable = stablePicture(channel)
        if (!prefs.contains("spatial_atmos_enabled")) {
            spatialAudio.enabled = true
        }
        if (::infoAtmosAction.isInitialized) {
            infoAtmosAction.text = if (spatialAudio.enabled) "ATMOS: ON" else "ATMOS: OFF"
        }
        val prefLang = prefs.getString("preferred_audio_lang", "hi").orEmpty().ifBlank { "hi" }
        val preferHindi = prefLang.startsWith("hi", true) || channel?.name?.contains("Hindi", true) == true
        val dvEnabled = NativePlaybackPolicy.isDolbyVisionEnabled(this)
        val ts = NativePlaybackPolicy.tracks(
            this,
            profile,
            preferHindi,
            // Non-DV TVs safely decode DV streams via HEVC/AVC base-layer fallback while DolbyVisionEngine masters HDR on-screen.
            preferDolbyVision = dvEnabled,
            preferAtmosAudio = true
        )
        if (singleRenditionLive) {
            ts.setParameters(
                ts.buildUponParameters()
                    .clearVideoSizeConstraints()
                    .setMaxVideoBitrate(Int.MAX_VALUE)
                    .setMaxVideoFrameRate(Int.MAX_VALUE)
                    .setExceedVideoConstraintsIfNecessary(true)
                    .setExceedRendererCapabilitiesIfNecessary(true)
                    .also { b ->
                        if (dvEnabled) {
                            b.setPreferredVideoMimeTypes(MimeTypes.VIDEO_DOLBY_VISION, MimeTypes.VIDEO_H265, MimeTypes.VIDEO_H264)
                        }
                    }
            )
        }
        if (preferHindi) {
            ts.setParameters(
                ts.buildUponParameters()
                    .setPreferredAudioLanguages("hi", "hin", "hi-IN", "hi_IN", "Hindi", "ind")
                    .setMaxAudioChannelCount(8)
                    .setMaxAudioBitrate(Int.MAX_VALUE)
                    .setAllowAudioMixedDecoderSupportAdaptiveness(true)
                    .setAllowAudioMixedChannelCountAdaptiveness(true)
            )
        } else if (prefLang.isNotBlank()) {
            ts.setParameters(
                ts.buildUponParameters()
                    .setPreferredAudioLanguage(prefLang)
                    .setMaxAudioChannelCount(8)
                    .setMaxAudioBitrate(Int.MAX_VALUE)
                    .setAllowAudioMixedDecoderSupportAdaptiveness(true)
                    .setAllowAudioMixedChannelCountAdaptiveness(true)
            )
        }
        val bw = androidx.media3.exoplayer.upstream.DefaultBandwidthMeter.Builder(this)
            .setInitialBitrateEstimate(if (profile.softwareFirst) 1_500_000L else if (television) 3_000_000L else 5_000_000L).build()
        val loadControl = when {
            channel != null && (channel.portal || channel.xtream) -> androidx.media3.exoplayer.DefaultLoadControl.Builder()
                .setBufferDurationsMs(2_800, 14_000, 380, 1_100).setBackBuffer(0, false)
                .setTargetBufferBytes(profile.bufferBytes).setPrioritizeTimeOverSizeThresholds(true).build()
            stable -> androidx.media3.exoplayer.DefaultLoadControl.Builder()
                .setBufferDurationsMs(3_200, 16_000, 420, 1_200).setBackBuffer(0, false)
                .setTargetBufferBytes(profile.bufferBytes).setPrioritizeTimeOverSizeThresholds(true).build()
            currentNativeProvider == LiveProvider.TG -> androidx.media3.exoplayer.DefaultLoadControl.Builder()
                .setBufferDurationsMs(profile.minBufferMs, profile.maxBufferMs, 350, 1_100).setBackBuffer(0, false)
                .setTargetBufferBytes(profile.bufferBytes).setPrioritizeTimeOverSizeThresholds(true).build()
            else -> NativePlaybackPolicy.buffers(profile)
        }
        val p = ExoPlayer.Builder(this, NativePlaybackPolicy.renderers(this, profile))
            .setLoadControl(loadControl).setTrackSelector(ts).setBandwidthMeter(bw).build()
        p.setVideoScalingMode(C.VIDEO_SCALING_MODE_SCALE_TO_FIT)
        trackSel = ts; activeAttempt = trace
        val controller = NativePictureController(p, ts, { player === p && playbackActive },
            profile.allowReportedCapabilityExceedance, profile.height, stable,
            remember = { selected -> channel?.let { prefs.edit().putInt("q_${it.key}", selected.height)
                .putBoolean("stable_picture_${it.key}", true).apply() } },
            notice = { text -> if (player === p) { Toast.makeText(this, text, Toast.LENGTH_LONG).show(); showInfo() } },
            onExhausted = { if (player === p) advanceNative("The picture kept stalling at the lowest rendition") })
        picture = controller
        p.addAnalyticsListener(controller); p.addListener(controller)
        p.addAnalyticsListener(NativePlaybackDiagnostics(trace))
        renderedFrame = false
        streamReachedStable = false
        val health = PlaybackHealth(SystemClock.elapsedRealtime(), expectsVideo())
        playbackHealth = health
        p.setVideoFrameMetadataListener { _, _, _, _ -> health.videoProgress(SystemClock.elapsedRealtime()) }
        p.setMediaSource(ms); p.playWhenReady = true; p.volume = if (playerMuted) 0f else 1f; p.addListener(listenerFor(p, trace))
        pv.player = p; player = p
        spatialAudio.attach(p)
        NativePlaybackPolicy.applyWindowHdrMode(this, NativePlaybackPolicy.isDolbyVisionEnabled(this))
        DolbyVisionEngine.applyToPlayerView(this, pv)
        applyChannelAspect()
        updateMuteActionLabel()
        prepareOnSurface(p)
        showInfo()
        // A silent picture is otherwise indistinguishable from a working one: if video is playing a
        // few seconds in but no audio track was ever selected, say so once, while the Audio menu
        // (and its next-server rescue) is still one key away.
        val hintFor = p
        ui.postDelayed({
            if (player !== hintFor || isFinishing || isDestroyed || !expectsVideo() || healthScanActive) return@postDelayed
            if (silenceHintedFor === hintFor) return@postDelayed
            val groups = hintFor.currentTracks.groups
            val videoSelected = groups.any { g -> g.type == C.TRACK_TYPE_VIDEO && (0 until g.length).any { g.isTrackSelected(it) } }
            val audioSelected = groups.any { g -> g.type == C.TRACK_TYPE_AUDIO && (0 until g.length).any { g.isTrackSelected(it) } }
            if (hintFor.isPlaying && videoSelected && !audioSelected) {
                silenceHintedFor = hintFor
                Toast.makeText(this, "No playable audio on this source — open Audio to try another track or server.", Toast.LENGTH_LONG).show()
            }
        }, 6_000)
    }

    /** Avoid configuring an older TV codec against a placeholder before its real SurfaceView exists. */
    private fun prepareOnSurface(owner: ExoPlayer) {
        val view = pv.videoSurfaceView as? SurfaceView
        if (view == null || view.holder.surface.isValid) { activeAttempt?.surfaceReady(); owner.prepare(); return }
        if (activeSwitchNotice == null) playMsg(null)
        val holder = view.holder
        val callback = object : SurfaceHolder.Callback {
            private val gate = SurfaceStartGate(
                active = { player === owner && playbackActive },
                ready = { holder.surface.isValid },
                prepare = {
                    holder.removeCallback(this)
                    if (surfaceWait?.second === this) surfaceWait = null
                    activeAttempt?.surfaceReady()
                    try { owner.prepare() } catch (error: Exception) {
                        activeAttempt?.failed(PlaybackProblems.from(error))
                        if (player === owner && !(PlaybackProblems.from(error).family == PlaybackDiagnostics.Family.DECODER &&
                            retryCompatibleDecoder("The TV could not start its video decoder"))) advanceNative("The native video decoder could not be started")
                    }
                }
            )
            override fun surfaceCreated(holder: SurfaceHolder) = gate.signal()
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = gate.signal()
            override fun surfaceDestroyed(holder: SurfaceHolder) = Unit
        }
        surfaceWait = holder to callback
        holder.addCallback(callback)
        // Surface creation can race registration; the callback is idempotent.
        if (holder.surface.isValid) callback.surfaceCreated(holder)
    }

    private fun isHindiAudioFormat(f: Format): Boolean {
        val lang = f.language?.trim().orEmpty().lowercase(Locale.ROOT)
        val lbl = f.label?.trim().orEmpty().lowercase(Locale.ROOT)
        val fid = f.id?.trim().orEmpty().lowercase(Locale.ROOT)
        return lang == "hi" || lang == "hin" || lang == "ind" || lang.startsWith("hi-") || lang.startsWith("hi_") ||
            lbl.contains("hindi") || lbl == "hi" || fid.contains("hindi")
    }

    private fun isTamilAudioFormat(f: Format): Boolean {
        val lang = f.language?.trim().orEmpty().lowercase(Locale.ROOT)
        val lbl = f.label?.trim().orEmpty().lowercase(Locale.ROOT)
        return lang == "ta" || lang == "tam" || lang.startsWith("ta-") || lbl.contains("tamil")
    }

    private fun listenerFor(owner: ExoPlayer, trace: PlaybackDiagnostics.Attempt) = object : Player.Listener {
        override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
            if (player !== owner) return
            val prefLang = prefs.getString("preferred_audio_lang", "hi").orEmpty().ifBlank { "hi" }
            val ch = shown.getOrNull(current)
            val preferHindi = prefLang.equals("hi", true) || prefLang.equals("hin", true) ||
                ch?.name?.contains("Hindi", true) == true
            if (preferHindi) {
                val audioGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
                val alreadyHindi = audioGroups.any { g ->
                    (0 until g.length).any { idx -> g.isTrackSelected(idx) && isHindiAudioFormat(g.getTrackFormat(idx)) }
                }
                if (!alreadyHindi) {
                    outer@ for (g in audioGroups) {
                        for (idx in 0 until g.length) {
                            if (!g.isTrackSupported(idx)) continue
                            if (isHindiAudioFormat(g.getTrackFormat(idx))) {
                                owner.trackSelectionParameters = owner.trackSelectionParameters.buildUpon()
                                    .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                                    .setPreferredAudioLanguages("hi", "hin", "hi-IN", "hi_IN", "Hindi", "ind")
                                    .addOverride(TrackSelectionOverride(g.mediaTrackGroup, listOf(idx)))
                                    .build()
                                break@outer
                            }
                        }
                    }
                }
            }
            if (::infoCard.isInitialized && infoCard.alpha > 0.1f) showInfo()
        }
        override fun onPlaybackStateChanged(state: Int) {
            if (player !== owner) return
            trace.state(when (state) { Player.STATE_READY -> "READY"; Player.STATE_BUFFERING -> "BUFFERING"; Player.STATE_ENDED -> "ENDED"; else -> "IDLE" })
            when (state) {
                Player.STATE_READY -> {
                    edgeResyncs = 0
                    if (renderedFrame || !expectsVideo()) {
                        activeSwitchNotice = null
                        spinner.visibility = View.GONE; playMsg(null)
                        if (!expectsVideo()) { startupBudget.rendered(); providerWindow.rendered() }
                    }
                }
                // A mid-playback stall is honest feedback, not a silent frozen frame: the spinner
                // and status only appear after the first frame, so initial tuning still shows the
                // CONNECTING banner alone.
                Player.STATE_BUFFERING -> if (renderedFrame) { spinner.visibility = View.VISIBLE; playMsg("Buffering…") }
                else if (activeSwitchNotice == null) spinner.visibility = View.GONE
                Player.STATE_ENDED -> {
                    trace.failed(PlaybackDiagnostics.Problem(PlaybackDiagnostics.Family.PLAYER, detail = "StreamEnded"))
                    val endedCh = shown.getOrNull(current)
                    if (endedCh != null && relinkSubscription(endedCh, "The live stream ended")) return
                    if (!tryEdgeResync(owner)) advanceNative("The live stream ended")
                }
            }
        }
        override fun onRenderedFirstFrame() {
            if (player !== owner) return
            renderedFrame = true
            subscriptionPlayed = true
            trace.frameRendered()
            playbackHealth?.firstFrame(SystemClock.elapsedRealtime())
            startupBudget.rendered(); providerWindow.rendered()
            if (owner.playbackState == Player.STATE_READY) { activeSwitchNotice = null; spinner.visibility = View.GONE; playMsg(null) }
            val ch = shown.getOrNull(current) ?: return
            val source = nativeSources.getOrNull(serverIdx)
            if (!ch.xtream || nativeSources.size <= 1) {
                source?.let { rememberNativeSource(ch, it) }
            }
            val provider = providerName(currentNativeProvider)
            recordChannelPlayback(ch, ChannelPlaybackOutcome.WORKING, "Rendered first video frame", provider, serverIdx + 1)
            infoNext.text = (if (healthScanActive) "CHECKING ${healthScanIndex + 1}/${healthScanChannels.size} · " else "PLAYING · ") +
                "$provider · server ${serverIdx + 1} · ${source?.type?.uppercase() ?: "STREAM"}" +
                if (healthScanActive) " · frame confirmed" else ""
            infoNext.visibility = View.VISIBLE
            if (healthScanActive) {
                ui.removeCallbacks(healthScanTimeout); ui.removeCallbacks(healthScanAdvance)
                ui.postDelayed(healthScanAdvance, ChannelPlaybackScan.FRAME_SETTLE_MS)
            }
        }
        override fun onPlayerError(error: PlaybackException) {
            if (player !== owner) return
            trace.failed(PlaybackProblems.from(error, error.errorCode))
            if (edgeResyncable(error) && tryEdgeResync(owner)) return
            val code = httpCode(error)
            val provider = LiveProviders.displayName(
                if (nativeSources.getOrNull(serverIdx)?.requestOrigin == JjtvResolver.SITE) LiveProvider.JJTV
                else if (nativeSources.getOrNull(serverIdx)?.requestOrigin == JioM3uResolver.SITE) LiveProvider.JIOM3U
                else LiveProvider.TG)
            val stage = trace.lastLoadStageName()?.lowercase()?.replaceFirstChar { it.uppercase() }
            val message = when {
                code == 451 && stage != null -> "$stage HTTP 451"
                code == 451 -> "$provider upstream HTTP 451"
                code != null && stage != null -> "$stage HTTP $code"
                code != null -> "$provider stream HTTP $code"
                error.errorCode in 6000..6999 -> "$provider DRM could not be opened (code ${error.errorCode})"
                error.errorCode in 4000..4999 -> "This device couldn't decode this source (code ${error.errorCode})"
                else -> "The live stream stopped responding (code ${error.errorCode})"
            }
            // maxTV / Fusion / StarShare are not site providers: an expired play token (401/403/404/410)
            // or dropped connection is answered by the same subscription with a fresh link. Before this,
            // a 401/403 here ran the JioTV playlist refresh with the portal's channel number, which either
            // played a different stream or fell through to another server after ~10 minutes.
            val errCh = shown.getOrNull(current)
            if (errCh != null && (errCh.portal || errCh.xtream)) {
                if (relinkSubscription(errCh, message)) return
                advanceNative(message)
                return
            }
            if (refreshNativeCredentials(code)) return
            if (retryRefusedProvider(code)) return
            if (code == null && PlaybackProblems.from(error, error.errorCode).family == PlaybackDiagnostics.Family.DECODER &&
                retryCompatibleDecoder(message)) return
            advanceNative(message)
        }
    }

    /**
     * Same channel, same subscription, fresh link: used when a maxTV / Fusion / StarShare stream that was
     * playing drops (token expiry, server end, stall). Returns false when the channel never played or the
     * relink budget is spent, so start-up failures and dead channels keep the normal fallback chain.
     */
    private fun relinkSubscription(ch: Channel, reason: String): Boolean {
        if (!(ch.portal || ch.xtream) || !playbackActive || layer.visibility != View.VISIBLE) return false
        // StarShare carries multiple distinct sibling/format feeds in nativeSources: if the active feed
        // has not proven 30s-stable and untried feeds remain, step to the next feed instead of relinking index 0.
        if (ch.xtream && (!streamReachedStable && serverIdx + 1 < nativeSources.size)) return false
        val now = SystemClock.elapsedRealtime()
        val delay = relink.next(now, subscriptionPlayed) ?: return false
        val token = ++playToken
        resolveJob?.cancel(true); releasePlayer()
        recovery.reset()
        startupBudget.start(now); providerWindow.clear()
        spinner.visibility = View.VISIBLE
        playMsg("Reconnecting to ${if (ch.xtream) "StarShare" else portalName(ch.portalId)}…")
        diagnostics.metadataStatus("Relinked after: $reason")
        ui.postDelayed({
            if (token == playToken && playbackActive && layer.visibility == View.VISIBLE) resolveAndStart(ch, fresh = true)
        }, delay)
        return true
    }

    /** HUD readout: what the decoder is really doing, including dropped frames (the tell for a struggling decoder). */
    private fun hudTelemetry(): String {
        val p = player ?: return "LINKING…"
        val f = p.videoFormat
        val parts = ArrayList<String>()
        if (f != null && f.height > 0) parts += "${f.height}P"
        if (f != null && f.frameRate > 0f) parts += "${kotlin.math.round(f.frameRate).toInt()} FPS"
        NativePlaybackPolicy.videoCodecLabel(f)?.let { parts += it }
        parts += "SRV ${serverIdx + 1}"
        DolbyVisionEngine.hudBadge(this, f)?.let { parts += it }
        if (spatialAudio.enabled) parts += "DOLBY ATMOS"
        val dropped = p.videoDecoderCounters?.droppedBufferCount ?: 0
        if (dropped > 0) parts += "DROP $dropped"
        return parts.joinToString("  ·  ")
    }

    private var edgeResyncIdx = -1
    private var edgeResyncs = 0

    /** Window slips and IO blips rejoin the live edge; HTTP refusals, DRM and decoder faults hop. */
    private fun edgeResyncable(error: PlaybackException): Boolean = error.errorCode ==
        PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW ||
        error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
        error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
        error.errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED

    /**
     * Rejoins the live edge on the SAME source instead of hopping servers. Hopping on every blip
     * is what made live playback visibly stop and rebuffer; two failed rejoins still fall through
     * to the normal recovery chain.
     */
    private fun tryEdgeResync(owner: ExoPlayer): Boolean {
        if (player !== owner) return false
        if (serverIdx != edgeResyncIdx) { edgeResyncIdx = serverIdx; edgeResyncs = 0 }
        if (edgeResyncs >= 2) return false
        edgeResyncs++
        playMsg("Rejoining live…")
        runCatching {
            owner.seekToDefaultPosition()
            owner.prepare()
            owner.playWhenReady = true
        }
        return true
    }

    private fun httpCode(error: Throwable): Int? {
        var cause: Throwable? = error
        repeat(8) {
            if (cause is HttpDataSource.InvalidResponseCodeException) return (cause as HttpDataSource.InvalidResponseCodeException).responseCode
            cause = cause?.cause
        }
        return null
    }

    /** Report only whether the exact Star channel yielded an advertised native source; never echo its URL or cookie. */
    private fun starProbeStatus(provider: LiveProvider, channel: Channel?, sources: List<TgStream>): String? {
        if (provider != LiveProvider.JJTV || channel == null || channel.id !in setOf("1108", "362")) return null
        val count = sources.count { source ->
            LiveProviders.provider(source) == LiveProvider.JJTV && try { JjtvProtocol.isStarUrl(source.url) } catch (_: Exception) { false }
        }
        return "Star cookie probe: channel ${channel.id}; ${if (count == 0) "no exact source" else "$count exact source${if (count == 1) "" else "s"}"}"
    }

    private fun metadataFailureReason(provider: LiveProvider, channel: Channel, error: Throwable): String = when {
        error is LiveMetadataTimeoutException -> "${providerName(provider)} metadata failed: ${LiveMetadataRequests.deadlineSeconds(provider)}-second resolution deadline reached"
        error is JjtvHttpException -> "${providerName(provider)} metadata HTTP ${error.status}"
        error is JioM3uHttpException -> "${providerName(provider)} metadata HTTP ${error.status}"
        error is TgResolveException -> "TG metadata failed${error.status?.let { " (HTTP $it)" }.orEmpty()}"
        error is java.net.SocketTimeoutException -> "${providerName(provider)} metadata timed out"
        error is java.net.UnknownHostException -> "${providerName(provider)} metadata host unavailable"
        error is javax.net.ssl.SSLException -> "${providerName(provider)} metadata TLS failed"
        provider == LiveProvider.JJTV && channel.id in setOf("1108", "362") ->
            "${providerName(provider)} Star cookie probe: no exact-channel native source returned for channel ID ${channel.id}"
        provider == LiveProvider.TG -> "TG metadata failed; no native stream configuration was returned"
        provider == LiveProvider.JIOM3U -> "JioTV m3u8 did not supply a native source for this channel"
        else -> "${providerName(provider)} metadata failed; no native stream configuration was returned"
    }

    /** Classify a relay stall without retaining or displaying the stream URL itself. */
    private fun relayStallReason(): String {
        val source = nativeSources.getOrNull(serverIdx) ?: return "The live stream stopped responding"
        val relay = try { URI(source.url).host.orEmpty().contains("allinonereborn", true) } catch (_: Exception) { false }
        return if (relay && LiveProviders.provider(source) == LiveProvider.TG) "TG relay stalled" else "The live stream stopped responding"
    }

    private fun expectsVideo() = shown.getOrNull(current)?.category?.equals("Radio", true) != true

    private fun beginNativeSession(ch: Channel) {
        playbackActive = true
        diagnostics = PlaybackDiagnostics(); decoderRetries.clear(); authRecovery.reset(); freshCredentialProviders.clear(); providerWindow.clear()
        refusalRetryCount = 0; chainTried.clear(); tuneOrigin = null
        relink.reset(); subscriptionPlayed = false
        tunePortal = null; ui.removeCallbacks(portalWatchdog)
        compatiblePlayback = providerOrder(ch).firstOrNull()?.let { savedCompatibility(ch, it) } ?: false
        startupBudget.start(SystemClock.elapsedRealtime())
        ui.removeCallbacks(nativeHealthCheck); ui.postDelayed(nativeHealthCheck, 500)
    }

    private fun endNativeSession() {
        playbackActive = false; startupBudget.clear(); providerWindow.clear(); ui.removeCallbacks(nativeHealthCheck)
        tunePortal = null; ui.removeCallbacks(portalWatchdog)
    }

    private val nativeHealthCheck = object : Runnable {
        override fun run() {
            if (!playbackActive || layer.visibility != View.VISIBLE) return
            val now = SystemClock.elapsedRealtime()
            if (startupBudget.expired(now)) {
                activeAttempt?.timeout()
                val expiredCh = shown.getOrNull(current)
                if (expiredCh != null && advancePlayChain(expiredCh)) {
                    if (playbackActive) ui.postDelayed(this, 500)
                    return
                }
                fail("No playable picture within 60 seconds. Hold OK to retry.")
                return
            }
            val p = player
            val health = playbackHealth
            // A slow portal that keeps delivering gets to finish filling its buffer instead of
            // being re-asked every turn; only a turn with no new data at all moves the tune on.
            if (providerWindow.expired(now) && (health == null || health.quietFor(now) >= 25_000)) {
                activeAttempt?.timeout()
                recovery.skip(nativeSources.indices.filter { LiveProviders.provider(nativeSources[it]) == currentNativeProvider })
                advanceNative("${providerName(currentNativeProvider)} did not start within its 25-second turn")
                if (playbackActive) ui.postDelayed(this, 500)
                return
            }
            if (p != null && health != null) {
                picture?.checkBuffering(now)
                val state = when (p.playbackState) {
                    Player.STATE_READY -> PlaybackHealth.State.READY
                    Player.STATE_BUFFERING -> PlaybackHealth.State.BUFFERING
                    Player.STATE_ENDED -> PlaybackHealth.State.ENDED
                    else -> PlaybackHealth.State.IDLE
                }
                val bufferedAhead = (p.bufferedPosition - p.currentPosition).coerceAtLeast(0)
                val result = health.sample(now, state, p.isPlaying, p.currentPosition, p.playWhenReady, bufferedAhead)
                if (!expectsVideo() && state == PlaybackHealth.State.READY && p.isPlaying) {
                    if (healthScanAudioStartedAt == 0L) {
                        healthScanAudioStartedAt = now; healthScanAudioStartPosition = p.currentPosition
                    } else if (now - healthScanAudioStartedAt >= 1_500 && p.currentPosition - healthScanAudioStartPosition >= 1_000) {
                        subscriptionPlayed = true
                        shown.getOrNull(current)?.let { ch ->
                            if (channelPlaybackResults[ch.key]?.outcome != ChannelPlaybackOutcome.WORKING) {
                                recordChannelPlayback(ch, ChannelPlaybackOutcome.WORKING, "Audio playback position advanced", providerName(currentNativeProvider), serverIdx + 1)
                                infoNext.text = (if (healthScanActive) "CHECKING ${healthScanIndex + 1}/${healthScanChannels.size} · " else "PLAYING · ") +
                                    "${providerName(currentNativeProvider)} · server ${serverIdx + 1} · audio confirmed"
                                infoNext.visibility = View.VISIBLE
                                if (healthScanActive) {
                                    ui.removeCallbacks(healthScanTimeout); ui.removeCallbacks(healthScanAdvance)
                                    ui.postDelayed(healthScanAdvance, ChannelPlaybackScan.FRAME_SETTLE_MS)
                                }
                            }
                        }
                    }
                } else {
                    healthScanAudioStartedAt = 0L; healthScanAudioStartPosition = 0L
                }
                if (result.failure != null) activeAttempt?.timeout()
                val healthCh = shown.getOrNull(current)
                if (result.failure != null && healthCh != null && relinkSubscription(healthCh, relayStallReason())) {
                    if (playbackActive) ui.postDelayed(this, 500)
                    return
                }
                when (result.failure) {
                    PlaybackHealth.Failure.NO_PICTURE, PlaybackHealth.Failure.VIDEO_STOPPED -> {
                        val reason = if (surfaceWait != null) "The TV video surface is not ready" else relayStallReason()
                        if (activeAttempt?.canRetryDecoder() != true || !retryCompatibleDecoder(reason)) advanceNative(reason)
                    }
                    PlaybackHealth.Failure.STARTUP, PlaybackHealth.Failure.BUFFERING, PlaybackHealth.Failure.ENDED ->
                        advanceNative(relayStallReason())
                    null -> if (result.stable) {
                        streamReachedStable = true
                        recovery.reset(); authRecovery.reset(); freshCredentialProviders.clear(); refusalRetryCount = 0
                        relink.stable()
                        shown.getOrNull(current)?.let { ch ->
                            if (ch.xtream) {
                                nativeSources.getOrNull(serverIdx)?.let { rememberNativeSource(ch, it) }
                            }
                            // Single-rendition portal/StarShare streams never persist a decoder downgrade.
                            if (!ch.portal && !ch.xtream)
                                prefs.edit().putBoolean("native_compat_${ch.key}_${currentNativeProvider.name}", compatiblePlayback).apply()
                        }
                    }
                }
            }
            if (diagnosticsText != null) refreshPlaybackDetails()
            if (playerHud.alpha > 0.01f) playerHud.text = hudTelemetry()
            if (playbackActive) ui.postDelayed(this, 500)
        }
    }

    /** One same-source retry: synchronous adapters, supported AVC/AAC, lower load, software preferred.
     * The codec selector still enforces secure-decoder requirements. This does not bypass DRM.
     */
    private fun retryCompatibleDecoder(reason: String): Boolean {
        // StarShare and portal channels are single-rendition HD MPEG-TS: the "compatible" profile would
        // force a software decoder capped at 480p / 1.5 Mbps, which cannot keep up with these streams on a
        // TV box - video stutters while audio plays on. Media3's decoder fallback already tries the next
        // decoder when hardware truly fails to initialise.
        val decoderCh = shown.getOrNull(current)
        if (decoderCh != null && (decoderCh.portal || decoderCh.xtream)) return false
        if (compatiblePlayback || !expectsVideo() || nativeSources.getOrNull(serverIdx) == null ||
            startupBudget.expired(SystemClock.elapsedRealtime())) return false
        compatiblePlayback = true; decoderRetries.mark(currentNativeProvider)
        providerWindow.recover(SystemClock.elapsedRealtime())
        startupBudget.recover(SystemClock.elapsedRealtime())
        val token = ++playToken
        resolveJob?.cancel(true); releasePlayer()
        playMsg(null)
        ui.post { if (playbackActive && token == playToken && layer.visibility == View.VISIBLE) startNative() }
        return true
    }

    /** A rejected token needs fresh configuration, not a second header style carrying the same
     * credential. Refresh this provider once, inside the existing provider/whole-cycle deadlines.
     */
    private fun refreshNativeCredentials(code: Int?): Boolean {
        val ch = shown.getOrNull(current) ?: return false
        val provider = currentNativeProvider
        if (ch.sonySports) return false
        if (code == 403 && !ch.portal && !ch.xtream && orderedTwins(ch).any { it.key !in chainTried }) {
            // An untried working twin exists in Fusion / maxTV / StarShare / Sony & Sports: fail over immediately
            // instead of re-fetching an expired upstream site cookie on the same refused provider.
            recovery.skip(nativeSources.indices.filter { LiveProviders.provider(nativeSources[it]) == provider })
            return false
        }
        if (startupBudget.expired(SystemClock.elapsedRealtime()) || providerWindow.expired(SystemClock.elapsedRealtime()) ||
            !authRecovery.retry(provider, code)) return false
        freshCredentialProviders.add(provider)
        startupBudget.recover(SystemClock.elapsedRealtime()); providerWindow.recover(SystemClock.elapsedRealtime())
        val refusedSource = nativeSources.getOrNull(serverIdx)
        val previousKey = refusedSource?.let(::sourceKey)
        recovery.skip(nativeSources.indices.filter { LiveProviders.provider(nativeSources[it]) == provider })
        val token = ++playToken
        resolveJob?.cancel(true); releasePlayer()
        diagnostics.resolving(when (provider) {
            LiveProvider.JJTV -> PlaybackDiagnostics.Provider.JJTV
            LiveProvider.JIOM3U -> PlaybackDiagnostics.Provider.JIOM3U
            else -> PlaybackDiagnostics.Provider.TG
        })
        spinner.visibility = View.GONE
        infoNext.text = "${providerMode(ch)} · ${providerName(provider)}"
        infoNext.visibility = View.VISIBLE
        playMsg(null)
        resolveJob = playbackIo.submit {
            try {
                val sources = LiveMetadataRequests.fetch(provider, metaId(ch), fresh = true, v2 = ch.v2)
                runOnUiThread {
                    if (token != playToken || !playbackActive || layer.visibility != View.VISIBLE) return@runOnUiThread
                    if (sources.isEmpty()) advanceNative("The provider supplied no refreshed stream")
                    else {
                        val retained = nativeSources.withIndex().filter { LiveProviders.provider(it.value) != provider }
                        recovery.remapSources(retained.mapIndexed { index, item -> item.index to index }.toMap())
                        val first = retained.size
                        nativeSources = retained.map { it.value } + sources
                        // A refused request style is not repeated: try the provider's other
                        // documented style for the same channel before moving on.
                        val pick = if (code == 403) RequestProfileFallback.preferredIndex(sources, refusedSource) {
                            sourceKey(it) == previousKey
                        } else sources.indexOfFirst { sourceKey(it) == previousKey }.coerceAtLeast(0)
                        serverIdx = first + pick.coerceIn(0, (sources.size - 1).coerceAtLeast(0))
                        startNative()
                    }
                }
            } catch (error: Exception) {
                runOnUiThread {
                    if (token != playToken || !playbackActive || layer.visibility != View.VISIBLE) return@runOnUiThread
                    diagnostics.metadataFailed(PlaybackProblems.from(error), metadataFailureReason(provider, ch, error))
                    advanceNative(metadataFailureReason(provider, ch, error))
                }
            }
        }
        return true
    }

    /** A transient TG refusal gets two paced fresh retries. A JJTV 403 after its fresh lookup
     * moves to the other native provider instead of spending the startup budget on a repeated URL.
     * All retries stay bounded by the existing playback budget and DRM requirements.
     */
    private fun retryRefusedProvider(code: Int?): Boolean {
        if (code != 403 || !playbackActive) return false
        val ch = shown.getOrNull(current) ?: return false
        val provider = currentNativeProvider
        if (orderedTwins(ch).any { it.key !in chainTried }) {
            // An untried subscription twin exists (Fusion / maxTV / StarShare / Sony): skip backoff delays on refused site tokens.
            recovery.skip(nativeSources.indices.filter { LiveProviders.provider(nativeSources[it]) == provider })
            return false
        }
        if (FreshRefusalPolicy.shouldMoveToAlternateProvider(provider, code, provider in freshCredentialProviders)) {
            // A fresh JJTV source already failed at HTTP 403. Retrying its stale/unchanged media
            // URL delays a provider that may work; retire this JJTV turn and let native fallback run.
            recovery.skip(nativeSources.indices.filter { LiveProviders.provider(nativeSources[it]) == provider })
            return false
        }
        val delayMs = RefusalRetryBackoff.delayFor(refusalRetryCount) ?: return false
        if (layer.visibility != View.VISIBLE || startupBudget.expired(SystemClock.elapsedRealtime())) return false
        refusalRetryCount++
        val refusedSource = nativeSources.getOrNull(serverIdx)
        val token = ++playToken
        resolveJob?.cancel(true); releasePlayer()
        spinner.visibility = View.GONE
        infoNext.text = "${providerMode(ch)} · ${providerName(provider)}"
        infoNext.visibility = View.VISIBLE
        playMsg(null)
        resolveJob = playbackIo.submit {
            try { Thread.sleep(delayMs) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt(); return@submit
            }
            try {
                val sources = LiveMetadataRequests.fetch(provider, metaId(ch), fresh = true, v2 = ch.v2)
                runOnUiThread {
                    if (token != playToken || !playbackActive || layer.visibility != View.VISIBLE) return@runOnUiThread
                    if (sources.isEmpty()) advanceNative("${providerName(provider)} returned no fresh source after the refused request")
                    else {
                        // A new attempt has its own single credential refresh and provider window.
                        authRecovery.reset()
                        providerWindow.enter(SystemClock.elapsedRealtime())
                        nativeSources = sources
                        // Same rule as the credential refresh: do not replay the style that was
                        // just refused when the provider advertises another one for this channel.
                        val refusedKey = refusedSource?.let(::sourceKey)
                        serverIdx = RequestProfileFallback.preferredIndex(sources, refusedSource) {
                            refusedKey != null && sourceKey(it) == refusedKey
                        }
                        startNative()
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (token == playToken && playbackActive) {
                        diagnostics.metadataFailed(PlaybackProblems.from(e), metadataFailureReason(provider, ch, e))
                        advanceNative(metadataFailureReason(provider, ch, e))
                    }
                }
            }
        }
        return true
    }

    /**
     * Live TV taps trace the same channel across the working portals and play the first twin found,
     * before the channel's own dying site sources cost a second. Tap Nick, watch Nick.
     */
    private fun portalFirst(ch: Channel) {
        val twin = orderedTwins(ch).firstOrNull()
        if (twin != null) {
            swapShownCurrent(twin)
            beginPlay(twin, origin = ch)
            return
        }
        if (portalsSettledForFirst()) {
            // Every portal answered and none carries this channel: its own sources are the only hope.
            beginPlay(ch)
            return
        }
        // Rare first-tap case: a portal is still loading its first playlist. Bring the player up with
        // a status line and decide the moment the portals answer — bounded, then the channel itself.
        if (!portalLoaded && !portalInFlight) loadPortalChannels()
        if (stalkerAccount2() != null && !portal2Loaded && !portal2InFlight) loadPortal2Channels()
        beginPlay(ch, deferResolve = true, origin = ch)
    }

    /** Deferred twin decision: settle the portals first, then play the twin — or the channel itself. */
    private fun waitForPortalFirst(ch: Channel) {
        val gen = ++portalFirstGen
        val deadline = SystemClock.elapsedRealtime() + portalFirstWaitMs
        infoNext.text = "Finding ${ch.name.take(40)} on your portals…"
        infoNext.visibility = View.VISIBLE
        fun poll() {
            if (gen != portalFirstGen || layer.visibility != View.VISIBLE) return
            val twin = orderedTwins(ch).firstOrNull()
            if (twin != null) {
                chainTried.add(twin.key)
                swapShownCurrent(twin)
                rememberChannel(twin); bindInfo(twin)
                resolveAndStart(twin)
                return
            }
            if (portalsSettledForFirst() || SystemClock.elapsedRealtime() >= deadline) {
                chainTried.add(ch.key)
                resolveAndStart(ch)
                return
            }
            ui.postDelayed({ poll() }, 250)
        }
        poll()
    }

    /** Same channel, every working subscription: portals first, then StarShare, Sony & Sports, JioTV, and Live TV. */
    private fun orderedTwins(ch: Channel): List<Channel> {
        val pools = when {
            ch.portal && ch.portalId == 1 -> listOf(allPortal, allXtream, allSonySports, allJio, all)
            ch.portal -> listOf(allPortal2, allXtream, allSonySports, allJio, all)
            ch.xtream -> listOf(allPortal2, allPortal, allSonySports, allJio, all)
            ch.sonySports -> listOf(allPortal2, allPortal, allXtream, allJio, all)
            ch.jio -> listOf(allPortal2, allPortal, allXtream, allSonySports, all)
            else -> listOf(allPortal2, allPortal, allXtream, allSonySports, allJio)
        }
        return PortalFallback.twinIndices(ch.name, pools.map { pool -> pool.map { it.name } })
            .map { (pool, item) -> pools[pool][item] }
            .filter { it.key != ch.key }
    }

    /** maxTV and Fusion decide the deferred tap; StarShare twins join opportunistically, never waited on. */
    private fun portalsSettledForFirst(): Boolean {
        val maxSettled = PortalFallback.portalSettled(true, allPortal.isNotEmpty(), portalInFlight, portalLoaded, portalRetried)
        val fusionSettled = PortalFallback.portalSettled(
            stalkerAccount2() != null, allPortal2.isNotEmpty(), portal2InFlight, portal2Loaded, portal2Retried
        )
        return maxSettled && fusionSettled
    }

    /** The zap list stays; this slot becomes the working twin. */
    private fun swapShownCurrent(found: Channel) {
        val mutable = shown.toMutableList()
        if (current in mutable.indices) mutable[current] = found else {
            mutable.add(found)
            current = mutable.lastIndex
        }
        shown = mutable
    }

    /**
     * Next working subscription for the same channel: a tune is not over while an untried twin — or
     * the tune's original site channel — remains. Lists are matched fresh every time, so a portal that
     * finished loading mid-tune still joins; the tried-set only grows, so the chain terminates.
     */
    private fun advancePlayChain(failed: Channel): Boolean {
        chainTried.add(failed.key)
        val next = orderedTwins(failed).firstOrNull { it.key !in chainTried }
            ?: tuneOrigin?.takeIf { it.key !in chainTried }
            ?: return false
        chainTried.add(next.key)
        swapShownCurrent(next)
        bindInfo(next)
        recovery.reset(); authRecovery.reset(); freshCredentialProviders.clear(); decoderRetries.clear()
        refusalRetryCount = 0
        relink.reset(); subscriptionPlayed = false
        tunePortal = null; ui.removeCallbacks(portalWatchdog)
        compatiblePlayback = providerOrder(next).firstOrNull()?.let { savedCompatibility(next, it) } ?: false
        val nextSourceLabel = when {
            next.xtream -> "StarShare"
            next.portal -> portalName(next.portalId)
            next.sonySports -> "Sports"
            next.jio -> "JioTV"
            next.m3u -> "IPTV"
            else -> "backup source"
        }
        activeSwitchNotice = "Switching ${next.name} to $nextSourceLabel…"
        applyTuningIndicator()
        diagnostics.metadataStatus("Auto-fallback -> $nextSourceLabel (${next.key})")
        // A new subscription means a new tuning budget; the provider window stays clear the way a
        // portal tune leaves it, since portals are not site providers.
        startupBudget.start(SystemClock.elapsedRealtime())
        providerWindow.clear()
        resolveAndStart(next)
        return true
    }

    /** Bounded recovery in ExoPlayer: current servers, another native source, one refresh, then an error. */
    private fun advanceNative(reason: String) {
        val ch = shown.getOrNull(current) ?: return
        startupBudget.recover(SystemClock.elapsedRealtime())
        providerWindow.recover(SystemClock.elapsedRealtime())
        releasePlayer()
        if (startupBudget.expired(SystemClock.elapsedRealtime())) {
            if (!advancePlayChain(ch)) fail("No playable picture within 60 seconds. Hold OK to retry.")
            return
        }
        when (val action = recovery.failed(serverIdx, nativeSources.size, canLoadMore = nextNativeProvider < nativeProviders.size)) {
            is PlaybackRecovery.Action.Source -> {
                serverIdx = action.index
                val provider = LiveProviders.provider(nativeSources[serverIdx])
                if (provider != currentNativeProvider) enterNativeProvider(ch, provider)
                playMsg(null)
                val token = playToken
                ui.post { if (token == playToken && layer.visibility == View.VISIBLE) startNative() }
            }
            is PlaybackRecovery.Action.MoreSources -> loadMoreNative(ch, action.fresh || nativePassFresh, reason)
            PlaybackRecovery.Action.Refresh -> {
                // StarShare and Sony/Sports deterministic stream URLs do not rotate on single-channel TG refresh;
                // once primary + sibling feeds have all been tried, jump straight to cross-subscription failover.
                if (ch.xtream || ch.sonySports) {
                    if (!advancePlayChain(ch)) fail("$reason. Hold OK to reload or choose another channel.")
                } else if (ch.portal || ch.m3u) {
                    if (ch.m3u && ch.tvg.isNotBlank()) TgServers.invalidate(ch.tvg)
                    resolveAndStart(ch, fresh = true)
                } else {
                    if (orderedTwins(ch).any { it.key !in chainTried } && advancePlayChain(ch)) return
                    if (ch.jio) TgServers.invalidateJio() else TgServers.invalidate(ch.id, ch.v2)
                    resolveAndStart(ch, fresh = true)
                }
            }
            PlaybackRecovery.Action.Unavailable -> {
                if (!advancePlayChain(ch)) fail("$reason. Hold OK to reload or choose another channel.")
            }
        }
    }

    /** Left cycles native sources; SOURCE also opens this exact, directly selectable server list. */
    private fun switchServer() {
        if (drmProbeRunning) return
        if (nativeSources.size < 2) { reloadStream(); return }
        selectNativeServer((serverIdx + 1) % nativeSources.size)
    }

    private fun selectNativeServer(index: Int) {
        val ch = shown.getOrNull(current) ?: return
        if (drmProbeRunning || index !in nativeSources.indices) return
        sourceMenu?.dismiss()
        if (index == serverIdx) return
        playToken++; resolveJob?.cancel(true); recovery.reset()
        beginNativeSession(ch)
        releasePlayer()
        serverIdx = index
        enterNativeProvider(ch, LiveProviders.provider(nativeSources[serverIdx]))
        playMsg(null)
        startNative()
    }

    /** Manual reload really bypasses cached signed URLs and re-reads the site's current player configuration. */
    private fun reloadStream() {
        if (drmProbeRunning) { showPlaybackDetails(); return }
        val ch = shown.getOrNull(current) ?: return
        recovery.reset(); beginNativeSession(ch)
        chainTried.add(ch.key)
        if (!ch.xtream && !ch.portal && !ch.m3u && !ch.sonySports) TgServers.invalidate(ch.id, ch.v2)
        if (ch.m3u && ch.tvg.isNotBlank()) TgServers.invalidate(ch.tvg)
        resolveAndStart(ch, fresh = true)
    }

    private fun showNativeSourceMenu() {
        val ch = shown.getOrNull(current) ?: return
        if (sourceMenu?.isShowing == true) return
        val choices = ArrayList<Pair<String, () -> Unit>>()
        if (!ch.xtream && !ch.portal && !ch.m3u && !ch.sonySports) {
            choices.add("Automatic native source" to { selectNativeProvider(null) })
            choices.add("Channel playback status / report" to { showChannelHealthReport() })
            choices.add("Check all live and 24/7 channels on this device" to { startChannelHealthScan() })
        }
        nativeSources.forEachIndexed { index, source ->
            val provider = if (ch.sonySports || XtreamClient.isXtreamStream(source)) source.label else providerName(LiveProviders.provider(source))
            val type = source.type.uppercase()
            val selected = if (index == serverIdx) "Now playing · " else ""
            choices.add("${selected}Server ${index + 1} · $provider · $type" to { selectNativeServer(index) })
        }
        if (ch.xtream) {
            choices.add("StarShare account & server…" to { showStarShareDialog() })
        } else if (ch.sonySports) {
            choices.add("Reload SonyLIV & Sports feeds…" to { loadSonySportsChannels(force = true) })
        } else if (!ch.portal && !ch.m3u) {
            if (!ch.v2) choices.add("${if (requestedProvider(ch) == LiveProvider.JJTV) "Selected · " else ""}Use ${LiveProviders.displayName(LiveProvider.JJTV)} only (native)" to { selectNativeProvider(LiveProvider.JJTV) })
            choices.add("${if (requestedProvider(ch) == LiveProvider.TG) "Selected · " else ""}Use TG TV only (native)" to { selectNativeProvider(LiveProvider.TG) })
        }
        choices.add((if (prefs.getBoolean("native_force_tv", false)) "TV compatibility: return to automatic detection" else "TV compatibility: force TV mode (generic boxes)") to {
            prefs.edit().putBoolean("native_force_tv", !prefs.getBoolean("native_force_tv", false)).apply()
            selectNativeProvider(requestedNativeProvider?.takeIf { it.first == ch.key }?.second)
        })
        if (player != null) {
            choices.add("Screen ratio · ${channelAspectLabel()}" to { cycleChannelAspect() })
            choices.add("Audio track · ${currentAudioLabel()}" to { showAudioMenu() })
            choices.add("Picture quality · ${picture?.modeLabel() ?: "Auto"}" to { showPictureMenu() })
        }
        choices.add("Playback details" to { showPlaybackDetails() })
        val dialog = AlertDialog.Builder(this).setTitle("Native stream source")
            .setItems(choices.map { it.first }.toTypedArray()) { _, index -> choices[index].second() }
            .setNegativeButton("Close", null).create()
        sourceMenu = dialog
        dialog.setOnDismissListener { if (sourceMenu === dialog) sourceMenu = null }
        dialog.show()
    }

    private fun formatAudioTrackLabel(format: Format, fallbackIndex: Int): String {
        val rawLang = format.language?.trim().orEmpty()
        val langLower = rawLang.lowercase(Locale.ROOT)
        val langName = when {
            rawLang.isBlank() || langLower == "und" -> ""
            langLower == "hi" || langLower == "hin" || langLower == "ind" || langLower.startsWith("hi-") || langLower.startsWith("hi_") -> "Hindi"
            langLower == "ta" || langLower == "tam" || langLower.startsWith("ta-") -> "Tamil"
            langLower == "te" || langLower == "tel" || langLower.startsWith("te-") -> "Telugu"
            langLower == "en" || langLower == "eng" || langLower.startsWith("en-") -> "English"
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
            1 -> "Mono"
            2 -> "Stereo"
            6 -> "5.1"
            8 -> "7.1"
            else -> if (format.channelCount > 0) "${format.channelCount}ch" else ""
        }
        val codec = NativePlaybackPolicy.audioCodecLabel(format.sampleMimeType.orEmpty())
        val kbps = if (format.bitrate > 0) "${format.bitrate / 1000} kbps" else ""
        val details = listOf(codec, channels, kbps).filter { it.isNotBlank() }.joinToString(" · ")
        return if (details.isNotBlank()) "$primary  ·  $details" else primary
    }

    private fun currentAudioLabel(): String {
        val owner = player ?: return "Auto"
        val groups = owner.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        var trackCounter = 0
        for (group in groups) {
            for (i in 0 until group.length) {
                if (group.isTrackSelected(i)) {
                    return formatAudioTrackLabel(group.getTrackFormat(i), trackCounter).substringBefore("  ·  ")
                }
                trackCounter++
            }
        }
        return if (prefs.getString("preferred_audio_lang", "hi") == "en") "Auto (English)" else "Auto (Hindi)"
    }

    private fun showAudioMenu() {
        val owner = player ?: run {
            Toast.makeText(this, "Wait a moment for the stream to connect first.", Toast.LENGTH_SHORT).show()
            return
        }
        val audioGroups = owner.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        val hasSubtitles = owner.currentTracks.groups.any { it.type == C.TRACK_TYPE_TEXT }
        val items = ArrayList<Pair<String, () -> Unit>>()
        items += "${if (spatialAudio.enabled) "✓  " else ""}Dolby Atmos Spatial Audio: ${if (spatialAudio.enabled) "ON" else "OFF"}" to {
            spatialAudio.enabled = !spatialAudio.enabled
            if (::infoAtmosAction.isInitialized) {
                infoAtmosAction.text = if (spatialAudio.enabled) "ATMOS: ON" else "ATMOS: OFF"
            }
            if (::infoCard.isInitialized && infoCard.alpha > 0.1f) showInfo()
            Toast.makeText(this, spatialAudio.statusLabel(player), Toast.LENGTH_SHORT).show()
        }
        var counter = 0
        var supportedRows = 0
        for (group in audioGroups) {
            for (i in 0 until group.length) {
                val fmt = group.getTrackFormat(i)
                if (!group.isTrackSupported(i)) {
                    // A track the device cannot decode is still information: it names the missing
                    // codec instead of leaving a silent menu.
                    val codecName = NativePlaybackPolicy.audioCodecLabel(fmt.sampleMimeType.orEmpty())
                        .ifBlank { "this audio format" }
                    items += "⚠  ${formatAudioTrackLabel(fmt, counter)}  ·  Unsupported" to {
                        Toast.makeText(this, "No decoder on this device for $codecName.", Toast.LENGTH_LONG).show()
                    }
                    counter++
                    continue
                }
                supportedRows++
                val selected = group.isTrackSelected(i)
                val label = "${if (selected) "✓  " else ""}${formatAudioTrackLabel(fmt, counter)}"
                val mediaGroup = group.mediaTrackGroup
                val trackIdx = i
                items += label to {
                    if (player === owner) {
                        val langCode = fmt.language?.trim()?.lowercase(Locale.ROOT).orEmpty()
                        val trackDisplay = formatAudioTrackLabel(fmt, trackIdx).substringBefore("  ·  ")
                        val chosenPref = when {
                            langCode.startsWith("hi") || trackDisplay.contains("hindi", true) -> "hi"
                            langCode.startsWith("en") || trackDisplay.contains("english", true) -> "en"
                            langCode.isNotBlank() && langCode != "und" -> langCode
                            else -> trackDisplay.lowercase(Locale.ROOT)
                        }
                        prefs.edit().putString("preferred_audio_lang", chosenPref).apply()
                        val paramsBuilder = owner.trackSelectionParameters.buildUpon()
                            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                            .addOverride(TrackSelectionOverride(mediaGroup, listOf(trackIdx)))
                        when (chosenPref) {
                            "hi" -> paramsBuilder.setPreferredAudioLanguages("hi", "hin", "hi-IN")
                            "en" -> paramsBuilder.setPreferredAudioLanguages("en", "eng")
                            else -> if (langCode.isNotBlank() && langCode != "und") paramsBuilder.setPreferredAudioLanguage(langCode)
                        }
                        owner.trackSelectionParameters = paramsBuilder.build()
                        if (::infoCard.isInitialized && infoCard.alpha > 0.1f) showInfo()
                        Toast.makeText(this, "Audio: $trackDisplay", Toast.LENGTH_SHORT).show()
                    }
                }
                counter++
            }
        }
        val prefLang = prefs.getString("preferred_audio_lang", "hi").orEmpty().ifBlank { "hi" }
        items += "${if (items.isEmpty() && prefLang == "hi") "✓  " else ""}Auto — Prefer Hindi audio" to {
            prefs.edit().putString("preferred_audio_lang", "hi").apply()
            if (player === owner) {
                owner.trackSelectionParameters = owner.trackSelectionParameters.buildUpon()
                    .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                    .setPreferredAudioLanguages("hi", "hin")
                    .build()
                Toast.makeText(this, "Default audio set to Hindi", Toast.LENGTH_SHORT).show()
            }
        }
        items += "${if (items.isEmpty() && prefLang == "en") "✓  " else ""}Auto — Prefer English audio" to {
            prefs.edit().putString("preferred_audio_lang", "en").apply()
            if (player === owner) {
                owner.trackSelectionParameters = owner.trackSelectionParameters.buildUpon()
                    .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                    .setPreferredAudioLanguages("en", "eng")
                    .build()
                Toast.makeText(this, "Default audio set to English", Toast.LENGTH_SHORT).show()
            }
        }
        val hasHindiTrack = audioGroups.any { g -> (0 until g.length).any { isHindiAudioFormat(g.getTrackFormat(it)) } }
        val hasTamilOnly = !hasHindiTrack && audioGroups.any { g -> (0 until g.length).any { isTamilAudioFormat(g.getTrackFormat(it)) } }
        if ((audioGroups.isEmpty() || supportedRows == 0 || hasTamilOnly) && nativeSources.size > 1) {
            val hint = if (hasTamilOnly) "Try next source for Hindi audio (SRV ${serverIdx + 1}/${nativeSources.size})…"
                else "Try next source (server ${serverIdx + 1} of ${nativeSources.size})…"
            items += hint to {
                selectNativeServer((serverIdx + 1) % nativeSources.size)
            }
        }
        val activeCh = shown.getOrNull(current)
        val hindiTwin = if (hasTamilOnly && activeCh != null) {
            orderedTwins(activeCh).firstOrNull { !it.key.equals(activeCh.key) }
        } else null
        if (hindiTwin != null && activeCh != null) {
            items += "Switch to ${providerMode(hindiTwin)} feed for Hindi audio…" to {
                swapShownCurrent(hindiTwin)
                chainTried.add(activeCh.key)
                bindInfo(hindiTwin)
                recovery.reset()
                resolveAndStart(hindiTwin)
            }
        }
        if (hasSubtitles) {
            items += "Subtitles / Captions…" to {
                if (player === owner) {
                    TrackSelectionDialogBuilder(this, "Subtitles", owner, C.TRACK_TYPE_TEXT)
                        .setShowDisableOption(true)
                        .build()
                        .show()
                }
            }
        }
        sourceMenu?.dismiss()
        val title = when {
            audioGroups.isEmpty() -> "Audio — this source carries no audio track"
            supportedRows == 0 -> "Audio tracks · none supported on this device"
            else -> "Audio tracks · ${currentAudioLabel()}"
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(items.map { it.first }.toTypedArray()) { _, idx -> items[idx].second() }
            .setNegativeButton("Close", null)
            .create()
        sourceMenu = dialog
        dialog.setOnDismissListener { if (sourceMenu === dialog) sourceMenu = null }
        dialog.show()
    }

    /** Channels fit cleanly to the screen ratio by default (never over-cropping 576p/4:3 feeds); viewer can cycle Fit / Zoom / Fill. */
    private fun channelAspectMode(): Int {
        val key = "aspect_mode_${shown.getOrNull(current)?.key}"
        if (prefs.contains(key)) return prefs.getInt(key, 0).coerceIn(0, 2)
        val legacyKey = "aspect_zoom_${shown.getOrNull(current)?.key}"
        return if (prefs.contains(legacyKey) && prefs.getBoolean(legacyKey, false)) 1 else 0
    }

    private fun channelAspectLabel(): String = when (channelAspectMode()) {
        1 -> "Zoom (crop)"
        2 -> "Fill (stretch)"
        else -> "Fit (exact ratio)"
    }

    private fun channelAspectShortLabel(): String = when (channelAspectMode()) {
        1 -> "ZOOM"
        2 -> "FILL"
        else -> "FIT"
    }

    private fun updateMuteActionLabel() {
        if (::infoMuteAction.isInitialized) {
            infoMuteAction.text = if (playerMuted) "UNMUTE" else "MUTE"
            infoMuteAction.contentDescription = if (playerMuted) "Unmute live playback" else "Mute live playback"
        }
    }

    private fun cycleChannelAspect() {
        val ch = shown.getOrNull(current) ?: return
        val next = (channelAspectMode() + 1) % 3
        prefs.edit().putInt("aspect_mode_${ch.key}", next).apply()
        applyChannelAspect()
        Toast.makeText(this, "Screen: ${channelAspectLabel()}", Toast.LENGTH_SHORT).show()
    }

    private fun applyChannelAspect() {
        pv.resizeMode = when (channelAspectMode()) {
            1 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            2 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        if (::infoAspectAction.isInitialized) {
            infoAspectAction.text = channelAspectShortLabel()
            infoAspectAction.contentDescription = "Screen ratio: ${channelAspectLabel()}"
        }
    }

    private fun showPictureMenu() {
        val controller = picture ?: return
        val ch = shown.getOrNull(current) ?: return
        val offered = controller.choices().take(24)
        val dvEnabled = NativePlaybackPolicy.isDolbyVisionEnabled(this)
        val dvSupported = NativePlaybackPolicy.supportsDolbyVision()
        val labels = listOf(
            "Auto — adaptive quality",
            "Stable — hold quality, step down only when needed",
            "${if (dvEnabled) "✓  " else ""}Dolby Vision HDR: ${if (dvEnabled) "ON" else "OFF"}"
        ) + offered.map { it.label }
        sourceMenu?.dismiss()
        val dialog = AlertDialog.Builder(this).setTitle("Picture quality · ${controller.modeLabel()}")
            .setItems(labels.toTypedArray()) { _, index ->
                if (picture !== controller || shown.getOrNull(current)?.key != ch.key) return@setItems
                if (index == 0) {
                    prefs.edit().remove("q_${ch.key}").putBoolean("stable_picture_${ch.key}", false).apply()
                    val cap = if (television || lowEnd) 720 else 1080
                    trackSel?.let { selector -> selector.setParameters(selector.buildUponParameters().setMaxVideoSize(cap * 16 / 9, cap)) }
                    controller.automatic(cap)
                } else if (index == 2) {
                    val nextDv = !dvEnabled
                    NativePlaybackPolicy.setDolbyVisionEnabled(this, nextDv)
                    NativePlaybackPolicy.applyWindowHdrMode(this, nextDv)
                    DolbyVisionEngine.applyToPlayerView(this, pv)
                    trackSel?.let { selector ->
                        val b = selector.buildUponParameters()
                        if (nextDv) {
                            b.setPreferredVideoMimeTypes(MimeTypes.VIDEO_DOLBY_VISION, MimeTypes.VIDEO_H265, MimeTypes.VIDEO_H264)
                        } else {
                            b.setPreferredVideoMimeTypes(MimeTypes.VIDEO_H265, MimeTypes.VIDEO_H264)
                        }
                        selector.setParameters(b)
                    }
                    if (::infoCard.isInitialized && infoCard.alpha > 0.1f) showInfo()
                    val msg = if (nextDv) {
                        DolbyVisionEngine.statusDescription(this, player?.videoFormat)
                    } else "Dolby Vision HDR disabled"
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                } else {
                    prefs.edit().putBoolean("stable_picture_${ch.key}", true).apply()
                    if (index == 1) controller.stable() else offered.getOrNull(index - 3)?.let(controller::select)
                }
            }.setNegativeButton("Close", null)
            .setNeutralButton("Screen: ${channelAspectLabel()}") { _, _ ->
                if (shown.getOrNull(current)?.key != ch.key) return@setNeutralButton
                cycleChannelAspect()
            }.create()
        sourceMenu = dialog
        dialog.setOnDismissListener { if (sourceMenu === dialog) sourceMenu = null }
        dialog.show()
    }

    private fun selectNativeProvider(provider: LiveProvider?) {
        if (layer.visibility != View.VISIBLE) return
        val ch = shown.getOrNull(current) ?: return
        if (drmProbeRunning) { showPlaybackDetails(); return }
        if (ch.v2 && provider == LiveProvider.JJTV) return
        requestedNativeProvider = provider?.let { ch.key to it }
        recovery.reset(); beginNativeSession(ch)
        resolveAndStart(ch, fresh = true)
    }

    private fun playbackDetailsText(): String = buildString {
        // The previous run's note travels with this report, so a TV can hand it over without a dialog.
        exitNote?.let { append("PREVIOUS RUN STOPPED BY ITSELF\n$it\n\n") }
        append("Site browser engine: ${SiteBrowserGate.summary()}\n")
        if (safeMode) append("Safe mode: on for this run (entrance, previews, prefetch and browser engine off)\n")
        append("${AppBuildInfo.label(this@MainActivity)}\nPlayback baseline: 4.9.18 native requests\nAndroid ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT}\n")
        append("${Build.MANUFACTURER.take(40)} ${Build.MODEL.take(48)} · ${Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown ABI"}\n")
        append("App process: ${if (android.os.Process.is64Bit()) "64-bit" else "32-bit"}\n")
        append("Device UTC: ${java.time.Instant.ofEpochMilli(System.currentTimeMillis())}\n")
        append("Engine: native Media3 / SurfaceView. WebView and Gecko are not used here.\n")
        append("TV reported codec-limit fallback: $television (unsupported DRM remains rejected)\n")
        shown.getOrNull(current)?.let { append("Channel ID: ${it.id.take(32)}${if (it.v2) " (V2)" else ""}\n") }
        picture?.let { append("\n${it.details()}\n") }
        append("\n${diagnostics.report()}\n\n$drmProbeStatus\n")
        append("\nCheck DRM stops playback and tests only this device's local ClearKey service. It does not test a real channel or prove decoded video.")
    }

    private fun refreshPlaybackDetails() { diagnosticsText?.text = playbackDetailsText() }

    private fun showPlaybackDetails() {
        if (diagnosticsDialog?.isShowing == true) { refreshPlaybackDetails(); return }
        val text = TextView(this).apply {
            text = playbackDetailsText(); textSize = 14f; setTextColor(Color.WHITE)
            typeface = Typeface.MONOSPACE
            setPadding((18 * dp).toInt(), (10 * dp).toInt(), (18 * dp).toInt(), (10 * dp).toInt())
        }
        val scroll = ScrollView(this).apply { addView(text); isFocusable = true }
        val holder = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(scroll, LinearLayout.LayoutParams(-1, (resources.displayMetrics.heightPixels * 0.45f).toInt()))
            addView(Button(this@MainActivity).apply {
                this.text = "Copy redacted report"
                setOnClickListener {
                    (getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                        .setPrimaryClip(android.content.ClipData.newPlainText("STREAMR playback details", playbackDetailsText()))
                    Toast.makeText(this@MainActivity, "Report copied — no URLs or keys", Toast.LENGTH_SHORT).show()
                }
            }, LinearLayout.LayoutParams(-1, -2))
            // The only manual trigger: the automatic check already runs at launch, throttled.
            addView(Button(this@MainActivity).apply {
                this.text = "Check for updates"
                setOnClickListener {
                    Toast.makeText(this@MainActivity, "Checking GitHub for a newer build…", Toast.LENGTH_SHORT).show()
                    checkForUpdates(interactive = true)
                }
            }, LinearLayout.LayoutParams(-1, -2))
        }
        val dialog = AlertDialog.Builder(this).setTitle("Native playback details")
            .setView(holder).setNegativeButton("Close", null).setPositiveButton("Retry", null)
            .setNeutralButton("Check DRM", null).create()
        diagnosticsText = text; diagnosticsDialog = dialog
        dialog.setOnDismissListener { if (diagnosticsDialog === dialog) { diagnosticsDialog = null; diagnosticsText = null } }
        dialog.setOnShowListener {
            dialog.window?.setLayout((resources.displayMetrics.widthPixels * 0.9f).toInt(), -2)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (!drmProbeRunning) { dialog.dismiss(); reloadStream() }
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { runNativeDrmCheck() }
        }
        dialog.show()
    }

    /** Explicit user action. No website requests, no real channel credentials, no extra session during playback. */
    private fun runNativeDrmCheck() {
        if (drmProbeRunning) return
        endNativeSession(); playToken++; resolveJob?.cancel(true); releasePlayer(); stopPreview()
        spinner.visibility = View.GONE
        val token = playToken
        drmProbeRunning = true
        drmProbeStatus = "ClearKey self-test RUNNING: checking the Android DRM service locally…"
        playMsg("Playback stopped for the local DRM check. MENU / OK shows details.")
        refreshPlaybackDetails()
        val timeout = Runnable {
            if (drmProbeRunning) {
                drmProbeStatus = "ClearKey self-test has not returned after 10 seconds. A local platform call may be stuck; this is not a network test. Restart the app/TV before retrying if it stays blocked."
                refreshPlaybackDetails()
                if (token == playToken && layer.visibility == View.VISIBLE) playMsg(drmProbeStatus)
            }
        }
        ui.postDelayed(timeout, 10_000)
        drmProbeIo.submit {
            val result = NativeClearKeyProbe.run()
            runOnUiThread {
                ui.removeCallbacks(timeout)
                if (isDestroyed) return@runOnUiThread
                drmProbeRunning = false; drmProbeStatus = result.describe()
                refreshPlaybackDetails()
                if (token == playToken && layer.visibility == View.VISIBLE)
                    playMsg("$drmProbeStatus\nPress OK / MENU for details; hold OK to retry.")
            }
        }
    }

    private fun loadChannelPlaybackResults() {
        channelPlaybackResults.clear()
        try {
            val root = JSONObject(prefs.getString("channel_playback_scan", "{}") ?: "{}")
            healthScanComplete = root.optBoolean("complete", false)
            val records = root.optJSONArray("results") ?: JSONArray()
            for (i in 0 until records.length()) {
                val item = records.optJSONObject(i) ?: continue
                val outcome = runCatching { ChannelPlaybackOutcome.valueOf(item.optString("outcome")) }
                    .getOrDefault(ChannelPlaybackOutcome.NOT_CHECKED)
                val id = item.optString("id")
                val name = item.optString("name")
                val key = item.optString("key").ifBlank { id }
                if (id.isBlank() || name.isBlank() || key.isBlank()) continue
                channelPlaybackResults[key] = ChannelPlaybackResult(
                    key, id.take(48), name.take(100), item.optString("category").take(80),
                    item.optBoolean("alwaysOn", false), outcome, item.optLong("checkedAt"),
                    ChannelPlaybackScan.safeFinding(item.optString("finding")),
                    item.optString("provider").take(24), item.optInt("server").coerceIn(0, 100)
                )
            }
        } catch (_: Exception) {
            channelPlaybackResults.clear(); healthScanComplete = false
        }
    }

    private fun persistChannelPlaybackResults() {
        val snapshot = channelPlaybackResults.values.toList()
        val complete = healthScanComplete
        submit(io) {
            runCatching {
                val items = JSONArray()
                snapshot.forEach { record ->
                    items.put(JSONObject().put("key", record.key).put("id", record.id).put("name", record.name)
                        .put("category", record.category).put("alwaysOn", record.alwaysOn)
                        .put("outcome", record.outcome.name).put("checkedAt", record.checkedAt)
                        .put("finding", ChannelPlaybackScan.safeFinding(record.finding))
                        .put("provider", record.provider.take(24)).put("server", record.server.coerceIn(0, 100)))
                }
                prefs.edit().putString("channel_playback_scan", JSONObject()
                    .put("complete", complete).put("results", items).toString()).apply()
            }
        }
    }

    private fun recordChannelPlayback(
        channel: Channel, outcome: ChannelPlaybackOutcome, finding: String,
        provider: String = "", server: Int = 0
    ) {
        val safe = ChannelPlaybackScan.safeFinding(finding)
        channelPlaybackResults[channel.key] = ChannelPlaybackResult(
            channel.key, channel.id.take(48), channel.name.take(100), channel.category.take(80), channel.v2,
            outcome, System.currentTimeMillis(), safe, provider.take(24), server.coerceIn(0, 100)
        )
        persistChannelPlaybackResults()
        // Never rebuild RecyclerView shelves while live video is playing (triggers main-thread frame drops).
        if (layer.visibility != View.VISIBLE || healthScanActive) refreshHealthBadges()
    }

    private fun refreshHealthBadges() {
        if (!::rowsView.isInitialized) return
        inner.values.forEach { it.notifyDataSetChanged() }
        if (::searchResults.isInitialized) searchAdapter.notifyDataSetChanged()
    }

    private fun startChannelHealthScan() {
        if (healthScanActive) { showChannelHealthReport(); return }
        if (!v1CatalogLoaded || !v2CatalogLoaded || all.isEmpty()) {
            loadChannels()
            Toast.makeText(this, "Live and 24/7 channel lists are still loading. Try the scan again in a moment.", Toast.LENGTH_LONG).show()
            return
        }
        val channels = (all + allV2).distinctBy { it.key }
        if (channels.isEmpty()) {
            Toast.makeText(this, "Channel lists have not loaded yet. Try again shortly.", Toast.LENGTH_LONG).show()
            return
        }
        val worstMinutes = (channels.size * ChannelPlaybackScan.CHANNEL_DEADLINE_MS / 60_000.0).toInt() + 1
        AlertDialog.Builder(this).setTitle("Check all channels on this device")
            .setMessage("This stops the current stream and tunes through all ${channels.size} live and 24/7 channels using the normal protected player. A channel is WORKING only after a real first video frame (or advancing radio audio). No-frame timeouts are marked inconclusive. Worst case is about $worstMinutes minutes; press Back during the scan to stop.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Start scan") { _, _ -> beginChannelHealthScan(channels) }
            .show()
    }

    private fun beginChannelHealthScan(channels: List<Channel>) {
        healthScanOriginalShown = shown
        healthScanOriginalCurrentKey = shown.getOrNull(current)?.key
        healthScanOriginalShownCat = shownCat
        healthScanChannels = channels
        healthScanIndex = 0
        healthScanActive = true
        healthScanComplete = false
        channelPlaybackResults.clear()
        channels.forEach { channel ->
            channelPlaybackResults[channel.key] = ChannelPlaybackResult(
                channel.key, channel.id.take(48), channel.name.take(100), channel.category.take(80), channel.v2,
                ChannelPlaybackOutcome.NOT_CHECKED
            )
        }
        persistChannelPlaybackResults(); refreshHealthBadges()
        shown = healthScanChannels; shownCat = "All-channel playback check"
        sourceMenu?.dismiss()
        play(0)
    }

    private fun onHealthScanTimeout() {
        if (!healthScanActive) return
        val channel = healthScanChannels.getOrNull(healthScanIndex) ?: return
        val detail = "No first frame within ${ChannelPlaybackScan.CHANNEL_DEADLINE_MS / 1000} seconds; ${diagnostics.summary()}"
        recordChannelPlayback(channel, ChannelPlaybackOutcome.NO_FRAME, detail, providerName(currentNativeProvider), serverIdx + 1)
        ui.removeCallbacks(healthScanAdvance)
        advanceHealthScan()
    }

    private fun advanceHealthScan() {
        if (!healthScanActive) return
        ui.removeCallbacks(healthScanTimeout); ui.removeCallbacks(healthScanAdvance)
        playToken++; resolveJob?.cancel(true); endNativeSession(); releasePlayer()
        nativeSources = emptyList(); spinner.visibility = View.GONE
        healthScanIndex++
        if (healthScanIndex >= healthScanChannels.size) {
            finishChannelHealthScan(completed = true, showReport = true)
        } else {
            play(healthScanIndex)
        }
    }

    private fun restoreHealthScanSelection() {
        shown = healthScanOriginalShown.ifEmpty { if (tab == 1) allV2 else all }
        shownCat = healthScanOriginalShownCat
        current = shown.indexOfFirst { it.key == healthScanOriginalCurrentKey }.takeIf { it >= 0 }
            ?: if (shown.isEmpty()) -1 else 0
        healthScanChannels = emptyList(); healthScanIndex = -1
        healthScanOriginalShown = emptyList(); healthScanOriginalCurrentKey = null; healthScanOriginalShownCat = ""
    }

    private fun finishChannelHealthScan(completed: Boolean, showReport: Boolean) {
        if (!healthScanActive) return
        ui.removeCallbacks(healthScanTimeout); ui.removeCallbacks(healthScanAdvance)
        healthScanActive = false; healthScanComplete = completed
        persistChannelPlaybackResults(); refreshHealthBadges()
        restoreHealthScanSelection()
        closePlayer()
        if (showReport) showChannelHealthReport()
    }

    private fun abortChannelHealthScanForLifecycle() {
        if (!healthScanActive) return
        ui.removeCallbacks(healthScanTimeout); ui.removeCallbacks(healthScanAdvance)
        healthScanActive = false; healthScanComplete = false
        persistChannelPlaybackResults(); restoreHealthScanSelection()
    }

    private fun showChannelHealthReport() {
        val results = channelPlaybackResults.values.toList()
        if (results.isEmpty()) {
            Toast.makeText(this, "No channel playback checks yet. Open a live channel or run Check all channels.", Toast.LENGTH_LONG).show()
            return
        }
        val currentIndex = if (healthScanActive) healthScanIndex else -1
        val text = TextView(this).apply {
            this.text = ChannelPlaybackScan.report(results, healthScanComplete, healthScanActive, currentIndex)
            textSize = 13f; setTextColor(Color.WHITE); typeface = Typeface.MONOSPACE
            setPadding((18 * dp).toInt(), (10 * dp).toInt(), (18 * dp).toInt(), (10 * dp).toInt())
        }
        val scroll = ScrollView(this).apply { addView(text); isFocusable = true }
        val dialog = AlertDialog.Builder(this).setTitle("Channel playback status")
            .setView(scroll).setNegativeButton("Close", null)
            .setNeutralButton("Copy report", null)
            .setPositiveButton(if (healthScanActive) "Stop scan" else "Check all") { _, _ ->
                if (healthScanActive) finishChannelHealthScan(completed = false, showReport = true)
                else startChannelHealthScan()
            }.create()
        dialog.setOnShowListener {
            dialog.window?.setLayout((resources.displayMetrics.widthPixels * 0.92f).toInt(),
                (resources.displayMetrics.heightPixels * 0.82f).toInt())
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                (getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                    .setPrimaryClip(android.content.ClipData.newPlainText("STREAMR channel playback status", text.text))
                Toast.makeText(this, "Report copied — no stream URLs or keys", Toast.LENGTH_SHORT).show()
            }
        }
        dialog.show()
    }

    private fun fail(message: String) {
        val failed = shown.getOrNull(current)
        if (!healthScanActive && failed != null && pageFallbackFor != failed.key && failed.page != null) {
            // A Live TV Sony tile refused its native sources. Stop any active player/job/spinner cleanly
            // before showing the fallback notice so the player never freezes with a lingering spinner.
            recordChannelPlayback(failed, ChannelPlaybackOutcome.FAILED, "$message · no native source available",
                providerName(currentNativeProvider), serverIdx + 1)
            activeSwitchNotice = null
            endNativeSession(); playToken++; resolveJob?.cancel(true); releasePlayer(); spinner.visibility = View.GONE
            playOnSourcePage(failed, failed.page)
            return
        }
        if (healthScanActive) {
            healthScanChannels.getOrNull(healthScanIndex)?.let { channel ->
                recordChannelPlayback(channel, ChannelPlaybackOutcome.FAILED, "$message · ${diagnostics.summary()}",
                    providerName(currentNativeProvider), serverIdx + 1)
            }
            ui.removeCallbacks(healthScanTimeout); ui.removeCallbacks(healthScanAdvance)
            ui.post(healthScanAdvance)
            return
        }
        shown.getOrNull(current)?.let { channel ->
            recordChannelPlayback(channel, ChannelPlaybackOutcome.FAILED, "$message · ${diagnostics.summary()}",
                providerName(currentNativeProvider), serverIdx + 1)
        }
        activeSwitchNotice = null
        endNativeSession(); playToken++; resolveJob?.cancel(true); releasePlayer(); spinner.visibility = View.GONE
        playMsg("$message\n${diagnostics.summary()}\nSTREAMR $appVersion · Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT} · ${Build.MODEL.take(48)}\nMENU: choose JJTV / TG · OK: details · Hold OK: retry")
        ui.removeCallbacks(hideInfo); hideInfo.run()
    }

    /**
     * What a channel with no native source now says.
     *
     * This used to hand the viewer to the site's own player inside the app, in the bundled browser. That engine
     * is removed - on a television it is a stripped Chromium that takes the process down - so a channel the
     * native resolver cannot open says so instead of opening a page.
     */
    private fun playOnSourcePage(ch: Channel, url: String? = null) {
        pageFallbackFor = ch.key
        playMsg("${ch.name} has no native source right now.\nNothing was opened in a browser: this build plays native streams only.\nMENU: another channel · OK: details")
    }

    private fun releasePlayer() {
        runCatching { NativePlaybackPolicy.applyWindowHdrMode(this, false) }
        runCatching { spatialAudio.detach() }
        surfaceWait?.let { (holder, callback) -> runCatching { holder.removeCallback(callback) } }; surfaceWait = null
        playbackHealth = null; activeAttempt = null
        val old = player; player = null; trackSel = null
        pv.player = null
        picture?.let { controller -> old?.removeAnalyticsListener(controller); old?.removeListener(controller) }; picture = null
        runCatching { old?.release() }
    }
    private fun closePlayer() {
        runCatching { sourceMenu?.dismiss() }; runCatching { diagnosticsDialog?.dismiss() }
        activeSwitchNotice = null
        endNativeSession(); playToken++; resolveJob?.cancel(true); playMsg(null); playerSession = false
        releasePlayer(); nativeSources = emptyList(); ui.removeCallbacks(hideInfo); resetGuide(); resetProgrammeGuide()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); layer.keepScreenOn = false
        if (BuildConfig.MOBILE) {
            runCatching { requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
        }
        layer.animate().cancel(); layer.visibility = View.GONE; home.visibility = View.VISIBLE
        findViewById<AuroraView>(R.id.aurora)?.animate = false
        ImmersiveUi.show(window)
        home.post { if (layer.visibility != View.VISIBLE && !searchShown) {
            if (lastRowsFocus?.takeIf { it.isAttachedToWindow }?.requestFocus() != true) rowsView.requestFocus()
        } }
        if (channelsTab) { val sel = heroTile; refreshRowsKeepFocus(); setHero(sel, immediate = true); scheduleHeroRotation() }
        // A release found mid-playback waited for the shelf; offer it now that the video is gone.
        pendingUpdate?.let { release ->
            pendingUpdate = null
            updateFlixBadge()
            ui.post { if (!isFinishing && !isDestroyed && !playbackActive) promptUpdate(release) }
        }
    }

    private fun shortOk() {
        if (!playbackActive) { showPlaybackDetails(); return }
        if (!playerActionFocused()) {
            showInfo()
            infoGuideAction.requestFocus()
            return
        }
        if (nativeSources.size > 1 && infoCard.alpha > 0.5f) switchServer() else showInfo()
    }

    private fun playerActionFocused(): Boolean = ::infoGuideAction.isInitialized &&
        listOf(infoGuideAction, infoSourceAction, infoAudioAction, infoAtmosAction, infoQualityAction, infoMuteAction, infoAspectAction, infoRetryAction).any { it.isFocused && it.isShown }

    override fun onUserInteraction() { super.onUserInteraction(); launchInteraction = true }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (e.action == KeyEvent.ACTION_DOWN) launchInteraction = true
        // The failure screen is built by hand; the shelf's key handling must not run against views that were
        // never created. Back or D-pad still reaches the buttons inside it.
        if (crashScreen) return super.dispatchKeyEvent(e)
        if (intro.visibility == View.VISIBLE) { if (e.action == KeyEvent.ACTION_DOWN) intro.skip(); return true }
        if (searchShown) return searchKey(e) || super.dispatchKeyEvent(e)
        // The rail's version chip is hidden on a television, which left the update check with no manual
        // route at all. MENU on the home screen asks GitHub now instead of waiting for the next launch.
        if (layer.visibility != View.VISIBLE && e.action == KeyEvent.ACTION_DOWN && e.keyCode == KeyEvent.KEYCODE_MENU) {
            Toast.makeText(this, "Checking GitHub for a newer STREAMR build…", Toast.LENGTH_SHORT).show()
            checkForUpdates(interactive = true)
            return true
        }
        if (layer.visibility == View.VISIBLE && healthScanActive && e.action == KeyEvent.ACTION_DOWN) {
            when (e.keyCode) {
                KeyEvent.KEYCODE_BACK -> { finishChannelHealthScan(completed = false, showReport = true); return true }
                KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO -> { showChannelHealthReport(); return true }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_CHANNEL_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> return true
            }
        }
        if (layer.visibility == View.VISIBLE && programmeGuideShown) return programmeGuideKey(e) || super.dispatchKeyEvent(e)
        if (layer.visibility == View.VISIBLE && guideShown) return guideKey(e) || super.dispatchKeyEvent(e)
        if (layer.visibility == View.VISIBLE && PlayerRemoteKeyPolicy.delegateToFocusedAction(
                e.keyCode, playerActionFocused(),
                firstActionFocused = ::infoGuideAction.isInitialized && infoGuideAction.isFocused,
                lastActionFocused = ::infoRetryAction.isInitialized && infoRetryAction.isFocused
            )) {
            if (e.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || e.keyCode == KeyEvent.KEYCODE_ENTER) {
                if (e.action == KeyEvent.ACTION_DOWN) {
                    if (e.repeatCount == 0) okLong = false
                    else if (e.repeatCount >= 8 && !okLong) { okLong = true; reloadStream(); return true }
                }
                if (okLong) return true
            }
            return super.dispatchKeyEvent(e)
        }
        if (layer.visibility == View.VISIBLE && (e.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || e.keyCode == KeyEvent.KEYCODE_ENTER)) {
            // OK on a visible control activates it; otherwise reveal/focus player actions. Hold OK refreshes streams.
            if (e.action == KeyEvent.ACTION_DOWN) {
                if (e.repeatCount == 0) okLong = false
                else if (e.repeatCount == 8 && !okLong) { okLong = true; reloadStream() }
            } else if (e.action == KeyEvent.ACTION_UP && !okLong) shortOk()
            return true
        }
        // Back always closes the player session, even while the first stream is still resolving or the
        // surface is not attached yet. Otherwise the key fell through to the activity and left the app.
        if (e.action == KeyEvent.ACTION_DOWN && e.keyCode == KeyEvent.KEYCODE_BACK &&
            (layer.visibility == View.VISIBLE || playerSession)) { closePlayer(); return true }
        if (layer.visibility == View.VISIBLE && e.action == KeyEvent.ACTION_DOWN) when (e.keyCode) {
            KeyEvent.KEYCODE_DPAD_RIGHT -> { openGuide(); return true }
            KeyEvent.KEYCODE_GUIDE -> { showProgrammeGuide(); return true }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> { play(current - 1); return true }
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> { play(current + 1); return true }
            KeyEvent.KEYCODE_MENU -> { showNativeSourceMenu(); return true }
            KeyEvent.KEYCODE_MEDIA_AUDIO_TRACK -> { showAudioMenu(); return true }
            KeyEvent.KEYCODE_INFO -> { showPlaybackDetails(); return true }
            KeyEvent.KEYCODE_DPAD_LEFT -> { switchServer(); return true }
        }
        // Back walks up, it does not leave: a lower row returns to the top of its section, and a section
        // other than Live TV returns to Live TV. The app only closes from Live TV itself.
        if (layer.visibility != View.VISIBLE && e.action == KeyEvent.ACTION_DOWN && e.keyCode == KeyEvent.KEYCODE_BACK) {
            val f = currentFocus
            if (f != null && isInside(f, rowsView)) {
                val pos = rowsView.findContainingItemView(f)?.let { rowsView.getChildAdapterPosition(it) } ?: -1
                if (pos > 0) { rowsView.scrollToPosition(0); rowsView.post { focusRowAt(0) }; return true }
                if (tab != 0) { switchTab(0); return true }
            }
        }
        if (layer.visibility != View.VISIBLE && e.action == KeyEvent.ACTION_DOWN) {
            when (e.keyCode) {
                KeyEvent.KEYCODE_SEARCH -> { openSearch(); return true }
                KeyEvent.KEYCODE_VOICE_ASSIST, KeyEvent.KEYCODE_ASSIST -> { launchVoiceSearch(); return true }
            }
        }
        if (layer.visibility != View.VISIBLE && e.action == KeyEvent.ACTION_DOWN && e.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
            val f = currentFocus
            if (f != null && isInside(f, rowsView)) {
                val next = FocusFinder.getInstance().findNextFocus(window.decorView as ViewGroup, f, View.FOCUS_DOWN)
                if (next == null || !isInside(next, rowsView)) {
                    val rowView = rowsView.findContainingItemView(f)
                    val pos = rowView?.let { rowsView.getChildAdapterPosition(it) } ?: -1
                    if (pos >= 0 && pos + 1 < rows.size) {
                        rowsView.scrollToPosition(pos + 1)
                        rowsView.post { focusRowAt(pos + 1) }
                    }
                    return true   // never jump to another tab or the top bar
                }
            }
        }
        if (layer.visibility != View.VISIBLE && e.action == KeyEvent.ACTION_DOWN) {
            val focus = currentFocus
            val sideNav = findViewById<View>(R.id.lumaSideNav)
            if (focus != null && sideNav != null && sideNav.visibility == View.VISIBLE && isInside(focus, sideNav)) {
                val idx = lumaSidebarEntries.indexOfFirst { it.row === focus }
                when (e.keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        if (idx > 0) lumaSidebarEntries[idx - 1].row.requestFocus()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (idx in 0 until lumaSidebarEntries.lastIndex) lumaSidebarEntries[idx + 1].row.requestFocus()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT -> return true
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        val heroBtn = findViewById<View>(R.id.heroMedia)
                        if (!heroCollapsed && heroBtn != null && heroBtn.visibility == View.VISIBLE && heroBtn.isFocusable) {
                            heroBtn.requestFocus()
                        } else {
                            backToShelf()
                        }
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                        focus.performClick()
                        return true
                    }
                }
            }
            val topOverlay = findViewById<View>(R.id.lumaHeroTopOverlay)
            if (focus != null && topOverlay != null && topOverlay.visibility == View.VISIBLE && isInside(focus, topOverlay)) {
                val pIdx = lumaTopPills.indexOfFirst { it.view === focus }
                when (e.keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        if (pIdx > 0) lumaTopPills[pIdx - 1].view.requestFocus()
                        else if (lumaSideNavVisible()) focusLumaSidebar()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        if (pIdx in 0 until lumaTopPills.lastIndex) lumaTopPills[pIdx + 1].view.requestFocus()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        val heroBtn = findViewById<View>(R.id.heroMedia)
                        if (!heroCollapsed && heroBtn != null && heroBtn.visibility == View.VISIBLE && heroBtn.isFocusable) {
                            heroBtn.requestFocus()
                        } else {
                            backToShelf()
                        }
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_UP -> return true
                }
            }
            val heroAreaView = findViewById<View>(R.id.heroArea)
            if (focus != null && heroAreaView != null && heroAreaView.visibility == View.VISIBLE && isInside(focus, heroAreaView) && !BuildConfig.MOBILE) {
                val muteBtn = findViewById<View>(R.id.heroMuteBtn)?.takeIf { it.visibility == View.VISIBLE && it.isFocusable }
                if (focus === muteBtn) {
                    when (e.keyCode) {
                        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_RIGHT -> return true
                        KeyEvent.KEYCODE_DPAD_LEFT -> {
                            val fallback = findViewById<View>(R.id.heroTrailerBtn)?.takeIf { it.visibility == View.VISIBLE }
                                ?: findViewById<View>(R.id.heroMyListBtn)?.takeIf { it.visibility == View.VISIBLE }
                                ?: findViewById<View>(R.id.heroMedia)
                            fallback?.requestFocus()
                            return true
                        }
                        KeyEvent.KEYCODE_DPAD_DOWN -> {
                            val activeKey = titleIdentity((heroTile as? Tile.Mv)?.m)
                            val activeIdx = heroCarouselItems.indexOfFirst { titleIdentity(it) == activeKey }.coerceAtLeast(0)
                            val target = heroCarouselCards.getOrNull(activeIdx)?.takeIf { it.visibility == View.VISIBLE && findViewById<View>(R.id.heroCarouselStrip)?.visibility == View.VISIBLE }
                                ?: findViewById<View>(R.id.heroMedia)
                            target?.requestFocus()
                            return true
                        }
                    }
                } else {
                    val actionRow = visibleHeroActionRow()
                    val aIdx = actionRow.indexOfFirst { it === focus }
                    if (aIdx >= 0) {
                        when (e.keyCode) {
                            KeyEvent.KEYCODE_DPAD_LEFT -> {
                                if (aIdx > 0) actionRow[aIdx - 1].requestFocus()
                                else if (lumaSideNavVisible()) focusLumaSidebar()
                                return true
                            }
                            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                                if (aIdx < actionRow.lastIndex) actionRow[aIdx + 1].requestFocus()
                                return true
                            }
                            KeyEvent.KEYCODE_DPAD_UP -> {
                                if (muteBtn != null) muteBtn.requestFocus()
                                else if (lumaTopPills.isNotEmpty()) {
                                    (lumaTopPills.firstOrNull { it.tabId == tab }?.view ?: lumaTopPills.first().view).requestFocus()
                                }
                                return true
                            }
                            KeyEvent.KEYCODE_DPAD_DOWN -> {
                                backToShelf()
                                return true
                            }
                        }
                    }
                }
            }
            if (focus != null && lumaSideNavVisible() && e.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                val heroBtn = findViewById<View>(R.id.heroMedia)
                val flixChip0 = findViewById<ViewGroup>(R.id.flixChips)?.takeIf { it.childCount > 0 }?.getChildAt(0)
                val heroChip0 = heroChips.takeIf { it.visibility == View.VISIBLE && it.childCount > 0 }?.getChildAt(0)
                if (focus === heroBtn || focus === flixChip0 || focus === heroChip0) {
                    if (focusLumaSidebar()) return true
                }
            }
            val inRail = focus != null && (focus === searchBtn || segs.any { it === focus })
            // The bar is walkable again: Live TV → JioTV → Movies → Series → search, one slot per press,
            // and OK opens whichever section has focus. Before this, RIGHT was sent straight back down to
            // the shelf and LEFT was swallowed whole, so the only tab a remote could stand on was the
            // active one and JioTV/Movies/Series could not be opened at all.
            if (inRail) when (e.keyCode) {
                KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_LEFT -> {
                    val right = e.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
                    val slot = if (focus === searchBtn) TopBarWalk.searchSlot(segs.size) else segs.indexOfFirst { it === focus }
                    when (val target = TopBarWalk.step(slot, segs.size, right)) {
                        TopBarWalk.searchSlot(segs.size) -> searchBtn.requestFocus()
                        TopBarWalk.OFF -> if (right) backToShelf()   // nothing to the left of Live TV
                        else -> segs[target].requestFocus()
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP -> if (focus === segLive) return true
                KeyEvent.KEYCODE_DPAD_DOWN -> if (focus === searchBtn) { backToShelf(); return true }
            }
            if (focus != null && isInside(focus, rowsView)) {
                val rowView = rowsView.findContainingItemView(focus)
                val rowIndex = rowView?.let { rowsView.getChildAdapterPosition(it) } ?: -1
                val rowList = rowView?.findViewById<RecyclerView>(R.id.rowList)
                val card = rowList?.findContainingItemView(focus)
                if (e.keyCode == KeyEvent.KEYCODE_DPAD_LEFT && card != null && rowList.getChildAdapterPosition(card) == 0) {
                    if (lumaSideNavVisible()) focusLumaSidebar()
                    else if (findViewById<View>(R.id.navRail)?.visibility == View.VISIBLE) segs[posOf(tab)].requestFocus()
                    return true
                }
                if (e.keyCode == KeyEvent.KEYCODE_DPAD_UP && rowIndex == 0) {
                    val heroBtn = findViewById<View>(R.id.heroMedia)
                    if (!heroCollapsed && heroChips.visibility == View.VISIBLE && heroChips.childCount > 0) heroChips.getChildAt(0).requestFocus()
                    else if (!heroCollapsed && heroBtn != null && heroBtn.visibility == View.VISIBLE && heroBtn.isFocusable) heroBtn.requestFocus()
                    else if (lumaTopPills.isNotEmpty()) (lumaTopPills.firstOrNull { it.tabId == tab }?.view ?: lumaTopPills.first().view).requestFocus()
                    else if (lumaSideNavVisible()) focusLumaSidebar()
                    else segs[posOf(tab)].requestFocus()
                    return true
                }
            }
            if (focus != null && isInside(focus, heroChips) && e.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                rowsView.requestFocus(); return true
            }
        }
        return super.dispatchKeyEvent(e)
    }
    /** Downloads a changed community feed off-main; only refreshes the visible V1 guide after a new file lands. */
    private fun refreshProgrammeFeed() {
        submit(io) {
            val changed = ExternalEpg.refreshIfDue(applicationContext)
            if (changed) ui.post {
                val ch = if (layer.visibility == View.VISIBLE) shown.getOrNull(current) else (heroTile as? Tile.Ch)?.c
                if (ch != null && !ch.v2) {
                    Epg.invalidate(ch.id)
                    fetchGuide(ch) { g ->
                        if (layer.visibility == View.VISIBLE && shown.getOrNull(current)?.key == ch.key) fillInfoGuide(g)
                        if ((heroTile as? Tile.Ch)?.c?.key == ch.key) applyHeroGuide(g)
                    }
                }
            }
        }
    }

    /** While the app is open, quietly refreshes channel lists and checks the guide feed on its own cadence. */
    private val autoRefresh = object : Runnable {
        override fun run() {
            runCatching {
                if (layer.visibility != View.VISIBLE && !searchShown && System.currentTimeMillis() - lastRefresh > 4 * 60_000L) loadChannels()
                TgServers.refreshSite()
                refreshProgrammeFeed()
            }.onFailure { CrashLog.record(this@MainActivity, it, "auto refresh") }
            ui.postDelayed(this, 5 * 60_000L)
        }
    }
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (crashScreen || !::rowsView.isInitialized) return
        runCatching { layoutHero() }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && ::layer.isInitialized) {
            if (layer.visibility == View.VISIBLE) ImmersiveUi.hide(window) else ImmersiveUi.show(window)
        }
    }

    override fun onSearchRequested(): Boolean {
        if (layer.visibility != View.VISIBLE && intro.visibility != View.VISIBLE) {
            launchVoiceSearch()
            return true
        }
        return super.onSearchRequested()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingSearchIntent(intent)
    }

    private fun handleIncomingSearchIntent(intent: Intent?) {
        if (intent == null || crashScreen || !::rowsView.isInitialized) return
        val action = intent.action ?: return
        if (action == Intent.ACTION_SEARCH || action == Intent.ACTION_VOICE_COMMAND ||
            action == "com.google.android.gms.actions.SEARCH_ACTION"
        ) {
            val q = intent.getStringExtra(android.app.SearchManager.QUERY)?.trim().orEmpty()
            if (q.isNotEmpty()) {
                applyVoiceSearchQuery(q)
            } else if (action == Intent.ACTION_VOICE_COMMAND) {
                launchVoiceSearch()
            } else {
                openSearch()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (!BuildConfig.MOBILE && !crashScreen && castReceiver == null) {
            runCatching {
                castReceiver = CastReceiver(this) { command, _ ->
                    runOnUiThread { onCastCommand(command) }
                }.also { it.start() }
            }
        }
        if (crashScreen) return
        // Everything the start does - the update check, the guide feed, a channel refresh - is optional.
        // A throw in any of it must cost that feature, never the process.
        runCatching { startRun() }.onFailure { CrashLog.record(this, it, "onStart") }
    }

    private fun startRun() {
        // A television can sit on this screen for days. A check that only ran at launch would never see a
        // build published in between, so the check is repeated while the app is in front.
        ui.removeCallbacks(updateTicker); ui.postDelayed(updateTicker, UPDATE_TICK_MS)
        checkForUpdates(interactive = false, force = true)
        refreshProgrammeFeed()
        ui.removeCallbacks(autoRefresh); ui.postDelayed(autoRefresh, 5 * 60_000L)
        loadRecommendationsIfNeeded()
        if (vodTab && ::rowsView.isInitialized && rows.isNotEmpty()) refreshRowsKeepFocus()
        if (System.currentTimeMillis() - lastRefresh > 3 * 60_000L) loadChannels()
    }
    override fun onStop() {
        runCatching { castReceiver?.stop() }
        castReceiver = null
        if (crashScreen) { super.onStop(); return }
        ui.removeCallbacks(heroRotate)
        abortChannelHealthScanForLifecycle()
        sourceMenu?.dismiss(); diagnosticsDialog?.dismiss()
        super.onStop(); ui.removeCallbacks(autoRefresh); stopPreview(); window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); endNativeSession(); playToken++; resolveJob?.cancel(true); releasePlayer(); nativeSources = emptyList(); layer.visibility = View.GONE; home.visibility = View.VISIBLE; ImmersiveUi.show(window); layer.keepScreenOn = false; resetGuide(); resetProgrammeGuide()
        if (searchShown) hideSearch(false)
    }

    override fun onPause() {
        ui.removeCallbacks(updateTicker)
        if (crashScreen) { super.onPause(); return }
        ui.removeCallbacks(heroRotate)
        // Release trailer WebView / preview ExoPlayer and poster bitmap cache BEFORE MoviePlayerActivity allocates its player on 2 GB TVs.
        if (::heroPreview.isInitialized) stopPreview(destroyWebView = true)
        if (lowEnd || NativePlaybackPolicy.isConstrainedTv(this)) {
            runCatching { imageLoader.memoryCache?.clear() }
        }
        // Reaching pause means the system did not kill this run; the next start can rely on it.
        CrashLog.endSession(this)
        super.onPause()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_RUNNING_LOW) {
            runCatching { imageLoader.memoryCache?.clear() }
            if (::heroPreview.isInitialized) stopPreview(destroyWebView = true)
        }
    }

    override fun onDestroy() {
        VodDownloads.removeListener(vodDownloadListener)
        if (::intro.isInitialized) runCatching { intro.skip() }
        ui.removeCallbacksAndMessages(null); resolveJob?.cancel(true); previewJob?.cancel(true)
        updateNetworkCallback?.let { callback ->
            (getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)?.unregisterNetworkCallback(callback)
        }
        updateNetworkCallback = null
        sourceMenu?.dismiss(); sourceMenu = null
        diagnosticsDialog?.dismiss(); diagnosticsDialog = null; diagnosticsText = null
        xtreamDialog?.dismiss(); xtreamDialog = null
        portalDialog?.dismiss(); portalDialog = null
        playbackIo.shutdownNow(); io.shutdownNow(); portalIo.shutdownNow(); drmProbeIo.shutdownNow(); previewIo.shutdownNow()
        super.onDestroy()
    }

    // ---------- search ----------
    private fun buildKeys() {
        val col = findViewById<View>(R.id.searchInputColumn).layoutParams.width
        val m = (2 * dp).toInt()
        val kw = ((col - 12 * m) / 6).coerceAtLeast((26 * dp).toInt())
        val available = resources.displayMetrics.heightPixels - ((if (compact) 126 else 172) * dp).toInt()
        val kh = ((available - 14 * m) / 7).coerceIn((22 * dp).toInt(), (44 * dp).toInt())
        for (r in listOf("ABCDEF", "GHIJKL", "MNOPQR", "STUVWX", "YZ0123", "456789")) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (ch in r) row.addView(keyView(ch.toString(), kw, kh, m) { typeChar(ch.lowercaseChar()) })
            searchKeys.addView(row)
        }
        val wide = 2 * (kw + 2 * m) - 2 * m
        val last = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        last.addView(keyView("Space", wide, kh, m) { typeChar(' ') })
        last.addView(keyView("Delete", wide, kh, m) { backspace() })
        last.addView(keyView("Clear", wide, kh, m) { searchBuf.setLength(0); renderQuery(); updateResults() })
        searchKeys.addView(last)
    }
    private fun keyView(label: String, w: Int, h: Int, m: Int, onClick: () -> Unit) = TextView(this).apply {
        text = label; gravity = Gravity.CENTER; textSize = if (compact) 12f else 15f; typeface = fSemi; setTextColor(Accent.DIM)
        isFocusable = true; isClickable = true
        background = GlassKit.pill(dp, 14f, rest = 0.08f)
        layoutParams = LinearLayout.LayoutParams(w, h).apply { setMargins(m, m, m, m) }
        setOnFocusChangeListener { v, f -> setTextColor(if (f) Accent.TEXT else Accent.DIM); focusAnim(v, f, Accent.VIOLET) }
        setOnClickListener { onClick() }
    }
    private fun typeChar(c: Char) { if (searchBuf.length < 40) { searchBuf.append(c); renderQuery(); updateResults() } }
    private fun backspace() { if (searchBuf.isNotEmpty()) { searchBuf.setLength(searchBuf.length - 1); renderQuery(); updateResults() } }
    private fun renderQuery() {
        if (searchBuf.isEmpty()) { searchQuery.text = "Type to search"; searchQuery.setTextColor(Accent.FAINT) }
        else { searchQuery.text = "$searchBuf|"; searchQuery.setTextColor(Accent.TEXT) }
    }
    private fun runSearch(q: String): List<Channel> {
        val toks = q.lowercase().split(' ').filter { it.isNotBlank() }
        if (toks.isEmpty()) return emptyList()
        fun score(c: Channel): Int {
            val n = c.name.lowercase()
            return when { n.startsWith(toks[0]) -> 0; n.contains(" " + toks[0]) -> 1; else -> 2 }
        }
        fun filterPool(src: List<Channel>): List<Channel> =
            src.filter { c -> val hay = (c.name + " " + c.category).lowercase(); toks.all { hay.contains(it) } }
                .sortedWith(compareBy({ score(it) }, { it.v2 }, { it.name.lowercase() })).take(120)
        if (tab == 9) {
            val primary = filterPool(visibleXtreamChannels())
            return if (primary.isNotEmpty()) primary else filterPool(allXtream)
        }
        return filterPool(all + allV2 + allJio + allSonySports + allZee5 + allPortal + allPortal2 + allPlaylist + visibleXtreamChannels())
    }
    private var movieResults = listOf<Tile>(); private var movieSearchToken = 0; private var movieSearching = false
    private var searchScope = SearchScope.CHANNELS   // what the search looks in, from SearchScope.of(tab)
    private val movieRow = Row("Results", emptyList())
    private val movieSearchAdapter by lazy { TileAdapter(movieRow) }
    private val movieSearchList by lazy {
        RecyclerView(this).apply {
            layoutManager = SnapLayoutManager(this@MainActivity, RecyclerView.HORIZONTAL)
            adapter = movieSearchAdapter; itemAnimator = null; overScrollMode = View.OVER_SCROLL_NEVER
            clipChildren = false; clipToPadding = false; visibility = View.GONE
            setPadding((4 * dp).toInt(), (10 * dp).toInt(), (80 * dp).toInt(), (16 * dp).toInt())
            val parent = searchResults.parent as ViewGroup
            parent.addView(this, parent.indexOfChild(searchResults), LinearLayout.LayoutParams(-1, -2))
        }
    }
    private val movieSearchRunnable = Runnable {
        val q = searchBuf.toString().trim(); val tok = ++movieSearchToken
        VodIoPool.workers.execute {
            val r = try {
                when (searchScope) {
                    SearchScope.STARSHARE_VOD -> {
                        val qToks = q.lowercase().split(' ').filter { it.isNotBlank() }
                        val sourceRows = if (xtreamMode == 2) xtreamSeriesRows + xtreamVodRows else xtreamVodRows + xtreamSeriesRows
                        sourceRows.flatMap { it.tiles }.filterIsInstance<Tile.Mv>().map { it.m }
                            .filter { m ->
                                val hay = "${m.name} ${m.genres.joinToString(" ")}".lowercase()
                                qToks.all { hay.contains(it) }
                            }
                            .distinctBy { it.imdb }
                            .take(60)
                    }
                    SearchScope.OG -> {
                        val ogHits = ElfuraClient.searchCatalog(q, Movies.diskDir)
                        val tmdbHits = Movies.search(q, null)
                        (ogHits + tmdbHits).filter { it.poster.isNotEmpty() }.distinctBy { it.imdb }.take(40)
                    }
                    SearchScope.SERIES -> Movies.search(q, "series").filter { it.type == "series" && it.poster.isNotEmpty() }.distinctBy { it.imdb }.take(40)
                    else -> Movies.search(q, "movie").filter { it.type == "movie" && it.poster.isNotEmpty() }.distinctBy { it.imdb }.take(40)
                }
            } catch (_: Exception) { emptyList() }
            runOnUiThread {
                if (tok != movieSearchToken || !searchShown) return@runOnUiThread
                movieSearching = false
                movieResults = r.map { Tile.Mv(it) }; movieRow.tiles = movieResults
                movieSearchAdapter.notifyDataSetChanged(); movieSearchList.scrollToPosition(0)
                movieSearchList.visibility = if (movieResults.isEmpty()) View.GONE else View.VISIBLE
                renderCounts(q)
            }
        }
    }
    private fun renderCounts(q: String) {
        val m = movieResults.size
        val vod = SearchScope.isVod(searchScope)
        val kind = when (searchScope) {
            SearchScope.SERIES -> "series"
            SearchScope.OG -> "OG catalogue"
            SearchScope.STARSHARE_VOD -> if (xtreamMode == 2) "StarShare series" else "StarShare movies"
            else -> "movies"
        }
        searchCount.text = when {
            vod && q.isEmpty() -> "Search $kind"
            vod && (searchScope == SearchScope.OG || searchScope == SearchScope.STARSHARE_VOD) -> "$m " + (if (m == 1) "title" else "titles")
            vod -> "$m " + (if (searchScope == SearchScope.SERIES) "series" else if (m == 1) "movie" else "movies")
            q.isEmpty() -> if (tab == 9) "Search ${allXtream.size} StarShare channels" else "Search ${all.size + allV2.size} channels"
            else -> "${results.size} channel" + (if (results.size == 1) "" else "s")
        }
        searchEmpty.text = when {
            q.isEmpty() -> when (searchScope) {
                SearchScope.MOVIES -> "Type a movie name, like Inception or Dangal."
                SearchScope.SERIES -> "Type a series name, like Friends or Money Heist."
                SearchScope.OG -> "Type a movie, series or anime name, like Dune, Severance or One Piece."
                SearchScope.STARSHARE_VOD -> "Type a StarShare movie or series title."
                else -> if (tab == 9) "Type a StarShare channel name, like Star Sports, Sky Sports or Sony."
                else "Type a channel name, like Star Sports or Sony."
            }
            vod && m == 0 -> if (movieSearching) "Searching for \"$q\"…" else "Nothing matches \"$q\"."
            !vod && results.isEmpty() -> "Nothing matches \"$q\"."
            else -> ""
        }
        searchEmpty.visibility = if (searchEmpty.text.isEmpty()) View.GONE else View.VISIBLE
    }
    private fun updateResults() {
        val q0 = searchBuf.toString().trim()
        ui.removeCallbacks(movieSearchRunnable); movieSearchToken++
        movieResults = emptyList(); movieRow.tiles = movieResults; movieSearchAdapter.notifyDataSetChanged()
        movieSearchList.visibility = View.GONE
        val vod = SearchScope.isVod(searchScope)
        movieSearching = vod && q0.length >= 2
        if (movieSearching) ui.postDelayed(movieSearchRunnable, 350)
        val q = q0
        searchResults.visibility = if (vod) View.GONE else View.VISIBLE
        results = if (q.isEmpty() || vod) emptyList() else runSearch(q)
        searchAdapter.notifyDataSetChanged(); searchResults.scrollToPosition(0)
        renderCounts(q)
    }
    // ---------- in-app update ----------

    /**
     * The published release is a rolling GitHub tag; the app compares its `versionCode` and the SHA-256
     * of the file it last installed. A push that publishes a new build therefore reaches an installed
     * app on its own, and a tap on "Update" installs it over this one.
     */
    private companion object {
        const val UPDATE_TICK_MS = 2 * 60_000L
    }

    private fun checkForUpdates(interactive: Boolean, force: Boolean = false) {
        // The update check runs on the main thread at launch and every minute after. Whatever it meets -
        // a missing permission, a truncated response, a bad JSON field - the shelf must still be there.
        try {
            checkForUpdatesNow(interactive, force)
        } catch (t: Throwable) {
            updateChecking = false
            CrashLog.record(this, t, "update check")
        }
    }

    private fun checkForUpdatesNow(interactive: Boolean, force: Boolean = false) {
        if (updateChecking || updateDownloading) return
        val code = Updater.installedCode(this)
        val last = prefs.getLong("update_checked_at", 0L)
        val since = System.currentTimeMillis() - last
        // A build that was installed after the last check has never been asked about, so its first launch
        // always asks: the throttle exists to spare GitHub, never to hide a release from a fresh install.
        val fresh = prefs.getLong("update_checked_code", -1L) != code
        // A network callback may fire for every network on a TV that sits behind a flapping router, so even
        // a forced check keeps a floor; the launch check and the menu remain the deliberate asks.
        if (!interactive && !fresh &&
            (if (force) since < UpdateConfig.BUILD_GRACE_MS else since < UpdateConfig.CHECK_INTERVAL_MS)) return
        updateChecking = true
        submit(io) {
            var reachable = true
            val release = try { Updater.check(this) } catch (_: Exception) { reachable = false; null }
            runOnUiThread {
                updateChecking = false
                // Only a check that actually reached GitHub counts against the interval; a failed one is
                // retried on the next launch instead of being silenced for twenty minutes.
                if (reachable || release != null) {
                    prefs.edit().putLong("update_checked_at", System.currentTimeMillis())
                        .putLong("update_checked_code", code).apply()
                }
                if (release != null) {
                    // A modal over playing video is how an update gets installed mid-match: silent
                    // checks hold their release for the shelf, while an asked-for check answers now.
                    if (UpdateManifest.defersToShelf(interactive, playbackActive)) pendingUpdate = release
                    else { pendingUpdate = null; promptUpdate(release) }
                    updateFlixBadge()
                }
                else if (interactive) {
                    Toast.makeText(this, if (reachable) "STREAMR $appVersion is the latest published build." else
                        "Couldn't reach the update service. Check the connection and try again.", Toast.LENGTH_LONG).show()
                } else if (!reachable) {
                    // A silent failure is how a published build reaches nobody: the TV has no log to read, so
                    // say it out loud, at most once a day, and keep the next launch trying.
                    val since = System.currentTimeMillis() - prefs.getLong("update_failure_notified_at", 0L)
                    if (since > 24 * 60 * 60 * 1000L) {
                        prefs.edit().putLong("update_failure_notified_at", System.currentTimeMillis()).apply()
                        Toast.makeText(this, "Couldn't check GitHub for an update. Open the version chip or " +
                            "restart when the connection settles.", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    /**
     * A TV is often switched on before the router is back, so an installed app otherwise waits for its next
     * launch to hear about a release published while it was offline. This asks again the moment a network
     * appears: a push from GitHub still reaches the TV with no reinstall and no manual check.
     */
    private fun watchNetworkForUpdates() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        if (updateNetworkCallback != null) return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                runOnUiThread { if (!isFinishing && !isDestroyed) checkForUpdates(interactive = false, force = true) }
            }
        }
        try {
            cm.registerNetworkCallback(NetworkRequest.Builder().build(), callback)
            updateNetworkCallback = callback
        } catch (_: Exception) { /* older TV firmware may refuse the request; the launch check still runs */ }
    }

    /**
     * Offers what the previous run wrote down before it died, once per distinct note, with a Copy button:
     * a TV has no log the user can reach, so the app has to hand it over itself.
     */
    /** The previous run's note, kept for this run so it can be read without a dialog. */
    private var exitNote: String? = null

    /**
     * A modal over a television that is still starting up was itself the freeze, so a TV is told in one line
     * and the full note is kept for Playback details, where it can be copied like any other report. A phone
     * still gets the dialog, after the app has settled.
     */
    private fun offerExitReport() {
        val note = runCatching { CrashLog.report(this) }.getOrNull() ?: return
        if (isFinishing || isDestroyed) return
        exitNote = note.take(6_000)
        if (television || safeMode) {
            Toast.makeText(this, "The previous run stopped by itself. Playback details → Copy report has it.", Toast.LENGTH_LONG).show()
            // Keep the note in exitNote for Playback details, but acknowledge on disk so the next launch
            // is not trapped in safeMode forever.
            CrashLog.acknowledge(this, note)
            return
        }
        val body = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 12f; typeface = Typeface.MONOSPACE
            setPadding(36, 24, 36, 24); text = exitNote
        }
        runCatching {
            AlertDialog.Builder(this)
                .setTitle("The previous run stopped by itself")
                .setView(ScrollView(this).apply { addView(body) })
                .setPositiveButton("Copy report") { _, _ ->
                    (getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                        .setPrimaryClip(android.content.ClipData.newPlainText("STREAMR exit report", note))
                    Toast.makeText(this, "Copied — no stream URLs or keys", Toast.LENGTH_SHORT).show()
                    CrashLog.acknowledge(this, note)
                }
                .setNegativeButton("Close") { _, _ -> CrashLog.acknowledge(this, note) }
                .show()
        }.onFailure { CrashLog.acknowledge(this, note) }
    }

    private fun promptUpdate(release: UpdateRelease) {
        if (isFinishing || isDestroyed) return
        AlertDialog.Builder(this)
            .setTitle("Update available · ${release.versionName.ifBlank { "code ${release.versionCode}" }}")
            .setMessage(buildString {
                append("A newer STREAMR build is published on GitHub.\n")
                append("Installed: $appVersion\n")
                append("New build: ${release.label}\n")
                if (release.notes.isNotBlank()) append("\n${release.notes.take(800)}\n")
                append("\nIt installs over this app, so favourites, channels and movie progress stay.")
            })
            .setPositiveButton("Download and install") { _, _ -> startUpdateDownload(release) }
            .setNegativeButton("Later", null)
            .show()
    }

    private fun startUpdateDownload(release: UpdateRelease) {
        if (updateDownloading || isFinishing) return
        updateDownloading = true
        val dialogProgress = android.app.ProgressDialog(this).apply {
            setTitle("Downloading STREAMR update")
            setMessage(release.versionName.ifBlank { "code ${release.versionCode}" })
            setProgressStyle(android.app.ProgressDialog.STYLE_HORIZONTAL)
            max = 100
            progress = 0
            isIndeterminate = false
            setCancelable(false)
            show()
        }
        submit(io) {
            try {
                val file = Updater.download(this, release, { percent ->
                    runOnUiThread {
                        if (!dialogProgress.isShowing) return@runOnUiThread
                        dialogProgress.progress = percent
                        if (release.size > 0) {
                            val doneMb = release.size * percent / 100.0 / (1024 * 1024)
                            val totalMb = release.size / (1024.0 * 1024)
                            dialogProgress.setMessage(String.format(Locale.US, "%.1f / %.1f MB", doneMb, totalMb))
                        }
                    }
                }, { false })
                runOnUiThread {
                    updateDownloading = false
                    dialogProgress.dismiss()
                    val problem = Updater.verifyPackage(this, file, release)
                    if (problem != null) {
                        Toast.makeText(this, problem, Toast.LENGTH_LONG).show()
                        return@runOnUiThread
                    }
                    if (Updater.signatureMismatch(this, file)) {
                        AlertDialog.Builder(this)
                            .setTitle("One-time reinstall needed")
                            .setMessage("This build was signed with a different key than the copy installed now, so Android cannot install it over the old app. Uninstall STREAMR once and install this download; every later update installs itself.")
                            .setPositiveButton("Install anyway") { _, _ -> installUpdate(file) }
                            .setNegativeButton("Cancel", null)
                            .show()
                        return@runOnUiThread
                    }
                    if (!Updater.canInstall(this)) {
                        AlertDialog.Builder(this)
                            .setTitle("Allow STREAMR to install updates")
                            .setMessage("Android asks for this permission once. Enable it, then choose Update again.")
                            .setPositiveButton("Open settings") { _, _ -> Updater.openInstallSettings(this) }
                            .setNegativeButton("Cancel", null)
                            .show()
                        return@runOnUiThread
                    }
                    prefs.edit().putString("update_installed_sha", release.sha256)
                        .putLong("update_installed_code", release.versionCode).apply()
                    installUpdate(file)
                }
            } catch (error: Exception) {
                runOnUiThread {
                    updateDownloading = false
                    dialogProgress.dismiss()
                    Toast.makeText(this, "Update failed: ${error.message?.take(140) ?: "network error"}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun installUpdate(file: java.io.File) {
        if (!Updater.install(this, file)) {
            Toast.makeText(this, "This device has no package installer available for the downloaded update.", Toast.LENGTH_LONG).show()
        }
    }

    private fun launchVoiceSearch() {
        if (layer.visibility == View.VISIBLE || intro.visibility == View.VISIBLE) return
        if (!VoiceSearchHelper.isAvailable(this)) {
            Toast.makeText(this, VoiceSearchHelper.unavailableMessage(), Toast.LENGTH_LONG).show()
            return
        }
        runCatching {
            voiceSearchLauncher.launch(VoiceSearchHelper.buildIntent())
        }.onFailure {
            Toast.makeText(this, VoiceSearchHelper.unavailableMessage(), Toast.LENGTH_LONG).show()
        }
    }

    private fun applyVoiceSearchQuery(query: String) {
        if (!searchShown) openSearch()
        val cleaned = query.trim().take(60)
        if (cleaned.isEmpty()) return
        searchBuf.setLength(0)
        searchBuf.append(cleaned)
        if (BuildConfig.MOBILE) {
            syncingMobileSearch = true
            findViewById<EditText>(R.id.mobileSearchInput)?.apply {
                setText(cleaned)
                setSelection(cleaned.length)
            }
            findViewById<View>(R.id.mobileSearchClear)?.visibility = View.VISIBLE
            syncingMobileSearch = false
        }
        renderQuery()
        updateResults()
        if (results.isNotEmpty() && !BuildConfig.MOBILE) {
            findViewById<RecyclerView>(R.id.searchResults)?.post {
                findViewById<RecyclerView>(R.id.searchResults)?.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
            }
        }
    }

    private fun openSearch() {
        if (searchShown || layer.visibility == View.VISIBLE || intro.visibility == View.VISIBLE) return
        searchShown = true
        searchScope = if (tab == 9 && xtreamMode != 0) SearchScope.STARSHARE_VOD else SearchScope.of(tab)
        ui.removeCallbacks(heroRotate)
        searchBuf.setLength(0); renderQuery(); updateResults()
        if (BuildConfig.MOBILE) {
            syncingMobileSearch = true
            findViewById<EditText>(R.id.mobileSearchInput)?.setText("")
            findViewById<View>(R.id.mobileSearchClear)?.visibility = View.GONE
            syncingMobileSearch = false
        }
        if (home.descendantFocusability != ViewGroup.FOCUS_BLOCK_DESCENDANTS) {
            lastHomeFocus = currentFocus; home.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        }
        searchLayer.animate().cancel()
        searchLayer.visibility = View.VISIBLE; searchLayer.alpha = 0f
        searchLayer.animate().alpha(1f).setDuration(220).start()
        if (BuildConfig.MOBILE) {
            applyMobileLayoutGeometry(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
            findViewById<EditText>(R.id.mobileSearchInput)?.let { input ->
                input.requestFocus()
                input.post {
                    val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
                    imm?.showSoftInput(input, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
                }
            }
        } else {
            searchKeys.getChildAt(0)?.let { (it as ViewGroup).getChildAt(0)?.requestFocus() }
        }
    }
    private fun closeSearch() { hideSearch(true) }
    private fun hideSearch(animate: Boolean) {
        if (!searchShown) return
        searchShown = false
        if (BuildConfig.MOBILE) {
            findViewById<EditText>(R.id.mobileSearchInput)?.let { input ->
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
                imm?.hideSoftInputFromWindow(input.windowToken, 0)
            }
        }
        searchLayer.animate().cancel()
        if (animate) searchLayer.animate().alpha(0f).setDuration(180).withEndAction { if (!searchShown) searchLayer.visibility = View.GONE }.start()
        else searchLayer.visibility = View.GONE
        if (home.descendantFocusability == ViewGroup.FOCUS_BLOCK_DESCENDANTS && !guideShown) {
            home.descendantFocusability = homeFocusMode
            val back = lastHomeFocus; lastHomeFocus = null
            if (back?.takeIf { it.isAttachedToWindow }?.requestFocus() != true) searchBtn.requestFocus()
        }
        scheduleHeroRotation()
    }
    private fun searchKey(e: KeyEvent): Boolean {
        if (e.action != KeyEvent.ACTION_DOWN) return false
        val k = e.keyCode
        when {
            k == KeyEvent.KEYCODE_BACK -> { closeSearch(); return true }
            k in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> { typeChar('a' + (k - KeyEvent.KEYCODE_A)); return true }
            k in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> { typeChar('0' + (k - KeyEvent.KEYCODE_0)); return true }
            k == KeyEvent.KEYCODE_SPACE -> { typeChar(' '); return true }
            k == KeyEvent.KEYCODE_DEL -> { backspace(); return true }
        }
        return false
    }
    private fun playFromSearch(i: Int) {
        if (i !in results.indices) return
        shown = results; shownCat = "Search"
        closeSearch(); play(i)
    }

    private val searchAdapter = object : RecyclerView.Adapter<VH>() {
        override fun getItemCount() = results.size
        override fun onCreateViewHolder(p: ViewGroup, t: Int): VH {
            val v = LayoutInflater.from(p.context).inflate(R.layout.item_guide_ch, p, false)
            v.background = Ui.focusBg(dp, 14f)
            v.findViewById<View>(R.id.chLogoBox).background = Ui.pill(dp, Accent.SURFACE, 12f)
            return VH(v)
        }
        override fun onBindViewHolder(h: VH, i: Int) {
            val v = h.itemView; val ch = results.getOrNull(i) ?: return
            val name = v.findViewById<TextView>(R.id.chName)
            name.text = ch.name
            v.findViewById<TextView>(R.id.chNum).text = (i + 1).toString()
            bindLogo(v.findViewById(R.id.chLogo), v.findViewById(R.id.chMono), ch)
            val sub = v.findViewById<TextView>(R.id.chNow)
            sub.text = if (ch.v2) "V2 · 24/7" else ch.category; sub.setTextColor(Accent.FAINT); sub.visibility = View.VISIBLE
            v.findViewById<View>(R.id.chFav).visibility = if (ch.key in favs) View.VISIBLE else View.GONE
            val style = { f: Boolean -> name.setTextColor(if (f) Accent.TEXT else Accent.DIM); sub.setTextColor(if (f) Ui.alpha(Accent.TEXT, 0.8f) else Accent.FAINT) }
            style(v.isFocused)
            v.setOnFocusChangeListener { _, f -> style(f) }
            v.setOnClickListener { playFromSearch(i) }
            v.setOnLongClickListener { toggleFav(ch); notifyItemChanged(i); true }
        }
    }

    // ---------- channel guide (Right opens · Left goes back · OK plays) ----------
    private fun guidePool(): List<Channel> {
        val ch = shown.getOrNull(current)
        return when {
            ch?.v2 == true -> allV2
            ch?.xtream == true -> xtreamVisibleCached.ifEmpty { allXtream }
            ch?.portal == true -> if (ch.portalId == 1) portal2VisibleCached.ifEmpty { allPortal2 } else portalVisibleCached.ifEmpty { allPortal }
            ch?.jio == true -> if (tab == 5 && tataJio.isNotEmpty()) tataJio else allJio
            ch?.m3u == true -> allPlaylist
            else -> all
        }
    }
    private fun channelsIn(cat: String) = if (cat == FAV) guidePool().filter { it.key in favs } else guidePool().filter { it.category == cat }
    private fun within(v: View?, rv: View) = v != null && (v === rv || isInside(v, rv))
    private fun itemOf(v: View, rv: RecyclerView): View { var x = v; while (x.parent !== rv) x = x.parent as View; return x }
    private val guideTimeout = Runnable { closeGuide() }
    private fun bumpGuide() { ui.removeCallbacks(guideTimeout); ui.postDelayed(guideTimeout, 15000) }

    private fun focusRow(rv: RecyclerView, i: Int) {
        val h = rv.findViewHolderForAdapterPosition(i)
        if (h != null && h.itemView.isShown) { h.itemView.requestFocus(); return }
        (rv.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(i, (120 * dp).toInt())
        rv.post { rv.findViewHolderForAdapterPosition(i)?.itemView?.requestFocus() ?: rv.requestFocus() }
    }

    private fun openGuide() {
        val pool = guidePool()
        if (pool.isEmpty()) return
        val byCat = pool.groupBy { it.category }
        val favCount = pool.count { it.key in favs }
        guideCats = (if (favCount > 0) listOf(FAV) else emptyList()) + byCat.keys.sorted()
        catCounts = byCat.mapValues { it.value.size } + (FAV to favCount)
        if (home.descendantFocusability != ViewGroup.FOCUS_BLOCK_DESCENDANTS) {
            lastHomeFocus = currentFocus; home.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        }
        guideShown = true; guideCat = ""
        guide.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        chCol.visibility = View.GONE; guideDivider.visibility = View.GONE
        channelSearch.setText("")
        catAdapter.notifyDataSetChanged()
        ui.removeCallbacks(hideInfo); hideInfo.run()
        guide.animate().cancel(); guideScrim.animate().cancel()
        guide.visibility = View.VISIBLE; guide.alpha = 0f; guide.translationX = 60 * dp
        guide.animate().alpha(1f).translationX(0f).setDuration(260).setInterpolator(DecelerateInterpolator(2f)).start()
        guideScrim.visibility = View.VISIBLE; guideScrim.alpha = 0f
        guideScrim.animate().alpha(1f).setDuration(260).start()
        focusRow(catList, guideCats.indexOf(shownCat).coerceAtLeast(0))
        bumpGuide()
    }

    private fun openCategory(i: Int) {
        val cat = guideCats.getOrNull(i) ?: return
        val prev = guideCats.indexOf(guideCat)
        guideCat = cat; categoryChannels = channelsIn(cat)
        channelSearch.setText("")
        guideChannels = categoryChannels
        chHeader.text = "$cat  ${guideChannels.size}"
        chAdapter.notifyDataSetChanged()
        if (chCol.visibility != View.VISIBLE) {
            chCol.animate().cancel()
            chCol.visibility = View.VISIBLE; guideDivider.visibility = View.VISIBLE
            chCol.alpha = 0f; chCol.translationX = 30 * dp
            chCol.animate().alpha(1f).translationX(0f).setDuration(240).setInterpolator(DecelerateInterpolator(2f)).start()
        }
        val playing = if (cat == shownCat) guideChannels.indexOfFirst { it.key == shown.getOrNull(current)?.key } else -1
        chList.scrollToPosition(0)
        focusRow(chList, playing.coerceAtLeast(0))
        if (prev >= 0) catAdapter.notifyItemChanged(prev)
        catAdapter.notifyItemChanged(i)
    }

    private fun backToCats() {
        val i = guideCats.indexOf(guideCat).coerceAtLeast(0)
        guideCat = ""
        focusRow(catList, i)
        catAdapter.notifyItemChanged(i)
        chCol.animate().cancel()
        chCol.animate().alpha(0f).translationX(30 * dp).setDuration(180)
            .withEndAction { if (guideCat.isEmpty()) { chCol.visibility = View.GONE; guideDivider.visibility = View.GONE } }.start()
    }

    private fun closeGuide() {
        if (!guideShown) return
        guideShown = false; guideCat = ""; ui.removeCallbacks(guideTimeout)
        guide.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        currentFocus?.clearFocus()
        guide.animate().alpha(0f).translationX(60 * dp).setDuration(200)
            .withEndAction { if (!guideShown) { guide.visibility = View.GONE; chCol.visibility = View.GONE; guideDivider.visibility = View.GONE } }.start()
        guideScrim.animate().alpha(0f).setDuration(200).withEndAction { if (!guideShown) guideScrim.visibility = View.GONE }.start()
    }

    /** Hard reset when the player itself closes: hide the guide and give focus back to the home screen. */
    private fun resetGuide() {
        guideShown = false; guideCat = ""; ui.removeCallbacks(guideTimeout)
        guide.animate().cancel(); guideScrim.animate().cancel()
        guide.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        guide.visibility = View.GONE; guideScrim.visibility = View.GONE; chCol.visibility = View.GONE; guideDivider.visibility = View.GONE
        if (home.descendantFocusability == ViewGroup.FOCUS_BLOCK_DESCENDANTS && !searchShown) {
            home.descendantFocusability = homeFocusMode
            val back = lastHomeFocus; lastHomeFocus = null
            if (back?.takeIf { it.isAttachedToWindow }?.requestFocus() != true) rowsView.requestFocus()
        }
    }

    private fun playFromGuide(i: Int) {
        val list = guideChannels; val cat = guideCat
        if (i !in list.indices) return
        shown = list; shownCat = cat
        closeGuide(); play(i)
    }

    private fun guideKey(e: KeyEvent): Boolean {
        if (e.action != KeyEvent.ACTION_DOWN) return false
        bumpGuide()
        val f = currentFocus
        val inCh = within(f, chList); val inCat = within(f, catList); val inSearch = f === channelSearch
        when (e.keyCode) {
            KeyEvent.KEYCODE_BACK -> { closeGuide(); return true }
            KeyEvent.KEYCODE_DPAD_LEFT -> { if (inCh || inSearch) backToCats() else closeGuide(); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (inCat && f != null && f !== catList) openCategory(catList.getChildAdapterPosition(itemOf(f, catList)))
                return true
            }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                // the search box above the channel list is now reachable: Up from the first channel, Down to leave it
                if (inSearch) { if (e.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) focusRow(chList, 0); return true }
                if (!inCh && !inCat) { focusRow(catList, 0); return true }
                if (inCh && e.keyCode == KeyEvent.KEYCODE_DPAD_UP && chCol.visibility == View.VISIBLE &&
                    chList.getChildAdapterPosition(itemOf(f!!, chList)) <= 0) { channelSearch.requestFocus(); return true }
                val list = if (inCh) chList else catList
                // stay inside the current column; never jump across or out of the panel
                val next = f!!.focusSearch(if (e.keyCode == KeyEvent.KEYCODE_DPAD_UP) View.FOCUS_UP else View.FOCUS_DOWN)
                return next == null || !within(next, list)
            }
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_CHANNEL_DOWN -> return true
        }
        return false   // OK / long-press go to the focused row as normal
    }

    private val catAdapter = object : RecyclerView.Adapter<VH>() {
        override fun getItemCount() = guideCats.size
        override fun onCreateViewHolder(p: ViewGroup, t: Int): VH {
            val v = LayoutInflater.from(p.context).inflate(R.layout.item_guide_cat, p, false)
            v.background = Ui.focusBg(dp, 14f)
            return VH(v)
        }
        override fun onBindViewHolder(h: VH, i: Int) {
            val v = h.itemView; val cat = guideCats.getOrNull(i) ?: return
            val name = v.findViewById<TextView>(R.id.catName)
            name.text = cat
            v.findViewById<TextView>(R.id.catCount).text = (catCounts[cat] ?: 0).toString()
            v.findViewById<View>(R.id.catMark).visibility = if (cat == shownCat) View.VISIBLE else View.INVISIBLE
            val open = cat == guideCat
            v.isActivated = open
            val style = { f: Boolean -> name.setTextColor(if (f || open) Accent.TEXT else Accent.DIM) }
            style(v.isFocused)
            v.setOnFocusChangeListener { _, f -> style(f) }
            v.setOnClickListener { openCategory(i) }
        }
    }

    private val chAdapter = object : RecyclerView.Adapter<VH>() {
        override fun getItemCount() = guideChannels.size
        override fun onCreateViewHolder(p: ViewGroup, t: Int): VH {
            val v = LayoutInflater.from(p.context).inflate(R.layout.item_guide_ch, p, false)
            v.background = Ui.focusBg(dp, 14f)
            v.findViewById<View>(R.id.chLogoBox).background = Ui.pill(dp, Accent.SURFACE, 12f)
            return VH(v)
        }
        override fun onBindViewHolder(h: VH, i: Int) {
            val v = h.itemView; val ch = guideChannels.getOrNull(i) ?: return
            val name = v.findViewById<TextView>(R.id.chName)
            name.text = ch.name
            v.findViewById<TextView>(R.id.chNum).text = (i + 1).toString()
            bindLogo(v.findViewById(R.id.chLogo), v.findViewById(R.id.chMono), ch)
            val playing = shown.getOrNull(current)?.key == ch.key
            v.findViewById<View>(R.id.chNow).visibility = if (playing) View.VISIBLE else View.GONE
            v.findViewById<View>(R.id.chFav).visibility = if (ch.key in favs) View.VISIBLE else View.GONE
            v.isActivated = playing
            val style = { f: Boolean -> name.setTextColor(if (f || playing) Accent.TEXT else Accent.DIM) }
            style(v.isFocused)
            v.setOnFocusChangeListener { _, f -> style(f) }
            v.setOnClickListener { playFromGuide(i) }
            v.setOnLongClickListener { toggleFav(ch); notifyItemChanged(i); true }
        }
    }

    // ---------- focus-driven stream prefetch (metadata only, no second decoder) ----------
    private fun scheduleSourceWarmup(channel: Channel) {
        if (layer.visibility == View.VISIBLE || searchShown || channel.page != null || channel.m3u || channel.portal || channel.xtream) return
        pendingWarmupChannel = channel
        ui.removeCallbacks(sourceWarmupRunnable)
        ui.postDelayed(sourceWarmupRunnable, 260)
    }

    private fun runSourceWarmup() {
        val channel = pendingWarmupChannel ?: return
        if (sourceWarmupRunning) return
        if (layer.visibility == View.VISIBLE || searchShown || isFinishing || isDestroyed) {
            pendingWarmupChannel = null
            return
        }
        val provider = providerOrder(channel).firstOrNull() ?: return
        val key = "${provider.name}:${channel.key}"
        if (!sourceWarmupGate.begin(key, SystemClock.elapsedRealtime())) {
            pendingWarmupChannel = null
            return
        }
        pendingWarmupChannel = null
        sourceWarmupRunning = true
        io.submit {
            try { LiveMetadataRequests.fetch(provider, channel.id, v2 = channel.v2) } catch (_: Exception) { }
            finally {
                sourceWarmupGate.finish(key)
                ui.post {
                    sourceWarmupRunning = false
                    if (pendingWarmupChannel != null && layer.visibility != View.VISIBLE && !searchShown) {
                        ui.removeCallbacks(sourceWarmupRunnable)
                        ui.postDelayed(sourceWarmupRunnable, 100)
                    }
                }
            }
        }
    }

    // ---------- home hero video / trailer preview (muted, <=480p micro-buffer, zero lag) ----------
    private val previewRunnable = Runnable { startPreview() }
    private var trailerFailTarget: Movies.Title? = null
    private val trailerFailAdvance = Runnable {
        val failed = trailerFailTarget ?: return@Runnable
        trailerFailTarget = null
        if (isFinishing || isDestroyed || heroCollapsed || searchShown || layer.visibility == View.VISIBLE) return@Runnable
        if (filmCardHoldsHero() || trailerActive || trailerLoading || trailerPending) return@Runnable
        if ((heroTile as? Tile.Mv)?.m?.let { titleIdentity(it) == titleIdentity(failed) } == true) {
            advanceHeroFromTrailer(failed)
        }
    }
    private fun scheduleTrailerFailAdvance(m: Movies.Title) {
        ui.removeCallbacks(trailerFailAdvance)
        if (tab in setOf(3, 4, 8) && heroCarouselMode == "movie" && heroCarouselItems.size > 1 && !filmCardHoldsHero()) {
            trailerFailTarget = m
            ui.postDelayed(trailerFailAdvance, HeroRotation.PERIOD_MS)
        } else {
            scheduleHeroRotation(reset = false)
        }
    }
    private fun schedulePreview(c: Channel?) {
        stopPreview()
    }
    private fun scheduleMoviePreview(m: Movies.Title) {
        val mKey = titleIdentity(m)
        if ((trailerActive || trailerLoading || trailerPending) && activeTrailerTitleKey == mKey && (trailerWebView != null || trailerPending)) {
            return
        }
        stopPreview(destroyWebView = activeTrailerTitleKey.isNotEmpty() && activeTrailerTitleKey != mKey)
        if (safeMode || heroCollapsed || searchShown || layer.visibility == View.VISIBLE || m.tmdb <= 0) return
        if (!JioHotstarFormat.canAutoSpawnTrailer()) {
            android.util.Log.i("AktvTrailer", "skip: circuit-breaker blocked for ${m.name}")
            return
        }
        if (m.imdb.startsWith("dl:") || m.imdb.startsWith("xtream_")) return
        if (tab !in setOf(0, 3, 4, 8)) return
        if (rowsView.scrollState != RecyclerView.SCROLL_STATE_IDLE) return
        // On constrained 2 GB TVs, keep shelf browsing silky smooth (11ms / 2ms GPU) by not
        // spawning the Chromium WebView compositor while the user is actively navigating cards.
        if (constrainedDevice && filmCardHoldsHero()) return
        // Only auto-spawn ambient hero trailer WebViews on constrained 2 GB TVs when sufficient RAM is free.
        if (constrainedDevice) {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            if (am != null) {
                val mi = ActivityManager.MemoryInfo()
                runCatching { am.getMemoryInfo(mi) }
                val availMb = mi.availMem / (1024L * 1024L)
                if (mi.lowMemory || (mi.availMem in 1L..(260L * 1024L * 1024L))) {
                    android.util.Log.i("AktvTrailer", "skip: lowMemory=${mi.lowMemory} avail=${availMb}MB for ${m.name}")
                    return
                }
            }
        }
        trailerPending = true
        activeTrailerTitleKey = mKey
        ui.removeCallbacks(heroRotate)
        val delayMs = if (constrainedDevice) 1_800L else 1_550L
        ui.postDelayed(previewRunnable, delayMs)
    }
    private fun stopPreview(destroyWebView: Boolean = true) {
        ui.removeCallbacks(previewRunnable); ui.removeCallbacks(trailerFailAdvance); trailerFailTarget = null; previewToken++; previewJob?.cancel(true)
        releasePreviewPlayer(destroyWebView = destroyWebView)
        if (!::heroPreview.isInitialized) return
        heroPreview.animate().cancel()
        if (heroPreview.alpha > 0f || heroPreview.visibility == View.VISIBLE) {
            if (constrainedDevice) {
                heroPreview.alpha = 0f
                if (previewPlayer == null && !trailerActive) heroPreview.visibility = View.GONE
            } else {
                heroPreview.animate().alpha(0f).setDuration(160).withEndAction {
                    if (previewPlayer == null && !trailerActive) heroPreview.visibility = View.GONE
                }.start()
            }
        }
    }
    private fun releasePreviewPlayer(destroyWebView: Boolean = true) {
        previewStall?.let { ui.removeCallbacks(it) }; previewStall = null
        ui.removeCallbacks(trailerBufferWatchdog); trailerBufferStallTarget = null
        trailerActive = false
        trailerLoading = false
        trailerPending = false
        trailerLoadingUntilMs = 0L
        activeTrailerTitleKey = ""
        activeTrailerKey = ""
        findViewById<TextView>(R.id.heroMuteBtn)?.visibility = View.GONE
        findViewById<View>(R.id.heroTrailerBadge)?.visibility = View.GONE
        val wv = trailerWebView
        if (wv != null) {
            if (destroyWebView) trailerWebView = null
            JioHotstarFormat.releaseWebView(wv, destroy = destroyWebView)
        }
        runCatching { if (::previewPv.isInitialized) previewPv.player = null }
        val old = previewPlayer; previewPlayer = null
        old?.let { runCatching { it.stop(); it.release() } }
    }
    private fun previewMovieIsCurrent(m: Movies.Title, token: Int) =
        token == previewToken && !isFinishing && !isDestroyed && layer.visibility != View.VISIBLE &&
            !searchShown && !heroCollapsed && (heroTile as? Tile.Mv)?.m?.tmdb == m.tmdb &&
            (heroTile as? Tile.Mv)?.m?.type == m.type

    private fun pickLightweightPreview(sources: List<FrostSource>): FrostSource? {
        val playable = sources.filter { s ->
            s.url.startsWith("http", true) && !FrostMedia.isMatroskaSource(s) &&
                !s.quality.contains("2160") && !s.quality.contains("4K", true)
        }
        return playable.firstOrNull { it.quality.contains("480") }
            ?: playable.firstOrNull { it.quality.contains("360") }
            ?: playable.firstOrNull { it.quality.contains("720") }
            ?: playable.firstOrNull()
    }

    private fun updateTrailerMuteButton() {
        findViewById<TextView>(R.id.heroMuteBtn)?.apply {
            text = if (trailerMuted) "🔇  Unmute" else "🔊  Mute"
            contentDescription = if (trailerMuted) "Unmute trailer" else "Mute trailer"
        }
    }

    @android.annotation.SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    private fun playYouTubeTrailerPreview(trailerKey: String, m: Movies.Title, token: Int) {
        if (!previewMovieIsCurrent(m, token)) return
        if (!trailerFallbackPolicy.shouldAttempt(trailerKey)) {
            android.util.Log.i("AktvTrailer", "skip: policy rejected key=$trailerKey")
            fallbackToStreamPreview(m, token)
            scheduleTrailerFailAdvance(m)
            return
        }
        // Clear any native ExoPlayer preview without firing an async about:blank on a reused WebView
        // right before loadDataWithBaseURL (which can race on Android WebView 139).
        previewStall?.let { ui.removeCallbacks(it) }; previewStall = null
        val expectedTitleKey = titleIdentity(m)
        trailerActive = false
        trailerPending = false
        trailerLoading = true
        activeTrailerTitleKey = expectedTitleKey
        activeTrailerKey = trailerKey
        val trailerTimeoutMs = if (constrainedDevice) 15_000 else 11_000
        // Cover JS _timeoutExtended (+6s) and settle window so heroRotate never interrupts a slow TV load.
        trailerLoadingUntilMs = SystemClock.elapsedRealtime() + trailerTimeoutMs + 10_000L
        findViewById<TextView>(R.id.heroMuteBtn)?.visibility = View.GONE
        findViewById<View>(R.id.heroTrailerBadge)?.visibility = View.GONE
        runCatching { if (::previewPv.isInitialized) previewPv.player = null }
        val oldPlayer = previewPlayer; previewPlayer = null
        oldPlayer?.let { runCatching { it.stop(); it.release() } }
        previewPv.visibility = View.GONE
        val parent = heroPreview as? FrameLayout ?: return
        try {
            // Destroy any existing trailer WebView before loading a new trailer so stale compositor frames
            // or JS callbacks from the previous hero title can never bleed onto the new title.
            trailerWebView?.let { oldWv ->
                trailerWebView = null
                JioHotstarFormat.releaseWebView(oldWv, destroy = true)
            }
            val wv = JioHotstarFormat.createTrailerWebView(this).also { created ->
                trailerWebView = created
                parent.addView(created, 0, FrameLayout.LayoutParams(-1, -1))
            }
            val settled = java.util.concurrent.atomic.AtomicBoolean(false)
            runCatching { wv.stopLoading() }
            runCatching { wv.onResume() }
            // Keep WebView host VISIBLE with non-zero alpha while loading so Chromium 139 compositor
            // lays it out at full hero dimensions and does not throttle autoplay decoding.
            heroPreview.animate().cancel()
            heroPreview.alpha = 0.01f
            heroPreview.visibility = View.VISIBLE
            runCatching { wv.removeJavascriptInterface("AktvTrailer") }
            wv.addJavascriptInterface(object {
                @android.webkit.JavascriptInterface
                fun onPlaying() {
                    ui.post {
                        if (trailerWebView !== wv || !previewMovieIsCurrent(m, token) ||
                            activeTrailerTitleKey != expectedTitleKey || activeTrailerKey != trailerKey) return@post
                        settled.set(true)
                        trailerLoading = false
                        trailerLoadingUntilMs = 0L
                        trailerFallbackPolicy.markSucceeded(trailerKey)
                        JioHotstarFormat.recordTrailerSuccess()
                        android.util.Log.i("AktvTrailer", "playing key=$trailerKey title=${m.name}")
                        trailerActive = true
                        heroPreview.animate().cancel()
                        heroPreview.visibility = View.VISIBLE
                        heroPreview.animate().alpha(1f).setDuration(if (constrainedDevice) 260 else 420).start()
                        findViewById<View>(R.id.heroTrailerBadge)?.apply {
                            visibility = View.VISIBLE
                            alpha = 1f
                        }
                        findViewById<TextView>(R.id.heroMuteBtn)?.apply {
                            visibility = View.VISIBLE
                            updateTrailerMuteButton()
                            setOnClickListener {
                                trailerMuted = !trailerMuted
                                updateTrailerMuteButton()
                                val js = TrailerFallbackPolicy.buildMuteScript(trailerMuted)
                                runCatching { trailerWebView?.evaluateJavascript(js, null) }
                            }
                            setOnFocusChangeListener { v, f -> focusAnim(v, f) }
                        }
                    }
                }
                @android.webkit.JavascriptInterface
                fun onBuffering(buffering: Boolean) {
                    ui.post {
                        if (trailerWebView !== wv || !previewMovieIsCurrent(m, token) || !trailerActive ||
                            activeTrailerTitleKey != expectedTitleKey || activeTrailerKey != trailerKey) return@post
                        heroPreview.animate().cancel()
                        heroPreview.visibility = View.VISIBLE
                        if (buffering) {
                            heroPreview.alpha = 0.01f
                            ui.removeCallbacks(trailerBufferWatchdog)
                            trailerBufferStallTarget = m
                            ui.postDelayed(trailerBufferWatchdog, 14_000L)
                        } else {
                            ui.removeCallbacks(trailerBufferWatchdog)
                            trailerBufferStallTarget = null
                            heroPreview.animate().alpha(1f).setDuration(260).start()
                        }
                    }
                }
                @android.webkit.JavascriptInterface
                fun onEnded() {
                    ui.post {
                        if (trailerWebView !== wv || !previewMovieIsCurrent(m, token) ||
                            activeTrailerTitleKey != expectedTitleKey || activeTrailerKey != trailerKey) return@post
                        android.util.Log.i("AktvTrailer", "ended key=$trailerKey title=${m.name} -> next hero")
                        trailerLoading = false
                        trailerLoadingUntilMs = 0L
                        stopPreview(destroyWebView = false)
                        advanceHeroFromTrailer(m)
                    }
                }
                @android.webkit.JavascriptInterface
                fun onFailed() {
                    ui.post {
                        if (trailerWebView !== wv || !previewMovieIsCurrent(m, token) ||
                            activeTrailerTitleKey != expectedTitleKey || activeTrailerKey != trailerKey || !settled.compareAndSet(false, true)) return@post
                        android.util.Log.w("AktvTrailer", "failed key=$trailerKey title=${m.name}")
                        trailerLoading = false
                        trailerLoadingUntilMs = 0L
                        trailerFallbackPolicy.markFailed(trailerKey)
                        fallbackToStreamPreview(m, token)
                        scheduleTrailerFailAdvance(m)
                    }
                }
            }, "AktvTrailer")
            wv.webViewClient = object : android.webkit.WebViewClient() {
                override fun onReceivedError(view: android.webkit.WebView?, req: android.webkit.WebResourceRequest?, err: android.webkit.WebResourceError?) {
                    if (req?.isForMainFrame == true && token == previewToken && settled.compareAndSet(false, true)) {
                        android.util.Log.w("AktvTrailer", "webError key=$trailerKey code=${err?.errorCode} desc=${err?.description}")
                        trailerFallbackPolicy.markFailed(trailerKey)
                        ui.post {
                            if (trailerWebView === wv && previewMovieIsCurrent(m, token)) {
                                trailerLoading = false
                                trailerLoadingUntilMs = 0L
                                fallbackToStreamPreview(m, token)
                                scheduleTrailerFailAdvance(m)
                            }
                        }
                    }
                }
                override fun onReceivedHttpError(view: android.webkit.WebView?, req: android.webkit.WebResourceRequest?, resp: android.webkit.WebResourceResponse?) {
                    if (req?.isForMainFrame == true && token == previewToken && (resp?.statusCode ?: 0) >= 400 && settled.compareAndSet(false, true)) {
                        android.util.Log.w("AktvTrailer", "httpError key=$trailerKey status=${resp?.statusCode}")
                        trailerFallbackPolicy.markFailed(trailerKey)
                        ui.post {
                            if (trailerWebView === wv && previewMovieIsCurrent(m, token)) {
                                trailerLoading = false
                                trailerLoadingUntilMs = 0L
                                fallbackToStreamPreview(m, token)
                                scheduleTrailerFailAdvance(m)
                            }
                        }
                    }
                }
                override fun onRenderProcessGone(view: android.webkit.WebView?, detail: android.webkit.RenderProcessGoneDetail?): Boolean {
                    val didCrash = detail?.didCrash() == true
                    android.util.Log.w("AktvTrailer", "renderProcessGone didCrash=$didCrash key=$trailerKey")
                    JioHotstarFormat.recordRendererCrash(didCrash = didCrash)
                    settled.set(true)
                    if (didCrash) trailerFallbackPolicy.markFailed(trailerKey)
                    if (trailerWebView === view) trailerWebView = null
                    runCatching {
                        (view?.parent as? ViewGroup)?.removeView(view)
                        view?.destroy()
                    }
                    ui.post {
                        trailerLoading = false
                        trailerLoadingUntilMs = 0L
                        stopPreview(destroyWebView = true)
                        scheduleTrailerFailAdvance(m)
                    }
                    return true
                }
            }
            val html = JioHotstarFormat.buildYouTubeHtml(
                trailerKey,
                muted = trailerMuted,
                timeoutMs = trailerTimeoutMs,
                ambientCrop = true,
                loop = false
            ) ?: run {
                trailerLoading = false
                trailerLoadingUntilMs = 0L
                fallbackToStreamPreview(m, token)
                return
            }
            android.util.Log.i("AktvTrailer", "loading key=$trailerKey title=${m.name} constrained=$constrainedDevice")
            wv.loadDataWithBaseURL(JioHotstarFormat.TRAILER_BASE_URL, html, "text/html", "utf-8", null)
        } catch (_: Throwable) {
            fallbackToStreamPreview(m, token)
        }
    }

    private fun fallbackToStreamPreview(m: Movies.Title, token: Int) {
        if (!previewMovieIsCurrent(m, token)) return
        // Keep the static hero backdrop cleanly visible and hide the mute button if preview is unavailable.
        releasePreviewPlayer(destroyWebView = false)
        findViewById<TextView>(R.id.heroMuteBtn)?.visibility = View.GONE
        // Never spawn heavy home-screen ExoPlayer + scraper fallback on constrained 2 GB RAM TVs.
        if (safeMode || constrainedDevice) {
            stopPreview(destroyWebView = false)
            scheduleHeroRotation(reset = false)
            return
        }
        previewPv.visibility = View.GONE
        val cacheKey = "${m.type}:${m.tmdb}"
        val cached = synchronized(previewUrlCache) { previewUrlCache[cacheKey] }
        if (cached != null) {
            playMoviePreview(cached, m, token)
            return
        }
        previewJob = previewIo.submit {
            val ft = FrostTitle(m.tmdb, if (m.isSeries) "tv" else "movie", if (m.isSeries) 1 else 0, if (m.isSeries) 1 else 0)
            val found = runCatching { pickLightweightPreview(VidRiftClient.resolve(ft)) }.getOrNull()
                ?: runCatching { pickLightweightPreview(VidGolfClient.resolve(ft)) }.getOrNull()
            synchronized(previewUrlCache) { previewUrlCache[cacheKey] = found }
            runOnUiThread {
                if (!previewMovieIsCurrent(m, token)) return@runOnUiThread
                if (found != null) playMoviePreview(found, m, token) else {
                    stopPreview()
                    scheduleHeroRotation(reset = false)
                }
            }
        }
    }

    private fun startPreview() {
        val m = (heroTile as? Tile.Mv)?.m ?: run { trailerPending = false; activeTrailerTitleKey = ""; return }
        if (safeMode || m.tmdb <= 0 || layer.visibility == View.VISIBLE || searchShown || heroCollapsed) {
            trailerPending = false
            activeTrailerTitleKey = ""
            scheduleHeroRotation(reset = false)
            return
        }
        if (rowsView.scrollState != RecyclerView.SCROLL_STATE_IDLE) {
            ui.removeCallbacks(previewRunnable)
            ui.postDelayed(previewRunnable, 900L)
            return
        }
        val token = ++previewToken
        val immediateKey = m.trailerKey.takeIf { JioHotstarFormat.isValidTrailerKey(it) }
        if (immediateKey != null) {
            playYouTubeTrailerPreview(immediateKey, m, token)
            return
        }
        previewJob = previewIo.submit {
            val ytKey = runCatching { Movies.trailerKey(m.type, m.tmdb) }.getOrNull()
                ?.takeIf { JioHotstarFormat.isValidTrailerKey(it) }
            if (ytKey != null) {
                runOnUiThread { if (previewMovieIsCurrent(m, token)) playYouTubeTrailerPreview(ytKey, m, token) }
            } else {
                runOnUiThread { if (previewMovieIsCurrent(m, token)) fallbackToStreamPreview(m, token) }
            }
        }
    }

    private fun playMoviePreview(source: FrostSource, m: Movies.Title, token: Int) {
        if (!previewMovieIsCurrent(m, token)) return
        releasePreviewPlayer()
        runCatching {
            val profile = NativePlaybackPolicy.profile(television, lowMemory = true, compatible = false, requestedHeight = 480)
            val ts = androidx.media3.exoplayer.trackselection.DefaultTrackSelector(this).apply {
                setParameters(buildUponParameters()
                    .setMaxVideoSize(854, 480)
                    .setMaxVideoBitrate(1_100_000)
                    .setMaxVideoFrameRate(30)
                    .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true))
            }
            val loadControl = androidx.media3.exoplayer.DefaultLoadControl.Builder()
                .setBufferDurationsMs(1_500, 5_000, 350, 900)
                .setBackBuffer(0, false)
                .setTargetBufferBytes(6 * 1024 * 1024)
                .setPrioritizeTimeOverSizeThresholds(true)
                .build()
            val httpFactory = androidx.media3.datasource.DefaultHttpDataSource.Factory()
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(5_000)
                .setReadTimeoutMs(7_000)
                .setUserAgent(source.headers["User-Agent"] ?: TgHttp.USER_AGENT)
                .apply {
                    val clean = source.headers.filterKeys { !it.equals("User-Agent", true) }
                    if (clean.isNotEmpty()) setDefaultRequestProperties(clean)
                }
            val ms: MediaSource = if (source.format == VodFormat.HLS || source.url.contains(".m3u8", true)) {
                HlsMediaSource.Factory(httpFactory).setAllowChunklessPreparation(true)
                    .createMediaSource(MediaItem.Builder().setUri(source.url).setMimeType(MimeTypes.APPLICATION_M3U8).build())
            } else {
                ProgressiveMediaSource.Factory(httpFactory)
                    .createMediaSource(MediaItem.fromUri(source.url))
            }
            val p = ExoPlayer.Builder(this, NativePlaybackPolicy.renderers(this, profile))
                .setLoadControl(loadControl)
                .setTrackSelector(ts)
                .build()
            p.volume = 0f
            p.repeatMode = Player.REPEAT_MODE_ONE
            previewPlayer = p
            var seeked = false
            p.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    if (previewPlayer !== p || !previewMovieIsCurrent(m, token)) return
                    if (state == Player.STATE_READY && !seeked) {
                        seeked = true
                        val dur = p.duration
                        if (dur > 90_000L) p.seekTo(25_000L)
                    }
                }
                override fun onRenderedFirstFrame() {
                    if (previewPlayer !== p || !previewMovieIsCurrent(m, token)) return
                    previewPv.visibility = View.VISIBLE
                    heroPreview.animate().cancel()
                    heroPreview.visibility = View.VISIBLE
                    heroPreview.animate().alpha(1f).setDuration(420).start()
                    findViewById<View>(R.id.heroTrailerBadge)?.apply {
                        visibility = View.VISIBLE
                        alpha = 0f
                        animate().alpha(1f).setDuration(260).start()
                    }
                }
                override fun onPlayerError(error: PlaybackException) {
                    if (previewPlayer === p) stopPreview()
                }
            })
            previewPv.player = p
            p.setMediaSource(ms)
            p.playWhenReady = true
            p.prepare()
        }.onFailure { stopPreview() }
    }

    /** Rebuilds the rows (e.g. a new "Recently watched" entry) without losing the scroll position. */
    private fun refreshRowsKeepFocus(requestFocus: Boolean = true) {
        runCatching { rebuildRowsKeepingFocus(requestFocus) }.onFailure { CrashLog.record(this, it, "rows keep focus") }
    }

    private fun rebuildRowsKeepingFocus(requestFocus: Boolean) {
        val lm = rowsView.layoutManager as LinearLayoutManager
        val pos = lm.findFirstVisibleItemPosition()
        val top = lm.findViewByPosition(pos)?.top ?: 0
        val oldSize = adapterRows.size
        val computed = when (tab) {
            0 -> liveRows(all)
            1 -> liveRows(allV2, alwaysOn = true)
            2 -> jioRows(allJio)
            5 -> tataRows(tataJio)
            6 -> portalRows(allPortal)
            7 -> playlistRows(allPlaylist)
            9 -> xtreamRows()
            10 -> fusionRows(allPortal2)
            11 -> sonySportsRows(allSonySports)
            12 -> zee5Rows(allZee5)
            else -> continueRow() + vodRowsFor(tab)
        }
        val finalRows = viewRows(computed)
        commitRowsSafely(finalRows) {
            val shift = adapterRows.size - oldSize
            if (pos >= 0 && adapterRows.isNotEmpty()) {
                val targetPos = (pos + if (pos > 0) shift else 0).coerceIn(0, adapterRows.lastIndex)
                lm.scrollToPositionWithOffset(targetPos, top)
            }
            if (requestFocus) rowsView.postDelayed({ if (layer.visibility != View.VISIBLE && !searchShown && currentFocus == null) rowsView.requestFocus() }, 80)
            runCatching { prefetchGuideForRows() }
            renderFlixChips()
            if (!rowsView.hasFocus()) setHero2(secondHeroTile(), immediate = true)
        }
    }

    // ---------- adapters ----------
    /**
     * A channel tile's views, looked up once per holder instead of seven times per bind, with the two
     * tinted drawables reused across binds. Scrolling a shelf is what this is for.
     */
    private inner class ChVH(v: View) : VH(v) {
        val name: TextView = v.findViewById(R.id.name)
        val badge: TextView = v.findViewById(R.id.liveBadge)
        val badgeBg = GradientDrawable().apply { cornerRadius = 100f * dp; badge.background = this }
        val dot: View = v.findViewById(R.id.healthDot)
        val caption: TextView = v.findViewById(R.id.nowCaption)
        val logo: ImageView = v.findViewById(R.id.logo)
        val mono: TextView = v.findViewById(R.id.mono)
        val monoBg = GradientDrawable().apply { shape = GradientDrawable.OVAL; mono.background = this }
        val fav: View = v.findViewById(R.id.fav)
        val bg = android.graphics.drawable.GradientDrawable(
            android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
            intArrayOf(0xFF151621.toInt(), 0xFF0C0D14.toInt())
        ).apply {
            cornerRadius = 18f * dp
            v.background = this
        }
        var pulse: ObjectAnimator? = null
        fun startPulse() { pulse?.cancel(); pulse = startDotPulse(dot) }
        fun stopPulse() { pulse?.cancel(); pulse = null; dot.alpha = 1f }
        fun recycleImage() { logo.dispose(); logo.setImageDrawable(null) }
    }
    private inner class PosterVH(v: View) : VH(v) {
        val poster: ImageView = v.findViewById(R.id.poster)
        val posterName: TextView = v.findViewById(R.id.posterName)
        val posterTitle: TextView = v.findViewById(R.id.posterTitle)
        val posterMeta: TextView = v.findViewById(R.id.posterMeta)
        val posterRank: TextView = v.findViewById(R.id.posterRank)
        val progressTrack: View? = v.findViewById(R.id.posterProgressTrack)
        val progressFill: View? = v.findViewById(R.id.posterProgressFill)
        fun recycleImage() { poster.tag = null; poster.dispose(); poster.setImageDrawable(null); posterName.visibility = View.VISIBLE }
    }
    private inner class TrendingVH(v: View) : VH(v) {
        val image: ImageView = v.findViewById(R.id.trendingImage)
        val title: TextView = v.findViewById(R.id.trendingTitle)
        val meta: TextView = v.findViewById(R.id.trendingMeta)
        val rank: TextView = v.findViewById(R.id.trendingRank)
        fun recycleImage() { image.dispose(); image.setImageDrawable(null) }
    }
    /** A skeleton tile's breathing animator, cancelled on recycle so idle shelves never leak one. */
    private inner class SkelVH(v: View) : VH(v) {
        val glow: View = v.findViewById(R.id.skelGlow)
        var breath: ObjectAnimator? = null
        fun startBreath() {
            breath?.cancel()
            breath = ObjectAnimator.ofFloat(glow, "alpha", 0.25f, 1f).apply {
                duration = 900; repeatMode = ObjectAnimator.REVERSE; repeatCount = ObjectAnimator.INFINITE
                start()
            }
        }
        fun stopBreath() { breath?.cancel(); breath = null; glow.alpha = 1f }
    }
    /** Continue-watching posters carry their resume fraction as a cyan bar under the artwork. */
    private fun bindRailProgress(track: View?, fill: View?, continuing: Boolean, m: Movies.Title) {
        if (track == null || fill == null) return
        val fraction = if (!continuing || m.tmdb <= 0) 0f else try {
            val type = if (m.isSeries) "tv" else "movie"
            val season = if (m.isSeries) prefs.getInt("last_season_${m.imdb}", 1) else 0
            val episode = if (m.isSeries) prefs.getInt("last_ep_${m.imdb}", 1) else 0
            val key = FrostTitle(m.tmdb, type, season, episode).progressKey
            FlixView.RailProgress.fraction(prefs.getLong(key, 0), prefs.getLong(key + "_duration", 0))
        } catch (_: Exception) { 0f }
        if (fraction <= 0f) { track.visibility = View.GONE; return }
        track.visibility = View.VISIBLE
        (fill.layoutParams as LinearLayout.LayoutParams).weight = fraction
        fill.requestLayout()
    }

    /** While a shelf tab loads, breathing skeleton posters hold the shelves' place. */
    private fun loadingRowsFor(t: Int): List<Row> {
        val loading = when (t) {
            3, 4 -> vodLoading[t - 3]
            8 -> ogLoading
            else -> false
        }
        if (!loading) return emptyList()
        return listOf(Row("Loading…", List(8) { Tile.Skeleton }))
    }

    private inner class TileAdapter(val row: Row) : RecyclerView.Adapter<VH>() {
        override fun getItemCount() = row.tiles.size
        override fun getItemViewType(i: Int): Int {
            val tile = row.tiles.getOrNull(i) ?: return 2
            return when {
                row.landscape && tile is Tile.Mv -> 3
                tile is Tile.Ch -> 0
                tile is Tile.Mv -> 1
                tile is Tile.Action -> 4
                tile is Tile.Skeleton -> 5
                else -> 2
            }
        }
        override fun onCreateViewHolder(p: ViewGroup, t: Int): VH {
            val l = when (t) { 0 -> R.layout.item_tile; 1 -> R.layout.item_poster; 3 -> R.layout.item_trending; 5 -> R.layout.item_skeleton; else -> R.layout.item_hint }
            val v = LayoutInflater.from(p.context).inflate(l, p, false)
            HomeChrome.styleTile(v, poster = t == 1 || t == 5, landscape = t == 3, compact = compact, dp = dp)
            if (t != 0 && t != 1 && t != 3 && t != 5) { v.background = Ui.pill(dp, FlixColors.CARD, 18f); Ui.clipRounded(v, 18f) }
            return when (t) {
                0 -> ChVH(v)
                1 -> PosterVH(v)
                3 -> TrendingVH(v)
                5 -> SkelVH(v)
                else -> VH(v)
            }
        }
        override fun onViewRecycled(h: VH) {
            when (h) {
                is ChVH -> { h.stopPulse(); h.recycleImage() }
                is PosterVH -> h.recycleImage()
                is TrendingVH -> h.recycleImage()
                is SkelVH -> h.stopBreath()
            }
            super.onViewRecycled(h)
        }
        override fun onBindViewHolder(h: VH, i: Int, payloads: MutableList<Any>) {
            val t = row.tiles.getOrNull(i) ?: return
            val chh0 = h as? ChVH
            if (payloads.isNotEmpty() && t is Tile.Ch && chh0 != null) { chh0.fav.visibility = if (t.c.key in favs) View.VISIBLE else View.GONE; return }
            super.onBindViewHolder(h, i, payloads)
        }
        override fun onBindViewHolder(h: VH, i: Int) {
            val t = row.tiles.getOrNull(i) ?: return
            val v = h.itemView
            // Staggered entrance only while stationary after a tab switch (never while flinging shelves).
            if (i < 8 && rowsView.scrollState == RecyclerView.SCROLL_STATE_IDLE && SystemClock.uptimeMillis() < entranceUntil) {
                // Keep row binding allocation-free and instant during fast D-pad scrolling
            } else if (v.alpha < 1f && !v.hasFocus()) { v.alpha = 1f; v.translationY = 0f }
            when (t) {
                is Tile.Ch -> {
                    val chh = h as? ChVH ?: return
                    val chAccent = accentOf(t.c)
                    v.tag = t.c.key
                    chh.bg.colors = intArrayOf(Ui.mix(0xFF10111A.toInt(), chAccent, 0.26f), 0xFF090A10.toInt())
                    chh.name.text = t.c.name
                    val playingNow = layer.visibility == View.VISIBLE && renderedFrame && shown.getOrNull(current)?.key == t.c.key
                    val result = channelPlaybackResults[t.c.key]
                    val qualityBadge = t.c.qualityTag.ifBlank { ChannelBranding.qualityDesignation(t.c.name, t.c.category) }
                    val (badgeText, badgeColor) = when {
                        playingNow -> "PLAYING · $qualityBadge" to Accent.OK
                        result?.outcome == ChannelPlaybackOutcome.WORKING -> "WORKING · $qualityBadge" to Accent.OK
                        result?.outcome == ChannelPlaybackOutcome.FAILED -> "FAILED" to Accent.BAD
                        result?.outcome == ChannelPlaybackOutcome.NO_FRAME -> "NO FRAME" to Accent.WARN
                        else -> qualityBadge to when (qualityBadge) {
                            "4K UHD" -> Accent.WARN
                            "FHD", "HD" -> Accent.SIGNAL
                            else -> 0x44FFFFFF
                        }
                    }
                    chh.badge.text = badgeText; chh.badgeBg.setColor(badgeColor)
                    // Static crisp live dot on shelf cards avoids 24 simultaneous infinite 60fps ObjectAnimators during scroll.
                    chh.dot.backgroundTintList = ColorStateList.valueOf(Accent.LIVE_DOT)
                    chh.stopPulse()
                    val nowCaption = chh.caption
                    nowCaption.tag = t.c.key
                    nowCaption.text = when {
                        t.c.v2 -> "Always-on · no schedule feed"
                        else -> Epg.captionFor(Epg.cached(t.c.id)?.now)
                            ?: if (t.c.sonySports) t.c.subtitleHint.ifBlank { t.c.category }
                            else if (t.c.xtream) "StarShare · ${t.c.category}"
                            else if (t.c.portal) "${portalName(t.c.portalId)} · ${t.c.category}"
                            else "Programme guide on focus"
                    }
                    val nowCaptionMs = SystemClock.uptimeMillis()
                    if (captionLive.size > 400 && nowCaptionMs - lastCaptionPruneMs > 30_000L) {
                        lastCaptionPruneMs = nowCaptionMs
                        val it = captionLive.entries.iterator()
                        while (it.hasNext()) {
                            val list = it.next().value
                            list.removeAll { ref -> ref.get() == null }
                            if (list.isEmpty()) it.remove()
                        }
                    }
                    val watchers = captionLive.getOrPut(t.c.key) { mutableListOf() }
                    watchers.removeAll { it.get() == null || it.get() == nowCaption }
                    watchers.add(WeakReference(nowCaption))
                    val logo = chh.logo; val mono = chh.mono
                    val fallbackLogo = resolveChannelFallbackLogo(t.c)
                    val tileLogo = resolveChannelLogo(t.c)
                    fun showTileMono() {
                        logo.setImageDrawable(null); logo.visibility = View.GONE
                        mono.visibility = View.VISIBLE; mono.text = initials(t.c.name)
                        val ac = chAccent
                        chh.monoBg.orientation = GradientDrawable.Orientation.TL_BR
                        chh.monoBg.colors = intArrayOf(Ui.mix(ac, Color.WHITE, 0.22f), Accent.partner(ac))
                        chh.monoBg.setStroke((1 * dp).toInt().coerceAtLeast(1), Ui.alpha(Color.WHITE, 0.40f))
                    }
                    if (tileLogo.isBlank()) {
                        showTileMono()
                    } else {
                        mono.visibility = View.GONE; logo.visibility = View.VISIBLE
                        logo.load(tileLogo) {
                            size(220, 220); crossfade(false); placeholder(null)
                            listener(
                                onError = { _, _ ->
                                    if (v.tag == t.c.key && tileLogo != fallbackLogo && fallbackLogo.isNotBlank()) {
                                        logo.load(fallbackLogo) {
                                            size(220, 220); crossfade(false); placeholder(null)
                                            listener(onError = { _, _ ->
                                                if (v.tag == t.c.key) showTileMono()
                                            })
                                        }
                                    } else if (v.tag == t.c.key) {
                                        showTileMono()
                                    }
                                }
                            )
                        }
                    }
                    chh.fav.visibility = if (t.c.key in favs) View.VISIBLE else View.GONE
                    v.setOnFocusChangeListener { x, f ->
                        focusAnim(x, f, Ui.mix(chAccent, Accent.BRAND_LIGHT, 0.5f))
                        if (f) {
                            heroFilmFocus = false
                            if (tab != HeroRotation.HOME) {
                                val p = h.bindingAdapterPosition
                                if (p >= 0) setHero2(row.tiles.getOrNull(p + 1))
                            }
                            setHero(t)                          // debounces hero + hero2 together
                            if (channelsTab) scheduleSourceWarmup(t.c)
                            fetchGuide(t.c) { guide ->
                                if (nowCaption.tag == t.c.key) nowCaption.text = when {
                                    t.c.v2 -> "Always-on · no schedule feed"
                                    else -> Epg.captionFor(guide?.now)
                                        ?: if (t.c.sonySports) t.c.subtitleHint.ifBlank { t.c.category }
                                        else if (t.c.xtream) "StarShare · ${t.c.category}"
                                        else if (t.c.portal) "${portalName(t.c.portalId)} · ${t.c.category}"
                                        else "Programme information unavailable"
                                }
                            }
                        }
                    }
                    v.setOnClickListener {
                        shown = row.tiles.filterIsInstance<Tile.Ch>().map { it.c }; shownCat = row.title
                        play(shown.indexOfFirst { it.key == t.c.key })
                    }
                    v.setOnLongClickListener { toggleFav(t.c); true }
                }
                is Tile.Mv -> {
                    val ph = h as? PosterVH
                    if (row.landscape) {
                        val th = h as? TrendingVH
                        val rawUrl = t.m.background.ifEmpty { t.m.poster }
                        val fastUrl = StreamrApp.fastLandscapeCardUrl(rawUrl)
                        (th?.image ?: v.findViewById(R.id.trendingImage)).load(fastUrl) {
                            crossfade(false); size(528, 296); placeholder(null)
                        }
                        (th?.title ?: v.findViewById(R.id.trendingTitle)).text = t.m.name
                        (th?.meta ?: v.findViewById(R.id.trendingMeta)).text =
                            (listOf(t.m.year.takeIf { it.isNotEmpty() }, t.m.rating.takeIf { it.isNotEmpty() }?.let { "★ $it" })
                                .filterNotNull()).joinToString("  ·  ")
                        (th?.rank ?: v.findViewById(R.id.trendingRank)).text = "${(i + 1).toString().padStart(2, '0')}  TRENDING"
                    } else {
                        val img = ph?.poster ?: v.findViewById(R.id.poster)
                        val titleTv = ph?.posterTitle ?: v.findViewById(R.id.posterTitle)
                        val fallbackTv = ph?.posterName ?: v.findViewById(R.id.posterName)
                        val fastPoster = StreamrApp.fastPosterUrl(t.m.poster, constrainedDevice)
                        fallbackTv.text = t.m.name
                        img.tag = fastPoster
                        if (fastPoster.isBlank()) {
                            img.setImageDrawable(null)
                            fallbackTv.visibility = View.VISIBLE
                        } else {
                            fallbackTv.visibility = View.VISIBLE
                            img.load(fastPoster) {
                                crossfade(false)
                                size(if (constrainedDevice) 220 else 304, if (constrainedDevice) 318 else 440)
                                placeholder(null)
                                listener(
                                    onSuccess = { _, _ ->
                                        if (img.tag == fastPoster) fallbackTv.visibility = View.GONE
                                    },
                                    onError = { _, _ ->
                                        if (img.tag == fastPoster) fallbackTv.visibility = View.VISIBLE
                                    }
                                )
                            }
                        }
                        titleTv.text = t.m.name
                        titleTv.isSelected = false
                        (ph?.posterMeta ?: v.findViewById(R.id.posterMeta)).text = posterMetaText(t.m)
                        bindRailProgress(ph?.progressTrack, ph?.progressFill, row.title == CONTINUE, t.m)
                        v.contentDescription =
                            (listOf(t.m.name, t.m.year.takeIf { it.isNotEmpty() }, t.m.rating.takeIf { it.isNotEmpty() }?.let { "★ $it" })
                                .filterNotNull()).joinToString(" · ")
                        (ph?.posterRank ?: v.findViewById(R.id.posterRank)).apply {
                            visibility = if (i < 10 && row.title.startsWith("Trending", true)) View.VISIBLE else View.GONE
                            text = "${i + 1}"
                        }
                    }
                    v.setOnLongClickListener {
                        stopPreview()
                        if (!t.m.imdb.startsWith("dl:") && !t.m.imdb.startsWith("xtream_")) {
                            DetailActivity.open(this@MainActivity, t.m, provider = if (tab == 8) FrostProvider.OG.id else null)
                            true
                        } else false
                    }
                    v.setOnFocusChangeListener { x, f ->
                        focusAnim(x, f)
                        (ph?.posterTitle ?: v.findViewById<TextView>(R.id.posterTitle))?.isSelected = f
                        if (f) {
                            heroFilmFocus = true
                            val p = h.bindingAdapterPosition
                            if (p >= 0) {
                                setHero2(row.tiles.getOrNull(p + 1))
                                pendingPrefetchUrls = (1..2).mapNotNull { d ->
                                    (row.tiles.getOrNull(p + d) as? Tile.Mv)?.m?.background?.takeIf { it.isNotBlank() }
                                }
                            }
                            setHero(t)
                        }
                    }
                    v.setOnClickListener {
                        stopPreview()
                        when {
                            t.m.imdb.startsWith("dl:") -> {
                                val dlId = t.m.imdb.removePrefix("dl:")
                                val entry = VodDownloads.list(this@MainActivity).firstOrNull { it.id == dlId }
                                when {
                                    entry != null && entry.isReadyVerified() -> {
                                        MoviePlayerActivity.open(
                                            this@MainActivity, t.m,
                                            season = entry.season, episode = entry.episode,
                                            episodes = emptyList(),
                                            provider = FrostProvider.OG.id,
                                            directUrls = listOf(android.net.Uri.fromFile(entry.file()).toString()),
                                            directLabels = listOf("Downloaded · ${entry.quality.ifBlank { "Offline" }}")
                                        )
                                    }
                                    entry != null && (entry.isFailed || entry.status == VodDownloads.STATUS_COMPLETED) -> showDownloadsDialog()
                                    entry != null -> Toast.makeText(this@MainActivity, entry.statusLabel(), Toast.LENGTH_SHORT).show()
                                    else -> Toast.makeText(this@MainActivity, "Download not found.", Toast.LENGTH_SHORT).show()
                                }
                            }
                            t.m.imdb.startsWith("xtream_vod:") -> playXtreamVod(t.m)
                            t.m.imdb.startsWith("xtream_series:") -> openXtreamSeriesEpisodes(t.m)
                            t.m.tmdb > 0 -> {
                                val preferred = FrostProvider.OG.id
                                Movies.saveTitle(prefs, t.m)
                                MoviePlayerActivity.open(
                                    this@MainActivity, t.m,
                                    season = if (t.m.isSeries) 1 else 0,
                                    episode = if (t.m.isSeries) 1 else 0,
                                    episodes = emptyList(),
                                    provider = preferred
                                )
                            }
                            else -> {
                                val preferred = if (tab == 8 || (searchShown && searchScope == SearchScope.OG)) FrostProvider.OG.id else null
                                DetailActivity.open(this@MainActivity, t.m, provider = preferred)
                            }
                        }
                    }
                    v.setOnLongClickListener {
                        if (!t.m.imdb.startsWith("dl:") && !t.m.imdb.startsWith("xtream_")) {
                            val preferred = if (tab == 8 || (searchShown && searchScope == SearchScope.OG)) FrostProvider.OG.id else null
                            DetailActivity.open(this@MainActivity, t.m, provider = preferred)
                            true
                        } else false
                    }
                }
                is Tile.Action -> {
                    v.isFocusable = true; v.isClickable = true
                    val baseFill = if (t.active) FlixColors.PILL else FlixColors.CARD
                    val baseStroke = if (t.active) FlixColors.PILL_HI else 0x55FFFFFF
                    v.background = Ui.pill(dp, baseFill, 20f).apply {
                        setStroke((1 * dp).toInt().coerceAtLeast(1), baseStroke)
                    }
                    v.foreground = getDrawable(R.drawable.flix_ring)
                    val hint = v.findViewById<TextView>(R.id.hintText).apply {
                        text = t.label
                        setTextColor(if (t.active) 0xFFFFFFFF.toInt() else FlixColors.PAPER)
                        typeface = fSemi
                    }
                    v.setOnFocusChangeListener { x, f ->
                        focusAnim(x, f)
                        (x.background as? GradientDrawable)?.apply {
                            setColor(if (f) FlixColors.PILL else baseFill)
                            setStroke((if (f) 2 * dp else 1 * dp).toInt().coerceAtLeast(1), if (f) 0xFFFFFFFF.toInt() else baseStroke)
                        }
                        hint.setTextColor(if (f || t.active) 0xFFFFFFFF.toInt() else FlixColors.PAPER)
                    }
                    v.setOnClickListener { t.onClick() }
                }
                is Tile.Skeleton -> {
                    v.isFocusable = false; v.isClickable = false
                    v.setOnFocusChangeListener(null)
                    v.setOnClickListener(null)
                    (h as? SkelVH)?.startBreath()
                }
                else -> {
                    v.isFocusable = false; v.isClickable = false
                    v.background = Ui.pill(dp, FlixColors.CARD, 20f)
                    v.setOnFocusChangeListener(null)
                    v.setOnClickListener(null)
                    v.findViewById<TextView>(R.id.hintText).apply {
                        setTextColor(FlixColors.DIM)
                        typeface = fRegular
                        text = when {
                            row.title.startsWith("Trending", true) && trendingFailed -> "Trending titles will appear when the catalogue is available."
                            row.title.startsWith("Trending", true) -> "Loading titles from the native catalogue…"
                            else -> "Hold OK on any channel to keep it here"
                        }
                    }
                }
            }
        }
    }

    private val tilePool = RecyclerView.RecycledViewPool().apply {
        setMaxRecycledViews(0, 18); setMaxRecycledViews(1, 20); setMaxRecycledViews(3, 10); setMaxRecycledViews(4, 8); setMaxRecycledViews(5, 8)
    }
    private inner class RowVH(v: View) : VH(v) {
        val title: TextView = v.findViewById(R.id.rowTitle)
        val count: TextView = v.findViewById(R.id.rowCount)
        val rv: RecyclerView = v.findViewById(R.id.rowList)
    }
    private val rowAdapter = object : RecyclerView.Adapter<VH>() {
        override fun getItemCount() = adapterRows.size
        override fun onCreateViewHolder(p: ViewGroup, t: Int): VH {
            val v = LayoutInflater.from(p.context).inflate(R.layout.item_row, p, false)
            HomeChrome.styleRow(v, compact, dp)
            val holder = RowVH(v)
            holder.rv.apply {
                layoutManager = SnapLayoutManager(this@MainActivity, RecyclerView.HORIZONTAL)
                setHasFixedSize(true)
                itemAnimator = null
                overScrollMode = View.OVER_SCROLL_NEVER
                isNestedScrollingEnabled = false
                setItemViewCacheSize(if (constrainedDevice) 2 else 4)
                (layoutManager as LinearLayoutManager).initialPrefetchItemCount = if (constrainedDevice) 3 else 5
                setRecycledViewPool(tilePool)
                addOnScrollListener(object : RecyclerView.OnScrollListener() {
                    override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                        if (newState != RecyclerView.SCROLL_STATE_IDLE) {
                            // Stop hero WebView compositor immediately during horizontal shelf scrolling.
                            stopPreview(destroyWebView = false)
                        }
                    }
                })
            }
            return holder
        }
        override fun onBindViewHolder(h: VH, i: Int) {
            val row = adapterRows.getOrNull(i) ?: return
            val rh = h as? RowVH ?: return
            val v = h.itemView
            rh.title.text = row.title
            val n = row.tiles.count { it is Tile.Ch || it is Tile.Mv }
            rh.count.text = if (n > 0) n.toString() else ""
            rh.count.visibility = if (n > 0) View.VISIBLE else View.GONE
            val cur = rh.rv.adapter as? TileAdapter
            val ad = if (cur != null && cur.row === row) cur else TileAdapter(row).also { rh.rv.swapAdapter(it, false) }
            inner[i] = ad
            v.animate().cancel(); v.translationY = 0f; v.alpha = 1f
            val a = if (rowsView.hasFocus()) 0.45f else 1f
            rh.title.alpha = a; rh.count.alpha = a
        }
    }
}
