package com.aktv.app

import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/** The same transport is used by Media3 and JVM redirect/header integration tests. */
internal object StreamHttp {
    /** Fetch taints Origin after a cross-origin redirect, but only for that individual request.
     * The next direct media request starts with a clean origin again, even on the same connection.
     */
    private class BrowserRedirectContext(var previous: String) {
        var tainted = false
        fun visit(url: String) {
            val origin = StreamRequestPolicy.originOf(url)
            if (origin != previous) tainted = true
            previous = origin
        }
    }
    private val pool = okhttp3.ConnectionPool(8, 2, TimeUnit.MINUTES)
    private val base = OkHttpClient.Builder()
        .dns(CatalogDns(fallbackDns = GoogleDohDns()))
        .connectionPool(pool)
        .connectTimeout(5, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .followRedirects(true).followSslRedirects(true)
        .build()

    fun client(stream: TgStream): OkHttpClient {
        val policy = StreamRequestPolicy(stream)
        val browserRequests = stream.omitReferrer || (stream.requestOrigin == TgResolver.SITE &&
            stream.headers.keys.none { it.equals("Origin", true) || it.equals("User-Agent", true) })
        // A client per playback session shares connections/dispatcher, never its credentials.
        // Network interceptors run on EVERY redirect, unlike application interceptors.
        return base.newBuilder().addInterceptor { chain ->
            val request = chain.request()
            if (!browserRequests) chain.proceed(request)
            else chain.proceed(request.newBuilder().tag(BrowserRedirectContext::class.java,
                BrowserRedirectContext(StreamRequestPolicy.originOf(request.url.toString()))).build())
        }.addNetworkInterceptor { chain ->
            val original = chain.request()
            val request = policy.request(original.url.toString())
            val builder = original.newBuilder().url(request.url)
            stream.headers.keys.forEach { builder.removeHeader(it) }
            if (stream.omitReferrer) builder.removeHeader("Referer")
            builder.header("User-Agent", TgHttp.USER_AGENT)
            request.headers.forEach { (key, value) -> builder.header(key, value) }
            original.tag(BrowserRedirectContext::class.java)?.let { context ->
                context.visit(original.url.toString())
                if (context.tainted) builder.header("Origin", "null")
            }
            val response = chain.proceed(builder.build())
            // Observe on the network side: OkHttp's BridgeInterceptor restores the caller's
            // original Request on the response (which can still contain the old catalogue token).
            // Call.request identifies the original resource across redirects; response.request
            // here identifies the actual authenticated wire URL. Independent media calls cannot
            // overwrite primary-manifest auth in StreamRequestPolicy.observed.
            if (response.isSuccessful) {
                val type = response.header("Content-Type").orEmpty().substringBefore(';').trim().lowercase()
                val playlist = response.request.url.encodedPath.endsWith(".m3u8", true) ||
                    type in setOf("application/vnd.apple.mpegurl", "application/x-mpegurl", "audio/mpegurl", "audio/x-mpegurl")
                policy.observed(chain.call().request().url.toString(), response.request.url.toString(), playlist)
            }
            response
        }.build()
    }
}
