package com.aktv.app

import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.Inet4Address
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Resolves TMDB API and TMDB image CDN hosts with Google's DNS-over-HTTPS answers plus Android's system answers.
 * Lock-free across different hosts so image loads and API calls never serialize behind a single monitor.
 */
internal class CatalogDns(
    private val systemDns: Dns = Dns.SYSTEM,
    private val fallbackDns: Dns,
    private val nowMs: () -> Long = System::currentTimeMillis
) : Dns {
    private val dohUnavailableUntilMs = AtomicLong(0L)

    override fun lookup(hostname: String): List<InetAddress> {
        if (!isSupportedDohHost(hostname)) {
            return prioritizeIpv4(hostname, systemDns.lookup(hostname))
        }

        // Android / ISP resolvers frequently poison or stall TMDB, *.workers.dev (gikotv), and allinonereborn2.online,
        // or return dead IPv6 AAAA records ahead of working IPv4 routes. Prefer Google DoH + IPv4-first ordering.
        var dohError: Exception? = null
        val dohAddresses = if (nowMs() < dohUnavailableUntilMs.get()) emptyList() else try {
            fallbackDns.lookup(hostname).also { dohUnavailableUntilMs.set(0L) }
        } catch (error: Exception) {
            dohError = error
            dohUnavailableUntilMs.set(nowMs() + 60_000L)
            emptyList()
        }
        val systemAddresses = try { prioritizeIpv4(hostname, systemDns.lookup(hostname)) } catch (error: Exception) {
            if (dohAddresses.isNotEmpty()) emptyList() else {
                val failure = UnknownHostException("Unable to resolve $hostname with DoH or system DNS")
                dohError?.let(failure::addSuppressed)
                failure.addSuppressed(error)
                throw failure
            }
        }
        val addresses = (dohAddresses + systemAddresses).distinct()
        if (addresses.isEmpty()) throw UnknownHostException(hostname)
        return addresses
    }

    companion object {
        const val TMDB_API_HOST = "api.themoviedb.org"
        const val TMDB_IMAGE_HOST = "image.tmdb.org"
        const val GIKOTV_HOST = "gikotv.amitbala1993.workers.dev"
        const val ALLINONE_HOST = "allinonereborn2.online"

        fun isSupportedDohHost(hostname: String): Boolean {
            val h = hostname.lowercase(Locale.US)
            return h == TMDB_API_HOST ||
                h == TMDB_IMAGE_HOST ||
                h == GIKOTV_HOST ||
                h == ALLINONE_HOST ||
                h.endsWith(".workers.dev") ||
                h.endsWith(".pages.dev") ||
                h.endsWith(".lovable.app")
        }

        /** Places routable IPv4 addresses ahead of IPv6 so broken router AAAA routes never stall TCP connect. */
        fun prioritizeIpv4(hostname: String, addresses: List<InetAddress>): List<InetAddress> {
            if (addresses.size <= 1 || hostname.equals("localhost", ignoreCase = true) || addresses.all { it.isLoopbackAddress }) {
                return addresses
            }
            val hasV4 = addresses.any { it is Inet4Address }
            if (!hasV4) return addresses
            return addresses.sortedBy { if (it is Inet4Address) 0 else 1 }
        }
    }
}

/** DNS-over-HTTPS resolver with fixed IP bootstrap and per-host coalescing so parallel image requests share 1 lookup. */
internal class GoogleDohDns(
    private val client: OkHttpClient = bootstrapClient(),
    private val endpoint: HttpUrl = "https://dns.google/resolve".toHttpUrl(),
    private val nowMs: () -> Long = System::currentTimeMillis
) : Dns {
    private data class Entry(val expiresAt: Long, val addresses: List<InetAddress>)
    private val cache = ConcurrentHashMap<String, Entry>()
    private val hostLocks = ConcurrentHashMap<String, Any>()

    override fun lookup(hostname: String): List<InetAddress> {
        require(CatalogDns.isSupportedDohHost(hostname)) { "Unsupported fallback DNS host" }
        val host = hostname.lowercase(Locale.US)
        cache[host]?.takeIf { it.expiresAt > nowMs() }?.let { return it.addresses }

        val lock = hostLocks.getOrPut(host) { Any() }
        synchronized(lock) {
            cache[host]?.takeIf { it.expiresAt > nowMs() }?.let { return it.addresses }

            val parsed = ArrayList<InetAddress>()
            var ttlSeconds = 300L
            var successfulLookups = 0
            var lastError: Exception? = null
            for ((queryType, recordType) in listOf("A" to 1, "AAAA" to 28)) {
                val url = endpoint.newBuilder().addQueryParameter("name", host).addQueryParameter("type", queryType).build()
                val request = Request.Builder().url(url).header("Accept", "application/dns-json").build()
                try {
                    client.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) throw UnknownHostException("DoH HTTP ${response.code}")
                        val body = response.body?.string() ?: throw UnknownHostException("Empty DoH response")
                        val root = JSONObject(body)
                        if (root.optInt("Status", -1) != 0) throw UnknownHostException("DoH lookup failed")
                        successfulLookups++
                        val answers = root.optJSONArray("Answer") ?: return@use
                        for (i in 0 until answers.length()) {
                            val answer = answers.optJSONObject(i) ?: continue
                            if (answer.optInt("type") != recordType) continue
                            val value = answer.optString("data")
                            val isAddress = if (recordType == 1) value.matches(Regex("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}"))
                            else value.contains(':') && value.matches(Regex("[0-9a-fA-F:.]+"))
                            if (!isAddress) continue
                            try { parsed.add(InetAddress.getByName(value)) } catch (_: Exception) { }
                            ttlSeconds = minOf(ttlSeconds, answer.optLong("TTL", 300L).coerceIn(30L, 300L))
                        }
                    }
                    if (queryType == "A" && parsed.isNotEmpty()) break
                } catch (error: Exception) {
                    lastError = error
                    if (successfulLookups == 0) break
                }
            }
            if (parsed.isEmpty()) {
                if (successfulLookups == 0 && lastError != null) throw UnknownHostException("DoH lookup failed").apply { initCause(lastError) }
                throw UnknownHostException(host)
            }
            val addresses = parsed.distinct()
            cache[host] = Entry(nowMs() + ttlSeconds * 1_000L, addresses)
            return addresses
        }
    }

    companion object {
        private fun bootstrapClient(): OkHttpClient {
            val bootstrap = listOf(
                InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8)),
                InetAddress.getByAddress(byteArrayOf(8, 8, 4, 4)),
                InetAddress.getByName("2001:4860:4860::8888"),
                InetAddress.getByName("2001:4860:4860::8844")
            )
            val dns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    if (hostname.equals("dns.google", ignoreCase = true)) bootstrap
                    else Dns.SYSTEM.lookup(hostname)
            }
            return OkHttpClient.Builder()
                .dns(dns)
                .connectTimeout(4, TimeUnit.SECONDS)
                .readTimeout(4, TimeUnit.SECONDS)
                .callTimeout(6, TimeUnit.SECONDS)
                .build()
        }
    }
}
