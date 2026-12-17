package com.aktv.app

import android.net.Uri
import android.content.Context
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory

/** VOD source construction must never inherit the live player's target offset or channel DRM. */
internal object FrostMedia {
    fun tracks(context: Context, profile: NativePlaybackPolicy.Profile, hindi: Boolean) =
        NativePlaybackPolicy.tracks(
            context,
            profile,
            hindi,
            preferDolbyVision = NativePlaybackPolicy.isDolbyVisionEnabled(context) && NativePlaybackPolicy.supportsDolbyVision(),
            preferAtmosAudio = true
        ).apply {
            // Movie aspect ratios are not necessarily 16:9 (the sampled 1080-line film is 2580px wide).
            // Limit decoded height/bitrate and use the real viewport, not a live-TV width assumption.
            setParameters(buildUponParameters().setMaxVideoSize(Int.MAX_VALUE, profile.height))
        }

    fun buffers(profile: NativePlaybackPolicy.Profile, fastFirstFrame: Boolean = false): DefaultLoadControl = DefaultLoadControl.Builder()
        .setBufferDurationsMs(
            profile.minBufferMs,
            profile.maxBufferMs,
            if (fastFirstFrame) 500 else 1000,
            if (fastFirstFrame) 1500 else 2500
        )
        .setBackBuffer(10_000, false).setTargetBufferBytes(profile.bufferBytes)
        .setPrioritizeTimeOverSizeThresholds(true).build()

    fun ultraHdBuffers(profile: NativePlaybackPolicy.Profile): DefaultLoadControl = DefaultLoadControl.Builder()
        .setBufferDurationsMs(
            maxOf(profile.minBufferMs, 10_000),
            maxOf(profile.maxBufferMs, 30_000),
            1_500,
            3_500
        )
        .setBackBuffer(10_000, false).setTargetBufferBytes(profile.bufferBytes)
        .setPrioritizeTimeOverSizeThresholds(true).build()

    fun isMatroskaSource(source: FrostSource): Boolean {
        val path = source.url.substringBefore('?')
        if (path.endsWith(".mp4", true) || path.endsWith(".m3u8", true) || path.endsWith(".mpd", true)) return false
        return path.endsWith(".mkv", true) ||
            source.url.contains(".mkv", true) ||
            source.quality.contains("MKV", true) ||
            (source.scraperName.contains("4k-Hub", true) && source.format == VodFormat.MP4)
    }

    fun item(source: FrostSource): MediaItem = MediaItem.Builder().setMediaId(source.identity)
        .setUri(source.url)
        .setMimeType(
            if (isMatroskaSource(source)) {
                androidx.media3.common.MimeTypes.VIDEO_MATROSKA
            } else {
                source.format.mime
            }
        )
        .setSubtitleConfigurations(source.subtitles.map { track ->
            MediaItem.SubtitleConfiguration.Builder(Uri.parse(track.url)).setMimeType(track.mime)
                .setLabel(track.label).setLanguage(track.language)
                .setSelectionFlags(if (track.default) C.SELECTION_FLAG_DEFAULT else 0).build()
        }).build()

    fun create(source: FrostSource): MediaSource {
        val data = OkHttpDataSource.Factory(FrostHttp.client(source))
        val mediaItem = item(source)
        return when (source.format) {
            VodFormat.HLS -> HlsMediaSource.Factory(data)
                .setExtractorFactory(
                    DefaultHlsExtractorFactory(DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES, true)
                )
                .setAllowChunklessPreparation(false)
                .setLoadErrorHandlingPolicy(VodLoadErrorPolicy())
                .createMediaSource(mediaItem)
            VodFormat.DASH -> DashMediaSource.Factory(data)
                .setLoadErrorHandlingPolicy(VodLoadErrorPolicy())
                .createMediaSource(mediaItem)
            else -> DefaultMediaSourceFactory(data)
                .setLoadErrorHandlingPolicy(VodLoadErrorPolicy())
                .createMediaSource(mediaItem)
        }
    }
}

internal class VodLoadErrorPolicy : DefaultLoadErrorHandlingPolicy() {
    private fun stop(info: LoadErrorHandlingPolicy.LoadErrorInfo) = PlaybackProblems.from(info.exception).http in listOf(401, 403, 404, 429)
    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long =
        if (stop(loadErrorInfo)) C.TIME_UNSET else super.getRetryDelayMsFor(loadErrorInfo)
    override fun getFallbackSelectionFor(fallbackOptions: LoadErrorHandlingPolicy.FallbackOptions,
                                         loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): LoadErrorHandlingPolicy.FallbackSelection? =
        if (stop(loadErrorInfo)) null else super.getFallbackSelectionFor(fallbackOptions, loadErrorInfo)
}
