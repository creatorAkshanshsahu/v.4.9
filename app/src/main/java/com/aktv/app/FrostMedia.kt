package com.aktv.app

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsMediaChunkExtractor
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.SingleSampleMediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import java.util.Locale

/** VOD source construction must never inherit the live player's target offset or channel DRM. */
internal object FrostMedia {
    fun tracks(context: Context, profile: NativePlaybackPolicy.Profile, hindi: Boolean) =
        NativePlaybackPolicy.tracks(
            context,
            profile,
            hindi,
            preferDolbyVision = NativePlaybackPolicy.isDolbyVisionEnabled(context),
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
            if (fastFirstFrame) 450 else 850,
            if (fastFirstFrame) 1300 else 2200
        )
        .setBackBuffer(10_000, false).setTargetBufferBytes(profile.bufferBytes)
        .setPrioritizeTimeOverSizeThresholds(true).build()

    fun ultraHdBuffers(profile: NativePlaybackPolicy.Profile): DefaultLoadControl = DefaultLoadControl.Builder()
        .setBufferDurationsMs(
            maxOf(profile.minBufferMs, 8_000),
            maxOf(profile.maxBufferMs, 22_000),
            1_200,
            2_800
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

    private fun subtitleConfigs(source: FrostSource): List<MediaItem.SubtitleConfiguration> =
        source.subtitles.map { track ->
            MediaItem.SubtitleConfiguration.Builder(Uri.parse(track.url))
                .setMimeType(track.mime)
                .setLabel(track.label)
                .setLanguage(track.language)
                .setSelectionFlags(if (track.default) C.SELECTION_FLAG_DEFAULT else 0)
                .build()
        }

    fun item(source: FrostSource, attachSubtitlesToItem: Boolean = true): MediaItem =
        MediaItem.Builder().setMediaId(source.identity)
            .setUri(source.url)
            .setMimeType(
                if (isMatroskaSource(source)) {
                    MimeTypes.VIDEO_MATROSKA
                } else {
                    source.format.mime
                }
            )
            .apply {
                if (attachSubtitlesToItem && source.subtitles.isNotEmpty()) {
                    setSubtitleConfigurations(subtitleConfigs(source))
                }
            }
            .build()

    @Suppress("DEPRECATION")
    fun create(source: FrostSource): MediaSource {
        val data = OkHttpDataSource.Factory(FrostHttp.client(source))
        val baseItem = item(source, attachSubtitlesToItem = false)
        val primary: MediaSource = when (source.format) {
            VodFormat.HLS -> HlsMediaSource.Factory(data)
                .setExtractorFactory(DisguisedHlsExtractorFactory())
                .setAllowChunklessPreparation(true)
                .setLoadErrorHandlingPolicy(VodLoadErrorPolicy())
                .createMediaSource(baseItem)
            VodFormat.DASH -> DashMediaSource.Factory(data)
                .setLoadErrorHandlingPolicy(VodLoadErrorPolicy())
                .createMediaSource(baseItem)
            else -> DefaultMediaSourceFactory(data)
                .setLoadErrorHandlingPolicy(VodLoadErrorPolicy())
                .createMediaSource(baseItem)
        }
        val subs = subtitleConfigs(source)
        if (subs.isEmpty()) return primary
        // Attach sidecar SRT/VTT tracks non-fatally so a 403/404/429 on an external subtitle CDN
        // never aborts playback of a healthy 4K/1080p video stream.
        val subSources = subs.map { cfg ->
            SingleSampleMediaSource.Factory(data)
                .setTreatLoadErrorsAsEndOfStream(true)
                .createMediaSource(cfg, C.TIME_UNSET)
        }
        return MergingMediaSource(primary, *subSources.toTypedArray())
    }
}

/**
 * Normalizes disguised HLS segment URIs and headers before Media3's [DefaultHlsExtractorFactory]
 * infers file types:
 *  - `media.punkflix.net` (VidGold) serves both video and separate `audio/mp4a-latm` fMP4 segments
 *    under `.jpg` extensions (`bb4a87_init.jpg`, `bb4a87_00001.jpg`) with `Content-Type: image/jpeg`.
 *    Without rewriting `.jpg` -> `.m4s` + `video/mp4`, Media3 prioritizes JPEG/ADTS extractors over
 *    `FragmentedMp4Extractor` and fails playback.
 *  - VidRift / HDPlay4u CDNs serve MPEG-TS segments under `.png` / `.js` / `.css` / `.webp`.
 */
internal class DisguisedHlsExtractorFactory(
    private val delegate: DefaultHlsExtractorFactory = DefaultHlsExtractorFactory(
        DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES,
        true
    )
) : HlsExtractorFactory {

    override fun createExtractor(
        uri: Uri,
        format: Format,
        muxedCaptionFormats: MutableList<Format>?,
        timestampAdjuster: TimestampAdjuster,
        responseHeaders: MutableMap<String, MutableList<String>>,
        sniffingExtractorInput: ExtractorInput,
        playerId: PlayerId
    ): HlsMediaChunkExtractor {
        var effectiveUri = uri
        var effectiveHeaders = responseHeaders
        val peek = ByteArray(16)
        val peeked = try {
            sniffingExtractorInput.resetPeekPosition()
            sniffingExtractorInput.peekFully(peek, 0, peek.size, true)
        } catch (_: Exception) {
            false
        } finally {
            runCatching { sniffingExtractorInput.resetPeekPosition() }
        }
        val pathLower = uri.path.orEmpty().lowercase(Locale.US)
        val disguisedExt = pathLower.endsWith(".jpg") || pathLower.endsWith(".jpeg") ||
            pathLower.endsWith(".png") || pathLower.endsWith(".webp") ||
            pathLower.endsWith(".js") || pathLower.endsWith(".css") || pathLower.endsWith(".txt")

        if (peeked) {
            val box = String(peek, 4, 4, Charsets.ISO_8859_1)
            val head6 = String(peek, 0, 6, Charsets.ISO_8859_1)
            when {
                box == "ftyp" || box == "styp" || box == "moof" || box == "sidx" -> {
                    effectiveUri = replacePathExtension(uri, ".m4s")
                    effectiveHeaders = withContentType(responseHeaders, MimeTypes.VIDEO_MP4)
                }
                peek[0] == 0x47.toByte() && disguisedExt -> {
                    effectiveUri = replacePathExtension(uri, ".ts")
                    effectiveHeaders = withContentType(responseHeaders, MimeTypes.VIDEO_MP2T)
                }
                head6.startsWith("WEBVTT", ignoreCase = true) -> {
                    effectiveUri = replacePathExtension(uri, ".vtt")
                    effectiveHeaders = withContentType(responseHeaders, MimeTypes.TEXT_VTT)
                }
            }
        } else if (disguisedExt && (pathLower.endsWith(".jpg") || pathLower.endsWith(".jpeg"))) {
            effectiveUri = replacePathExtension(uri, ".m4s")
            effectiveHeaders = withContentType(responseHeaders, MimeTypes.VIDEO_MP4)
        }

        return delegate.createExtractor(
            effectiveUri,
            format,
            muxedCaptionFormats,
            timestampAdjuster,
            effectiveHeaders,
            sniffingExtractorInput,
            playerId
        )
    }

    override fun setSubtitleParserFactory(subtitleParserFactory: SubtitleParser.Factory): HlsExtractorFactory {
        delegate.setSubtitleParserFactory(subtitleParserFactory)
        return this
    }

    @Suppress("DEPRECATION")
    override fun experimentalParseSubtitlesDuringExtraction(parseSubtitlesDuringExtraction: Boolean): HlsExtractorFactory {
        delegate.experimentalParseSubtitlesDuringExtraction(parseSubtitlesDuringExtraction)
        return this
    }

    override fun getOutputTextFormat(sourceTextFormat: Format): Format =
        delegate.getOutputTextFormat(sourceTextFormat)

    private fun replacePathExtension(uri: Uri, newExt: String): Uri {
        val p = uri.path ?: return uri
        val slash = p.lastIndexOf('/')
        val dot = p.lastIndexOf('.')
        val cleanPath = if (dot > slash) p.substring(0, dot) + newExt else p + newExt
        return uri.buildUpon().path(cleanPath).build()
    }

    private fun withContentType(
        original: Map<String, MutableList<String>>,
        mime: String
    ): MutableMap<String, MutableList<String>> {
        val copy = LinkedHashMap<String, MutableList<String>>(original.size + 1)
        for ((k, v) in original) {
            if (!k.equals("Content-Type", ignoreCase = true)) {
                copy[k] = v
            }
        }
        copy["Content-Type"] = mutableListOf(mime)
        return copy
    }
}

internal class VodLoadErrorPolicy : DefaultLoadErrorHandlingPolicy() {
    private fun isSubtitleLoad(info: LoadErrorHandlingPolicy.LoadErrorInfo): Boolean =
        info.mediaLoadData.trackType == C.TRACK_TYPE_TEXT

    private fun stop(info: LoadErrorHandlingPolicy.LoadErrorInfo): Boolean {
        if (isSubtitleLoad(info)) return false
        return PlaybackProblems.from(info.exception).http in listOf(401, 403, 404, 429)
    }

    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long =
        if (stop(loadErrorInfo)) C.TIME_UNSET else super.getRetryDelayMsFor(loadErrorInfo)

    override fun getFallbackSelectionFor(
        fallbackOptions: LoadErrorHandlingPolicy.FallbackOptions,
        loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo
    ): LoadErrorHandlingPolicy.FallbackSelection? =
        if (stop(loadErrorInfo)) null else super.getFallbackSelectionFor(fallbackOptions, loadErrorInfo)
}
