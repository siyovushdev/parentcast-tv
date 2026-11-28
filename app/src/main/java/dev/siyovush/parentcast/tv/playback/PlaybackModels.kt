package dev.siyovush.parentcast.tv.playback

import dev.siyovush.parentcast.tv.iptv.LiveStreamSpec
import dev.siyovush.parentcast.tv.queue.PlaybackIntent
import dev.siyovush.parentcast.tv.queue.QueueState
import dev.siyovush.parentcast.tv.youtube.ResolvedVideo

enum class PlaybackErrorKind {
    INVALID_LINK,
    UNAVAILABLE,
    UNSUPPORTED,
    NETWORK,
    EXTRACTOR,
    DECODER,
    PLAYBACK,
}

enum class OnlineRecovery { NONE, NETWORK, CONTAINER }

data class PlaybackFailure(
    val kind: PlaybackErrorKind,
    val canRefresh: Boolean = false,
    val diagnostic: String = "",
    val stopRequested: Boolean = false,
    val onlineRecovery: OnlineRecovery = OnlineRecovery.NONE,
)

enum class PlaybackStatus {
    IDLE,
    WAITING_FOR_SESSION,
    LOADING,
    BUFFERING,
    PLAYING,
    PAUSED,
    STOPPED,
    ENDED,
    ERROR,
}

data class LiveSnapshot(
    val spec: LiveStreamSpec,
    val intent: PlaybackIntent,
)

data class CoordinatorSnapshot(
    val queueState: QueueState = QueueState.Empty,
    val status: PlaybackStatus = PlaybackStatus.IDLE,
    val currentTitle: String = "",
    val diagnostics: String = "",
    val error: PlaybackFailure? = null,
    val generation: Long = 0,
    val storageWarning: Boolean = false,
    val updatedAtMs: Long = 0,
    val localPlayback: Boolean = false,
    val durationMs: Long? = null,
    val seekable: Boolean = false,
    val bufferedPositionMs: Long? = null,
    val live: LiveSnapshot? = null,
)

enum class SeekResult { APPLIED, CONFLICT, UNAVAILABLE, STORAGE_ERROR, FAILED }

interface PlaybackPlayer {
    fun setListener(listener: Listener)
    fun prepare(generation: Long, video: ResolvedVideo, positionMs: Long, playWhenReady: Boolean)
    fun play()
    fun pause()
    fun stop()
    fun durationMs(): Long? = null
    fun isSeekable(): Boolean = false
    fun seekTo(positionMs: Long) { throw UnsupportedOperationException("Seeking unavailable") }
    fun currentPositionMs(): Long
    fun bufferedPositionMs(): Long = 0
    fun release()

    interface Listener {
        fun onEnded(generation: Long) = Unit
        fun onError(generation: Long, failure: PlaybackFailure) = Unit
        fun onFirstFrame(generation: Long) = Unit
        fun onPlaying(generation: Long) = Unit
        fun onBuffering(generation: Long) = Unit
        fun onDiagnostics(generation: Long, diagnostics: String) = Unit
    }
}

/** Live HLS stays a separate spec, never a YouTube videoId or ResolvedVideo. */
interface LivePlaybackPlayer {
    fun prepareLive(generation: Long, spec: LiveStreamSpec, playWhenReady: Boolean)
}
