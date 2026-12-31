package com.aktv.app

import android.content.Context
import org.robolectric.RobolectricTestRunner
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class JioHotstarUiTest {

    private fun sampleTitle(
        tmdb: Int = 101,
        type: String = "movie",
        name: String = "Dune: Part Two",
        year: String = "2026",
        rating: String = "8.4",
        genres: List<String> = listOf("Sci-Fi", "Adventure"),
        runtime: String = "2h 46m"
    ) = Movies.Title(
        imdb = "${type}_$tmdb",
        tmdb = tmdb,
        type = type,
        name = name,
        poster = "/p.jpg",
        background = "/b.jpg",
        logo = "",
        year = year,
        rating = rating,
        genres = genres,
        description = "Epic journey.",
        runtime = runtime
    )

    @Test
    fun `metadataLine formats middot metadata cleanly and ignores zero ratings`() {
        assertEquals(
            "2026  •  2h 46m  •  Sci-Fi  •  ★ 8.4",
            JioHotstarFormat.metadataLine("2026", "2h 46m", "Sci-Fi", "8.4")
        )
        assertEquals(
            "2025  •  Drama",
            JioHotstarFormat.metadataLine("2025", "", "Drama", "0.0")
        )
        assertEquals("Movie", JioHotstarFormat.metadataLine(isSeries = false))
        assertEquals("Series", JioHotstarFormat.metadataLine(isSeries = true))
    }

    @Test
    fun `genreLine deduplicates trims and caps count`() {
        assertEquals(
            "Action  |  Sci-Fi  |  Thriller",
            JioHotstarFormat.genreLine(listOf(" Action ", "Sci-Fi", "Action", "", "Thriller", "Drama"), maxCount = 3)
        )
        assertEquals("", JioHotstarFormat.genreLine(emptyList()))
    }

    @Test
    fun `heroEyebrow picks JioHotstar editorial badge`() {
        assertEquals("SERIES", JioHotstarFormat.heroEyebrow(sampleTitle(type = "series", rating = "9.1")))
        assertEquals("BLOCKBUSTER", JioHotstarFormat.heroEyebrow(sampleTitle(type = "movie", rating = "8.2")))
        assertEquals("NEW RELEASE", JioHotstarFormat.heroEyebrow(sampleTitle(type = "movie", year = "2026", rating = "7.2")))
        assertEquals("FEATURE FILM", JioHotstarFormat.heroEyebrow(sampleTitle(type = "movie", year = "2018", rating = "7.2")))
    }

    @Test
    fun `buildYouTubeHtml rejects unsafe keys and configures mute and captions`() {
        assertNull(JioHotstarFormat.buildYouTubeHtml("", muted = true))
        assertNull(JioHotstarFormat.buildYouTubeHtml("bad key';alert(1)", muted = true))
        assertNull(JioHotstarFormat.buildYouTubeHtml("abc", muted = false))

        val mutedHtml = JioHotstarFormat.buildYouTubeHtml("dQw4w9WgXcQ", muted = true, timeoutMs = 100)
        assertNotNull(mutedHtml)
        assertTrue(mutedHtml!!.contains("videoId:'dQw4w9WgXcQ'"))
        assertTrue(mutedHtml.contains("mute:1"))
        assertTrue(mutedHtml.contains("cc_load_policy:0"))
        assertTrue(mutedHtml.contains("},2500);")) // clamped lower bound

        val unmutedHtml = JioHotstarFormat.buildYouTubeHtml("dQw4w9WgXcQ", muted = false)
        assertNotNull(unmutedHtml)
        assertTrue(unmutedHtml!!.contains("mute:0"))
        assertTrue(unmutedHtml.contains("setVolume(100)"))
        assertTrue(unmutedHtml.contains("controls:0"))
        assertTrue(unmutedHtml.contains("fitCover()"))
        assertTrue(unmutedHtml.contains("overscan=1.42"))
        assertTrue(unmutedHtml.contains("_settleMs=_done?950:3200"))
        assertTrue(unmutedHtml.contains("_stallTicks>=13"))
        assertTrue(unmutedHtml.contains("st===2&&(_stallTicks===2||_stallTicks===5)"))
        assertTrue(unmutedHtml.contains("_playStarted=true"))
        assertTrue(unmutedHtml.contains("onLoadTimeout"))
        assertTrue(unmutedHtml.contains("linear-gradient(to bottom,#070709"))
        assertTrue(unmutedHtml.contains("linear-gradient(to top,#070709"))
        assertTrue(unmutedHtml.contains("checkReveal(g.target)"))
        assertTrue(unmutedHtml.contains("startHb(p)"))
        assertTrue(unmutedHtml.contains("notifyBuffering(true)"))
        assertTrue(unmutedHtml.contains("id=\"ytWrap\""))
        assertTrue(unmutedHtml.contains("AktvTrailer.onEnded()"))
        assertTrue(unmutedHtml.contains("if(!_ended){_ended=true;"))
        assertTrue(unmutedHtml.contains("syncAudio(g.target)"))
        assertFalse(unmutedHtml.contains("loop:1"))
        assertTrue(unmutedHtml.contains("window._aktvMuted=false;"))

        val loopingHtml = JioHotstarFormat.buildYouTubeHtml("dQw4w9WgXcQ", muted = false, loop = true)
        assertNotNull(loopingHtml)
        assertTrue(loopingHtml!!.contains("loop:1,playlist:'dQw4w9WgXcQ'"))
        assertTrue(loopingHtml.contains("g.target.seekTo(0);g.target.playVideo();"))

        val fullscreenHtml = JioHotstarFormat.buildYouTubeHtml(
            "dQw4w9WgXcQ",
            muted = false,
            ambientCrop = false,
            showControls = true
        )
        assertNotNull(fullscreenHtml)
        assertTrue(fullscreenHtml!!.contains("width:100vw;height:100vh"))
        assertFalse(fullscreenHtml.contains("overscan=1.42"))
        assertTrue(fullscreenHtml.contains("controls:1"))
        assertTrue(fullscreenHtml.contains("fs:1"))
        assertTrue(fullscreenHtml.contains("disablekb:0"))
        assertTrue(fullscreenHtml.contains("cc_load_policy:0"))
    }

    @Test
    fun `home_content heroPlayLabel duplicates parent focus state and heroDesc avoids fixed phone overflow`() {
        val ctx = RuntimeEnvironment.getApplication()
        ctx.setTheme(R.style.Theme_AKTV)
        val root = android.view.LayoutInflater.from(ctx).inflate(R.layout.home_content, null)
        val playLabel = root.findViewById<android.widget.TextView>(R.id.heroPlayLabel)
        assertTrue("heroPlayLabel must duplicate parent state so heroMedia focus highlights Watch Now", playLabel.isDuplicateParentStateEnabled)
        val heroDesc = root.findViewById<android.widget.TextView>(R.id.heroDesc)
        assertEquals(
            "heroDesc must wrap_content instead of fixed 420dp width that overflows portrait phones",
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            heroDesc.layoutParams.width
        )
        assertTrue(heroDesc.maxWidth > 0)
    }

    @Test
    fun `buildMuteScript tracks pre-ready mute state for YouTube player`() {
        val mute = TrailerFallbackPolicy.buildMuteScript(true)
        assertTrue(mute.contains("window._aktvMuted=true;"))
        assertTrue(mute.contains("window._ytp.mute();"))
        val unmute = TrailerFallbackPolicy.buildMuteScript(false)
        assertTrue(unmute.contains("window._aktvMuted=false;"))
        assertTrue(unmute.contains("window._ytp.unMute();window._ytp.setVolume(100);"))
    }

    @Test
    fun `CinemaWatchlist distinguishes movie and series sharing the same TMDB id`() {
        val ctx: Context = RuntimeEnvironment.getApplication()
        CinemaWatchlist.clear(ctx)
        val movie = sampleTitle(tmdb = 500, type = "movie", name = "Movie 500")
        val series = sampleTitle(tmdb = 500, type = "series", name = "Series 500")
        assertTrue(CinemaWatchlist.toggle(ctx, movie))
        assertTrue(CinemaWatchlist.contains(ctx, movie))
        assertFalse(CinemaWatchlist.contains(ctx, series))
        assertTrue(CinemaWatchlist.toggle(ctx, series))
        assertEquals(2, CinemaWatchlist.load(ctx).size)
    }

    @Test
    fun `Movies videoKey prioritizes official trailer then trailer then official teaser then teaser then clip`() {
        fun wrap(vararg items: JSONObject) = JSONObject().put(
            "videos", JSONObject().put("results", JSONArray().apply { items.forEach { put(it) } })
        )
        fun vid(site: String, type: String, key: String, official: Boolean = false) = JSONObject()
            .put("site", site).put("type", type).put("key", key).put("official", official)

        val all = wrap(
            vid("Vimeo", "Trailer", "vimeo_123456", official = true),
            vid("YouTube", "Clip", "clip_123456"),
            vid("YouTube", "Teaser", "tease_123456", official = false),
            vid("YouTube", "Teaser", "tease_off_1", official = true),
            vid("YouTube", "Trailer", "trail_123456", official = false),
            vid("YouTube", "Trailer", "trail_off_1", official = true)
        )
        assertEquals("trail_off_1", Movies.videoKey(all))

        assertEquals("trail_123456", Movies.videoKey(wrap(vid("YouTube", "Teaser", "tease_off_1", true), vid("YouTube", "Trailer", "trail_123456"))))
        assertEquals("tease_off_1", Movies.videoKey(wrap(vid("YouTube", "Teaser", "tease_123456"), vid("YouTube", "Teaser", "tease_off_1", true))))
        assertEquals("tease_123456", Movies.videoKey(wrap(vid("YouTube", "Clip", "clip_123456"), vid("YouTube", "Teaser", "tease_123456"))))
        assertEquals("clip_123456", Movies.videoKey(wrap(vid("YouTube", "Clip", "clip_123456"))))
        assertEquals("", Movies.videoKey(wrap(vid("Vimeo", "Trailer", "vimeo_123456"), vid("YouTube", "Trailer", "x"))))
    }

    @Test
    fun `CinemaWatchlist toggles persists and clears across flavors`() {
        val ctx: Context = RuntimeEnvironment.getApplication()
        CinemaWatchlist.clear(ctx)
        val movie = sampleTitle(tmdb = 777, name = "Interstellar")
        assertFalse(CinemaWatchlist.contains(ctx, movie))
        assertTrue(CinemaWatchlist.toggle(ctx, movie))
        assertTrue(CinemaWatchlist.contains(ctx, movie))
        assertEquals(listOf("Interstellar"), CinemaWatchlist.load(ctx).map { it.name })
        assertFalse(CinemaWatchlist.toggle(ctx, movie))
        assertTrue(CinemaWatchlist.load(ctx).isEmpty())
    }

    @Test
    @Config(qualifiers = "w960dp-h540dp-land-xhdpi")
    fun `1080p TV first poster row fits unclipped inside rowsView under 53pct hero`() {
        val ctx = RuntimeEnvironment.getApplication()
        ctx.setTheme(R.style.Theme_AKTV)
        val dm = ctx.resources.displayMetrics
        val dp = dm.density
        val heroHeight = (dm.heightPixels * 0.53f).toInt().coerceIn((250f * dp).toInt(), (310f * dp).toInt())
        val rowsHeight = dm.heightPixels - heroHeight
        // Matches MainActivity.applyJioTvHeroInsets(): paddingTop=2dp, paddingBottom=0dp, clipToPadding=false
        val rowsPaddingTop = (2f * dp).toInt()
        val rowsPaddingBottom = 0

        val row = android.view.LayoutInflater.from(ctx).inflate(R.layout.item_row, null)
        HomeChrome.styleRow(row, compact = false, dp = dp)
        row.findViewById<android.widget.TextView>(R.id.rowTitle).text = "Trending movies"
        val tile = android.view.LayoutInflater.from(ctx).inflate(R.layout.item_poster, null).apply {
            layoutParams = android.view.ViewGroup.MarginLayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        HomeChrome.styleTile(tile, poster = true, compact = false, dp = dp, landscape = false)
        tile.findViewById<android.widget.TextView>(R.id.posterTitle).text = "The Last Horizon"
        tile.findViewById<android.widget.TextView>(R.id.posterMeta).text = "★ 8.1  |  2026"
        val rowList = row.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rowList)
        rowList.layoutManager = androidx.recyclerview.widget.LinearLayoutManager(ctx, androidx.recyclerview.widget.RecyclerView.HORIZONTAL, false)
        rowList.adapter = object : androidx.recyclerview.widget.RecyclerView.Adapter<androidx.recyclerview.widget.RecyclerView.ViewHolder>() {
            override fun getItemCount() = 1
            override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int) =
                object : androidx.recyclerview.widget.RecyclerView.ViewHolder(tile) {}
            override fun onBindViewHolder(holder: androidx.recyclerview.widget.RecyclerView.ViewHolder, position: Int) {}
        }
        row.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(dm.widthPixels, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(0, android.view.View.MeasureSpec.UNSPECIFIED)
        )
        row.layout(0, 0, dm.widthPixels, row.measuredHeight)
        val meta = tile.findViewById<android.widget.TextView>(R.id.posterMeta)
        var metaTopInRow = meta.top
        var cur: android.view.ViewParent? = meta.parent
        while (cur is android.view.View && cur !== row) {
            metaTopInRow += cur.top
            cur = (cur as android.view.View).parent
        }
        val posterMetaBottomInRows = rowsPaddingTop + metaTopInRow + meta.height
        val visibleLimit = rowsHeight - rowsPaddingBottom
        println("1080p metrics: h=${dm.heightPixels}px dp=$dp hero=${heroHeight / dp}dp rows=${rowsHeight / dp}dp visibleLimit=${visibleLimit / dp}dp rowMeasured=${row.measuredHeight / dp}dp metaTop=${metaTopInRow / dp}dp metaBottom=${posterMetaBottomInRows / dp}dp")
        assertTrue(
            "posterMeta bottom (${posterMetaBottomInRows / dp}dp) must fit inside rowsView (${visibleLimit / dp}dp)",
            posterMetaBottomInRows <= visibleLimit
        )
        // Verify home_content keeps heroChips GONE so DPAD_UP focus logic must check visibility.
        val home = android.view.LayoutInflater.from(ctx).inflate(R.layout.home_content, null)
        assertEquals(android.view.View.GONE, home.findViewById<android.view.View>(R.id.heroChips).visibility)
    }
}
