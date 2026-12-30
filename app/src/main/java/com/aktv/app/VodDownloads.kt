package com.aktv.app

import android.content.Context
import android.os.Environment
import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URI
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Native OkHttp download manager for movies and series episodes.
 *
 * Replaces Android's system DownloadManager (which frequently failed on Android 11 TV with HTTP 403,
 * dropped Referer/Origin/Cookie headers, ignored custom DoH/HTTP1.1 rules, and saved raw `.m3u8`
 * text manifests instead of video segments).
 *
 * Supports:
 * - Progressive MP4/MKV direct downloads with Range resume, HTML error rejection, and atomic `.part` rename.
 * - Unencrypted HLS (`.m3u8`) downloads assembled into a single offline-playable `.ts` or `.mp4` file.
 * - Multi-candidate fallback when a primary server rejects or fails.
 * - Persisted status, progress, bytes downloaded, total bytes, and human-readable failure reasons.
 */
internal object VodDownloads {
    const val STATUS_QUEUED = "QUEUED"
    const val STATUS_DOWNLOADING = "DOWNLOADING"
    const val STATUS_COMPLETED = "COMPLETED"
    const val STATUS_FAILED = "FAILED"
    const val STATUS_CANCELLED = "CANCELLED"

    private const val MIN_VALID_MEDIA_BYTES = 64L * 1024L
    private const val PROGRESS_SAVE_INTERVAL_MS = 1_000L
    private const val MAX_SEGMENT_RETRIES = 2

    data class Entry(
        val id: String,
        val tmdb: Int,
        val type: String,
        val season: Int,
        val episode: Int,
        val name: String,
        val poster: String,
        val filePath: String,
        val downloadId: Long,
        val quality: String,
        val server: String,
        val addedAt: Long,
        val status: String = STATUS_QUEUED,
        val bytesDownloaded: Long = 0L,
        val totalBytes: Long = -1L,
        val error: String = "",
        val url: String = "",
        val format: String = "MP4",
        val credentialOrigin: String = "",
        val headers: Map<String, String> = emptyMap()
    ) {
        val isSeries: Boolean get() = type == "series"
        val isActive: Boolean get() = status == STATUS_QUEUED || status == STATUS_DOWNLOADING
        val isFailed: Boolean get() = status == STATUS_FAILED || status == STATUS_CANCELLED

        val progressPercent: Int
            get() = when {
                status == STATUS_COMPLETED -> 100
                totalBytes > 0L -> ((bytesDownloaded * 100L) / totalBytes).toInt().coerceIn(0, 99)
                else -> 0
            }

        fun file(): File = File(filePath)

        fun isReady(): Boolean {
            if (status == STATUS_FAILED || status == STATUS_CANCELLED || status == STATUS_QUEUED || status == STATUS_DOWNLOADING) {
                return false
            }
            val f = file()
            if (!f.isFile || f.length() < MIN_VALID_MEDIA_BYTES) return false
            val ext = f.extension.lowercase(Locale.ROOT)
            // Legacy DownloadManager saved raw text manifests (.m3u8 / .mpd) — never treat them as playable video.
            if (ext == "m3u8" || ext == "mpd" || ext == "part") return false
            return true
        }

        /** Full magic-byte validation for playback launch and completion checks (avoid running per-bind on UI thread). */
        fun isReadyVerified(): Boolean = isReady() && isPlayableFile(file())

        fun statusLabel(): String = when {
            isReady() -> "Ready · ${formatBytes(file().length())}"
            status == STATUS_DOWNLOADING -> {
                if (totalBytes > 0L) "$progressPercent% · ${formatBytes(bytesDownloaded)} / ${formatBytes(totalBytes)}"
                else if (bytesDownloaded > 0L) "Downloading · ${formatBytes(bytesDownloaded)}"
                else "Starting…"
            }
            status == STATUS_QUEUED -> "Queued…"
            status == STATUS_CANCELLED -> "Cancelled"
            status == STATUS_FAILED -> if (error.isNotBlank()) "Failed · $error" else "Failed"
            else -> "Incomplete"
        }

        fun badgeLabel(): String = when {
            isReady() -> "Downloaded"
            status == STATUS_DOWNLOADING -> if (totalBytes > 0L) "$progressPercent%" else "Saving…"
            status == STATUS_QUEUED -> "Queued"
            status == STATUS_FAILED -> "Failed"
            status == STATUS_CANCELLED -> "Cancelled"
            else -> "Failed"
        }
    }

    private val CONTENT_RANGE_RX = Regex("""bytes\s+(\d+)-(\d+)/(\d+|\*)""", RegexOption.IGNORE_CASE)
    private val CONTENT_RANGE_UNSAT_RX = Regex("""bytes\s+\*/(\d+)""", RegexOption.IGNORE_CASE)
    private const val MAX_RANGE_CHUNKS = 4096

    private val executor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "streamr-vod-dl").apply { isDaemon = true }
    }
    private val cancelFlags = ConcurrentHashMap<String, AtomicBoolean>()
    private val listeners = CopyOnWriteArrayList<(Boolean) -> Unit>()
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var lastNotifyMs = 0L
    @Volatile private var cachedEntries: List<Entry>? = null
    @Volatile private var cachedIndexPath: String? = null

    private fun isCurrent(id: String, flag: AtomicBoolean): Boolean = cancelFlags[id] === flag

    fun addListener(listener: (force: Boolean) -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: (force: Boolean) -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyListeners(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastNotifyMs < 500L) return
        lastNotifyMs = now
        mainHandler.post {
            for (l in listeners) runCatching { l(force) }
        }
    }

    private fun indexFile(context: Context) = File(context.filesDir, "vod_downloads.json")

    private fun downloadsDir(context: Context): File {
        val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: File(context.filesDir, "downloads")
        dir.mkdirs()
        return dir
    }

    fun entryId(title: FrostTitle): String = "${title.type}_${title.id}_${title.season}_${title.episode}"

    fun formatBytes(bytes: Long): String {
        if (bytes < 0L) return ""
        val kb = bytes / 1024.0
        val mb = kb / 1024.0
        val gb = mb / 1024.0
        return when {
            gb >= 1.0 -> String.format(Locale.US, "%.2f GB", gb)
            mb >= 1.0 -> String.format(Locale.US, "%.1f MB", mb)
            kb >= 1.0 -> String.format(Locale.US, "%.0f KB", kb)
            else -> "$bytes B"
        }
    }

    /** Rejects tiny files, HTML error pages, JSON errors, and raw M3U8/MPD text playlists saved by mistake. */
    fun isPlayableFile(file: File): Boolean {
        if (!file.isFile) return false
        val len = file.length()
        if (len < MIN_VALID_MEDIA_BYTES) return false
        val ext = file.extension.lowercase(Locale.ROOT)
        if (ext == "m3u8" || ext == "mpd" || ext == "part") return false
        return runCatching {
            val head = ByteArray(256)
            val n = file.inputStream().use { it.read(head) }
            if (n <= 0) return@runCatching false
            !looksLikeTextErrorOrManifest(head, n)
        }.getOrDefault(false)
    }

    internal fun looksLikeTextErrorOrManifest(head: ByteArray, length: Int): Boolean {
        val sample = String(head, 0, minOf(length, 256), Charsets.UTF_8).trimStart().lowercase(Locale.ROOT)
        return sample.startsWith("<!doctype") ||
            sample.startsWith("<html") ||
            sample.startsWith("<?xml") ||
            sample.startsWith("#extm3u") ||
            sample.startsWith("<mpd") ||
            sample.startsWith("{\"error") ||
            sample.startsWith("{\"message") ||
            sample.startsWith("error ") ||
            sample.startsWith("access denied") ||
            sample.startsWith("403 forbidden") ||
            sample.startsWith("404 not found")
    }

    internal fun isHtmlOrErrorContentType(contentType: String?): Boolean {
        val ct = contentType.orEmpty().lowercase(Locale.ROOT)
        if (ct.isBlank()) return false
        return ct.contains("text/html") || ct.contains("application/json") || ct.contains("application/xml") || ct.contains("text/xml")
    }

    @Synchronized
    fun list(context: Context): List<Entry> {
        val f = indexFile(context)
        val path = f.absolutePath
        val existingCache = cachedEntries
        if (existingCache != null && cachedIndexPath == path) {
            return existingCache.map { e ->
                if ((e.status == STATUS_DOWNLOADING || e.status == STATUS_QUEUED) && cancelFlags[e.id] == null) {
                    e.copy(
                        status = STATUS_FAILED,
                        error = e.error.ifBlank { "Interrupted — tap to retry" }
                    )
                } else e
            }
        }
        if (!f.isFile) {
            cachedEntries = emptyList()
            cachedIndexPath = path
            return emptyList()
        }
        return try {
            val arr = JSONArray(f.readText())
            val parsed = (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("id")
                val name = o.optString("name")
                if (id.isBlank() || name.isBlank()) return@mapNotNull null
                val filePath = o.optString("filePath")
                val savedStatus = o.optString("status", "")
                val status = when {
                    savedStatus.isNotBlank() -> {
                        // If app was killed mid-download, surface it cleanly as failed/interrupted rather than stuck forever.
                        if ((savedStatus == STATUS_DOWNLOADING || savedStatus == STATUS_QUEUED) && cancelFlags[id] == null) {
                            STATUS_FAILED
                        } else if (savedStatus == STATUS_COMPLETED && (filePath.isBlank() || !isPlayableFile(File(filePath)))) {
                            STATUS_FAILED
                        } else {
                            savedStatus
                        }
                    }
                    // Legacy entries saved without a status field.
                    filePath.isNotBlank() && isPlayableFile(File(filePath)) -> STATUS_COMPLETED
                    else -> STATUS_FAILED
                }
                val error = if (savedStatus in setOf(STATUS_DOWNLOADING, STATUS_QUEUED) && cancelFlags[id] == null && o.optString("error").isBlank()) {
                    "Interrupted — tap to retry"
                } else if (savedStatus == STATUS_COMPLETED && status == STATUS_FAILED && o.optString("error").isBlank()) {
                    "Saved file is missing or invalid"
                } else {
                    o.optString("error")
                }
                val headersMap = buildMap<String, String> {
                    val hObj = o.optJSONObject("headers")
                    hObj?.keys()?.forEach { k ->
                        val v = hObj.optString(k)
                        if (k.isNotBlank() && v.isNotBlank()) put(k, v)
                    }
                }
                Entry(
                    id = id,
                    tmdb = o.optInt("tmdb"),
                    type = o.optString("type", "movie"),
                    season = o.optInt("season", 0),
                    episode = o.optInt("episode", 0),
                    name = name,
                    poster = o.optString("poster"),
                    filePath = filePath,
                    downloadId = o.optLong("downloadId", -1L),
                    quality = o.optString("quality"),
                    server = o.optString("server"),
                    addedAt = o.optLong("addedAt", 0L),
                    status = status,
                    bytesDownloaded = o.optLong("bytesDownloaded", 0L),
                    totalBytes = o.optLong("totalBytes", -1L),
                    error = error,
                    url = o.optString("url"),
                    format = o.optString("format", "MP4"),
                    credentialOrigin = o.optString("credentialOrigin"),
                    headers = headersMap
                )
            }.sortedByDescending { it.addedAt }
            cachedEntries = parsed
            cachedIndexPath = path
            parsed
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
    private fun saveAll(context: Context, items: List<Entry>) {
        val sorted = items.sortedByDescending { it.addedAt }
        val arr = JSONArray()
        for (e in sorted) {
            arr.put(JSONObject().apply {
                put("id", e.id)
                put("tmdb", e.tmdb)
                put("type", e.type)
                put("season", e.season)
                put("episode", e.episode)
                put("name", e.name)
                put("poster", e.poster)
                put("filePath", e.filePath)
                put("downloadId", e.downloadId)
                put("quality", e.quality)
                put("server", e.server)
                put("addedAt", e.addedAt)
                put("status", e.status)
                put("bytesDownloaded", e.bytesDownloaded)
                put("totalBytes", e.totalBytes)
                put("error", e.error)
                put("url", e.url)
                put("format", e.format)
                put("credentialOrigin", e.credentialOrigin)
                if (e.headers.isNotEmpty()) {
                    put("headers", JSONObject().apply {
                        e.headers.forEach { (k, v) -> put(k, v) }
                    })
                }
            })
        }
        val target = indexFile(context)
        cachedEntries = sorted
        cachedIndexPath = target.absolutePath
        val tmp = File(target.parentFile, target.name + ".tmp")
        runCatching {
            tmp.writeText(arr.toString())
            if (!tmp.renameTo(target)) {
                target.writeText(arr.toString())
                tmp.delete()
            }
        }
    }

    @Synchronized
    private fun currentRaw(context: Context): List<Entry> {
        val path = indexFile(context).absolutePath
        val cached = cachedEntries
        if (cached != null && cachedIndexPath == path) return cached
        return listRaw(context).also {
            cachedEntries = it
            cachedIndexPath = path
        }
    }

    @Synchronized
    private fun upsert(context: Context, entry: Entry) {
        val current = currentRaw(context).filterNot { it.id == entry.id }
        saveAll(context, listOf(entry) + current)
    }

    /** Reads raw stored entries without converting active entries from another context call into FAILED. */
    @Synchronized
    private fun listRaw(context: Context): List<Entry> {
        val f = indexFile(context)
        if (!f.isFile) return emptyList()
        return try {
            val arr = JSONArray(f.readText())
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("id")
                val name = o.optString("name")
                if (id.isBlank() || name.isBlank()) return@mapNotNull null
                val headersMap = buildMap<String, String> {
                    val hObj = o.optJSONObject("headers")
                    hObj?.keys()?.forEach { k ->
                        val v = hObj.optString(k)
                        if (k.isNotBlank() && v.isNotBlank()) put(k, v)
                    }
                }
                Entry(
                    id = id,
                    tmdb = o.optInt("tmdb"),
                    type = o.optString("type", "movie"),
                    season = o.optInt("season", 0),
                    episode = o.optInt("episode", 0),
                    name = name,
                    poster = o.optString("poster"),
                    filePath = o.optString("filePath"),
                    downloadId = o.optLong("downloadId", -1L),
                    quality = o.optString("quality"),
                    server = o.optString("server"),
                    addedAt = o.optLong("addedAt", 0L),
                    status = o.optString("status", STATUS_FAILED),
                    bytesDownloaded = o.optLong("bytesDownloaded", 0L),
                    totalBytes = o.optLong("totalBytes", -1L),
                    error = o.optString("error"),
                    url = o.optString("url"),
                    format = o.optString("format", "MP4"),
                    credentialOrigin = o.optString("credentialOrigin"),
                    headers = headersMap
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** Orders candidate sources best-first for offline downloading (progressive MP4/MKV -> unencrypted HLS; skips DASH/tbox zip). */
    internal fun rankDownloadCandidates(sources: List<FrostSource>): List<FrostSource> {
        val eligible = sources.filter { s ->
            val u = s.url.trim()
            if (!u.startsWith("http://", true) && !u.startsWith("https://", true)) return@filter false
            // HubCloud TBOX `.zip#tbox=` archives use custom virtual byte-stripping offsets and aren't direct playable files.
            if (u.contains("#tbox=", true)) return@filter false
            // DASH MPD requires multi-track demux/mux; skip unless nothing else exists (and explain cleanly if only DASH).
            if (s.format == VodFormat.DASH) return@filter false
            true
        }
        return eligible.distinctBy { it.url }.sortedWith(
            compareBy<FrostSource>(
                { if (it.format == VodFormat.MP4) 0 else 1 },
                { if (FrostMedia.isMatroskaSource(it)) 1 else 0 },
                {
                    val q = it.quality.lowercase(Locale.ROOT)
                    when {
                        "1080" in q -> 0
                        "720" in q -> 1
                        "2160" in q || "4k" in q -> 2
                        "480" in q -> 3
                        else -> 4
                    }
                }
            )
        )
    }

    /** Backwards-compatible single-source enqueue helper. */
    fun enqueue(
        context: Context,
        titleName: String,
        title: FrostTitle,
        poster: String,
        source: FrostSource
    ): Entry? = enqueueCandidates(context, titleName, title, poster, listOf(source))

    /**
     * Queues a native background download trying each candidate in [candidates] until one succeeds.
     * Always uses `context.applicationContext` inside the worker thread so Activity lifecycles never leak.
     */
    fun enqueueCandidates(
        context: Context,
        titleName: String,
        title: FrostTitle,
        poster: String,
        candidates: List<FrostSource>,
        transport: OkHttpClient? = null
    ): Entry? {
        val appCtx = context.applicationContext
        val ranked = rankDownloadCandidates(candidates)
        if (ranked.isEmpty()) return null

        val id = entryId(title)
        // Cancel any previous running download for the exact same movie/episode.
        cancelFlags[id]?.set(true)
        val cancelFlag = AtomicBoolean(false)
        cancelFlags[id] = cancelFlag

        val first = ranked.first()
        val destFile = buildDestFile(appCtx, titleName, title, first)
        val entry = Entry(
            id = id,
            tmdb = title.id,
            type = title.type,
            season = title.season,
            episode = title.episode,
            name = titleName.ifBlank { "Video" },
            poster = poster,
            filePath = destFile.absolutePath,
            downloadId = System.currentTimeMillis(),
            quality = first.quality,
            server = first.scraperName.ifBlank { first.provider.label },
            addedAt = System.currentTimeMillis(),
            status = STATUS_QUEUED,
            bytesDownloaded = 0L,
            totalBytes = -1L,
            error = "",
            url = first.url,
            format = first.format.name,
            credentialOrigin = first.credentialOrigin,
            headers = first.headers
        )
        upsert(appCtx, entry)
        notifyListeners(force = true)

        executor.execute {
            runDownloadWithFallback(appCtx, titleName.ifBlank { "Video" }, title, poster, ranked, cancelFlag, transport)
        }
        return entry
    }

    fun retry(context: Context, entry: Entry): Boolean {
        if (entry.url.isBlank()) return false
        val type = if (entry.isSeries) "tv" else "movie"
        val title = runCatching { FrostTitle(entry.tmdb.coerceAtLeast(1), type, entry.season, entry.episode) }.getOrNull()
            ?: return false
        val fmt = runCatching { VodFormat.valueOf(entry.format) }.getOrDefault(VodFormat.MP4)
        val source = FrostSource(
            provider = FrostProvider.OG,
            identity = "retry_${entry.id}",
            url = entry.url,
            format = fmt,
            quality = entry.quality,
            language = "",
            hevc = null,
            headers = entry.headers,
            subtitles = emptyList(),
            credentialOrigin = entry.credentialOrigin.ifBlank { entry.url },
            scraperName = entry.server
        )
        return enqueueCandidates(context, entry.name, title, entry.poster, listOf(source)) != null
    }

    fun cancel(context: Context, id: String) {
        cancelFlags[id]?.set(true)
        val appCtx = context.applicationContext
        val existing = listRaw(appCtx).firstOrNull { it.id == id } ?: return
        if (existing.isActive) {
            upsert(appCtx, existing.copy(status = STATUS_CANCELLED, error = "Cancelled by user"))
            notifyListeners(force = true)
        }
    }

    fun remove(context: Context, id: String) {
        cancelFlags[id]?.set(true)
        cancelFlags.remove(id)
        val appCtx = context.applicationContext
        val current = listRaw(appCtx)
        current.firstOrNull { it.id == id }?.let { entry ->
            runCatching { entry.file().delete() }
            runCatching { File(entry.filePath + ".part").delete() }
            runCatching { File(entry.filePath + ".part.url").delete() }
            // Also clean any alternate .mp4.part / .ts.part created by fMP4 HLS init-segment extension switch.
            val f = entry.file()
            val base = f.nameWithoutExtension
            runCatching { File(f.parentFile, "$base.mp4.part").delete() }
            runCatching { File(f.parentFile, "$base.ts.part").delete() }
            runCatching { File(f.parentFile, "$base.mkv.part").delete() }
        }
        saveAll(appCtx, current.filterNot { it.id == id })
        notifyListeners(force = true)
    }

    private fun buildDestFile(context: Context, titleName: String, title: FrostTitle, source: FrostSource): File {
        val dir = downloadsDir(context)
        val safeName = titleName.replace(Regex("[^A-Za-z0-9._-]+"), "_").take(48).ifBlank { "video" }
        val suffix = if (title.isSeries) "_S${title.season}E${title.episode}" else ""
        val isMkv = FrostMedia.isMatroskaSource(source)
        val ext = when {
            source.format == VodFormat.HLS -> "ts"
            isMkv -> "mkv"
            else -> "mp4"
        }
        return File(dir, "${safeName}${suffix}_${title.id}.$ext")
    }

    private fun runDownloadWithFallback(
        context: Context,
        titleName: String,
        title: FrostTitle,
        poster: String,
        candidates: List<FrostSource>,
        cancelFlag: AtomicBoolean,
        transport: OkHttpClient?
    ) {
        val id = entryId(title)
        var lastError = "No downloadable stream found"
        var lastDestPath = ""
        var lastSource = candidates.first()

        try {
            for ((index, source) in candidates.withIndex()) {
                if (cancelFlag.get() || !isCurrent(id, cancelFlag)) {
                    if (isCurrent(id, cancelFlag)) {
                        upsert(
                            context,
                            Entry(
                                id = id, tmdb = title.id, type = title.type, season = title.season, episode = title.episode,
                                name = titleName, poster = poster, filePath = lastDestPath, downloadId = System.currentTimeMillis(),
                                quality = source.quality, server = source.scraperName.ifBlank { source.provider.label },
                                addedAt = System.currentTimeMillis(), status = STATUS_CANCELLED, error = "Cancelled",
                                url = source.url, format = source.format.name, credentialOrigin = source.credentialOrigin,
                                headers = source.headers
                            )
                        )
                        notifyListeners(force = true)
                    }
                    return
                }

                lastSource = source
                val destFile = buildDestFile(context, titleName, title, source)
                lastDestPath = destFile.absolutePath

                var activeEntry = Entry(
                    id = id, tmdb = title.id, type = title.type, season = title.season, episode = title.episode,
                    name = titleName, poster = poster, filePath = destFile.absolutePath,
                    downloadId = System.currentTimeMillis(),
                    quality = source.quality,
                    server = source.scraperName.ifBlank { source.provider.label },
                    addedAt = System.currentTimeMillis(),
                    status = STATUS_DOWNLOADING,
                    bytesDownloaded = 0L,
                    totalBytes = -1L,
                    error = if (index > 0) "Trying backup server…" else "",
                    url = source.url,
                    format = source.format.name,
                    credentialOrigin = source.credentialOrigin,
                    headers = source.headers
                )
                upsert(context, activeEntry)
                notifyListeners(force = true)

                val client = if (transport != null) {
                    FrostHttp.client(source, transport)
                } else {
                    FrostHttp.client(source)
                }.newBuilder()
                    .readTimeout(45, java.util.concurrent.TimeUnit.SECONDS)
                    .callTimeout(0, java.util.concurrent.TimeUnit.SECONDS) // allow full multi-GB movies
                    .build()

                try {
                    var lastSaveAt = 0L
                    val onProgress: (Long, Long) -> Unit = { downloaded, total ->
                        if (isCurrent(id, cancelFlag)) {
                            val now = System.currentTimeMillis()
                            if (now - lastSaveAt >= PROGRESS_SAVE_INTERVAL_MS || (total > 0 && downloaded >= total)) {
                                lastSaveAt = now
                                activeEntry = activeEntry.copy(
                                    status = STATUS_DOWNLOADING,
                                    bytesDownloaded = downloaded,
                                    totalBytes = total,
                                    error = ""
                                )
                                upsert(context, activeEntry)
                                notifyListeners()
                            }
                        }
                    }

                    val finalFile = if (source.format == VodFormat.HLS) {
                        downloadHls(client, source, destFile, cancelFlag, onProgress)
                    } else {
                        downloadProgressive(client, source, destFile, cancelFlag, onProgress)
                    }

                    if (cancelFlag.get() || !isCurrent(id, cancelFlag)) {
                        runCatching { finalFile.delete() }
                        if (isCurrent(id, cancelFlag)) {
                            upsert(context, activeEntry.copy(status = STATUS_CANCELLED, error = "Cancelled"))
                            notifyListeners(force = true)
                        }
                        return
                    }

                    if (!isPlayableFile(finalFile)) {
                        runCatching { finalFile.delete() }
                        throw NonResumableDownloadException("Server returned an invalid or empty media file")
                    }

                    val finalSize = finalFile.length()
                    upsert(
                        context,
                        activeEntry.copy(
                            filePath = finalFile.absolutePath,
                            status = STATUS_COMPLETED,
                            bytesDownloaded = finalSize,
                            totalBytes = finalSize,
                            error = ""
                        )
                    )
                    notifyListeners(force = true)
                    return
                } catch (e: DownloadCancelledException) {
                    if (isCurrent(id, cancelFlag)) {
                        upsert(context, activeEntry.copy(status = STATUS_CANCELLED, error = "Cancelled"))
                        notifyListeners(force = true)
                    }
                    return
                } catch (e: NonResumableDownloadException) {
                    lastError = (e.message ?: e.javaClass.simpleName).take(80)
                    deletePartFiles(destFile)
                } catch (e: Exception) {
                    lastError = (e.message ?: e.javaClass.simpleName).take(80)
                    // Keep .part/.part.url for progressive single-candidate retries so Retry resumes where it left off.
                    if (source.format == VodFormat.HLS || index < candidates.lastIndex) {
                        deletePartFiles(destFile)
                    }
                }
            }

            if (isCurrent(id, cancelFlag)) {
                upsert(
                    context,
                    Entry(
                        id = id, tmdb = title.id, type = title.type, season = title.season, episode = title.episode,
                        name = titleName, poster = poster, filePath = lastDestPath, downloadId = System.currentTimeMillis(),
                        quality = lastSource.quality, server = lastSource.scraperName.ifBlank { lastSource.provider.label },
                        addedAt = System.currentTimeMillis(), status = STATUS_FAILED,
                        bytesDownloaded = 0L, totalBytes = -1L, error = lastError,
                        url = lastSource.url, format = lastSource.format.name,
                        credentialOrigin = lastSource.credentialOrigin, headers = lastSource.headers
                    )
                )
                notifyListeners(force = true)
            }
        } finally {
            cancelFlags.remove(id, cancelFlag)
        }
    }

    private class DownloadCancelledException : IOException("Cancelled")
    private class NonResumableDownloadException(message: String) : IOException(message)

    private fun deletePartFiles(destFile: File) {
        val base = destFile.nameWithoutExtension
        runCatching { File(destFile.absolutePath + ".part").delete() }
        runCatching { File(destFile.absolutePath + ".part.url").delete() }
        runCatching { File(destFile.parentFile, "$base.mp4.part").delete() }
        runCatching { File(destFile.parentFile, "$base.ts.part").delete() }
        runCatching { File(destFile.parentFile, "$base.mkv.part").delete() }
    }

    internal fun detectContainerExtension(head: ByteArray, length: Int): String? {
        if (length >= 4 &&
            head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() &&
            head[2] == 0xDF.toByte() && head[3] == 0xA3.toByte()
        ) {
            return "mkv"
        }
        if (length >= 189 && head[0] == 0x47.toByte() && head[188] == 0x47.toByte()) {
            return "ts"
        }
        if (length >= 12 &&
            head[4] == 'f'.code.toByte() && head[5] == 't'.code.toByte() &&
            head[6] == 'y'.code.toByte() && head[7] == 'p'.code.toByte()
        ) {
            return "mp4"
        }
        return null
    }

    internal fun downloadProgressive(
        client: OkHttpClient,
        source: FrostSource,
        destFile: File,
        cancelFlag: AtomicBoolean,
        onProgress: (downloaded: Long, total: Long) -> Unit
    ): File {
        destFile.parentFile?.mkdirs()
        val partFile = File(destFile.absolutePath + ".part")
        val urlSidecar = File(destFile.absolutePath + ".part.url")
        // Never resume from a .part file produced by a different candidate URL.
        val recordedUrl = if (urlSidecar.isFile) runCatching { urlSidecar.readText().trim() }.getOrDefault("") else ""
        if (partFile.isFile && recordedUrl.isNotEmpty() && recordedUrl != source.url) {
            runCatching { partFile.delete() }
            runCatching { urlSidecar.delete() }
        }

        var retried416 = false
        var restartedRange = false
        var chunks = 0
        while (chunks < MAX_RANGE_CHUNKS) {
            chunks++
            val existingBytes = if (partFile.isFile) partFile.length() else 0L
            val reqBuilder = Request.Builder().url(source.url)
            if (existingBytes > 0L) {
                reqBuilder.header("Range", "bytes=$existingBytes-")
            }

            var needNextChunk = false
            client.newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.code == 416) {
                    val unsatTotal = CONTENT_RANGE_UNSAT_RX.find(resp.header("Content-Range").orEmpty())
                        ?.groupValues?.get(1)?.toLongOrNull()
                    if (existingBytes >= MIN_VALID_MEDIA_BYTES &&
                        (unsatTotal == null || unsatTotal == existingBytes) &&
                        isPlayableFile(partFile)
                    ) {
                        runCatching { urlSidecar.delete() }
                        return finalizeProgressiveFile(partFile, destFile)
                    }
                    // Stale/corrupt/undersized .part file — wipe it so we restart cleanly instead of looping on 416.
                    runCatching { partFile.delete() }
                    runCatching { urlSidecar.delete() }
                    if (!retried416) {
                        retried416 = true
                        needNextChunk = true
                        return@use
                    }
                    throw IOException("HTTP 416")
                }
                if (resp.code == 403 || resp.code == 404 || resp.code == 410 || resp.code == 451) {
                    throw NonResumableDownloadException("HTTP ${resp.code}")
                }
                if (resp.code !in 200..299 && resp.code != 206) {
                    throw IOException("HTTP ${resp.code}")
                }
                val ct = resp.header("Content-Type")
                if (isHtmlOrErrorContentType(ct)) {
                    throw NonResumableDownloadException("Server returned $ct instead of video")
                }
                val body = resp.body ?: throw IOException("Empty response body")
                val contentRange = resp.header("Content-Range").orEmpty()
                val crMatch = if (resp.code == 206) CONTENT_RANGE_RX.find(contentRange) else null
                val rangeStart = crMatch?.groupValues?.get(1)?.toLongOrNull()
                val rangeEnd = crMatch?.groupValues?.get(2)?.toLongOrNull()
                val rangeTotal = crMatch?.groupValues?.get(3)?.toLongOrNull()
                val rangeStartMatches = when {
                    rangeStart != null -> rangeStart == existingBytes
                    contentRange.isBlank() -> true
                    else -> contentRange.startsWith("bytes $existingBytes-", ignoreCase = true)
                }
                val append = resp.code == 206 && existingBytes > 0L && rangeStartMatches
                if (resp.code == 206 && existingBytes > 0L && !rangeStartMatches) {
                    if (restartedRange) throw IOException("Server returned mismatched byte range")
                    restartedRange = true
                }
                val contentLen = body.contentLength()
                val totalBytes = when {
                    rangeTotal != null && rangeTotal > 0L -> rangeTotal
                    append && contentLen > 0L -> existingBytes + contentLen
                    contentLen > 0L -> contentLen
                    else -> -1L
                }
                var written = if (append) existingBytes else 0L
                var chunkWritten = 0L
                var checkedHead = append

                runCatching { urlSidecar.writeText(source.url) }
                FileOutputStream(partFile, append).use { out ->
                    val input = body.byteStream()
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (cancelFlag.get() || Thread.currentThread().isInterrupted) {
                            throw DownloadCancelledException()
                        }
                        val n = input.read(buf)
                        if (n == -1) break
                        if (!checkedHead && n > 0) {
                            checkedHead = true
                            if (looksLikeTextErrorOrManifest(buf, n)) {
                                throw NonResumableDownloadException("Server returned a webpage/playlist instead of video")
                            }
                        }
                        out.write(buf, 0, n)
                        written += n
                        chunkWritten += n
                        onProgress(written, totalBytes)
                    }
                    out.flush()
                }

                if (resp.code == 206 && rangeTotal != null && rangeTotal > 0L && written < rangeTotal) {
                    if (chunkWritten <= 0L) {
                        throw IOException("Incomplete download (${formatBytes(written)} of ${formatBytes(rangeTotal)})")
                    }
                    if (rangeEnd != null && rangeStart != null && chunkWritten < (rangeEnd - rangeStart + 1L)) {
                        throw IOException("Incomplete download (${formatBytes(written)} of ${formatBytes(rangeTotal)})")
                    }
                    needNextChunk = true
                    return@use
                }
                if (totalBytes > 0L && written < totalBytes) {
                    throw IOException("Incomplete download (${formatBytes(written)} of ${formatBytes(totalBytes)})")
                }
                runCatching { urlSidecar.delete() }
                val finalFile = finalizeProgressiveFile(partFile, destFile)
                onProgress(written, written)
                return finalFile
            }
            if (!needNextChunk) break
        }
        throw IOException("Too many range chunks while downloading")
    }

    private fun finalizeProgressiveFile(partFile: File, destFile: File): File {
        val detectedExt = runCatching {
            val head = ByteArray(256)
            val n = partFile.inputStream().use { it.read(head) }
            if (n > 0) detectContainerExtension(head, n) else null
        }.getOrNull()
        val finalTarget = if (detectedExt != null && !destFile.extension.equals(detectedExt, true)) {
            File(destFile.parentFile, "${destFile.nameWithoutExtension}.$detectedExt")
        } else {
            destFile
        }
        if (finalTarget.exists()) finalTarget.delete()
        if (!partFile.renameTo(finalTarget)) {
            partFile.copyTo(finalTarget, overwrite = true)
            partFile.delete()
        }
        return finalTarget
    }

    internal data class HlsSegment(
        val url: String,
        val byteRange: String? = null
    )

    internal data class ParsedHlsPlaylist(
        val isMaster: Boolean,
        val variantUrl: String? = null,
        val initSegment: HlsSegment? = null,
        val segments: List<HlsSegment> = emptyList(),
        val encrypted: Boolean = false,
        val demuxedAudioOnly: Boolean = false
    ) {
        val initSegmentUrl: String? get() = initSegment?.url
        val segmentUrls: List<String> get() = segments.map { it.url }
    }

    internal fun parseHlsPlaylist(text: String, baseUrl: String): ParsedHlsPlaylist {
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val hasStreamInf = lines.any { it.startsWith("#EXT-X-STREAM-INF:", ignoreCase = true) }
        if (hasStreamInf) {
            // Collect audio group IDs that actually point to a separate external URI track.
            val externalAudioGroups = HashSet<String>()
            for (line in lines) {
                if (line.startsWith("#EXT-X-MEDIA:", ignoreCase = true) &&
                    line.contains("TYPE=AUDIO", ignoreCase = true) &&
                    Regex("""\bURI="[^"]+"""", RegexOption.IGNORE_CASE).containsMatchIn(line)
                ) {
                    Regex("""GROUP-ID="([^"]+)"""", RegexOption.IGNORE_CASE).find(line)?.groupValues?.get(1)?.let {
                        externalAudioGroups += it
                    }
                }
            }
            var bestMuxedUrl: String? = null
            var bestMuxedScore = Int.MAX_VALUE
            var bestMuxedBw = -1L
            var bestAnyUrl: String? = null
            var bestAnyScore = Int.MAX_VALUE
            var bestAnyBw = -1L
            var i = 0
            while (i < lines.size) {
                val line = lines[i]
                if (line.startsWith("#EXT-X-STREAM-INF:", ignoreCase = true)) {
                    val bw = Regex("""BANDWIDTH=(\d+)""", RegexOption.IGNORE_CASE).find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                    val resH = Regex("""RESOLUTION=\d+x(\d+)""", RegexOption.IGNORE_CASE).find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                    val audioGroup = Regex("""AUDIO="([^"]+)"""", RegexOption.IGNORE_CASE).find(line)?.groupValues?.get(1)
                    val isDemuxed = audioGroup != null && audioGroup in externalAudioGroups
                    val nextUrl = lines.subList(i + 1, lines.size).firstOrNull { !it.startsWith("#") }
                    if (nextUrl != null) {
                        val abs = resolveUrl(baseUrl, nextUrl)
                        if (abs != null) {
                            // Prefer 720p/1080p for fast reliable offline downloads without huge 4K sizes.
                            val score = when {
                                resH in 700..1080 -> 0
                                resH in 480..699 -> 1
                                resH > 1080 -> 2
                                resH > 0 -> 3
                                else -> 4
                            }
                            if (score < bestAnyScore || (score == bestAnyScore && bw > bestAnyBw)) {
                                bestAnyScore = score; bestAnyBw = bw; bestAnyUrl = abs
                            }
                            if (!isDemuxed && (score < bestMuxedScore || (score == bestMuxedScore && bw > bestMuxedBw))) {
                                bestMuxedScore = score; bestMuxedBw = bw; bestMuxedUrl = abs
                            }
                        }
                    }
                }
                i++
            }
            val onlyDemuxed = bestMuxedUrl == null && bestAnyUrl != null
            return ParsedHlsPlaylist(
                isMaster = true,
                variantUrl = bestMuxedUrl ?: bestAnyUrl,
                demuxedAudioOnly = onlyDemuxed
            )
        }

        val encrypted = lines.any {
            it.startsWith("#EXT-X-KEY:", ignoreCase = true) &&
                !it.contains("METHOD=NONE", ignoreCase = true)
        }
        val initSeg = lines.firstOrNull { it.startsWith("#EXT-X-MAP:", ignoreCase = true) }?.let { mapLine ->
            val u = Regex("""URI="([^"]+)"""", RegexOption.IGNORE_CASE).find(mapLine)?.groupValues?.get(1)?.let { resolveUrl(baseUrl, it) }
            val brRaw = Regex("""BYTERANGE="([^"]+)"""", RegexOption.IGNORE_CASE).find(mapLine)?.groupValues?.get(1)
            val brHeader = brRaw?.let { parseByteRangeHeader(it, 0L)?.first }
            u?.let { HlsSegment(it, brHeader) }
        }
        val segments = ArrayList<HlsSegment>()
        var pendingRangeRaw: String? = null
        val lastEndByUrl = HashMap<String, Long>()
        for (line in lines) {
            if (line.startsWith("#EXT-X-BYTERANGE:", ignoreCase = true)) {
                pendingRangeRaw = line.substringAfter(':').trim()
            } else if (!line.startsWith("#")) {
                val abs = resolveUrl(baseUrl, line)
                if (abs != null) {
                    val br = pendingRangeRaw?.let { raw ->
                        val prevEnd = lastEndByUrl[abs] ?: 0L
                        parseByteRangeHeader(raw, prevEnd)?.also { (_, endExclusive) ->
                            lastEndByUrl[abs] = endExclusive
                        }?.first
                    }
                    pendingRangeRaw = null
                    segments += HlsSegment(abs, br)
                }
            }
        }
        return ParsedHlsPlaylist(
            isMaster = false,
            initSegment = initSeg,
            segments = segments,
            encrypted = encrypted
        )
    }

    private fun parseByteRangeHeader(raw: String, prevEndExclusive: Long): Pair<String, Long>? {
        val parts = raw.split('@')
        val len = parts.getOrNull(0)?.trim()?.toLongOrNull() ?: return null
        if (len <= 0L) return null
        val start = parts.getOrNull(1)?.trim()?.toLongOrNull() ?: prevEndExclusive
        val endInclusive = start + len - 1L
        return "bytes=$start-$endInclusive" to (start + len)
    }

    internal fun resolveUrl(baseUrl: String, raw: String): String? = runCatching {
        val resolved = URI(baseUrl).resolve(raw.trim()).toASCIIString()
        if (resolved.startsWith("http://", true) || resolved.startsWith("https://", true)) resolved else null
    }.getOrNull()

    internal fun downloadHls(
        client: OkHttpClient,
        source: FrostSource,
        destFile: File,
        cancelFlag: AtomicBoolean,
        onProgress: (downloaded: Long, total: Long) -> Unit
    ): File {
        val firstText = fetchText(client, source.url)
        var parsed = parseHlsPlaylist(firstText, source.url)
        var mediaUrl = source.url
        if (parsed.isMaster) {
            if (parsed.demuxedAudioOnly) {
                throw NonResumableDownloadException("HLS uses separate audio track — trying backup server")
            }
            val variant = parsed.variantUrl ?: throw NonResumableDownloadException("No playable HLS quality found")
            mediaUrl = variant
            parsed = parseHlsPlaylist(fetchText(client, variant), variant)
        }
        if (parsed.encrypted) {
            throw NonResumableDownloadException("Encrypted HLS stream cannot be downloaded")
        }
        if (parsed.segments.isEmpty()) {
            throw NonResumableDownloadException("HLS playlist has no video segments ($mediaUrl)")
        }

        val targetFile = if (parsed.initSegment != null && destFile.extension.equals("ts", true)) {
            File(destFile.parentFile, destFile.nameWithoutExtension + ".mp4")
        } else {
            destFile
        }
        val partFile = File(targetFile.absolutePath + ".part")
        if (partFile.exists()) partFile.delete()
        targetFile.parentFile?.mkdirs()

        val allSegments = ArrayList<HlsSegment>(parsed.segments.size + (if (parsed.initSegment != null) 1 else 0))
        parsed.initSegment?.let { allSegments += it }
        allSegments.addAll(parsed.segments)
        val totalSegments = allSegments.size
        var written = 0L
        var doneSegments = 0

        try {
            FileOutputStream(partFile, false).use { out ->
                val buf = ByteArray(64 * 1024)
                for (seg in allSegments) {
                    if (cancelFlag.get() || Thread.currentThread().isInterrupted) {
                        throw DownloadCancelledException()
                    }
                    val startPos = written
                    val segBytes = streamSegmentWithRetry(client, seg, out, startPos, buf, cancelFlag)
                    written += segBytes
                    doneSegments++
                    val estTotal = if (doneSegments > 0) (written * totalSegments) / doneSegments else -1L
                    onProgress(written, estTotal)
                }
                out.flush()
            }
        } catch (t: Throwable) {
            runCatching { partFile.delete() }
            throw t
        }

        if (targetFile.exists()) targetFile.delete()
        if (!partFile.renameTo(targetFile)) {
            partFile.copyTo(targetFile, overwrite = true)
            partFile.delete()
        }
        onProgress(written, written)
        return targetFile
    }

    private fun fetchText(client: OkHttpClient, url: String): String {
        client.newCall(Request.Builder().url(url).build()).execute().use { resp ->
            if (resp.code in setOf(403, 404, 410, 451)) {
                throw NonResumableDownloadException("Playlist HTTP ${resp.code}")
            }
            if (resp.code !in 200..299) throw IOException("Playlist HTTP ${resp.code}")
            val text = resp.body?.string().orEmpty()
            if (!text.contains("#EXTM3U", ignoreCase = true)) {
                throw NonResumableDownloadException("Invalid HLS playlist response")
            }
            return text
        }
    }

    private fun streamSegmentWithRetry(
        client: OkHttpClient,
        seg: HlsSegment,
        out: FileOutputStream,
        startPos: Long,
        buf: ByteArray,
        cancelFlag: AtomicBoolean
    ): Long {
        var lastErr: Exception? = null
        repeat(MAX_SEGMENT_RETRIES + 1) { attempt ->
            if (cancelFlag.get() || Thread.currentThread().isInterrupted) throw DownloadCancelledException()
            var segWritten = 0L
            try {
                val reqBuilder = Request.Builder().url(seg.url)
                if (!seg.byteRange.isNullOrBlank()) {
                    reqBuilder.header("Range", seg.byteRange)
                }
                client.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!seg.byteRange.isNullOrBlank() && resp.code == 200) {
                        throw NonResumableDownloadException("Server ignored HLS byte-range request")
                    }
                    if (resp.code !in 200..299 && resp.code != 206) throw IOException("Segment HTTP ${resp.code}")
                    val body = resp.body ?: throw IOException("Empty segment")
                    val input = body.byteStream()
                    while (true) {
                        if (cancelFlag.get() || Thread.currentThread().isInterrupted) throw DownloadCancelledException()
                        val n = input.read(buf)
                        if (n == -1) break
                        out.write(buf, 0, n)
                        segWritten += n
                    }
                    out.flush()
                    if (segWritten <= 0L) throw IOException("Empty segment")
                    return segWritten
                }
            } catch (e: DownloadCancelledException) {
                throw e
            } catch (e: NonResumableDownloadException) {
                throw e
            } catch (e: Exception) {
                lastErr = e
                // Roll back partial bytes written for this failed segment before retrying.
                if (segWritten > 0L) {
                    runCatching { out.flush() }
                    runCatching { out.channel.truncate(startPos) }
                    runCatching { out.channel.position(startPos) }
                }
                if (attempt < MAX_SEGMENT_RETRIES) {
                    runCatching { Thread.sleep(250L * (attempt + 1)) }
                }
            }
        }
        throw lastErr ?: IOException("Segment download failed")
    }
}
