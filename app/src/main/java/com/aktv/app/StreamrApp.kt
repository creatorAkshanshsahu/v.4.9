package com.aktv.app

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.imageLoader
import coil.memory.MemoryCache
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Global application singleton configuring STREAMR's high-speed DoH + RGB_565 poster pipeline
 * and proactive low-memory cache trimming for 32-bit / 2 GB Android TVs and phones.
 */
class StreamrApp : Application(), ImageLoaderFactory {

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityResumed(activity: Activity) {
                lifecycleTrackingActive = true
                resumedActivityCount.incrementAndGet()
            }
            override fun onActivityPaused(activity: Activity) {
                resumedActivityCount.updateAndGet { (it - 1).coerceAtLeast(0) }
            }
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    override fun newImageLoader(): ImageLoader {
        val constrained = isMemoryConstrained(this)
        val dispatcher = Dispatcher().apply {
            maxRequests = if (constrained) 18 else 36
            maxRequestsPerHost = if (constrained) 10 else 18
        }
        val http = OkHttpClient.Builder()
            .dns(CatalogDns(fallbackDns = GoogleDohDns()))
            .dispatcher(dispatcher)
            .connectionPool(ConnectionPool(if (constrained) 8 else 16, 3, TimeUnit.MINUTES))
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()

        return ImageLoader.Builder(this)
            .okHttpClient(http)
            .allowRgb565(true)
            .bitmapConfig(if (constrained) Bitmap.Config.RGB_565 else Bitmap.Config.ARGB_8888)
            .allowHardware(!constrained)
            .respectCacheHeaders(false)
            .crossfade(false)
            .memoryCache {
                if (constrained) {
                    MemoryCache.Builder(this)
                        .maxSizeBytes(22 * 1024 * 1024) // 22 MB hard cap on 32-bit / 2 GB TVs
                        .build()
                } else {
                    MemoryCache.Builder(this)
                        .maxSizePercent(0.16)
                        .build()
                }
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("streamr_image_cache"))
                    .maxSizeBytes(120L * 1024 * 1024)
                    .build()
            }
            .build()
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
        ) {
            runCatching { imageLoader.memoryCache?.clear() }
        } else if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE) {
            runCatching {
                val mc = imageLoader.memoryCache
                if (mc != null) mc.trimMemory(level)
            }
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        runCatching { imageLoader.memoryCache?.clear() }
    }

    companion object {
        private val resumedActivityCount = AtomicInteger(0)

        @Volatile
        private var lifecycleTrackingActive: Boolean = false

        /**
         * Returns `true` when any STREAMR activity (MainActivity, DetailActivity,
         * MoviePlayerActivity, CinemaHomeActivity) is currently resumed.
         */
        fun isAppInForeground(): Boolean = resumedActivityCount.get() > 0

        /**
         * Returns the authoritative in-process foreground state once lifecycle tracking
         * has observed at least one resumed activity, or `null` to fall back to
         * AccessibilityEvent window tracking.
         */
        fun foregroundStateForService(): Boolean? =
            if (lifecycleTrackingActive) resumedActivityCount.get() > 0 else null

        fun isMemoryConstrained(context: Context): Boolean {
            if (Build.SUPPORTED_64_BIT_ABIS.isEmpty()) return true
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
            if (am.isLowRamDevice) return true
            val info = ActivityManager.MemoryInfo()
            runCatching { am.getMemoryInfo(info) }
            val totalMb = info.totalMem / (1024L * 1024L)
            return totalMb in 1..2700
        }

        /** Downsizes TMDB backdrop/poster URLs to exact card dimensions so cards never download 1280px assets. */
        fun fastPosterUrl(url: String, constrained: Boolean = false): String {
            if (url.isEmpty()) return url
            return if (constrained) url.replace("/w342/", "/w185/").replace("/w500/", "/w342/")
            else url
        }

        fun fastLandscapeCardUrl(url: String): String {
            if (url.isEmpty()) return url
            return url.replace("/w1280/", "/w500/").replace("/original/", "/w500/")
        }
    }
}
