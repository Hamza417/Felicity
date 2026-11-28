package app.simple.felicity.engine.delegates

import android.app.PendingIntent
import android.os.Bundle
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import app.simple.felicity.engine.R
import app.simple.felicity.engine.managers.MediaPlaybackManager
import app.simple.felicity.engine.managers.PlaybackStateManager
import app.simple.felicity.preferences.PlayerPreferences
import app.simple.felicity.preferences.UserInterfacePreferences
import app.simple.felicity.repository.constants.MediaConstants
import app.simple.felicity.repository.database.instances.AudioDatabase
import app.simple.felicity.repository.models.Audio
import app.simple.felicity.repository.repositories.AudioRepository
import app.simple.felicity.repository.utils.AudioUtils.getProperAlbum
import app.simple.felicity.repository.utils.AudioUtils.getProperArtists
import app.simple.felicity.repository.utils.AudioUtils.getProperTitle
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(UnstableApi::class)
class PlayerSessionDelegate(
        private val service: MediaLibraryService,
        private val player: Player,
        private val serviceScope: CoroutineScope,
        private val audioRepository: AudioRepository,
        private val getCachedSongList: () -> List<Audio>,
        private val onRepeatModeChanged: (Int) -> Unit
) {

    var mediaSession: MediaLibrarySession? = null
        private set

    init {
        val sessionActivityIntent = service.packageManager.getLaunchIntentForPackage(service.packageName)?.let {
            PendingIntent.getActivity(service, 0, it, PendingIntent.FLAG_IMMUTABLE)
        }

        mediaSession = MediaLibrarySession.Builder(service, player, LibraryCallback())
            .setSessionActivity(sessionActivityIntent!!)
            .setId("ExoPlayerServiceSession")
            .build()

        // Set initial repeat button in the notification
        mediaSession?.setCustomLayout(listOf(buildRepeatCommandButton(PlayerPreferences.getRepeatMode())))

        // Keep the notification's favorite button in sync with the currently playing song's
        // favorite state no matter where the toggle happened.
        serviceScope.launch(Dispatchers.Main.immediate) {
            MediaPlaybackManager.songPositionFlow.collect {
                updateCustomLayout()
            }
        }
    }

    fun updatePlayer(newPlayer: Player) {
        mediaSession?.player = newPlayer
    }

    fun updateCustomLayout() {
        val isFavorite = MediaPlaybackManager.getCurrentSong()?.isFavorite ?: false
        val repeatMode = PlayerPreferences.getRepeatMode()
        mediaSession?.setCustomLayout(
                listOf(buildRepeatCommandButton(repeatMode), buildFavoriteCommandButton(isFavorite))
        )
    }

    fun release() {
        mediaSession?.run {
            player.release()
            release()
        }
        mediaSession = null
    }

    @Suppress("DEPRECATION")
    private fun buildRepeatCommandButton(repeatMode: Int): CommandButton {
        val (iconRes, displayName) = when (repeatMode) {
            MediaConstants.REPEAT_ONE -> Pair(R.drawable.ic_repeat_one, "Repeat One")
            MediaConstants.REPEAT_QUEUE -> Pair(R.drawable.ic_repeat, "Repeat Queue")
            else -> Pair(R.drawable.ic_repeat_off, "Repeat Off")
        }

        return CommandButton.Builder(
                CommandButton.ICON_REPEAT_OFF)
            .setDisplayName(displayName)
            .setIconResId(iconRes)
            .setSessionCommand(SessionCommand(COMMAND_TOGGLE_REPEAT, Bundle.EMPTY))
            .build()
    }

    @Suppress("DEPRECATION")
    private fun buildFavoriteCommandButton(isFavorite: Boolean): CommandButton {
        val useLikeIcon = UserInterfacePreferences.isLikeIconInsteadOfThumb()
        val (iconRes, displayName) = if (isFavorite) {
            if (useLikeIcon) Pair(R.drawable.ic_thumb_up, "Remove from Favorites")
            else Pair(R.drawable.ic_favorite_filled, "Remove from Favorites")
        } else {
            if (useLikeIcon) Pair(R.drawable.ic_thumb_up_off, "Add to Favorites")
            else Pair(R.drawable.ic_favorite_border, "Add to Favorites")
        }

        return CommandButton.Builder(CommandButton.ICON_UNDEFINED)
            .setDisplayName(displayName)
            .setIconResId(iconRes)
            .setSessionCommand(SessionCommand(COMMAND_TOGGLE_FAVORITE, Bundle.EMPTY))
            .build()
    }

    private inner class LibraryCallback : MediaLibrarySession.Callback {

        private val toggleRepeatCommand = SessionCommand(COMMAND_TOGGLE_REPEAT, Bundle.EMPTY)
        private val toggleFavoriteCommand = SessionCommand(COMMAND_TOGGLE_FAVORITE, Bundle.EMPTY)

        override fun onConnect(
                session: MediaSession,
                controller: MediaSession.ControllerInfo
        ): MediaSession.ConnectionResult {
            val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS
                .buildUpon()
                .add(toggleRepeatCommand)
                .add(toggleFavoriteCommand)
                .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(sessionCommands)
                .build()
        }

        override fun onCustomCommand(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
                customCommand: SessionCommand,
                args: Bundle
        ): ListenableFuture<SessionResult> {
            if (customCommand.customAction == COMMAND_TOGGLE_REPEAT) {
                val current = PlayerPreferences.getRepeatMode()
                val next = when (current) {
                    MediaConstants.REPEAT_OFF -> MediaConstants.REPEAT_QUEUE
                    MediaConstants.REPEAT_QUEUE -> MediaConstants.REPEAT_ONE
                    else -> MediaConstants.REPEAT_OFF
                }
                PlayerPreferences.setRepeatMode(next)
                onRepeatModeChanged(next)
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }

            if (customCommand.customAction == COMMAND_TOGGLE_FAVORITE) {
                val currentSong = MediaPlaybackManager.getCurrentSong()
                if (currentSong != null) {
                    val newFavoriteState = !currentSong.isFavorite
                    serviceScope.launch(Dispatchers.IO) {
                        audioRepository.setFavorite(currentSong.id, newFavoriteState)
                        currentSong.isFavorite = newFavoriteState
                        serviceScope.launch(Dispatchers.Main) {
                            MediaPlaybackManager.notifyCurrentSongUpdated()
                            updateCustomLayout()
                        }
                    }
                }
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }

            return super.onCustomCommand(session, controller, customCommand, args)
        }

        override fun onGetLibraryRoot(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                params: MediaLibraryService.LibraryParams?
        ): ListenableFuture<LibraryResult<MediaItem>> = serviceScope.future {
            Log.d(TAG, "onGetLibraryRoot called by: ${browser.packageName}")

            val rootItem = MediaItem.Builder()
                .setMediaId("root")
                .setMediaMetadata(
                        MediaMetadata.Builder()
                            .setIsBrowsable(true)
                            .setIsPlayable(false)
                            .setTitle("Felicity Music Library")
                            .build()
                )
                .build()

            LibraryResult.ofItem(rootItem, params)
        }

        override fun onGetChildren(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                parentId: String,
                page: Int,
                pageSize: Int,
                params: MediaLibraryService.LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = serviceScope.future {
            Log.d(TAG, "onGetChildren called for parentId: $parentId, page: $page, pageSize: $pageSize")

            when (parentId) {
                "root" -> {
                    val songs = getCachedSongList().ifEmpty {
                        audioRepository.getAllAudioList()
                    }

                    val mediaItems = songs.map { audio ->
                        MediaItem.Builder()
                            .setMediaId(audio.id.toString())
                            .setUri(audio.uri)
                            .setMediaMetadata(
                                    MediaMetadata.Builder()
                                        .setTitle(audio.getProperTitle())
                                        .setArtist(audio.getProperArtists())
                                        .setAlbumTitle(audio.getProperAlbum())
                                        .setIsBrowsable(false)
                                        .setIsPlayable(true)
                                        .build()
                            )
                            .build()
                    }

                    val startIndex = page * pageSize
                    val endIndex = minOf(startIndex + pageSize, mediaItems.size)
                    val paginatedItems = if (startIndex < mediaItems.size) {
                        mediaItems.subList(startIndex, endIndex)
                    } else {
                        emptyList()
                    }

                    Log.d(TAG, "Returning ${paginatedItems.size} items out of ${mediaItems.size} total")
                    LibraryResult.ofItemList(ImmutableList.copyOf(paginatedItems), params)
                }
                else -> {
                    Log.w(TAG, "Unknown parent ID: $parentId")
                    LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
                }
            }
        }

        override fun onAddMediaItems(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
                mediaItems: MutableList<MediaItem>
        ): ListenableFuture<MutableList<MediaItem>> = serviceScope.future {
            Log.d(TAG, "onAddMediaItems called with ${mediaItems.size} items")

            val updatedMediaItems = mediaItems.mapNotNull { mediaItem ->
                if (mediaItem.requestMetadata.searchQuery != null) {
                    val query = mediaItem.requestMetadata.searchQuery!!
                    Log.d(TAG, "Assistant requested search for: $query")

                    val titleResults = audioRepository.searchByTitle(query)
                    val artistResults = audioRepository.searchByArtist(query)
                    val audio = titleResults.firstOrNull() ?: artistResults.firstOrNull()

                    if (audio != null) {
                        Log.d(TAG, "Found audio: ${audio.title} by ${audio.artist}")
                        MediaItem.Builder()
                            .setMediaId(audio.id.toString())
                            .setUri(audio.uri)
                            .setMediaMetadata(
                                    MediaMetadata.Builder()
                                        .setTitle(audio.getProperTitle())
                                        .setArtist(audio.getProperArtists())
                                        .setAlbumTitle(audio.getProperAlbum())
                                        .setIsPlayable(true)
                                        .build()
                            )
                            .build()
                    } else {
                        Log.w(TAG, "No audio found for query: $query")
                        null
                    }
                } else if (mediaItem.localConfiguration != null) {
                    mediaItem
                } else {
                    val mediaId = mediaItem.mediaId
                    if (mediaId.isNotEmpty()) {
                        val audioId = mediaId.toLongOrNull()
                        if (audioId != null) {
                            val query = "SELECT * FROM audio WHERE id = ?"
                            val args = arrayOf<Any>(audioId)
                            val results = audioRepository.executeRawQuery(query, args)
                            val audio = results.firstOrNull()

                            if (audio != null) {
                                Log.d(TAG, "Resolved media ID $mediaId to audio: ${audio.title}")
                                MediaItem.Builder()
                                    .setMediaId(audio.id.toString())
                                    .setUri(audio.uri)
                                    .setMediaMetadata(
                                            MediaMetadata.Builder()
                                                .setTitle(audio.getProperTitle())
                                                .setArtist(audio.getProperArtists())
                                                .setAlbumTitle(audio.getProperAlbum())
                                                .setIsPlayable(true)
                                                .build()
                                    )
                                    .build()
                            } else {
                                Log.w(TAG, "No audio found for media ID: $mediaId")
                                null
                            }
                        } else {
                            Log.w(TAG, "Invalid media ID format: $mediaId")
                            null
                        }
                    } else {
                        Log.w(TAG, "MediaItem has no URI, search query, or valid media ID")
                        null
                    }
                }
            }.toMutableList()

            Log.d(TAG, "Resolved ${updatedMediaItems.size} media items")
            updatedMediaItems
        }

        @Suppress("OVERRIDE_DEPRECATION")
        override fun onPlaybackResumption(
                session: MediaSession,
                controller: MediaSession.ControllerInfo
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = serviceScope.future {
            Log.d(TAG, "onPlaybackResumption requested by: ${controller.packageName}")

            val db = AudioDatabase.getInstance(service.applicationContext)
            val state = PlaybackStateManager.fetchPlaybackState(db)
            val restoredSongs = PlaybackStateManager.getAudiosFromQueueIDs(db)

            if (restoredSongs.isNullOrEmpty()) {
                Log.w(TAG, "onPlaybackResumption: no saved queue found; nothing to resume.")
                return@future MediaSession.MediaItemsWithStartPosition(
                        emptyList(), C.INDEX_UNSET, C.TIME_UNSET
                )
            }

            val savedIndex = (state?.index ?: 0).coerceIn(0, restoredSongs.size - 1)
            val savedPositionMs = (state?.position ?: 0L).coerceAtLeast(0L)

            withContext(Dispatchers.Main) {
                MediaPlaybackManager.setSongs(
                        restoredSongs, savedIndex, savedPositionMs, autoPlay = false, isRestore = true
                )
                state?.activeQueueId?.let { MediaPlaybackManager.setActiveQueueId(it) }
            }

            val mediaItems = restoredSongs.map { audio: Audio ->
                MediaItem.Builder()
                    .setMediaId(audio.id.toString())
                    .setUri(audio.uri)
                    .setMediaMetadata(
                            MediaMetadata.Builder()
                                .setTitle(audio.getProperTitle())
                                .setArtist(audio.getProperArtists())
                                .setAlbumTitle(audio.getProperAlbum())
                                .setIsPlayable(true)
                                .build()
                    )
                    .build()
            }

            Log.d(TAG, "onPlaybackResumption: restoring ${mediaItems.size} items, startIndex=$savedIndex, startPositionMs=$savedPositionMs")

            MediaSession.MediaItemsWithStartPosition(mediaItems, savedIndex, savedPositionMs)
        }
    }

    companion object {
        private const val TAG = "PlayerSessionDelegate"
        const val COMMAND_TOGGLE_REPEAT = "app.simple.felicity.TOGGLE_REPEAT"
        const val COMMAND_TOGGLE_FAVORITE = "app.simple.felicity.TOGGLE_FAVORITE"
    }
}
