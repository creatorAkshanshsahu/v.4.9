package com.aktv.app

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class CinemaHomeActivityTest {

    private val sampleMovie = Movies.Title(
        imdb = "tt1234567",
        tmdb = 101,
        type = "movie",
        name = "Obsidian Odyssey",
        poster = "https://image.tmdb.org/t/p/w342/a.jpg",
        background = "https://image.tmdb.org/t/p/w1280/b.jpg",
        logo = "",
        year = "2026",
        rating = "8.7",
        genres = listOf("Sci-Fi", "Action"),
        description = "A crisp 4K cinema test title."
    )

    private val sampleSeries = Movies.Title(
        imdb = "tt7654321",
        tmdb = 202,
        type = "series",
        name = "Prism Horizon",
        poster = "",
        background = "",
        logo = "",
        year = "2025",
        rating = "9.0",
        genres = listOf("Drama"),
        description = "Test series."
    )

    @Before
    fun setUp() {
        CinemaWatchlist.clear(RuntimeEnvironment.getApplication())
    }

    @Test
    fun `cinema flavor sets correct BuildConfig flags and updater assetKey`() {
        assertTrue(BuildConfig.CINEMA_ONLY)
        assertFalse(BuildConfig.MOBILE)
        assertEquals("com.akshansh.aktv.cinema", BuildConfig.APPLICATION_ID)
        assertEquals("cinema-arm64", UpdateManifest.assetKey(listOf("arm64-v8a")))
        assertEquals("cinema-arm32", UpdateManifest.assetKey(listOf("armeabi-v7a")))
    }

    @Test
    fun `CinemaFilters exposes exactly 4 tabs and valid shelf filters`() {
        assertEquals(
            listOf("Discover", "Movies", "Series", "Watchlist"),
            CinemaFilters.Tab.values().map { it.label }
        )
        assertTrue(CinemaFilters.shelvesFor(CinemaFilters.Tab.DISCOVER, CinemaFilters.FilterChip.ALL).isNotEmpty())
        assertTrue(CinemaFilters.shelvesFor(CinemaFilters.Tab.MOVIES, CinemaFilters.FilterChip.HINDI).isNotEmpty())
        assertTrue(CinemaFilters.shelvesFor(CinemaFilters.Tab.SERIES, CinemaFilters.FilterChip.INDIAN).isNotEmpty())
        assertTrue(CinemaFilters.shelvesFor(CinemaFilters.Tab.WATCHLIST, CinemaFilters.FilterChip.ALL).isEmpty())
        assertTrue(CinemaFilters.shelvesFor(CinemaFilters.Tab.MOVIES, CinemaFilters.FilterChip.SYNC_VERIFIED).isEmpty())
    }

    @Test
    fun `CinemaFilters formats sync badges and title keys`() {
        assertNull(CinemaFilters.syncBadge(null))
        assertEquals("Synced", CinemaFilters.syncBadge(0L))
        assertEquals("Sync +75ms", CinemaFilters.syncBadge(75L))
        assertEquals("Sync -50ms", CinemaFilters.syncBadge(-50L))
        assertEquals("movie:101", CinemaFilters.syncTitleKey(sampleMovie))
        assertEquals("tv:202", CinemaFilters.syncTitleKey(sampleSeries))
    }

    @Test
    fun `CinemaWatchlist persists toggle and avoids duplicates`() {
        val ctx = RuntimeEnvironment.getApplication()
        assertFalse(CinemaWatchlist.contains(ctx, sampleMovie))
        assertTrue(CinemaWatchlist.toggle(ctx, sampleMovie))
        assertTrue(CinemaWatchlist.contains(ctx, sampleMovie))
        assertTrue(CinemaWatchlist.toggle(ctx, sampleSeries))
        assertEquals(listOf(sampleSeries.tmdb, sampleMovie.tmdb), CinemaWatchlist.load(ctx).map { it.tmdb })
        // Second toggle removes
        assertFalse(CinemaWatchlist.toggle(ctx, sampleMovie))
        assertFalse(CinemaWatchlist.contains(ctx, sampleMovie))
        assertEquals(1, CinemaWatchlist.load(ctx).size)
    }

    @Test
    fun `CinemaHomeActivity launches on Discover switches tabs and handles Back`() {
        val controller = Robolectric.buildActivity(CinemaHomeActivity::class.java).create().start().resume()
        val activity = controller.get()
        assertEquals(CinemaFilters.Tab.DISCOVER, activity.currentTab())

        activity.selectTab(CinemaFilters.Tab.MOVIES)
        assertEquals(CinemaFilters.Tab.MOVIES, activity.currentTab())

        activity.selectTab(CinemaFilters.Tab.WATCHLIST)
        assertEquals(CinemaFilters.Tab.WATCHLIST, activity.currentTab())

        // Back from non-Discover tab navigates back to Discover instead of closing
        assertTrue(activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK)))
        assertEquals(CinemaFilters.Tab.DISCOVER, activity.currentTab())
        assertFalse(activity.isFinishing)

        // Back from Discover exits cleanly
        assertTrue(activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK)))
        assertTrue(activity.isFinishing)
        controller.destroy()
    }

    @Test
    fun `CinemaHomeActivity contains zero Live TV EPG Stalker or Xtream startup warming`() {
        val candidates = listOf(
            "src/cinema/java/com/aktv/app/CinemaHomeActivity.kt",
            "app/src/cinema/java/com/aktv/app/CinemaHomeActivity.kt",
            "../app/src/cinema/java/com/aktv/app/CinemaHomeActivity.kt"
        )
        val file = candidates.map(::File).firstOrNull { it.isFile }
            ?: throw AssertionError("Could not locate CinemaHomeActivity.kt")
        val codeOnly = file.readLines()
            .filterNot { it.trimStart().startsWith("//") || it.trimStart().startsWith("*") }
            .joinToString("\n")
        for (forbidden in listOf("StalkerPortal", "XtreamClient", "LiveProviders", "TgResolver", "JjtvResolver", "JioM3uResolver", "ExternalEpg", "MainActivity")) {
            assertFalse("CinemaHomeActivity must not reference $forbidden", codeOnly.contains(forbidden))
        }
    }

    @Test
    fun `CinemaHomeActivity Sync Verified preserves non-zero title offset across tracks`() {
        val ctx = RuntimeEnvironment.getApplication()
        com.aktv.app.sync.AudioSyncStore.clearAll(ctx)
        CinemaWatchlist.toggle(ctx, sampleMovie)
        com.aktv.app.sync.AudioSyncStore.saveTitleOffset(
            ctx,
            com.aktv.app.sync.AudioSyncStore.SyncKey("movie:101", "4KHub", "hi"),
            100L
        )
        com.aktv.app.sync.AudioSyncStore.saveTitleOffset(
            ctx,
            com.aktv.app.sync.AudioSyncStore.SyncKey("movie:101", "4KHub", "en"),
            0L
        )
        val offsets = com.aktv.app.sync.AudioSyncStore.savedTitleOffsets(ctx)
        assertEquals(100L, offsets[CinemaFilters.syncTitleKey(sampleMovie)])
        assertEquals("Sync +100ms", CinemaFilters.syncBadge(offsets[CinemaFilters.syncTitleKey(sampleMovie)]))
        com.aktv.app.sync.AudioSyncStore.clearAll(ctx)
    }
}
