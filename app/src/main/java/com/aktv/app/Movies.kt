package com.aktv.app

import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.OkHttpClient

/**
 * Movie & series catalogue (TMDB: trending, genres, search, posters, backdrops, episodes) and the
 * structured title identities for the native TG Frost VOD player.
 */
object Movies {
    data class Title(
        val imdb: String, val tmdb: Int, val type: String, val name: String, val poster: String,
        val background: String, val logo: String, val year: String, val rating: String,
        val genres: List<String>, val description: String, val runtime: String = "", val cast: List<String> = emptyList(), val trailerKey: String = ""
    ) { val isSeries get() = type == "series" }

    data class Episode(val season: Int, val episode: Int, val name: String, val overview: String, val thumb: String)
    data class Shelf(
        val title: String,
        val type: String,
        val catalog: String,
        val genre: String?,
        val discoverQuery: String? = null
    )

    private const val TM = "https://api.themoviedb.org/3"
    private const val TMDB_KEY = "e86d249e1b4fc2dcd7d1f1cb09a004f8"   // TMDB v3 API key (catalogue, posters, search)
    private const val IMG = "https://image.tmdb.org/t/p"
    private val YOUTUBE_KEY_RX = Regex("[A-Za-z0-9_-]{6,64}")
    private val CACHE_KEY_SANITIZE_RX = Regex("[^A-Za-z0-9]")

    /**
     * Movies and Series are separate tabs with their own shelves. Order matters: the app shows each title only in the
     * first shelf that contains it, so the broad shelves come first and the genre shelves only add what is new.
     */
    val MOVIE_SHELVES: List<Shelf> = listOf(
        Shelf("Trending Now", "movie", "trending_day", null),
        Shelf("New Releases", "movie", "now_playing", null),
        Shelf("Trending This Week", "movie", "top", null),
        Shelf("Popular Worldwide", "movie", "popular_mv", null),
        Shelf("Upcoming Movies", "movie", "upcoming_mv", null),
        Shelf("Top Rated Movies", "movie", "imdbRating", null),
        Shelf("Netflix · Movies", "movie", "og_netflix_mv", null, "&with_watch_providers=8&watch_region=US&sort_by=popularity.desc"),
        Shelf("Prime Video · Movies", "movie", "og_prime_mv", null, "&with_watch_providers=9|119&watch_region=IN&sort_by=popularity.desc"),
        Shelf("Disney+ Hotstar", "movie", "og_hotstar_mv", null, "&with_watch_providers=2336|122|337&watch_region=IN&sort_by=popularity.desc"),
        Shelf("Apple TV+ · Movies", "movie", "og_apple_mv", null, "&with_watch_providers=350&watch_region=US&sort_by=popularity.desc"),
        Shelf("Max · HBO Movies", "movie", "og_max_mv", null, "&with_watch_providers=1899&watch_region=US&sort_by=popularity.desc"),
        Shelf("ZEE5 · Movies", "movie", "og_zee5_mv", null, "&with_watch_providers=232&watch_region=IN&sort_by=popularity.desc"),
        Shelf("Paramount+ · Movies", "movie", "og_paramount_mv", null, "&with_watch_providers=531&watch_region=US&sort_by=popularity.desc"),
        Shelf("Indian Cinema", "movie", "og_regional_hi_mv", null, "&with_original_language=hi&sort_by=popularity.desc&vote_count.gte=5"),
        Shelf("South Indian Hits", "movie", "og_regional_ta_te_mv", null, "&with_original_language=ta|te&sort_by=popularity.desc&vote_count.gte=10"),
        Shelf("Korean Cinema", "movie", "og_regional_ko_mv", null, "&with_original_language=ko&sort_by=popularity.desc&vote_count.gte=20")
    ) + listOf("Action", "Comedy", "Thriller", "Sci-Fi", "Horror", "Romance", "Animation", "Crime", "Drama", "Family", "Fantasy", "Mystery", "Adventure", "Documentary")
        .map { Shelf("$it movies", "movie", "top", it) }

    val SERIES_SHELVES: List<Shelf> = listOf(
        Shelf("Trending Series Today", "series", "trending_day", null),
        Shelf("New Episodes & On The Air", "series", "on_the_air", null),
        Shelf("Airing Today", "series", "airing_today", null),
        Shelf("Trending This Week", "series", "top", null),
        Shelf("Popular Series", "series", "popular_tv", null),
        Shelf("Top Rated Series", "series", "imdbRating", null),
        Shelf("Netflix · Series", "series", "og_netflix_tv", null, "&with_watch_providers=8&watch_region=US&sort_by=popularity.desc"),
        Shelf("Prime Video · Series", "series", "og_prime_tv", null, "&with_watch_providers=9|119&watch_region=IN&sort_by=popularity.desc"),
        Shelf("Disney+ Hotstar · Series", "series", "og_hotstar_tv", null, "&with_watch_providers=2336|122|337&watch_region=IN&sort_by=popularity.desc"),
        Shelf("Apple TV+", "series", "og_apple_tv", null, "&with_watch_providers=350&watch_region=US&sort_by=popularity.desc"),
        Shelf("Max · HBO", "series", "og_max_tv", null, "&with_watch_providers=1899&watch_region=US&sort_by=popularity.desc"),
        Shelf("SonyLIV · Series", "series", "og_sonyliv_tv", null, "&with_watch_providers=237&watch_region=IN&sort_by=popularity.desc"),
        Shelf("Hulu · Series", "series", "og_hulu_tv", null, "&with_watch_providers=15&watch_region=US&sort_by=popularity.desc"),
        Shelf("Crunchyroll · Anime", "series", "og_crunchyroll_tv", null, "&with_watch_providers=283&watch_region=US&sort_by=popularity.desc"),
        Shelf("Indian Web Series", "series", "og_regional_hi_tv", null, "&with_original_language=hi&sort_by=popularity.desc&vote_count.gte=5"),
        Shelf("Korean Dramas", "series", "og_regional_ko_tv", null, "&with_original_language=ko&sort_by=popularity.desc&vote_count.gte=10")
    ) + listOf("Action", "Comedy", "Crime", "Drama", "Sci-Fi", "Animation", "Mystery", "Thriller", "Horror", "Romance", "Family", "Documentary", "Reality-TV")
        .map { Shelf("$it series", "series", "top", it) }

    /** Streaming platform & regional shelves shown in the OG & Platforms hub (`tab = 8`). */
    val PLATFORM_SHELVES: List<Shelf> = listOf(
        Shelf("Netflix · Movies", "movie", "og_netflix_mv", null, "&with_watch_providers=8&watch_region=US&sort_by=popularity.desc"),
        Shelf("Netflix · Series", "series", "og_netflix_tv", null, "&with_watch_providers=8&watch_region=US&sort_by=popularity.desc"),
        Shelf("Prime Video · Movies", "movie", "og_prime_mv", null, "&with_watch_providers=9|119&watch_region=IN&sort_by=popularity.desc"),
        Shelf("Prime Video · Series", "series", "og_prime_tv", null, "&with_watch_providers=9|119&watch_region=IN&sort_by=popularity.desc"),
        Shelf("Disney+ Hotstar", "movie", "og_hotstar_mv", null, "&with_watch_providers=2336|122|337&watch_region=IN&sort_by=popularity.desc"),
        Shelf("SonyLIV", "series", "og_sonyliv_tv", null, "&with_watch_providers=237&watch_region=IN&sort_by=popularity.desc"),
        Shelf("ZEE5", "movie", "og_zee5_mv", null, "&with_watch_providers=232&watch_region=IN&sort_by=popularity.desc"),
        Shelf("Apple TV+", "series", "og_apple_tv", null, "&with_watch_providers=350&watch_region=US&sort_by=popularity.desc"),
        Shelf("Max · HBO", "series", "og_max_tv", null, "&with_watch_providers=1899&watch_region=US&sort_by=popularity.desc"),
        Shelf("Crunchyroll · Anime", "series", "og_crunchyroll_tv", null, "&with_watch_providers=283&watch_region=US&sort_by=popularity.desc"),
        Shelf("Indian Cinema", "movie", "og_regional_hi_mv", null, "&with_original_language=hi&sort_by=popularity.desc&vote_count.gte=5"),
        Shelf("Korean Dramas", "series", "og_regional_ko_tv", null, "&with_original_language=ko&sort_by=popularity.desc&vote_count.gte=10")
    )

    fun shelves(type: String) = if (type == "series") SERIES_SHELVES else MOVIE_SHELVES

    private val MOVIE_GENRES = mapOf(28 to "Action", 12 to "Adventure", 16 to "Animation", 35 to "Comedy", 80 to "Crime", 99 to "Documentary",
        18 to "Drama", 10751 to "Family", 14 to "Fantasy", 9648 to "Mystery", 10749 to "Romance", 878 to "Sci-Fi", 53 to "Thriller", 27 to "Horror")
    private val TV_GENRES = mapOf(10759 to "Action & Adventure", 16 to "Animation", 35 to "Comedy", 80 to "Crime", 99 to "Documentary", 18 to "Drama",
        9648 to "Mystery", 10764 to "Reality", 10765 to "Sci-Fi & Fantasy")
    private val MOVIE_IDS = mapOf("Action" to 28, "Comedy" to 35, "Thriller" to 53, "Sci-Fi" to 878, "Horror" to 27, "Romance" to 10749, "Animation" to 16,
        "Crime" to 80, "Drama" to 18, "Family" to 10751, "Fantasy" to 14, "Mystery" to 9648, "Adventure" to 12, "Documentary" to 99)
    private val TV_IDS = mapOf(
        "Action" to 10759, "Comedy" to 35, "Crime" to 80, "Drama" to 18, "Sci-Fi" to 10765,
        "Animation" to 16, "Mystery" to 9648, "Thriller" to 9648, "Horror" to 9648,
        "Romance" to 18, "Family" to 10751, "Documentary" to 99, "Reality-TV" to 10764
    )

    data class Timing(val stage: String, val elapsedMs: Long, val cacheHit: Boolean)
    private data class DetailCache(val savedAt: Long, val title: Title, val episodes: List<Episode>)
    private val cache = HashMap<String, List<Title>>()
    private val detailCache = HashMap<String, DetailCache>()
    private val recCache = HashMap<String, List<Title>>()
    private val recRequests = MetadataRequestCoalescer<String, List<Title>>()
    private val trailerCache = HashMap<String, Pair<Long, String?>>()
    private val prefetchStarted = AtomicBoolean(false)
    private val prefetcher = Executors.newSingleThreadExecutor { r -> Thread(r, "aktv-vod-prefetch").apply { isDaemon = true } }
    @Volatile var timingListener: ((Timing) -> Unit)? = null
    /** Set by the app: shelves and title details are persisted under app-private files/tmdb. */
    @Volatile var diskDir: java.io.File? = null

    private fun timing(stage: String, startedNs: Long, hit: Boolean) {
        val event = Timing(stage, ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L), hit)
        try { timingListener?.invoke(event) } catch (_: Exception) { }
    }

    /** Light launch warm-up: top visible movie and series shelves, away from the UI thread. */
    fun prefetchOnLaunch() {
        if (!prefetchStarted.compareAndSet(false, true)) return
        prefetcher.execute {
            (MOVIE_SHELVES.take(2) + SERIES_SHELVES.take(2)).forEach { shelf ->
                try { shelf(shelf) } catch (_: Exception) { }
            }
        }
    }

    private val catalogHttp = CatalogHttpTransport(OkHttpClient.Builder()
        .dns(CatalogDns(fallbackDns = GoogleDohDns()))
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(14, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(false)
        .build())

    private fun http(u: String): String = catalogHttp.get(u)

    private fun tm(path: String, q: String = "") = "$TM$path?api_key=$TMDB_KEY&language=en-US$q"
    private fun s(o: JSONObject, k: String) = if (o.isNull(k)) "" else o.optString(k, "")

    internal fun videoKey(o: JSONObject): String {
        val videos = o.optJSONObject("videos")?.optJSONArray("results") ?: return ""
        val candidates = (0 until videos.length()).mapNotNull { videos.optJSONObject(it) }
            .filter { s(it, "site").equals("YouTube", true) && s(it, "key").matches(YOUTUBE_KEY_RX) }
        return candidates.firstOrNull { s(it, "type").equals("Trailer", true) && it.optBoolean("official") }?.optString("key")
            ?: candidates.firstOrNull { s(it, "type").equals("Trailer", true) }?.optString("key")
            ?: candidates.firstOrNull { s(it, "type").equals("Teaser", true) && it.optBoolean("official") }?.optString("key")
            ?: candidates.firstOrNull { s(it, "type").equals("Teaser", true) }?.optString("key")
            ?: candidates.firstOrNull { s(it, "type").equals("Clip", true) }?.optString("key").orEmpty()
    }

    /** One TMDB movie / TV object (list item or full details) as a Title. [imdb] is just our unique id: "mv123" / "tv123". */
    private fun parse(o: JSONObject, type: String): Title? {
        val id = o.optInt("id", 0)
        val series = type == "series"
        val name = s(o, if (series) "name" else "title")
        val poster = s(o, "poster_path")
        if (id <= 0 || name.isEmpty() || poster.isEmpty()) return null
        val bg = s(o, "backdrop_path")
        val ra = o.optDouble("vote_average", 0.0)
        val map = if (series) TV_GENRES else MOVIE_GENRES
        val genres = ArrayList<String>()
        o.optJSONArray("genre_ids")?.let { g -> for (i in 0 until g.length()) map[g.optInt(i)]?.let { genres.add(it) } }
        o.optJSONArray("genres")?.let { g -> for (i in 0 until g.length()) g.optJSONObject(i)?.optString("name")?.takeIf { it.isNotEmpty() }?.let { genres.add(it) } }
        val rt = if (series) o.optJSONArray("episode_run_time")?.optInt(0, 0) ?: 0 else o.optInt("runtime", 0)
        val cast = o.optJSONObject("credits")?.optJSONArray("cast")?.let { a ->
            (0 until minOf(a.length(), 12)).mapNotNull { a.optJSONObject(it)?.optString("name")?.trim()?.takeIf(String::isNotEmpty)?.take(70) }.distinct()
        }.orEmpty()
        return Title(
            (if (series) "tv" else "mv") + id, id, type, name, "$IMG/w342$poster", if (bg.isEmpty()) "" else "$IMG/w1280$bg", "",
            s(o, if (series) "first_air_date" else "release_date").take(4),
            if (ra > 0) "%.1f".format(java.util.Locale.US, ra) else "", genres, s(o, "overview"), if (rt > 0) "${rt}m" else "", cast, videoKey(o)
        )
    }

    private fun results(body: String, type: String): List<Title> {
        val arr = JSONObject(body).optJSONArray("results") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let { o -> parse(o, type) } }
    }

    /** One shelf of titles (first TMDB page, cached for the session and for 12 h on disk). Every title has a TMDB id; native source availability is checked separately. */
    fun shelf(sh: Shelf): List<Title> {
        val key = "${sh.type}/${sh.catalog}/${sh.genre}"
        return shelfRequests.execute(key) { loadShelf(sh, key) }
    }

    private fun loadShelf(sh: Shelf, key: String): List<Title> {
        val started = System.nanoTime()
        synchronized(cache) { cache[key] }?.let { timing("catalog-shelf", started, true); return it }
        val kind = if (sh.type == "series") "tv" else "movie"
        val path = when {
            sh.discoverQuery != null || sh.genre != null -> "/discover/$kind"
            sh.catalog == "now_playing" && kind == "movie" -> "/movie/now_playing"
            sh.catalog == "upcoming_mv" && kind == "movie" -> "/movie/upcoming"
            sh.catalog == "popular_mv" || sh.catalog == "popular_tv" -> "/$kind/popular"
            sh.catalog == "on_the_air" && kind == "tv" -> "/tv/on_the_air"
            sh.catalog == "airing_today" && kind == "tv" -> "/tv/airing_today"
            sh.catalog == "trending_day" -> "/trending/$kind/day"
            sh.catalog == "imdbRating" -> "/$kind/top_rated"
            else -> "/trending/$kind/week"
        }
        val extra = when {
            sh.discoverQuery != null -> sh.discoverQuery
            sh.genre != null -> {
                val gid = (if (sh.type == "series") TV_IDS else MOVIE_IDS)[sh.genre] ?: 0
                "&with_genres=$gid&sort_by=popularity.desc&vote_count.gte=300"
            }
            else -> ""
        }
        val f = diskDir?.let { java.io.File(it, "tmdb_" + key.replace(CACHE_KEY_SANITIZE_RX, "_") + ".json") }
        val fresh = f != null && f.exists() && System.currentTimeMillis() - f.lastModified() < 12 * 3600_000L
        if (fresh) {
            val cached = try { results(f!!.readText(), sh.type).distinctBy { it.imdb } } catch (_: Exception) { emptyList() }
            if (cached.isNotEmpty()) {
                synchronized(cache) { cache[key] = cached }
                timing("catalog-shelf", started, true)
                return cached
            }
            // An empty/corrupt cache must not turn every later retry into the same empty catalogue.
            try { f?.delete() } catch (_: Exception) {}
        }
        val body = try {
            // Hero/top trending shelf returns page 1 in a single RTT for instant cold-start posters;
            // deeper shelves fetch pages 1 & 2 concurrently on VodIoPool so rows stay full in 1 RTT.
            val pages = if (sh.catalog == "trending_day" && sh.genre == null && sh.discoverQuery == null) listOf(1) else listOf(1, 2)
            val pageArrays = VodIoPool.mapParallel(pages, timeoutMs = 12_000L, maxConcurrency = 2) { page ->
                runCatching { JSONObject(http(tm(path, "$extra&page=$page"))).optJSONArray("results") }.getOrNull()
            }
            if (pageArrays.firstOrNull() == null) throw java.io.IOException("TMDB response missing results")
            val merged = org.json.JSONArray()
            for (arr in pageArrays) {
                if (arr != null) {
                    for (i in 0 until arr.length()) merged.put(arr.get(i))
                }
            }
            if (merged.length() == 0) throw java.io.IOException("TMDB response empty results")
            JSONObject().put("results", merged).toString()
        } catch (e: Exception) {
            val stale = try { f?.takeIf { it.exists() }?.readText()?.let { results(it, sh.type).distinctBy { title -> title.imdb } } }
                catch (_: Exception) { null }
            if (!stale.isNullOrEmpty()) {
                synchronized(cache) { cache[key] = stale }
                timing("catalog-shelf", started, true)
                return stale
            }
            throw e
        }
        val out = results(body, sh.type).distinctBy { it.imdb }
        // Never persist/cache an empty or malformed catalogue response: a subsequent retry must try the network again.
        if (out.isNotEmpty()) {
            synchronized(cache) { cache[key] = out }
            try { f?.writeText(body) } catch (_: Exception) {}
        }
        timing("catalog-shelf", started, false)
        return out
    }

    /** [only] = "movie" or "series" searches just that catalogue (each tab has its own search); null searches both. */
    fun search(q: String, only: String? = null): List<Title> {
        val enc = URLEncoder.encode(q, "UTF-8").replace("+", "%20")
        return (if (only != null) listOf(only) else listOf("movie", "series")).flatMap { t ->
            try { results(http(tm("/search/" + (if (t == "series") "tv" else "movie"), "&query=$enc&include_adult=false")), t) }
            catch (_: Exception) { emptyList() }
        }
    }

    private val shelfRequests = MetadataRequestCoalescer<String, List<Title>>()
    private val detailRequests = MetadataRequestCoalescer<String, Pair<Title?, List<Episode>>>()
    private const val DETAIL_TTL_MS = 7L * 24 * 3600_000L
    private fun detailFile(type: String, id: Int) = diskDir?.let { java.io.File(it, "tmdb_detail_${type}_$id.json") }

    private fun detailJson(savedAt: Long, title: Title, episodes: List<Episode>) = JSONObject()
        .put("savedAt", savedAt)
        .put("title", JSONObject().put("imdb", title.imdb).put("tmdb", title.tmdb).put("type", title.type)
            .put("name", title.name).put("poster", title.poster).put("background", title.background).put("logo", title.logo)
            .put("year", title.year).put("rating", title.rating).put("genres", org.json.JSONArray(title.genres))
            .put("description", title.description).put("runtime", title.runtime).put("cast", org.json.JSONArray(title.cast))
            .put("trailerKey", title.trailerKey))
        .put("episodes", org.json.JSONArray().apply {
            episodes.forEach { put(JSONObject().put("season", it.season).put("episode", it.episode).put("name", it.name)
                .put("overview", it.overview).put("thumb", it.thumb)) }
        })

    private fun detailFromJson(raw: String): DetailCache? = try {
        val o = JSONObject(raw); val t = o.getJSONObject("title")
        val title = Title(t.optString("imdb"), t.optInt("tmdb"), t.optString("type"), t.optString("name"),
            t.optString("poster"), t.optString("background"), t.optString("logo"), t.optString("year"), t.optString("rating"),
            t.optJSONArray("genres")?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty(),
            t.optString("description"), t.optString("runtime"),
            t.optJSONArray("cast")?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty(), t.optString("trailerKey"))
        val episodes = o.optJSONArray("episodes")?.let { a ->
            (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let { e ->
                Episode(e.optInt("season"), e.optInt("episode"), e.optString("name"), e.optString("overview"), e.optString("thumb"))
            } }
        }.orEmpty()
        DetailCache(o.optLong("savedAt"), title, episodes)
    } catch (_: Exception) { null }

    /** Full title details are disk-cached per TMDB identity; episode season/episode identity is preserved exactly. */
    fun details(type: String, tmdb: Int): Pair<Title?, List<Episode>> {
        require(type == "movie" || type == "series") { "Unsupported catalogue type" }
        require(tmdb > 0) { "Invalid TMDB identity" }
        return detailRequests.execute("$type:$tmdb") { loadDetails(type, tmdb) }
    }

    private fun loadDetails(type: String, tmdb: Int): Pair<Title?, List<Episode>> {
        val started = System.nanoTime()
        val key = "$type:$tmdb"
        val memory = synchronized(detailCache) { detailCache[key] }
        if (memory != null && System.currentTimeMillis() - memory.savedAt < DETAIL_TTL_MS) {
            timing("title-details", started, true); return memory.title to memory.episodes
        }
        val file = detailFile(type, tmdb)
        val disk = try { file?.takeIf { it.exists() }?.readText()?.let(::detailFromJson) } catch (_: Exception) { null }
        val stale = disk ?: memory
        if (disk != null && System.currentTimeMillis() - disk.savedAt < DETAIL_TTL_MS) {
            synchronized(detailCache) { detailCache[key] = disk }
            timing("title-details", started, true); return disk.title to disk.episodes
        }
        try {
            val series = type == "series"
            val kind = if (series) "tv" else "movie"
            val append = "&append_to_response=images,credits,videos&include_image_language=en,null"
            val m = JSONObject(http(tm("/$kind/$tmdb", append)))
            val t0 = parse(m, type)
            if (t0 == null) {
                if (stale != null) {
                    synchronized(detailCache) { detailCache[key] = stale }
                    timing("title-details", started, true)
                    return stale.title to stale.episodes
                }
                timing("title-details", started, false)
                return null to emptyList()
            }
            val logo = m.optJSONObject("images")?.optJSONArray("logos")?.optJSONObject(0)?.let { s(it, "file_path") } ?: ""
            val title = if (logo.isEmpty()) t0 else t0.copy(logo = "$IMG/w500$logo")
            if (!series) {
                val loaded = DetailCache(System.currentTimeMillis(), title, emptyList())
                saveDetail(key, file, loaded); timing("title-details", started, false)
                return title to emptyList()
            }
            val nums = ArrayList<Int>()
            m.optJSONArray("seasons")?.let { a -> for (i in 0 until a.length()) {
                val n = a.optJSONObject(i)?.optInt("season_number", 0) ?: 0
                if (n > 0) nums.add(n)
            } }
            val eps = ArrayList<Episode>()
            for (chunk in nums.chunked(20)) {
                val o = try { JSONObject(http(tm("/tv/$tmdb", "&append_to_response=" + chunk.joinToString(",") { "season/$it" }))) }
                    catch (_: Exception) { continue }
                for (n in chunk) {
                    val arr = o.optJSONObject("season/$n")?.optJSONArray("episodes") ?: continue
                    for (i in 0 until arr.length()) {
                        val e = arr.optJSONObject(i) ?: continue
                        val ep = e.optInt("episode_number", 0); if (ep <= 0) continue
                        val still = s(e, "still_path")
                        eps.add(Episode(n, ep, s(e, "name").ifEmpty { "Episode $ep" }, s(e, "overview"), if (still.isEmpty()) "" else "$IMG/w300$still"))
                    }
                }
            }
            val ordered = eps.distinctBy { it.season * 10000 + it.episode }.sortedWith(compareBy({ it.season }, { it.episode }))
            val loaded = DetailCache(System.currentTimeMillis(), title, ordered)
            saveDetail(key, file, loaded); timing("title-details", started, false)
            return title to ordered
        } catch (error: Exception) {
            if (stale != null) {
                synchronized(detailCache) { detailCache[key] = stale }
                timing("title-details", started, true); return stale.title to stale.episodes
            }
            timing("title-details", started, false)
            throw error
        }
    }

    private fun saveDetail(key: String, file: java.io.File?, value: DetailCache) {
        synchronized(detailCache) { detailCache[key] = value }
        try { file?.writeText(detailJson(value.savedAt, value.title, value.episodes).toString()) } catch (_: Exception) { }
    }

    /** TMDB YouTube trailer/teaser key, reusing the cached title-details response where available. */
    fun trailerKey(type: String, tmdb: Int): String? {
        require(type == "movie" || type == "series")
        require(tmdb > 0)
        synchronized(detailCache) { detailCache["$type:$tmdb"]?.title?.trailerKey?.takeIf(String::isNotEmpty) }?.let { return it }
        return details(type, tmdb).first?.trailerKey?.takeIf(String::isNotEmpty)
    }

    /**
     * Personalized similar/recommended titles for a TMDB movie or series, cached in memory and on disk
     * for 24 hours. Merges `/recommendations` with `/similar` when recommendations are sparse.
     */
    fun recommendations(type: String, tmdb: Int): List<Title> {
        if (tmdb <= 0 || (type != "movie" && type != "series")) return emptyList()
        val key = "rec:$type:$tmdb"
        synchronized(recCache) { recCache[key] }?.let { return it }
        return recRequests.execute(key) {
            synchronized(recCache) { recCache[key] }?.let { return@execute it }
            val file = diskDir?.let { java.io.File(it, "tmdb_rec_${type}_$tmdb.json") }
            val fresh = file != null && file.exists() && System.currentTimeMillis() - file.lastModified() < 24 * 3600_000L
            if (fresh) {
                val cached = try { results(file!!.readText(), type).distinctBy { it.imdb } } catch (_: Exception) { emptyList() }
                if (cached.isNotEmpty()) {
                    synchronized(recCache) { recCache[key] = cached }
                    return@execute cached
                }
            }
            val kind = if (type == "series") "tv" else "movie"
            val recs = try { results(http(tm("/$kind/$tmdb/recommendations", "&page=1")), type) } catch (_: Exception) { emptyList() }
            val combined = if (recs.size >= 8) {
                recs.distinctBy { it.imdb }
            } else {
                val sim = try { results(http(tm("/$kind/$tmdb/similar", "&page=1")), type) } catch (_: Exception) { emptyList() }
                (recs + sim).distinctBy { it.imdb }
            }
            if (combined.isNotEmpty()) {
                synchronized(recCache) { recCache[key] = combined }
                try {
                    val arr = org.json.JSONArray()
                    combined.take(24).forEach { t ->
                        arr.put(JSONObject()
                            .put("id", t.tmdb)
                            .put(if (type == "series") "name" else "title", t.name)
                            .put("poster_path", t.poster.removePrefix("$IMG/w342"))
                            .put("backdrop_path", t.background.removePrefix("$IMG/w1280"))
                            .put(if (type == "series") "first_air_date" else "release_date", t.year)
                            .put("vote_average", t.rating.toDoubleOrNull() ?: 0.0)
                            .put("overview", t.description)
                            .put("genres", org.json.JSONArray().apply { t.genres.forEach { g -> put(JSONObject().put("name", g)) } }))
                    }
                    file?.writeText(JSONObject().put("results", arr).toString())
                } catch (_: Exception) { }
                return@execute combined
            }
            val stale = try { file?.takeIf { it.exists() }?.readText()?.let { results(it, type).distinctBy { title -> title.imdb } } }
                catch (_: Exception) { emptyList() } ?: emptyList()
            if (stale.isNotEmpty()) synchronized(recCache) { recCache[key] = stale }
            stale
        }
    }

    /**
     * Builds personalized recommendation shelves ("Recommended For You" + "Because You Watched <Title>")
     * from watch history [recent], excluding titles already watched and deduplicating across rows.
     */
    fun buildPersonalRows(
        recent: List<Title>,
        targetType: String? = null,
        fetchRecs: (String, Int) -> List<Title> = ::recommendations
    ): List<Pair<String, List<Title>>> {
        val seeds = recent.filter { it.tmdb > 0 && (targetType == null || it.type == targetType) }
        if (seeds.isEmpty()) return emptyList()
        val watchedIds = recent.map { it.imdb }.toSet()
        val seedGenres = seeds.flatMap { it.genres }.map { it.lowercase(java.util.Locale.ROOT) }.groupingBy { it }.eachCount()
        val candidateLists = seeds.take(3).map { seed ->
            seed to runCatching { fetchRecs(seed.type, seed.tmdb) }.getOrDefault(emptyList())
                .filter { it.imdb !in watchedIds }
        }
        val out = ArrayList<Pair<String, List<Title>>>()
        val shown = HashSet<String>(watchedIds)

        // Score union across recent seeds: multi-seed overlap + genre affinity + rating.
        val scores = LinkedHashMap<String, Pair<Title, Double>>()
        for ((seedIndex, pair) in candidateLists.withIndex()) {
            val weight = (3 - seedIndex).toDouble()
            for ((pos, item) in pair.second.withIndex()) {
                val genreBonus = item.genres.sumOf { g -> (seedGenres[g.lowercase(java.util.Locale.ROOT)] ?: 0) * 1.5 }
                val ratingBonus = (item.rating.toDoubleOrNull() ?: 6.0) * 0.4
                val score = weight * (25.0 - pos.coerceAtMost(20)) + genreBonus + ratingBonus
                val prev = scores[item.imdb]
                scores[item.imdb] = item to ((prev?.second ?: 0.0) + score)
            }
        }
        val forYou = scores.values
            .sortedByDescending { it.second }
            .map { it.first }
            .filter { targetType == null || it.type == targetType }
            .take(20)
        if (forYou.isNotEmpty()) {
            forYou.forEach { shown.add(it.imdb) }
            val label = when (targetType) {
                "movie" -> "Recommended Movies For You"
                "series" -> "Recommended Series For You"
                else -> "Recommended For You"
            }
            out += label to forYou
        }

        val topSeed = candidateLists.firstOrNull { pair -> pair.second.any { it.imdb !in shown } }
            ?: candidateLists.firstOrNull { it.second.isNotEmpty() }
        if (topSeed != null) {
            val unique = topSeed.second.filter { shown.add(it.imdb) }.ifEmpty { topSeed.second }.take(20)
            if (unique.isNotEmpty()) {
                out += "Because You Watched ${topSeed.first.name}" to unique
            }
        }
        return out
    }

    // ---------- continue watching (saved positions from the player) ----------
    fun saveTitle(p: android.content.SharedPreferences, t: Title) {
        val o = JSONObject().put("imdb", t.imdb).put("tmdb", t.tmdb).put("type", t.type).put("name", t.name)
            .put("poster", t.poster).put("background", t.background).put("logo", t.logo).put("year", t.year)
            .put("rating", t.rating).put("desc", t.description).put("genres", t.genres.joinToString("|"))
        val list = recent(p).filter { it.imdb != t.imdb }.toMutableList()
        val arr = org.json.JSONArray().put(o)
        list.take(19).forEach { r ->
            arr.put(JSONObject().put("imdb", r.imdb).put("tmdb", r.tmdb).put("type", r.type).put("name", r.name)
                .put("poster", r.poster).put("background", r.background).put("logo", r.logo).put("year", r.year)
                .put("rating", r.rating).put("desc", r.description).put("genres", r.genres.joinToString("|")))
        }
        p.edit().putString("movie_recent", arr.toString()).apply()
    }

    fun recent(p: android.content.SharedPreferences): List<Title> = try {
        val arr = org.json.JSONArray(p.getString("movie_recent", "[]"))
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            Title(s(o, "imdb"), o.optInt("tmdb"), s(o, "type"), s(o, "name"), s(o, "poster"), s(o, "background"),
                s(o, "logo"), s(o, "year"), s(o, "rating"), s(o, "genres").split("|").filter { it.isNotEmpty() }, s(o, "desc"))
        }
    } catch (_: Exception) { emptyList() }
}
