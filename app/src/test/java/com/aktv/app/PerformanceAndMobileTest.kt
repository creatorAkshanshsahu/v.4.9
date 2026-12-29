package com.aktv.app

import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class PerformanceAndMobileTest {

    @Test
    fun `CatalogDns and GoogleDohDns resolve image_tmdb_org via DoH for fast poster loading`() {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setBody(
                    """{"Status":0,"Answer":[{"name":"image.tmdb.org.","type":1,"TTL":120,"data":"198.51.100.77"}]}"""
                )
            )
            val doh = GoogleDohDns(OkHttpClient.Builder().build(), server.url("/resolve"))
            val sysAddr = InetAddress.getByAddress(byteArrayOf(203.toByte(), 0, 113, 42))
            val system = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(sysAddr)
            }
            val catalogDns = CatalogDns(system, doh)

            val resolved = catalogDns.lookup(CatalogDns.TMDB_IMAGE_HOST)
            assertEquals("198.51.100.77", resolved.first().hostAddress)
            assertEquals(2, resolved.size)
            val req = server.takeRequest()
            assertEquals("image.tmdb.org", req.requestUrl?.queryParameter("name"))
        }
    }

    @Test
    fun `CatalogDns resolves gikotv workers_dev via DoH and places IPv4 ahead of dead IPv6 routes`() {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setBody(
                    """{"Status":0,"Answer":[{"name":"gikotv.amitbala1993.workers.dev.","type":1,"TTL":120,"data":"172.67.185.151"}]}"""
                )
            )
            val doh = GoogleDohDns(OkHttpClient.Builder().build(), server.url("/resolve"))
            val deadV6 = InetAddress.getByName("2606:4700:3031::6815:1343")
            val liveV4 = InetAddress.getByAddress(byteArrayOf(104.toByte(), 21, 19, 67))
            val system = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(deadV6, liveV4)
            }
            val catalogDns = CatalogDns(system, doh)

            val gikoResolved = catalogDns.lookup(JjtvResolver.SITE.removePrefix("https://"))
            assertEquals("172.67.185.151", gikoResolved[0].hostAddress)
            assertEquals("104.21.19.67", gikoResolved[1].hostAddress)

            // Non-DoH hosts (like jiotvpllive.cdn.jio.com) still get IPv4 prioritized over IPv6
            val cdnResolved = catalogDns.lookup("jiotvpllive.cdn.jio.com")
            assertEquals("104.21.19.67", cdnResolved[0].hostAddress)
        }
    }

    @Test
    fun `JjtvResolver seedCatalog skips 577KB re-download and resolves gikotv ClearKey stream immediately`() {
        val sampleJstr = """[
            {
                "id": "167",
                "name": "Zee TV HD",
                "category": "Entertainment",
                "url": "https://jiotvpllive.cdn.jio.com/bpk-tv/ZeeTVHD_BTS/WDVLive/index.mpd?__hdnea__=old",
                "keys": [{"keyId": "${"a".repeat(32)}", "key": "${"b".repeat(32)}"}]
            }
        ]"""
        var jstrHits = 0
        var cookieHits = 0
        val transport = TgTransport { url, _ ->
            when {
                url.contains("jstr4web.json") -> {
                    jstrHits++
                    TgResponse(200, sampleJstr.toByteArray())
                }
                url.contains("cookie2.json") -> {
                    cookieHits++
                    val body = """{"successful_results":[{"channel_id":"167","final_url":"https://jiotvpllive.cdn.jio.com/bpk-tv/ZeeTVHD_BTS/WDVLive/index.mpd?__hdnea__=st=1~exp=9999999999~hmac=live167"}]}"""
                    TgResponse(200, body.toByteArray())
                }
                else -> throw AssertionError("Unexpected URL $url")
            }
        }
        val resolver = JjtvResolver(transport)
        resolver.seedCatalog(sampleJstr)
        val streams = resolver.resolve("167")
        assertTrue(streams.isNotEmpty())
        assertEquals(0, jstrHits)
        assertEquals(1, cookieHits)
        assertTrue(streams.first().cookie.contains("hmac=live167"))
    }

    @Test
    fun `VodIoPool mapParallel executes three nested levels without deadlocking`() {
        val outer = (1..6).toList()
        val sum = VodIoPool.mapParallel(outer, timeoutMs = 4_000L, maxConcurrency = 4) { i ->
            val mid = VodIoPool.mapParallel(listOf(1, 2, 3), timeoutMs = 3_000L, maxConcurrency = 3) { j ->
                val leaf = VodIoPool.mapParallel(listOf(10, 20), timeoutMs = 2_000L, maxConcurrency = 2) { k ->
                    i * j + k
                }
                leaf.filterNotNull().sum()
            }
            mid.filterNotNull().sum()
        }.filterNotNull().sum()

        // For each i: sum_{j=1..3} ((i*j + 10) + (i*j + 20)) = sum_{j=1..3} (2*i*j + 30) = 12*i + 90
        // Sum over i=1..6: 12 * 21 + 540 = 252 + 540 = 792
        assertEquals(792, sum)
    }

    @Test
    fun `StreamrApp fast image URL helpers downsize oversized TMDB assets`() {
        assertEquals(
            "https://image.tmdb.org/t/p/w500/abc.jpg",
            StreamrApp.fastLandscapeCardUrl("https://image.tmdb.org/t/p/w1280/abc.jpg")
        )
        assertEquals(
            "https://image.tmdb.org/t/p/w185/poster.jpg",
            StreamrApp.fastPosterUrl("https://image.tmdb.org/t/p/w342/poster.jpg", constrained = true)
        )
        assertEquals(
            "https://image.tmdb.org/t/p/w342/poster.jpg",
            StreamrApp.fastPosterUrl("https://image.tmdb.org/t/p/w342/poster.jpg", constrained = false)
        )
    }

    @Test
    @Config(qualifiers = "w390dp-h844dp-port-xhdpi")
    fun `MainActivity binds mobile chrome or TV chrome cleanly without crash`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        try {
            val activity = controller.get()
            val phoneNav = activity.findViewById<LinearLayout>(R.id.phoneNav)
            assertNotNull(phoneNav)
            val labels = (0 until phoneNav.childCount)
                .mapNotNull { (phoneNav.getChildAt(it) as? TextView)?.text?.toString() }
            assertTrue("Sony & Sports must be in phoneNav ($labels)", "Sony & Sports" in labels)
            assertTrue("ZEE5 must be in phoneNav ($labels)", "ZEE5" in labels)
            assertTrue("My List must be in phoneNav ($labels)", "My List" in labels)

            val mobileInput = activity.findViewById<EditText>(R.id.mobileSearchInput)
            assertNotNull(mobileInput)
            val bottomNav = activity.findViewById<LinearLayout>(R.id.mobileBottomNav)
            assertNotNull(bottomNav)
            if (BuildConfig.MOBILE) {
                assertEquals(View.VISIBLE, bottomNav.visibility)
                assertEquals(5, bottomNav.childCount)
            } else {
                assertEquals(View.GONE, bottomNav.visibility)
            }
        } finally {
            controller.destroy()
        }
    }
}
