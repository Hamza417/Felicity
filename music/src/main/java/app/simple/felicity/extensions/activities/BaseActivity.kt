package app.simple.felicity.extensions.activities

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.StrictMode
import android.provider.Settings
import android.util.Log
import android.view.WindowManager
import android.widget.FrameLayout
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.drawable.toDrawable
import androidx.core.graphics.scale
import androidx.core.os.ConfigurationCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import app.simple.felicity.core.constants.ThemeConstants
import app.simple.felicity.core.singletons.AppOrientation
import app.simple.felicity.databinding.DialogSureBinding
import app.simple.felicity.decorations.popups.SimpleDialog
import app.simple.felicity.engine.managers.MediaPlaybackManager
import app.simple.felicity.engine.managers.PlaybackStateManager
import app.simple.felicity.engine.services.FelicityPlayerService
import app.simple.felicity.engine.usb.UsbDacDriver
import app.simple.felicity.manager.SharedPreferences.registerEncryptedSharedPreferencesListener
import app.simple.felicity.manager.SharedPreferences.registerSharedPreferenceChangeListener
import app.simple.felicity.manager.SharedPreferences.unregisterEncryptedSharedPreferencesListener
import app.simple.felicity.manager.SharedPreferences.unregisterSharedPreferenceChangeListener
import app.simple.felicity.preferences.AlbumArtPreferences
import app.simple.felicity.preferences.AppearancePreferences
import app.simple.felicity.preferences.AudioPreferences
import app.simple.felicity.preferences.BehaviourPreferences
import app.simple.felicity.preferences.ConfigurationPreferences
import app.simple.felicity.preferences.ShufflePreferences
import app.simple.felicity.preferences.TrialPreferences
import app.simple.felicity.repository.covers.AudioCover
import app.simple.felicity.repository.database.instances.AudioDatabase
import app.simple.felicity.repository.models.AlbumArtColors
import app.simple.felicity.shared.utils.BarHeight
import app.simple.felicity.shared.utils.ContextUtils
import app.simple.felicity.shared.utils.LocaleUtils
import app.simple.felicity.theme.accents.AlbumArt
import app.simple.felicity.theme.accents.Felicity
import app.simple.felicity.theme.data.AlbumArtData
import app.simple.felicity.theme.data.MaterialYou.presetMaterialYouDynamicColors
import app.simple.felicity.theme.interfaces.ThemeChangedListener
import app.simple.felicity.theme.managers.ThemeManager
import app.simple.felicity.theme.managers.ThemeUtils
import app.simple.felicity.theme.models.Theme
import app.simple.felicity.theme.themes.dark.AlbumArtDark
import app.simple.felicity.theme.themes.dark.DarkTheme
import app.simple.felicity.theme.themes.light.AlbumArtLight
import app.simple.felicity.theme.themes.light.LightTheme
import app.simple.felicity.theme.tools.MonetPalette
import app.simple.felicity.utils.DateUtils.toDate
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import app.simple.felicity.manager.SharedPreferences as FelicitySharedPreferences

open class BaseActivity : AppCompatActivity(), SharedPreferences.OnSharedPreferenceChangeListener, ThemeChangedListener {

    protected var mediaController: MediaController? = null
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private lateinit var content: FrameLayout

    private var predictiveBackCallback: OnBackInvokedCallback? = null

    /** Active palette-extraction job. Canceled when a new song fires before the old one finishes. */
    private var paletteJob: Job? = null

    /** ID of the song whose palette is already applied — skip re-extraction for the same track. */
    private var lastPaletteSongId: Long = -1L

    private val volumeObserver by lazy {
        object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                super.onChange(selfChange, uri)
                syncDacVolume()
            }
        }
    }

    override fun attachBaseContext(newBase: Context?) {

        /**
         * Init global preferences here, it is a suspected low cost blocking call
         * in a singleton to keep the preferences alive and can be accessed globally
         */
        FelicitySharedPreferences.init(newBase!!)
        FelicitySharedPreferences.initEncrypted(newBase)
        registerSharedPreferenceChangeListener()
        registerEncryptedSharedPreferencesListener()

        super.attachBaseContext(
                /* newBase = */ ContextUtils.updateLocale(baseContext = newBase,
                                                          languageCode = ConfigurationPreferences.getAppLanguage())
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            presetMaterialYouDynamicColors()
        }

        AppOrientation.setOrientation(BarHeight.isLandscape(this))
        content = findViewById(android.R.id.content)
        ThemeManager.addListener(this)
        initTheme()
        content.setBackgroundColor(ThemeManager.theme.viewGroupTheme.backgroundColor)

        initMediaController()
        setStrictModePolicy()
        enableNotchArea()
        makeAppFullScreen()
        applyPredictiveBackGesture()
        observeSongChangesForPalette()

        // Sync DAC volume
        syncDacVolume()

        if (TrialPreferences.isFirstLaunchDateSet().not()) { // Only set once, on the very first launch
            val firstInstallTime = packageManager.getPackageInfo(packageName, 0).firstInstallTime
            TrialPreferences.setFirstLaunchDate(firstInstallTime)
            Log.d(TAG, "First install time set as trial start date: ${firstInstallTime.toDate()}")
        }

        /**
         * Keeps the instance of current locale of the app
         */
        LocaleUtils.setAppLocale(ConfigurationCompat.getLocales(resources.configuration)[0]!!)

        /**
         * Sets window flags for keeping the screen on
         */
        if (ConfigurationPreferences.isKeepScreenOn()) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        // Register activity's volume observer
        contentResolver.registerContentObserver(
                Settings.System.CONTENT_URI, true, volumeObserver)
    }

    /**
     * Observes [MediaPlaybackManager.songPositionFlow] so the album-art accent palette is refreshed
     * every time the track changes, without blocking the main thread or the media controller.
     *
     * Uses [ThemeUtils.isEffectiveAlbumArtTheme] to correctly detect album-art mode even when
     * the active theme is resolved through Follow System or Day/Night sub-theme settings.
     */
    private fun observeSongChangesForPalette() {
        lifecycleScope.launch {
            MediaPlaybackManager.songPositionFlow.collect {
                val isAlbumArtAccent = AppearancePreferences.getAccentColorName() == AlbumArt.IDENTIFIER
                val isAlbumArtTheme = ThemeUtils.isEffectiveAlbumArtTheme(resources)
                if (isAlbumArtAccent || isAlbumArtTheme) {
                    generateAlbumArtPalette()
                }
            }
        }
    }

    @OptIn(UnstableApi::class)
    private fun initMediaController() {
        val sessionToken =
            SessionToken(this,
                         ComponentName(this, FelicityPlayerService::class.java))

        controllerFuture =
            MediaController.Builder(this, sessionToken).buildAsync()

        val listener = Runnable {
            Log.d(TAG, "MediaController created successfully")
            mediaController = controllerFuture?.get()
            MediaPlaybackManager.setMediaController(mediaController!!)

            // Watch for a disconnection so we can restart the service the moment the
            // user tries to interact with the player again — no stale controller left behind.
            mediaController?.addListener(serviceDisconnectListener)

            restoreLastSongStateFromDatabase()
            generateAlbumArtPalette()
        }

        controllerFuture?.addListener(listener, MoreExecutors.directExecutor())
    }

    /**
     * Detects when the [FelicityPlayerService] has been killed while the app is still
     * on screen. The next time the user taps play/pause or any other control,
     * [ensureServiceRunning] will reconnect and hand the fresh controller back to
     * [MediaPlaybackManager] before the command is dispatched.
     */
    private val serviceDisconnectListener = object : androidx.media3.common.Player.Listener {
        override fun onEvents(player: androidx.media3.common.Player, events: androidx.media3.common.Player.Events) {
            if (mediaController?.isConnected == false) {
                Log.w(TAG, "MediaController disconnected — service likely died. Clearing stale reference.")
                MediaPlaybackManager.clearMediaController()
                mediaController = null
            }
        }
    }

    /**
     * Reconnects to [FelicityPlayerService] if the current [mediaController] is gone or
     * disconnected, then runs [onReady] once the new connection is established.
     *
     * Use this whenever the user triggers a playback command from a button inside the
     * app — it guarantees the service is alive before the command lands.
     */
    fun ensureServiceRunning(onReady: (MediaController) -> Unit) {
        val current = mediaController
        if (current != null && current.isConnected) {
            onReady(current)
            return
        }

        Log.d(TAG, "Service not connected — restarting FelicityPlayerService…")
        initMediaController()

        // Attach a one-shot callback that fires once the fresh controller is ready.
        controllerFuture?.addListener(Runnable {
            val fresh = controllerFuture?.get() ?: return@Runnable
            onReady(fresh)
        }, MoreExecutors.directExecutor())
    }

    private fun restoreLastSongStateFromDatabase() {
        // If the controller already has media items loaded (e.g. after a rotation where the
        // service kept running), skip the DB restore entirely to avoid re-preparing the player
        // which causes the brief audio freeze.
        if ((mediaController?.mediaItemCount ?: 0) > 0) {
            Log.d(TAG, "MediaController already has items, skipping DB restore (likely a rotation)")
            // Re-sync MediaPlaybackManager's in-memory queue with what the service has
            val currentIndex = mediaController?.currentMediaItemIndex ?: 0
            MediaPlaybackManager.notifyCurrentPosition(currentIndex)
            onStateReady()
            return
        }

        lifecycleScope.launch(Dispatchers.Default) {
            try {
                val audioDatabase = AudioDatabase.getInstance(applicationContext)
                val playbackState = PlaybackStateManager.fetchPlaybackState(audioDatabase)
                val lastSongs = PlaybackStateManager.getAudiosFromQueueIDs(audioDatabase)?.toList()

                Log.d(TAG, "Restoring playback state: index=${playbackState?.index}, position=${playbackState?.position}, queue size=${lastSongs?.size}")

                if (!lastSongs.isNullOrEmpty() && playbackState != null) {
                    withContext(Dispatchers.Main) {
                        /*
                         * Prefer a hash-based lookup so the index stays correct even when
                         * cascade deletions shifted queue positions.
                         *
                         * Three cases:
                         *  1. currentHash == 0  →  hash was never saved (old schema). Use the
                         *     raw saved index directly; it is the only information available.
                         *  2. currentHash != 0, match found  →  reliable; use the found index.
                         *  3. currentHash != 0, no match  →  the stored hash is stale, most
                         *     likely from a DB schema migration where the hash algorithm or
                         *     field semantics changed (e.g. auto-increment id previously stored
                         *     in the hash column). The raw index is equally untrustworthy in
                         *     this case, so reset to 0 rather than pointing at a random song.
                         */
                        val restoredIndex = when {
                            playbackState.currentHash == 0L -> {
                                playbackState.index.coerceIn(0, lastSongs.size - 1)
                            }
                            else -> {
                                val byHash = lastSongs.indexOfFirst { it.hash == playbackState.currentHash }
                                if (byHash >= 0) {
                                    byHash
                                } else {
                                    Log.w(TAG, "Hash lookup failed for currentHash=${playbackState.currentHash} — stale state after DB migration, resetting to position 0")
                                    0
                                }
                            }
                        }

                        // Apply the saved shuffle state BEFORE setSongs so the queue is
                        // shuffled (or not) from the very moment it is handed to ExoPlayer.
                        ShufflePreferences.setShuffleEnabled(playbackState.shuffle)

                        // Restore which queue slot was active so subsequent saves go to the
                        // correct slot and the queue-switcher popup shows the right label.
                        MediaPlaybackManager.setActiveQueueId(playbackState.activeQueueId)

                        MediaPlaybackManager.setSongs(
                                audios = lastSongs,
                                position = restoredIndex,
                                startPositionMs = playbackState.position.coerceAtLeast(0L),
                                isRestore = true
                        )
                        Log.d(TAG, "Playback state restored successfully (shuffle=${playbackState.shuffle}, queue=${playbackState.activeQueueId})")
                        onStateReady()
                    }
                } else {
                    // No saved queue (e.g. first-ever launch) – the DB may be empty because the
                    // scan hasn't finished yet. Observe the Flow and set the queue as soon as the
                    // first non-empty batch of songs arrives (works for both instant & delayed scans).
                    Log.d(TAG, "No valid playback state found – waiting for first songs from DB scan")
                    lifecycleScope.launch(Dispatchers.IO) {
                        try {
                            val dao = audioDatabase.audioDao() ?: return@launch
                            // first { } suspends until Room emits a non-empty list, then cancels.
                            val firstSongs = dao.getAllAudio().first { it.isNotEmpty() }
                            withContext(Dispatchers.Main) {
                                if (MediaPlaybackManager.getSongs().isEmpty()) {
                                    MediaPlaybackManager.setSongs(
                                            audios = firstSongs,
                                            position = 0,
                                            startPositionMs = 0L,
                                            isRestore = true
                                    )
                                    Log.d(TAG, "Default queue loaded on first launch: ${firstSongs.size} songs")
                                    onStateReady()
                                } else {
                                    Log.d(TAG, "Queue already populated by the time scan finished – skipping default load")
                                    onStateReady()
                                }
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Error waiting for first songs from DB", e)
                        }
                    }
                }
            } catch (e: NullPointerException) {
                Log.e(TAG, "Error restoring last song state: ${e.message}")
                e.printStackTrace()
            } catch (e: Exception) {
                Log.e(TAG, "Unexpected error restoring playback state", e)
                e.printStackTrace()
            }
        }
    }

    /**
     * Called on the main thread once the media queue and playback state have been fully
     * restored from the database (or determined to be empty on first launch).
     *
     * Subclasses should override this to perform any UI initialization that must wait
     * until songs and themes are ready, such as revealing the miniplayer.
     *
     * @author Hamza417
     */
    protected open fun onStateReady() = Unit

    protected fun generateAlbumArtPalette() {
        Log.d(TAG, "generateAlbumArtPalette() called")
        val isAlbumArtAccent = AppearancePreferences.getAccentColorName() == AlbumArt.IDENTIFIER
        val isAlbumArtTheme = ThemeUtils.isEffectiveAlbumArtTheme(resources)

        Log.d(TAG, "isAlbumArtAccent: $isAlbumArtAccent, isAlbumArtTheme: $isAlbumArtTheme")

        if (!isAlbumArtAccent && !isAlbumArtTheme) {
            Log.d(TAG, "generateAlbumArtPalette() returning early because neither AlbumArt accent nor theme is active.")
            return
        }

        val audio = MediaPlaybackManager.getCurrentSong()

        if (audio == null) {
            Log.w(TAG, "No current song for palette generation")

            /**
             * Only fall back to a plain light/dark theme when the user is actually in
             * album-art THEME mode. If only the accent is album-art-based, we should
             * leave the user's chosen theme (e.g. High Contrast Light) completely alone —
             * replacing it with a plain LightTheme here is what was causing HC Light to
             * visually render as regular Light theme while prefs still reported HC Light.
             */
            if (isAlbumArtTheme) {
                if (ThemeUtils.isDarkMode(resources)) {
                    ThemeManager.theme = DarkTheme()
                } else {
                    ThemeManager.theme = LightTheme()
                }
            }

            if (isAlbumArtAccent) {
                ThemeManager.accent = Felicity()
            }

            return
        }

        // Skip re-extraction when the same track is already applied.
        if (audio.id == lastPaletteSongId) {
            Log.d(TAG, "generateAlbumArtPalette() returning early because the same track (id: ${audio.id}) is already applied.")
            return
        }

        // Cancel any in-flight extraction for a previous song (e.g. rapid skipping).
        paletteJob?.cancel()

        paletteJob = lifecycleScope.launch(Dispatchers.IO) {
            try {
                val db = AudioDatabase.getInstance(applicationContext)

                // Check the cache before touching the bitmap — a simple row read is far
                // cheaper than decoding an image and running palette math on it.
                val cached = db.albumArtColorsDao().getColorsByHash(audio.hash)

                if (cached != null) {
                    withContext(Dispatchers.Main) {
                        val stillAlbumArtAccent = AppearancePreferences.getAccentColorName() == AlbumArt.IDENTIFIER
                        val albumArtThemeActive = ThemeUtils.isEffectiveAlbumArtTheme(resources)

                        if (!stillAlbumArtAccent && !albumArtThemeActive) return@withContext

                        lastPaletteSongId = audio.id

                        if (albumArtThemeActive) {
                            applyColorsToAlbumArtData(cached)
                            ThemeManager.theme = if (ThemeUtils.isEffectiveAlbumArtDark(resources)) {
                                AlbumArtDark()
                            } else {
                                AlbumArtLight()
                            }
                            Log.d(TAG, "Album art theme applied from cache for song ${audio.id}")
                        }

                        if (stillAlbumArtAccent) {
                            val albumArtAccent = AlbumArt().apply {
                                primaryAccentColor = cached.accent1_500
                                secondaryAccentColor = cached.accent1_300
                            }
                            ThemeManager.accent = albumArtAccent
                            Log.d(TAG, "Album art accent applied from cache for song ${audio.id}: ${albumArtAccent.hexes}")
                        }
                    }
                    return@launch
                }

                // Nothing in the cache — load the bitmap and run palette extraction.
                val rawBitmap: Bitmap = AudioCover.load(this@BaseActivity, audio) ?: return@launch

                // Downscale to a small thumbnail before palette math to keep CPU cost low.
                // 128x128 gives MonetPalette's 64-sample grid more than enough data.
                val thumb: Bitmap = withContext(Dispatchers.Default) {
                    val size = 128
                    if (rawBitmap.width > size || rawBitmap.height > size) {
                        rawBitmap.scale(size, size, filter = false).also {
                            if (it !== rawBitmap) rawBitmap.recycle()
                        }
                    } else {
                        rawBitmap
                    }
                }

                // Run palette extraction on the Default (CPU) dispatcher.
                val stylePref = AlbumArtPreferences.getPaletteStyle()
                val paletteStyle = when (stylePref) {
                    AlbumArtPreferences.PALETTE_STYLE_PASTEL -> MonetPalette.Style.PASTEL
                    AlbumArtPreferences.PALETTE_STYLE_CHIC -> MonetPalette.Style.CHIC
                    else -> MonetPalette.Style.RETRO
                }

                Log.i(TAG, "Applying palette style: $paletteStyle")

                val palette: MonetPalette = withContext(Dispatchers.Default) {
                    val p = MonetPalette(thumb, paletteStyle)
                    thumb.recycle()
                    p
                }

                withContext(Dispatchers.Main) {
                    // Guard: the accent setting may have changed while the coroutine was running.
                    val stillAlbumArtAccent = AppearancePreferences.getAccentColorName() == AlbumArt.IDENTIFIER
                    // Re-evaluate using the full effective-theme check (covers Follow System /
                    // Day-Night sub-theme selections, not just direct ALBUM_ART_* constants).
                    val albumArtThemeActive = ThemeUtils.isEffectiveAlbumArtTheme(resources)

                    if (!stillAlbumArtAccent && !albumArtThemeActive) return@withContext

                    lastPaletteSongId = audio.id

                    // Apply album art theme — independently of the accent.
                    // Populate AlbumArtData then push a brand-new Theme object into ThemeManager
                    // so that every registered ThemeChangedListener is notified automatically.
                    if (albumArtThemeActive) {
                        AlbumArtData.populate(palette)
                        ThemeManager.theme = if (ThemeUtils.isEffectiveAlbumArtDark(resources)) {
                            AlbumArtDark()
                        } else {
                            AlbumArtLight()
                        }
                        Log.d(TAG, "Album art theme applied for song ${audio.id}")
                    }

                    // Apply album art accent — independently of the theme.
                    // Creating a new AlbumArt accent and setting it on ThemeManager notifies
                    // every registered ThemeChangedListener via onAccentChanged.
                    if (stillAlbumArtAccent) {
                        val albumArtAccent = AlbumArt().apply {
                            primaryAccentColor = palette.accent1_500
                            secondaryAccentColor = palette.accent1_300
                        }
                        ThemeManager.accent = albumArtAccent
                        Log.d(TAG, "Album art accent applied for song ${audio.id}: ${albumArtAccent.hexes}")
                    }

                    // Snapshot the freshly populated colors on the Main thread so there
                    // is no risk of another coroutine mutating AlbumArtData while we read it.
                    val snapshot = AlbumArtColors(
                            audioHash = audio.hash,
                            headingTextColor = AlbumArtData.headingTextColor,
                            primaryTextColor = AlbumArtData.primaryTextColor,
                            secondaryTextColor = AlbumArtData.secondaryTextColor,
                            tertiaryTextColor = AlbumArtData.tertiaryTextColor,
                            quaternaryTextColor = AlbumArtData.quaternaryTextColor,
                            background = AlbumArtData.background,
                            highlightBackground = AlbumArtData.highlightBackground,
                            selectedBackground = AlbumArtData.selectedBackground,
                            dividerBackground = AlbumArtData.dividerBackground,
                            spotColor = AlbumArtData.spotColor,
                            switchOffColor = AlbumArtData.switchOffColor,
                            regularIconColor = AlbumArtData.regularIconColor,
                            secondaryIconColor = AlbumArtData.secondaryIconColor,
                            disabledIconColor = AlbumArtData.disabledIconColor,
                            headingTextColorDark = AlbumArtData.headingTextColorDark,
                            primaryTextColorDark = AlbumArtData.primaryTextColorDark,
                            secondaryTextColorDark = AlbumArtData.secondaryTextColorDark,
                            tertiaryTextColorDark = AlbumArtData.tertiaryTextColorDark,
                            quaternaryTextColorDark = AlbumArtData.quaternaryTextColorDark,
                            backgroundDark = AlbumArtData.backgroundDark,
                            highlightBackgroundDark = AlbumArtData.highlightBackgroundDark,
                            selectedBackgroundDark = AlbumArtData.selectedBackgroundDark,
                            dividerBackgroundDark = AlbumArtData.dividerBackgroundDark,
                            spotColorDark = AlbumArtData.spotColorDark,
                            switchOffColorDark = AlbumArtData.switchOffColorDark,
                            regularIconColorDark = AlbumArtData.regularIconColorDark,
                            secondaryIconColorDark = AlbumArtData.secondaryIconColorDark,
                            disabledIconColorDark = AlbumArtData.disabledIconColorDark,
                            accent1_500 = palette.accent1_500,
                            accent1_300 = palette.accent1_300,
                    )

                    // Persist on IO without making the user wait for it.
                    lifecycleScope.launch(Dispatchers.IO) {
                        db.albumArtColorsDao().insertColors(snapshot)
                        Log.d(TAG, "Album art colors cached for song ${audio.id} (hash=${audio.hash})")
                    }
                }
            } catch (e: FileNotFoundException) {
                Log.w(TAG, "Album art not found for song ${audio.id}", e)
            } catch (e: Exception) {
                Log.e(TAG, "Error generating album art palette for song ${audio.id}", e)
            }
        }
    }

    /**
     * Copies all color values from a cached [AlbumArtColors] row directly into [AlbumArtData]
     * so the UI picks up the right colors without any bitmap work.
     *
     * This is the fast path — called when we already have the palette in the database
     * from a previous play of the same track.
     */
    private fun applyColorsToAlbumArtData(colors: AlbumArtColors) {
        AlbumArtData.headingTextColor = colors.headingTextColor
        AlbumArtData.primaryTextColor = colors.primaryTextColor
        AlbumArtData.secondaryTextColor = colors.secondaryTextColor
        AlbumArtData.tertiaryTextColor = colors.tertiaryTextColor
        AlbumArtData.quaternaryTextColor = colors.quaternaryTextColor
        AlbumArtData.background = colors.background
        AlbumArtData.highlightBackground = colors.highlightBackground
        AlbumArtData.selectedBackground = colors.selectedBackground
        AlbumArtData.dividerBackground = colors.dividerBackground
        AlbumArtData.spotColor = colors.spotColor
        AlbumArtData.switchOffColor = colors.switchOffColor
        AlbumArtData.regularIconColor = colors.regularIconColor
        AlbumArtData.secondaryIconColor = colors.secondaryIconColor
        AlbumArtData.disabledIconColor = colors.disabledIconColor
        AlbumArtData.headingTextColorDark = colors.headingTextColorDark
        AlbumArtData.primaryTextColorDark = colors.primaryTextColorDark
        AlbumArtData.secondaryTextColorDark = colors.secondaryTextColorDark
        AlbumArtData.tertiaryTextColorDark = colors.tertiaryTextColorDark
        AlbumArtData.quaternaryTextColorDark = colors.quaternaryTextColorDark
        AlbumArtData.backgroundDark = colors.backgroundDark
        AlbumArtData.highlightBackgroundDark = colors.highlightBackgroundDark
        AlbumArtData.selectedBackgroundDark = colors.selectedBackgroundDark
        AlbumArtData.dividerBackgroundDark = colors.dividerBackgroundDark
        AlbumArtData.spotColorDark = colors.spotColorDark
        AlbumArtData.switchOffColorDark = colors.switchOffColorDark
        AlbumArtData.regularIconColorDark = colors.regularIconColorDark
        AlbumArtData.secondaryIconColorDark = colors.secondaryIconColorDark
        AlbumArtData.disabledIconColorDark = colors.disabledIconColorDark
    }

    private fun initTheme() {
        ThemeUtils.setAppTheme(resources)
        ThemeUtils.setBarColors(resources, window)
        ThemeUtils.updateNavAndStatusColors(resources, window)

        val isAlbumArtAccent = AppearancePreferences.getAccentColorName() == AlbumArt.IDENTIFIER
        val isAlbumArtTheme = ThemeUtils.isEffectiveAlbumArtTheme(resources)

        // Set a regular accent immediately. Album art accent is applied asynchronously via
        // generateAlbumArtPalette once the bitmap is loaded and must not be pre-empted here.
        if (!isAlbumArtAccent) {
            ThemeManager.accent = when (val accentName = AppearancePreferences.getAccentColorName()) {
                null -> Felicity().also {
                    AppearancePreferences.setAccentColorName(it.identifier)
                }
                else -> ThemeManager.getAccentByName(accentName)
            }
        }

        // Trigger palette extraction whenever either album art mode is active.
        // The extraction method handles both cases independently on the main thread.
        if (isAlbumArtAccent || isAlbumArtTheme) {
            generateAlbumArtPalette()
        }
    }

    private fun makeAppFullScreen() {
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.navigationBarDividerColor = Color.TRANSPARENT
    }

    private fun enableNotchArea() {
        window.attributes.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
    }

    private fun setStrictModePolicy() {
        StrictMode.setVmPolicy(
                StrictMode.VmPolicy.Builder()
                    .detectAll()
                    .build())
    }

    private fun applyPredictiveBackGesture() {
        if (BehaviourPreferences.isPredictiveBackEnabled()) {
            enablePredictiveBack(this)
        } else {
            disablePredictiveBack(this) {
                // Handle back press manually
                onBackPressedDispatcher.onBackPressed()
            }
        }
    }

    private fun disablePredictiveBack(activity: Activity, onBack: () -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && predictiveBackCallback == null) {
            predictiveBackCallback = OnBackInvokedCallback {
                onBack()
            }
            activity.onBackInvokedDispatcher.registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_OVERLAY,
                    predictiveBackCallback!!
            )
        }
    }

    private fun enablePredictiveBack(activity: Activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && predictiveBackCallback != null) {
            activity.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(predictiveBackCallback!!)
            predictiveBackCallback = null
        }
    }

    protected fun withSureDialog(onResult: (Boolean) -> Unit) {
        SimpleDialog.Builder(
                container = content,
                inflateBinding = DialogSureBinding::inflate)
            .onViewCreated { binding ->
                /* no-op */
            }.onDialogInflated { binding, dismiss, _ ->
                binding.sure.setOnClickListener {
                    onResult(true)
                    dismiss()
                }

                binding.cancel.setOnClickListener {
                    onResult(false)
                    dismiss()
                }
            }
            .onDismiss {
                /* no-op */
            }
            .build()
            .show()
    }

    fun clearColors() {
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching {
                AudioDatabase.getInstance(applicationContext)
                    .albumArtColorsDao()
                    .deleteAllColors()
            }.onSuccess {
                Log.i(TAG, "Saved album art palettes have been purged")
                lastPaletteSongId = -1L // reset the last palette memory
                generateAlbumArtPalette() // Generate new colors immediately
            }.onFailure { throwable ->
                Log.e(TAG, "Failed to purge album art palettes", throwable)
            }
        }
    }

    /**
     * Pushes the current system volume to the USB DAC's hardware Feature Unit so
     * the DAC output level stays paired with the Android media volume. Safe to call
     * even when no DAC is connected — [UsbDacDriver.setHardwareVolume] no-ops.
     */
    private fun syncDacVolume() {
        if (AudioPreferences.isUsbDacEnabled().not()) {
            Log.d(TAG, "USB DAC is not enabled, skipping volume sync")
        }

        UsbDacDriver.getInstance(applicationContext).syncSystemVolumeToDac()
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterSharedPreferenceChangeListener()
        unregisterEncryptedSharedPreferencesListener()
        ThemeManager.removeListener(this)

        // Skip releasing the MediaController on configuration changes (e.g. rotation).
        // The service keeps playing; tearing down and rebuilding the controller causes
        // a brief audio freeze because setMediaItems + prepare() is called again on reconnect.
        if (!isChangingConfigurations) {
            MediaPlaybackManager.stopSeekPositionUpdates()
            try {
                mediaController?.let {
                    MediaPlaybackManager.clearMediaController()
                    it.release()
                }
                MediaController.releaseFuture(controllerFuture!!)
            } catch (e: NullPointerException) {
                e.printStackTrace()
            }
        }

        // Unregister volume observer
        contentResolver.unregisterContentObserver(volumeObserver)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (AppearancePreferences.getTheme() == ThemeConstants.MATERIAL_YOU_DARK ||
                    AppearancePreferences.getTheme() == ThemeConstants.MATERIAL_YOU_LIGHT) {
                recreate()
            }
        }
        initTheme()
    }

    override fun onThemeChanged(theme: Theme, animate: Boolean) {
        ThemeUtils.setBarColors(resources, window)
        content.setBackgroundColor(ThemeManager.theme.viewGroupTheme.backgroundColor)
        window.setBackgroundDrawable(ThemeManager.theme.viewGroupTheme.backgroundColor.toDrawable())
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        when (key) {
            AppearancePreferences.ACCENT_COLOR -> {
                initTheme()
            }
            AppearancePreferences.THEME -> {
                // Reset the cached song ID so the palette is always regenerated when switching
                // to or from an album art theme, ensuring fresh colors are applied immediately.
                lastPaletteSongId = -1L
                initTheme()
            }
            AlbumArtPreferences.ALBUM_ART_PALETTE_STYLE -> {
                clearColors()
            }
            BehaviourPreferences.PREDICTIVE_BACK -> {
                applyPredictiveBackGesture()
            }
        }
    }

    companion object {
        const val TAG = "BaseActivity"
    }
}
