package dev.anilbeesetti.nextplayer.feature.player.service

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import dev.anilbeesetti.nextplayer.feature.player.extensions.externalAudioIndex
import dev.anilbeesetti.nextplayer.feature.player.model.VideoDynamicRange
import `is`.xyz.mpv.MPVNode
import java.net.HttpURLConnection
import java.net.URL
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MpvEngineTest {

    @Test
    fun trackMapperMapsVideoAudioSubtitleAndChapters() {
        val trackList = MPVNode.ArrayNode(
            arrayOf(
                MPVNode.MapNode(
                    mapOf(
                        "id" to MPVNode.IntNode(1),
                        "type" to MPVNode.StringNode("video"),
                        "selected" to MPVNode.BooleanNode(true),
                        "codec" to MPVNode.StringNode("hevc"),
                        "demux-w" to MPVNode.IntNode(3840),
                        "demux-h" to MPVNode.IntNode(2160),
                        "demux-fps" to MPVNode.DoubleNode(23.976),
                    ),
                ),
                MPVNode.MapNode(
                    mapOf(
                        "id" to MPVNode.IntNode(2),
                        "type" to MPVNode.StringNode("audio"),
                        "selected" to MPVNode.BooleanNode(true),
                        "lang" to MPVNode.StringNode("jpn"),
                        "title" to MPVNode.StringNode("Japanese"),
                        "codec" to MPVNode.StringNode("aac"),
                        "demux-channel-count" to MPVNode.IntNode(2),
                        "demux-samplerate" to MPVNode.IntNode(48000),
                    ),
                ),
                MPVNode.MapNode(
                    mapOf(
                        "id" to MPVNode.IntNode(3),
                        "type" to MPVNode.StringNode("audio"),
                        "selected" to MPVNode.BooleanNode(false),
                        "external" to MPVNode.BooleanNode(true),
                        "external-filename" to MPVNode.StringNode("/tmp/dub.mka"),
                        "codec" to MPVNode.StringNode("opus"),
                    ),
                ),
                MPVNode.MapNode(
                    mapOf(
                        "id" to MPVNode.IntNode(4),
                        "type" to MPVNode.StringNode("sub"),
                        "selected" to MPVNode.BooleanNode(true),
                        "lang" to MPVNode.StringNode("ind"),
                        "title" to MPVNode.StringNode("Indonesian"),
                        "codec" to MPVNode.StringNode("ass"),
                    ),
                ),
            ),
        )
        val chapterList = MPVNode.ArrayNode(
            arrayOf(
                MPVNode.MapNode(
                    mapOf(
                        "time" to MPVNode.DoubleNode(0.0),
                        "title" to MPVNode.StringNode("Intro"),
                    ),
                ),
                MPVNode.MapNode(
                    mapOf(
                        "time" to MPVNode.DoubleNode(95.5),
                        "title" to MPVNode.StringNode("Main"),
                    ),
                ),
            ),
        )

        val mapped = MpvTrackMapper.map(
            trackListNode = trackList,
            chapterListNode = chapterList,
            durationMs = 3_600_000L,
            externalAudioOrder = listOf("/tmp/dub.mka"),
            videoGamma = "pq",
            videoPrimaries = "bt.2020",
            bitDepth = 10,
        )

        assertEquals(
            listOf(1),
            mapped.videoTrackIds,
        )
        assertEquals(
            listOf(
                2,
                3,
            ),
            mapped.audioTrackIds,
        )
        assertEquals(
            listOf(4),
            mapped.subtitleTrackIds,
        )
        assertEquals(
            VideoDynamicRange.PQ,
            mapped.videoDynamicRange,
        )
        assertEquals(
            MimeTypes.VIDEO_H265,
            mapped.videoFormat?.sampleMimeType,
        )
        assertEquals(
            3840,
            mapped.videoFormat?.width,
        )
        assertEquals(
            2160,
            mapped.videoFormat?.height,
        )
        assertEquals(
            C.COLOR_TRANSFER_ST2084,
            mapped.videoFormat?.colorInfo?.colorTransfer,
        )

        val audioGroups = mapped.tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        assertEquals(
            2,
            audioGroups.size,
        )
        assertTrue(audioGroups[0].isSelected)
        assertEquals(
            0,
            audioGroups[1].mediaTrackGroup.externalAudioIndex,
        )

        val subGroups = mapped.tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
        assertEquals(
            1,
            subGroups.size,
        )
        assertEquals(
            MimeTypes.TEXT_SSA,
            subGroups[0].getTrackFormat(0).sampleMimeType,
        )

        assertEquals(
            2,
            mapped.chapters.size,
        )
        assertEquals(
            0L,
            mapped.chapters[0].startTimeMs,
        )
        assertEquals(
            95_500L,
            mapped.chapters[0].endTimeMs,
        )
        assertEquals(
            "Main",
            mapped.chapters[1].title?.value,
        )
        assertEquals(
            3_600_000L,
            mapped.chapters[1].endTimeMs,
        )
    }

    @Test
    fun localMediaProxyServesFullAndByteRangeRequests() {
        val payload = ByteArray(1024) { (it % 251).toByte() }
        val proxy = LocalMediaProxy(
            DataSource.Factory { ByteArrayDataSource(payload) },
        )
        try {
            val streamUrl = proxy.urlFor(Uri.parse("smb://server/share/movie.mkv"))

            val fullConn = (URL(streamUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
            }
            assertEquals(
                200,
                fullConn.responseCode,
            )
            val fullBytes = fullConn.inputStream.use { it.readBytes() }
            assertArrayEquals(
                payload,
                fullBytes,
            )

            val rangeConn = (URL(streamUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty(
                    "Range",
                    "bytes=100-199",
                )
            }
            assertEquals(
                206,
                rangeConn.responseCode,
            )
            assertEquals(
                "bytes 100-199/1024",
                rangeConn.getHeaderField("Content-Range"),
            )
            val rangeBytes = rangeConn.inputStream.use { it.readBytes() }
            assertArrayEquals(
                payload.copyOfRange(
                    100,
                    200,
                ),
                rangeBytes,
            )

            val notFoundConn = (
                URL(streamUrl.substringBefore("?id=") + "?id=missing").openConnection()
                    as HttpURLConnection
                ).apply {
                requestMethod = "GET"
            }
            assertEquals(
                404,
                notFoundConn.responseCode,
            )
        } finally {
            proxy.close()
        }
    }
}
