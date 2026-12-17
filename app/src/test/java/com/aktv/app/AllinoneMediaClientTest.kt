package com.aktv.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AllinoneMediaClientTest {

    @Test
    fun `parseSonyJson builds direct and sliv-proxy HLS candidates with suniliv CORS headers`() {
        val raw = """
            [
              {
                "id": "set_hd",
                "name": "Sony SET HD",
                "category": "Entertainment",
                "logo": "https://example.com/set.png",
                "url": "https://mini.allinonereborn.site/sony-new/playlists/Sony_HD.m3u8"
              }
            ]
        """.trimIndent()

        val entries = AllinoneMediaClient.parseSonyJson(raw)
        assertEquals(1, entries.size)
        val entry = entries.single()
        assertEquals("sony_set_hd", entry.id)
        assertFalse(entry.isLiveEvent)
        assertEquals(2, entry.streams.size)

        val direct = entry.streams[0]
        val proxy = entry.streams[1]
        assertEquals("hls", direct.type)
        assertEquals("https://mini.allinonereborn.site/sony-new/playlists/Sony_HD.m3u8", direct.url)
        assertEquals("https://suniliv.pages.dev", direct.requestOrigin)
        assertFalse(direct.omitOrigin)
        assertFalse(direct.omitReferrer)

        // Verify StreamRequestPolicy emits the exact Origin + Referer required by mini.allinonereborn.site & sliv-proxy
        val directReq = StreamRequestPolicy(direct).request(direct.url)
        assertEquals("https://suniliv.pages.dev", directReq.headers["Origin"])
        assertEquals("https://suniliv.pages.dev/", directReq.headers["Referer"])

        assertTrue(proxy.url.startsWith("https://sliv-proxy.pages.dev/stream_proxy.php?url="))
        val proxyReq = StreamRequestPolicy(proxy).request(proxy.url)
        assertEquals("https://suniliv.pages.dev", proxyReq.headers["Origin"])
        assertEquals("https://suniliv.pages.dev/", proxyReq.headers["Referer"])
    }

    @Test
    fun `parseSportsJson prioritizes LIVE over UPCOMING excludes ENDED and wires ClearKey DRM`() {
        val kidHex = "11223344556677889900aabbccddeeff"
        val keyHex = "ffeeddccbbaa00998877665544332211"
        val raw = """
            {
              "matches": [
                {
                  "status": "ENDED",
                  "Category": "Football",
                  "event_name": "La Liga",
                  "eventInfo": { "teamA": "Real Madrid", "teamB": "Getafe" },
                  "streams": [
                    { "channel_name": "LALIGA TV", "stream_url": "https://cdn.example.com/ended.m3u8" }
                  ]
                },
                {
                  "status": "UPCOMING",
                  "Category": "Football",
                  "event_name": "Premier League",
                  "eventInfo": {
                    "teamA": "Arsenal",
                    "teamB": "Chelsea",
                    "startTime": "20:00 IST"
                  },
                  "streams": [
                    { "channel_name": "TNT SPORTS FHD", "stream_url": "https://cdn.example.com/tnt.mpd", "kid": "$kidHex", "key": "$keyHex" }
                  ]
                },
                {
                  "status": "LIVE",
                  "Category": "Cricket",
                  "event_name": "Border-Gavaskar Trophy",
                  "eventInfo": {
                    "teamA": "India",
                    "teamB": "Australia",
                    "event_logo": "https://cdn.example.com/bgt.png"
                  },
                  "streams": [
                    { "channel_name": "WILLOW FHD", "stream_url": "https://cdn.example.com/willow.mpd", "kid": "$kidHex", "key": "$keyHex" },
                    { "channel_name": "FANCODE FHD", "stream_url": "https://cdn.example.com/fancode.m3u8" }
                  ]
                }
              ]
            }
        """.trimIndent()

        val entries = AllinoneMediaClient.parseSportsJson(raw)
        // ENDED match excluded because LIVE & UPCOMING matches exist
        assertEquals(2, entries.size)

        val live = entries[0]
        assertTrue(live.isLiveEvent)
        assertEquals("LIVE · India vs Australia", live.name)
        assertEquals("Live Sports · Cricket", live.category)
        assertEquals(2, live.streams.size)

        val willow = live.streams[0]
        assertEquals("dash", willow.type)
        assertNotNull(willow.drm)
        val licenseBytes = ClearKey.license(requireNotNull(willow.drm))
        assertNotNull(licenseBytes)
        val licenseJson = JSONObject(String(requireNotNull(licenseBytes)))
        assertEquals(1, licenseJson.getJSONArray("keys").length())
        assertTrue(willow.omitOrigin)
        assertTrue(willow.omitReferrer)

        val fancode = live.streams[1]
        assertEquals("hls", fancode.type)

        val upcoming = entries[1]
        assertFalse(upcoming.isLiveEvent)
        assertEquals("Arsenal vs Chelsea (Upcoming)", upcoming.name)
    }
}
