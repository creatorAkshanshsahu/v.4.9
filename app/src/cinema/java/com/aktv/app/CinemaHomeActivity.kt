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
import com.aktv.app.sync.AudioSyncProcessor
import com.aktv.app.sync.AudioSyncStore
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure persistence helper for STREAMR Cinema's Watchlist (shared JSON store in SharedPreferences).
 */
object CinemaWatchlist {
    private const val PREF_NAME = "streamr_cinema_watchlist"
    private const val KEY_ITEMS = "items_json"
    private const val MAX_ITEMS = 120

    private fun keyOf(title: Movies.Title): String = "${title.type}:${title.tmdb}"

    fun load(context: Context): List<Movies.Title> {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ITEMS, null).orEmpty()
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val tmdb = o.optInt("tmdb", 0)
                    val type = o.optString("type", "movie").ifBlank { "movie" }
                    val name = o.optString("name", "").trim()
                    if (tmdb <= 0 || name.isBlank()) continue
                    val genresArr = o.optJSONArray("genres")
                    val genres = buildList {
                        if (genresArr != null) {
                            for (g in 0 until genresArr.length()) {
                                val label = genresArr.optString(g).trim()
                                if (label.isNotBlank()) add(label)
                            }
                        }
                    }
                    add(
                        Movies.Title(
                            imdb = o.optString("imdb", ""),
                            tmdb = tmdb,
                            type = type,
                            name = name,
                            poster = o.optString("poster", ""),
                            background = o.optString("background", ""),
                            logo = o.optString("logo", ""),
                            year = o.optString("year", ""),
                            rating = o.optString("rating", ""),
                            genres = genres,
                            description = o.optString("description", ""),
                            runtime = o.optString("runtime", "")
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun contains(context: Context, title: Movies.Title): Boolean =
        load(context).any { keyOf(it) == keyOf(title) }

    fun toggle(context: Context, title: Movies.Title): Boolean {
        val current = load(context).toMutableList()
        val idx = current.indexOfFirst { keyOf(it) == keyOf(title) }
        val added = if (idx >= 0) {
            current.removeAt(idx)
            false
        } else {
            current.add(0, title)
            if (current.size > MAX_ITEMS) {
                current.subList(MAX_ITEMS, current.size).clear()
            }
            true
        }
        save(context, current)
        return added
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit().clear().apply()
    }

    private fun save(context: Context, items: List<Movies.Title>) {
        val arr = JSONArray()
        for (t in items) {
            arr.put(JSONObject().apply {
                put("imdb", t.imdb)
                put("tmdb", t.tmdb)
                put("type", t.type)
                put("name", t.name)
                put("poster", t.poster)
                put("background", t.background)
                put("logo", t.logo)
                put("year", t.year)
                put("rating", t.rating)
                put("genres", JSONArray(t.genres))
                put("description", t.description)
                put("runtime", t.runtime)
            })
        }
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_ITEMS, arr.toString()).apply()
    }
}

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
        TOP_RATED("Top Rated"),
        SYNC_VERIFIED("Sync Verified")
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
            FilterChip.SYNC_VERIFIED -> emptyList() // Populated directly from AudioSyncStore
        }
    }

    /** Formats a short saved lip-sync badge for Cinema poster cards (e.g. "Sync +75ms"). */
    fun syncBadge(offsetMs: Long?): String? {
        if (offsetMs == null) return null
        return when {
            offsetMs == 0L -> "Synced"
            offsetMs > 0L -> "Sync +${offsetMs}ms"
            else -> "Sync ${offsetMs}ms"
        }
    }

    /** Maps a title to the key format written by MoviePlayerActivity / AudioSyncStore. */
    fun syncTitleKey(title: Movies.Title): String {
        val playerType = if (title.isSeries) "tv" else "movie"
        return "$playerType:${title.tmdb}"
    }
}

/**
 * STREAMR Cinema — dedicated Movie-Only TV launcher (`cinemaArm32` / `cinemaArm64`).
 *
 * Features:
 *  - Exactly 4 tabs: Discover · Movies · Series · Watchlist + Voice Search & Settings
 *  - Gold `CINEMA` badge distinguishing Movie-Only edition from Full TV
 *  - Zero Live TV / EPG / IPTV / Stalker references or background warming overhead
 *  - Direct reuse of `MoviePlayerActivity` (+ live `AudioSyncProcessor`), `DetailActivity`,
 *    `Movies` TMDB shelves, `VoiceSearchHelper`, `StreamrApp` RGB_565 image pipeline, and `VodIoPool`
 */
class CinemaHomeActivity : Activity() {

    companion object {
        private const val REQ_VOICE_SEARCH = 4107
        private const val COLOR_ABYSS = 0xFF06080E.toInt()
        private const val COLOR_SURFACE = 0xFF0E1320.toInt()
        private const val COLOR_SURFACE_HI = 0xFF151C2E.toInt()
        private const val COLOR_CYAN = 0xFF00E5FF.toInt()
        private const val COLOR_GOLD = 0xFFF5B942.toInt()
        private const val COLOR_GREEN = 0xFF22C55E.toInt()
        private const val COLOR_TEXT = 0xFFF8FAFC.toInt()
        private const val COLOR_DIM = 0xFF94A3B8.toInt()
        private const val COLOR_FAINT_AA = 0xFF7E92AE.toInt()
        private const val COLOR_BORDER = 0x2E38BDF8.toInt()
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
    private var activeDialog: Dialog? = null
    private var savedOffsets: Map<String, Long> = emptyMap()

    private val tabButtons = LinkedHashMap<CinemaFilters.Tab, TextView>()
    private val filterButtons = LinkedHashMap<CinemaFilters.FilterChip, TextView>()

    private lateinit var heroBackdrop: ImageView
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
        savedOffsets = AudioSyncStore.savedTitleOffsets(this)
        buildUi()
        selectTab(CinemaFilters.Tab.DISCOVER, focusHero = false)
    }

    override fun onResume() {
        super.onResume()
        savedOffsets = AudioSyncStore.savedTitleOffsets(this)
        heroTitle?.let { updateHeroWatchlistButton(it) }
        if (activeTab == CinemaFilters.Tab.WATCHLIST || activeFilter == CinemaFilters.FilterChip.SYNC_VERIFIED) {
            reloadContent()
        }
    }

    override fun onDestroy() {
        loadSeq.incrementAndGet()
        runCatching { activeDialog?.dismiss() }
        executor.shutdownNow()
        ui.removeCallbacksAndMessages(null)
        super.onDestroy()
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
            setBackgroundColor(0xE606080E.toInt())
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
                setTextColor(COLOR_GOLD)
                background = GradientDrawable().apply {
                    cornerRadius = 99f * dp
                    setColor(0x22F5B942)
                    setStroke(px(1).coerceAtLeast(1), COLOR_GOLD)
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
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, px(36))
        }

        // Hero Banner (matches wireframe 03 panel 1)
        heroContainer = FrameLayout(this).apply {
            setBackgroundColor(COLOR_SURFACE)
        }
        heroBackdrop = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            alpha = 0.72f
        }
        heroContainer.addView(heroBackdrop, FrameLayout.LayoutParams(-1, -1))
        heroContainer.addView(View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(0xFA06080E.toInt(), 0xCC06080E.toInt(), 0x3306080E)
            )
        }, FrameLayout.LayoutParams(-1, -1))
        heroContainer.addView(View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(COLOR_ABYSS, 0x9906080E.toInt(), 0x0006080E)
            )
        }, FrameLayout.LayoutParams(-1, -1))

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
                setColor(COLOR_GOLD)
            }
            setPadding(px(10), px(3), px(10), px(3))
        }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = px(8) })
        badgesRow.addView(TextView(this).apply {
            text = "HINDI · ENGLISH"
            textSize = 10f
            typeface = soraBold
            letterSpacing = 0.12f
            setTextColor(COLOR_CYAN)
            background = GradientDrawable().apply {
                cornerRadius = 99f * dp
                setColor(0x2200E5FF)
                setStroke(px(1).coerceAtLeast(1), 0x8800E5FF.toInt())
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
            text = "Pure cinema interface · Zero Live TV / EPG clutter · Frame-accurate lip-sync"
            textSize = 12.5f
            typeface = manrope
            setTextColor(COLOR_DIM)
            maxLines = 1
        }
        heroText.addView(heroMetaView)

        heroDescView = TextView(this).apply {
            text = "Instant 4K playback, dual-audio Hindi/English tracks, and live ±25 ms lip-sync calibration saved per title and server."
            textSize = 13f
            typeface = manrope
            setTextColor(COLOR_DIM)
            maxLines = 2
            setPadding(0, px(6), 0, px(16))
        }
        heroText.addView(heroDescView, LinearLayout.LayoutParams(px(560), -2))

        val heroActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        heroPlayBtn = makeActionPill("▶  Play Now", primary = true) {
            heroTitle?.let { playTitle(it) }
        }
        heroDetailBtn = makeActionPill("Audio & Servers", primary = false) {
            heroTitle?.let { DetailActivity.open(this, it) }
        }
        heroWatchlistBtn = makeActionPill("+  Watchlist", primary = false) {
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
        heroActions.addView(heroDetailBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = px(10) })
        heroActions.addView(heroWatchlistBtn, LinearLayout.LayoutParams(-2, -2))
        heroText.addView(heroActions)

        heroContainer.addView(heroText, FrameLayout.LayoutParams(-1, -1))
        content.addView(heroContainer, LinearLayout.LayoutParams(-1, px(285)))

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
                setStroke(px(if (focused) 2 else 1).coerceAtLeast(1), if (focused) COLOR_CYAN else COLOR_BORDER)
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
                        primary -> COLOR_GOLD
                        focused -> COLOR_SURFACE_HI
                        else -> 0x33FFFFFF
                    }
                )
                setStroke(
                    px(if (focused) 2 else 1).coerceAtLeast(1),
                    if (focused) COLOR_CYAN else if (primary) COLOR_GOLD else 0x55FFFFFF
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
                    selected -> COLOR_GOLD
                    focused -> COLOR_SURFACE_HI
                    else -> Color.TRANSPARENT
                }
            )
            if (focused && !selected) {
                setStroke(px(2).coerceAtLeast(1), COLOR_CYAN)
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
                    selected -> COLOR_GOLD
                    focused -> COLOR_SURFACE_HI
                    else -> COLOR_SURFACE
                }
            )
            setStroke(
                px(if (focused) 2 else 1).coerceAtLeast(1),
                when {
                    focused -> COLOR_CYAN
                    selected -> COLOR_GOLD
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
        mainScroll.scrollTo(0, 0)
        reloadContent()
        if (focusHero && heroContainer.visibility == View.VISIBLE) {
            heroPlayBtn.post { heroPlayBtn.requestFocus() }
        }
    }

    private fun updateHero(title: Movies.Title) {
        heroTitle = title
        heroTitleView.text = title.name
        val metaParts = buildList {
            if (title.year.isNotBlank()) add(title.year)
            if (title.rating.isNotBlank()) add("★ ${title.rating}")
            if (title.genres.isNotEmpty()) add(title.genres.take(3).joinToString(" · "))
            savedOffsets[CinemaFilters.syncTitleKey(title)]?.let { offset ->
                CinemaFilters.syncBadge(offset)?.let { add(it) }
            }
        }
        heroMetaView.text = metaParts.joinToString("  ·  ").ifBlank { "STREAMR Cinema Feature" }
        heroDescView.text = title.description.ifBlank { "Instant 4K playback with frame-accurate lip-sync calibration." }
        updateHeroWatchlistButton(title)
        val bgUrl = StreamrApp.fastLandscapeCardUrl(title.background.ifBlank { title.poster })
        if (bgUrl.isNotBlank()) {
            heroBackdrop.load(bgUrl) {
                crossfade(false)
            }
        }
    }

    private fun updateHeroWatchlistButton(title: Movies.Title) {
        val saved = CinemaWatchlist.contains(this, title)
        heroWatchlistBtn.text = if (saved) "✓  In Watchlist" else "+  Watchlist"
    }

    private fun reloadContent() {
        val seq = loadSeq.incrementAndGet()
        shelvesContainer.removeAllViews()
        savedOffsets = AudioSyncStore.savedTitleOffsets(this)
        statusLine.visibility = View.VISIBLE
        statusLine.text = "Loading ${activeTab.label}…"

        val currentTab = activeTab
        val currentChip = activeFilter

        if (currentTab == CinemaFilters.Tab.WATCHLIST) {
            val saved = CinemaWatchlist.load(this)
            val recent = Movies.recent(prefs)
            val syncIds = savedOffsets.keys
            val synced = (saved + recent)
                .distinctBy { "${it.type}:${it.tmdb}" }
                .filter { CinemaFilters.syncTitleKey(it) in syncIds }
            statusLine.visibility = View.GONE
            if (saved.isEmpty() && recent.isEmpty()) {
                addEmptyState(
                    "Your Watchlist is empty",
                    "Open any movie or series and choose + Watchlist to keep it ready for instant 4K playback."
                )
            } else {
                if (saved.isNotEmpty()) addShelfRow("Saved Watchlist", saved)
                if (recent.isNotEmpty()) addShelfRow("Continue Watching", recent)
                if (synced.isNotEmpty()) addShelfRow("Sync Verified", synced)
            }
            return
        }

        if (currentChip == CinemaFilters.FilterChip.SYNC_VERIFIED) {
            val candidates = (CinemaWatchlist.load(this) + Movies.recent(prefs))
                .distinctBy { "${it.type}:${it.tmdb}" }
                .filter {
                    val matchesTab = if (currentTab == CinemaFilters.Tab.SERIES) it.isSeries else !it.isSeries
                    matchesTab && CinemaFilters.syncTitleKey(it) in savedOffsets.keys
                }
            statusLine.visibility = View.GONE
            if (candidates.isEmpty()) {
                addEmptyState(
                    "No sync-verified titles yet",
                    "Calibrate lip-sync inside the player with ±25 ms nudges and tap Save to pin titles here."
                )
            } else {
                addShelfRow("Sync Verified (${candidates.size})", candidates)
                updateHero(candidates.first())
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
                val firstHero = loaded.first().second.firstOrNull { it.background.isNotBlank() }
                    ?: loaded.first().second.firstOrNull()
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
                    intArrayOf(0xEE06080E.toInt(), 0x7706080E, 0x0006080E)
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
            val badge = CinemaFilters.syncBadge(savedOffsets[CinemaFilters.syncTitleKey(item)])
            if (badge != null) {
                holder.badgeTv.text = badge
                holder.badgeTv.visibility = View.VISIBLE
            } else {
                holder.badgeTv.visibility = View.GONE
            }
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
                        if (focused) COLOR_CYAN else COLOR_BORDER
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
                setColor(0xF506080E.toInt())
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
                                    if (f) setStroke(px(1).coerceAtLeast(1), COLOR_CYAN)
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
                setColor(0xF506080E.toInt())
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
                        setStroke(px(if (f) 2 else 1).coerceAtLeast(1), if (f) COLOR_CYAN else COLOR_BORDER)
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

        val outputLatency = AudioSyncStore.getOutputLatencyMs(this)
        addSettingButton("Global HDMI/BT Output Latency: ${AudioSyncStore.formatBadge(outputLatency)}") { btn ->
            val current = AudioSyncStore.getOutputLatencyMs(this)
            val next = if (current >= 100L) -100L else (current + AudioSyncProcessor.STEP_MS)
            AudioSyncStore.saveOutputLatencyMs(this, next)
            btn.text = "Global HDMI/BT Output Latency: ${AudioSyncStore.formatBadge(next)}"
        }

        val dvEnabled = NativePlaybackPolicy.isDolbyVisionEnabled(this)
        addSettingButton("Dolby Vision Engine: ${if (dvEnabled) "ON" else "OFF"}") { btn ->
            val next = !NativePlaybackPolicy.isDolbyVisionEnabled(this)
            NativePlaybackPolicy.setDolbyVisionEnabled(this, next)
            btn.text = "Dolby Vision Engine: ${if (next) "ON" else "OFF"}"
        }

        addSettingButton("Clear Saved Audio Sync Offsets") {
            AudioSyncStore.clearAll(this)
            savedOffsets = emptyMap()
            Toast.makeText(this, "Cleared all saved lip-sync offsets", Toast.LENGTH_SHORT).show()
            reloadContent()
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
