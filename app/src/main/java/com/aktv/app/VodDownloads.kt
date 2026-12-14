package com.aktv.app

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Local download manager & index for movies and series episodes.
 * Stores entries in `filesDir/vod_downloads.json` and saves files via Android DownloadManager
 * into app-private Downloads storage so the user can browse and play them from the Downloads section.
 */
internal object VodDownloads {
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
        val addedAt: Long
    ) {
        val isSeries: Boolean get() = type == "series"
        fun file(): File = File(filePath)
        fun isReady(): Boolean = file().let { it.isFile && it.length() > 1024L }
    }

    private fun indexFile(context: Context) = File(context.filesDir, "vod_downloads.json")

    @Synchronized
    fun list(context: Context): List<Entry> {
        val f = indexFile(context)
        if (!f.isFile) return emptyList()
        return try {
            val arr = JSONArray(f.readText())
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                Entry(
                    id = o.optString("id"),
                    tmdb = o.optInt("tmdb"),
                    type = o.optString("type", "movie"),
                    season = o.optInt("season", 0),
                    episode = o.optInt("episode", 0),
                    name = o.optString("name"),
                    poster = o.optString("poster"),
                    filePath = o.optString("filePath"),
                    downloadId = o.optLong("downloadId", -1L),
                    quality = o.optString("quality"),
                    server = o.optString("server"),
                    addedAt = o.optLong("addedAt", 0L)
                ).takeIf { it.id.isNotBlank() && it.name.isNotBlank() }
            }.sortedByDescending { it.addedAt }
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
    private fun saveAll(context: Context, items: List<Entry>) {
        val arr = JSONArray()
        for (e in items) {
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
            })
        }
        indexFile(context).writeText(arr.toString())
    }

    fun enqueue(
        context: Context,
        titleName: String,
        title: FrostTitle,
        poster: String,
        source: FrostSource
    ): Entry? {
        val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager ?: return null
        val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: File(context.filesDir, "downloads")
        dir.mkdirs()
        val safeName = titleName.replace(Regex("[^A-Za-z0-9._-]+"), "_").take(48).ifBlank { "video" }
        val suffix = if (title.isSeries) "_S${title.season}E${title.episode}" else ""
        val isMkv = source.quality.contains("MKV", true) || source.url.substringBefore('?').endsWith(".mkv", true)
        val ext = when {
            source.format == VodFormat.HLS -> "m3u8"
            source.format == VodFormat.DASH -> "mpd"
            isMkv -> "mkv"
            else -> "mp4"
        }
        val fileName = "${safeName}${suffix}_${title.id}.$ext"
        val destFile = File(dir, fileName)
        if (destFile.exists()) destFile.delete()

        val req = DownloadManager.Request(Uri.parse(source.url)).apply {
            setTitle(titleName + if (title.isSeries) " · S${title.season}E${title.episode}" else "")
            setDescription("${source.scraperName.ifBlank { "VidRift" }} · ${source.quality.ifBlank { "Auto" }}")
            setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            setDestinationUri(Uri.fromFile(destFile))
            setAllowedOverMetered(true)
            setAllowedOverRoaming(true)
            for ((k, v) in source.headers) {
                if (k.isNotBlank() && v.isNotBlank()) addRequestHeader(k, v)
            }
        }
        val downloadId = dm.enqueue(req)
        val id = "${title.type}_${title.id}_${title.season}_${title.episode}"
        val entry = Entry(
            id = id,
            tmdb = title.id,
            type = title.type,
            season = title.season,
            episode = title.episode,
            name = titleName,
            poster = poster,
            filePath = destFile.absolutePath,
            downloadId = downloadId,
            quality = source.quality,
            server = source.scraperName,
            addedAt = System.currentTimeMillis()
        )
        val current = list(context).filterNot { it.id == id }
        saveAll(context, listOf(entry) + current)
        return entry
    }

    fun remove(context: Context, id: String) {
        val current = list(context)
        current.firstOrNull { it.id == id }?.let { entry ->
            try { entry.file().delete() } catch (_: Exception) {}
            if (entry.downloadId > 0) {
                try {
                    (context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager)?.remove(entry.downloadId)
                } catch (_: Exception) {}
            }
        }
        saveAll(context, current.filterNot { it.id == id })
    }
}
