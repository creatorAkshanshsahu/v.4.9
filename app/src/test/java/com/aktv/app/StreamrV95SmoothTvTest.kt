package com.aktv.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamrV95SmoothTvTest {

    @Test
    fun fourKHubMediaProbeAndExpiredSignatureDetection() {
        val ebml = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte(), 0x93.toByte(), 0x42)
        assertTrue(FourKHubClient.looksLikeMedia(206, "video/x-matroska", ebml))
        assertTrue(FourKHubClient.looksLikeMedia(206, "application/octet-stream", ebml))
        assertFalse(FourKHubClient.looksLikeMedia(403, "text/html", "quota exceeded".toByteArray()))
        assertFalse(FourKHubClient.looksLikeMedia(500, "text/plain", ByteArray(0)))
        assertFalse(FourKHubClient.looksLikeMedia(200, "text/html; charset=utf-8", "<html>error</html>".toByteArray()))

        // Suspended R2 bucket & pixel worker relay are always rejected
        assertTrue(FourKHubClient.isExpiredSignedUrl("https://e3e6566c13b3d740733c1c229e6b3683.r2.cloudflarestorage.com/movie.mkv"))
        assertTrue(FourKHubClient.isExpiredSignedUrl("https://pixel.rohitkiskk.workers.dev/?id=abc123"))

        // Expired AWS SigV4 / R2 presigned URL vs active one
        val nowSec = 1_797_427_000L // 2026-12-16T13:16:40Z
        assertTrue(
            FourKHubClient.isExpiredSignedUrl(
                "https://pub-good.r2.cloudflarestorage.com/f1.mkv?X-Amz-Date=20261214T000000Z&X-Amz-Expires=3600",
                nowEpochSec = nowSec
            )
        )
        assertFalse(
            FourKHubClient.isExpiredSignedUrl(
                "https://pub-good.r2.cloudflarestorage.com/f1.mkv?X-Amz-Date=20261216T130000Z&X-Amz-Expires=14400",
                nowEpochSec = nowSec
            )
        )
    }

    @Test
    fun matroskaMimeDetectionAndVidLinkHoneypotFiltering() {
        val extensionlessMkv = FrostSource(
            provider = FrostProvider.OG,
            identity = "hub_1",
            url = "https://steep-butterfly-1810.jarog56524.workers.dev/cd43053466abcd",
            format = VodFormat.MP4,
            quality = "4K · 28.03 GB · MKV",
            language = "Hindi / Multi",
            hevc = true,
            headers = emptyMap(),
            subtitles = emptyList(),
            credentialOrigin = "https://4khdhub.fans/",
            scraperName = "4k-Hub"
        )
        assertTrue(FrostMedia.isMatroskaSource(extensionlessMkv))

        val normalMp4 = FrostSource(
            provider = FrostProvider.OG,
            identity = "nx_1",
            url = "https://bcdn6.hakunaymatata.com/resource/h265/movie.mp4",
            format = VodFormat.MP4,
            quality = "2160p",
            language = "Hindi",
            hevc = true,
            headers = emptyMap(),
            subtitles = emptyList(),
            credentialOrigin = "https://nxsha.space",
            scraperName = "Mahalala - [Multi-Lang]"
        )
        assertFalse(FrostMedia.isMatroskaSource(normalMp4))

        // VidLink honeypot `.cms` payload must return empty so resolve() falls back to enc-dec.app
        val honeypotJson = """
            {"sourceId":"mwVault","stream":{"type":"file","qualities":{"1080":{"url":"https://www.fzmovies.cms/movie-F1.mp4"}}}}
        """.trimIndent()
        assertTrue(VidLinkClient.parseResponse(honeypotJson).isEmpty())

        // VidLink valid DASH MPD marks hevc = true for TV HEVC profile headroom
        val dashJson = """
            {"sourceId":"mwVault","stream":{"type":"dash","deliveryType":"dash","playlist":"https://sbcdn7.hakunaymatata.com/low/480p/index.mpd","playlistHeaders":{"Cookie":"Edge-Cache-Cookie=abc"}}}
        """.trimIndent()
        val parsedDash = VidLinkClient.parseResponse(dashJson)
        assertEquals(1, parsedDash.size)
        assertEquals(VodFormat.DASH, parsedDash[0].format)
        assertEquals(true, parsedDash[0].hevc)
    }
}
