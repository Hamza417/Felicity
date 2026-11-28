package app.simple.felicity.engine.delegates

import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import app.simple.felicity.engine.managers.MediaPlaybackManager
import app.simple.felicity.engine.notifications.PlaybackErrorNotifier
import app.simple.felicity.preferences.AudioPreferences
import app.simple.felicity.repository.constants.MediaConstants

@OptIn(UnstableApi::class)
class PlayerErrorRecoveryManager(
        private val getPlayer: () -> Player,
        private val playbackErrorNotifier: PlaybackErrorNotifier,
        private val releasePlayer: () -> Unit,
        private val buildPlayerWithExtensionMode: (Int) -> Unit,
        private val updateSessionPlayer: () -> Unit
) {

    private var ffmpegFallbackActive = false
    private var ffmpegFallbackItem: MediaItem? = null
    private var preFallbackDecoder: Int = AudioPreferences.LOCAL_DECODER

    fun handlePlayerError(error: PlaybackException) {
        val player = getPlayer()

        when (error.errorCode) {
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED -> {
                Log.e(TAG, "Decoding error for current track: ${error.message} (code: ${error.errorCode})")

                val failedItem = player.currentMediaItem

                if (ffmpegFallbackActive) {
                    // FFmpeg also failed – give up, restore original decoder and skip.
                    Log.w(TAG, "FFmpeg fallback also failed for '${failedItem?.mediaId}', skipping track and restoring decoder.")
                    ffmpegFallbackActive = false
                    ffmpegFallbackItem = null
                    // Notify user that the track could not be played by any available decoder.
                    playbackErrorNotifier.notifyPlaybackError(
                            failedItem?.mediaId,
                            error
                    )
                    // Restore user's original decoder choice silently (no pref write – just engine mode).
                    restoreDecoderMode(preFallbackDecoder)
                    skipOrRestartTrack()
                } else if (AudioPreferences.isFallbackToSoftwareDecoderEnabled()
                        && AudioPreferences.getAudioDecoder() != AudioPreferences.FFMPEG) {
                    // Primary decoder failed and fallback is enabled – try FFmpeg silently.
                    Log.i(TAG, "Primary decoder failed; silently retrying '${failedItem?.mediaId}' with FFmpeg.")
                    preFallbackDecoder = AudioPreferences.getAudioDecoder()
                    ffmpegFallbackActive = true
                    ffmpegFallbackItem = failedItem
                    retryWithFfmpegFallback(failedItem)
                } else {
                    // Fallback disabled, or already on FFmpeg – just skip.
                    Log.w(TAG, "Skipping track (fallback disabled or already using FFmpeg).")
                    ffmpegFallbackActive = false
                    ffmpegFallbackItem = null
                    // Notify user why the track was skipped.
                    playbackErrorNotifier.notifyPlaybackError(
                            failedItem?.mediaId,
                            error
                    )
                    skipOrRestartTrack()
                }
            }
            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND -> {
                Log.e(TAG, "File not found: ${error.message} (code: ${error.errorCode})")
                playbackErrorNotifier.notifyPlaybackError(
                        player.currentMediaItem?.mediaId,
                        error
                )
                skipOrRestartTrack()
            }
            else -> {
                Log.e(TAG, "Playback error: ${error.message} (code: ${error.errorCode})")
                Log.e(TAG, "Player error: ${error.errorCodeName}", error)
                playbackErrorNotifier.notifyPlaybackError(
                        player.currentMediaItem?.mediaId,
                        error
                )
                MediaPlaybackManager.notifyPlaybackState(MediaConstants.PLAYBACK_ERROR)
            }
        }
    }

    fun handleMediaItemTransition(mediaItem: MediaItem?) {
        // If a track transition happened naturally (not via fallback retry), clear any stale fallback state.
        if (ffmpegFallbackActive && mediaItem != ffmpegFallbackItem) {
            Log.d(TAG, "Track transitioned away from fallback item; restoring original decoder and clearing fallback state.")
            ffmpegFallbackActive = false
            ffmpegFallbackItem = null
            restoreDecoderMode(preFallbackDecoder)
        }
    }

    private fun retryWithFfmpegFallback(failedItem: MediaItem?) {
        if (failedItem == null) {
            Log.w(TAG, "retryWithFfmpegFallback: no failed item, aborting.")
            ffmpegFallbackActive = false
            return
        }

        val player = getPlayer()
        val mediaItems = (0 until player.mediaItemCount).map { player.getMediaItemAt(it) }
        val currentIndex = player.currentMediaItemIndex
        val resumePosition = player.currentPosition.coerceAtLeast(0L)

        val wasPlayWhenReady = player.playWhenReady || MediaPlaybackManager.isPlaybackActive()

        releasePlayer()
        buildPlayerWithExtensionMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
        updateSessionPlayer()

        val rebuiltPlayer = getPlayer()
        if (mediaItems.isEmpty()) {
            Log.w(TAG, "FFmpeg fallback: no media items to restore.")
            return
        }

        rebuiltPlayer.setMediaItems(mediaItems, currentIndex, resumePosition)
        rebuiltPlayer.playWhenReady = wasPlayWhenReady
        rebuiltPlayer.prepare()

        Log.i(
                TAG, "FFmpeg fallback: re-trying '${failedItem.mediaId}' at ${resumePosition}ms " +
                "with FFmpeg (playWhenReady=$wasPlayWhenReady)."
        )
    }

    private fun restoreDecoderMode(decoderMode: Int) {
        val extensionMode = if (decoderMode == AudioPreferences.FFMPEG) {
            DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
        } else {
            DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF
        }

        val player = getPlayer()
        val mediaItems = (0 until player.mediaItemCount).map { player.getMediaItemAt(it) }
        val currentIndex = player.currentMediaItemIndex
        val currentPos = player.currentPosition
        val playWhenReady = player.playWhenReady || MediaPlaybackManager.isPlaybackActive()

        releasePlayer()
        buildPlayerWithExtensionMode(extensionMode)
        updateSessionPlayer()

        val rebuiltPlayer = getPlayer()
        if (mediaItems.isNotEmpty()) {
            rebuiltPlayer.setMediaItems(mediaItems, currentIndex, currentPos)
            rebuiltPlayer.playWhenReady = playWhenReady
            rebuiltPlayer.prepare()
        }

        Log.d(TAG, "Decoder restored to mode $decoderMode (extensionMode=$extensionMode) without preference change.")
    }

    private fun skipOrRestartTrack() {
        val player = getPlayer()
        if (player.hasNextMediaItem()) {
            player.seekToNextMediaItem()
            Log.i(TAG, "Skipped to next track after decoder failure.")
        } else {
            player.seekToDefaultPosition()
            Log.i(TAG, "Restarted current track (no next track available).")
        }
        player.prepare()
        player.playWhenReady = true
    }

    companion object {
        private const val TAG = "PlayerErrorRecoveryManager"
    }
}
