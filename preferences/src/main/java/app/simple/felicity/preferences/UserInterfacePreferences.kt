package app.simple.felicity.preferences

import androidx.core.content.edit
import app.simple.felicity.manager.SharedPreferences.getSharedPreferences

/**
 * Persisted preferences that control which interface variants are shown throughout the
 * application, including the home panel, the mini player margin, and the full-screen
 * player interface.
 *
 * @author Hamza417
 */
object UserInterfacePreferences {

    const val LIKE_ICON_INSTEAD_OF_HEART = "like_icon_instead_of_heart"

    const val MARGIN_AROUND_MINIPLAYER = "margin_around_miniplayer"
    const val MINIPLAYER_WIDTH = "miniplayer_width"
    const val HOME_INTERFACE = "home_interface_"
    const val PLAYER_INTERFACE = "player_interface_"
    const val IMMERSIVE_MODE = "immersive_mode"

    private const val VOLUME_CONTROLS = "volume_controls"
    const val STACK_MEDIA_CONTROLS = "stack_media_controls"
    const val SHOW_FORWARD_REWIND_BUTTONS = "show_forward_rewind_buttons"
    const val TIMER_POSITION = "timer_position"
    const val WAVEFORM_OPTICS = "waveform_optics"

    /**
     * Preference key that toggles the waveform seekbar's layout: a horizontally scrolling
     * playhead-centered view (default), or the entire track laid out across the available
     * width at once, acting like a conventional non-scrolling seekbar.
     */
    const val WAVEFORM_FULL_MODE = "waveform_full_mode"

    /**
     * Preference key that decides whether the song list leads the detail pages
     * or trails the album, artist, and genre sections.
     */
    const val SONGS_FIRST_IN_PAGES = "songs_first"

    /**
     * Which name song lists show once they are ordered by path: the tag title (default, the
     * same name every other sort order uses) or the file name on disk.
     */
    const val PATH_SORT_NAME_DISPLAY = "path_sort_name_display"
    const val PATH_SORT_NAME_DISPLAY_NAME = 0
    const val PATH_SORT_NAME_DISPLAY_PATH = 1

    const val HOME_INTERFACE_DASHBOARD = 1
    const val HOME_INTERFACE_TILED = 2
    const val HOME_INTERFACE_ARTFLOW = 3
    const val HOME_INTERFACE_SIMPLE = 0

    const val PLAYER_INTERFACE_DEFAULT = 0
    const val PLAYER_INTERFACE_FADED = 1
    const val PLAYER_INTERFACE_CAROUSEL = 2

    const val TIMER_POSITION_TOP = 0
    const val TIMER_POSITION_CENTER = 1
    const val TIMER_POSITION_BOTTOM = 2

    const val VOLUME_KNOB_POSITION = "volume_knob_position"

    const val VOLUME_KNOB_POSITION_LEFT = 0
    const val VOLUME_KNOB_POSITION_CENTER = 1
    const val VOLUME_KNOB_POSITION_RIGHT = 2

    const val WEATHER_EFFECT = "weather_effect"
    const val WEATHER_EFFECT_OFF = 0
    const val WEATHER_EFFECT_AUTO = 1
    const val WEATHER_EFFECT_WINTER = 2
    const val WEATHER_EFFECT_AUTUMN = 3
    const val WEATHER_EFFECT_SUMMER = 4

    const val MAX_LANDSCAPE_MINIPLAYER_WIDTH = 1.0f
    const val MIN_LANDSCAPE_MINIPLAYER_WIDTH = 0f
    const val DEFAULT_LANDSCAPE_MINIPLAYER_WIDTH = 0.8f

    fun setLikeIconInsteadOfThumb(value: Boolean) {
        getSharedPreferences().edit { putBoolean(LIKE_ICON_INSTEAD_OF_HEART, value) }
    }

    fun isLikeIconInsteadOfThumb(): Boolean {
        return getSharedPreferences().getBoolean(LIKE_ICON_INSTEAD_OF_HEART, false)
    }

    fun setMarginAroundMiniplayer(value: Boolean) {
        getSharedPreferences().edit { putBoolean(MARGIN_AROUND_MINIPLAYER, value) }
    }

    fun isMarginAroundMiniplayer(): Boolean {
        return getSharedPreferences().getBoolean(MARGIN_AROUND_MINIPLAYER, true)
    }

    fun setMiniplayerWidth(value: Float) {
        getSharedPreferences().edit { putFloat(MINIPLAYER_WIDTH, value) }
    }

    fun getMiniplayerWidth(): Float {
        return getSharedPreferences().getFloat(MINIPLAYER_WIDTH, DEFAULT_LANDSCAPE_MINIPLAYER_WIDTH)
    }

    fun getHomeInterface(): Int {
        return getSharedPreferences()
            .getInt(HOME_INTERFACE, HOME_INTERFACE_DASHBOARD)
    }

    fun setHomeInterface(value: Int) {
        getSharedPreferences()
            .edit {
                putInt(HOME_INTERFACE, value)
            }
    }

    /**
     * Returns the currently selected full-screen player interface identifier.
     * Defaults to [PLAYER_INTERFACE_DEFAULT] if the preference has not been set yet.
     */
    fun getPlayerInterface(): Int {
        return getSharedPreferences()
            .getInt(PLAYER_INTERFACE, PLAYER_INTERFACE_DEFAULT)
    }

    fun isCarouselInterface(): Boolean {
        return getPlayerInterface() == PLAYER_INTERFACE_CAROUSEL
    }

    /**
     * Persists the selected full-screen player interface identifier.
     *
     * @param value one of [PLAYER_INTERFACE_DEFAULT] or [PLAYER_INTERFACE_FADED]
     */
    fun setPlayerInterface(value: Int) {
        getSharedPreferences()
            .edit {
                putInt(PLAYER_INTERFACE, value)
            }
    }

    fun isImmersiveMode(): Boolean {
        return getSharedPreferences()
            .getBoolean(IMMERSIVE_MODE, false)
    }

    fun setImmersiveMode(enabled: Boolean) {
        getSharedPreferences()
            .edit {
                putBoolean(IMMERSIVE_MODE, enabled)
            }
    }

    fun isVolumeControls(): Boolean {
        return getSharedPreferences()
            .getBoolean(VOLUME_CONTROLS, true)
    }

    fun setVolumeControls(enabled: Boolean) {
        getSharedPreferences()
            .edit {
                putBoolean(VOLUME_CONTROLS, enabled)
            }
    }

    fun isStackMediaControls(): Boolean {
        return getSharedPreferences()
            .getBoolean(STACK_MEDIA_CONTROLS, false)
    }

    fun setStackMediaControls(enabled: Boolean) {
        getSharedPreferences()
            .edit {
                putBoolean(STACK_MEDIA_CONTROLS, enabled)
            }
    }

    fun isForwardRewindButtons(): Boolean {
        return getSharedPreferences()
            .getBoolean(SHOW_FORWARD_REWIND_BUTTONS, true)
    }

    fun setForwardRewindButtons(enabled: Boolean) {
        getSharedPreferences()
            .edit {
                putBoolean(SHOW_FORWARD_REWIND_BUTTONS, enabled)
            }
    }

    fun getTimerPosition(): Int {
        return getSharedPreferences()
            .getInt(TIMER_POSITION, TIMER_POSITION_CENTER)
    }

    fun setTimerPosition(position: Int) {
        getSharedPreferences()
            .edit {
                putInt(TIMER_POSITION, position)
            }
    }

    fun getVolumeKnobPosition(): Int {
        return getSharedPreferences()
            .getInt(VOLUME_KNOB_POSITION, VOLUME_KNOB_POSITION_CENTER)
    }

    fun setVolumeKnobPosition(position: Int) {
        getSharedPreferences()
            .edit {
                putInt(VOLUME_KNOB_POSITION, position)
            }
    }

    fun getWeatherEffect(): Int {
        return getSharedPreferences()
            .getInt(WEATHER_EFFECT, WEATHER_EFFECT_OFF)
    }

    fun setWeatherEffect(effect: Int) {
        getSharedPreferences()
            .edit {
                putInt(WEATHER_EFFECT, effect)
            }
    }

    fun getWaveformOptics(): Float {
        return getSharedPreferences()
            .getFloat(WAVEFORM_OPTICS, 0f)
    }

    fun setWaveformOptics(value: Float) {
        getSharedPreferences()
            .edit {
                putFloat(WAVEFORM_OPTICS, value)
            }
    }

    /**
     * Returns whether the waveform seekbar should display the entire track at once
     * (full-track layout) instead of the default horizontally scrolling, playhead-centered
     * layout. Defaults to `false`.
     *
     * Use with [app.simple.felicity.decorations.seekbars.WaveformSeekbar.LAYOUT_MODE_FULL] /
     * [app.simple.felicity.decorations.seekbars.WaveformSeekbar.LAYOUT_MODE_SCROLLING].
     */
    fun isWaveformFullMode(): Boolean {
        return getSharedPreferences()
            .getBoolean(WAVEFORM_FULL_MODE, false)
    }

    /**
     * Persists the waveform seekbar's layout mode toggle.
     *
     * @param value `true` to show the entire track at once; `false` for the scrolling layout.
     */
    fun setWaveformFullMode(value: Boolean) {
        getSharedPreferences()
            .edit {
                putBoolean(WAVEFORM_FULL_MODE, value)
            }
    }

    /**
     * Returns true when the song list should appear before the album, artist,
     * and genre sections on detail pages. Songs lead by default.
     */
    fun isSongsFirstInPages(): Boolean {
        return getSharedPreferences()
            .getBoolean(SONGS_FIRST_IN_PAGES, true)
    }

    /**
     * Saves whether the song list should lead the page or trail the other
     * sections on detail pages.
     *
     * @param value true = songs first, false = other sections first.
     */
    fun setSongsFirstInPages(value: Boolean) {
        getSharedPreferences()
            .edit {
                putBoolean(SONGS_FIRST_IN_PAGES, value)
            }
    }

    /**
     * Saves which name a song list ordered by path should show.
     *
     * @param value one of [PATH_SORT_NAME_DISPLAY_NAME] or [PATH_SORT_NAME_DISPLAY_PATH].
     */
    fun setPathSortNameDisplay(value: Int) {
        getSharedPreferences()
            .edit {
                putInt(PATH_SORT_NAME_DISPLAY, value)
            }
    }

    /**
     * Returns which name a song list ordered by path should show. Tag titles are the default,
     * so a list only starts showing file names once the user asks for them.
     */
    fun getPathSortNameDisplay(): Int {
        return getSharedPreferences()
            .getInt(PATH_SORT_NAME_DISPLAY, PATH_SORT_NAME_DISPLAY_NAME)
    }

    /**
     * Checks whether a given panel should be shown in the browse grid and Simple Home list.
     * Returns true by default so nothing disappears on a fresh install — that would be rude.
     *
     * @param key one of the PANEL_VISIBLE_* constants in this object.
     */
    fun isPanelVisible(key: String): Boolean {
        return getSharedPreferences().getBoolean(key, true)
    }

    /**
     * Saves the visibility state for a given panel.
     *
     * @param key   one of the PANEL_VISIBLE_* constants in this object.
     * @param value true = show the panel, false = hide it.
     */
    fun setPanelVisible(key: String, value: Boolean) {
        getSharedPreferences().edit { putBoolean(key, value) }
    }

    /** Preference key for toggling Album Artists panel visibility. */
    const val PANEL_VISIBLE_ALBUM_ARTISTS = "panel_visible_album_artists"

    /** Preference key for toggling Composers panel visibility. */
    const val PANEL_VISIBLE_COMPOSERS = "panel_visible_composers"

    /** Preference key for toggling Genres panel visibility. */
    const val PANEL_VISIBLE_GENRES = "panel_visible_genres"

    /** Preference key for toggling Year panel visibility. */
    const val PANEL_VISIBLE_YEAR = "panel_visible_year"

    /** Preference key for toggling Playlists panel visibility. */
    const val PANEL_VISIBLE_PLAYLISTS = "panel_visible_playlists"

    /** Preference key for toggling Playing Queue panel visibility. */
    const val PANEL_VISIBLE_PLAYING_QUEUE = "panel_visible_playing_queue"

    /** Preference key for toggling Recently Added panel visibility. */
    const val PANEL_VISIBLE_RECENTLY_ADDED = "panel_visible_recently_added"

    /** Preference key for toggling Recently Played panel visibility. */
    const val PANEL_VISIBLE_RECENTLY_PLAYED = "panel_visible_recently_played"

    /** Preference key for toggling Most Played panel visibility. */
    const val PANEL_VISIBLE_MOST_PLAYED = "panel_visible_most_played"

    /** Preference key for toggling Favorites panel visibility. */
    const val PANEL_VISIBLE_FAVORITES = "panel_visible_favorites"

    /** Preference key for toggling Folders panel visibility. */
    const val PANEL_VISIBLE_FOLDERS = "panel_visible_folders"

    /** Preference key for toggling Folders Hierarchy panel visibility. */
    const val PANEL_VISIBLE_FOLDERS_HIERARCHY = "panel_visible_folders_hierarchy"

    /** Preference key for toggling Always Skipped panel visibility. */
    const val PANEL_VISIBLE_ALWAYS_SKIPPED = "panel_visible_always_skipped"

    const val PANEL_MOST_SKIPPED = "panel_most_skipped"
    const val PANEL_VISIBLE_BOOKMARKS = "panel_bookmarks"

    /**
     * All panel visibility keys collected in one handy set,
     * so you can loop over them without playing whack-a-mole with constants.
     */
    val ALL_PANEL_VISIBILITY_KEYS = setOf(
            PANEL_VISIBLE_ALBUM_ARTISTS,
            PANEL_VISIBLE_COMPOSERS,
            PANEL_VISIBLE_GENRES,
            PANEL_VISIBLE_YEAR,
            PANEL_VISIBLE_PLAYLISTS,
            PANEL_VISIBLE_PLAYING_QUEUE,
            PANEL_VISIBLE_RECENTLY_ADDED,
            PANEL_VISIBLE_RECENTLY_PLAYED,
            PANEL_VISIBLE_MOST_PLAYED,
            PANEL_VISIBLE_FAVORITES,
            PANEL_VISIBLE_FOLDERS,
            PANEL_VISIBLE_FOLDERS_HIERARCHY,
            PANEL_VISIBLE_ALWAYS_SKIPPED,
            PANEL_MOST_SKIPPED,
            PANEL_VISIBLE_BOOKMARKS
    )
}