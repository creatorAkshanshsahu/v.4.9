package com.aktv.app

import android.content.Context
import android.widget.ImageView
import coil.dispose
import coil.load

/**
 * Mobile image loader backed directly by StreamrApp's DoH + IPv4-first + RGB_565 Coil ImageLoader
 * so TMDB posters, backdrops, and channel logos load instantaneously on mobile carriers and Wi-Fi.
 */
internal class MobileImage {
    companion object {
        fun init(@Suppress("UNUSED_PARAMETER") context: Context) = Unit
    }

    fun load(url: String, into: ImageView) {
        if (url.isBlank()) {
            into.dispose()
            into.setImageDrawable(null)
            return
        }
        val fastUrl = when {
            url.contains("/w1280/") -> StreamrApp.fastLandscapeCardUrl(url)
            else -> StreamrApp.fastPosterUrl(url, StreamrApp.isMemoryConstrained(into.context))
        }
        into.load(fastUrl) {
            crossfade(false)
            placeholder(null)
        }
    }
}
