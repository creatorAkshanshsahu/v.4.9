package com.aktv.app

import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.MediaType.Companion.toMediaType
import org.junit.Assert.*
import org.junit.Test

class VodSourceVerificationTest {
    @Test fun `VidLink DASH playlist parses VodFormat_DASH and preserves Edge-Cache-Cookie`() {
        val rawJson = """
            {
              "sourceId": "mwVault",
              "stream": {
                "type": "dash",
                "deliveryType": "dash",
                "playlist": "https://sbcdn7.hakunaymatata.com/dash/12345/index_web.mpd",
                "playlistHeaders": { "Cookie": "Edge-Cache-Cookie=abc123" },
                "captions": []
              }
            }
        """.trimIndent()
        val list = VidLinkClient.parseResponse(rawJson)
        assertTrue(list.isNotEmpty())
        val dash = list.first()
        assertEquals(VodFormat.DASH, dash.format)
        assertEquals("https://sbcdn7.hakunaymatata.com/dash/12345/index_web.mpd", dash.url)
        assertEquals("Edge-Cache-Cookie=abc123", dash.headers.entries.firstOrNull { it.key.equals("Cookie", true) }?.value)
        assertEquals(dash.url, dash.credentialOrigin)
    }

    @Test fun `FrostHttp unwraps fake 64-byte PNG prefix ahead of MPEG-TS sync packets`() {
        val fakePng = ByteArray(64)
        fakePng[0] = 0x89.toByte(); fakePng[1] = 0x50; fakePng[2] = 0x4E; fakePng[3] = 0x47
        val tsPayload = ByteArray(400)
        tsPayload[0] = 0x47; tsPayload[1] = 0x40; tsPayload[188] = 0x47; tsPayload[376] = 0x47
        val combined = fakePng + tsPayload

        val resp = Response.Builder()
            .request(Request.Builder().url("https://cdn.example.com/seg1.png").build())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .header("Content-Type", "image/png")
            .body(combined.toResponseBody("image/png".toMediaType()))
            .build()

        val unwrapped = FrostHttp.unwrapFakePngTsSegment(resp)
        assertEquals("video/mp2t", unwrapped.header("Content-Type"))
        val out = unwrapped.body!!.bytes()
        assertEquals(0x47.toByte(), out[0])
        assertEquals(0x40.toByte(), out[1])
        assertEquals(0x47.toByte(), out[188])
        assertEquals(tsPayload.size, out.size)
    }

    @Test fun `FrostPreflight accepts DASH MPD and rejects HTML responses`() {
        assertEquals(
            FrostPreflight.Verdict.ALIVE,
            FrostPreflight.verdict(200, VodFormat.DASH, "<?xml version=\"1.0\"?><MPD type=\"static\"></MPD>", "application/dash+xml")
        )
        assertEquals(
            FrostPreflight.Verdict.DEAD,
            FrostPreflight.verdict(200, VodFormat.DASH, "<html><body>Blocked</body></html>", "text/html")
        )
    }
}
