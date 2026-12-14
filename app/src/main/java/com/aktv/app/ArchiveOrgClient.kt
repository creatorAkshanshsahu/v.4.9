package com.aktv.app

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Clean Archive.org direct-stream resolver integrated from the 4khdhub catalog provider design
 * (`https://archive.org/advancedsearch.php` + `/metadata/{id}` -> `/download/{id}/{name}`).
 * Resolves direct MP4/MKV streams without ads, interstitials, or local server dependencies.
 */
internal object ArchiveOrgClient {
    const val SITE = "https://archive.org"
    private const val TMDB_BASE = "https://api.themoviedb.org/3"
    private const val TMDB_KEY = "e86d249e1b4fc2dcd7d1f1cb09a004f8"

    private val client = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .callTimeout(6, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    data class SearchItem(val identifier: String, val title: String, val year: String)

    fun parseSearchJson(body: String): List<SearchItem> = runCatching {
        val docs = JSONObject(body).optJSONObject("response")?.optJSONArray("docs") ?: return emptyList()
        buildList {
            for (i in 0 until docs.length()) {
                val obj = docs.optJSONObject(i) ?: continue
                val id = obj.optString("identifier").trim()
                val title = obj.optString("title").trim()
                if (id.isBlank() || title.isBlank()) continue
                val year = obj.opt("year")?.toString()?.take(4)?.takeIf { it.all(Char::isDigit) }.orEmpty()
                add(SearchItem(id, title, year))
            }
        }
    }.getOrDefault(emptyList())

    fun parseMetadataStreams(identifier: String, body: String, queryTitle: String): List<FrostSource> = runCatching {
        val root = JSONObject(body)
        val files = root.optJSONArray("files") ?: return emptyList()
        val encodedId = URLEncoder.encode(identifier, "UTF-8").replace("+", "%20")
        val out = ArrayList<FrostSource>()
        for (i in 0 until files.length()) {
            val f = files.optJSONObject(i) ?: continue
            val name = f.optString("name").trim()
            if (name.isBlank()) continue
            val lower = name.lowercase(Locale.ROOT)
            if (!lower.endsWith(".mp4") && !lower.endsWith(".mkv")) continue
            val formatStr = f.optString("format").lowercase(Locale.ROOT)
            if (formatStr.contains("sample") || lower.contains("trailer") || lower.contains("sample")) continue
            val sizeBytes = f.optString("size").toLongOrNull() ?: 0L
            if (sizeBytes in 1L..5_000_000L) continue // Skip tiny previews/clips
            val height = f.optString("height").toIntOrNull() ?: guessHeight(lower)
            val quality = when {
                height >= 2160 -> "2160p"
                height >= 1080 -> "1080p"
                height >= 720 -> "720p"
                else -> "480p"
            }
            val encodedPath = name.split('/').joinToString("/") { seg ->
                URLEncoder.encode(seg, "UTF-8").replace("+", "%20")
            }
            val streamUrl = "$SITE/download/$encodedId/$encodedPath"
            out += FrostSource(
                provider = FrostProvider.OG,
                identity = "archive_${identifier.hashCode()}_${i}",
                url = streamUrl,
                format = VodFormat.MP4,
                quality = if (lower.endsWith(".mkv")) "$quality · MKV" else quality,
                language = if (queryTitle.contains("hindi", true) || lower.contains("hindi")) "Hindi" else "Original",
                hevc = lower.contains("hevc") || lower.contains("x265") || lower.contains("265"),
                headers = mapOf("User-Agent" to TgHttp.USER_AGENT),
                subtitles = emptyList(),
                credentialOrigin = SITE,
                scraperName = "ArchiveHD"
            )
        }
        out.sortedByDescending { guessHeight(it.quality) }
    }.getOrDefault(emptyList())

    private fun guessHeight(s: String): Int = when {
        "2160" in s || "4k" in s -> 2160
        "1080" in s -> 1080
        "720" in s -> 720
        else -> 480
    }

    private fun lookupTmdbName(title: FrostTitle): Pair<String, String>? = runCatching {
        val kind = if (title.isSeries) "tv" else "movie"
        val url = "$TMDB_BASE/$kind/${title.id}?api_key=$TMDB_KEY"
        client.newCall(Request.Builder().url(url).header("User-Agent", TgHttp.USER_AGENT).build()).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val j = JSONObject(resp.body?.string().orEmpty())
            val name = j.optString(if (title.isSeries) "name" else "title").trim()
            if (name.isBlank()) return@use null
            val date = j.optString(if (title.isSeries) "first_air_date" else "release_date").take(4)
            name to date
        }
    }.getOrNull()

    fun resolve(title: FrostTitle, titleHint: String = "", yearHint: String = ""): List<FrostSource> {
        if (title.isSeries) return emptyList() // Archive.org movie catalog targets feature films
        val (name, year) = if (titleHint.isNotBlank()) {
            titleHint to yearHint
        } else {
            lookupTmdbName(title) ?: return emptyList()
        }
        val cleanName = name.replace(Regex("""[^\p{L}\p{N}\s]"""), " ").trim().replace(Regex("""\s+"""), " ")
        if (cleanName.length < 3) return emptyList()
        val yearClause = if (year.length == 4 && year.all(Char::isDigit)) " AND year:$year" else ""
        val q = URLEncoder.encode("title:(\"$cleanName\")$yearClause AND mediatype:(movies)", "UTF-8")
        val searchUrl = "$SITE/advancedsearch.php?q=$q&fl[]=identifier&fl[]=title&fl[]=year&sort[]=downloads+desc&rows=5&page=1&output=json"
        val candidates = runCatching {
            client.newCall(Request.Builder().url(searchUrl).header("User-Agent", TgHttp.USER_AGENT).build()).execute().use { resp ->
                if (!resp.isSuccessful) emptyList() else parseSearchJson(resp.body?.string().orEmpty())
            }
        }.getOrDefault(emptyList())
        val match = candidates.firstOrNull { item ->
            item.title.equals(name, ignoreCase = true) ||
                item.title.contains(cleanName, ignoreCase = true)
        } ?: return emptyList()

        val metaUrl = "$SITE/metadata/${URLEncoder.encode(match.identifier, "UTF-8")}"
        val metaJson = runCatching {
            client.newCall(Request.Builder().url(metaUrl).header("User-Agent", TgHttp.USER_AGENT).build()).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.string().orEmpty() else ""
            }
        }.getOrDefault("")
        if (metaJson.isBlank()) return emptyList()
        return parseMetadataStreams(match.identifier, metaJson, name).take(3)
    }
}
