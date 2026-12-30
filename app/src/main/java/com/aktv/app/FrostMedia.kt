package com.aktv.app

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import java.io.EOFException
import java.io.IOException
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
import com.aktv.app.playback.BufferingProfile
import com.aktv.app.sync.EditListSessionTracker
import com.aktv.app.sync.Fmp4EditListSync
import java.util.Locale

/** VOD source construction must never inherit the live player's target offset or channel DRM. */
internal object FrostMedia {
    fun tracks(
        context: Context,
        profile: NativePlaybackPolicy.Profile,
        hindi: Boolean,
        constrainedTv: Boolean = false
    ) =
        NativePlaybackPolicy.tracks(
            context,
            profile,
            hindi,
            preferDolbyVision = NativePlaybackPolicy.isDolbyVisionEnabled(context),
            preferAtmosAudio = true,
            constrainedTv = constrainedTv
        ).apply {
            // Movie aspect ratios are not necessarily 16:9 (the sampled 1080-line film is 2580px wide).
            // Limit decoded height/bitrate and use the real viewport, not a live-TV width assumption.
            setParameters(buildUponParameters().setMaxVideoSize(Int.MAX_VALUE, profile.height))
        }

    fun buffers(
        profile: NativePlaybackPolicy.Profile,
        fastFirstFrame: Boolean = false,
        constrainedTv: Boolean = false
    ): DefaultLoadControl {
        if (constrainedTv) {
            return BufferingProfile.buildLoadControl(
                BufferingProfile.specFor(
                    BufferingProfile.DeviceTier.CONSTRAINED_TV,
                    isUltraHd = false,
                    fastPrefetchedStart = fastFirstFrame
                )
            )
        }
        return DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                profile.minBufferMs,
                profile.maxBufferMs,
                if (fastFirstFrame) 450 else 850,
                if (fastFirstFrame) 1300 else 2200
            )
            .setBackBuffer(10_000, false)
            .setTargetBufferBytes(profile.bufferBytes)
            .setPrioritizeTimeOverSizeThresholds(profile.bufferBytes > 14 * 1024 * 1024)
            .build()
    }

    fun ultraHdBuffers(
        profile: NativePlaybackPolicy.Profile,
        constrainedTv: Boolean = false
    ): DefaultLoadControl {
        if (constrainedTv) {
            return BufferingProfile.buildLoadControl(
                BufferingProfile.specFor(
                    BufferingProfile.DeviceTier.CONSTRAINED_TV,
                    isUltraHd = true
                )
            )
        }
        return DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                maxOf(profile.minBufferMs, 8_000),
                maxOf(profile.maxBufferMs, 22_000),
                1_200,
                2_800
            )
            .setBackBuffer(10_000, false)
            .setTargetBufferBytes(profile.bufferBytes)
            .setPrioritizeTimeOverSizeThresholds(profile.bufferBytes > 14 * 1024 * 1024)
            .build()
    }

    fun isMatroskaSource(source: FrostSource): Boolean {
        if (source.quality.contains("· MP4", true)) return false
        val path = source.url.substringBefore('#').substringBefore('?')
        if (path.endsWith(".mp4", true) || path.endsWith(".m3u8", true) || path.endsWith(".mpd", true)) return false
        return path.endsWith(".mkv", true) ||
            path.endsWith(".mkv.zip", true) ||
            source.url.contains(".mkv", true) ||
            source.quality.contains("MKV", true)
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

    fun isLocalFileSource(source: FrostSource): Boolean =
        source.url.startsWith("file://", ignoreCase = true)

    fun item(source: FrostSource, attachSubtitlesToItem: Boolean = true): MediaItem {
        val path = source.url.substringBefore('#').substringBefore('?')
        val mime = when {
            isMatroskaSource(source) -> MimeTypes.VIDEO_MATROSKA
            isLocalFileSource(source) && path.endsWith(".ts", true) -> MimeTypes.VIDEO_MP2T
            else -> source.format.mime
        }
        return MediaItem.Builder().setMediaId(source.identity)
            .setUri(source.url)
            .setMimeType(mime)
            .apply {
                if (attachSubtitlesToItem && source.subtitles.isNotEmpty()) {
                    setSubtitleConfigurations(subtitleConfigs(source))
                }
            }
            .build()
    }

    @Suppress("DEPRECATION")
    fun create(
        source: FrostSource,
        autoSyncTracker: EditListSessionTracker? = null,
        onAutoAudioOffsetMs: ((languageCode: String, offsetMs: Long) -> Unit)? = null
    ): MediaSource {
        if (isLocalFileSource(source)) {
            val fileFactory = FileDataSource.Factory()
            val extractors = androidx.media3.extractor.DefaultExtractorsFactory()
                .setTsExtractorFlags(DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES)
            return DefaultMediaSourceFactory(fileFactory, extractors)
                .createMediaSource(item(source, attachSubtitlesToItem = false))
        }
        val baseClient = FrostHttp.client(source)
        val httpClient = if (source.format == VodFormat.HLS && autoSyncTracker != null) {
            baseClient.newBuilder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    val resp = chain.proceed(req)
                    if (resp.code == 200) {
                        val url = req.url.toString()
                        val pathLower = url.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
                        val isPlaylist = pathLower.endsWith(".m3u8")
                        if (isPlaylist) {
                            runCatching {
                                val text = resp.peekBody(65_536L).string()
                                if (text.contains("#EXT-X-MEDIA:")) {
                                    autoSyncTracker.registerMasterPlaylist(text)
                                }
                            }
                        } else {
                            val cl = resp.body?.contentLength() ?: -1L
                            if (Fmp4EditListSync.isLikelyInitSegmentUrl(url) || cl in 64L..16_384L) {
                                val parsed = runCatching {
                                    val peeked = resp.peekBody(8_192L).bytes()
                                    val timing = Fmp4EditListSync.parseAudioInitSegment(peeked)
                                    val dropped = timing?.droppedOffsetMs
                                    if (timing != null && dropped != null) {
                                        autoSyncTracker.recordInitSegment(url, peeked)
                                        autoSyncTracker.resolveLanguage(url, timing.languageCode) to dropped
                                    } else {
                                        null
                                    }
                                }.getOrNull()
                                if (parsed != null) {
                                    runCatching { onAutoAudioOffsetMs?.invoke(parsed.first, parsed.second) }
                                }
                            }
                        }
                    }
                    resp
                }
                .build()
        } else {
            baseClient
        }
        val data = OkHttpDataSource.Factory(httpClient)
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
            else -> {
                val tboxSpec = TboxZipDataSource.parseSpec(source.url)
                val progressiveFactory: DataSource.Factory = if (tboxSpec != null) {
                    TboxZipDataSource.Factory(data, tboxSpec)
                } else {
                    data
                }
                DefaultMediaSourceFactory(progressiveFactory)
                    .setLoadErrorHandlingPolicy(VodLoadErrorPolicy())
                    .createMediaSource(baseItem)
            }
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

/**
 * Random-access streaming [DataSource] for HubCloud TBOX `.mkv.zip` / `.mp4.zip` archives.
 *
 * HubCloud TBOX wraps single `.mkv` / `.mp4` releases inside either:
 *  - `store` (ZIP method 0: raw media bytes contiguous at `dataOffset`), or
 *  - `d32k` (ZIP method 8 with deterministic 32,768-byte uncompressed stored-deflate blocks:
 *    each block is a 5-byte `bfinal_btype + uint16_le(len) + uint16_le(~len)` header followed by
 *    up to 32,768 raw media bytes, giving a fixed 32,773-byte physical stride per block).
 *
 * Any Media3 random-access seek (EBML header at 0, Matroska `Cues` at 30 GB, or user scrubbing)
 * maps in O(1) to a single continuous HTTP `206 Partial Content` stream while stripping the
 * 5-byte block headers in memory.
 */
internal class TboxZipDataSource(
    private val upstream: DataSource,
    private val spec: Spec
) : DataSource {

    enum class Mode { STORE, DEFLATE_32K }

    data class Spec(
        val mode: Mode,
        val dataOffset: Long,
        val uncompressedSize: Long
    )

    class Factory(
        private val upstreamFactory: DataSource.Factory,
        private val spec: Spec
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            TboxZipDataSource(upstreamFactory.createDataSource(), spec)
    }

    private var currentUri: Uri? = null
    private var logicalPos: Long = 0L
    private var remainingLogical: Long = 0L
    private var remInCurrentBlock: Long = 0L
    private val hdrBuf = ByteArray(5)

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        currentUri = dataSpec.uri
        val startLogical = dataSpec.position.coerceAtLeast(0L)
        if (startLogical >= spec.uncompressedSize) {
            remainingLogical = 0L
            remInCurrentBlock = 0L
            return 0L
        }
        val maxAvail = spec.uncompressedSize - startLogical
        val logicalLen = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
            minOf(dataSpec.length, maxAvail)
        } else {
            maxAvail
        }
        if (logicalLen <= 0L) {
            remainingLogical = 0L
            remInCurrentBlock = 0L
            return 0L
        }

        val cleanUri = Uri.parse(dataSpec.uri.toString().substringBefore('#'))
        logicalPos = startLogical
        remainingLogical = logicalLen

        return when (spec.mode) {
            Mode.STORE -> {
                val physStart = spec.dataOffset + startLogical
                val upSpec = dataSpec.buildUpon()
                    .setUri(cleanUri)
                    .setPosition(physStart)
                    .setLength(logicalLen)
                    .build()
                upstream.open(upSpec)
                remInCurrentBlock = logicalLen
                logicalLen
            }
            Mode.DEFLATE_32K -> {
                val startBlk = startLogical / BLOCK_DATA
                val inBlkOff = startLogical % BLOCK_DATA
                val physStart = spec.dataOffset + startBlk * BLOCK_STRIDE + BLOCK_HDR + inBlkOff

                val lastLogical = startLogical + logicalLen - 1L
                val endBlk = lastLogical / BLOCK_DATA
                val endInBlkOff = lastLogical % BLOCK_DATA
                val physLastByte = spec.dataOffset + endBlk * BLOCK_STRIDE + BLOCK_HDR + endInBlkOff
                val physLen = (physLastByte - physStart + 1L).coerceAtLeast(1L)

                val upSpec = dataSpec.buildUpon()
                    .setUri(cleanUri)
                    .setPosition(physStart)
                    .setLength(physLen)
                    .build()
                upstream.open(upSpec)
                remInCurrentBlock = minOf(BLOCK_DATA - inBlkOff, remainingLogical)
                logicalLen
            }
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remainingLogical <= 0L) return C.RESULT_END_OF_INPUT

        if (spec.mode == Mode.DEFLATE_32K && remInCurrentBlock <= 0L) {
            readFully(hdrBuf, 5)
            val bType = (hdrBuf[0].toInt() ushr 1) and 0x03
            val blockLen = (hdrBuf[1].toInt() and 0xFF) or ((hdrBuf[2].toInt() and 0xFF) shl 8)
            val blockNlen = (hdrBuf[3].toInt() and 0xFF) or ((hdrBuf[4].toInt() and 0xFF) shl 8)
            if (bType != 0 || ((blockLen xor blockNlen) and 0xFFFF) != 0xFFFF) {
                throw IOException("Invalid TBOX stored deflate block header at pos=$logicalPos")
            }
            if (blockLen == 0) return C.RESULT_END_OF_INPUT
            remInCurrentBlock = minOf(blockLen.toLong(), remainingLogical)
        }

        val toRead = minOf(length.toLong(), minOf(remInCurrentBlock, remainingLogical)).toInt()
        val n = upstream.read(buffer, offset, toRead)
        if (n == C.RESULT_END_OF_INPUT) {
            remainingLogical = 0L
            return C.RESULT_END_OF_INPUT
        }
        if (n > 0) {
            logicalPos += n
            remainingLogical -= n
            remInCurrentBlock -= n
        }
        return n
    }

    private fun readFully(dst: ByteArray, count: Int) {
        var got = 0
        while (got < count) {
            val r = upstream.read(dst, got, count - got)
            if (r == C.RESULT_END_OF_INPUT || r < 0) {
                throw EOFException("Unexpected EOF reading TBOX block header")
            }
            got += r
        }
    }

    override fun getUri(): Uri? = currentUri ?: upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        currentUri = null
        remainingLogical = 0L
        remInCurrentBlock = 0L
        upstream.close()
    }

    companion object {
        const val BLOCK_DATA = 32_768L
        const val BLOCK_HDR = 5L
        const val BLOCK_STRIDE = BLOCK_DATA + BLOCK_HDR

        fun formatFragment(mode: Mode, dataOffset: Long, uncompressedSize: Long): String {
            val m = if (mode == Mode.STORE) "store" else "d32k"
            return "#tbox=$m&off=$dataOffset&usize=$uncompressedSize"
        }

        fun parseSpec(rawUrl: String): Spec? {
            val hashIdx = rawUrl.indexOf("#tbox=")
            if (hashIdx < 0) return null
            val frag = rawUrl.substring(hashIdx + 1)
            val params = HashMap<String, String>()
            for (part in frag.split('&')) {
                val eq = part.indexOf('=')
                if (eq > 0) params[part.substring(0, eq)] = part.substring(eq + 1)
            }
            val mode = when (params["tbox"]) {
                "store" -> Mode.STORE
                "d32k" -> Mode.DEFLATE_32K
                else -> return null
            }
            val off = params["off"]?.toLongOrNull() ?: return null
            val usize = params["usize"]?.toLongOrNull() ?: return null
            if (off < 30L || usize <= 0L) return null
            return Spec(mode = mode, dataOffset = off, uncompressedSize = usize)
        }
    }
}
