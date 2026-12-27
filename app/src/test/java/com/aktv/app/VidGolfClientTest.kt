package com.aktv.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VidGolfClientTest {
    @Test
    fun `parseJson extracts 4K HLS stream subtitles and required VidGolf headers`() {
        val json = """
            {
              "stream": {
                "hls": "https://media.punkflix.net/movie/911430/master.m3u8",
                "width": 3840,
                "codec": "hevc"
              },
              "subtitles": [
                { "url": "https://media.punkflix.net/subs/en.vtt", "language": "en", "title": "English" },
                { "url": "https://media.punkflix.net/subs/hi.srt", "language": "hi", "title": "Hindi" }
              ]
            }
        """.trimIndent()
        val sources = VidGolfClient.parseJson(json, FrostTitle(911430, "movie"))
        assertEquals(1, sources.size)
        val src = sources.single()
        assertEquals("VidGolf", src.scraperName)
        assertEquals(VodFormat.HLS, src.format)
        assertEquals("4K (2160p)", src.quality)
        assertTrue(src.hevc == true)
        assertEquals(VidGolfClient.ORIGIN, src.headers["Origin"])
        assertEquals("${VidGolfClient.ORIGIN}/", src.headers["Referer"])
        assertEquals(2, src.subtitles.size)
        assertEquals(androidx.media3.common.MimeTypes.TEXT_VTT, src.subtitles[0].mime)
        assertEquals(androidx.media3.common.MimeTypes.APPLICATION_SUBRIP, src.subtitles[1].mime)
    }

    @Test
    fun `parseJson reads top-level quality object and Hindi multi-audio tracks from punkflix schema`() {
        val json = """
            {
              "quality": {
                "resolution": "3840x1608",
                "video_codec": "h264",
                "hdr": "HDR"
              },
              "audio": [
                { "codec": "aac", "language": "hin", "title": "Dolby Digital Plus 5.1" },
                { "codec": "aac", "language": "eng", "title": "Dolby TrueHD/Atmos" }
              ],
              "stream": {
                "hls": "https://media.punkflix.net/s/abc/index.m3u8"
              }
            }
        """.trimIndent()
        val src = VidGolfClient.parseJson(json, FrostTitle(533535, "movie")).single()
        assertEquals("4K (2160p) · HDR", src.quality)
        assertEquals("Hindi / Multi", src.language)
        assertTrue(src.hevc == false)
    }

    @Test
    fun `remux fallback parses cleanly and image playlist check preserves EXT-X-MAP jpg streams`() {
        val remuxJson = """
            {
              "stream": { "remux": "https://media.punkflix.net/s/xyz/index.m3u8", "width": 1920 }
            }
        """.trimIndent()
        val remuxSources = VidGolfClient.parseJson(remuxJson, FrostTitle(101352, "tv", 1, 1))
        assertEquals(1, remuxSources.size)
        assertEquals("1080p", remuxSources.single().quality)
        assertTrue(remuxSources.single().headers.containsKey("Accept-Language"))

        val fmp4DisguisedAsJpg = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MAP:URI="init.jpg"
            #EXTINF:6.0,
            seg_0001.jpg
            #EXTINF:6.0,
            seg_0002.jpg
        """.trimIndent()
        org.junit.Assert.assertFalse(VodPreflight.isImagePlaylist(fmp4DisguisedAsJpg))

        val spriteSheet = """
            #EXTM3U
            #EXTINF:10.0,
            thumb_001.jpg
            #EXTINF:10.0,
            thumb_002.jpg
        """.trimIndent()
        assertTrue(VodPreflight.isImagePlaylist(spriteSheet))
    }

    @Test
    fun `parseJson recognizes Avatar Fire and Ash 3840x2076 widescreen resolution as 4K`() {
        val avatarJson = """
            {
              "quality": { "resolution": "3840x2076", "video_codec": "h264", "hdr": "SDR" },
              "audio": [
                { "codec": "aac", "language": "hin" },
                { "codec": "aac", "language": "eng" }
              ],
              "stream": { "hls": "https://media.punkflix.net/s/avatar/index.m3u8" }
            }
        """.trimIndent()
        val src = VidGolfClient.parseJson(avatarJson, FrostTitle(83533, "movie")).single()
        assertEquals("4K (2160p)", src.quality)
        assertEquals("Hindi / Multi", src.language)
    }

    @Test
    fun `unwrapFakePngTsSegment normalizes VidGold jpg fMP4 init and media segments regardless of Content-Type`() {
        val fmp4Bytes = byteArrayOf(
            0x00, 0x00, 0x00, 0x18,
            'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
            'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), '5'.code.toByte(),
            0, 0, 0, 1
        )
        for (decoyMime in listOf("image/jpeg", "application/octet-stream")) {
            val req = okhttp3.Request.Builder().url("https://media.punkflix.net/s/abc/init.jpg").build()
            val resp = okhttp3.Response.Builder()
                .request(req)
                .protocol(okhttp3.Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Content-Type", decoyMime)
                .body(okhttp3.ResponseBody.create(null, fmp4Bytes))
                .build()
            val unwrapped = FrostHttp.unwrapFakePngTsSegment(resp)
            assertEquals("video/mp4", unwrapped.header("Content-Type"))
            assertEquals(fmp4Bytes.size, unwrapped.body!!.bytes().size)
        }
    }
}
