package com.aktv.app

import android.content.Intent
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class VodDownloadsTest {

    private lateinit var server: MockWebServer
    private lateinit var tmpDir: File

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        tmpDir = kotlin.io.path.createTempDirectory("vod_dl_test").toFile()
    }

    @After
    fun tearDown() {
        server.shutdown()
        tmpDir.deleteRecursively()
    }

    private fun fakeMp4Bytes(size: Int = 80 * 1024): ByteArray {
        val out = ByteArray(size)
        // ftyp mp4 box header
        out[0] = 0; out[1] = 0; out[2] = 0; out[3] = 0x18
        out[4] = 'f'.code.toByte(); out[5] = 't'.code.toByte(); out[6] = 'y'.code.toByte(); out[7] = 'p'.code.toByte()
        for (i in 8 until size) out[i] = (i and 0x7F).toByte()
        return out
    }

    private fun fakeTsBytes(size: Int = 40 * 1024): ByteArray {
        val packets = (size / 188).coerceAtLeast(1)
        val out = ByteArray(packets * 188)
        for (p in 0 until packets) {
            out[p * 188] = 0x47
        }
        return out
    }

    @Test
    fun `progressive mp4 downloads completely and passes playability check`() {
        val payload = fakeMp4Bytes(96 * 1024)
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "video/mp4")
                .setBody(Buffer().write(payload))
        )
        val url = server.url("/movie.mp4").toString()
        val src = FrostSource(
            provider = FrostProvider.OG,
            identity = "mp4_1",
            url = url,
            format = VodFormat.MP4,
            quality = "1080p",
            language = "Hindi",
            hevc = false,
            headers = mapOf("Referer" to "https://example.test/"),
            subtitles = emptyList(),
            credentialOrigin = "https://example.test/",
            scraperName = "TestServer"
        )
        val dest = File(tmpDir, "movie.mp4")
        val client = FrostHttp.client(src)
        var lastDone = 0L
        var lastTotal = -1L
        val out = VodDownloads.downloadProgressive(client, src, dest, AtomicBoolean(false)) { d, t ->
            lastDone = d; lastTotal = t
        }
        assertTrue(out.isFile)
        assertEquals(payload.size.toLong(), out.length())
        assertEquals(payload.size.toLong(), lastDone)
        assertEquals(payload.size.toLong(), lastTotal)
        assertTrue(VodDownloads.isPlayableFile(out))
    }

    @Test
    fun `progressive download resumes from partial file via HTTP Range`() {
        val payload = fakeMp4Bytes(96 * 1024)
        val splitAt = 32 * 1024
        val dest = File(tmpDir, "resume.mp4")
        File(dest.absolutePath + ".part").writeBytes(payload.copyOfRange(0, splitAt))

        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Type", "video/mp4")
                .setBody(Buffer().write(payload.copyOfRange(splitAt, payload.size)))
        )
        val src = FrostSource(
            provider = FrostProvider.OG,
            identity = "mp4_resume",
            url = server.url("/resume.mp4").toString(),
            format = VodFormat.MP4,
            quality = "720p",
            language = "Hindi",
            hevc = false,
            headers = emptyMap(),
            subtitles = emptyList()
        )
        val out = VodDownloads.downloadProgressive(FrostHttp.client(src), src, dest, AtomicBoolean(false)) { _, _ -> }
        val req = server.takeRequest()
        assertEquals("bytes=$splitAt-", req.getHeader("Range"))
        assertEquals(payload.size.toLong(), out.length())
        assertTrue(out.readBytes().contentEquals(payload))
    }

    @Test
    fun `progressive download rejects html error page and m3u8 text body`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/html")
                .setBody("<html><body>403 Forbidden</body></html>")
        )
        val src = FrostSource(
            provider = FrostProvider.OG,
            identity = "bad_html",
            url = server.url("/bad.mp4").toString(),
            format = VodFormat.MP4,
            quality = "1080p",
            language = "",
            hevc = false,
            headers = emptyMap(),
            subtitles = emptyList()
        )
        val failed = runCatching {
            VodDownloads.downloadProgressive(FrostHttp.client(src), src, File(tmpDir, "bad.mp4"), AtomicBoolean(false)) { _, _ -> }
        }.isFailure
        assertTrue("Expected HTML response to fail", failed)

        val manifestFile = File(tmpDir, "legacy.m3u8").apply { writeText("#EXTM3U\n" + "x".repeat(70_000)) }
        assertFalse("Raw .m3u8 must never be reported playable", VodDownloads.isPlayableFile(manifestFile))
        val htmlFile = File(tmpDir, "fake.mp4").apply { writeText("<!DOCTYPE html><html>" + "x".repeat(70_000)) }
        assertFalse("HTML saved as .mp4 must never be reported playable", VodDownloads.isPlayableFile(htmlFile))
    }

    @Test
    fun `hls master and unencrypted segments assemble into playable ts file`() {
        val seg1 = fakeTsBytes(40 * 1024)
        val seg2 = fakeTsBytes(40 * 1024)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/master.m3u8" -> MockResponse().setHeader("Content-Type", "application/vnd.apple.mpegurl").setBody(
                    """
                    #EXTM3U
                    #EXT-X-STREAM-INF:BANDWIDTH=1200000,RESOLUTION=854x480
                    low/index.m3u8
                    #EXT-X-STREAM-INF:BANDWIDTH=3500000,RESOLUTION=1920x1080
                    hd/index.m3u8
                    """.trimIndent()
                )
                "/hd/index.m3u8" -> MockResponse().setHeader("Content-Type", "application/vnd.apple.mpegurl").setBody(
                    """
                    #EXTM3U
                    #EXT-X-TARGETDURATION:6
                    #EXTINF:6.0,
                    seg1.ts
                    #EXTINF:6.0,
                    seg2.ts
                    #EXT-X-ENDLIST
                    """.trimIndent()
                )
                "/hd/seg1.ts" -> MockResponse().setHeader("Content-Type", "video/mp2t").setBody(Buffer().write(seg1))
                "/hd/seg2.ts" -> MockResponse().setHeader("Content-Type", "video/mp2t").setBody(Buffer().write(seg2))
                else -> MockResponse().setResponseCode(404)
            }
        }
        val src = FrostSource(
            provider = FrostProvider.OG,
            identity = "hls_1",
            url = server.url("/master.m3u8").toString(),
            format = VodFormat.HLS,
            quality = "1080p",
            language = "Hindi",
            hevc = false,
            headers = emptyMap(),
            subtitles = emptyList()
        )
        val out = VodDownloads.downloadHls(FrostHttp.client(src), src, File(tmpDir, "movie.ts"), AtomicBoolean(false)) { _, _ -> }
        assertTrue(out.isFile)
        assertEquals((seg1.size + seg2.size).toLong(), out.length())
        assertTrue(VodDownloads.isPlayableFile(out))
    }

    @Test
    fun `encrypted hls fails cleanly with clear error message`() {
        server.enqueue(
            MockResponse().setHeader("Content-Type", "application/vnd.apple.mpegurl").setBody(
                """
                #EXTM3U
                #EXT-X-KEY:METHOD=AES-128,URI="https://example.test/key.bin"
                #EXTINF:6.0,
                seg1.ts
                #EXT-X-ENDLIST
                """.trimIndent()
            )
        )
        val src = FrostSource(
            provider = FrostProvider.OG,
            identity = "hls_enc",
            url = server.url("/enc.m3u8").toString(),
            format = VodFormat.HLS,
            quality = "1080p",
            language = "",
            hevc = false,
            headers = emptyMap(),
            subtitles = emptyList()
        )
        val err = runCatching {
            VodDownloads.downloadHls(FrostHttp.client(src), src, File(tmpDir, "enc.ts"), AtomicBoolean(false)) { _, _ -> }
        }.exceptionOrNull()
        assertNotNull(err)
        assertTrue(err!!.message.orEmpty().contains("Encrypted", ignoreCase = true))
    }

    @Test
    fun `rankDownloadCandidates prefers mp4 over hls and excludes dash and tbox zip`() {
        val dash = FrostSource(FrostProvider.OG, "d", "https://cdn/a.mpd", VodFormat.DASH, "1080p", "", false, emptyMap(), emptyList())
        val tbox = FrostSource(FrostProvider.OG, "t", "https://cdn/a.mkv.zip#tbox=store&off=40&usize=100", VodFormat.MP4, "1080p", "", false, emptyMap(), emptyList())
        val hls = FrostSource(FrostProvider.OG, "h", "https://cdn/a.m3u8", VodFormat.HLS, "1080p", "", false, emptyMap(), emptyList())
        val mp4 = FrostSource(FrostProvider.OG, "m", "https://cdn/a.mp4", VodFormat.MP4, "720p", "", false, emptyMap(), emptyList())
        val ranked = VodDownloads.rankDownloadCandidates(listOf(dash, tbox, hls, mp4))
        assertEquals(listOf("m", "h"), ranked.map { it.identity })
    }

    @Test
    fun `enqueueCandidates falls back from 403 server to working second candidate`() {
        val payload = fakeMp4Bytes(96 * 1024)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/forbidden.mp4" -> MockResponse().setResponseCode(403).setBody("denied")
                "/good.mp4" -> MockResponse().setHeader("Content-Type", "video/mp4").setBody(Buffer().write(payload))
                else -> MockResponse().setResponseCode(404)
            }
        }
        val ctx = RuntimeEnvironment.getApplication()
        val bad = FrostSource(FrostProvider.OG, "bad", server.url("/forbidden.mp4").toString(), VodFormat.MP4, "1080p", "", false, emptyMap(), emptyList())
        val good = FrostSource(FrostProvider.OG, "good", server.url("/good.mp4").toString(), VodFormat.MP4, "720p", "", false, emptyMap(), emptyList())
        val title = FrostTitle(777123, "movie")
        val entry = VodDownloads.enqueueCandidates(ctx, "Fallback Test", title, "https://img/p.jpg", listOf(bad, good))
        assertNotNull(entry)
        val deadline = System.currentTimeMillis() + 5_000L
        var settled: VodDownloads.Entry? = null
        while (System.currentTimeMillis() < deadline) {
            val found = VodDownloads.list(ctx).firstOrNull { it.id == VodDownloads.entryId(title) }
            if (found != null && !found.isActive) {
                settled = found
                break
            }
            Thread.sleep(50L)
        }
        assertNotNull("Download should finish within timeout", settled)
        assertEquals(VodDownloads.STATUS_COMPLETED, settled!!.status)
        assertTrue(settled.isReady())
        assertEquals(payload.size.toLong(), settled.file().length())
        VodDownloads.remove(ctx, settled.id)
    }

    @Test
    fun `local file uri is accepted by FrostMedia and MoviePlayerActivity`() {
        val localFile = File(tmpDir, "offline.ts").apply { writeBytes(fakeTsBytes(8 * 1024)) }
        val localUri = android.net.Uri.fromFile(localFile).toString()
        val src = FrostSource(
            provider = FrostProvider.OG,
            identity = "local_dl:0:99",
            url = localUri,
            format = VodFormat.MP4,
            quality = "",
            language = "",
            hevc = false,
            headers = emptyMap(),
            subtitles = emptyList()
        )
        assertTrue(FrostMedia.isLocalFileSource(src))
        assertEquals(androidx.media3.common.MimeTypes.VIDEO_MP2T, FrostMedia.item(src).localConfiguration?.mimeType)
        assertNotNull(FrostMedia.create(src))

        val ctx = RuntimeEnvironment.getApplication()
        val intent = Intent(ctx, MoviePlayerActivity::class.java)
            .putExtra("tmdb", 99123)
            .putExtra("type", "movie")
            .putExtra("name", "Offline Movie")
            .putStringArrayListExtra("direct_urls", arrayListOf(localUri))
            .putStringArrayListExtra("direct_labels", arrayListOf("Downloaded"))
        val controller = Robolectric.buildActivity(MoviePlayerActivity::class.java, intent).create()
        try {
            assertFalse(controller.get().isFinishing)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `progressive download discards stale part file from different url and verifies content range`() {
        val goodPayload = fakeMp4Bytes(96 * 1024)
        val dest = File(tmpDir, "switch.mp4")
        File(dest.absolutePath + ".part").writeBytes(ByteArray(24 * 1024) { 0x55 })
        File(dest.absolutePath + ".part.url").writeText("https://old-server.example/other.mp4")

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "video/mp4")
                .setBody(Buffer().write(goodPayload))
        )
        val src = FrostSource(
            provider = FrostProvider.OG,
            identity = "switch_1",
            url = server.url("/new.mp4").toString(),
            format = VodFormat.MP4,
            quality = "1080p",
            language = "",
            hevc = false,
            headers = emptyMap(),
            subtitles = emptyList()
        )
        val out = VodDownloads.downloadProgressive(FrostHttp.client(src), src, dest, AtomicBoolean(false)) { _, _ -> }
        val req = server.takeRequest()
        assertEquals(null, req.getHeader("Range"))
        assertTrue(out.readBytes().contentEquals(goodPayload))

        // Mismatched Content-Range on 206 must restart from 0 instead of appending corrupt bytes.
        val dest2 = File(tmpDir, "bad_range.mp4")
        val sameUrl = server.url("/range.mp4").toString()
        File(dest2.absolutePath + ".part").writeBytes(ByteArray(16 * 1024) { 0x33 })
        File(dest2.absolutePath + ".part.url").writeText(sameUrl)
        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Type", "video/mp4")
                .setHeader("Content-Range", "bytes 0-${goodPayload.size - 1}/${goodPayload.size}")
                .setBody(Buffer().write(goodPayload))
        )
        val src2 = FrostSource(
            provider = FrostProvider.OG,
            identity = "switch_2",
            url = sameUrl,
            format = VodFormat.MP4,
            quality = "1080p",
            language = "",
            hevc = false,
            headers = emptyMap(),
            subtitles = emptyList()
        )
        val out2 = VodDownloads.downloadProgressive(FrostHttp.client(src2), src2, dest2, AtomicBoolean(false)) { _, _ -> }
        assertTrue(out2.readBytes().contentEquals(goodPayload))
    }

    @Test
    fun `progressive download renames matroska stream to mkv from magic bytes`() {
        val mkv = ByteArray(80 * 1024)
        mkv[0] = 0x1A; mkv[1] = 0x45; mkv[2] = 0xDF.toByte(); mkv[3] = 0xA3.toByte()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/octet-stream")
                .setBody(Buffer().write(mkv))
        )
        val src = FrostSource(
            provider = FrostProvider.OG,
            identity = "mkv_magic",
            url = server.url("/stream_no_ext").toString(),
            format = VodFormat.MP4,
            quality = "1080p",
            language = "",
            hevc = false,
            headers = emptyMap(),
            subtitles = emptyList()
        )
        val out = VodDownloads.downloadProgressive(FrostHttp.client(src), src, File(tmpDir, "film.mp4"), AtomicBoolean(false)) { _, _ -> }
        assertEquals("mkv", out.extension)
        assertEquals(mkv.size.toLong(), out.length())
    }

    @Test
    fun `hls rejects demuxed audio-only master playlist and supports byterange segments`() {
        val demuxedMaster = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="Hindi",URI="audio_hi.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1920x1080,AUDIO="aud"
            video_1080.m3u8
        """.trimIndent()
        val parsedDemuxed = VodDownloads.parseHlsPlaylist(demuxedMaster, "https://cdn.example/master.m3u8")
        assertTrue(parsedDemuxed.isMaster)
        assertTrue(parsedDemuxed.demuxedAudioOnly)

        val backing = fakeTsBytes(80 * 1024)
        val split = backing.size / 2
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/br.m3u8" -> MockResponse().setBody(
                    """
                    #EXTM3U
                    #EXT-X-TARGETDURATION:6
                    #EXTINF:6.0,
                    #EXT-X-BYTERANGE:$split@0
                    media.ts
                    #EXTINF:6.0,
                    #EXT-X-BYTERANGE:${backing.size - split}
                    media.ts
                    #EXT-X-ENDLIST
                    """.trimIndent()
                )
                "/media.ts" -> {
                    when (request.getHeader("Range")) {
                        "bytes=0-${split - 1}" -> MockResponse().setResponseCode(206)
                            .setHeader("Content-Range", "bytes 0-${split - 1}/${backing.size}")
                            .setBody(Buffer().write(backing.copyOfRange(0, split)))
                        "bytes=$split-${backing.size - 1}" -> MockResponse().setResponseCode(206)
                            .setHeader("Content-Range", "bytes $split-${backing.size - 1}/${backing.size}")
                            .setBody(Buffer().write(backing.copyOfRange(split, backing.size)))
                        else -> MockResponse().setResponseCode(200).setBody(Buffer().write(backing))
                    }
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        val src = FrostSource(
            provider = FrostProvider.OG,
            identity = "hls_br",
            url = server.url("/br.m3u8").toString(),
            format = VodFormat.HLS,
            quality = "1080p",
            language = "",
            hevc = false,
            headers = emptyMap(),
            subtitles = emptyList()
        )
        val out = VodDownloads.downloadHls(FrostHttp.client(src), src, File(tmpDir, "br.ts"), AtomicBoolean(false)) { _, _ -> }
        assertTrue(out.readBytes().contentEquals(backing))
    }

    @Test
    fun `rankDownloadCandidates prefers mp4 over mkv over hls`() {
        val hls = FrostSource(FrostProvider.OG, "h", "https://cdn/a.m3u8", VodFormat.HLS, "1080p", "", false, emptyMap(), emptyList())
        val mkv = FrostSource(FrostProvider.OG, "k", "https://cdn/a.mkv", VodFormat.MP4, "1080p", "", false, emptyMap(), emptyList())
        val mp4 = FrostSource(FrostProvider.OG, "m", "https://cdn/a.mp4", VodFormat.MP4, "1080p", "", false, emptyMap(), emptyList())
        val ranked = VodDownloads.rankDownloadCandidates(listOf(hls, mkv, mp4))
        assertEquals(listOf("m", "k", "h"), ranked.map { it.identity })
    }

    @Test
    fun `progressive download fetches all chunks when server caps 206 partial content responses`() {
        val payload = fakeMp4Bytes(96 * 1024)
        val chunkSize = 32 * 1024
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path != "/chunked.mp4") return MockResponse().setResponseCode(404)
                val range = request.getHeader("Range")
                val start = range?.removePrefix("bytes=")?.substringBefore('-')?.toIntOrNull() ?: 0
                val endExclusive = minOf(start + chunkSize, payload.size)
                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Type", "video/mp4")
                    .setHeader("Content-Range", "bytes $start-${endExclusive - 1}/${payload.size}")
                    .setBody(Buffer().write(payload.copyOfRange(start, endExclusive)))
            }
        }
        val src = FrostSource(
            provider = FrostProvider.OG,
            identity = "chunked_206",
            url = server.url("/chunked.mp4").toString(),
            format = VodFormat.MP4,
            quality = "1080p",
            language = "",
            hevc = false,
            headers = emptyMap(),
            subtitles = emptyList()
        )
        val out = VodDownloads.downloadProgressive(FrostHttp.client(src), src, File(tmpDir, "chunked.mp4"), AtomicBoolean(false)) { _, _ -> }
        assertEquals(payload.size.toLong(), out.length())
        assertTrue(out.readBytes().contentEquals(payload))
    }

    @Test
    fun `progressive download clears poison part file on HTTP 416 mismatch and restarts cleanly`() {
        val payload = fakeMp4Bytes(96 * 1024)
        val dest = File(tmpDir, "stale416.mp4")
        val url = server.url("/stale416.mp4").toString()
        // Corrupt oversized/mismatched .part file larger than remote size (or undersized).
        File(dest.absolutePath + ".part").writeBytes(ByteArray(payload.size + 4096) { 0x44 })
        File(dest.absolutePath + ".part.url").writeText(url)

        server.enqueue(
            MockResponse()
                .setResponseCode(416)
                .setHeader("Content-Range", "bytes */${payload.size}")
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "video/mp4")
                .setBody(Buffer().write(payload))
        )
        val src = FrostSource(
            provider = FrostProvider.OG,
            identity = "stale_416",
            url = url,
            format = VodFormat.MP4,
            quality = "1080p",
            language = "",
            hevc = false,
            headers = emptyMap(),
            subtitles = emptyList()
        )
        val out = VodDownloads.downloadProgressive(FrostHttp.client(src), src, dest, AtomicBoolean(false)) { _, _ -> }
        assertEquals(2, server.requestCount)
        assertEquals(payload.size.toLong(), out.length())
        assertTrue(out.readBytes().contentEquals(payload))
    }
}
