package app.simple.felicity.extensions.fragments

import android.content.SharedPreferences
import android.os.Bundle
import android.os.SystemClock
import android.text.format.DateUtils
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.fragment.app.viewModels
import androidx.lifecycle.lifecycleScope
import app.simple.felicity.R
import app.simple.felicity.core.maths.Number.toNegative
import app.simple.felicity.databinding.DialogBookmarkMenuBinding
import app.simple.felicity.decorations.helpers.SwipeDownToCloseListener
import app.simple.felicity.decorations.highlight.HighlightTextView
import app.simple.felicity.decorations.lrc.view.FelicityLineLyricsView
import app.simple.felicity.decorations.pager.CarouselTransformers
import app.simple.felicity.decorations.pager.FelicityPager
import app.simple.felicity.decorations.pager.ImagePageAdapter
import app.simple.felicity.decorations.popups.SimpleDialog
import app.simple.felicity.decorations.ripple.DynamicRippleImageButton
import app.simple.felicity.decorations.seekbars.WaveformSeekbar
import app.simple.felicity.decorations.theme.ThemeImageButton
import app.simple.felicity.decorations.utils.TextViewUtils.setTextWithEffect
import app.simple.felicity.decorations.utils.TextViewUtils.setTextWithFade
import app.simple.felicity.decorations.views.FavoriteButton
import app.simple.felicity.decorations.views.FelicityMediaControls
import app.simple.felicity.decorations.views.FelicityVisualizer
import app.simple.felicity.decorations.views.FlexStackLayout
import app.simple.felicity.dialogs.app.AudioPipelineDialog.Companion.showAudioPipeline
import app.simple.felicity.dialogs.player.SleepTimerDialog.Companion.openSleepTimerDialog
import app.simple.felicity.dialogs.player.VisualizerMenu.Companion.showVisualizerMenu
import app.simple.felicity.dialogs.player.WaveformMenu.Companion.showWaveformMenu
import app.simple.felicity.engine.managers.MediaPlaybackManager
import app.simple.felicity.engine.managers.VisualizerManager
import app.simple.felicity.engine.usb.UsbDacManager
import app.simple.felicity.engine.utils.PcmInfoFormatter
import app.simple.felicity.extensions.fragments.BasePlayerFragment.Companion.RAPID_SKIP_WINDOW_MS
import app.simple.felicity.glide.util.ArtCoverDiag
import app.simple.felicity.glide.util.AudioCoverUtils.DEFAULT_ART_DEBOUNCE_MS
import app.simple.felicity.glide.util.AudioCoverUtils.cancelArtCover
import app.simple.felicity.glide.util.AudioCoverUtils.loadArtCoverDebounced
import app.simple.felicity.glide.util.AudioCoverUtils.loadArtCoverWithPayloadDebounced
import app.simple.felicity.preferences.AlbumArtPreferences
import app.simple.felicity.preferences.AudioPreferences
import app.simple.felicity.preferences.PlayerPreferences
import app.simple.felicity.preferences.UserInterfacePreferences
import app.simple.felicity.repository.constants.MediaConstants
import app.simple.felicity.repository.models.Audio
import app.simple.felicity.repository.utils.AudioUtils.getProperAlbum
import app.simple.felicity.repository.utils.AudioUtils.getProperArtists
import app.simple.felicity.repository.utils.AudioUtils.getProperTitle
import app.simple.felicity.ui.panels.Equalizer
import app.simple.felicity.ui.panels.Lyrics
import app.simple.felicity.ui.panels.PlayingQueue
import app.simple.felicity.ui.panels.Search
import app.simple.felicity.viewmodels.player.BookmarksViewModel
import app.simple.felicity.viewmodels.player.LyricsViewModel
import app.simple.felicity.viewmodels.player.WaveformViewModel
import kotlinx.coroutines.launch

/**
 * Abstract base fragment that provides all common player UI logic shared between
 * player interface variants. Concrete subclasses supply their own layout by
 * implementing [onCreateView] and providing each required view through the
 * abstract view properties declared below.
 *
 * The base class handles waveform loading, visualizer wiring, seekbar updates,
 * repeat mode toggling, favorite toggling, and all album-art pager synchronization.
 * Subclasses only need to inflate their specific layout and wire the abstract
 * properties to the corresponding ViewBinding fields.
 *
 * @author Hamza417
 */
abstract class BasePlayerFragment : MediaFragment() {

    private var imagePageAdapter: ImagePageAdapter? = null

    /** Song IDs in the order the pager's pages currently represent them. */
    private var pagerSongIds: List<Long> = emptyList()
    private var swipeDownListener: SwipeDownToCloseListener? = null

    /** ViewModel that decodes and exposes the per-second waveform amplitude data. */
    private val waveformViewModel: WaveformViewModel by viewModels()

    /** Reads lyrics data from the shared [LyricsManager] — no separate load needed. */
    private val lyricsViewModel: LyricsViewModel by viewModels()

    /** Reads bookmark data from the shared [BookmarksManager] — updates automatically on song changes. */
    private val bookmarksViewModel: BookmarksViewModel by viewModels()

    /**
     * Holds an [Audio] track whose waveform has been requested but whose load has been
     * intentionally deferred because ExoPlayer has not yet reached the playing state.
     * Cleared to `null` as soon as [loadWaveformWhenReady] actually kicks off the decode.
     */
    private var pendingWaveformAudio: Audio? = null

    /**
     * Tracks the ID of the last song for which [onAudio] performed a full seekbar reset.
     * Used to distinguish a genuine song change from a lifecycle re-emission (e.g., a
     * predictive back gesture that is canceled), so that [setDurationWithReset] is not
     * called again for the same song and the seekbar does not reanimate from position 0.
     */
    private var lastLoadedAudioId: Long = -1L

    /**
     * [SystemClock.uptimeMillis] of the last time the pager actually moved to another page.
     * Drives [artCoverDebounceDelay]: a page bound right after a move is considered part of
     * a skip burst and gets its cover request debounced.
     */
    private var lastPagerMoveUptime: Long = 0L

    /** Track whose waveform decode is currently parked behind [waveformLoadRunnable]. */
    private var waveforLoadAudio: Audio? = null

    /** Uptime of the previous waveform request, used to detect a skip burst. */
    private var lastWaveformRequestUptime: Long = 0L

    /** Deferred waveform decode; rescheduled (not stacked) on every track change. */
    private val waveformLoadRunnable = Runnable {
        waveforLoadAudio?.let { startWaveformLoad(it) }
    }

    /** Memoised seekbar time labels — see [elapsedLabel]. */
    private var leftLabelSeconds: Long = -1L
    private var leftLabelText: String = ""
    private var rightLabelSeconds: Long = -1L
    private var rightLabelText: String = ""

    /**
     * True if the immersive view controls are currently being shown.
     * This is saved across configuration changes.
     */
    private var isImmersiveControlsVisible = true

    /**
     * Timer used to fade out buttons in immersive mode.
     */
    private val immersiveFadeRunnable = Runnable {
        fadeImmersiveViews(false)
    }

    /** The pager that cycles through album art pages. */
    protected abstract val pager: FelicityPager

    /** The text view showing the current queue position (e.g. "3/12"). */
    protected abstract val count: TextView

    /** The button that opens the search panel. */
    protected abstract val search: View

    /** The button that opens the sleep timer dialog. */
    protected abstract val sleepTimer: DynamicRippleImageButton

    /** The button that opens the overflow / song menu dialog. */
    protected abstract val menu: View

    /** The repeat mode indicator and toggle button. */
    protected abstract val repeat: ImageView

    /** The text view that shows PCM format info for the current track. */
    protected abstract val pcmInfo: TextView

    /** The waveform seekbar that shows playback progress. */
    protected abstract val waveformSeekbar: WaveformSeekbar

    /** The button that navigates to the lyrics panel. */
    protected abstract val lyrics: View

    /** The animated heart button that toggles the favorite state. */
    protected abstract val favorite: FavoriteButton

    /** The button that opens the equalizer panel. */
    protected abstract val equalizer: View

    /** The button that opens the Milkdrop visualizer panel. */
    protected abstract val visualizerButton: View

    /** The in-player FFT visualizer overlay. */
    protected abstract val visualizer: FelicityVisualizer

    /** The text view that shows the track title. */
    protected abstract val title: TextView

    /** The text view that shows the artist name(s). */
    protected abstract val artist: TextView

    /** The text view that shows the album name. */
    protected abstract val album: TextView

    /** shuffle button */
    protected abstract val shuffle: HighlightTextView

    /** LRC view that shows synced lyrics lines. */
    protected abstract val lrc: FelicityLineLyricsView

    /** Seekbar container that holds the waveform seekbar and media controls. */
    protected abstract val seekbarContainer: FlexStackLayout

    /**
     * The five-button media control bar. Providing this lets the base class drive
     * the grow/shrink animation on the play button whenever the playback state changes.
     */
    protected abstract val mediaControls: FelicityMediaControls

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_IMMERSIVE_CONTROLS_VISIBLE, isImmersiveControlsVisible)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        savedInstanceState?.let {
            isImmersiveControlsVisible = it.getBoolean(KEY_IMMERSIVE_CONTROLS_VISIBLE, true)
        }

        swipeDownListener = SwipeDownToCloseListener(this, requireView())

        requireView().setOnTouchListener { view, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN,
                MotionEvent.ACTION_UP -> {
                    resetImmersiveFadeTimer()
                    view.performClick()
                }
            }
            swipeDownListener?.passOnTouchEvent(event) ?: false
        }

        requireHiddenMiniPlayer()
        requireImmersiveMode()
        updateState()
        setVisualizerState()
        setLyricsState()
        updateMediaControlOverlap()
        updateSleepTimerIcon()

        mediaControls.showSeekButtons = UserInterfacePreferences.isForwardRewindButtons()
        seekbarContainer.justifyMode = FlexStackLayout.JustifyMode.SPACE_EVENLY

        if (PlayerPreferences.isShowLyrics()) {
            if (UserInterfacePreferences.isSimpleInterface() || UserInterfacePreferences.isCarouselInterface()) {
                lrc.setShowBackground(false)
                lrc.setTextSizeSp(12F)
                lrc.isSingleLine = true

                pager.carouselPageTransformer = when (PlayerPreferences.getCarouselAnimation()) {
                    PlayerPreferences.CAROUSEL_ANIMATION_DEPTH -> CarouselTransformers.DEPTH
                    PlayerPreferences.CAROUSEL_ANIMATION_FADE -> CarouselTransformers.FADE
                    PlayerPreferences.CAROUSEL_ANIMATION_ARTFLOW -> CarouselTransformers.ARTFLOW
                    PlayerPreferences.CAROUSEL_ANIMATION_TILT -> CarouselTransformers.TILT
                    else -> CarouselTransformers.DEPTH
                }
            }
        }

        // Mirror swipe-down-to-close behavior on the album art pager so that a downward
        // swipe on the cover image dismisses the player, exactly like swiping on any other
        // area of the screen.
        //
        // The pager consumes ACTION_DOWN, so SwipeDownToCloseListener never sees it and its
        // isDragging flag stays false, causing every forwarded ACTION_MOVE to be silently
        // dropped. passExternalDrag() bootstraps initialY + isDragging on the first call
        // using the reconstructed drag-start position, and endExternalDrag() runs the
        // dismiss-or-snap-back logic that ACTION_UP would normally trigger.
        pager.setOnVerticalDragListener(object : FelicityPager.OnVerticalDragListener {
            override fun onVerticalDrag(totalDeltaY: Float, event: MotionEvent) {
                resetImmersiveFadeTimer()
                // event.rawY - totalDeltaY reconstructs the raw Y at gesture start.
                swipeDownListener?.passExternalDrag(event, event.rawY - totalDeltaY)
            }

            override fun onVerticalDragEnd(totalDeltaY: Float, velocityY: Float, event: MotionEvent) {
                resetImmersiveFadeTimer()
                // The listener tracks the gesture in raw coordinates. event.y is local to the
                // pager, which moves as the root is translated, so subtracting totalDeltaY
                // reports a larger drag distance than the finger actually travelled.
                swipeDownListener?.endExternalDrag(event.rawY)
            }
        })

        pager.setAdapter(
                ImagePageAdapter(
                        count = MediaPlaybackManager.getSongs().size,
                        provider = { pos, iv ->
                            val audio = MediaPlaybackManager.getSongs()[pos]
                            // While the user is machine-gunning the next button the page is
                            // recycled long before the timer fires, so debouncing here means
                            // a skip costs no decode at all instead of a 1280² bitmap each
                            // time. A page that stays bound — the one the user lands on, or
                            // the first page after opening the player — loads as usual.
                            val delay = artCoverDebounceDelay()
                            if (UserInterfacePreferences.isCarouselInterface() || UserInterfacePreferences.isSimpleInterface()) {
                                iv.loadArtCoverWithPayloadDebounced(audio, delay, alwaysFade = true)
                            } else {
                                iv.loadArtCoverDebounced(
                                        item = audio,
                                        delayMs = delay,
                                        shadow = false,
                                        crop = true,
                                        roundedCorners = false,
                                        blur = false,
                                        greyscale = AlbumArtPreferences.isGreyscaleEnabled(),
                                        darken = false,
                                        alwaysFade = true
                                )
                            }
                        },
                        scaleType = if (UserInterfacePreferences.isCarouselInterface()) {
                            ImageView.ScaleType.FIT_CENTER
                        } else {
                            ImageView.ScaleType.CENTER_CROP
                        },
                        canceller = { iv ->
                            iv.cancelArtCover()
                        },
                        onClick = { _, _ ->
                            resetImmersiveFadeTimer()
                        },
                        onLongClick = { pos, iv ->
                            openMenu()
                            true
                        }
                ).also { imagePageAdapter = it },
        )

        // Jump to the currently playing song immediately after the adapter is set.
        // Using smoothScroll=false so the correct page (and its cover art) is shown
        // from the very first frame, even when position == 0.
        val initialPosition = MediaPlaybackManager.getCurrentSongPosition()
        pagerSongIds = MediaPlaybackManager.getSongs().map { it.id }
        pager.setCurrentItem(initialPosition, smoothScroll = false)
        count.text = buildString {
            append(initialPosition + 1)
            append("/")
            append(MediaPlaybackManager.getSongs().size)
        }

        pager.addOnPageChangeListener(object : FelicityPager.OnPageChangeListener {
            override fun onPageSelected(position: Int, fromUser: Boolean) {
                super.onPageSelected(position, fromUser)
                if (fromUser) {
                    MediaPlaybackManager.updatePosition(position)
                }
            }
        })

        mediaControls.setMediaControlListener(object : FelicityMediaControls.Companion.MediaControlListener {
            override fun onPreviousClick() {
                MediaPlaybackManager.previous()
            }

            override fun onNextClick() {
                MediaPlaybackManager.next()
            }

            override fun onPlayClick() {
                // If the service was killed while the app was open, reconnect first
                // then flip the play state — nobody wants to tap play and get silence.
                val baseActivity = activity as? app.simple.felicity.extensions.activities.BaseActivity
                if (baseActivity != null && !MediaPlaybackManager.isPlaying()
                        && baseActivity.mediaController == null) {
                    baseActivity.ensureServiceRunning {
                        MediaPlaybackManager.flipState()
                    }
                } else {
                    MediaPlaybackManager.flipState()
                }
            }

            override fun onForwardStep() {
                MediaPlaybackManager.seekRelative(SEEK_PER_PULSE_MS)
            }

            override fun onRewindStep() {
                MediaPlaybackManager.seekRelative(SEEK_PER_PULSE_MS.toNegative())
            }
        })

        count.setOnClickListener {
            openFragment(PlayingQueue.newInstance(fromPlayer = true), PlayingQueue.TAG)
        }

        artist.setOnClickListener {
            openArtistPage(MediaPlaybackManager.getCurrentSong() ?: return@setOnClickListener)
        }

        album.setOnClickListener {
            openAlbumPage(MediaPlaybackManager.getCurrentSong() ?: return@setOnClickListener)
        }

        search.setOnClickListener {
            openFragment(Search.newInstance(), Search.TAG)
        }

        sleepTimer.setOnClickListener {
            childFragmentManager.openSleepTimerDialog()
        }

        menu.setOnClickListener {
            openMenu()
        }

        repeat.setOnClickListener {
            val current = PlayerPreferences.getRepeatMode()
            val next = when (current) {
                MediaConstants.REPEAT_OFF -> MediaConstants.REPEAT_QUEUE
                MediaConstants.REPEAT_QUEUE -> MediaConstants.REPEAT_ONE
                else -> MediaConstants.REPEAT_OFF
            }
            PlayerPreferences.setRepeatMode(next)
            updateRepeatButtonIcon(next)
        }

        pcmInfo.setOnClickListener {
            // TODO - remove this when we have audio processor support on 32bit mode
            if (shouldShowProcessors()) {
                childFragmentManager.showAudioPipeline()
            } else {
                showWarning("All processors are disabled. PCM info is not available in 32-bit output mode.")
            }
        }

        pcmInfo.setOnLongClickListener {
            PlayerPreferences.setPcmInfoMode((PlayerPreferences.getPcmInfoMode() + 1) % 3)
            true
        }

        // Observe repeat mode changes from the service (e.g. on startup).
        viewLifecycleOwner.lifecycleScope.launch {
            MediaPlaybackManager.repeatModeFlow.collect { repeatMode ->
                updateRepeatButtonIcon(repeatMode)
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            MediaPlaybackManager.sleepTimerStateFlow.collect {
                updateSleepTimerIcon()
            }
        }

        // Set initial icon based on saved preference.
        updateRepeatButtonIcon(PlayerPreferences.getRepeatMode())

        waveformSeekbar.setOnSeekListener(object : WaveformSeekbar.OnSeekListener {
            override fun onSeekEnd(positionMs: Long) {
                MediaPlaybackManager.seekTo(positionMs)

                if (UserInterfacePreferences.isImmersiveMode()) {
                    waveformSeekbar.hideLabels()
                }
            }

            override fun onSeekStart() {
                if (UserInterfacePreferences.isImmersiveMode()) {
                    waveformSeekbar.showLabels()
                }
            }
        })

        waveformSeekbar.setOnFlingEndListener { positionMs ->
            MediaPlaybackManager.seekTo(positionMs)

            if (UserInterfacePreferences.isImmersiveMode()) {
                waveformSeekbar.hideLabels()
            }
        }

        // When the user taps a bar (no drag) we show the bookmark context menu
        // anchored to the tapped position so they can add or remove a bookmark there.
        //        seekbar.setOnBarTapListener { positionMs ->
        //            openBookmarkMenu(positionMs)
        //        }

        waveformSeekbar.setOnBarLongTapListener { positionMs ->
            openBookmarkMenu(positionMs)
        }

        // The label providers run on every seekbar draw — several times per second while
        // playback advances. DateUtils.formatElapsedTime() builds a Formatter and a
        // StringBuilder per call, which is a steady drip of garbage on the main thread
        // (issue #224, seen as `Formatter$FormatSpecifier.printInteger` in the traces).
        // The labels only change once per second, so memoise them.
        waveformSeekbar.setLeftLabelProvider { progress, _, _ ->
            if (progress / 1000L != leftLabelSeconds) {
                leftLabelSeconds = progress / 1000L
                leftLabelText = DateUtils.formatElapsedTime(leftLabelSeconds)
            }
            leftLabelText
        }

        waveformSeekbar.setRightLabelProvider { _, _, max ->
            if (max / 1000L != rightLabelSeconds) {
                rightLabelSeconds = max / 1000L
                rightLabelText = DateUtils.formatElapsedTime(rightLabelSeconds)
            }
            rightLabelText
        }

        // Observe waveform amplitude data from the ViewModel.
        waveformViewModel.getWaveformData().observe(viewLifecycleOwner) { amplitudes ->
            waveformSeekbar.setAmplitudes(amplitudes)
        }

        lyrics.setOnClickListener {
            openFragment(Lyrics.newInstance(), Lyrics.TAG)
        }

        favorite.setOnClickListener {
            toggleFavorite()
        }

        equalizer.setOnClickListener {
            if (shouldShowProcessors()) {
                openFragment(Equalizer.newInstance(), Equalizer.TAG)
            } else {
                showWarning("All processors are disabled. EQ is not available in 32-bit output mode.")
            }
        }

        visualizerButton.setOnClickListener {
            if (shouldShowProcessors()) {
                childFragmentManager.showVisualizerMenu()
            } else {
                showWarning("All processors are disabled. Visualizers are not available in 32-bit output mode.")
            }
        }

        // Collect lyrics from the shared manager. When this screen and the full Lyrics panel
        // are both open, they both read from the exact same StateFlow so they always agree.
        viewLifecycleOwner.lifecycleScope.launch {
            lyricsViewModel.lrcData.collect { lrcData ->
                if (PlayerPreferences.isShowLyrics()) {
                    if (lrcData == null) {
                        Log.d(TAG, "Lyrics are loading for the current song.")
                    } else if (lrcData.isEmpty) {
                        Log.d(TAG, "No lyrics found for the current song.")
                        lrc.setLrcData(lrcData)
                    } else {
                        Log.d(TAG, "Loaded lyrics with ${lrcData.size()} lines.")
                        lrc.setLrcData(
                                lrcData, MediaPlaybackManager.getSeekPosition() + lyricsViewModel.syncOffset)
                    }
                } else {
                    lrc.clear()
                    Log.d(TAG, "Lyrics are disabled in preferences; skipping LRC update.")
                }
            }
        }

        // Collect bookmarks from the shared manager and push the timestamp set to the
        // seekbar so the dot indicators always match what is stored in the database.
        viewLifecycleOwner.lifecycleScope.launch {
            bookmarksViewModel.bookmarks.collect { bookmarkList ->
                waveformSeekbar.bookmarks = bookmarkList.map { it.timestampMs }.toSet()
            }
        }
    }

    override fun getShuffleButton(): HighlightTextView? {
        return shuffle
    }

    override fun onShuffleClicked() {
        super.onShuffleClicked()
        shuffleMediaItems(songs = MediaPlaybackManager.getSongs())
    }

    private fun setVisualizerState() {
        if (PlayerPreferences.isVisualizerEnabled() && shouldShowProcessors()) {
            // Wire the visualizer view's twin buffers directly to the audio processor so the
            // audio thread can write FFT magnitudes without any intermediate coroutine hop.
            // setDirectOutput is a no-op when the processor is not yet available (service not
            // started), but in practice the service starts before this fragment is shown.
            VisualizerManager.processor?.setDirectOutput(
                    visualizer.bufferA,
                    visualizer.bufferB,
                    visualizer.isBufferAFront,
                    visualizer
            )
        } else {
            VisualizerManager.processor?.clearDirectOutput()
        }

        visualizer.visibility = if (PlayerPreferences.isVisualizerEnabled()) View.VISIBLE else View.GONE
    }

    private fun setLyricsState() {
        lrc.visibility = if (PlayerPreferences.isShowLyrics()) View.VISIBLE else View.GONE
    }

    private fun openMenu() {
        when (UserInterfacePreferences.getPlayerInterface()) {
            UserInterfacePreferences.PLAYER_INTERFACE_SIMPLE,
            UserInterfacePreferences.PLAYER_INTERFACE_CAROUSEL -> {
                openSongsMenu(
                        audios = MediaPlaybackManager.getSongs(),
                        position = MediaPlaybackManager.getCurrentSongPosition(),
                        imageView = pager.getCurrentImageView(),
                        showBookmarks = true
                )
            }
            UserInterfacePreferences.PLAYER_INTERFACE_FADED -> {
                openSongsMenu(
                        audios = MediaPlaybackManager.getSongs(),
                        position = MediaPlaybackManager.getCurrentSongPosition(),
                        showBookmarks = true,
                        imageView = null // No shared element transition on the faded player variant
                )
            }
        }
    }

    private fun updateMediaControlOverlap() {
        seekbarContainer.isOverlapping = UserInterfacePreferences.isStackMediaControls()

        waveformSeekbar.labelGravity = if (seekbarContainer.isOverlapping) {
            when (UserInterfacePreferences.getTimerPosition()) {
                UserInterfacePreferences.TIMER_POSITION_TOP -> WaveformSeekbar.LABEL_GRAVITY_TOP
                UserInterfacePreferences.TIMER_POSITION_BOTTOM -> WaveformSeekbar.LABEL_GRAVITY_BOTTOM
                else -> WaveformSeekbar.LABEL_GRAVITY_BOTTOM
            }
        } else {
            when (UserInterfacePreferences.getTimerPosition()) {
                UserInterfacePreferences.TIMER_POSITION_TOP -> WaveformSeekbar.LABEL_GRAVITY_TOP
                UserInterfacePreferences.TIMER_POSITION_CENTER -> WaveformSeekbar.LABEL_GRAVITY_CENTER
                UserInterfacePreferences.TIMER_POSITION_BOTTOM -> WaveformSeekbar.LABEL_GRAVITY_BOTTOM
                else -> WaveformSeekbar.LABEL_GRAVITY_CENTER
            }
        }
    }

    private fun updateState() {
        val audio = MediaPlaybackManager.getCurrentSong() ?: return
        lastLoadedAudioId = audio.id
        title.text = audio.getProperTitle()
        artist.text = audio.getProperArtists()
        album.text = audio.getProperAlbum()
        pcmInfo.text = PcmInfoFormatter.formatPcmInfo(audio)
        waveformSeekbar.setDuration(audio.duration)
        waveformSeekbar.setProgress(MediaPlaybackManager.getSeekPosition(), animate = false)
        updatePlayButtonState(MediaPlaybackManager.isPlaying())
        updateFavoriteIcon(audio)
        waveformSeekbar.optics = UserInterfacePreferences.getWaveformOptics()

        waveformSeekbar.layoutMode = if (UserInterfacePreferences.isWaveformFullMode()) {
            WaveformSeekbar.LAYOUT_MODE_FULL
        } else {
            WaveformSeekbar.LAYOUT_MODE_SCROLLING
        }

        // Defer waveform decoding until ExoPlayer is actually playing to avoid
        // Amplituda and ExoPlayer fighting over the same file I/O resources.
        loadWaveformWhenReady(audio)
    }

    private fun updatePlayButtonState(isPlaying: Boolean) {
        // Route through the media controls so the grow/shrink animation fires along with
        // the play/pause icon morph — two birds, one stone.
        mediaControls.setPlaying(isPlaying)
    }

    private fun updateSleepTimerIcon() {
        if (MediaPlaybackManager.isSleepTimerRunning()) {
            sleepTimer.setImageResource(R.drawable.ic_timer)
            sleepTimer.setTintMode(ThemeImageButton.ACCENT)
        } else {
            sleepTimer.setImageResource(R.drawable.ic_timer_off_outlined)
            sleepTimer.setTintMode(ThemeImageButton.REGULAR)
        }
    }

    private fun updateRepeatButtonIcon(repeatMode: Int) {
        when (repeatMode) {
            MediaConstants.REPEAT_ONE -> {
                repeat.setImageResource(R.drawable.ic_repeat_one)
                repeat.alpha = 1f
            }
            MediaConstants.REPEAT_QUEUE -> {
                repeat.setImageResource(R.drawable.ic_repeat)
                repeat.alpha = 1f
            }
            else -> { // REPEAT_OFF
                repeat.setImageResource(R.drawable.ic_repeat)
                repeat.alpha = 0.4f
            }
        }

        pager.infiniteScrollEnabled = repeatMode == MediaConstants.REPEAT_QUEUE
    }

    /**
     * Schedules waveform decoding for [audio].
     *
     * The decode starts immediately when the player is already playing or in a ready state
     * (paused or playing). If the player is still buffering or idle, [audio] is stored in
     * [pendingWaveformAudio] and the decode is deferred until [onPlaybackStateChanged]
     * receives [MediaConstants.PLAYBACK_READY] or [MediaConstants.PLAYBACK_PLAYING].
     *
     * This prevents Amplituda and ExoPlayer from contending over the same file I/O
     * resources during the initial buffering phase.
     *
     * While the user is skipping rapidly the decode is pushed back instead: Amplituda
     * decodes the whole file and keeps a native cache per track, and a waveform nobody
     * has time to look at is pure overhead. Issue #224.
     *
     * @param audio the track whose waveform should be decoded
     */
    private fun loadWaveformWhenReady(audio: Audio) {
        handler.removeCallbacks(waveformLoadRunnable)
        waveforLoadAudio = audio

        // A burst is defined by consecutive track changes, not by the pager's 600 ms window:
        // on a loaded device the achieved cadence drifts past 600 ms, and decoding one whole
        // file per track then costs ~1 GB of heap and brings back the #224 ANRs. While the
        // user keeps skipping, re-arm a single timer instead; once they settle, decode the
        // final track only. A deliberate single skip goes through immediately.
        val now = SystemClock.uptimeMillis()
        val isBurst = now - lastWaveformRequestUptime < WAVEFORM_BURST_WINDOW_MS
        lastWaveformRequestUptime = now

        if (!isBurst) {
            startWaveformLoad(audio)
        } else {
            waveformViewModel.loadWaveform(audio, isBurst = true)
            handler.postDelayed(waveformLoadRunnable, WAVEFORM_DEBOUNCE_MS)
        }
    }

    private fun startWaveformLoad(audio: Audio) {
        if (MediaPlaybackManager.isPlaying() || MediaPlaybackManager.isPlayerReady()) {
            waveformViewModel.loadWaveform(audio)
            pendingWaveformAudio = null
        } else {
            pendingWaveformAudio = audio
        }
    }

    override fun onResume() {
        super.onResume()
        if (isImmersiveControlsVisible) {
            resetImmersiveFadeTimer()
        }
    }

    override fun onDestroyView() {
        handler.removeCallbacks(immersiveFadeRunnable)
        handler.removeCallbacks(waveformLoadRunnable)
        // Release the direct twin-buffer connection so the audio thread no longer holds
        // a WeakReference to the now-destroyed visualizer view.
        VisualizerManager.processor?.clearDirectOutput()
        super.onDestroyView()
        imagePageAdapter = null
    }

    override fun onSongListChanged(songs: List<Audio>) {
        super.onSongListChanged(songs)
        val adapter = imagePageAdapter ?: return
        // A previous removal may still be zooming out; settle it so the adapter and the
        // song snapshot below are consistent before handling this change.
        pager.finishPendingRemoval()
        val previousIds = pagerSongIds
        pagerSongIds = songs.map { it.id }
        val currentPos = MediaPlaybackManager.getCurrentSongPosition()
        val shownId = previousIds.getOrNull(pager.getCurrentItem())
        val shownPageRemoved = shownId != null &&
                songs.isNotEmpty() &&
                previousIds.size == songs.size + 1 &&
                songs.none { it.id == shownId }

        if (shownPageRemoved) {
            // The song on screen was deleted: zoom its page out, then bring in the next
            // song (or the previous one if it was the last) as the current page.
            pager.removeCurrentPageAnimated(currentPos) { adapter.updateCount(songs.size) }
        } else {
            adapter.updateCount(songs.size)
            pager.notifyDataSetChanged()
            // Keep the pager on the correct page after the list shrinks or reorders.
            pager.setCurrentItem(currentPos, smoothScroll = false)
        }
        count.text = buildString {
            append(currentPos + 1)
            append("/")
            append(songs.size)
        }
    }

    override fun onPositionChanged(position: Int) {
        super.onPositionChanged(position)
        Log.i(LOG_TAG, "Position changed to $position")
        // When the queue has already shrunk, the list update that follows moves the pager
        // (animating the removal), so a smooth scroll here would fight that animation.
        val removalPending = MediaPlaybackManager.getSongs().size < (imagePageAdapter?.getCount() ?: 0)
        // Never move the pager while the user's finger is on it — that would fight the gesture.
        if (!removalPending && pager.currentScrollState != FelicityPager.SCROLL_STATE_DRAGGING) {
            if (pager.getCurrentItem() != position) {
                lastPagerMoveUptime = SystemClock.uptimeMillis()
                pager.setCurrentItem(position, true)
            }
        }
        count.text = buildString {
            append(position + 1)
            append("/")
            append(MediaPlaybackManager.getSongs().size)
        }
    }

    /**
     * True while the pager is still being moved by repeated skips — the window in which
     * album art and waveform decoding are deferred because the page will not survive long
     * enough to be seen. See issue #224 (R1).
     */
    private fun isInSkipBurst(): Boolean {
        return SystemClock.uptimeMillis() - lastPagerMoveUptime < RAPID_SKIP_WINDOW_MS
    }

    /**
     * Debounce to apply to an album-art request for a page the pager is binding right now.
     *
     * Returns 0 outside a skip burst so the cover appears immediately (player open, a single
     * settled skip), and [DEFAULT_ART_DEBOUNCE_MS] inside one so that pages recycled before
     * the timer fires never start a decode. See issue #224 (R1).
     */
    private fun artCoverDebounceDelay(): Long {
        return if (isInSkipBurst()) DEFAULT_ART_DEBOUNCE_MS else 0L
    }

    override fun onAudio(audio: Audio) {
        super.onAudio(audio)
        val forward = MediaPlaybackManager.lastNavigationDirection

        val isSameSong = audio.id == lastLoadedAudioId

        if (!isSameSong) {
            // Genuine song change: update text with the directional transition effect and
            // trigger the seekbar left-bar fade before the new waveform data arrives.
            lastLoadedAudioId = audio.id
            // Debug-only: closes the per-track album-art request window (issue #224).
            ArtCoverDiag.onTrackTransition(audio.id)
            title.setTextWithEffect(audio.getProperTitle(), forward)
            artist.setTextWithEffect(audio.getProperArtists(), forward, 50L)
            album.setTextWithEffect(audio.getProperAlbum(), forward, 100L)
            pcmInfo.text = PcmInfoFormatter.formatPcmInfo(audio)
            waveformSeekbar.setDurationWithReset(audio.duration)
            lrc.clear()
            lyricsViewModel.loadLrcData()
            bookmarksViewModel.loadBookmarks()
        }

        // Always sync seek position. For a same-song re-emission (e.g., predictive back
        // cancel) this is the only seekbar call needed — no reset, no animation from zero.
        waveformSeekbar.setProgress(MediaPlaybackManager.getSeekPosition(), animate = true)
        updateFavoriteIcon(audio)

        // Defer waveform decoding until ExoPlayer is actually playing to avoid
        // Amplituda and ExoPlayer fighting over the same file I/O resources.
        loadWaveformWhenReady(audio)

        if (!isImmersiveControlsVisible && UserInterfacePreferences.isImmersiveMode()) {
            fadeImmersiveViews(show = false, animate = false)
        }
    }

    override fun onSeekChanged(seek: Long) {
        super.onSeekChanged(seek)
        waveformSeekbar.setProgress(seek, animate = true)
        lrc.updateTime(seek + lyricsViewModel.syncOffset)
    }

    override fun onPlaybackStateChanged(state: Int) {
        super.onPlaybackStateChanged(state)
        when (state) {
            MediaConstants.PLAYBACK_READY -> {
                // ExoPlayer has finished buffering and the decoder is ready. This is the
                // earliest safe moment to run Amplituda's extraction in parallel, regardless
                // of whether playback will start immediately or stay paused.
                pendingWaveformAudio?.let { audio ->
                    waveformViewModel.loadWaveform(audio)
                    pendingWaveformAudio = null
                }
            }
            MediaConstants.PLAYBACK_PLAYING -> {
                updatePlayButtonState(true)
                // Also drain any pending waveform that was queued before the ready event arrived
                // (e.g., when the service emits PLAYING without a preceding READY being observed).
                pendingWaveformAudio?.let { audio ->
                    waveformViewModel.loadWaveform(audio)
                    pendingWaveformAudio = null
                }
            }
            MediaConstants.PLAYBACK_PAUSED -> {
                updatePlayButtonState(false)
            }
        }
    }

    private fun shouldShowProcessors(): Boolean {
        return AudioPreferences.shouldShowProcessors() || UsbDacManager.isActive
    }

    override val wantsMiniPlayerVisible: Boolean
        get() = false

    /**
     * Updates the favorite button icon from the [Audio] model's [Audio.isFavorite] field.
     * No database query required — the model is the source of truth.
     */
    private fun updateFavoriteIcon(audio: Audio, quiet: Boolean = UserInterfacePreferences.isImmersiveMode()) {
        if (quiet) {
            favorite.setFavoriteQuietly(audio.isFavorite)
        } else {
            favorite.setFavorite(audio.isFavorite)
        }
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        super.onSharedPreferenceChanged(sharedPreferences, key)
        when (key) {
            PlayerPreferences.VISUALIZER_ENABLED -> {
                setVisualizerState()
            }
            PlayerPreferences.WAVEFORM_MODE -> {
                waveformSeekbar.waveformMode = PlayerPreferences.getWaveformMode()
            }
            PlayerPreferences.PCM_INFO_MODE -> {
                val audio = MediaPlaybackManager.getCurrentSong() ?: return
                pcmInfo.setTextWithFade(PcmInfoFormatter.formatPcmInfo(audio))
            }
            UserInterfacePreferences.STACK_MEDIA_CONTROLS -> {
                updateMediaControlOverlap()
            }
            UserInterfacePreferences.TIMER_POSITION -> {
                updateMediaControlOverlap()
            }
            UserInterfacePreferences.WAVEFORM_OPTICS -> {
                waveformSeekbar.optics = UserInterfacePreferences.getWaveformOptics()
            }
            UserInterfacePreferences.WAVEFORM_FULL_MODE -> {
                waveformSeekbar.layoutMode = if (UserInterfacePreferences.isWaveformFullMode()) {
                    WaveformSeekbar.LAYOUT_MODE_FULL
                } else {
                    WaveformSeekbar.LAYOUT_MODE_SCROLLING
                }
            }
        }
    }

    override fun onSongMenuBookmarksClicked(audio: Audio) {
        openBookmarkMenu(MediaPlaybackManager.getSeekPosition())
    }

    /**
     * Shows the bookmark context menu anchored to [timestampMs].
     *
     * The menu has three options:
     *  - Add Bookmark — saves a bookmark at [timestampMs] (rejected if another is too close).
     *  - Remove Bookmark — removes the bookmark nearest to [timestampMs].
     *  - View All Bookmarks — opens a second dialog listing every bookmark; tapping one seeks to it.
     */
    private fun openBookmarkMenu(timestampMs: Long) {
        val formattedTime = DateUtils.formatElapsedTime(timestampMs / 1000L)
        val currentBookmarks = bookmarksViewModel.bookmarks.value

        val onViewCreated: (DialogBookmarkMenuBinding) -> Unit = { binding ->
            binding.timestampLabel.text = getString(R.string.bookmark_at, formattedTime)

            // Gray out "Remove" when there's no bookmark near this position so the user
            // gets instant visual feedback before tapping.
            val hasNearby = currentBookmarks.any { kotlin.math.abs(it.timestampMs - timestampMs) < 1_000L }
            binding.removeBookmark.alpha = if (hasNearby) 1f else 0.4f
            binding.removeBookmark.isEnabled = hasNearby
            binding.addBookmark.alpha = if (hasNearby) 0.4f else 1f
            binding.addBookmark.isEnabled = !hasNearby
        }

        val onDialogInflated: (DialogBookmarkMenuBinding, () -> Unit, () -> Unit) -> Unit = { binding, dismiss, _ ->
            binding.addBookmark.setOnClickListener {
                bookmarksViewModel.addBookmark(timestampMs) { added ->
                    if (!added) {
                        showWarning(getString(R.string.bookmark_too_close))
                    }
                }
                dismiss()
            }

            binding.removeBookmark.setOnClickListener {
                bookmarksViewModel.removeBookmarkNear(timestampMs)
                dismiss()
            }

            binding.viewBookmarks.setOnClickListener {
                dismiss()
                openBookmarksList()
            }

            binding.waveformMenu.setOnClickListener {
                dismiss()
                childFragmentManager.showWaveformMenu()
            }
        }

        SimpleDialog.Builder(
                container = requireContainerView(),
                inflateBinding = DialogBookmarkMenuBinding::inflate)
            .onViewCreated(onViewCreated)
            .onDialogInflated(onDialogInflated)
            .onDismiss { /* no-op */ }
            .setWidthRatio(getDialogWidthRation())
            .build()
            .show()
    }

    /**
     * Opens a dialog that lists every bookmark for the current song.
     * Each entry shows the formatted timestamp and, when tapped, seeks the player to that position.
     */
    private fun openBookmarksList() {
        val bookmarks = bookmarksViewModel.bookmarks.value.sortedBy { it.timestampMs }
        openBookmarksList(
                bookmarks = bookmarks,
                onTimestampClicked = { bookmark, dismiss ->
                    MediaPlaybackManager.seekTo(bookmark.timestampMs)
                    dismiss()
                },
                onDelete = { bookmark ->
                    bookmarksViewModel.removeBookmark(bookmark)
                }
        )
    }

    private fun getImmersiveViews(): List<View> {
        return listOf(
                count, search, sleepTimer, menu, repeat, pcmInfo,
                lyrics, favorite, equalizer, visualizerButton, shuffle
        )
    }

    open fun fadeImmersiveViews(show: Boolean, animate: Boolean = true) {
        isImmersiveControlsVisible = show
        val targetAlpha = if (show) 1f else 0f

        getImmersiveViews().forEach { view ->
            if (view.alpha != targetAlpha) {
                if (animate) {
                    if (show) view.visibility = View.VISIBLE
                    view.animate()
                        .alpha(targetAlpha)
                        .setDuration(500L)
                        .withEndAction {
                            view.isEnabled = show
                            if (!show) view.visibility = View.INVISIBLE
                        }
                        .start()
                } else {
                    view.alpha = targetAlpha
                    view.isEnabled = show
                    view.visibility = if (show) View.VISIBLE else View.INVISIBLE
                }
            } else {
                view.isEnabled = show
                view.visibility = if (show) View.VISIBLE else View.INVISIBLE
            }
        }

        waveformSeekbar.setLabelsVisible(show)
    }

    private fun resetImmersiveFadeTimer() {
        if (!UserInterfacePreferences.isImmersiveMode()) return

        fadeImmersiveViews(true)
        showSystemBarsTransient()
        handler.removeCallbacks(immersiveFadeRunnable)
        handler.postDelayed(immersiveFadeRunnable, IMMERSIVE_MODE_ON_DELAY)
    }

    companion object {
        /** Back-stack tag shared by all player interface variants. */
        const val TAG = "BasePlayer"
        private const val LOG_TAG = "BasePlayerFragment"
        private const val KEY_IMMERSIVE_CONTROLS_VISIBLE = "immersive_controls_visible"
        private const val IMMERSIVE_MODE_ON_DELAY = 2500L

        /**
         * How recently the pager must have moved for the next page bind to count as part of
         * a rapid-skip burst. Inside the window the album-art request is debounced; outside
         * it (opening the player, a single deliberate skip that has settled) the cover loads
         * immediately so nothing feels slower than before. Issue #224 (R1).
         */
        private const val RAPID_SKIP_WINDOW_MS = 600L

        /**
         * A track change this soon after the previous one counts as a skip burst. Amplituda
         * copies the whole file and decodes its PCM, so one decode per skipped track was
         * measured at roughly +1 GB of heap and is the main source of the #224 ANRs. The
         * window is wider than [RAPID_SKIP_WINDOW_MS] because the achieved cadence drifts
         * upward on a loaded device (550-630 ms in the 200 ms harness).
         */
        private const val WAVEFORM_BURST_WINDOW_MS = 1500L

        /** Debounce applied to waveform decodes inside a burst; only the settled track is read. */
        private const val WAVEFORM_DEBOUNCE_MS = 1500L
    }
}

