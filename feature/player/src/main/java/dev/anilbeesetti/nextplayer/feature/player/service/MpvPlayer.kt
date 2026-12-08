package dev.anilbeesetti.nextplayer.feature.player.service

import android.content.BroadcastReceiver
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes as PlatformAudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import dev.anilbeesetti.nextplayer.core.common.Logger
import dev.anilbeesetti.nextplayer.core.media.network.NetworkUri
import dev.anilbeesetti.nextplayer.core.model.Font
import dev.anilbeesetti.nextplayer.core.model.PlayerPreferences
import dev.anilbeesetti.nextplayer.feature.player.extensions.externalAudio
import dev.anilbeesetti.nextplayer.feature.player.model.DecoderMode
import dev.anilbeesetti.nextplayer.feature.player.model.VideoDynamicRange
import dev.anilbeesetti.nextplayer.feature.player.utils.apiHeaders
import `is`.xyz.mpv.MPV
import `is`.xyz.mpv.MPVNode
import `is`.xyz.mpv.Utils
import java.io.File
import java.util.UUID

@OptIn(UnstableApi::class)
internal class MpvPlayer(
    private val context: Context,
    private val localMediaProxy: LocalMediaProxy,
    initialPreferences: PlayerPreferences,
    private val onDecoderStateChanged: () -> Unit,
    private val onVideoSizeChangedExternal: (VideoSize) -> Unit = {},
) : SimpleBasePlayer(Looper.getMainLooper()) {

    private data class PlaylistEntry(
        val uid: String = UUID.randomUUID().toString(),
        val mediaItem: MediaItem,
        val durationUs: Long = mediaItem.mediaMetadata.durationMs
            ?.takeIf { it > 0 }?.times(1_000L) ?: C.TIME_UNSET,
        val tracks: Tracks = Tracks.EMPTY,
        val isSeekable: Boolean = true,
    )

    private data class PendingLoad(
        val entryUid: String,
        val item: MediaItem,
        val startPositionMs: Long,
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val mpv: MPV
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var entries = mutableListOf<PlaylistEntry>()
    private var currentIndex: Int = C.INDEX_UNSET
    private var playlistMetadata: MediaMetadata = MediaMetadata.EMPTY

    private var playbackState: Int = Player.STATE_IDLE
    private var playWhenReadyState: Boolean = false
    private var playWhenReadyReason: Int = Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST
    private var isLoadingState: Boolean = false
    private var playbackError: PlaybackException? = null
    private var repeatModeState: Int = Player.REPEAT_MODE_OFF
    private var shuffleModeState: Boolean = false
    private var pauseAtEndOfMediaItemsState: Boolean = false
    private var playbackParams: PlaybackParameters = PlaybackParameters.DEFAULT
    private var trackSelectionParams: TrackSelectionParameters = TrackSelectionParameters.DEFAULT
    private var audioAttrs: AudioAttributes = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
        .build()
    private var volumeState: Float = 1f
    private var videoSizeState: VideoSize = VideoSize.UNKNOWN
    private var surfaceSizeState: Size = Size.UNKNOWN
    private var newlyRenderedFrame: Boolean = false

    private var anchoredPositionMs: Long = 0L
    private var positionSupplier: PositionSupplier = PositionSupplier.ZERO
    private var bufferedPositionMs: Long = 0L
    private var bufferedDurationMs: Long = 0L
    private var pendingDiscontinuity: Pair<Int, Long>? = null

    private var attachedSurface: Surface? = null
    private var lastSurfaceWidth: Int = 0
    private var lastSurfaceHeight: Int = 0
    private var savedVid: String? = null
    private var pendingLoad: PendingLoad? = null
    private var activeEntryUid: String? = null
    private var currentFileLoaded: Boolean = false
    private var hasActiveMpvFile: Boolean = false
    private var ignoreNextEndFileCount: Int = 0
    private var lastSeekStartTimeMs: Long = C.TIME_UNSET
    private var isReleased: Boolean = false

    private val voInUse = "gpu"
    private var isScrubbing: Boolean = false
    private var skipSilence: Boolean = false
    private var subtitleDelayMs: Long = 0L
    private var subtitleSpeedValue: Float = 1f
    private var loudnessGainMb: Int = 0
    private var requireAudioFocus: Boolean = initialPreferences.requireAudioFocus
    private var pauseOnNoisy: Boolean = initialPreferences.pauseOnHeadsetDisconnect
    private var subtitleEncoding: String = initialPreferences.subtitleTextEncoding

    var requestedVideoDecoderMode: DecoderMode = DecoderMode.AUTO
        private set
    var requestedAudioDecoderMode: DecoderMode = DecoderMode.AUTO
        private set
    var hdrEnabled: Boolean = true
        private set
    var videoDynamicRange: VideoDynamicRange? = null
        private set

    private var activeVideoTrackIds: List<Int> = emptyList()
    private var activeAudioTrackIds: List<Int> = emptyList()
    private var activeSubtitleTrackIds: List<Int> = emptyList()
    private var currentVideoFormat: Format? = null
    private var currentAudioFormat: Format? = null
    private val externalAudioPaths = mutableListOf<String>()
    private var latestTrackListNode: MPVNode? = null
    private var latestChapterListNode: MPVNode? = null
    private var videoGamma: String? = null
    private var videoPrimaries: String? = null
    private var videoBitDepth: Int? = null
    private var hwdecCurrent: String? = null
    private var pausedForCache: Boolean = false

    private var audioFocusRequest: AudioFocusRequest? = null
    private var resumeOnFocusGain: Boolean = false
    private var noisyReceiverRegistered: Boolean = false

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && pauseOnNoisy) {
                mainHandler.post {
                    if (!isReleased && playWhenReadyState) {
                        playWhenReady = false
                    }
                }
            }
        }
    }

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        mainHandler.post {
            if (isReleased) return@post
            when (focusChange) {
                AudioManager.AUDIOFOCUS_LOSS,
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                -> {
                    val wasPlaying = playWhenReadyState
                    if (wasPlaying) {
                        resumeOnFocusGain = focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                        applyPlayWhenReadyInternal(
                            newPlayWhenReady = false,
                            reason = Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS,
                            abandonFocus = focusChange == AudioManager.AUDIOFOCUS_LOSS,
                        )
                    }
                }

                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    mpv.setPropertyDouble(
                        "volume",
                        currentBaseVolume() * 0.4,
                    )
                }

                AudioManager.AUDIOFOCUS_GAIN -> {
                    mpv.setPropertyDouble(
                        "volume",
                        currentBaseVolume(),
                    )
                    if (resumeOnFocusGain) {
                        resumeOnFocusGain = false
                        applyPlayWhenReadyInternal(
                            newPlayWhenReady = true,
                            reason = Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST,
                            abandonFocus = false,
                        )
                    }
                }
            }
        }
    }

    private val mpvObserver = object : MPV.EventObserver {
        override fun eventProperty(property: String) = Unit

        override fun eventProperty(property: String, value: Long) {
            mainHandler.post {
                if (isReleased) return@post
                when (property) {
                    "video-params/w", "video-params/h", "video-params/rotate" -> refreshVideoSize()
                }
            }
        }

        override fun eventProperty(property: String, value: Boolean) {
            mainHandler.post {
                if (isReleased) return@post
                when (property) {
                    "pause" -> {
                        val isPlayingNow = !value
                        if (playWhenReadyState != isPlayingNow && currentFileLoaded) {
                            playWhenReadyState = isPlayingNow
                            updatePositionAnchor(anchoredPositionMs)
                            invalidateState()
                        }
                    }

                    "paused-for-cache" -> {
                        pausedForCache = value
                        if (currentFileLoaded) {
                            playbackState =
                                if (value) Player.STATE_BUFFERING else Player.STATE_READY
                            isLoadingState = value
                            updatePositionAnchor(anchoredPositionMs)
                            invalidateState()
                        }
                    }

                    "eof-reached" -> {
                        if (value && currentFileLoaded) {
                            handleReachedEndOfFile()
                        }
                    }
                }
            }
        }

        override fun eventProperty(property: String, value: String) {
            mainHandler.post {
                if (isReleased) return@post
                when (property) {
                    "hwdec-current" -> {
                        hwdecCurrent = value.ifBlank { null }
                        onDecoderStateChanged()
                    }

                    "video-params/gamma" -> {
                        videoGamma = value.ifBlank { null }
                        rebuildTracks()
                    }

                    "video-params/primaries" -> {
                        videoPrimaries = value.ifBlank { null }
                        rebuildTracks()
                    }

                    "video-params/pixelformat" -> {
                        videoBitDepth = inferBitDepth(value)
                        rebuildTracks()
                    }
                }
            }
        }

        override fun eventProperty(property: String, value: Double) {
            mainHandler.post {
                if (isReleased) return@post
                when (property) {
                    "time-pos" -> {
                        if (!value.isNaN() && value >= 0) {
                            val posMs = (value * 1_000.0).toLong()
                            updatePositionAnchor(posMs)
                            invalidateState()
                        }
                    }

                    "duration" -> {
                        if (!value.isNaN() && value > 0 && currentIndex in entries.indices) {
                            val durationUs = (value * 1_000_000.0).toLong()
                            val current = entries[currentIndex]
                            if (current.durationUs != durationUs) {
                                entries[currentIndex] = current.copy(
                                    durationUs = durationUs,
                                    isSeekable = true,
                                )
                                invalidateState()
                            }
                        }
                    }

                    "demuxer-cache-duration" -> {
                        if (!value.isNaN() && value >= 0) {
                            bufferedDurationMs = (value * 1_000.0).toLong()
                            bufferedPositionMs = (anchoredPositionMs + bufferedDurationMs)
                            invalidateState()
                        }
                    }

                    "speed" -> {
                        if (!value.isNaN() && value > 0) {
                            val speed = value.toFloat()
                            if (playbackParams.speed != speed) {
                                playbackParams = playbackParams.withSpeed(speed)
                                updatePositionAnchor(anchoredPositionMs)
                                invalidateState()
                            }
                        }
                    }

                    "sub-delay" -> {
                        if (!value.isNaN()) {
                            subtitleDelayMs = (value * 1_000.0).toLong()
                        }
                    }

                    "sub-speed" -> {
                        if (!value.isNaN() && value > 0) {
                            subtitleSpeedValue = value.toFloat()
                        }
                    }
                }
            }
        }

        override fun eventProperty(property: String, value: MPVNode) {
            mainHandler.post {
                if (isReleased) return@post
                when (property) {
                    "track-list" -> {
                        latestTrackListNode = value
                        rebuildTracks()
                    }

                    "chapter-list" -> {
                        latestChapterListNode = value
                        rebuildTracks()
                    }
                }
            }
        }

        override fun event(eventId: Int, data: MPVNode) {
            mainHandler.post {
                if (isReleased) return@post
                when (eventId) {
                    MPV.mpvEvent.MPV_EVENT_START_FILE -> {
                        currentFileLoaded = false
                        playbackError = null
                        isLoadingState = true
                        playbackState = Player.STATE_BUFFERING
                        invalidateState()
                    }

                    MPV.mpvEvent.MPV_EVENT_FILE_LOADED -> onMpvFileLoaded()

                    MPV.mpvEvent.MPV_EVENT_VIDEO_RECONFIG -> {
                        refreshVideoSize()
                        newlyRenderedFrame = true
                        invalidateState()
                    }

                    MPV.mpvEvent.MPV_EVENT_PLAYBACK_RESTART -> {
                        isLoadingState = false
                        if (currentFileLoaded && !pausedForCache) {
                            playbackState = Player.STATE_READY
                        }
                        newlyRenderedFrame = true
                        invalidateState()
                    }

                    MPV.mpvEvent.MPV_EVENT_END_FILE -> {
                        hasActiveMpvFile = false
                        if (ignoreNextEndFileCount > 0) {
                            ignoreNextEndFileCount--
                            return@post
                        }
                        if (!currentFileLoaded && playbackState != Player.STATE_IDLE) {
                            playbackError = PlaybackException(
                                "mpv failed to open media",
                                null,
                                PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                            )
                            isLoadingState = false
                            playbackState = Player.STATE_IDLE
                            invalidateState()
                        }
                    }
                }
            }
        }
    }

    init {
        Utils.copyAssets(context)
        val configDir = context.filesDir.path
        val cacheDir = context.cacheDir.path
        File(
            cacheDir,
            "fonts",
        ).mkdirs()

        mpv = MPV(
            context,
            configDir,
            cacheDir,
        )
        initMpvOptions(
            configDir,
            cacheDir,
        )
        observeMpvProperties()
        mpv.addObserver(mpvObserver)

        applyPreferences(initialPreferences)
        ContextCompat.registerReceiver(
            context,
            noisyReceiver,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        noisyReceiverRegistered = true
    }

    private fun initMpvOptions(configDir: String, cacheDir: String) {
        mpv.setOptionString(
            "vo",
            voInUse,
        )
        mpv.setOptionString(
            "profile",
            "fast",
        )
        mpv.setOptionString(
            "hwdec",
            "auto",
        )
        mpv.setOptionString(
            "msg-level",
            "all=warn",
        )
        mpv.setOptionString(
            "idle",
            "yes",
        )
        mpv.setOptionString(
            "keep-open",
            "yes",
        )
        mpv.setOptionString(
            "force-window",
            "no",
        )
        mpv.setOptionString(
            "tls-verify",
            "yes",
        )
        mpv.setOptionString(
            "tls-ca-file",
            "$configDir/cacert.pem",
        )

        val cacheMegs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) 64 else 32
        mpv.setOptionString(
            "demuxer-max-bytes",
            "${cacheMegs * 1024 * 1024}",
        )
        mpv.setOptionString(
            "demuxer-max-back-bytes",
            "${cacheMegs * 1024 * 1024}",
        )

        mpv.setOptionString(
            "vd-lavc-film-grain",
            "cpu",
        )
        mpv.setOptionString(
            "volume-max",
            "300",
        )
        mpv.setOptionString(
            "sub-fonts-dir",
            "$cacheDir/fonts/",
        )
        mpv.setOptionString(
            "hr-seek",
            "yes",
        )
        mpv.setOptionString(
            "hr-seek-framedrop",
            "yes",
        )
        mpv.setOptionString(
            "video-sync",
            "audio",
        )
        mpv.setOptionString(
            "target-colorspace-hint",
            "yes",
        )
    }

    private fun observeMpvProperties() {
        mpv.observeProperty(
            "pause",
            MPV.mpvFormat.MPV_FORMAT_FLAG,
        )
        mpv.observeProperty(
            "paused-for-cache",
            MPV.mpvFormat.MPV_FORMAT_FLAG,
        )
        mpv.observeProperty(
            "eof-reached",
            MPV.mpvFormat.MPV_FORMAT_FLAG,
        )
        mpv.observeProperty(
            "time-pos",
            MPV.mpvFormat.MPV_FORMAT_DOUBLE,
        )
        mpv.observeProperty(
            "duration",
            MPV.mpvFormat.MPV_FORMAT_DOUBLE,
        )
        mpv.observeProperty(
            "demuxer-cache-duration",
            MPV.mpvFormat.MPV_FORMAT_DOUBLE,
        )
        mpv.observeProperty(
            "speed",
            MPV.mpvFormat.MPV_FORMAT_DOUBLE,
        )
        mpv.observeProperty(
            "video-params/w",
            MPV.mpvFormat.MPV_FORMAT_INT64,
        )
        mpv.observeProperty(
            "video-params/h",
            MPV.mpvFormat.MPV_FORMAT_INT64,
        )
        mpv.observeProperty(
            "video-params/rotate",
            MPV.mpvFormat.MPV_FORMAT_INT64,
        )
        mpv.observeProperty(
            "video-params/gamma",
            MPV.mpvFormat.MPV_FORMAT_STRING,
        )
        mpv.observeProperty(
            "video-params/primaries",
            MPV.mpvFormat.MPV_FORMAT_STRING,
        )
        mpv.observeProperty(
            "video-params/pixelformat",
            MPV.mpvFormat.MPV_FORMAT_STRING,
        )
        mpv.observeProperty(
            "hwdec-current",
            MPV.mpvFormat.MPV_FORMAT_STRING,
        )
        mpv.observeProperty(
            "track-list",
            MPV.mpvFormat.MPV_FORMAT_NODE,
        )
        mpv.observeProperty(
            "chapter-list",
            MPV.mpvFormat.MPV_FORMAT_NODE,
        )
        mpv.observeProperty(
            "sub-delay",
            MPV.mpvFormat.MPV_FORMAT_DOUBLE,
        )
        mpv.observeProperty(
            "sub-speed",
            MPV.mpvFormat.MPV_FORMAT_DOUBLE,
        )
    }

    override fun getState(): State {
        val currentDiscontinuity = pendingDiscontinuity
        pendingDiscontinuity = null

        val items = entries.map { entry ->
            MediaItemData.Builder(entry.uid)
                .setMediaItem(entry.mediaItem)
                .setMediaMetadata(entry.mediaItem.mediaMetadata)
                .setDurationUs(entry.durationUs)
                .setIsSeekable(entry.isSeekable)
                .setTracks(entry.tracks)
                .build()
        }

        val builder = State.Builder()
            .setAvailableCommands(AVAILABLE_COMMANDS)
            .setPlaylist(items)
            .setPlaylistMetadata(playlistMetadata)
            .setCurrentMediaItemIndex(
                if (currentIndex in entries.indices) currentIndex else C.INDEX_UNSET,
            )
            .setPlaybackState(playbackState)
            .setPlayWhenReady(
                playWhenReadyState,
                playWhenReadyReason,
            )
            .setIsLoading(isLoadingState)
            .setPlayerError(playbackError)
            .setRepeatMode(repeatModeState)
            .setShuffleModeEnabled(shuffleModeState)
            .setPlaybackParameters(playbackParams)
            .setTrackSelectionParameters(trackSelectionParams)
            .setAudioAttributes(audioAttrs)
            .setVolume(volumeState)
            .setVideoSize(videoSizeState)
            .setSurfaceSize(surfaceSizeState)
            .setNewlyRenderedFirstFrame(newlyRenderedFrame)
            .setContentPositionMs(positionSupplier)
            .setContentBufferedPositionMs { bufferedPositionMs }
            .setTotalBufferedDurationMs { bufferedDurationMs }

        if (currentDiscontinuity != null) {
            builder.setPositionDiscontinuity(
                currentDiscontinuity.first,
                currentDiscontinuity.second,
            )
        }
        newlyRenderedFrame = false
        return builder.build()
    }

    override fun handleSetMediaItems(
        mediaItems: List<MediaItem>,
        startIndex: Int,
        startPositionMs: Long,
    ): ListenableFuture<*> {
        entries = mediaItems.map { PlaylistEntry(mediaItem = it) }.toMutableList()
        currentIndex = if (entries.isEmpty()) {
            C.INDEX_UNSET
        } else {
            startIndex.coerceIn(
                0,
                entries.lastIndex,
            )
        }
        val initialPos = startPositionMs.takeIf { it != C.TIME_UNSET && it >= 0L } ?: 0L
        updatePositionAnchor(initialPos)
        playbackError = null
        activeEntryUid = null
        currentFileLoaded = false
        if (entries.isEmpty()) {
            stopMpvPlayback()
            playbackState = Player.STATE_IDLE
        } else {
            lastSeekStartTimeMs = initialPos
            loadEntryAt(
                currentIndex,
                initialPos,
            )
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleAddMediaItems(
        index: Int,
        mediaItems: List<MediaItem>,
    ): ListenableFuture<*> {
        val insertIndex = index.coerceIn(
            0,
            entries.size,
        )
        val newEntries = mediaItems.map { PlaylistEntry(mediaItem = it) }
        val wasEmpty = entries.isEmpty()
        entries.addAll(
            insertIndex,
            newEntries,
        )
        if (wasEmpty && entries.isNotEmpty()) {
            currentIndex = 0
        } else if (currentIndex >= insertIndex) {
            currentIndex += newEntries.size
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleMoveMediaItems(
        fromIndex: Int,
        toIndex: Int,
        newIndex: Int,
    ): ListenableFuture<*> {
        if (fromIndex !in entries.indices || toIndex > entries.size || fromIndex >= toIndex) {
            return Futures.immediateVoidFuture()
        }
        val moved = entries.subList(
            fromIndex,
            toIndex,
        ).toList()
        val currentUid = entries.getOrNull(currentIndex)?.uid
        entries.subList(
            fromIndex,
            toIndex,
        ).clear()
        val adjustedNewIndex = newIndex.coerceIn(
            0,
            entries.size,
        )
        entries.addAll(
            adjustedNewIndex,
            moved,
        )
        currentIndex = entries.indexOfFirst { it.uid == currentUid }.takeIf { it >= 0 }
            ?: C.INDEX_UNSET
        return Futures.immediateVoidFuture()
    }

    override fun handleReplaceMediaItems(
        fromIndex: Int,
        toIndex: Int,
        mediaItems: List<MediaItem>,
    ): ListenableFuture<*> {
        val safeFrom = fromIndex.coerceIn(
            0,
            entries.size,
        )
        val safeTo = toIndex.coerceIn(
            safeFrom,
            entries.size,
        )
        val oldSlice = entries.subList(
            safeFrom,
            safeTo,
        ).toList()
        val oldCurrent = entries.getOrNull(currentIndex)

        val replacements = mediaItems.mapIndexed { offset, item ->
            val oldEntry = oldSlice.getOrNull(offset)
            val sameUri = oldEntry != null &&
                oldEntry.mediaItem.localConfiguration?.uri == item.localConfiguration?.uri
            if (sameUri && oldEntry != null) {
                oldEntry.copy(
                    mediaItem = item,
                    durationUs = item.mediaMetadata.durationMs?.takeIf { it > 0 }?.times(1_000L)
                        ?: oldEntry.durationUs,
                )
            } else {
                PlaylistEntry(mediaItem = item)
            }
        }

        entries.subList(
            safeFrom,
            safeTo,
        ).clear()
        entries.addAll(
            safeFrom,
            replacements,
        )

        if (currentIndex in safeFrom until safeTo) {
            val newCurrent = entries.getOrNull(currentIndex)
            if (newCurrent != null && oldCurrent != null &&
                newCurrent.mediaItem.localConfiguration?.uri !=
                oldCurrent.mediaItem.localConfiguration?.uri
            ) {
                loadEntryAt(
                    currentIndex,
                    0L,
                )
            }
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleRemoveMediaItems(fromIndex: Int, toIndex: Int): ListenableFuture<*> {
        val safeFrom = fromIndex.coerceIn(
            0,
            entries.size,
        )
        val safeTo = toIndex.coerceIn(
            safeFrom,
            entries.size,
        )
        if (safeFrom >= safeTo) return Futures.immediateVoidFuture()

        val removingCurrent = currentIndex in safeFrom until safeTo
        val currentUid = entries.getOrNull(currentIndex)?.uid
        entries.subList(
            safeFrom,
            safeTo,
        ).clear()

        if (entries.isEmpty()) {
            currentIndex = C.INDEX_UNSET
            stopMpvPlayback()
            playbackState = Player.STATE_IDLE
        } else if (removingCurrent) {
            currentIndex = safeFrom.coerceAtMost(entries.lastIndex)
            loadEntryAt(
                currentIndex,
                0L,
            )
        } else {
            currentIndex = entries.indexOfFirst { it.uid == currentUid }.takeIf { it >= 0 }
                ?: C.INDEX_UNSET
        }
        return Futures.immediateVoidFuture()
    }

    override fun handlePrepare(): ListenableFuture<*> {
        if (entries.isEmpty()) {
            playbackState = Player.STATE_ENDED
            return Futures.immediateVoidFuture()
        }
        val index = if (currentIndex in entries.indices) currentIndex else 0
        currentIndex = index
        val entry = entries[index]
        if (activeEntryUid != entry.uid ||
            (!currentFileLoaded && pendingLoad?.entryUid != entry.uid)
        ) {
            loadEntryAt(
                index,
                anchoredPositionMs,
            )
        } else if (playbackState == Player.STATE_IDLE) {
            playbackState = if (currentFileLoaded) Player.STATE_READY else Player.STATE_BUFFERING
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleStop(): ListenableFuture<*> {
        stopMpvPlayback()
        playbackState = Player.STATE_IDLE
        isLoadingState = false
        currentFileLoaded = false
        activeEntryUid = null
        pendingLoad = null
        abandonAudioFocus()
        return Futures.immediateVoidFuture()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        if (playWhenReady && playbackState == Player.STATE_ENDED && entries.isNotEmpty()) {
            // Replay from beginning when user presses play at end
            seekToMpvPosition(
                0L,
                precise = true,
            )
            playbackState = Player.STATE_READY
        }
        applyPlayWhenReadyInternal(
            newPlayWhenReady = playWhenReady,
            reason = Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST,
            abandonFocus = !playWhenReady,
        )
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(
        mediaItemIndex: Int,
        positionMs: Long,
        seekCommand: Int,
    ): ListenableFuture<*> {
        if (entries.isEmpty()) return Futures.immediateVoidFuture()
        val targetIndex = if (mediaItemIndex == C.INDEX_UNSET) {
            currentIndex.coerceIn(
                0,
                entries.lastIndex,
            )
        } else {
            mediaItemIndex.coerceIn(
                0,
                entries.lastIndex,
            )
        }
        val targetPosMs = positionMs.takeIf { it != C.TIME_UNSET && it >= 0L } ?: 0L

        if (targetIndex != currentIndex) {
            currentIndex = targetIndex
            updatePositionAnchor(targetPosMs)
            loadEntryAt(
                targetIndex,
                targetPosMs,
            )
        } else {
            updatePositionAnchor(targetPosMs)
            seekToMpvPosition(
                targetPosMs,
                precise = !isScrubbing,
            )
            if (playbackState == Player.STATE_ENDED) {
                playbackState = Player.STATE_READY
            }
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleSetRepeatMode(repeatMode: Int): ListenableFuture<*> {
        repeatModeState = repeatMode
        return Futures.immediateVoidFuture()
    }

    override fun handleSetShuffleModeEnabled(shuffleModeEnabled: Boolean): ListenableFuture<*> {
        shuffleModeState = shuffleModeEnabled
        return Futures.immediateVoidFuture()
    }

    override fun handleSetPlaybackParameters(
        playbackParameters: PlaybackParameters,
    ): ListenableFuture<*> {
        val clampedSpeed = playbackParameters.speed.coerceIn(
            0.1f,
            8.0f,
        )
        playbackParams = playbackParameters.withSpeed(clampedSpeed)
        mpv.setPropertyDouble(
            "speed",
            clampedSpeed.toDouble(),
        )
        updatePositionAnchor(anchoredPositionMs)
        return Futures.immediateVoidFuture()
    }

    override fun handleSetTrackSelectionParameters(
        trackSelectionParameters: TrackSelectionParameters,
    ): ListenableFuture<*> {
        val prev = this.trackSelectionParams
        this.trackSelectionParams = trackSelectionParameters

        applyTrackSelectionChanges(
            prev,
            trackSelectionParameters,
        )
        return Futures.immediateVoidFuture()
    }

    override fun handleSetPlaylistMetadata(playlistMetadata: MediaMetadata): ListenableFuture<*> {
        this.playlistMetadata = playlistMetadata
        return Futures.immediateVoidFuture()
    }

    override fun handleSetAudioAttributes(
        audioAttributes: AudioAttributes,
        handleAudioFocus: Boolean,
    ): ListenableFuture<*> {
        this.audioAttrs = audioAttributes
        this.requireAudioFocus = handleAudioFocus
        if (!handleAudioFocus) abandonAudioFocus()
        return Futures.immediateVoidFuture()
    }

    override fun handleSetVolume(volume: Float): ListenableFuture<*> {
        this.volumeState = volume.coerceIn(
            0f,
            1f,
        )
        mpv.setPropertyDouble(
            "volume",
            currentBaseVolume(),
        )
        return Futures.immediateVoidFuture()
    }

    override fun handleSetVideoOutput(videoOutput: Any): ListenableFuture<*> {
        val surface = when (videoOutput) {
            is Surface -> videoOutput

            is SurfaceHolder -> {
                val frame = videoOutput.surfaceFrame
                if (frame.width() > 0 && frame.height() > 0) {
                    lastSurfaceWidth = frame.width()
                    lastSurfaceHeight = frame.height()
                }
                videoOutput.surface
            }

            is SurfaceView -> {
                if (videoOutput.width > 0 && videoOutput.height > 0) {
                    lastSurfaceWidth = videoOutput.width
                    lastSurfaceHeight = videoOutput.height
                }
                videoOutput.holder.surface
            }

            else -> null
        }
        if (surface != null && surface.isValid) {
            attachSurfaceInternal(surface)
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleClearVideoOutput(videoOutput: Any?): ListenableFuture<*> {
        detachSurfaceInternal()
        return Futures.immediateVoidFuture()
    }

    override fun handleRelease(): ListenableFuture<*> {
        if (!isReleased) {
            isReleased = true
            if (noisyReceiverRegistered) {
                runCatching { context.unregisterReceiver(noisyReceiver) }
                noisyReceiverRegistered = false
            }
            abandonAudioFocus()
            mpv.removeObserver(mpvObserver)
            runCatching { mpv.detachSurface() }
            runCatching { mpv.close() }
        }
        return Futures.immediateVoidFuture()
    }

    fun setSurfaceSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        lastSurfaceWidth = width
        lastSurfaceHeight = height
        surfaceSizeState = Size(
            width,
            height,
        )
        if (attachedSurface != null) {
            mpv.setPropertyString(
                "android-surface-size",
                "${width}x$height",
            )
        }
        invalidateState()
    }

    fun setPauseAtEndOfMediaItems(pauseAtEnd: Boolean) {
        pauseAtEndOfMediaItemsState = pauseAtEnd
    }

    fun setScrubbingModeEnabled(enabled: Boolean) {
        if (isScrubbing == enabled) return
        isScrubbing = enabled
        if (!enabled && currentFileLoaded) {
            // Land on exact frame when user finishes scrubbing
            seekToMpvPosition(
                anchoredPositionMs,
                precise = true,
            )
        }
    }

    fun setSkipSilenceEnabled(enabled: Boolean) {
        if (skipSilence == enabled) return
        skipSilence = enabled
        if (enabled) {
            mpv.command(
                "af",
                "add",
                "@skipsilence:silenceremove=stop_periods=-1:stop_duration=0.3:stop_threshold=-40dB",
            )
        } else {
            mpv.command(
                "af",
                "remove",
                "@skipsilence",
            )
        }
    }

    fun getSkipSilenceEnabled(): Boolean = skipSilence

    fun setSubtitleDelayMillis(delayMillis: Long) {
        subtitleDelayMs = delayMillis
        mpv.setPropertyDouble(
            "sub-delay",
            delayMillis / 1_000.0,
        )
    }

    fun getSubtitleDelayMillis(): Long = subtitleDelayMs

    fun setSubtitleSpeedMultiplier(speed: Float) {
        val safeSpeed = speed.takeIf { it.isFinite() && it > 0f } ?: 1f
        subtitleSpeedValue = safeSpeed
        mpv.setPropertyDouble(
            "sub-speed",
            safeSpeed.toDouble(),
        )
    }

    fun getSubtitleSpeedMultiplier(): Float = subtitleSpeedValue

    fun setLoudnessGain(gainMb: Int) {
        loudnessGainMb = gainMb.coerceAtLeast(0)
        mpv.setPropertyDouble(
            "volume",
            currentBaseVolume(),
        )
    }

    fun getLoudnessGain(): Int = loudnessGainMb

    fun setVideoDecoderMode(mode: DecoderMode) {
        requestedVideoDecoderMode = mode
        val hwdec = when (mode) {
            DecoderMode.AUTO -> "auto"
            DecoderMode.HARDWARE -> "mediacodec-copy"
            DecoderMode.HW_PLUS -> "mediacodec"
            DecoderMode.FFMPEG -> "no"
        }
        mpv.setPropertyString(
            "hwdec",
            hwdec,
        )
        onDecoderStateChanged()
    }

    fun setAudioDecoderMode(mode: DecoderMode) {
        requestedAudioDecoderMode = mode
        onDecoderStateChanged()
    }

    fun setHdrToneMappingEnabled(enabled: Boolean) {
        hdrEnabled = enabled
        mpv.setPropertyString(
            "target-colorspace-hint",
            if (enabled) "yes" else "no",
        )
        onDecoderStateChanged()
    }

    fun activeVideoDecoderMode(): DecoderMode = when (hwdecCurrent?.lowercase()) {
        "mediacodec" -> DecoderMode.HW_PLUS

        "mediacodec-copy" -> DecoderMode.HARDWARE

        "no", null, "" -> {
            if (requestedVideoDecoderMode == DecoderMode.FFMPEG) {
                DecoderMode.FFMPEG
            } else {
                DecoderMode.HARDWARE
            }
        }

        else -> DecoderMode.HARDWARE
    }

    fun activeVideoDecoderName(): String? {
        val hw = hwdecCurrent?.takeIf { it.isNotBlank() && it != "no" }
        val codec = currentVideoFormat?.codecs
        return when {
            hw != null && codec != null -> "mpv-$hw ($codec)"
            hw != null -> "mpv-$hw"
            codec != null -> "mpv-sw ($codec)"
            else -> null
        }
    }

    fun activeAudioDecoderName(): String? {
        val codec = currentAudioFormat?.codecs
        return codec?.let { "mpv-ffmpeg ($it)" }
    }

    fun buildPlaybackStats(): PlaybackStats {
        val dropped = mpv.getPropertyInt("frame-drop-count")
        val decoderDropped = mpv.getPropertyInt("decoder-frame-drop-count")
        val totalDropped = when {
            dropped != null && decoderDropped != null -> dropped + decoderDropped
            else -> dropped ?: decoderDropped
        }
        val videoFps = mpv.getPropertyDouble("estimated-vf-fps")?.toFloat()
            ?: currentVideoFormat?.frameRate
            ?: Format.NO_VALUE.toFloat()
        val videoBitrate = mpv.getPropertyInt("video-bitrate")
            ?: currentVideoFormat?.averageBitrate
            ?: Format.NO_VALUE
        val audioBitrate = mpv.getPropertyInt("audio-bitrate")
            ?: currentAudioFormat?.averageBitrate
            ?: Format.NO_VALUE

        val enrichedVideo = currentVideoFormat?.buildUpon()
            ?.setFrameRate(videoFps)
            ?.setAverageBitrate(videoBitrate)
            ?.build()
        val enrichedAudio = currentAudioFormat?.buildUpon()
            ?.setAverageBitrate(audioBitrate)
            ?.build()

        return PlaybackStats(
            video = enrichedVideo,
            audio = enrichedAudio,
            videoDecoder = activeVideoDecoderName(),
            audioDecoder = activeAudioDecoderName(),
            droppedFrames = totalDropped,
            bufferedMs = bufferedDurationMs,
            positionMs = currentPosition,
            bufferedPositionMs = bufferedPositionMs,
            isLoading = isLoadingState,
            playbackState = playbackState,
        )
    }

    fun addExternalSubtitle(uri: Uri, select: Boolean = true) {
        val resolved = resolveSubtitlePath(uri) ?: return
        mpv.command(
            "sub-add",
            resolved,
            if (select) "select" else "auto",
        )
    }

    fun addExternalAudio(uri: Uri, select: Boolean = true) {
        val resolved = resolveMediaPath(uri) ?: return
        externalAudioPaths.add(resolved)
        mpv.command(
            "audio-add",
            resolved,
            if (select) "select" else "auto",
        )
    }

    fun applyPreferences(preferences: PlayerPreferences) {
        requireAudioFocus = preferences.requireAudioFocus
        pauseOnNoisy = preferences.pauseOnHeadsetDisconnect
        subtitleEncoding = preferences.subtitleTextEncoding

        mpv.setPropertyString(
            "alang",
            preferences.preferredAudioLanguage,
        )
        mpv.setPropertyString(
            "slang",
            preferences.preferredSubtitleLanguage,
        )
        mpv.setPropertyString(
            "sub-codepage",
            preferences.subtitleTextEncoding.ifBlank { "auto" },
        )

        val fontFamily = when (preferences.subtitleFont) {
            Font.DEFAULT, Font.SANS_SERIF -> "sans-serif"
            Font.SERIF -> "serif"
            Font.MONOSPACE -> "monospace"
        }
        mpv.setPropertyString(
            "sub-font",
            fontFamily,
        )
        mpv.setPropertyBoolean(
            "sub-bold",
            preferences.subtitleTextBold,
        )
        mpv.setPropertyInt(
            "sub-font-size",
            (preferences.subtitleTextSize * 2.75f).toInt().coerceIn(
                20,
                180,
            ),
        )
        mpv.setPropertyString(
            "sub-back-color",
            if (preferences.subtitleBackground) "#80000000" else "#00000000",
        )
        mpv.setPropertyString(
            "sub-border-style",
            if (preferences.subtitleBackground) "background-box" else "outline-and-shadow",
        )
        mpv.setPropertyString(
            "sub-ass-override",
            if (preferences.applyEmbeddedStyles) "scale" else "force",
        )
        val subPos = (100f + preferences.subtitleOffsetY * 100f).toInt().coerceIn(
            0,
            150,
        )
        mpv.setPropertyInt(
            "sub-pos",
            subPos,
        )
    }

    private fun attachSurfaceInternal(surface: Surface) {
        attachedSurface = surface
        mpv.attachSurface(surface)
        mpv.setOptionString(
            "force-window",
            "yes",
        )
        mpv.setPropertyString(
            "vo",
            voInUse,
        )
        if (lastSurfaceWidth > 0 && lastSurfaceHeight > 0) {
            mpv.setPropertyString(
                "android-surface-size",
                "${lastSurfaceWidth}x$lastSurfaceHeight",
            )
        }
        savedVid?.let {
            mpv.setPropertyString(
                "vid",
                it,
            )
        }
        savedVid = null

        pendingLoad?.let { load ->
            pendingLoad = null
            executeLoadFile(
                load.entryUid,
                load.item,
                load.startPositionMs,
            )
        }
    }

    private fun detachSurfaceInternal() {
        if (attachedSurface == null) return
        savedVid = mpv.getPropertyString("vid")
        mpv.setPropertyString(
            "vid",
            "no",
        )
        attachedSurface = null
        mpv.setPropertyString(
            "vo",
            "null",
        )
        mpv.setPropertyString(
            "force-window",
            "no",
        )
        mpv.detachSurface()
    }

    private fun loadEntryAt(index: Int, startPositionMs: Long) {
        val entry = entries.getOrNull(index) ?: return
        activeEntryUid = entry.uid
        currentFileLoaded = false
        playbackError = null
        isLoadingState = true
        playbackState = Player.STATE_BUFFERING
        videoSizeState = VideoSize.UNKNOWN
        currentVideoFormat = null
        currentAudioFormat = null
        videoDynamicRange = null
        externalAudioPaths.clear()
        latestTrackListNode = null
        latestChapterListNode = null
        trackSelectionParams = trackSelectionParams.buildUpon()
            .clearOverrides()
            .setTrackTypeDisabled(
                C.TRACK_TYPE_AUDIO,
                false,
            )
            .setTrackTypeDisabled(
                C.TRACK_TYPE_TEXT,
                false,
            )
            .build()
        anchoredPositionMs = startPositionMs.coerceAtLeast(0L)
        updatePositionAnchor(anchoredPositionMs)

        if (attachedSurface == null) {
            pendingLoad = PendingLoad(
                entry.uid,
                entry.mediaItem,
                anchoredPositionMs,
            )
            invalidateState()
            return
        }

        executeLoadFile(
            entry.uid,
            entry.mediaItem,
            anchoredPositionMs,
        )
        invalidateState()
    }

    private fun executeLoadFile(entryUid: String, item: MediaItem, startPositionMs: Long) {
        val uri = item.localConfiguration?.uri ?: return
        val path = resolveMediaPath(uri) ?: run {
            playbackError = PlaybackException(
                "Unable to resolve media URI: $uri",
                null,
                PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
            )
            playbackState = Player.STATE_IDLE
            isLoadingState = false
            invalidateState()
            return
        }

        applyRequestHeaders(item.apiHeaders)
        mpv.setPropertyString(
            "start",
            if (startPositionMs > 0L) (startPositionMs / 1_000.0).toString() else "none",
        )
        mpv.setPropertyBoolean(
            "pause",
            !playWhenReadyState,
        )

        if (hasActiveMpvFile) {
            ignoreNextEndFileCount++
        }
        hasActiveMpvFile = true
        activeEntryUid = entryUid
        mpv.command(
            "loadfile",
            path,
        )
    }

    private fun stopMpvPlayback() {
        if (hasActiveMpvFile) {
            ignoreNextEndFileCount++
            hasActiveMpvFile = false
        }
        mpv.command("stop")
    }

    private fun onMpvFileLoaded() {
        currentFileLoaded = true
        isLoadingState = false
        playbackState = Player.STATE_READY
        mpv.setPropertyString(
            "start",
            "none",
        )

        val entry = entries.getOrNull(currentIndex)
        if (entry != null) {
            // Load sidecar subtitles and external audio attached to MediaItem
            entry.mediaItem.localConfiguration?.subtitleConfigurations.orEmpty().forEach { sub ->
                val flag = if (sub.selectionFlags and C.SELECTION_FLAG_DEFAULT !=
                    0
                ) {
                    "select"
                } else {
                    "auto"
                }
                resolveSubtitlePath(sub.uri)?.let { path ->
                    mpv.command(
                        "sub-add",
                        path,
                        flag,
                    )
                }
            }
            entry.mediaItem.mediaMetadata.externalAudio.forEach { audioUri ->
                resolveMediaPath(audioUri)?.let { path ->
                    externalAudioPaths.add(path)
                    mpv.command(
                        "audio-add",
                        path,
                        "auto",
                    )
                }
            }
        }

        if (playWhenReadyState && requireAudioFocus) {
            requestAudioFocus()
        }
        mpv.setPropertyBoolean(
            "pause",
            !playWhenReadyState,
        )
        mpv.setPropertyDouble(
            "speed",
            playbackParams.speed.toDouble(),
        )

        val durationSec = mpv.getPropertyDouble("duration")
        if (durationSec != null && !durationSec.isNaN() && durationSec > 0 && entry != null) {
            entries[currentIndex] = entry.copy(
                durationUs = (durationSec * 1_000_000.0).toLong(),
                isSeekable = mpv.getPropertyBoolean("seekable") ?: true,
            )
        }

        latestTrackListNode = mpv.getPropertyNode("track-list")
        latestChapterListNode = mpv.getPropertyNode("chapter-list")
        refreshVideoSize()
        rebuildTracks()
        newlyRenderedFrame = true
        onDecoderStateChanged()
        invalidateState()
    }

    private fun handleReachedEndOfFile() {
        if (repeatModeState == Player.REPEAT_MODE_ONE) {
            updatePositionAnchor(0L)
            seekToMpvPosition(
                0L,
                precise = true,
            )
            mpv.setPropertyBoolean(
                "pause",
                false,
            )
            return
        }

        if (pauseAtEndOfMediaItemsState) {
            playWhenReadyState = false
            playWhenReadyReason = Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM
            playbackState = Player.STATE_ENDED
            mpv.setPropertyBoolean(
                "pause",
                true,
            )
            abandonAudioFocus()
            invalidateState()
            return
        }

        val nextIndex = findNextPlaylistIndex()
        if (nextIndex != null) {
            currentIndex = nextIndex
            pendingDiscontinuity = Player.DISCONTINUITY_REASON_AUTO_TRANSITION to 0L
            loadEntryAt(
                nextIndex,
                0L,
            )
        } else {
            playWhenReadyState = false
            playWhenReadyReason = Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM
            playbackState = Player.STATE_ENDED
            mpv.setPropertyBoolean(
                "pause",
                true,
            )
            abandonAudioFocus()
            invalidateState()
        }
    }

    private fun findNextPlaylistIndex(): Int? {
        if (entries.isEmpty()) return null
        if (shuffleModeState && entries.size > 1) {
            val candidates = entries.indices.filter { it != currentIndex }
            return candidates.randomOrNull()
        }
        val next = currentIndex + 1
        return when {
            next in entries.indices -> next
            repeatModeState == Player.REPEAT_MODE_ALL -> 0
            else -> null
        }
    }

    private fun seekToMpvPosition(positionMs: Long, precise: Boolean) {
        if (!currentFileLoaded) return
        val mode = if (precise) "absolute" else "absolute+keyframes"
        mpv.command(
            "seek",
            (positionMs.coerceAtLeast(0L) / 1_000.0).toString(),
            mode,
        )
    }

    private fun applyPlayWhenReadyInternal(
        newPlayWhenReady: Boolean,
        reason: Int,
        abandonFocus: Boolean,
    ) {
        playWhenReadyState = newPlayWhenReady
        playWhenReadyReason = reason
        if (newPlayWhenReady) {
            if (requireAudioFocus && !requestAudioFocus()) {
                playWhenReadyState = false
                mpv.setPropertyBoolean(
                    "pause",
                    true,
                )
                invalidateState()
                return
            }
            mpv.setPropertyBoolean(
                "pause",
                false,
            )
        } else {
            mpv.setPropertyBoolean(
                "pause",
                true,
            )
            if (abandonFocus) abandonAudioFocus()
        }
        updatePositionAnchor(anchoredPositionMs)
        invalidateState()
    }

    private fun applyTrackSelectionChanges(
        previous: TrackSelectionParameters,
        current: TrackSelectionParameters,
    ) {
        val audioDisabled = C.TRACK_TYPE_AUDIO in current.disabledTrackTypes
        if (audioDisabled) {
            mpv.setPropertyString(
                "aid",
                "no",
            )
        } else {
            val audioOverride = current.overrides.values
                .firstOrNull { it.mediaTrackGroup.type == C.TRACK_TYPE_AUDIO }
            if (audioOverride != null) {
                val trackId = parseMpvTrackId(audioOverride.mediaTrackGroup.getFormat(0).id)
                if (trackId != null) {
                    mpv.setPropertyInt(
                        "aid",
                        trackId,
                    )
                }
            } else if (C.TRACK_TYPE_AUDIO in previous.disabledTrackTypes &&
                activeAudioTrackIds.isNotEmpty()
            ) {
                mpv.setPropertyInt(
                    "aid",
                    activeAudioTrackIds.first(),
                )
            }
        }

        val subDisabled = C.TRACK_TYPE_TEXT in current.disabledTrackTypes
        if (subDisabled) {
            mpv.setPropertyString(
                "sid",
                "no",
            )
        } else {
            val subOverride = current.overrides.values
                .firstOrNull { it.mediaTrackGroup.type == C.TRACK_TYPE_TEXT }
            if (subOverride != null) {
                val trackId = parseMpvTrackId(subOverride.mediaTrackGroup.getFormat(0).id)
                if (trackId != null) {
                    mpv.setPropertyInt(
                        "sid",
                        trackId,
                    )
                }
            } else if (C.TRACK_TYPE_TEXT in previous.disabledTrackTypes &&
                activeSubtitleTrackIds.isNotEmpty()
            ) {
                mpv.setPropertyInt(
                    "sid",
                    activeSubtitleTrackIds.first(),
                )
            }
        }

        // Refresh tracks immediately so UI reflects selection
        latestTrackListNode = mpv.getPropertyNode("track-list")
        rebuildTracks()
    }

    private fun parseMpvTrackId(formatId: String?): Int? {
        if (formatId == null) return null
        return formatId.substringAfterLast(':').toIntOrNull()
    }

    private fun rebuildTracks() {
        val entry = entries.getOrNull(currentIndex) ?: return
        val durationMs = if (entry.durationUs != C.TIME_UNSET) entry.durationUs / 1_000L else 0L
        val mapping = MpvTrackMapper.map(
            trackListNode = latestTrackListNode,
            chapterListNode = latestChapterListNode,
            durationMs = durationMs,
            externalAudioOrder = externalAudioPaths,
            videoGamma = videoGamma,
            videoPrimaries = videoPrimaries,
            bitDepth = videoBitDepth,
        )
        activeVideoTrackIds = mapping.videoTrackIds
        activeAudioTrackIds = mapping.audioTrackIds
        activeSubtitleTrackIds = mapping.subtitleTrackIds
        currentVideoFormat = mapping.videoFormat
        currentAudioFormat = mapping.audioFormat
        videoDynamicRange = mapping.videoDynamicRange

        entries[currentIndex] = entry.copy(tracks = mapping.tracks)
        onDecoderStateChanged()
        invalidateState()
    }

    private fun refreshVideoSize() {
        val w = mpv.getPropertyInt("video-params/w") ?: return
        val h = mpv.getPropertyInt("video-params/h") ?: return
        if (w <= 0 || h <= 0) return
        val rotate = mpv.getPropertyInt("video-params/rotate") ?: 0
        val newSize = if (rotate % 180 == 90) {
            VideoSize(
                h,
                w,
            )
        } else {
            VideoSize(
                w,
                h,
            )
        }
        if (newSize != videoSizeState) {
            videoSizeState = newSize
            onVideoSizeChangedExternal(newSize)
            invalidateState()
        }
    }

    private fun updatePositionAnchor(posMs: Long) {
        val clamped = posMs.coerceAtLeast(0L)
        anchoredPositionMs = clamped
        val activelyPlaying =
            playWhenReadyState && playbackState == Player.STATE_READY && !pausedForCache
        positionSupplier = if (activelyPlaying) {
            PositionSupplier.getExtrapolating(
                clamped,
                playbackParams.speed,
            )
        } else {
            PositionSupplier.getConstant(clamped)
        }
    }

    private fun resolveMediaPath(uri: Uri): String? = when (uri.scheme?.lowercase()) {
        ContentResolver.SCHEME_FILE -> uri.path
        ContentResolver.SCHEME_CONTENT -> openContentFd(uri)
        "data" -> "data://${uri.schemeSpecificPart}"
        in NetworkUri.schemes -> localMediaProxy.urlFor(uri)
        else -> uri.toString()
    }

    private fun resolveSubtitlePath(uri: Uri): String? = resolveMediaPath(uri)

    private fun openContentFd(uri: Uri): String? = try {
        context.contentResolver.openFileDescriptor(
            uri,
            "r",
        )?.detachFd()?.let { fd ->
            Utils.findRealPath(fd)?.also {
                runCatching { ParcelFileDescriptor.adoptFd(fd).close() }
            } ?: "fdclose://$fd"
        }
    } catch (e: Exception) {
        Logger.logError(
            "MpvPlayer",
            "Failed to open content URI $uri: ${e.message}",
        )
        null
    }

    private fun applyRequestHeaders(headers: Map<String, String>) {
        if (headers.isEmpty()) {
            mpv.setPropertyString(
                "http-header-fields",
                "",
            )
            return
        }
        val userAgentEntry = headers.entries.firstOrNull {
            it.key.equals(
                "User-Agent",
                ignoreCase = true,
            )
        }
        if (userAgentEntry != null) {
            mpv.setPropertyString(
                "user-agent",
                userAgentEntry.value,
            )
        }
        val remaining = headers.entries
            .filterNot {
                it.key.equals(
                    "User-Agent",
                    ignoreCase = true,
                )
            }
            .joinToString(",") {
                "${it.key}: ${it.value.replace(
                    ",",
                    "\\,",
                )}"
            }
        mpv.setPropertyString(
            "http-header-fields",
            remaining,
        )
    }

    private fun currentBaseVolume(): Double =
        (volumeState * (100.0 + loudnessGainMb / 10.0)).coerceIn(
            0.0,
            300.0,
        )

    private fun requestAudioFocus(): Boolean {
        if (!requireAudioFocus) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (audioFocusRequest != null) return true
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    PlatformAudioAttributes.Builder()
                        .setUsage(PlatformAudioAttributes.USAGE_MEDIA)
                        .setContentType(PlatformAudioAttributes.CONTENT_TYPE_MOVIE)
                        .build(),
                )
                .setOnAudioFocusChangeListener(audioFocusListener)
                .build()
            val result = audioManager.requestAudioFocus(request)
            return if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                audioFocusRequest = request
                true
            } else {
                false
            }
        } else {
            @Suppress("DEPRECATION")
            val result = audioManager.requestAudioFocus(
                audioFocusListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN,
            )
            return result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
    }

    private fun abandonAudioFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
            audioFocusRequest = null
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(audioFocusListener)
        }
    }

    private fun inferBitDepth(pixelFormat: String?): Int? = when {
        pixelFormat == null -> null
        pixelFormat.contains("10") -> 10
        pixelFormat.contains("12") -> 12
        pixelFormat.contains("8") || pixelFormat == "yuv420p" || pixelFormat == "nv12" -> 8
        else -> null
    }

    private companion object {
        val AVAILABLE_COMMANDS: Player.Commands = Player.Commands.Builder()
            .addAll(
                Player.COMMAND_PLAY_PAUSE,
                Player.COMMAND_PREPARE,
                Player.COMMAND_STOP,
                Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
                Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_PREVIOUS,
                Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_NEXT,
                Player.COMMAND_SEEK_TO_MEDIA_ITEM,
                Player.COMMAND_SEEK_BACK,
                Player.COMMAND_SEEK_FORWARD,
                Player.COMMAND_SET_SPEED_AND_PITCH,
                Player.COMMAND_SET_SHUFFLE_MODE,
                Player.COMMAND_SET_REPEAT_MODE,
                Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                Player.COMMAND_GET_TIMELINE,
                Player.COMMAND_GET_METADATA,
                Player.COMMAND_SET_PLAYLIST_METADATA,
                Player.COMMAND_SET_MEDIA_ITEM,
                Player.COMMAND_CHANGE_MEDIA_ITEMS,
                Player.COMMAND_GET_TRACKS,
                Player.COMMAND_SET_TRACK_SELECTION_PARAMETERS,
                Player.COMMAND_GET_AUDIO_ATTRIBUTES,
                Player.COMMAND_SET_AUDIO_ATTRIBUTES,
                Player.COMMAND_SET_VOLUME,
                Player.COMMAND_GET_VOLUME,
                Player.COMMAND_SET_VIDEO_SURFACE,
                Player.COMMAND_GET_TEXT,
                Player.COMMAND_RELEASE,
            )
            .build()
    }
}
