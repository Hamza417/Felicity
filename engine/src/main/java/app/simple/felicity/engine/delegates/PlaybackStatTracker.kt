package app.simple.felicity.engine.delegates

import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import app.simple.felicity.engine.managers.MediaPlaybackManager
import app.simple.felicity.repository.repositories.AudioRepository
import app.simple.felicity.repository.repositories.SongStatRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class PlaybackStatTracker(
        private val getPlayer: () -> Player,
        private val serviceScope: CoroutineScope,
        private val audioRepository: AudioRepository,
        private val songStatRepository: SongStatRepository
) {

    private var previousItemMediaId: String? = null
    private var previousItemEndPositionMs: Long = 0L
    private var previousItemDurationMs: Long = 0L
    private var wasPlayingBeforeTransition: Boolean = false
    private var pendingPlayRecordMediaId: String? = null
    private var currentItemDurationMs: Long = 0L

    fun onPlaybackStateChanged(playbackState: Int) {
        val player = getPlayer()
        if (playbackState == Player.STATE_READY) {
            if (player.duration > 0) {
                currentItemDurationMs = player.duration
            }
        }
    }

    fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        if (playWhenReady) {
            val deferredMediaId = pendingPlayRecordMediaId
            if (deferredMediaId != null) {
                pendingPlayRecordMediaId = null
                val audioId = deferredMediaId.toLongOrNull()
                if (audioId != null) {
                    serviceScope.launch(Dispatchers.IO) {
                        val audio = audioRepository.getAudioById(audioId) ?: return@launch
                        songStatRepository.recordPlay(audio.hash)
                        Log.d(TAG, "Deferred play recorded for: ${audio.title}")
                    }
                }
            }
        }
    }

    fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int
    ) {
        val isItemRemoved = reason == Player.DISCONTINUITY_REASON_REMOVE
        val isItemSwitch = oldPosition.mediaItemIndex != newPosition.mediaItemIndex

        if (isItemRemoved || isItemSwitch) {
            previousItemEndPositionMs = oldPosition.positionMs
            previousItemDurationMs = currentItemDurationMs
            val player = getPlayer()
            wasPlayingBeforeTransition = player.playWhenReady || MediaPlaybackManager.isPlaybackActive()
            currentItemDurationMs = 0L
        }
    }

    fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        val player = getPlayer()
        val prevMediaId = previousItemMediaId

        if (wasPlayingBeforeTransition && prevMediaId != null) {
            val isForwardNavigation = MediaPlaybackManager.lastNavigationDirection
            val isManuallySwitched = reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK
                    || reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED
            if (isManuallySwitched
                    && isForwardNavigation
                    && previousItemDurationMs > 0
                    && previousItemEndPositionMs < previousItemDurationMs * SKIP_THRESHOLD) {
                serviceScope.launch(Dispatchers.IO) {
                    val audioId = prevMediaId.toLongOrNull() ?: return@launch
                    val audio = audioRepository.getAudioById(audioId) ?: return@launch
                    songStatRepository.recordSkip(audio.hash)
                    Log.d(TAG, "Skip recorded for: ${audio.title} (pos=${previousItemEndPositionMs}ms / dur=${previousItemDurationMs}ms, reason=$reason)")
                }
            }
        }

        mediaItem?.let { item ->
            previousItemMediaId = item.mediaId
            val replacingQueue = MediaPlaybackManager.isQueueBeingReplaced
            if (player.playWhenReady && !replacingQueue) {
                pendingPlayRecordMediaId = null
                val audioId = item.mediaId.toLongOrNull() ?: return@let
                val isBackwardNavigation = !MediaPlaybackManager.lastNavigationDirection
                serviceScope.launch(Dispatchers.IO) {
                    val audio = audioRepository.getAudioById(audioId) ?: return@launch
                    songStatRepository.recordPlay(audio.hash)
                    Log.d(TAG, "Play recorded for: ${audio.title}")
                    if (isBackwardNavigation && reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK) {
                        songStatRepository.recordReplay(audio.hash)
                        Log.d(TAG, "Replay recorded for: ${audio.title}")
                    }
                }
            } else {
                pendingPlayRecordMediaId = item.mediaId
                Log.d(TAG, "Deferring play stat for: ${item.mediaId} (playWhenReady=${player.playWhenReady}, replacingQueue=$replacingQueue)")
            }
        } ?: run {
            previousItemMediaId = null
            pendingPlayRecordMediaId = null
        }
    }

    fun checkDeferredPlayAfterPositionNotify() {
        val player = getPlayer()
        val deferredId = pendingPlayRecordMediaId
        if (deferredId != null && player.playWhenReady && !MediaPlaybackManager.isQueueBeingReplaced) {
            pendingPlayRecordMediaId = null
            val audioId = deferredId.toLongOrNull()
            if (audioId != null) {
                serviceScope.launch(Dispatchers.IO) {
                    val audio = audioRepository.getAudioById(audioId) ?: return@launch
                    songStatRepository.recordPlay(audio.hash)
                    Log.d(TAG, "Deferred play flushed (post-replace) for: ${audio.title}")
                }
            }
        }
    }

    companion object {
        private const val TAG = "PlaybackStatTracker"
        private const val SKIP_THRESHOLD = 0.30
    }
}
