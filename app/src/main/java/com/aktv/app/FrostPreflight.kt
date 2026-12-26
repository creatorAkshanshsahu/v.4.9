package com.aktv.app

import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request

/**
 * A source is only offered if its manifest actually answers.
 *
 * A player that is handed a URL which returns 404 does not fail quickly - it retries, holds the spinner and
 * costs the viewer sixteen seconds before the app moves on. One request here is cheaper than that, and it
 * separates the three cases that matter: the address is dead (drop it), the address answers (offer it), or
 * the network did not answer (keep it: a slow link is not a dead source).
 */
internal object FrostPreflight {

    internal enum class Verdict { ALIVE, DEAD, UNKNOWN }

    private val client = okhttp3.OkHttpClient.Builder()
        .dns(CatalogDns(fallbackDns = GoogleDohDns()))
        .connectionPool(okhttp3.ConnectionPool(10, 2, TimeUnit.MINUTES))
        .connectTimeout(5, TimeUnit.SECONDS).readTimeout(6, TimeUnit.SECONDS).callTimeout(8, TimeUnit.SECONDS)
        .followRedirects(true).followSslRedirects(true).build()

    fun check(source: FrostSource): Verdict = try {
        val builder = Request.Builder().url(source.url).get().header("Accept", "*/*").apply {
            if (source.format == VodFormat.MP4) header("Range", "bytes=0-1023")
        }
        // Ask the way the player will ask: same client, same per-source headers.
        val http = FrostHttp.client(source, client)
        val call = http.newCall(builder.build())
        call.execute().use { response ->
            // Only playlists / DASH MPDs need prefix bytes: an MP4 file is proven by HTTP status + non-HTML content type.
            val body = if (response.isSuccessful && (source.format == VodFormat.HLS || source.format == VodFormat.DASH)) response.body?.byteStream()?.let { input ->
                val buffer = ByteArray(PREFIX_BYTES)
                var total = 0
                while (total < buffer.size) {
                    val count = input.read(buffer, total, buffer.size - total)
                    if (count <= 0) break
                    total += count
                }
                String(buffer, 0, total, Charsets.UTF_8)
            }.orEmpty() else ""
            val v = verdict(response.code, source.format, body, response.header("Content-Type").orEmpty())
            if (v == Verdict.ALIVE && source.format == VodFormat.HLS) {
                val baseUri = response.request.url.toString()
                if (!verifyHlsReachable(http, baseUri, body)) return Verdict.DEAD
            }
            if (v == Verdict.ALIVE && source.format == VodFormat.DASH) {
                val baseUri = response.request.url.toString()
                if (!verifyDashReachable(http, baseUri, body)) return Verdict.DEAD
            }
            v
        }
    } catch (_: Exception) {
        Verdict.UNKNOWN
    }

    /** Probe one child playlist / first segment so dead worker CDNs (e.g. HTTP 523/403) are rejected upfront. */
    private fun verifyHlsReachable(http: okhttp3.OkHttpClient, playlistUrl: String, playlistBody: String): Boolean {
        val candidate = extractFirstMediaLine(playlistUrl, playlistBody) ?: return true
        return try {
            http.newCall(Request.Builder().url(candidate).get().header("Range", "bytes=0-2047").build()).execute().use { resp ->
                if (resp.code >= 400) return@use false
                val ct = resp.header("Content-Type").orEmpty().lowercase()
                if (ct.contains("text/html")) return@use false
                if (candidate.substringBefore('?').endsWith(".m3u8", true) || ct.contains("mpegurl")) {
                    val buf = ByteArray(2048)
                    val n = resp.body?.byteStream()?.read(buf) ?: 0
                    val childBody = if (n > 0) String(buf, 0, n, Charsets.UTF_8) else ""
                    val seg = extractFirstMediaLine(resp.request.url.toString(), childBody) ?: return@use true
                    return@use http.newCall(Request.Builder().url(seg).get().header("Range", "bytes=0-255").build()).execute().use { sResp ->
                        sResp.code < 400 && !sResp.header("Content-Type").orEmpty().contains("html", true)
                    }
                }
                true
            }
        } catch (_: Exception) {
            true // Slow CDN is UNKNOWN, only explicit >=400 / HTML failure is dead.
        }
    }

    private fun extractFirstMediaLine(baseUrl: String, body: String): String? {
        val line = body.lineSequence().map { it.trim() }.firstOrNull {
            it.isNotEmpty() && !it.startsWith("#")
        } ?: return null
        return runCatching {
            val resolved = okhttp3.HttpUrl.Builder().let {
                baseUrl.toHttpUrlOrNull()?.resolve(line)?.toString()
            }
            resolved
        }.getOrNull()
    }

    /** Probe the first DASH initialization segment so expired Edge-Cache-Cookie MPDs (HTTP 403) are rejected upfront. */
    private fun verifyDashReachable(http: okhttp3.OkHttpClient, mpdUrl: String, mpdBody: String): Boolean {
        val tmpl = Regex("""initialization=["']([^"']+)["']""").find(mpdBody)?.groupValues?.getOrNull(1) ?: return true
        val repId = Regex("""<Representation[^>]*\bid=["']([^"']+)["']""").find(mpdBody)?.groupValues?.getOrNull(1) ?: return true
        val relPath = tmpl.replace("\$RepresentationID\$", repId)
        if (relPath.contains('$')) return true
        val initUrl = runCatching { mpdUrl.toHttpUrlOrNull()?.resolve(relPath)?.toString() }.getOrNull() ?: return true
        return try {
            http.newCall(Request.Builder().url(initUrl).get().header("Range", "bytes=0-511").build()).execute().use { resp ->
                resp.code < 400 && !resp.header("Content-Type").orEmpty().contains("html", true)
            }
        } catch (_: Exception) {
            true
        }
    }

    /** Enough of an answer to recognise a playlist, and no more. */
    const val PREFIX_BYTES = 8 * 1024

    /**
     * What one answer proves, given the format that was asked for.
     *
     * The case that made this a decision rather than a status check: an HLS address that answers `200`
     * with a **sprite sheet** - a real `#EXTM3U` whose media lines are `.jpg` thumbnails. The player
     * starts it, fails on the first "segment", and the viewer loses the provider in under a second. Such
     * an answer is the one thing a 200 can be here that is definitely not video.
     */
    fun verdict(status: Int, format: VodFormat, body: String, contentType: String = ""): Verdict = when {
        status in listOf(401, 403, 404, 410) -> Verdict.DEAD
        status !in 200..299 -> Verdict.UNKNOWN
        format == VodFormat.HLS -> when {
            VodPreflight.isImagePlaylist(body) -> Verdict.DEAD
            body.contains("#EXTM3U", true) || body.contains("#EXT-X-", true) -> Verdict.ALIVE
            // A page where a playlist should be is a dead end wearing a 200.
            body.trimStart().startsWith("<") || contentType.contains("html", true) -> Verdict.DEAD
            body.isBlank() -> Verdict.UNKNOWN
            else -> Verdict.UNKNOWN
        }
        format == VodFormat.DASH -> when {
            body.contains("<MPD", true) -> Verdict.ALIVE
            body.trimStart().startsWith("<html", true) || contentType.contains("html", true) -> Verdict.DEAD
            else -> Verdict.UNKNOWN
        }
        format == VodFormat.MP4 -> if (contentType.contains("html", true)) Verdict.DEAD else Verdict.ALIVE
        else -> Verdict.UNKNOWN
    }

    /** Everything but the addresses that answered "this does not exist" (bounded fast parallel preflight). */
    fun keep(sources: List<FrostSource>, maxWaitSeconds: Long = 3L): List<FrostSource> {
        if (sources.isEmpty()) return sources
        if (sources.size == 1) return if (check(sources[0]) != Verdict.DEAD) sources else emptyList()
        val pool = Executors.newFixedThreadPool(sources.size.coerceAtMost(6)) { r ->
            Thread(r, "aktv-vod-preflight").apply { isDaemon = true }
        }
        return try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(maxWaitSeconds)
            val jobs = sources.map { source -> pool.submit(Callable { check(source) }) }
            val confirmedAlive = ArrayList<FrostSource>(sources.size)
            val unknown = ArrayList<FrostSource>(sources.size)
            for ((index, job) in jobs.withIndex()) {
                val remainNs = (deadline - System.nanoTime()).coerceAtLeast(10_000_000L)
                val verdict = try { job.get(remainNs, TimeUnit.NANOSECONDS) } catch (_: Exception) { job.cancel(true); Verdict.UNKNOWN }
                when (verdict) {
                    Verdict.ALIVE -> confirmedAlive += sources[index]
                    Verdict.UNKNOWN -> unknown += sources[index]
                    Verdict.DEAD -> Unit
                }
            }
            val combined = confirmedAlive + unknown
            if (combined.isEmpty()) emptyList() else combined
        } finally {
            pool.shutdownNow()
        }
    }
}
