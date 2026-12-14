package com.aktv.app

import android.app.Activity
import android.app.UiModeManager
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import java.util.Locale

/** Device playback choices, not network/DRM bypasses. Secure-decoder requirements are always retained. */
internal object NativePlaybackPolicy {
    data class Profile(
        val height: Int,
        val synchronous: Boolean,
        val softwareFirst: Boolean,
        val preferAvc: Boolean,
        val allowReportedCapabilityExceedance: Boolean,
        val maxBitrate: Int,
        val maxFrameRate: Int,
        val bufferBytes: Int,
        val minBufferMs: Int,
        val maxBufferMs: Int
    )

    fun profile(tv: Boolean, lowMemory: Boolean, compatible: Boolean, requestedHeight: Int): Profile {
        val conservative = tv || lowMemory || compatible
        return Profile(
            height = minOf(requestedHeight.coerceAtLeast(240), if (compatible) 480 else if (conservative) 720 else 1080),
            synchronous = tv || compatible,
            softwareFirst = compatible,
            preferAvc = conservative,
            // v4.7.2 permitted this. Some generic TV firmware understates profile/level limits.
            // Media3 still rejects unsupported DRM and unsupported codec types/subtypes.
            allowReportedCapabilityExceedance = tv,
            maxBitrate = if (compatible) 1_500_000 else if (conservative) 3_000_000 else Int.MAX_VALUE,
            maxFrameRate = if (conservative) 30 else Int.MAX_VALUE,
            bufferBytes = (if (compatible || lowMemory) 24 else if (tv) 32 else 96) * 1024 * 1024,
            minBufferMs = if (conservative) 6_000 else 15_000,
            maxBufferMs = if (conservative) 20_000 else 40_000
        )
    }

    fun isTelevision(context: Context): Boolean {
        if (context.getSharedPreferences("aktv", Context.MODE_PRIVATE).getBoolean("native_force_tv", false)) return true
        val mode = (context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager)?.currentModeType ?: 0
        val packages = context.packageManager
        val config = context.resources.configuration
        return televisionDevice(mode, packages.hasSystemFeature(PackageManager.FEATURE_TELEVISION),
            packages.hasSystemFeature(PackageManager.FEATURE_LEANBACK), config.touchscreen, config.navigation)
    }

    /** Some generic boxes run phone firmware. A no-touch D-pad device is TV-style, without guessing
     * from a spoofable model/release string. Touch phones with a remote attached retain phone defaults.
     */
    fun televisionDevice(mode: Int, tvFeature: Boolean, leanback: Boolean, touchscreen: Int, navigation: Int): Boolean =
        mode == Configuration.UI_MODE_TYPE_TELEVISION || tvFeature || leanback ||
            (touchscreen == Configuration.TOUCHSCREEN_NOTOUCH && navigation == Configuration.NAVIGATION_DPAD)

    fun softwarePreferred(delegate: MediaCodecSelector = MediaCodecSelector.DEFAULT) = MediaCodecSelector { mime, secure, tunneling ->
        // The delegate filters secure/tunnelling requirements. Never query insecure alternatives
        // for protected content, invent a decoder, or discard hardware when software is unavailable.
        delegate.getDecoderInfos(mime, secure, tunneling).sortedBy { if (it.softwareOnly) 0 else 1 }
    }

    fun renderers(context: Context, profile: Profile): DefaultRenderersFactory =
        DefaultRenderersFactory(context)
            .setEnableDecoderFallback(true)
            // Software audio decoders (FFmpeg) fill the gaps platform decoders leave — Dolby AC-3 /
            // E-AC-3 and DTS on phones without those licenses — instead of a silent picture.
            // Platform decoders are still preferred whenever they can play the track.
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            .apply {
                if (profile.synchronous) forceDisableMediaCodecAsynchronousQueueing()
                if (profile.softwareFirst) setMediaCodecSelector(softwarePreferred())
                // Otherwise leave Media3's platform-specific adapter choice intact, particularly on phones.
            }

    /** Short codec name for the audio menus: shared by the live player and the VOD player. */
    fun audioCodecLabel(mime: String): String = when (mime) {
        MimeTypes.AUDIO_AAC -> "AAC"
        MimeTypes.AUDIO_AC3 -> "Dolby AC-3"
        MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC -> "Dolby Digital+"
        MimeTypes.AUDIO_AC4 -> "Dolby AC-4"
        MimeTypes.AUDIO_TRUEHD -> "Dolby TrueHD"
        MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_HD, MimeTypes.AUDIO_DTS_EXPRESS -> "DTS"
        MimeTypes.AUDIO_MPEG, MimeTypes.AUDIO_MPEG_L1, MimeTypes.AUDIO_MPEG_L2 -> "MP2/MP3"
        MimeTypes.AUDIO_OPUS -> "Opus"
        MimeTypes.AUDIO_VORBIS -> "Vorbis"
        MimeTypes.AUDIO_FLAC -> "FLAC"
        MimeTypes.AUDIO_ALAC -> "ALAC"
        MimeTypes.AUDIO_RAW -> "PCM"
        else -> mime.substringAfter('/', "").uppercase(Locale.ROOT)
    }

    fun supportsDolbyVision(): Boolean = runCatching {
        MediaCodecSelector.DEFAULT.getDecoderInfos(MimeTypes.VIDEO_DOLBY_VISION, false, false).isNotEmpty()
    }.getOrDefault(false)

    fun isDolbyVisionEnabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences("aktv", Context.MODE_PRIVATE)
        return prefs.getBoolean("dolby_vision_enabled", true)
    }

    fun setDolbyVisionEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences("aktv", Context.MODE_PRIVATE)
            .edit().putBoolean("dolby_vision_enabled", enabled).apply()
    }

    fun applyWindowHdrMode(activity: Activity, enabled: Boolean) {
        runCatching {
            activity.window.colorMode = if (enabled) ActivityInfo.COLOR_MODE_HDR else ActivityInfo.COLOR_MODE_DEFAULT
        }
    }

    fun videoCodecLabel(format: Format?): String? {
        val mime = format?.sampleMimeType ?: return null
        val transfer = format.colorInfo?.colorTransfer ?: Format.NO_VALUE
        val base = when (mime) {
            MimeTypes.VIDEO_DOLBY_VISION -> "Dolby Vision"
            MimeTypes.VIDEO_H264 -> "H.264"
            MimeTypes.VIDEO_H265 -> "HEVC"
            MimeTypes.VIDEO_AV1 -> "AV1"
            MimeTypes.VIDEO_VP9 -> "VP9"
            MimeTypes.VIDEO_MPEG2 -> "MPEG-2"
            else -> mime.substringAfter('/').uppercase(Locale.ROOT)
        }
        return when {
            mime == MimeTypes.VIDEO_DOLBY_VISION -> base
            transfer == C.COLOR_TRANSFER_ST2084 -> "$base · HDR10"
            transfer == C.COLOR_TRANSFER_HLG -> "$base · HLG"
            else -> base
        }
    }

    fun tracks(
        context: Context,
        profile: Profile,
        hindi: Boolean,
        preferDolbyVision: Boolean = isDolbyVisionEnabled(context) && supportsDolbyVision(),
        preferAtmosAudio: Boolean = false
    ): DefaultTrackSelector =
        DefaultTrackSelector(context, AdaptiveTrackSelection.Factory(15_000, 20_000, 20_000, 0.75f)).apply {
            val videoMimes = when {
                preferDolbyVision -> arrayOf(MimeTypes.VIDEO_DOLBY_VISION, MimeTypes.VIDEO_H265, MimeTypes.VIDEO_H264)
                profile.preferAvc -> arrayOf(MimeTypes.VIDEO_H264)
                else -> arrayOf(MimeTypes.VIDEO_H265, MimeTypes.VIDEO_H264)
            }
            val audioMimes = if (preferAtmosAudio) {
                arrayOf(
                    MimeTypes.AUDIO_E_AC3_JOC,
                    MimeTypes.AUDIO_AC4,
                    MimeTypes.AUDIO_TRUEHD,
                    MimeTypes.AUDIO_E_AC3,
                    MimeTypes.AUDIO_AC3,
                    MimeTypes.AUDIO_AAC
                )
            } else emptyArray()
            setParameters(buildUponParameters()
                .setMaxVideoSize((profile.height * 16 + 8) / 9, profile.height)
                .setMaxVideoBitrate(profile.maxBitrate).setMaxVideoFrameRate(profile.maxFrameRate)
                .setForceLowestBitrate(profile.softwareFirst)
                .setPreferredVideoMimeTypes(*videoMimes)
                .setPreferredAudioMimeTypes(*audioMimes)
                .setPreferredAudioLanguages(*if (hindi) arrayOf("hi", "hin", "hi-IN", "hi_IN", "Hindi", "ind") else emptyArray())
                .setMaxAudioChannelCount(8)
                .setMaxAudioBitrate(Int.MAX_VALUE)
                .setAllowAudioMixedDecoderSupportAdaptiveness(true)
                .setAllowAudioMixedChannelCountAdaptiveness(true)
                .setViewportSizeToPhysicalDisplaySize(context, true)
                // A higher-resolution *supported* track is preferable to audio-only when it is the
                // only variant. On TVs also retain 4.7.2's attempt for an existing codec whose
                // reported profile/level limit is exceeded. This does NOT admit UNSUPPORTED_DRM
                // or UNSUPPORTED_TYPE/SUBTYPE and does not relax secure-decoder requirements.
                .setExceedVideoConstraintsIfNecessary(true)
                .setExceedRendererCapabilitiesIfNecessary(profile.allowReportedCapabilityExceedance))
        }

    fun buffers(profile: Profile) = DefaultLoadControl.Builder()
        .setBufferDurationsMs(profile.minBufferMs, profile.maxBufferMs, 750, 2_000)
        .setBackBuffer(0, false).setTargetBufferBytes(profile.bufferBytes)
        .setPrioritizeTimeOverSizeThresholds(true).build()
}
