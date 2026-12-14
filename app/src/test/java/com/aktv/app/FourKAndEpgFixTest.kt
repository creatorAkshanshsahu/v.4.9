package com.aktv.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class FourKAndEpgFixTest {
    @Test fun `TmdbMeta extracts imdb_id and title from TMDB external_ids response`() {
        val json = """
            {
              "id": 911430,
              "title": "F1",
              "release_date": "2025-06-25",
              "external_ids": { "imdb_id": "tt16311594" }
            }
        """.trimIndent()
        val meta = TmdbMeta.parseJson(isSeries = false, body = json)
        assertNotNull(meta)
        assertEquals("F1", meta?.name)
        assertEquals("2025", meta?.year)
        assertEquals("tt16311594", meta?.imdbId)
    }

    @Test fun `VidLink movieBoxVariants puts referer-less native UA variant first`() {
        val raw = FrostSource(
            provider = FrostProvider.OG,
            identity = "mahalala_0_1",
            url = "https://bcdn6.hakunaymatata.com/resource/2160p/f1.mp4",
            format = VodFormat.MP4,
            quality = "2160p · [NX]",
            language = "Original Audio",
            hevc = true,
            headers = mapOf("User-Agent" to VidLinkClient.MOVIEBOX_USER_AGENT),
            subtitles = emptyList(),
            scraperName = "Mahalala - [Multi-Lang]"
        )
        val variants = VidLinkClient.movieBoxVariants(raw)
        assertTrue(variants.isNotEmpty())
        assertTrue(variants.first().identity.endsWith(":mb-noref"))
        assertEquals(VidLinkClient.MOVIEBOX_USER_AGENT, variants.first().headers["User-Agent"])
        assertFalse(variants.first().headers.keys.any { it.equals("referer", true) || it.equals("origin", true) })
    }

    @Test fun `ExternalEpg normalize strips channel number and 4k starshare tags`() {
        assertEquals("cn", ExternalEpg.normalize("33 · CN HD + (4K)"))
        assertEquals("sonysab", ExternalEpg.normalize("StarShare | Sony SAB FHD [4K]"))
        assertEquals("starsports1hindi", ExternalEpg.normalize("4K · Star Sports 1 Hindi HD"))
    }
}
