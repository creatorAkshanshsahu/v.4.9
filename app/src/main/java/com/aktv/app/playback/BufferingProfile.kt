package com.aktv.app.playback

import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection

/**
 * Tiered buffering & ABR policy aligned with STREAMR's hardware profiles
 * (grounded in NativePlaybackPolicy.kt, FrostMedia.kt, and StreamrApp.kt).
 *
 * Key safety invariants:
 *  1. On CONSTRAINED_TV (32-bit or <= 2.7 GB RAM, e.g., TCL BeyondTV Android 11),
 *     `prioritizeTimeOverSizeThresholds` is FALSE so high-bitrate 4K HEVC scenes (18-25 Mbps)
 *     cannot override the 14 MB hard byte ceiling and cause OOM / GC thrashing.
 *  2. `abrMinDurationToRetainAfterDiscardMs` is kept explicitly separate from
 *     `abrMaxDurationForDecreaseMs` so ABR downgrades never discard healthy buffered video.
 */
@UnstableApi
object BufferingProfile {

    enum class DeviceTier {
        CONSTRAINED_TV,       // 32-bit or <= 2.7 GB RAM Android TV (e.g., TCL BeyondTV API 30)
        STANDARD_TV,          // 64-bit Android TV / Apple TV (>= 3 GB RAM)
        MOBILE_UNCONSTRAINED, // Phones & tablets (Wi-Fi / 5G)
        SAFE_COMPAT           // Compatibility / weak network fallback mode
    }

    data class Spec(
        val minBufferMs: Int,
        val maxBufferMs: Int,
        val bufferForPlaybackMs: Int,
        val bufferForPlaybackAfterRebufferMs: Int,
        val backBufferMs: Int,
        val targetBufferBytes: Int,
        val prioritizeTimeOverSizeThresholds: Boolean,
        val abrMinDurationForIncreaseMs: Int,
        val abrMaxDurationForDecreaseMs: Int,
        val abrMinDurationToRetainAfterDiscardMs: Int,
        val abrBandwidthFraction: Float,
        val prebufferAheadSegments: Int,
        val maxVideoHeight: Int
    )

    fun tierFor(
        tv: Boolean,
        constrainedTv: Boolean = false,
        lowMemory: Boolean = false,
        compatible: Boolean = false
    ): DeviceTier = when {
        compatible -> DeviceTier.SAFE_COMPAT
        tv && (constrainedTv || lowMemory) -> DeviceTier.CONSTRAINED_TV
        tv -> DeviceTier.STANDARD_TV
        lowMemory -> DeviceTier.SAFE_COMPAT
        else -> DeviceTier.MOBILE_UNCONSTRAINED
    }

    fun specFor(tier: DeviceTier, isUltraHd: Boolean = false, fastPrefetchedStart: Boolean = false): Spec {
        return when (tier) {
            DeviceTier.CONSTRAINED_TV -> Spec(
                // Bounded time window + byte-cap priority keeps 4K HEVC within 14 MB on 2 GB TVs.
                // Baseline v.4.9 NativePlaybackPolicy uses 2_500 / 11_000 / 400 / 1_250 / 14 MB.
                minBufferMs = if (isUltraHd) 4_000 else 2_500,
                maxBufferMs = 11_000,
                bufferForPlaybackMs = if (fastPrefetchedStart) 450 else 850,
                bufferForPlaybackAfterRebufferMs = 2_200,
                backBufferMs = 0,
                targetBufferBytes = 14 * 1024 * 1024, // 14 MB hard ceiling (NativePlaybackPolicy)
                prioritizeTimeOverSizeThresholds = false, // Byte cap wins on 2 GB / 32-bit TVs
                abrMinDurationForIncreaseMs = 10_000,
                abrMaxDurationForDecreaseMs = 6_000,
                abrMinDurationToRetainAfterDiscardMs = 12_000,
                abrBandwidthFraction = 0.72f,
                prebufferAheadSegments = 2,
                maxVideoHeight = if (isUltraHd) 2160 else 1080
            )
            DeviceTier.STANDARD_TV -> Spec(
                minBufferMs = if (isUltraHd) 8_000 else 4_500,
                maxBufferMs = if (isUltraHd) 24_000 else 18_000,
                bufferForPlaybackMs = if (fastPrefetchedStart) 450 else 900,
                bufferForPlaybackAfterRebufferMs = 2_000,
                backBufferMs = 10_000,
                targetBufferBytes = 48 * 1024 * 1024,
                prioritizeTimeOverSizeThresholds = true,
                abrMinDurationForIncreaseMs = 8_000,
                abrMaxDurationForDecreaseMs = 8_000,
                abrMinDurationToRetainAfterDiscardMs = 18_000,
                abrBandwidthFraction = 0.78f,
                prebufferAheadSegments = 3,
                maxVideoHeight = 2160
            )
            DeviceTier.MOBILE_UNCONSTRAINED -> Spec(
                minBufferMs = if (isUltraHd) 10_000 else 6_000,
                maxBufferMs = if (isUltraHd) 32_000 else 24_000,
                bufferForPlaybackMs = if (fastPrefetchedStart) 450 else 850,
                bufferForPlaybackAfterRebufferMs = 1_800,
                backBufferMs = 10_000,
                targetBufferBytes = 96 * 1024 * 1024, // NativePlaybackPolicy phone default
                prioritizeTimeOverSizeThresholds = true,
                abrMinDurationForIncreaseMs = 6_000,
                abrMaxDurationForDecreaseMs = 10_000,
                abrMinDurationToRetainAfterDiscardMs = 25_000, // Media3 default retention window
                abrBandwidthFraction = 0.78f,
                prebufferAheadSegments = 4,
                maxVideoHeight = 2160
            )
            DeviceTier.SAFE_COMPAT -> Spec(
                minBufferMs = 4_000,
                maxBufferMs = 12_000,
                bufferForPlaybackMs = 1_200,
                bufferForPlaybackAfterRebufferMs = 3_000,
                backBufferMs = 0,
                targetBufferBytes = 24 * 1024 * 1024,
                prioritizeTimeOverSizeThresholds = false,
                abrMinDurationForIncreaseMs = 14_000,
                abrMaxDurationForDecreaseMs = 4_000,
                abrMinDurationToRetainAfterDiscardMs = 12_000,
                abrBandwidthFraction = 0.62f,
                prebufferAheadSegments = 2,
                maxVideoHeight = 480
            )
        }
    }

    fun buildLoadControl(spec: Spec): DefaultLoadControl =
        DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                spec.minBufferMs,
                spec.maxBufferMs,
                spec.bufferForPlaybackMs,
                spec.bufferForPlaybackAfterRebufferMs
            )
            .setBackBuffer(spec.backBufferMs, false)
            .setTargetBufferBytes(spec.targetBufferBytes)
            .setPrioritizeTimeOverSizeThresholds(spec.prioritizeTimeOverSizeThresholds)
            .build()

    fun buildAbrFactory(spec: Spec): AdaptiveTrackSelection.Factory =
        AdaptiveTrackSelection.Factory(
            spec.abrMinDurationForIncreaseMs,
            spec.abrMaxDurationForDecreaseMs,
            spec.abrMinDurationToRetainAfterDiscardMs,
            spec.abrBandwidthFraction
        )
}
