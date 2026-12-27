package com.aktv.app

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.io.ByteArrayOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class VidRiftAndFourKHubTest {

    @Test
    fun `VidRift BigBang exposes all 3 CDN sources under VidRift BigBang and detects 4K Hindi Multi HLS`() {
        val master = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="Tamil",DEFAULT=YES,URI="audio_tamil.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="Hindi",DEFAULT=NO,URI="audio_hindi.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=6266191,RESOLUTION=1920x1080,AUDIO="audio"
            video_v1080.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=16218570,RESOLUTION=3840x2160,AUDIO="audio"
            video_2160.m3u8
        """.trimIndent()
        val info = VidRiftClient.parseHlsMasterInfo(master)
        assertEquals("4K (2160p)", info.maxQuality)
        assertEquals("Hindi / Multi", info.audioSummary)

        val meta = JSONObject()
            .put("bigbangUrl", "https://cdn.example.test/p/scene/index.m3u8")
            .put("bigbangFallback", "https://cdn.example.test/p/scene/index.m3u8?cdn=b")
            .put("bigbangLast", "https://cdn.example.test/p/scene/index.m3u8?cdn=pl")
            .put("bigbangCodec", "h264")
            .put("lang", "ta")
        val sources = VidRiftClient.parseBigBangSources(meta, FrostTitle(1402181, "movie", 0, 0))
        assertEquals(3, sources.size)
        assertTrue(sources.all { it.scraperName == "VidRift · BigBang" })
        assertTrue(sources[0].quality.contains("Source 1"))
        assertTrue(sources[1].quality.contains("Source 2"))
        assertTrue(sources[2].quality.contains("Source 3"))
    }

    @Test
    fun `VidRift Rigel expands 4K and Hindi rungs with MovieBox referer-less headers`() {
        val streamsJson = JSONArray(
            """
            [
              {
                "index": 0,
                "url": "https://bcdnt.hakunaymatata.com/resource/f1_1080.mp4",
                "type": "mp4",
                "provider": "Rigel",
                "name": "Rigel · Original Audio",
                "rungs": [
                  {"width": 1920, "height": 804, "url": "https://bcdnt.hakunaymatata.com/resource/f1_1080.mp4"},
                  {"width": 3840, "height": 2160, "url": "https://bcdnt.hakunaymatata.com/resource/f1_2160.mp4"}
                ]
              },
              {
                "index": 2,
                "url": "https://bcdnt.hakunaymatata.com/resource/f1_hi_1080.mp4",
                "type": "mp4",
                "provider": "Rigel",
                "name": "Rigel · Hindi",
                "rungs": [
                  {"width": 1150, "height": 480, "url": "https://bcdnt.hakunaymatata.com/resource/f1_hi_480.mp4"},
                  {"width": 1920, "height": 804, "url": "https://bcdnt.hakunaymatata.com/resource/f1_hi_1080.mp4"}
                ]
              }
            ]
            """.trimIndent()
        )
        val out = LinkedHashSet<FrostSource>()
        VidRiftClient.parseStreamArray(streamsJson, "Rigel", "", FrostTitle(911430, "movie", 0, 0), out)
        val list = out.toList()
        assertEquals(4, list.size)
        assertTrue(list.all { it.scraperName == "VidRift · Rigel" })
        assertTrue(list.all { it.headers.isEmpty() })
        assertTrue(list.any { it.language == "Original" && it.quality.contains("4K") })
        assertTrue(list.any { it.language == "Hindi" && it.quality.contains("1080p") })
        assertEquals("4K · Hindi / Multi", VidRiftClient.summarizeServerSources(list))
    }

    @Test
    fun `FourKHub deduplicates sibling HubCloud and HubDrive buttons on the same 4K release card`() {
        val html = """
            <div class="download-card">
              <span class="badge">BluRay 2160p</span>
              <span class="badge">Hindi, Tamil, Telugu, English</span>
              <span class="badge">HDR DV HEVC</span>
              <span class="badge">28.03 GB</span>
              <a href="https://greenmotors.club/?id=hubcloud_token_1">HubCloud</a>
            </div>
            <div class="hubdrive-mirror">
              ${" ".repeat(1300)}
              <span class="badge">HEVC</span>
              <span class="badge">28.03 GB</span>
              <a href="https://greenmotors.club/?id=hubdrive_token_1">HubDrive</a>
            </div>
        """.trimIndent()
        val items = FourKHubClient.parseCatalogItems(html, "https://4khdhub.lol/f1-the-movie-movie-3084/", FrostTitle(911430, "movie", 0, 0))
        assertEquals(1, items.size)
        assertEquals(2160, items.single().resolutionRank)
        assertEquals("Hindi / Multi", items.single().language)
        assertEquals("https://greenmotors.club/?id=hubdrive_token_1", items.single().backupLinkUrl)
    }

    @Test
    fun `TboxZipDataSource seamlessly seeks and reads across 32KB stored-deflate block boundaries`() {
        val block0 = ByteArray(32_768) { i -> ((i * 7 + 3) and 0xFF).toByte() }
        val block1 = ByteArray(32_768) { i -> ((i * 13 + 9) and 0xFF).toByte() }
        val block2 = ByteArray(5_000) { i -> ((i * 17 + 5) and 0xFF).toByte() }
        val expectedMedia = block0 + block1 + block2

        val zipOut = ByteArrayOutputStream()
        // 48-byte fake local file header before dataOffset = 48
        zipOut.write(ByteArray(48) { 0x5A })
        fun writeStoredDeflateBlock(payload: ByteArray, last: Boolean) {
            val len = payload.size
            val nlen = len.inv() and 0xFFFF
            zipOut.write(if (last) 1 else 0)
            zipOut.write(len and 0xFF)
            zipOut.write((len ushr 8) and 0xFF)
            zipOut.write(nlen and 0xFF)
            zipOut.write((nlen ushr 8) and 0xFF)
            zipOut.write(payload)
        }
        writeStoredDeflateBlock(block0, last = false)
        writeStoredDeflateBlock(block1, last = false)
        writeStoredDeflateBlock(block2, last = true)
        // Trailing ZIP64 data descriptor + central directory bytes that must never leak into media reads
        zipOut.write(ByteArray(120) { 0x7F })
        val zipBytes = zipOut.toByteArray()

        val taggedUrl = "https://ddl2.cloudserver.workers.dev/f1.mkv.zip" +
            TboxZipDataSource.formatFragment(TboxZipDataSource.Mode.DEFLATE_32K, 48L, expectedMedia.size.toLong())
        val spec = TboxZipDataSource.parseSpec(taggedUrl)!!
        val factory = TboxZipDataSource.Factory(DataSource.Factory { ByteArrayDataSource(zipBytes) }, spec)

        // 1) Full sequential read across all 3 blocks
        val ds1 = factory.createDataSource()
        val openedLen = ds1.open(DataSpec(Uri.parse(taggedUrl)))
        assertEquals(expectedMedia.size.toLong(), openedLen)
        val fullRead = ByteArrayOutputStream()
        val buf = ByteArray(7_777)
        while (true) {
            val n = ds1.read(buf, 0, buf.size)
            if (n == C.RESULT_END_OF_INPUT) break
            fullRead.write(buf, 0, n)
        }
        ds1.close()
        assertArrayEquals(expectedMedia, fullRead.toByteArray())

        // 2) Random-access seek crossing block 0 -> block 1 -> block 2 (simulating Matroska SeekHead & Cues)
        val seekPos = 32_700L
        val seekLen = 33_500
        val ds2 = factory.createDataSource()
        assertEquals(seekLen.toLong(), ds2.open(DataSpec(Uri.parse(taggedUrl), seekPos, seekLen.toLong())))
        val sliceOut = ByteArrayOutputStream()
        while (true) {
            val n = ds2.read(buf, 0, buf.size)
            if (n == C.RESULT_END_OF_INPUT) break
            sliceOut.write(buf, 0, n)
        }
        ds2.close()
        assertArrayEquals(expectedMedia.copyOfRange(seekPos.toInt(), seekPos.toInt() + seekLen), sliceOut.toByteArray())
    }

    @Test
    fun `FrostMedia respects sniffed MP4 vs MKV container on 4k-Hub progressive URLs`() {
        val mp4OnPixel = FrostSource(
            provider = FrostProvider.OG,
            identity = "4khub_mp4",
            url = "https://pixeldrain.dev/api/file/AbCdEf",
            format = VodFormat.MP4,
            quality = "4K (2160p) · 14.2 GB · Pixel · MP4",
            language = "Hindi / Multi",
            hevc = true,
            headers = emptyMap(),
            subtitles = emptyList(),
            scraperName = "4k-Hub"
        )
        val mkvOnTbox = FrostSource(
            provider = FrostProvider.OG,
            identity = "4khub_mkv",
            url = "https://ddl2.cloudserver.workers.dev/file.mkv.zip#tbox=d32k&off=303&usize=30098405947",
            format = VodFormat.MP4,
            quality = "4K (2160p) · 28.03 GB · TBOX Cloud · MKV",
            language = "Hindi / Multi",
            hevc = true,
            headers = emptyMap(),
            subtitles = emptyList(),
            scraperName = "4k-Hub"
        )
        assertFalse(FrostMedia.isMatroskaSource(mp4OnPixel))
        assertEquals(MimeTypes.VIDEO_MP4, FrostMedia.item(mp4OnPixel).localConfiguration!!.mimeType)
        assertTrue(FrostMedia.isMatroskaSource(mkvOnTbox))
        assertEquals(MimeTypes.VIDEO_MATROSKA, FrostMedia.item(mkvOnTbox).localConfiguration!!.mimeType)
    }
}
