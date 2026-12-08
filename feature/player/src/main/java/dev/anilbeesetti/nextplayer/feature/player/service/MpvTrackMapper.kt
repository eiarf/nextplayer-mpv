package dev.anilbeesetti.nextplayer.feature.player.service

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.Label
import androidx.media3.common.Metadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.metadata.Chapter
import dev.anilbeesetti.nextplayer.feature.player.model.VideoDynamicRange
import `is`.xyz.mpv.MPVNode

@OptIn(UnstableApi::class)
internal data class MpvTrackMapping(
    val tracks: Tracks,
    val videoTrackIds: List<Int>,
    val audioTrackIds: List<Int>,
    val subtitleTrackIds: List<Int>,
    val videoFormat: Format?,
    val audioFormat: Format?,
    val videoDynamicRange: VideoDynamicRange?,
    val chapters: List<Chapter>,
)

@OptIn(UnstableApi::class)
internal object MpvTrackMapper {

    fun map(
        trackListNode: MPVNode?,
        chapterListNode: MPVNode?,
        durationMs: Long,
        externalAudioOrder: List<String> = emptyList(),
        videoGamma: String? = null,
        videoPrimaries: String? = null,
        bitDepth: Int? = null,
    ): MpvTrackMapping {
        val chapters = parseChapters(
            chapterListNode,
            durationMs,
        )
        val rawTracks = trackListNode?.asArray()?.toList().orEmpty()

        val groups = mutableListOf<Tracks.Group>()
        val videoIds = mutableListOf<Int>()
        val audioIds = mutableListOf<Int>()
        val subIds = mutableListOf<Int>()
        var selectedVideoFormat: Format? = null
        var selectedAudioFormat: Format? = null
        var videoDynamicRange: VideoDynamicRange? = null
        var attachedChapters = false

        rawTracks.forEach { entry ->
            val map = entry.asMap() ?: return@forEach
            val type = map["type"]?.asString() ?: return@forEach
            val id = map["id"]?.asInt()?.toInt() ?: return@forEach
            val isSelected = map["selected"]?.asBoolean() == true
            val isDefault = map["default"]?.asBoolean() == true
            val isForced = map["forced"]?.asBoolean() == true
            val isExternal = map["external"]?.asBoolean() == true
            val externalFilename = map["external-filename"]?.asString()
            val title = map["title"]?.asString()
            val lang = map["lang"]?.asString()
            val codec = map["codec"]?.asString()
            val bitrate = map["demux-bitrate"]?.asInt()?.toInt() ?: Format.NO_VALUE

            var selectionFlags = 0
            if (isDefault) selectionFlags = selectionFlags or C.SELECTION_FLAG_DEFAULT
            if (isForced) selectionFlags = selectionFlags or C.SELECTION_FLAG_FORCED

            when (type) {
                "video" -> {
                    if (map["albumart"]?.asBoolean() == true || map["image"]?.asBoolean() == true) {
                        return@forEach
                    }
                    val width = map["demux-w"]?.asInt()?.toInt() ?: Format.NO_VALUE
                    val height = map["demux-h"]?.asInt()?.toInt() ?: Format.NO_VALUE
                    val fps: Float = map["demux-fps"]?.asDouble()?.toFloat()
                        ?: Format.NO_VALUE.toFloat()
                    val dvProfile = map["dolby-vision-profile"]?.asInt()
                    val mimeType = mapVideoMimeType(
                        codec,
                        dvProfile != null,
                    )
                    val colorInfo = buildColorInfo(
                        videoGamma,
                        videoPrimaries,
                        bitDepth,
                    )
                    val detectedRange = detectDynamicRange(
                        dvProfile != null,
                        videoGamma,
                    )

                    val metadata = if (!attachedChapters && chapters.isNotEmpty()) {
                        attachedChapters = true
                        Metadata(chapters)
                    } else {
                        null
                    }

                    val format = Format.Builder()
                        .setId("mpv:video:$id")
                        .setLabel(title)
                        .setLanguage(lang)
                        .setSampleMimeType(mimeType)
                        .setCodecs(codec)
                        .setWidth(width)
                        .setHeight(height)
                        .setFrameRate(fps)
                        .setAverageBitrate(bitrate)
                        .setColorInfo(colorInfo)
                        .setSelectionFlags(selectionFlags)
                        .setMetadata(metadata)
                        .build()

                    videoIds.add(id)
                    groups.add(
                        Tracks.Group(
                            TrackGroup(
                                "mpv_v_$id",
                                format,
                            ),
                            false,
                            intArrayOf(C.FORMAT_HANDLED),
                            booleanArrayOf(isSelected),
                        ),
                    )
                    if (isSelected || selectedVideoFormat == null) {
                        selectedVideoFormat = format
                        videoDynamicRange = detectedRange
                    }
                }

                "audio" -> {
                    val channels = map["demux-channel-count"]?.asInt()?.toInt()
                        ?: map["audio-channels"]?.asInt()?.toInt()
                        ?: Format.NO_VALUE
                    val sampleRate = map["demux-samplerate"]?.asInt()?.toInt() ?: Format.NO_VALUE
                    val mimeType = mapAudioMimeType(codec)
                    val extIndex = if (isExternal && externalFilename != null) {
                        externalAudioOrder.indexOf(externalFilename).takeIf { it >= 0 }
                    } else {
                        null
                    }
                    val formatId = if (extIndex != null) {
                        "${extIndex + 1}:mpv:audio:$id"
                    } else {
                        "mpv:audio:$id"
                    }

                    val format = Format.Builder()
                        .setId(formatId)
                        .setLabel(title)
                        .setLanguage(lang)
                        .setSampleMimeType(mimeType)
                        .setCodecs(codec)
                        .setChannelCount(channels)
                        .setSampleRate(sampleRate)
                        .setAverageBitrate(bitrate)
                        .setSelectionFlags(selectionFlags)
                        .build()

                    audioIds.add(id)
                    groups.add(
                        Tracks.Group(
                            TrackGroup(
                                "mpv_a_$id",
                                format,
                            ),
                            false,
                            intArrayOf(C.FORMAT_HANDLED),
                            booleanArrayOf(isSelected),
                        ),
                    )
                    if (isSelected) selectedAudioFormat = format
                }

                "sub" -> {
                    val mimeType = mapSubtitleMimeType(codec)
                    val format = Format.Builder()
                        .setId("mpv:sub:$id")
                        .setLabel(title)
                        .setLanguage(lang)
                        .setSampleMimeType(mimeType)
                        .setCodecs(codec)
                        .setSelectionFlags(selectionFlags)
                        .build()

                    subIds.add(id)
                    groups.add(
                        Tracks.Group(
                            TrackGroup(
                                "mpv_s_$id",
                                format,
                            ),
                            false,
                            intArrayOf(C.FORMAT_HANDLED),
                            booleanArrayOf(isSelected),
                        ),
                    )
                }
            }
        }

        if (!attachedChapters && chapters.isNotEmpty()) {
            val chapterFormat = Format.Builder()
                .setId("mpv:chapters")
                .setSampleMimeType(MimeTypes.APPLICATION_ID3)
                .setMetadata(Metadata(chapters))
                .build()
            groups.add(
                Tracks.Group(
                    TrackGroup(
                        "mpv_chapters",
                        chapterFormat,
                    ),
                    false,
                    intArrayOf(C.FORMAT_HANDLED),
                    booleanArrayOf(false),
                ),
            )
        }

        return MpvTrackMapping(
            tracks = Tracks(groups),
            videoTrackIds = videoIds,
            audioTrackIds = audioIds,
            subtitleTrackIds = subIds,
            videoFormat = selectedVideoFormat,
            audioFormat = selectedAudioFormat,
            videoDynamicRange = videoDynamicRange,
            chapters = chapters,
        )
    }

    private fun parseChapters(chapterListNode: MPVNode?, durationMs: Long): List<Chapter> {
        val rawChapters = chapterListNode?.asArray() ?: return emptyList()
        val parsed = rawChapters.mapNotNull { entry ->
            val map = entry.asMap() ?: return@mapNotNull null
            val timeSec = map["time"]?.asDouble() ?: return@mapNotNull null
            val title = map["title"]?.asString()
            val startMs = (timeSec * 1_000.0).toLong().coerceAtLeast(0L)
            startMs to title
        }.sortedBy { it.first }

        return parsed.mapIndexed { index, (startMs, title) ->
            val endMs = parsed.getOrNull(index + 1)?.first
                ?: if (durationMs > startMs) durationMs else C.TIME_UNSET
            Chapter.Builder()
                .setStartTimeMs(startMs)
                .setEndTimeMs(endMs)
                .apply {
                    title?.let {
                        setTitle(
                            Label(
                                null,
                                it,
                            ),
                        )
                    }
                }
                .build()
        }
    }

    private fun buildColorInfo(gamma: String?, primaries: String?, bitDepth: Int?): ColorInfo? {
        val colorTransfer = when (gamma?.lowercase()) {
            "pq", "st2084" -> C.COLOR_TRANSFER_ST2084
            "hlg" -> C.COLOR_TRANSFER_HLG
            "bt.1886", "bt.709", "srgb", "gamma2.2", "gamma2.8" -> C.COLOR_TRANSFER_SDR
            else -> Format.NO_VALUE
        }
        val colorSpace = when (primaries?.lowercase()) {
            "bt.2020" -> C.COLOR_SPACE_BT2020
            "bt.709" -> C.COLOR_SPACE_BT709
            "bt.601-525", "bt.601-625", "smpte-170m" -> C.COLOR_SPACE_BT601
            else -> Format.NO_VALUE
        }
        val lumaBitDepth = bitDepth ?: Format.NO_VALUE
        if (colorTransfer == Format.NO_VALUE &&
            colorSpace == Format.NO_VALUE &&
            lumaBitDepth == Format.NO_VALUE
        ) {
            return null
        }
        return ColorInfo.Builder()
            .setColorTransfer(colorTransfer)
            .setColorSpace(colorSpace)
            .setLumaBitdepth(lumaBitDepth)
            .build()
    }

    private fun detectDynamicRange(isDolbyVision: Boolean, gamma: String?): VideoDynamicRange {
        val g = gamma?.lowercase()
        if (isDolbyVision) {
            return when (g) {
                "pq", "st2084" -> VideoDynamicRange.DOLBY_VISION_WITH_PQ
                "hlg" -> VideoDynamicRange.DOLBY_VISION_WITH_HLG
                else -> VideoDynamicRange.DOLBY_VISION
            }
        }
        return when (g) {
            "pq", "st2084" -> VideoDynamicRange.PQ
            "hlg" -> VideoDynamicRange.HLG
            else -> VideoDynamicRange.SDR
        }
    }

    private fun mapVideoMimeType(codec: String?, isDolbyVision: Boolean): String {
        if (isDolbyVision) return MimeTypes.VIDEO_DOLBY_VISION
        return when (codec?.lowercase()) {
            "h264", "avc" -> MimeTypes.VIDEO_H264
            "hevc", "h265" -> MimeTypes.VIDEO_H265
            "av1", "libdav1d", "libaom-av1" -> MimeTypes.VIDEO_AV1
            "vp9" -> MimeTypes.VIDEO_VP9
            "vp8" -> MimeTypes.VIDEO_VP8
            "mpeg4", "mp4v" -> MimeTypes.VIDEO_MP4V
            "mpeg2video" -> MimeTypes.VIDEO_MPEG2
            "vc1" -> MimeTypes.VIDEO_VC1
            else -> MimeTypes.VIDEO_UNKNOWN
        }
    }

    private fun mapAudioMimeType(codec: String?): String = when (codec?.lowercase()) {
        "aac", "aac_latm" -> MimeTypes.AUDIO_AAC
        "ac3" -> MimeTypes.AUDIO_AC3
        "eac3" -> MimeTypes.AUDIO_E_AC3
        "truehd", "mlp" -> MimeTypes.AUDIO_TRUEHD
        "dts" -> MimeTypes.AUDIO_DTS
        "opus" -> MimeTypes.AUDIO_OPUS
        "vorbis" -> MimeTypes.AUDIO_VORBIS
        "flac" -> MimeTypes.AUDIO_FLAC
        "mp3", "mp3float" -> MimeTypes.AUDIO_MPEG
        "mp2" -> MimeTypes.AUDIO_MPEG_L2
        "alac" -> MimeTypes.AUDIO_ALAC
        "pcm_s16le", "pcm_s24le", "pcm_s32le", "pcm_f32le" -> MimeTypes.AUDIO_RAW
        else -> MimeTypes.AUDIO_UNKNOWN
    }

    private fun mapSubtitleMimeType(codec: String?): String = when (codec?.lowercase()) {
        "ass", "ssa" -> MimeTypes.TEXT_SSA
        "subrip", "srt" -> MimeTypes.APPLICATION_SUBRIP
        "webvtt", "vtt" -> MimeTypes.TEXT_VTT
        "mov_text" -> MimeTypes.APPLICATION_TX3G
        "hdmv_pgs_subtitle", "pgssub" -> MimeTypes.APPLICATION_PGS
        "dvd_subtitle", "dvdsub" -> MimeTypes.APPLICATION_VOBSUB
        else -> MimeTypes.APPLICATION_SUBRIP
    }
}
