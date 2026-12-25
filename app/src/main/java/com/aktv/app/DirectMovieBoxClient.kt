package com.aktv.app

import java.util.Locale
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Direct extractor for MovieBox (`h5-api.aoneroom.com` search + `h5.aoneroom.com` playback API),
 * providing fast direct `hakunaymatata.com` MP4 streams (`Hindi` + `Original`) without relying
 * exclusively on `nxsha.space`.
 */
internal object DirectMovieBoxClient {

    private const val SEARCH_HOST = "https://h5-api.aoneroom.com"
    private const val WEB_HOST = "https://h5.aoneroom.com"
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val http = OkHttpClient.Builder()
        .dns(CatalogDns(fallbackDns = GoogleDohDns()))
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private fun norm(s: String) = s.lowercase(Locale.ROOT)
        .replace(Regex("""\[[^\]]*]|\([^)]*\)"""), " ")
        .replace(Regex("""[^a-z0-9]+"""), " ")
        .trim()

    fun resolve(title: FrostTitle, preferHindi: Boolean = true): List<FrostSource> = runCatching {
        val meta = TmdbMeta.cached(title) ?: TmdbMeta.lookup(title) ?: return emptyList()
        val query = meta.name.trim().ifBlank { return emptyList() }
        val payload = JSONObject().apply {
            put("keyword", query)
            put("page", 1)
            put("perPage", 12)
            put("subjectType", if (title.isSeries) 2 else 1)
        }.toString()

        val searchReq = Request.Builder()
            .url("$SEARCH_HOST/wefeed-h5api-bff/subject/search")
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .header("User-Agent", UA)
            .header("Origin", WEB_HOST)
            .header("Referer", "$WEB_HOST/")
            .header("X-Client-Info", """{"timezone":"Asia/Calcutta"}""")
            .build()

        val items = http.newCall(searchReq).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val j = JSONObject(resp.body?.string().orEmpty())
            j.optJSONObject("data")?.optJSONArray("items")
        } ?: return emptyList()

        val targetNorm = norm(query)
        val targetTokens = targetNorm.split(' ').filter { it.isNotBlank() }
        val matched = ArrayList<Triple<Int, String, String>>() // score, subjectId, detailPath + title
        for (i in 0 until items.length()) {
            val it = items.optJSONObject(i) ?: continue
            val subId = it.optString("subjectId").trim()
            val t = it.optString("title").trim()
            val detailPath = it.optString("detailPath").trim()
            val relDate = it.optString("releaseDate").take(4)
            if (subId.isBlank() || t.isBlank()) continue
            val tNorm = norm(t)
            val tTokens = tNorm.split(' ').filter { it.isNotBlank() }.toSet()
            if (tNorm != targetNorm && (targetTokens.isEmpty() || !targetTokens.all { it in tTokens })) continue
            var score = if (tNorm == targetNorm) 100 else 70
            if (meta.year.isNotBlank() && relDate == meta.year) score += 35
            if (preferHindi && t.contains("hindi", true)) score += 20
            matched += Triple(score, subId, "$detailPath|$t")
        }
        val topMatches = matched.sortedByDescending { it.first }.take(2)
        if (topMatches.isEmpty()) return emptyList()

        val se = if (title.isSeries) title.season.coerceAtLeast(1) else 0
        val ep = if (title.isSeries) title.episode.coerceAtLeast(1) else 0
        val out = ArrayList<FrostSource>()
        val seenUrls = HashSet<String>()

        for ((_, subId, metaStr) in topMatches) {
            val detailPath = metaStr.substringBefore('|')
            val itemTitle = metaStr.substringAfter('|')
            val referer = "$WEB_HOST/spa/videoPlayPage/movies/$detailPath?id=$subId&type=/movie/detail"

            val targets = LinkedHashMap<String, String>()
            targets[subId] = if (itemTitle.contains("hindi", true)) "Hindi" else "Original"

            runCatching {
                http.newCall(
                    Request.Builder()
                        .url("$WEB_HOST/wefeed-h5-bff/web/subject/detail?subjectId=$subId")
                        .header("User-Agent", UA)
                        .header("Origin", WEB_HOST)
                        .header("Referer", referer)
                        .header("X-Client-Info", """{"timezone":"Asia/Calcutta"}""")
                        .build()
                ).execute().use { r ->
                    if (!r.isSuccessful) return@use
                    val j = JSONObject(r.body?.string().orEmpty())
                    val dubs = j.optJSONObject("data")?.optJSONObject("subject")?.optJSONArray("dubs") ?: return@use
                    for (k in 0 until dubs.length()) {
                        val d = dubs.optJSONObject(k) ?: continue
                        val dId = d.optString("subjectId").trim()
                        val lan = d.optString("lanName").trim()
                        if (dId.isNotBlank()) targets.putIfAbsent(dId, lan.ifBlank { "Multi-Lang" })
                    }
                }
            }

            for ((targetId, lan) in targets.entries.take(3)) {
                runCatching {
                    http.newCall(
                        Request.Builder()
                            .url("$WEB_HOST/wefeed-h5-bff/web/subject/play?subjectId=$targetId&se=$se&ep=$ep")
                            .header("User-Agent", UA)
                            .header("Origin", WEB_HOST)
                            .header("Referer", "$WEB_HOST/spa/videoPlayPage/movies/$detailPath?id=$targetId&type=/movie/detail")
                            .header("X-Client-Info", """{"timezone":"Asia/Calcutta"}""")
                            .build()
                    ).execute().use { resp ->
                        if (!resp.isSuccessful) return@use
                        val j = JSONObject(resp.body?.string().orEmpty())
                        val streams = j.optJSONObject("data")?.optJSONArray("streams") ?: return@use
                        for (sIdx in 0 until streams.length()) {
                            val s = streams.optJSONObject(sIdx) ?: continue
                            val url = s.optString("url").trim()
                            if (!url.startsWith("http", true) || !seenUrls.add(url)) continue
                            val res = s.optString("resolutions").trim().ifBlank { "720" }
                            val qLabel = if (res.all { it.isDigit() }) "${res}p" else res
                            val codec = s.optString("codecName").lowercase(Locale.ROOT)
                            val isHevc = codec.contains("265") || codec.contains("hevc") || url.contains("h265", true)
                            out += FrostSource(
                                provider = FrostProvider.OG,
                                identity = "mb_direct_${targetId}_${qLabel}_${url.hashCode()}",
                                url = url,
                                format = VodFormat.MP4,
                                quality = "$qLabel · Direct",
                                language = lan,
                                hevc = isHevc,
                                headers = mapOf("User-Agent" to "okhttp/4.12.0"),
                                subtitles = emptyList(),
                                credentialOrigin = WEB_HOST,
                                scraperName = "Mahalala (Direct)"
                            )
                        }
                    }
                }
            }
        }
        out.sortedWith(
            compareByDescending<FrostSource> {
                if (preferHindi) it.language.contains("hindi", true) else it.language.contains("original", true)
            }.thenByDescending {
                val q = it.quality
                when {
                    q.contains("2160") -> 2160
                    q.contains("1080") -> 1080
                    q.contains("720") -> 720
                    q.contains("480") -> 480
                    else -> 360
                }
            }
        )
    }.getOrDefault(emptyList())
}
