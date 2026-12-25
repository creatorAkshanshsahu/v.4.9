package com.aktv.app

import android.content.Context
import java.io.ByteArrayOutputStream
import java.net.URI
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * theogpiratebot.online's movie and series servers, played by the **native** player.
 *
 * The site publishes no stream of its own: each of its servers is a third party embed player keyed by a
 * stable name (`vidstucki`, `vidfast`, `vidlink`, …). What those players have in common is that the page
 * they serve for a title contains the address of the stream it will play - a bare `.m3u8`/`.mp4`, or a
 * JSON field holding one, or one more embed in an iframe. That is what this resolver reads: it asks each
 * server's page for the title, takes the media addresses the page itself names, and hands them to the
 * same native Media3 player that plays TG FROST and TG OUT. Nothing is decrypted, no DRM is bypassed, and
 * a server that answers with no address simply contributes no source.
 *
 * The addresses are read fresh on every title, because a provider rotates them; the alternative - storing
 * one - would be a dead source within hours. Every address found is probed before it is played by the
 * player's normal preflight, so a dead one is skipped instead of shown as a black screen.
 */
internal object OgNative {

    const val SITE = "https://theogpiratebot.online"

    /**
     * The site's own player as it is served today: one embed per title, on its own deployment.
     *
     * `embed/movie/{tmdb}` and `embed/tv/{tmdb}/{season}/{episode}` are the addresses the site's
     * documentation publishes, and the page answers with the playback backend's ticket route for that
     * title - the same relay the browser player uses. It is read before the third-party servers because
     * it is the one the site itself plays first.
     */
    const val ELFURA = "https://embed.theogpiratebot.online"

    fun embedUrl(title: FrostTitle): String =
        if (title.isSeries) "$ELFURA/embed/tv/${title.id}/${title.season}/${title.episode}"
        else "$ELFURA/embed/movie/${title.id}"
    private const val MAX_BYTES = 4 * 1024 * 1024
    private const val MAX_CANDIDATES = 12

    /** One of the site's servers: a stable key, the label the viewer sees, and the page it embeds. */
    internal class Server(val key: String, val label: String, val embed: (FrostTitle) -> String)

    private fun kind(title: FrostTitle) = if (title.isSeries) "tv" else "movie"

    private fun path(title: FrostTitle) =
        if (title.isSeries) "${title.id}/${title.season}/${title.episode}" else "${title.id}"

    /**
     * The embed families the site's own player lists. Each is asked for the title in its own addressing
     * scheme; a family whose page names no media address contributes nothing.
     */
    val SERVERS: List<Server> = listOf(
        Server("vidstuck", "Vidstuck") { t -> "https://vidstuck.xyz/embed/${kind(t)}/${path(t)}" },
        Server("vidfast", "Vidfast") { t -> "https://vidfast.pro/${kind(t)}/${path(t)}?autoPlay=true" },
        Server("vidlink", "Vidlink") { t -> "https://vidlink.pro/${kind(t)}/${path(t)}" },
    )

    fun server(key: String): Server? = SERVERS.firstOrNull { it.key == key }

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS).readTimeout(12, TimeUnit.SECONDS).callTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true).followSslRedirects(true).build()

    /** The application context, so a page whose stream only exists after its scripts run can still be read. */
    @Volatile var appContext: Context? = null

    /** What each server said, so a title with no source explains itself instead of just failing. */
    @Volatile private var outcome = ""

    fun lastOutcome(): String = outcome

    /** The same lines in full, one per line, for the player's details dialog. */
    @Volatile private var report = ""
    fun lastReport(): String = report

    /** What was found for a title, so a second open is instant and the entry never vanishes from the menu. */
    private data class Memo(val until: Long, val sources: List<FrostSource>)
    private val memo = HashMap<String, Memo>()
    private fun memoKey(t: FrostTitle) = "${t.type}:${t.id}:${t.season}:${t.episode}"

    fun cached(title: FrostTitle): List<FrostSource> = synchronized(memo) {
        memo[memoKey(title)]?.takeIf { it.until > System.currentTimeMillis() }?.sources
    } ?: emptyList()

    /** Every server, in the site's order: Elfura (`embed.theogpiratebot.online`) + native VidLink first, then fallbacks. */
    fun resolve(title: FrostTitle, fresh: Boolean = false): List<FrostSource> {
        // A stream found for this title a moment ago is reused: starting a film must not cost another search.
        cached(title).takeIf { !fresh && it.isNotEmpty() }?.let { return it }
        val found = LinkedHashSet<FrostSource>()
        val notes = mutableListOf<String>()
        // Run active verified resolvers in parallel: VidRift (Orion Hindi/Original MP4 + Atlas/Titan/BigBang HLS),
        // VidLink (fast Multi-Audio DASH/MP4), AutoEmbed (Nitro/Castle/StreamFlix), and ArchiveHD.
        val pool = Executors.newFixedThreadPool(7) { r -> Thread(r, "aktv-og-resolve").apply { isDaemon = true } }
        val cs = ExecutorCompletionService<Pair<String, List<FrostSource>>>(pool)
        val resolvers: List<Pair<String, () -> List<FrostSource>>> = listOf(
            "vidgolf" to {
                val raw = runCatching { VidGolfClient.resolve(title) }.getOrDefault(emptyList())
                FrostPreflight.keep(raw, maxWaitSeconds = 2L)
            },
            "vidembed" to {
                val raw = runCatching { VidEmbedClient.resolve(title) }.getOrDefault(emptyList())
                FrostPreflight.keep(raw.take(4), maxWaitSeconds = 2L)
            },
            "vidrift" to {
                val raw = runCatching { VidRiftClient.resolve(title) }.getOrDefault(emptyList())
                val orion = raw.filter { it.scraperName.contains("Orion", true) }
                val others = FrostPreflight.keep(raw.filterNot { it.scraperName.contains("Orion", true) }.take(6), maxWaitSeconds = 2L)
                orion + others
            },
            "hdplay4u" to {
                val raw = runCatching { HdPlay4uClient.resolve(title) }.getOrDefault(emptyList())
                FrostPreflight.keep(raw.take(4), maxWaitSeconds = 2L)
            },
            "4khub" to {
                val raw = runCatching { FourKHubClient.resolve(title) }.getOrDefault(emptyList())
                val reps = raw.distinctBy { src ->
                    runCatching { URI(src.url).host?.lowercase() }.getOrNull().orEmpty().ifBlank { src.identity }
                }
                val aliveHosts = FrostPreflight.keep(reps, maxWaitSeconds = 2L)
                    .map { src -> runCatching { URI(src.url).host?.lowercase() }.getOrNull().orEmpty().ifBlank { src.identity } }
                    .toSet()
                if (aliveHosts.isEmpty()) emptyList()
                else raw.filter { src ->
                    val h = runCatching { URI(src.url).host?.lowercase() }.getOrNull().orEmpty().ifBlank { src.identity }
                    h in aliveHosts
                }
            },
            "vidlink" to {
                val raw = runCatching { VidLinkClient.resolveDefault(title) }.getOrDefault(emptyList())
                FrostPreflight.keep(raw.take(4), maxWaitSeconds = 2L)
            },
            "autoembed" to {
                val raw = runCatching { AutoEmbedClient.resolve(title) }.getOrDefault(emptyList())
                val uhd = raw.filter { it.quality.contains("2160") || it.quality.contains("4k", true) }
                val candidates = (raw.take(14) + uhd).distinctBy { it.identity }
                // Probe at most 1 URL per CDN host so signed MovieBox edges (bcdn6.hakunaymatata.com) aren't
                // burst rate-limited by 12+ parallel Range probes right before 4K playback starts.
                val reps = candidates.distinctBy { src ->
                    runCatching { URI(src.url).host?.lowercase() }.getOrNull().orEmpty().ifBlank { src.identity }
                }
                val aliveHosts = FrostPreflight.keep(reps, maxWaitSeconds = 3L)
                    .map { src -> runCatching { URI(src.url).host?.lowercase() }.getOrNull().orEmpty().ifBlank { src.identity } }
                    .toSet()
                if (aliveHosts.isEmpty()) emptyList()
                else candidates.filter { src ->
                    val h = runCatching { URI(src.url).host?.lowercase() }.getOrNull().orEmpty().ifBlank { src.identity }
                    h in aliveHosts
                }
            },
            "archive" to {
                val raw = runCatching { ArchiveOrgClient.resolve(title) }.getOrDefault(emptyList())
                FrostPreflight.keep(raw, maxWaitSeconds = 2L)
            }
        )
        for ((key, fn) in resolvers) {
            cs.submit { key to fn() }
        }
        val collected = LinkedHashMap<String, List<FrostSource>>()
        val startMs = System.currentTimeMillis()
        val hardDeadlineMs = startMs + 7_500L
        var graceDeadlineMs = hardDeadlineMs
        var finished = 0
        try {
            while (finished < resolvers.size) {
                val now = System.currentTimeMillis()
                val waitMs = minOf(hardDeadlineMs, graceDeadlineMs) - now
                if (waitMs <= 0L) break
                val f = cs.poll(waitMs, TimeUnit.MILLISECONDS) ?: break
                finished++
                val (key, list) = runCatching { f.get() }.getOrNull() ?: continue
                collected[key] = list
                if (list.isNotEmpty()) {
                    val primaryReady = collected["vidgolf"]?.isNotEmpty() == true || collected["vidlink"]?.isNotEmpty() == true
                    val nxDone = collected.containsKey("autoembed")
                    val extraGrace = if (primaryReady && nxDone) 600L else 1_800L
                    val nextGrace = System.currentTimeMillis() + extraGrace
                    if (nextGrace < graceDeadlineMs) graceDeadlineMs = nextGrace
                }
            }
        } catch (_: Exception) {
        } finally {
            pool.shutdownNow()
        }
        val vidgolf = collected["vidgolf"].orEmpty()
        val vidembed = collected["vidembed"].orEmpty()
        val vidrift = collected["vidrift"].orEmpty()
        val hdplay4u = collected["hdplay4u"].orEmpty()
        val fourKHub = collected["4khub"].orEmpty()
        val autoembed = collected["autoembed"].orEmpty()
        val vidlink = collected["vidlink"].orEmpty()
        val archive = collected["archive"].orEmpty()
        notes += "VidGolf (${VidGolfClient.ORIGIN}): " + if (vidgolf.isEmpty()) "no source" else "${vidgolf.size} source(s)"
        if (vidembed.isNotEmpty()) notes += "VidEmbed (${VidEmbedClient.SITE}): ${vidembed.size} source(s)"
        notes += "VidRift (${VidRiftClient.SITE}): " + if (vidrift.isEmpty()) "no source" else "${vidrift.size} source(s)"
        notes += "IMAX (${HdPlay4uClient.SITE}): " + if (hdplay4u.isEmpty()) "no source" else "${hdplay4u.size} source(s)"
        notes += "4k-Hub (${FourKHubClient.DOMAINS.first()}): " + if (fourKHub.isEmpty()) "no source" else "${fourKHub.size} source(s)"
        notes += "Vidlink (${VidLinkClient.SITE}): " + if (vidlink.isEmpty()) "no source" else "${vidlink.size} source(s)"
        notes += "AutoEmbed (${AutoEmbedClient.PLAYER_SITE}): " + if (autoembed.isEmpty()) "no source" else "${autoembed.size} source(s)"
        if (archive.isNotEmpty()) notes += "ArchiveHD (${ArchiveOrgClient.SITE}): ${archive.size} source(s)"
        val ogDirect = (vidgolf + vidembed + vidrift + hdplay4u + vidlink + fourKHub + autoembed + archive)
            .distinctBy { "${it.url}|${it.headers["referer"].orEmpty()}" }
            .sortedWith(
                compareByDescending<FrostSource> {
                    it.language.contains("hindi", true) || it.scraperName.contains("hindi", true)
                }.thenByDescending {
                    it.language.contains("multi", true) || it.scraperName.contains("multi", true)
                }.thenBy {
                    if (it.scraperName.equals("VidGolf", true) || it.scraperName.contains("VidLink", true) || it.scraperName.contains("Mahalala", true) || it.scraperName.contains("Orion", true) || it.scraperName.contains("IMAX", true) || it.scraperName.contains("HDPlay4u", true)) 0 else 1
                }.thenByDescending {
                    when {
                        it.quality.contains("IMAX", true) -> 2400
                        it.quality.contains("2160") || it.quality.contains("4k", true) -> 2160
                        it.quality.contains("1080") -> 1080
                        it.quality.contains("720") -> 720
                        it.quality.contains("480") -> 480
                        else -> 600
                    }
                }
            )
        if (ogDirect.isNotEmpty()) {
            report = notes.joinToString("\n")
            outcome = notes.joinToString(" · ").take(320)
            // Keep TTL short (3 min) when short-lived Edge-Cache-Cookie DASH sources are present.
            val hasEdgeCookie = ogDirect.any { src -> src.headers.keys.any { it.equals("cookie", true) } }
            val ttlMs = if (hasEdgeCookie) 3 * 60_000L else 10 * 60_000L
            synchronized(memo) { memo[memoKey(title)] = Memo(System.currentTimeMillis() + ttlMs, ogDirect) }
            return ogDirect
        }
        // Fallback when AutoEmbed, VidEmbed, VidLink, Elfura, and VidRift have no stream (bounded 10s budget).
        val fallbackDeadlineMs = System.currentTimeMillis() + 10_000L
        for (provider in listOf(FrostProvider.FROST, FrostProvider.OUT)) {
            if (System.currentTimeMillis() >= fallbackDeadlineMs) break
            val viaTg = runCatching { TgNative.resolve(title, provider) }.getOrDefault(emptyList())
            notes += "${provider.label} (the site's own player): " + if (viaTg.isEmpty()) "no source" else "${viaTg.size} source(s)"
            viaTg.forEach { found += it }
        }
        for (server in SERVERS) {
            if (System.currentTimeMillis() >= fallbackDeadlineMs) { notes += "server scan deadline"; break }
            try {
                val sources = sources(title, server)
                notes += "${server.label}: " + if (sources.isEmpty()) "no address on its page" else "${sources.size} source(s)"
                found += sources
            } catch (error: Exception) {
                // One server refusing is not a failed title: the next server is asked.
                val status = (error as? FrostResolveException)?.status
                notes += "${server.label}: " + (status?.let { "HTTP $it" } ?: "unreachable")
                continue
            }
            if (found.size >= MAX_CANDIDATES) break
        }
        // No page named an address in its markup, because these players also build one in script. The
        // address is still in what the page serves - in a JSON field, an embedded player, or a manifest -
        // so the pages are crawled over HTTP: the site's own embed first, then its servers, in its order.
        if (found.isEmpty()) {
            val hits = runCatching { PageCrawl.crawl(embedUrl(title), "$ELFURA/", 9_000) }.getOrDefault(emptyList())
            notes += "embed player: " + if (hits.isEmpty()) "no media address on its page" else "${hits.size} address(es)"
            hits.forEach { hit -> sourceOf(hit.url, "elfura", "OG embed", hit.page)?.let { found += it } }
        }
        if (found.isEmpty()) {
            for (key in serverKeys()) {
                val hits = runCatching { PageCrawl.crawl(playerUrl(title, key), "$SITE/", 9_000) }
                    .getOrDefault(emptyList())
                notes += "server $key: " + if (hits.isEmpty()) "no media address on its page" else "${hits.size} address(es)"
                if (hits.isNotEmpty()) {
                    preferredServer = key
                    hits.forEach { hit -> sourceOf(hit.url, "player-$key", "OG $key", hit.page)?.let { found += it } }
                    break
                }
            }
        }
        if (found.isEmpty()) {
            // A viewer will not wait a minute: the whole search gets a tight deadline, and the servers are
            // asked in the site's own order until it expires.
            val deadline = System.currentTimeMillis() + 12_000
            for (server in SERVERS) {
                if (System.currentTimeMillis() > deadline) { notes += "search deadline reached"; break }
                val hits = runCatching { PageCrawl.crawl(server.embed(title), "$SITE/", 6_000) }
                    .getOrDefault(emptyList())
                notes += "${server.label} player: " + if (hits.isEmpty()) "no media address on its page" else "${hits.size} address(es)"
                if (hits.isNotEmpty()) {
                    hits.forEach { hit -> sourceOf(hit.url, server.key, "OG ${server.label}", hit.page)?.let { found += it } }
                    break
                }
            }
        }
        report = notes.joinToString("\n")
        outcome = notes.joinToString(" · ").take(320)
        if (found.isEmpty()) throw FrostResolveException(kind = "empty")
        // An address that answers "not found" is not a source: drop it here instead of spending sixteen
        // seconds of the viewer's time watching a spinner for it.
        val live = FrostPreflight.keep(found.toList())
        notes += if (live.size == found.size) "all addresses answered" else "${found.size - live.size} stale address(es) dropped"
        report = notes.joinToString("\n")
        outcome = notes.joinToString(" · ").take(320)
        if (live.isEmpty()) throw FrostResolveException(kind = "stale")
        val result = live
        synchronized(memo) { memo[memoKey(title)] = Memo(System.currentTimeMillis() + 30 * 60_000, result) }
        return result
    }

    /** One server, as the native sources its page names. */
    internal fun sources(
        title: FrostTitle,
        server: Server,
        fetch: (String) -> String? = ::fetch
    ): List<FrostSource> {
        val page = server.embed(title).takeIf { it.startsWith("https://", true) } ?: return emptyList()
        val found = ArrayList<FrostSource>()
        val seen = HashSet<String>()
        var queue = ArrayDeque<Pair<String, String?>>()
        queue.add(page to "$SITE/")
        // A server that wraps another one names it in a frame; three hops reach the media page and no more.
        repeat(PageCrawl.MAX_DEPTH) {
            if (found.isNotEmpty() || queue.isEmpty() || seen.size >= 6) return@repeat
            val nested = ArrayDeque<Pair<String, String?>>()
            for ((url, referer) in queue) {
                if (!seen.add(url)) continue
                val body = try { fetch(url) } catch (_: Exception) { null } ?: continue
                for (address in candidates(body, url)) {
                    sourceOf(address, server.key, "OG ${server.label}", url)?.let { found += it }
                }
                if (found.isNotEmpty()) break
                for (frame in PageCrawl.frames(body, url)) nested.add(frame to url)
            }
            queue = nested
        }
        return found.distinctBy { it.url }
    }

    /** One media address, as a source the native player can take. */
    private fun sourceOf(url: String, key: String, label: String, referer: String? = null): FrostSource? {
        val format = format(url) ?: return null
        val page = referer?.takeIf { it.startsWith("https://", true) } ?: "$SITE/"
        val origin = PageCrawl.origin(page) ?: SITE
        return FrostSource(
            provider = FrostProvider.OG,
            identity = "og:$key:${url.hashCode()}",
            url = url,
            format = format,
            quality = "",
            language = "",
            hevc = null,
            headers = mapOf("User-Agent" to TgHttp.USER_AGENT, "Referer" to page, "Origin" to origin),
            subtitles = emptyList(),
            credentialOrigin = url,
            scraperName = label
        )
    }

    /**
     * The site's own servers are addressed by name, not by number: the viewer's link for a film reads
     * `player?id=656908&type=movie&server=elfura`. These are the names this app knows; the one that works is
     * moved to the front for the rest of the session, so the next title starts with it.
     */
    private val SITE_SERVERS = listOf("elfura", "vidfast", "vidstuck", "vidlink")

    @Volatile private var preferredServer: String? = null

    /** The address of the page the site's own player shows for a title, on one of its servers. */
    fun playerUrl(title: FrostTitle, server: String? = null): String =
        "$SITE/player?id=${title.id}&type=${kind(title)}" +
            (server?.let { "&server=$it" } ?: "") +
            if (title.isSeries) "&season=${title.season}&episode=${title.episode}" else ""

    /** Every name worth asking, the one that worked last time first. */
    private fun serverKeys(): List<String> = (listOfNotNull(preferredServer) + SITE_SERVERS).distinct()

    fun cancel() { client.dispatcher.cancelAll(); ElfuraClient.cancel(); VidLinkClient.cancel() }

    private fun fetch(url: String): String? = try {
        val request = Request.Builder().url(url)
            .header("User-Agent", TgHttp.USER_AGENT)
            .header("Accept", "text/html,application/json,*/*")
            .header("Referer", "$SITE/")
            .header("Origin", SITE)
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw FrostResolveException(response.code)
            val body = response.body ?: return null
            if (body.contentLength() > MAX_BYTES) return null
            val input = body.byteStream()
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (output.size() + count > MAX_BYTES) return null
                output.write(buffer, 0, count)
            }
            output.toString(Charsets.UTF_8.name())
        }
    } catch (error: FrostResolveException) {
        throw error
    } catch (_: Exception) {
        null
    }

    /**
     * The media addresses a page names: a bare `.m3u8`/`.mp4`, or the JSON field a player keeps it in
     * (`file`, `playlist`, `source`, `src`, `hls`), with escaped slashes resolved.
     */
    internal fun candidates(body: String, page: String): List<String> {
        val text = body.replace("\\/", "/")
        val addresses = LinkedHashSet<String>()
        bareMedia.findAll(text).forEach { addresses += it.value }
        keyedMedia.findAll(text).forEach { match ->
            val value = match.groupValues[1]
            if (format(value) != null) addresses += value
        }
        val resolved = LinkedHashSet<String>()
        for (address in addresses) {
            absolute(address, page)?.takeIf { format(it) != null }?.let { resolved += it }
            if (resolved.size >= MAX_CANDIDATES) break
        }
        return resolved.toList()
    }

    /** An embed inside an embed: the site's own servers are wrapped this way, and so are some providers. */
    internal fun iframe(body: String): String? =
        iframeTag.find(body)?.groupValues?.getOrNull(1)?.takeIf { it.startsWith("https://", true) }

    /** HLS and MP4 only: a DASH manifest from these hosts is Widevine, which this app does not touch. */
    internal fun format(url: String): VodFormat? = when (PageCrawl.format(url)) {
        VodFormat.HLS -> VodFormat.HLS
        VodFormat.MP4 -> VodFormat.MP4
        else -> null // A DASH manifest from these hosts means Widevine.
    }

    private fun absolute(value: String, page: String): String? = try {
        val uri = URI(page).resolve(value.trim())
        uri.toASCIIString().takeIf {
            uri.scheme.equals("https", true) && !uri.host.isNullOrBlank() && uri.userInfo == null
        }
    } catch (_: Exception) {
        null
    }

    private val bareMedia = Regex("""(?i)(?:https?:)?//[^\s"'<>\\]+?\.(?:m3u8|m3u|mp4|m4v)(?:\?[^\s"'<>\\]*)? """.trim())
    private val keyedMedia = Regex(
        """(?i)"(?:file|playlist|source|src|hls|url|link|stream)"\s*:\s*"((?:https?:)?//[^"\s]+)""""
    )
    private val iframeTag = Regex("""(?i)<iframe[^>]+src\s*=\s*["']([^"']+)["']""")
}
