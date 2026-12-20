package app.simple.felicity.preferences

import androidx.core.content.edit
import app.simple.felicity.manager.SharedPreferences

object LibraryPreferences {

    private const val USE_MEDIASTORE_ARTWORK = "use_mediastore_artwork"
    private const val SCANNER_ON_RESUME = "scanner_on_resume"
    private const val PAUSE_ACTIVITY = "pause_activity"
    const val ALBUM_ARTIST_OVER_ARTIST = "album_artist_over_artist"

    /**
     * Key used to store whether the user wants the app to fetch artist info
     * from MusicBrainz. When disabled, no network requests are made to MusicBrainz.
     */
    const val MUSICBRAINZ_ENABLED = "musicbrainz_enabled"

    const val MINIMUM_AUDIO_LENGTH = "minimum_audio_length"
    const val MINIMUM_AUDIO_SIZE = "minimum_audio_size"

    const val SKIP_HIDDEN_FILES = "skip_hidden_files"
    const val SKIP_HIDDEN_FOLDERS = "skip_hidden_folders"

    /**
     * Key used to store whether the user wants a confirmation dialog before an existing,
     * non-empty playback queue is silently replaced (e.g. when tapping a song inside a
     * Music Folder / Album / Artist / Playlist page while a different queue is loaded).
     */
    const val CONFIRM_QUEUE_REPLACEMENT = "confirm_queue_replacement"

    /**
     * Set of SAF document URIs whose songs must never be used as candidates for the
     * auto-generated mixes (Recommended, Discover and Random Picks).
     *
     * Each entry is a tree-scoped document URI, so it carries the provider authority,
     * the tree document ID and the document ID of the excluded folder. That makes it
     * possible to match a song to its source folder without touching the database.
     */
    const val MIXES_FOLDER_BLACKLIST = "mixes_folder_blacklist"

    private const val ARTIST_WHITELIST = "artist_whitelist"

    // ----------------------------------------------------------------------------------------------------- //

    fun getArtistWhitelist(): Set<String> {
        return SharedPreferences.getSharedPreferences()
            .getStringSet(ARTIST_WHITELIST, emptySet()) ?: emptySet()
    }

    fun addWhitelistedArtist(artist: String) {
        val current = getArtistWhitelist().toMutableSet()
        current.add(artist)
        SharedPreferences.getSharedPreferences().edit {
            putStringSet(ARTIST_WHITELIST, current)
        }
    }

    fun removeWhitelistedArtist(artist: String) {
        val current = getArtistWhitelist().toMutableSet()
        current.remove(artist)

        SharedPreferences.getSharedPreferences().edit {
            putStringSet(ARTIST_WHITELIST, current)
        }
    }

    // ----------------------------------------------------------------------------------------------------- //

    fun getMinimumAudioLength(): Int {
        return SharedPreferences.getSharedPreferences().getInt(MINIMUM_AUDIO_LENGTH, 0)
    }

    fun setMinimumAudioLength(length: Int) {
        SharedPreferences.getSharedPreferences().edit { putInt(MINIMUM_AUDIO_LENGTH, length) }
    }

    // ----------------------------------------------------------------------------------------------------- //

    fun getMinimumAudioSize(): Int {
        return SharedPreferences.getSharedPreferences().getInt(MINIMUM_AUDIO_SIZE, 0)
    }

    fun setMinimumAudioSize(size: Int) {
        SharedPreferences.getSharedPreferences().edit { putInt(MINIMUM_AUDIO_SIZE, size) }
    }

    // ----------------------------------------------------------------------------------------------------- //

    fun isSkipHiddenFiles(): Boolean {
        return SharedPreferences.getSharedPreferences().getBoolean(SKIP_HIDDEN_FILES, false)
    }

    fun setSkipHiddenFiles(skip: Boolean) {
        SharedPreferences.getSharedPreferences().edit { putBoolean(SKIP_HIDDEN_FILES, skip) }
    }

    // ----------------------------------------------------------------------------------------------------- //

    fun isSkipHiddenFolders(): Boolean {
        return SharedPreferences.getSharedPreferences().getBoolean(SKIP_HIDDEN_FOLDERS, false)
    }

    fun setSkipHiddenFolders(skip: Boolean) {
        SharedPreferences.getSharedPreferences().edit { putBoolean(SKIP_HIDDEN_FOLDERS, skip) }
    }

    // ----------------------------------------------------------------------------------------------------- //

    fun isUseMediaStoreArtwork(): Boolean {
        return SharedPreferences.getSharedPreferences().getBoolean(USE_MEDIASTORE_ARTWORK, true)
    }

    fun setUseMediaStoreArtwork(use: Boolean) {
        SharedPreferences.getSharedPreferences().edit { putBoolean(USE_MEDIASTORE_ARTWORK, use) }
    }

    // ------------------------------------------------------------------------------------------------------ //

    fun isAlbumArtistOverArtist(): Boolean {
        return SharedPreferences.getSharedPreferences()
            .getBoolean(ALBUM_ARTIST_OVER_ARTIST, false)
    }

    fun setAlbumArtistOverArtist(enabled: Boolean) {
        SharedPreferences.getSharedPreferences().edit {
            putBoolean(ALBUM_ARTIST_OVER_ARTIST, enabled)
        }
    }

    // ------------------------------------------------------------------------------------------------------ //

    fun isScannerOnResumeEnabled(): Boolean {
        return SharedPreferences.getSharedPreferences().getBoolean(SCANNER_ON_RESUME, false)
    }

    fun setScannerOnResumeEnabled(enabled: Boolean) {
        SharedPreferences.getSharedPreferences().edit { putBoolean(SCANNER_ON_RESUME, enabled) }
    }

    // ------------------------------------------------------------------------------------------------------ //

    /**
     * Due to F-Droid policy, this feature uses internet and is disabled by default to ensure app works fully offline
     * at first launch. Users can enable it if they want.
     */
    fun isMusicBrainzEnabled(): Boolean {
        return SharedPreferences.getSharedPreferences().getBoolean(MUSICBRAINZ_ENABLED, false)
    }

    fun setMusicBrainzEnabled(enabled: Boolean) {
        SharedPreferences.getSharedPreferences().edit { putBoolean(MUSICBRAINZ_ENABLED, enabled) }
    }

    // ------------------------------------------------------------------------------------------------------ //

    fun isActivityPaused(): Boolean {
        return SharedPreferences.getSharedPreferences().getBoolean(PAUSE_ACTIVITY, false)
    }

    fun setActivityPaused(paused: Boolean) {
        SharedPreferences.getSharedPreferences().edit { putBoolean(PAUSE_ACTIVITY, paused) }
    }

    // ------------------------------------------------------------------------------------------------------ //

    /**
     * Disabled by default so existing behavior (tapping a song always replaces the active
     * queue) is unchanged unless the user explicitly opts in.
     */
    fun isConfirmQueueReplacementEnabled(): Boolean {
        return SharedPreferences.getSharedPreferences().getBoolean(CONFIRM_QUEUE_REPLACEMENT, false)
    }

    fun setConfirmQueueReplacementEnabled(enabled: Boolean) {
        SharedPreferences.getSharedPreferences().edit { putBoolean(CONFIRM_QUEUE_REPLACEMENT, enabled) }
    }

    // ------------------------------------------------------------------------------------------------------ //

    /**
     * Returns the folders that are currently excluded from the auto-generated mixes.
     *
     * The stored values are tree-scoped SAF document URIs, one per excluded folder.
     * The returned set is a defensive copy, so callers can mutate it freely.
     */
    fun getMixesFolderBlacklist(): Set<String> {
        return SharedPreferences.getSharedPreferences()
            .getStringSet(MIXES_FOLDER_BLACKLIST, emptySet())
            ?.toSet() ?: emptySet()
    }

    fun setMixesFolderBlacklist(uris: Set<String>) {
        SharedPreferences.getSharedPreferences().edit {
            putStringSet(MIXES_FOLDER_BLACKLIST, uris.toSet())
        }
    }

    fun clearMixesFolderBlacklist() {
        SharedPreferences.getSharedPreferences().edit {
            putStringSet(MIXES_FOLDER_BLACKLIST, emptySet())
        }
    }
}

