package com.aktv.app

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.res.ResourcesCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.aktv.app.remote.CinemaRemoteKeyMap
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure filtering rules shared by CinemaHomeActivity & unit tests.
 */
object CinemaFilters {
    enum class Tab(val label: String) {
        DISCOVER("Discover"),
        MOVIES("Movies"),
        SERIES("Series"),
        WATCHLIST("Watchlist")
    }

    enum class FilterChip(val label: String) {
        ALL("All"),
        UHD_HDR("4K HDR"),
        HINDI("Hindi Dubbed"),
        INDIAN("Indian Cinema"),
        TOP_RATED("Top Rated")
    }

    fun shelvesFor(tab: Tab, chip: FilterChip): List<Movies.Shelf> {
        val base = when (tab) {
            Tab.MOVIES -> Movies.MOVIE_SHELVES
            Tab.SERIES -> Movies.SERIES_SHELVES
            Tab.DISCOVER -> listOf(
                Movies.MOVIE_SHELVES.first(), // Trending Now
                Movies.MOVIE_SHELVES.first { it.catalog == "og_regional_hi_mv" },
                Movies.SERIES_SHELVES.first(), // Trending Series Today
                Movies.MOVIE_SHELVES.first { it.catalog == "imdbRating" },
                Movies.SERIES_SHELVES.first { it.catalog == "og_regional_hi_tv" },
                Movies.MOVIE_SHELVES.first { it.genre == "Sci-Fi" }
            )
            Tab.WATCHLIST -> emptyList()
        }
        if (tab != Tab.MOVIES && tab != Tab.SERIES) return base
        return when (chip) {
            FilterChip.ALL -> base.take(8)
            FilterChip.UHD_HDR -> base.filter {
                it.catalog == "trending_day" || it.catalog == "now_playing" ||
                    it.catalog == "popular_mv" || it.catalog == "popular_tv" ||
                    it.genre in listOf("Sci-Fi", "Action", "Adventure")
            }.ifEmpty { base.take(4) }
            FilterChip.HINDI -> base.filter {
                it.catalog.contains("regional_hi") || it.catalog.contains("hotstar") ||
                    it.catalog.contains("zee5") || it.catalog.contains("sonyliv") ||
                    it.catalog.contains("prime")
            }.ifEmpty { base.take(4) }
            FilterChip.INDIAN -> base.filter {
                it.catalog.contains("regional_hi") || it.catalog.contains("regional_ta_te") ||
                    it.catalog.contains("hotstar") || it.catalog.contains("zee5") ||
                    it.catalog.contains("sonyliv")
            }.ifEmpty { base.take(4) }
            FilterChip.TOP_RATED -> base.filter {
                it.catalog == "imdbRating" || it.catalog == "top" || it.catalog == "trending_day"
            }.ifEmpty { base.take(4) }
        }
    }
}

/**
 * STREAMR Cinema — dedicated Movie-Only TV launcher (`cinemaArm32` / `cinemaArm64`).
 *
 * Features:
 *  - Exactly 4 tabs: Discover · Movies · Series · Watchlist + Voice Search & Settings
 *  - Gold `CINEMA` badge distinguishing Movie-Only edition from Full TV
 *  - Zero Live TV / EPG / IPTV / Stalker references or background warming overhead
 *  - Direct reuse of `MoviePlayerActivity` (with automatic `elst` audio sync), `DetailActivity`,
 *    `Movies` TMDB shelves, `VoiceSearchHelper`, `StreamrApp` RGB_565 image pipeline, and `VodIoPool`
 */
class CinemaHomeActivity : Activity() {

    companion object {
        private const val REQ_VOICE_SEARCH = 4107
        private const val COLOR_ABYSS = 0xFF070709.toInt()
        private const val COLOR_SURFACE = 0xFF111115.toInt()
        private const val COLOR_SURFACE_HI = 0xFF191920.toInt()
        private const val COLOR_ACCENT = 0xFFE8B86D.toInt() // Aura Champagne Gold primary accent
        private const val COLOR_CORAL = 0xFFFF6B4A.toInt() // Aura Molten Coral cinema highlight
        private const val COLOR_GREEN = 0xFF2DD4A0.toInt()
        private const val COLOR_TEXT = 0xFFF7F5F0.toInt()
        private const val COLOR_DIM = 0xFFA8A59E.toInt()
        private const val COLOR_FAINT_AA = 0xFF8B877E.toInt()
        private const val COLOR_BORDER = 0x2EE8B86D.toInt()
    }

    private val ui = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("aktv", Context.MODE_PRIVATE) }
    private val dp by lazy { resources.displayMetrics.density }
    private val constrained by lazy { StreamrApp.isMemoryConstrained(this) }
    private val loadSeq = AtomicInteger(0)
    private val executor = Executors.newFixedThreadPool(2) { r ->
        Thread(null, r, "streamr-cinema-io", 256L * 1024L).apply { isDaemon = true }
    }

    private var activeTab: CinemaFilters.Tab = CinemaFilters.Tab.DISCOVER
    private var activeFilter: CinemaFilters.FilterChip = CinemaFilters.FilterChip.ALL
    private var heroTitle: Movies.Title? = null
    private var heroCarouselPool: List<Movies.Title> = emptyList()
    private val carouselCards = mutableListOf<FrameLayout>()
    private var renderedCarouselKeys: List<String> = emptyList()
    private var activeDialog: Dialog? = null
    private var trailerWebView: android.webkit.WebView? = null
    private var trailerMuted = false
    private var trailerToken = 0
    private var activityResumed = false
    private var heroScrolledAway = false
    private val trailerPolicy = TrailerFallbackPolicy()
    private val trailerRunnable = Runnable { startCinemaHeroTrailer() }

    private val tabButtons = LinkedHashMap<CinemaFilters.Tab, TextView>()
    private val filterButtons = LinkedHashMap<CinemaFilters.FilterChip, TextView>()

    private lateinit var heroBackdrop: ImageView
    private lateinit var heroTrailerHost: FrameLayout
    private lateinit var heroTrailerBadge: TextView
    private lateinit var heroMuteBtn: TextView
    private lateinit var heroCarouselStrip: LinearLayout
    private lateinit var heroTitleView: TextView
    private lateinit var heroMetaView: TextView
    private lateinit var heroDescView: TextView
    private lateinit var heroPlayBtn: TextView
    private lateinit var heroDetailBtn: TextView
    private lateinit var heroWatchlistBtn: TextView
    private lateinit var heroContainer: FrameLayout
    private lateinit var filterScroll: HorizontalScrollView
    private lateinit var shelvesContainer: LinearLayout
    private lateinit var statusLine: TextView
    private lateinit var mainScroll: ScrollView

    private val soraBold by lazy { ResourcesCompat.getFont(this, R.font.sora_bold) }
    private val soraSemi by lazy { ResourcesCompat.getFont(this, R.font.sora_semibold) }
    private val rajdhaniBold by lazy { ResourcesCompat.getFont(this, R.font.rajdhani_bold) }
    private val manrope by lazy { ResourcesCompat.getFont(this, R.font.manrope_var) }

    internal fun currentTab(): CinemaFilters.Tab = activeTab
    internal fun currentFilter(): CinemaFilters.FilterChip = activeFilter

    private fun px(v: Int): Int = (v * dp).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashLog.install(this)
        // Configure TMDB disk cache without triggering any Live TV / EPG / Stalker / IPTV work.
        Movies.diskDir = cacheDir.resolve("tmdb").apply { mkdirs() }
        buildUi()
        selectTab(CinemaFilters.Tab.DISCOVER, focusHero = false)
    }

    override fun onPause() {
        activityResumed = false
        stopCinemaHeroTrailer(destroy = true)
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        heroTitle?.let { t ->
            updateHeroWatchlistButton(t)
            if (heroContainer.visibility == View.VISIBLE && !heroScrolledAway && t.tmdb > 0) {
                ui.removeCallbacks(trailerRunnable)
                ui.postDelayed(trailerRunnable, if (constrained) 2200L else 1400L)
            }
        }
        if (activeTab == CinemaFilters.Tab.WATCHLIST) {
            reloadContent()
        }
    }

    override fun onDestroy() {
        activityResumed = false
        loadSeq.incrementAndGet()
        stopCinemaHeroTrailer(destroy = true)
        runCatching { activeDialog?.dismiss() }
        executor.shutdownNow()
        ui.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_RUNNING_LOW) {
            stopCinemaHeroTrailer(destroy = true)
        }
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_ABYSS)
        }

        // Top Navigation Bar (STREAMR CINEMA lockup · 4 tabs · Voice Search & Settings)
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(28), px(16), px(28), px(12))
            setBackgroundColor(0xE6070709.toInt())
        }

        // Brand Lockup: STREAMR + Gold CINEMA badge
        val brandGroup = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, px(24), 0)
        }
        val lockupRes = resources.getIdentifier("streamr_cinema_lockup", "drawable", packageName)
        if (lockupRes != 0) {
            brandGroup.addView(ImageView(this).apply {
                setImageResource(lockupRes)
                scaleType = ImageView.ScaleType.FIT_CENTER
                contentDescription = "STREAMR Cinema"
            }, LinearLayout.LayoutParams(px(164), px(38)))
        } else {
            brandGroup.addView(TextView(this).apply {
                text = "STREAMR"
                textSize = 18f
                typeface = rajdhaniBold
                letterSpacing = 0.14f
                setTextColor(COLOR_TEXT)
            })
            brandGroup.addView(TextView(this).apply {
                text = "CINEMA"
                textSize = 10f
                typeface = soraBold
                letterSpacing = 0.12f
                setTextColor(COLOR_CORAL)
                background = GradientDrawable().apply {
                    cornerRadius = 99f * dp
                    setColor(0x22F5B942)
                    setStroke(px(1).coerceAtLeast(1), COLOR_CORAL)
                }
                setPadding(px(8), px(3), px(8), px(3))
            }, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = px(8) })
        }
        topBar.addView(brandGroup)

        // Centered 4-tab pill bar (Discover · Movies · Series · Watchlist)
        val tabStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = 99f * dp
                setColor(COLOR_SURFACE)
                setStroke(px(1).coerceAtLeast(1), COLOR_BORDER)
            }
            setPadding(px(4), px(4), px(4), px(4))
        }
        for (tab in CinemaFilters.Tab.values()) {
            val btn = TextView(this).apply {
                text = tab.label
                textSize = 13f
                typeface = soraSemi
                gravity = Gravity.CENTER
                isFocusable = true
                isClickable = true
                setPadding(px(18), px(8), px(18), px(8))
                setOnClickListener { selectTab(tab, focusHero = false) }
                setOnFocusChangeListener { _, focused -> styleTabButton(this, tab == activeTab, focused) }
            }
            tabButtons[tab] = btn
            tabStrip.addView(btn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = px(2) })
        }
        val tabWrapper = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(tabStrip)
        }
        topBar.addView(tabWrapper, LinearLayout.LayoutParams(0, -2, 1f))

        // Right utility buttons: Voice Search & Settings
        val voiceBtn = makeIconPill("🎤  Search", "Voice or keyboard search") { openSearchDialog() }
        val settingsBtn = makeIconPill("⚙", "Cinema settings") { openSettingsDialog() }
        topBar.addView(voiceBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = px(8) })
        topBar.addView(settingsBtn, LinearLayout.LayoutParams(-2, -2))
        root.addView(topBar)

        // Scrollable Body (Hero + Filter Chips + Shelves)
        mainScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            setBackgroundColor(COLOR_ABYSS)
        }
        mainScroll.viewTreeObserver.addOnScrollChangedListener {
            val threshold = (heroContainer.height.takeIf { it > 0 } ?: px(305)) * 0.55f
            val away = mainScroll.scrollY > threshold
            if (away != heroScrolledAway) {
                heroScrolledAway = away
                if (away) {
                    stopCinemaHeroTrailer(destroy = false)
                } else if (activityResumed && heroContainer.visibility == View.VISIBLE && (heroTitle?.tmdb ?: 0) > 0) {
                    ui.removeCallbacks(trailerRunnable)
                    ui.postDelayed(trailerRunnable, if (constrained) 2200L else 1400L)
                }
            }
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, px(36))
        }

        // Full-bleed JioHotstar Hero Stage with auto-playing trailer + mini-thumbnail carousel
        heroContainer = FrameLayout(this).apply {
            setBackgroundColor(COLOR_ABYSS)
        }
        heroBackdrop = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            alpha = 0.85f
        }
        heroContainer.addView(heroBackdrop, FrameLayout.LayoutParams(-1, -1))
        heroTrailerHost = FrameLayout(this).apply {
            alpha = 0f
            visibility = View.GONE
        }
        heroContainer.addView(heroTrailerHost, FrameLayout.LayoutParams(-1, -1))
        heroContainer.addView(View(this).apply {
            background = getDrawable(R.drawable.jio_hero_scrim)
        }, FrameLayout.LayoutParams(-1, -1))
        heroTrailerBadge = TextView(this).apply {
            text = "●  TRAILER"
            textSize = 10f
            typeface = soraBold
            letterSpacing = 0.14f
            setTextColor(COLOR_ACCENT)
            background = getDrawable(R.drawable.monolith_glass_pill)
            setPadding(px(10), px(4), px(10), px(4))
            visibility = View.GONE
        }
        heroContainer.addView(heroTrailerBadge, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply {
            topMargin = px(16); rightMargin = px(28)
        })

        // Bottom-right JioHotstar speaker mute toggle + mini-thumbnail carousel strip
        val rightDock = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
        }
        heroMuteBtn = makeActionPill("🔊  Mute", primary = false) {
            trailerMuted = !trailerMuted
            heroMuteBtn.text = if (trailerMuted) "🔇  Unmute" else "🔊  Mute"
            runCatching { trailerWebView?.evaluateJavascript(TrailerFallbackPolicy.buildMuteScript(trailerMuted), null) }
        }.apply {
            textSize = 11f
            setPadding(px(12), px(6), px(12), px(6))
            visibility = View.GONE
        }
        rightDock.addView(heroMuteBtn, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = px(8) })
        heroCarouselStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        rightDock.addView(heroCarouselStrip)

        val heroText = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(32), px(22), px(32), px(22))
        }
        val badgesRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        badgesRow.addView(TextView(this).apply {
            text = "4K · DOLBY"
            textSize = 10f
            typeface = soraBold
            letterSpacing = 0.12f
            setTextColor(COLOR_ABYSS)
            background = GradientDrawable().apply {
                cornerRadius = 99f * dp
                setColor(COLOR_CORAL)
            }
            setPadding(px(10), px(3), px(10), px(3))
        }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = px(8) })
        badgesRow.addView(TextView(this).apply {
            text = "HINDI · ENGLISH"
            textSize = 10f
            typeface = soraBold
            letterSpacing = 0.12f
            setTextColor(COLOR_ACCENT)
            background = GradientDrawable().apply {
                cornerRadius = 99f * dp
                setColor(0x22E8B86D)
                setStroke(px(1).coerceAtLeast(1), 0x88E8B86D.toInt())
            }
            setPadding(px(10), px(3), px(10), px(3))
        })
        heroText.addView(badgesRow)

        heroTitleView = TextView(this).apply {
            text = "STREAMR Cinema"
            textSize = 32f
            typeface = soraBold
            setTextColor(COLOR_TEXT)
            maxLines = 2
            setPadding(0, px(10), 0, px(4))
        }
        heroText.addView(heroTitleView)

        heroMetaView = TextView(this).apply {
            text = "Pure cinema interface · Zero Live TV / EPG clutter · Auto audio sync"
            textSize = 12.5f
            typeface = manrope
            setTextColor(COLOR_DIM)
            maxLines = 1
        }
        heroText.addView(heroMetaView)

        heroDescView = TextView(this).apply {
            text = "Instant 4K playback with automatic Hindi & English audio synchronization."
            textSize = 13f
            typeface = manrope
            setTextColor(COLOR_DIM)
            maxLines = 2
            setPadding(0, px(6), 0, px(16))
        }
        heroText.addView(heroDescView, LinearLayout.LayoutParams(px(480), -2))

        val heroActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        heroPlayBtn = makeActionPill("▶  Watch Now", primary = true) {
            stopCinemaHeroTrailer(destroy = true)
            heroTitle?.let { playTitle(it) }
        }
        heroDetailBtn = makeActionPill("ⓘ  Trailer & Info", primary = false) {
            stopCinemaHeroTrailer(destroy = true)
            heroTitle?.let { DetailActivity.open(this, it) }
        }
        heroWatchlistBtn = makeActionPill("+", primary = false) {
            heroTitle?.let { t ->
                val added = CinemaWatchlist.toggle(this, t)
                updateHeroWatchlistButton(t)
                Toast.makeText(
                    this,
                    if (added) "Added ${t.name} to Watchlist" else "Removed ${t.name} from Watchlist",
                    Toast.LENGTH_SHORT
                ).show()
                if (activeTab == CinemaFilters.Tab.WATCHLIST) reloadContent()
            }
        }
        heroActions.addView(heroPlayBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = px(10) })
        heroActions.addView(heroWatchlistBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = px(10) })
        heroActions.addView(heroDetailBtn, LinearLayout.LayoutParams(-2, -2))
        heroText.addView(heroActions)

        heroContainer.addView(heroText, FrameLayout.LayoutParams(-1, -1))
        // Add rightDock above heroText so mute & carousel strip stay clickable and clear of the text layer.
        heroContainer.addView(rightDock, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
            rightMargin = px(28); bottomMargin = px(18)
        })
        content.addView(heroContainer, LinearLayout.LayoutParams(-1, px(305)))

        // Filter Chip Strip (visible on Movies & Series tabs, mirrors wireframe 03 panel 2)
        val filterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(28), px(14), px(28), px(6))
        }
        for (chip in CinemaFilters.FilterChip.values()) {
            val btn = TextView(this).apply {
                text = chip.label
                textSize = 12f
                typeface = soraSemi
                isFocusable = true
                isClickable = true
                setPadding(px(14), px(7), px(14), px(7))
                setOnClickListener {
                    activeFilter = chip
                    refreshFilterStyles()
                    reloadContent()
                }
                setOnFocusChangeListener { _, focused ->
                    styleFilterChip(this, chip == activeFilter, focused)
                }
            }
            filterButtons[chip] = btn
            filterRow.addView(btn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = px(8) })
        }
        filterScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(filterRow)
            visibility = View.GONE
        }
        content.addView(filterScroll)

        statusLine = TextView(this).apply {
            textSize = 12f
            typeface = manrope
            setTextColor(COLOR_FAINT_AA)
            setPadding(px(28), px(10), px(28), px(4))
            visibility = View.GONE
        }
        content.addView(statusLine)

        shelvesContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, px(6), 0, 0)
        }
        content.addView(shelvesContainer)

        mainScroll.addView(content)
        root.addView(mainScroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
    }

    private fun makeIconPill(label: String, desc: String, onClick: () -> Unit) = TextView(this).apply {
        text = label
        contentDescription = desc
        textSize = 12.5f
        typeface = soraSemi
        setTextColor(COLOR_TEXT)
        isFocusable = true
        isClickable = true
        gravity = Gravity.CENTER
        setPadding(px(14), px(8), px(14), px(8))
        fun style(focused: Boolean) {
            background = GradientDrawable().apply {
                cornerRadius = 99f * dp
                setColor(if (focused) COLOR_SURFACE_HI else COLOR_SURFACE)
                setStroke(px(if (focused) 2 else 1).coerceAtLeast(1), if (focused) COLOR_ACCENT else COLOR_BORDER)
            }
        }
        style(false)
        setOnFocusChangeListener { _, f -> style(f) }
        setOnClickListener { onClick() }
    }

    private fun makeActionPill(label: String, primary: Boolean, onClick: () -> Unit) = TextView(this).apply {
        text = label
        textSize = 13f
        typeface = soraBold
        isFocusable = true
        isClickable = true
        gravity = Gravity.CENTER
        setPadding(px(20), px(10), px(20), px(10))
        fun style(focused: Boolean) {
            setTextColor(if (primary) COLOR_ABYSS else COLOR_TEXT)
            background = GradientDrawable().apply {
                cornerRadius = 99f * dp
                setColor(
                    when {
                        primary -> COLOR_CORAL
                        focused -> COLOR_SURFACE_HI
                        else -> 0x33FFFFFF
                    }
                )
                setStroke(
                    px(if (focused) 2 else 1).coerceAtLeast(1),
                    if (focused) COLOR_ACCENT else if (primary) COLOR_CORAL else 0x55FFFFFF
                )
            }
            scaleX = if (focused) 1.04f else 1f
            scaleY = if (focused) 1.04f else 1f
        }
        style(false)
        setOnFocusChangeListener { _, f -> style(f) }
        setOnClickListener { onClick() }
    }

    private fun styleTabButton(btn: TextView, selected: Boolean, focused: Boolean) {
        btn.setTextColor(if (selected) COLOR_ABYSS else COLOR_DIM)
        btn.background = GradientDrawable().apply {
            cornerRadius = 99f * dp
            setColor(
                when {
                    selected -> COLOR_CORAL
                    focused -> COLOR_SURFACE_HI
                    else -> Color.TRANSPARENT
                }
            )
            if (focused && !selected) {
                setStroke(px(2).coerceAtLeast(1), COLOR_ACCENT)
            } else if (focused && selected) {
                setStroke(px(2).coerceAtLeast(1), COLOR_TEXT)
            }
        }
    }

    private fun styleFilterChip(btn: TextView, selected: Boolean, focused: Boolean) {
        btn.setTextColor(if (selected) COLOR_ABYSS else if (focused) COLOR_TEXT else COLOR_DIM)
        btn.background = GradientDrawable().apply {
            cornerRadius = 99f * dp
            setColor(
                when {
                    selected -> COLOR_CORAL
                    focused -> COLOR_SURFACE_HI
                    else -> COLOR_SURFACE
                }
            )
            setStroke(
                px(if (focused) 2 else 1).coerceAtLeast(1),
                when {
                    focused -> COLOR_ACCENT
                    selected -> COLOR_CORAL
                    else -> COLOR_BORDER
                }
            )
        }
    }

    private fun refreshTabStyles() {
        for ((tab, btn) in tabButtons) {
            styleTabButton(btn, tab == activeTab, btn.hasFocus())
        }
    }

    private fun refreshFilterStyles() {
        for ((chip, btn) in filterButtons) {
            styleFilterChip(btn, chip == activeFilter, btn.hasFocus())
        }
    }

    internal fun selectTab(tab: CinemaFilters.Tab, focusHero: Boolean = false) {
        activeTab = tab
        if (tab != CinemaFilters.Tab.MOVIES && tab != CinemaFilters.Tab.SERIES) {
            activeFilter = CinemaFilters.FilterChip.ALL
        }
        refreshTabStyles()
        refreshFilterStyles()
        filterScroll.visibility = if (tab == CinemaFilters.Tab.MOVIES || tab == CinemaFilters.Tab.SERIES) View.VISIBLE else View.GONE
        heroContainer.visibility = if (tab == CinemaFilters.Tab.WATCHLIST) View.GONE else View.VISIBLE
        if (tab == CinemaFilters.Tab.WATCHLIST) {
            stopCinemaHeroTrailer(destroy = true)
        }
        heroScrolledAway = false
        mainScroll.scrollTo(0, 0)
        reloadContent()
        if (focusHero && heroContainer.visibility == View.VISIBLE) {
            heroPlayBtn.post { heroPlayBtn.requestFocus() }
        }
    }

    private fun titleIdentity(t: Movies.Title?): String = if (t == null) "" else "${t.type}:${t.tmdb}"

    private fun updateHero(title: Movies.Title) {
        if (titleIdentity(heroTitle) != titleIdentity(title)) {
            stopCinemaHeroTrailer(destroy = false)
        }
        heroTitle = title
        heroTitleView.text = title.name
        heroMetaView.text = JioHotstarFormat.metadataLine(
            year = title.year,
            runtime = title.runtime,
            genre = title.genres.take(2).joinToString(" | "),
            rating = title.rating,
            isSeries = title.isSeries
        )
        heroDescView.text = title.description.ifBlank { "Instant 4K playback with automatic Hindi & English audio sync." }
        updateHeroWatchlistButton(title)
        val bgUrl = StreamrApp.fastLandscapeCardUrl(title.background.ifBlank { title.poster })
        if (bgUrl.isNotBlank()) {
            heroBackdrop.load(bgUrl) {
                crossfade(false)
            }
        }
        renderCinemaCarousel(title)
        if (activityResumed && !heroScrolledAway && title.tmdb > 0 && heroContainer.visibility == View.VISIBLE) {
            ui.removeCallbacks(trailerRunnable)
            ui.postDelayed(trailerRunnable, if (constrained) 2200L else 1400L)
        }
    }

    private fun renderCinemaCarousel(active: Movies.Title) {
        if (heroCarouselPool.size < 2) {
            heroCarouselStrip.visibility = View.GONE
            return
        }
        val pool = heroCarouselPool.take(5)
        val keys = pool.map { titleIdentity(it) }
        if (keys != renderedCarouselKeys) {
            renderedCarouselKeys = keys
            carouselCards.clear()
            heroCarouselStrip.removeAllViews()
            for (item in pool) {
                val itemKey = titleIdentity(item)
                val card = FrameLayout(this).apply {
                    isFocusable = true
                    isClickable = true
                    clipToOutline = true
                    contentDescription = item.name
                    Ui.clipRounded(this, 6f)
                    setOnClickListener { updateHero(item) }
                    setOnFocusChangeListener { v, f ->
                        if (f && titleIdentity(heroTitle) != itemKey) {
                            updateHero(item)
                        }
                        styleCinemaCarousel(titleIdentity(heroTitle), focusedCard = if (f) v else null)
                    }
                }
                val thumb = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
                val url = StreamrApp.fastLandscapeCardUrl(item.background.ifBlank { item.poster })
                if (url.isNotBlank()) thumb.load(url) { crossfade(false); size(160, 92) }
                card.addView(thumb, FrameLayout.LayoutParams(-1, -1))
                val bar = View(this).apply {
                    tag = "progressBar"
                    setBackgroundColor(COLOR_ACCENT)
                    visibility = View.INVISIBLE
                }
                card.addView(bar, FrameLayout.LayoutParams(-1, px(2).coerceAtLeast(2), Gravity.BOTTOM))
                carouselCards += card
                heroCarouselStrip.addView(card, LinearLayout.LayoutParams(px(62), px(35)).apply { marginStart = px(6) })
            }
        }
        heroCarouselStrip.visibility = View.VISIBLE
        styleCinemaCarousel(titleIdentity(active))
    }

    private fun styleCinemaCarousel(activeKey: String, focusedCard: View? = null) {
        val pool = heroCarouselPool.take(5)
        for (i in carouselCards.indices) {
            val card = carouselCards[i]
            val item = pool.getOrNull(i) ?: continue
            val selected = titleIdentity(item) == activeKey
            val focused = focusedCard === card || card.isFocused
            card.foreground = GradientDrawable().apply {
                cornerRadius = 6f * dp
                setColor(Color.TRANSPARENT)
                setStroke(
                    px(if (focused || selected) 2 else 1).coerceAtLeast(1),
                    when {
                        focused -> COLOR_TEXT
                        selected -> COLOR_ACCENT
                        else -> 0x55FFFFFF
                    }
                )
            }
            card.alpha = if (selected || focused) 1f else 0.6f
            card.findViewWithTag<View>("progressBar")?.visibility = if (selected) View.VISIBLE else View.INVISIBLE
        }
    }

    @android.annotation.SuppressLint("AddJavascriptInterface")
    private fun startCinemaHeroTrailer() {
        val m = heroTitle ?: return
        if (!activityResumed || heroScrolledAway || isFinishing || isDestroyed || heroContainer.visibility != View.VISIBLE || m.tmdb <= 0) return
        if (!JioHotstarFormat.canAutoSpawnTrailer()) return
        if (constrained) {
            val am = getSystemService(android.content.Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
            if (am != null) {
                val mi = android.app.ActivityManager.MemoryInfo()
                runCatching { am.getMemoryInfo(mi) }
                if (mi.lowMemory || (mi.availMem in 1L..(260L * 1024L * 1024L))) return
            }
        }
        val mKey = titleIdentity(m)
        val token = ++trailerToken
        val immediateKey = m.trailerKey.takeIf { JioHotstarFormat.isValidTrailerKey(it) }
        if (immediateKey != null) {
            playCinemaTrailerKey(immediateKey, token)
            return
        }
        executor.execute {
            val ytKey = runCatching { Movies.trailerKey(m.type, m.tmdb) }.getOrNull()
                ?.takeIf { JioHotstarFormat.isValidTrailerKey(it) }
            ui.post {
                if (token == trailerToken && titleIdentity(heroTitle) == mKey && ytKey != null) {
                    playCinemaTrailerKey(ytKey, token)
                }
            }
        }
    }

    @android.annotation.SuppressLint("AddJavascriptInterface")
    private fun playCinemaTrailerKey(key: String, token: Int) {
        if (!activityResumed || heroScrolledAway || isFinishing || isDestroyed || !trailerPolicy.shouldAttempt(key)) return
        val html = JioHotstarFormat.buildYouTubeHtml(
            key,
            muted = trailerMuted,
            timeoutMs = if (constrained) 11_000 else 8_000,
            ambientCrop = true,
            loop = false
        ) ?: return
        val wv = trailerWebView ?: JioHotstarFormat.createTrailerWebView(this).also { created ->
            trailerWebView = created
            heroTrailerHost.addView(created, FrameLayout.LayoutParams(-1, -1))
        }
        val settled = java.util.concurrent.atomic.AtomicBoolean(false)
        runCatching { wv.stopLoading() }
        runCatching { wv.onResume() }
        // Keep WebView host VISIBLE (alpha=0) while loading so Chromium lays it out at full hero dimensions.
        heroTrailerHost.animate().cancel()
        heroTrailerHost.alpha = 0f
        heroTrailerHost.visibility = View.VISIBLE
        runCatching { wv.removeJavascriptInterface("AktvTrailer") }
        wv.addJavascriptInterface(object {
            @android.webkit.JavascriptInterface
            fun onPlaying() {
                ui.post {
                    if (!activityResumed || heroScrolledAway || token != trailerToken || trailerWebView !== wv) return@post
                    settled.set(true)
                    trailerPolicy.markSucceeded(key)
                    heroTrailerHost.visibility = View.VISIBLE
                    heroTrailerHost.animate().alpha(1f).setDuration(420).start()
                    heroTrailerBadge.visibility = View.VISIBLE
                    heroMuteBtn.text = if (trailerMuted) "🔇  Unmute" else "🔊  Mute"
                    heroMuteBtn.visibility = View.VISIBLE
                }
            }
            @android.webkit.JavascriptInterface
            fun onBuffering(buffering: Boolean) {
                ui.post {
                    if (!activityResumed || heroScrolledAway || token != trailerToken || trailerWebView !== wv) return@post
                    if (!settled.get()) return@post
                    heroTrailerHost.animate().cancel()
                    heroTrailerHost.visibility = View.VISIBLE
                    if (buffering) {
                        heroTrailerHost.alpha = 0.01f
                    } else {
                        heroTrailerHost.animate().alpha(1f).setDuration(260).start()
                    }
                }
            }
            @android.webkit.JavascriptInterface
            fun onEnded() {
                ui.post {
                    if (!activityResumed || heroScrolledAway || token != trailerToken || trailerWebView !== wv) return@post
                    stopCinemaHeroTrailer(destroy = false)
                    advanceCinemaHero()
                }
            }
            @android.webkit.JavascriptInterface
            fun onFailed() {
                ui.post {
                    if (token != trailerToken || trailerWebView !== wv || !settled.compareAndSet(false, true)) return@post
                    trailerPolicy.markFailed(key)
                    stopCinemaHeroTrailer(destroy = false)
                    scheduleCinemaFailAdvance()
                }
            }
        }, "AktvTrailer")
        wv.webViewClient = object : android.webkit.WebViewClient() {
            override fun onReceivedError(view: android.webkit.WebView?, req: android.webkit.WebResourceRequest?, err: android.webkit.WebResourceError?) {
                if (req?.isForMainFrame == true && token == trailerToken && settled.compareAndSet(false, true)) {
                    trailerPolicy.markFailed(key)
                    ui.post { if (token == trailerToken) { stopCinemaHeroTrailer(destroy = false); scheduleCinemaFailAdvance() } }
                }
            }
            override fun onReceivedHttpError(view: android.webkit.WebView?, req: android.webkit.WebResourceRequest?, resp: android.webkit.WebResourceResponse?) {
                if (req?.isForMainFrame == true && token == trailerToken && (resp?.statusCode ?: 0) >= 400 && settled.compareAndSet(false, true)) {
                    trailerPolicy.markFailed(key)
                    ui.post { if (token == trailerToken) { stopCinemaHeroTrailer(destroy = false); scheduleCinemaFailAdvance() } }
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
                ui.post { stopCinemaHeroTrailer(destroy = false); scheduleCinemaFailAdvance() }
                return true
            }
        }
        wv.loadDataWithBaseURL(JioHotstarFormat.TRAILER_BASE_URL, html, "text/html", "utf-8", null)
    }

    private val cinemaFailAdvance = Runnable {
        if (activityResumed && !heroScrolledAway && !isFinishing && !isDestroyed) {
            advanceCinemaHero()
        }
    }

    private fun scheduleCinemaFailAdvance() {
        ui.removeCallbacks(cinemaFailAdvance)
        if (heroCarouselPool.size > 1 && activityResumed && !heroScrolledAway) {
            ui.postDelayed(cinemaFailAdvance, HeroRotation.PERIOD_MS)
        }
    }

    private fun advanceCinemaHero() {
        ui.removeCallbacks(cinemaFailAdvance)
        val pool = heroCarouselPool.take(5)
        if (pool.size < 2 || !activityResumed || heroScrolledAway || isFinishing || isDestroyed) return
        val curKey = titleIdentity(heroTitle)
        val idx = pool.indexOfFirst { titleIdentity(it) == curKey }.coerceAtLeast(0)
        val next = pool[(idx + 1) % pool.size]
        updateHero(next)
    }

    private fun stopCinemaHeroTrailer(destroy: Boolean = true) {
        ui.removeCallbacks(trailerRunnable)
        ui.removeCallbacks(cinemaFailAdvance)
        trailerToken++
        heroTrailerBadge.visibility = View.GONE
        heroMuteBtn.visibility = View.GONE
        heroTrailerHost.animate().cancel()
        heroTrailerHost.alpha = 0f
        heroTrailerHost.visibility = View.GONE
        if (destroy) {
            JioHotstarFormat.releaseWebView(trailerWebView, destroy = true)
            trailerWebView = null
        } else {
            JioHotstarFormat.releaseWebView(trailerWebView, destroy = false)
        }
    }

    private fun updateHeroWatchlistButton(title: Movies.Title) {
        val saved = CinemaWatchlist.contains(this, title)
        heroWatchlistBtn.text = if (saved) "✓" else "+"
        heroWatchlistBtn.contentDescription = if (saved) "Remove from Watchlist" else "Add to Watchlist"
    }

    private fun reloadContent() {
        val seq = loadSeq.incrementAndGet()
        shelvesContainer.removeAllViews()
        statusLine.visibility = View.VISIBLE
        statusLine.text = "Loading ${activeTab.label}…"

        val currentTab = activeTab
        val currentChip = activeFilter

        if (currentTab == CinemaFilters.Tab.WATCHLIST) {
            val saved = CinemaWatchlist.load(this)
            val recent = Movies.recent(prefs)
            statusLine.visibility = View.GONE
            if (saved.isEmpty() && recent.isEmpty()) {
                addEmptyState(
                    "Your Watchlist is empty",
                    "Open any movie or series and choose + Watchlist to keep it ready for instant 4K playback."
                )
            } else {
                if (saved.isNotEmpty()) addShelfRow("Saved Watchlist", saved)
                if (recent.isNotEmpty()) addShelfRow("Continue Watching", recent)
            }
            return
        }

        val shelves = CinemaFilters.shelvesFor(currentTab, currentChip)
        val localRecent = if (currentTab == CinemaFilters.Tab.DISCOVER) Movies.recent(prefs) else emptyList()
        val localWatchlist = if (currentTab == CinemaFilters.Tab.DISCOVER) CinemaWatchlist.load(this) else emptyList()

        if (localRecent.isNotEmpty()) {
            addShelfRow("Continue Watching", localRecent)
        }
        if (localWatchlist.isNotEmpty()) {
            addShelfRow("In Your Watchlist", localWatchlist)
        }

        executor.execute {
            val loaded = ArrayList<Pair<String, List<Movies.Title>>>()
            for (sh in shelves) {
                if (seq != loadSeq.get()) return@execute
                val items = runCatching { Movies.shelf(sh) }.getOrDefault(emptyList())
                if (items.isNotEmpty()) {
                    loaded += sh.title to items
                }
            }
            ui.post {
                if (seq != loadSeq.get() || isDestroyed) return@post
                statusLine.visibility = View.GONE
                if (loaded.isEmpty()) {
                    if (localRecent.isEmpty() && localWatchlist.isEmpty()) {
                        addEmptyState(
                            "Catalog unavailable",
                            "Check your internet connection or use Search to find a title."
                        )
                    }
                    return@post
                }
                val firstRowItems = loaded.first().second
                heroCarouselPool = firstRowItems.filter { it.background.isNotBlank() }.ifEmpty { firstRowItems }.take(5)
                val firstHero = heroCarouselPool.firstOrNull()
                if (firstHero != null) updateHero(firstHero)
                for ((rowTitle, items) in loaded) {
                    addShelfRow(rowTitle, items)
                }
            }
        }
    }

    private fun addEmptyState(title: String, subtitle: String) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = 16f * dp
                setColor(COLOR_SURFACE)
                setStroke(px(1).coerceAtLeast(1), COLOR_BORDER)
            }
            setPadding(px(28), px(32), px(28), px(32))
        }
        box.addView(TextView(this).apply {
            text = title
            textSize = 18f
            typeface = soraBold
            setTextColor(COLOR_TEXT)
            gravity = Gravity.CENTER
        })
        box.addView(TextView(this).apply {
            text = subtitle
            textSize = 13f
            typeface = manrope
            setTextColor(COLOR_FAINT_AA)
            gravity = Gravity.CENTER
            setPadding(0, px(8), 0, 0)
        })
        shelvesContainer.addView(box, LinearLayout.LayoutParams(-1, -2).apply {
            leftMargin = px(28); rightMargin = px(28); topMargin = px(18)
        })
    }

    private fun addShelfRow(heading: String, items: List<Movies.Title>) {
        val header = TextView(this).apply {
            text = heading
            textSize = 17f
            typeface = soraSemi
            setTextColor(COLOR_TEXT)
            setPadding(px(28), px(16), px(28), px(8))
        }
        shelvesContainer.addView(header)

        val rv = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@CinemaHomeActivity, LinearLayoutManager.HORIZONTAL, false)
            setPadding(px(24), px(4), px(24), px(8))
            clipToPadding = false
            isNestedScrollingEnabled = false
            setHasFixedSize(true)
            setItemViewCacheSize(if (constrained) 6 else 12)
            adapter = PosterAdapter(items)
        }
        shelvesContainer.addView(rv, LinearLayout.LayoutParams(-1, -2))
    }

    private inner class PosterAdapter(private val items: List<Movies.Title>) :
        RecyclerView.Adapter<PosterAdapter.Holder>() {

        inner class Holder(
            val card: FrameLayout,
            val poster: ImageView,
            val titleTv: TextView,
            val metaTv: TextView,
            val badgeTv: TextView
        ) : RecyclerView.ViewHolder(card)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val w = px(if (constrained) 140 else 156)
            val h = px(if (constrained) 210 else 232)
            val card = FrameLayout(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(w, h).apply {
                    marginStart = px(6); marginEnd = px(6)
                }
                isFocusable = true
                isClickable = true
                clipToOutline = true
                background = GradientDrawable().apply {
                    cornerRadius = 12f * dp
                    setColor(COLOR_SURFACE)
                    setStroke(px(1).coerceAtLeast(1), COLOR_BORDER)
                }
            }
            val poster = ImageView(parent.context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
            }
            card.addView(poster, FrameLayout.LayoutParams(-1, -1))
            card.addView(View(parent.context).apply {
                background = GradientDrawable(
                    GradientDrawable.Orientation.BOTTOM_TOP,
                    intArrayOf(0xEE070709.toInt(), 0x77070709, 0x00070709)
                )
            }, FrameLayout.LayoutParams(-1, px(84), Gravity.BOTTOM))

            val badgeTv = TextView(parent.context).apply {
                textSize = 9.5f
                typeface = soraBold
                setTextColor(COLOR_ABYSS)
                background = GradientDrawable().apply {
                    cornerRadius = 99f * dp
                    setColor(COLOR_GREEN)
                }
                setPadding(px(7), px(2), px(7), px(2))
                visibility = View.GONE
            }
            card.addView(badgeTv, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply {
                topMargin = px(8); rightMargin = px(8)
            })

            val footer = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(px(10), 0, px(10), px(10))
            }
            val titleTv = TextView(parent.context).apply {
                textSize = 12.5f
                typeface = soraSemi
                setTextColor(COLOR_TEXT)
                maxLines = 1
            }
            val metaTv = TextView(parent.context).apply {
                textSize = 10.5f
                typeface = manrope
                setTextColor(COLOR_FAINT_AA)
                maxLines = 1
            }
            footer.addView(titleTv)
            footer.addView(metaTv)
            card.addView(footer, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
            return Holder(card, poster, titleTv, metaTv, badgeTv)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = items[position]
            holder.titleTv.text = item.name
            holder.metaTv.text = listOf(item.year, if (item.isSeries) "Series" else "4K")
                .filter { it.isNotBlank() }.joinToString(" · ")
            holder.badgeTv.visibility = View.GONE
            val posterUrl = StreamrApp.fastPosterUrl(item.poster, constrained)
            if (posterUrl.isNotBlank()) {
                holder.poster.load(posterUrl) { crossfade(false) }
            } else {
                holder.poster.setImageDrawable(null)
            }
            holder.card.setOnFocusChangeListener { v, focused ->
                v.background = GradientDrawable().apply {
                    cornerRadius = 12f * dp
                    setColor(COLOR_SURFACE)
                    setStroke(
                        px(if (focused) 2 else 1).coerceAtLeast(1),
                        if (focused) COLOR_ACCENT else COLOR_BORDER
                    )
                }
                v.scaleX = if (focused) 1.05f else 1f
                v.scaleY = if (focused) 1.05f else 1f
                if (focused) updateHero(item)
            }
            holder.card.setOnClickListener {
                DetailActivity.open(this@CinemaHomeActivity, item)
            }
        }
    }

    private fun playTitle(title: Movies.Title) {
        Movies.saveTitle(prefs, title)
        MoviePlayerActivity.open(
            context = this,
            title = title,
            season = if (title.isSeries) 1 else 0,
            episode = if (title.isSeries) 1 else 0,
            episodes = emptyList()
        )
    }

    private fun openSearchDialog(initialQuery: String? = null) {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = 18f * dp
                setColor(0xF5070709.toInt())
                setStroke(px(1).coerceAtLeast(1), COLOR_BORDER)
            }
            setPadding(px(22), px(20), px(22), px(20))
        }
        panel.addView(TextView(this).apply {
            text = "Search Movies & Series"
            textSize = 18f
            typeface = soraBold
            setTextColor(COLOR_TEXT)
            setPadding(0, 0, 0, px(12))
        })

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val input = EditText(this).apply {
            hint = "Title name…"
            setHintTextColor(COLOR_FAINT_AA)
            setTextColor(COLOR_TEXT)
            textSize = 14f
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = GradientDrawable().apply {
                cornerRadius = 12f * dp
                setColor(COLOR_SURFACE)
                setStroke(px(1).coerceAtLeast(1), COLOR_BORDER)
            }
            setPadding(px(14), px(10), px(14), px(10))
        }
        val resultsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, px(12), 0, 0)
        }
        val d = Dialog(this).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setContentView(panel)
            window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setOnDismissListener { if (activeDialog === this) activeDialog = null }
        }
        fun runQuery(raw: String) {
            val q = raw.trim()
            if (q.isEmpty()) return
            resultsBox.removeAllViews()
            resultsBox.addView(TextView(this).apply {
                text = "Searching \"$q\"…"
                textSize = 12f
                setTextColor(COLOR_FAINT_AA)
            })
            executor.execute {
                val found = runCatching { Movies.search(q) }.getOrDefault(emptyList())
                ui.post {
                    if (isDestroyed || !d.isShowing) return@post
                    resultsBox.removeAllViews()
                    if (found.isEmpty()) {
                        resultsBox.addView(TextView(this).apply {
                            text = "No results found for \"$q\"."
                            textSize = 12.5f
                            setTextColor(COLOR_FAINT_AA)
                        })
                        return@post
                    }
                    for (t in found.take(8)) {
                        val row = TextView(this).apply {
                            text = "${t.name}  ·  ${t.year}  ·  ${if (t.isSeries) "Series" else "Movie"}"
                            textSize = 13.5f
                            typeface = soraSemi
                            setTextColor(COLOR_TEXT)
                            isFocusable = true
                            isClickable = true
                            setPadding(px(12), px(10), px(12), px(10))
                            setOnFocusChangeListener { v, f ->
                                v.background = GradientDrawable().apply {
                                    cornerRadius = 10f * dp
                                    setColor(if (f) COLOR_SURFACE_HI else Color.TRANSPARENT)
                                    if (f) setStroke(px(1).coerceAtLeast(1), COLOR_ACCENT)
                                }
                            }
                            setOnClickListener {
                                d.dismiss()
                                DetailActivity.open(this@CinemaHomeActivity, t)
                            }
                        }
                        resultsBox.addView(row)
                    }
                }
            }
        }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                runQuery(input.text.toString()); true
            } else false
        }
        val goBtn = makeActionPill("Go", primary = true) { runQuery(input.text.toString()) }
        val micBtn = makeIconPill("🎤", "Voice Search") {
            d.dismiss()
            launchVoiceSearch()
        }
        inputRow.addView(input, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = px(8) })
        inputRow.addView(goBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = px(8) })
        inputRow.addView(micBtn)
        panel.addView(inputRow)
        panel.addView(ScrollView(this).apply { addView(resultsBox) }, LinearLayout.LayoutParams(-1, px(260)))

        activeDialog = d
        d.show()
        d.window?.setLayout(minOf(px(620), (resources.displayMetrics.widthPixels * 0.85f).toInt()), -2)
        if (!initialQuery.isNullOrBlank()) {
            input.setText(initialQuery)
            input.setSelection(initialQuery.length)
            runQuery(initialQuery)
        } else {
            input.requestFocus()
        }
    }

    private fun launchVoiceSearch() {
        if (!VoiceSearchHelper.isAvailable(this)) {
            Toast.makeText(this, VoiceSearchHelper.unavailableMessage(), Toast.LENGTH_LONG).show()
            return
        }
        runCatching {
            @Suppress("DEPRECATION")
            startActivityForResult(
                VoiceSearchHelper.buildIntent("Say a movie or series name"),
                REQ_VOICE_SEARCH
            )
        }.onFailure {
            Toast.makeText(this, VoiceSearchHelper.unavailableMessage(), Toast.LENGTH_LONG).show()
        }
    }

    @Deprecated("Legacy TV activity result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VOICE_SEARCH && resultCode == RESULT_OK) {
            val query = VoiceSearchHelper.extractBestQuery(data)
            if (query != null) {
                Toast.makeText(this, "Heard: $query", Toast.LENGTH_SHORT).show()
                openSearchDialog(initialQuery = query)
            } else {
                Toast.makeText(this, VoiceSearchHelper.emptyResultMessage(), Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun openSettingsDialog() {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = 18f * dp
                setColor(0xF5070709.toInt())
                setStroke(px(1).coerceAtLeast(1), COLOR_BORDER)
            }
            setPadding(px(22), px(20), px(22), px(20))
        }
        panel.addView(TextView(this).apply {
            text = "STREAMR Cinema Settings"
            textSize = 18f
            typeface = soraBold
            setTextColor(COLOR_TEXT)
            setPadding(0, 0, 0, px(12))
        })

        fun addSettingButton(label: String, onClick: (TextView) -> Unit): TextView {
            val btn = TextView(this).apply {
                text = label
                textSize = 13.5f
                typeface = soraSemi
                setTextColor(COLOR_TEXT)
                isFocusable = true
                isClickable = true
                setPadding(px(14), px(12), px(14), px(12))
                background = GradientDrawable().apply {
                    cornerRadius = 12f * dp
                    setColor(COLOR_SURFACE)
                    setStroke(px(1).coerceAtLeast(1), COLOR_BORDER)
                }
                setOnFocusChangeListener { v, f ->
                    v.background = GradientDrawable().apply {
                        cornerRadius = 12f * dp
                        setColor(if (f) COLOR_SURFACE_HI else COLOR_SURFACE)
                        setStroke(px(if (f) 2 else 1).coerceAtLeast(1), if (f) COLOR_ACCENT else COLOR_BORDER)
                    }
                }
                setOnClickListener { onClick(this) }
            }
            panel.addView(btn, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = px(8) })
            return btn
        }

        val currentLang = prefs.getString("preferred_audio_lang", "hi") ?: "hi"
        addSettingButton("Preferred Audio: ${if (currentLang == "en") "English" else "Hindi"}") { btn ->
            val next = if (prefs.getString("preferred_audio_lang", "hi") == "en") "hi" else "en"
            prefs.edit().putString("preferred_audio_lang", next).apply()
            btn.text = "Preferred Audio: ${if (next == "en") "English" else "Hindi"}"
        }

        val dvEnabled = NativePlaybackPolicy.isDolbyVisionEnabled(this)
        addSettingButton("Dolby Vision Engine: ${if (dvEnabled) "ON" else "OFF"}") { btn ->
            val next = !NativePlaybackPolicy.isDolbyVisionEnabled(this)
            NativePlaybackPolicy.setDolbyVisionEnabled(this, next)
            btn.text = "Dolby Vision Engine: ${if (next) "ON" else "OFF"}"
        }

        panel.addView(TextView(this).apply {
            text = "${AppBuildInfo.label(this@CinemaHomeActivity)}  ·  Movie-Only TV Edition"
            textSize = 11f
            typeface = manrope
            setTextColor(COLOR_FAINT_AA)
            setPadding(0, px(8), 0, 0)
        })

        val d = Dialog(this).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setContentView(panel)
            window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setOnDismissListener { if (activeDialog === this) activeDialog = null }
        }
        activeDialog = d
        d.show()
        d.window?.setLayout(minOf(px(480), (resources.displayMetrics.widthPixels * 0.8f).toInt()), -2)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (CinemaRemoteKeyMap.map(event.keyCode, CinemaRemoteKeyMap.Context.HOME_SHELF)) {
                CinemaRemoteKeyMap.Action.TriggerVoiceSearch -> {
                    launchVoiceSearch()
                    return true
                }
                CinemaRemoteKeyMap.Action.OpenSourceSettings -> {
                    openSettingsDialog()
                    return true
                }
                CinemaRemoteKeyMap.Action.ShowPlaybackDiagnostics -> {
                    Toast.makeText(this, AppBuildInfo.label(this), Toast.LENGTH_LONG).show()
                    return true
                }
                CinemaRemoteKeyMap.Action.DismissOrBack -> {
                    if (activeTab != CinemaFilters.Tab.DISCOVER) {
                        selectTab(CinemaFilters.Tab.DISCOVER, focusHero = true)
                        return true
                    }
                    finish()
                    return true
                }
                else -> Unit
            }
        }
        return super.dispatchKeyEvent(event)
    }
}
