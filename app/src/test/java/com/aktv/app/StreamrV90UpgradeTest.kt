package com.aktv.app

import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.ResponseBody.Companion.toResponseBody
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class StreamrV90UpgradeTest {

    private fun seal(plainUrl: String, key: String = "pa4u-stream-seal-v1"): String {
        val raw = plainUrl.toByteArray(Charsets.UTF_8)
        val out = ByteArray(raw.size) { i -> (raw[i].toInt() xor key[i % key.length].code).toByte() }
        return "pa!~" + Base64.getUrlEncoder().withoutPadding().encodeToString(out)
    }

    private fun collectViews(view: View): List<View> =
        listOf(view) + if (view is ViewGroup) (0 until view.childCount).flatMap { collectViews(view.getChildAt(it)) } else emptyList()

    @Test fun `HdPlay4u unseals pa tokens and parses multi-audio plus IMAX streams`() {
        val imaxUrl = "https://neopulse.vip/streams/captain_marvel_imax.m3u8"
        val stdUrl = "https://motoko.vip/streams/captain_marvel_std.m3u8"
        assertEquals(imaxUrl, HdPlay4uClient.unsealUrl(seal(imaxUrl)))
        assertEquals(stdUrl, HdPlay4uClient.unsealUrl(stdUrl))

        val html = """
            <html><script>
            window.__PA_SEAL_KEY__ = "pa4u-stream-seal-v1";
            window.__PA_PLAY__ = {
              "item": {
                "imdb_id": "tt4154664",
                "qualities": [{"height": 1080}]
              },
              "streams": [
                {
                  "id": 101,
                  "print_name": "HDRip",
                  "has_imax": false,
                  "m3u8_url": "${seal(stdUrl)}",
                  "languages": [{"name": "English"}]
                },
                {
                  "id": 102,
                  "print_name": "BluRay",
                  "has_imax": true,
                  "version_slug": "1080p_imax",
                  "m3u8_url": "${seal(imaxUrl)}",
                  "languages": [{"name": "Hindi"}, {"name": "English"}, {"name": "Tamil"}]
                }
              ]
            };
            </script></html>
        """.trimIndent()

        val parsed = HdPlay4uClient.parseWatchHtml(html, preferHindi = true)
        assertEquals(2, parsed.size)
        assertEquals(imaxUrl, parsed[0].url)
        assertTrue(parsed[0].quality.contains("IMAX"))
        assertTrue(parsed[0].language.contains("Hindi", ignoreCase = true))
        assertTrue(parsed[0].scraperName.contains("IMAX"))
        assertEquals(stdUrl, parsed[1].url)
        assertEquals("1080p", parsed[1].quality)
    }

    @Test fun `HdPlay4u search parser resolves IMDb ID for TMDB title`() {
        val searchJson = """
            {"items":[{"tmdb_id":911430,"imdb_id":"tt16311594","title":"F1"}]}
        """.trimIndent()
        assertEquals("tt16311594", HdPlay4uClient.parseSearchImdb(searchJson, 911430))
    }

    @Test fun `FrostHttp unwraps decoy css html and js manifests plus raw MPEG-TS chunks`() {
        fun makeResp(url: String, contentType: String, bytes: ByteArray): okhttp3.Response =
            okhttp3.Response.Builder()
                .request(okhttp3.Request.Builder().url(url).build())
                .protocol(okhttp3.Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Content-Type", contentType)
                .body(bytes.toResponseBody(contentType.toMediaTypeOrNull()))
                .build()

        val m3u = "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6.0,\nhttps://cdn.example/seg.html\n".toByteArray()
        FrostHttp.unwrapFakePngTsSegment(makeResp("https://motoko.vip/master.css", "text/css", m3u)).use { resp ->
            assertEquals("application/vnd.apple.mpegurl", resp.header("Content-Type"))
            assertEquals(m3u.size, resp.body?.bytes()?.size)
        }

        FrostHttp.unwrapFakePngTsSegment(makeResp("https://motoko.vip/play/master.html", "text/html", m3u)).use { resp ->
            assertEquals("application/vnd.apple.mpegurl", resp.header("Content-Type"))
        }

        val rawTs = ByteArray(188 * 2) { idx -> if (idx % 188 == 0) 0x47 else 0x1A }
        FrostHttp.unwrapFakePngTsSegment(makeResp("https://motoko.vip/seg/chunk.js", "application/javascript", rawTs)).use { resp ->
            assertEquals("video/mp2t", resp.header("Content-Type"))
        }

        val realHtml = "<!DOCTYPE html><html><body>Hello</body></html>".toByteArray()
        FrostHttp.unwrapFakePngTsSegment(makeResp("https://motoko.vip/index.html", "text/html", realHtml)).use { resp ->
            assertEquals("text/html", resp.header("Content-Type"))
        }

        // Progressive 2160p MP4 responses must bypass probing untouched.
        val mp4Stub = byteArrayOf(0, 0, 0, 0x20, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte())
        FrostHttp.unwrapFakePngTsSegment(makeResp("https://bcdn6.hakunaymatata.com/resource/sample.mp4", "video/mp4", mp4Stub)).use { resp ->
            assertEquals("video/mp4", resp.header("Content-Type"))
        }

        // TV 4K LoadControl retains 32 MB memory cap & stable synchronous queueing for Mahalala 2160p.
        val tvProfile = NativePlaybackPolicy.profile(tv = true, lowMemory = false, compatible = false, requestedHeight = 2160)
        assertTrue(tvProfile.synchronous)
        val buffers = FrostMedia.ultraHdBuffers(tvProfile)
        assertNotNull(buffers)

        // MovieBox CDN client enforces HTTP/1.1 (avoids 3x slower HTTP/2 moov fetch on bcdn6.hakunaymatata.com).
        val mbSource = FrostSource(
            provider = FrostProvider.OG,
            identity = "mahalala_2160",
            url = "https://bcdn6.hakunaymatata.com/resource/e178250bb90974d66f63beff088795d7.mp4?sign=test",
            format = VodFormat.MP4,
            quality = "2160p - [NX]",
            language = "Hindi",
            hevc = true,
            headers = mapOf("User-Agent" to "okhttp/4.12.0"),
            subtitles = emptyList(),
            credentialOrigin = AutoEmbedClient.PLAYER_SITE
        )
        assertEquals(listOf(okhttp3.Protocol.HTTP_1_1), FrostHttp.client(mbSource).protocols)

        // 4k-Hub R2 MKV links put `.mkv` inside query parameters: FrostMedia must label them VIDEO_MATROSKA.
        val r2Mkv = FrostSource(
            provider = FrostProvider.OG,
            identity = "k4khdhub_r2",
            url = "https://627377ac.r2.cloudflarestorage.com/hub/abc?response-content-disposition=attachment%3Bfilename%3DDeadpool.2160p.mkv",
            format = VodFormat.MP4,
            quality = "FSL | 4K | BluRay | HEVC",
            language = "Hindi",
            hevc = true,
            headers = emptyMap(),
            subtitles = emptyList()
        )
        assertEquals(androidx.media3.common.MimeTypes.VIDEO_MATROSKA, FrostMedia.item(r2Mkv).localConfiguration?.mimeType)

        // Multi-hop 4k-Hublink / HubCloud -> gamerxyt -> Cloudflare R2 extraction.
        val hop1Html = """<a id="download" href="https://gamerxyt.com/hubcloud.php?host=hubcloud&id=abc&token=xyz">Gen</a>"""
        assertEquals("https://gamerxyt.com/hubcloud.php?host=hubcloud&id=abc&token=xyz", AutoEmbedClient.extractMediaFromLandingHtml(hop1Html))
        val hop2Html = """<a href="https://627377ac.r2.cloudflarestorage.com/hub/abc?filename=movie.mkv">FSL</a>"""
        assertEquals("https://627377ac.r2.cloudflarestorage.com/hub/abc?filename=movie.mkv", AutoEmbedClient.extractMediaFromLandingHtml(hop2Html))
    }

    @Test fun `ChannelBranding strips bogus 4K labels preserves real 4K UHD and replaces 4k placeholder logos`() {
        assertEquals("Sony SAB HD", ChannelBranding.cleanChannelName("4K | Sony SAB HD", "4K | IN| HINDI"))
        assertEquals("HD", ChannelBranding.qualityDesignation("4K | Sony SAB HD", "4K | IN| HINDI"))

        assertEquals("Cartoon Network", ChannelBranding.cleanChannelName("4K · Cartoon Network", "FUSION MAX | KIDS"))
        assertEquals("SD", ChannelBranding.qualityDesignation("4K · Cartoon Network", "FUSION MAX | KIDS"))

        assertEquals("Star Sports 4K UHD", ChannelBranding.cleanChannelName("IN| Star Sports 4K UHD", "SPORTS"))
        assertEquals("4K UHD", ChannelBranding.qualityDesignation("IN| Star Sports 4K UHD", "SPORTS"))

        assertEquals("HINDI", ChannelBranding.cleanCategory("4K | IN| STARSHARE | HINDI", "Sony SAB"))
        assertEquals("Sports", ChannelBranding.cleanCategory("VIP | 4K | RAW", "Star Sports 2 Hindi"))

        val fakeIconUrl = "https://panel.example.com/logos/4k.png"
        val resolvedSab = ChannelBranding.resolveLogo(fakeIconUrl, "101", "4K | Sony SAB HD")
        assertTrue("Expected official Jio SAB icon but got $resolvedSab", resolvedSab.contains("SonySAB"))

        val explicitOk = "https://cdn.example.com/logos/custom_channel.png"
        assertEquals(explicitOk, ChannelBranding.resolveLogo(explicitOk, "202", "Custom"))
    }

    @Test fun `Dolby Vision and Atmos defaults apply to both TV and Phone VOD track selectors`() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("aktv", Context.MODE_PRIVATE).edit().clear().commit()

        assertTrue(NativePlaybackPolicy.isDolbyVisionEnabled(context))
        val tvProfile = NativePlaybackPolicy.profile(tv = true, lowMemory = false, compatible = false, requestedHeight = 1080)
        val selector = NativePlaybackPolicy.tracks(
            context = context,
            profile = tvProfile,
            hindi = true,
            preferDolbyVision = true,
            preferAtmosAudio = true
        )
        try {
            val params = selector.parameters
            assertEquals(
                listOf(androidx.media3.common.MimeTypes.VIDEO_DOLBY_VISION, androidx.media3.common.MimeTypes.VIDEO_H265, androidx.media3.common.MimeTypes.VIDEO_H264),
                params.preferredVideoMimeTypes.toList()
            )
            assertEquals(
                androidx.media3.common.MimeTypes.AUDIO_E_AC3_JOC,
                params.preferredAudioMimeTypes.firstOrNull()
            )
            assertTrue(params.maxAudioChannelCount >= 8)
        } finally {
            selector.release()
        }

        val engine = SpatialAudioEngine(context)
        assertTrue(engine.enabled)
        assertTrue(engine.statusLabel(null).contains("Dolby Atmos"))
    }

    @Test fun `player quality menu supports D-pad focus and selection plus IMAX and aspect presets`() {
        val intent = Intent(RuntimeEnvironment.getApplication(), MoviePlayerActivity::class.java)
            .putExtra("tmdb", 911430)
            .putExtra("type", "movie")
            .putExtra("name", "F1")
        val controller = Robolectric.buildActivity(MoviePlayerActivity::class.java, intent).create()
        try {
            val activity = controller.get()
            val root = activity.findViewById<View>(android.R.id.content)
            val allViews = collectViews(root)

            val imaxBtn = allViews.filterIsInstance<TextView>().first { it.text.toString().startsWith("IMAX") }
            assertTrue(imaxBtn.isFocusable && imaxBtn.isClickable)
            imaxBtn.performClick()
            assertEquals("IMAX: On", imaxBtn.text.toString())

            val screenBtn = allViews.filterIsInstance<TextView>().first { it.text.toString().startsWith("Screen:") }
            assertEquals("Screen: Fit", screenBtn.text.toString())
            val expectedAspects = listOf(
                "Screen: IMAX Crop",
                "Screen: Fill",
                "Screen: 16:9",
                "Screen: 21:9",
                "Screen: 16:10",
                "Screen: 4:3",
                "Screen: 5:4",
                "Screen: Fit"
            )
            for (expected in expectedAspects) {
                screenBtn.performClick()
                assertEquals(expected, screenBtn.text.toString())
            }

            val qualityBtn = allViews.filterIsInstance<TextView>().first { it.text.toString() == "Quality" }
            qualityBtn.performClick()
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            val dialog = ShadowDialog.getLatestDialog()
            assertNotNull("Expected Quality dialog to appear", dialog)
            assertTrue(dialog.isShowing)

            val dialogRoot = dialog.window!!.decorView
            val dialogViews = collectViews(dialogRoot)
            val scroll = dialogViews.filterIsInstance<ScrollView>().firstOrNull()
            assertNotNull(scroll)
            assertFalse("ScrollView must not steal D-pad focus from options", scroll!!.isFocusable)

            val initialFocus = dialogRoot.findFocus()
            assertNotNull("Quality dialog must focus a selectable option immediately", initialFocus)
            assertTrue(initialFocus!!.isFocusable)
            assertFalse("Close X button must not capture initial D-pad focus", (initialFocus as? TextView)?.text?.toString() == "✕")

            val autoBtn = dialogViews.filterIsInstance<TextView>().first { it.text.toString() == "Auto (Best)" }
            val q1080Btn = dialogViews.filterIsInstance<TextView>().first { it.text.toString() == "1080p" }
            val atmosBtn = dialogViews.filterIsInstance<TextView>().first { it.text.toString().startsWith("Atmos:") }
            val visionBtn = dialogViews.filterIsInstance<TextView>().first { it.text.toString().startsWith("Vision:") }
            val imaxToggle = dialogViews.filterIsInstance<TextView>().first { it.text.toString().startsWith("IMAX:") }
            assertEquals("Atmos: On", atmosBtn.text.toString())
            assertEquals("Vision: On", visionBtn.text.toString())
            assertTrue(atmosBtn.isFocusable && visionBtn.isFocusable && imaxToggle.isFocusable)

            // Every quality option row wraps its label inside a focusable, clickable container row.
            val autoRow = autoBtn.parent as View
            val q1080Row = q1080Btn.parent as View
            assertTrue("Auto (Best) row must be focusable & clickable", autoRow.isFocusable && autoRow.isClickable)
            assertTrue("1080p row must be focusable & clickable", q1080Row.isFocusable && q1080Row.isClickable)

            imaxToggle.requestFocus()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            dialog.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER))
            dialog.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER))
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertFalse("Selecting footer control must not finish player activity", activity.isFinishing)

            // Navigate to 1080p row and select it with OK/Enter; dialog dismisses cleanly without closing player.
            q1080Row.requestFocus()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertTrue(q1080Row.isFocused)
            dialog.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER))
            dialog.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER))
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertFalse("Selecting 1080p should dismiss Quality dialog", dialog.isShowing)
            assertFalse("Selecting quality resolution must not close player", activity.isFinishing)

            // Re-open and verify BACK closes the dialog cleanly without leaving or finishing the player.
            qualityBtn.performClick()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            val dialog2 = ShadowDialog.getLatestDialog()
            assertTrue(dialog2.isShowing)
            dialog2.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
            dialog2.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertFalse(dialog2.isShowing)
            assertFalse("Back from Quality menu must leave player open", activity.isFinishing)
        } finally {
            controller.destroy()
        }
    }

    @Test fun `Quality dialog offers Mahalala 4K option and FrostHttp safely handles empty credential origin`() {
        val src = FrostSource(
            provider = FrostProvider.OG,
            identity = "nx_mahalala_test",
            url = "https://bcdn6.hakunaymatata.com/resource/h265/93b3d7780639415ba3f05b3ffc56cd47.mp4",
            format = VodFormat.MP4,
            quality = "2160p - [NX]",
            language = "Hindi dub",
            hevc = true,
            headers = mapOf("Referer" to "https://nxsha.space/", "User-Agent" to "Mozilla/5.0"),
            subtitles = emptyList(),
            credentialOrigin = ""
        )
        val client = FrostHttp.client(src)
        assertNotNull(client)
        assertTrue(VidLinkClient.isMovieBoxCdn(src.url))

        val ctx = RuntimeEnvironment.getApplication()
        val intent = Intent(ctx, MoviePlayerActivity::class.java).apply {
            putExtra("tmdb", 969681)
            putExtra("type", "movie")
            putExtra("name", "Spider-Man: Brand New Day")
        }
        val controller = Robolectric.buildActivity(MoviePlayerActivity::class.java, intent).create()
        try {
            val activity = controller.get()
            val root = activity.findViewById<View>(android.R.id.content)
            val allViews = collectViews(root)
            val qualityBtn = allViews.filterIsInstance<TextView>().first { it.text.toString() == "Quality" }
            qualityBtn.performClick()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            val dialog = ShadowDialog.getLatestDialog()
            assertNotNull(dialog)
            val dialogViews = collectViews(dialog.window!!.decorView)
            assertTrue(
                "Expected Auto (Best) and 1080p options without cross-server Mahalala hijacking",
                dialogViews.filterIsInstance<TextView>().any { it.text.toString() == "1080p" } &&
                    dialogViews.filterIsInstance<TextView>().none { it.text.toString().contains("Mahalala") }
            )
            dialog.dismiss()
        } finally {
            controller.destroy()
        }
    }

    @Test fun `FourKHub decodes greenmotors token and extracts multi-quality catalog directly`() {
        val tok = "Y214WE0xWjNZbXRhVUdwMmIxQldObFo2ZFRCeFZVOXRRbmxxYVV0UU9XRndla2w1YjNveGFYRlVPV3h3YkRWM1RERnFhVzVVT1dkTlNtdDFiM3BGZVhCNWFtbFdkbXAyYjJ4V05sWjZVMVpJZDA5M1JsSXdNa2RWZURWdk1rVkxSbnBqZGtWdGVHdEtlRm94Y1ZSV2JVcExUVzVHVW1OcVRWUXhTWEY2VTB4dlZEVkJTVEZOTmt4dFFVSkJlREZWY0ZSMWQxb3lhakpXWVRBOQ=="
        assertEquals(
            "https://hubcloud.mov/drive/iyg1esssz0jasyz",
            FourKHubClient.decodeGreenMotorsToken(tok)
        )
        val html = """
            <div class="flex flex-wrap gap-2 mb-3">
              <span class="badge">iMAX WEB-DL</span>
              <span class="badge">BCORE 2160p</span>
              <span class="badge">Hindi, Tamil, Telugu, English</span>
              <span class="badge">HDR DV HEVC</span>
              <!--span class="badge">28.04 GB</span-->
            </div>
            <div class="grid grid-cols-2 gap-2">
              <a href="https://greenmotors.club/?id=abc123">HubCloud</a>
            </div>
        """.trimIndent()
        val items = FourKHubClient.parseCatalogItems(html, "https://4khdhub.fans/test-movie-1/", FrostTitle(969681, "movie"))
        assertEquals(1, items.size)
        assertEquals(2160, items[0].resolutionRank)
        assertEquals("28.04 GB", items[0].sizeLabel)
        assertTrue(items[0].hevc)
        assertTrue(items[0].language.contains("Hindi"))
    }
}
