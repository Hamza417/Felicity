package app.simple.felicity.engine.services

import android.content.Context
import android.content.Intent
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import app.simple.felicity.engine.audio.FelicityAudioSink
import app.simple.felicity.engine.audio.SharedAudioMixer
import app.simple.felicity.engine.delegates.PlaybackStatTracker
import app.simple.felicity.engine.delegates.PlayerErrorRecoveryManager
import app.simple.felicity.engine.delegates.PlayerPreferencesObserver
import app.simple.felicity.engine.delegates.PlayerSessionDelegate
import app.simple.felicity.engine.managers.AudioPipelineManager
import app.simple.felicity.engine.managers.AudioProcessorManager
import app.simple.felicity.engine.managers.CrossfadePlayerManager
import app.simple.felicity.engine.managers.EqualizerManager
import app.simple.felicity.engine.managers.MediaPlaybackManager
import app.simple.felicity.engine.managers.PlaybackStateManager
import app.simple.felicity.engine.managers.VisualizerManager
import app.simple.felicity.engine.model.AudioPipelineSnapshot
import app.simple.felicity.engine.notifications.PlaybackErrorNotifier
import app.simple.felicity.engine.usb.UsbDacDriver
import app.simple.felicity.engine.usb.UsbDacManager
import app.simple.felicity.manager.SharedPreferences
import app.simple.felicity.preferences.AudioPreferences
import app.simple.felicity.preferences.EqualizerPreferences
import app.simple.felicity.preferences.PlayerPreferences
import app.simple.felicity.repository.constants.MediaConstants
import app.simple.felicity.repository.models.Audio
import app.simple.felicity.repository.repositories.AudioRepository
import app.simple.felicity.repository.repositories.SongStatRepository
import app.simple.felicity.repository.utils.AudioUtils.getProperArtists
import app.simple.felicity.repository.utils.AudioUtils.getProperTitle
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds

/**
 * Service responsible for managing audio playback using ExoPlayer with dynamic decoder switching support.
 */
@AndroidEntryPoint
@OptIn(UnstableApi::class)
class FelicityPlayerService : MediaLibraryService() {

    @Inject
    lateinit var audioRepository: AudioRepository

    @Inject
    lateinit var songStatRepository: SongStatRepository

    private lateinit var sessionDelegate: PlayerSessionDelegate
    private lateinit var errorRecoveryManager: PlayerErrorRecoveryManager
    private lateinit var statTracker: PlaybackStatTracker
    private lateinit var prefsObserver: PlayerPreferencesObserver

    private lateinit var playerManager: CrossfadePlayerManager
    private val isPlayerInitialized: Boolean
        get() = ::playerManager.isInitialized && playerManager.activePlayer != null

    // Helper property to access the active ExoPlayer to minimize diffs
    private val player: ExoPlayer
        get() = playerManager.activePlayer ?: throw IllegalStateException("Player not initialized")

    private var renderersFactory: DefaultRenderersFactory? = null

    /**
     * Manages the balance and downmix [androidx.media3.common.audio.ChannelMixingAudioProcessor]
     * instances. Extracted to keep audio processing logic out of the service.
     */
    private val audioProcessorManager = AudioProcessorManager()

    /**
     * Posts silent error notifications when a track cannot be played.
     * Initialized in [onCreate] once a valid [Context] is available.
     */
    private lateinit var playbackErrorNotifier: PlaybackErrorNotifier

    private val serviceScope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    private val mainHandler = Handler(Looper.getMainLooper())

    /** ReplayGain in dB per media id for the current mode; cleared whenever the RG preferences change. */
    private val replayGainDbCache = ConcurrentHashMap<String, Float>()
    private val replayGainLookups: MutableSet<String> = ConcurrentHashMap.newKeySet()

    @Volatile
    private var replayGainGeneration = 0
    private var periodicStateSaveJob: Job? = null

    /**
     * An in-memory copy of the full audio library, kept fresh by collecting the Room
     * Flow in [onCreate].
     *
     * Populated asynchronously on first launch; empty list is the safe default while
     * the first DB emission is still on its way. Passed to the session delegate for fast
     * library browsing requests.
     */
    private var cachedSongList: List<Audio> = emptyList()

    /**
     * The name of the most recently initialized audio decoder, captured via [analyticsListener].
     * Defaults to "Unknown" until [AnalyticsListener.onAudioDecoderInitialized] fires.
     */
    private var currentDecoderName: String = "Unknown"

    /**
     * The compressed source [Format] most recently delivered to the audio renderer.
     * Updated via [AnalyticsListener.onAudioInputFormatChanged]; `null` before the
     * first track is decoded.
     */
    private var currentAudioInputFormat: Format? = null

    /**
     * The currently active audio output device, or `null` if detection has not yet
     * run. Updated whenever [audioDeviceCallback] fires or [detectActiveOutputDevice]
     * is called explicitly.
     */
    private var currentOutputDevice: AudioDeviceInfo? = null

    /** Coroutine job that pushes a fresh [AudioPipelineSnapshot] every 3 seconds while playing. */
    private var snapshotPulseJob: Job? = null

    /**
     * Debounce job that coalesces rapid-fire [buildAndPushSnapshot] calls into a single
     * trailing push. During a song transition, multiple callbacks can fire within ~200ms
     * (decoder init, format change, state ready, playing changed).
     * Rather than pushing duplicate snapshots, we cancel any pending push and schedule
     * one new push after a short cooldown — only the last call in the burst wins.
     */
    private var snapshotDebounceJob: Job? = null

    /**
     * Debounce job for saving playback state after manual seeking.
     */
    private var seekStateSaveJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        SharedPreferences.init(applicationContext)
        playbackErrorNotifier = PlaybackErrorNotifier(applicationContext)

        // Register the USB DAC driver so it starts listening for permission results.
        // This must happen before any USB device could be plugged in during the service lifetime.
        UsbDacDriver.getInstance(applicationContext).attach()

        // Listen for USB DAC attach/detach so the audio pipeline snapshot stays current
        // and we can log routing changes for diagnostics.
        UsbDacManager.addListener(usbDacManagerListener)

        // Expose the processor via VisualizerManager so the player fragment can call
        // setDirectOutput() and wire the lock-free twin-buffer path without a service bind.
        VisualizerManager.processor = audioProcessorManager.visualizerProcessor

        // Wire the native DSP processor into EqualizerManager so gain, preamp, and enable
        // changes driven by the UI are forwarded to the live audio pipeline immediately.
        EqualizerManager.attachProcessor(audioProcessorManager.nativeDspProcessor)

        // Initialize the RenderersFactory once.
        renderersFactory = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableOffload: Boolean): AudioSink {
                val hiresEnabled = AudioPreferences.isHiresOutputEnabled()

                // Check if the user WANTS to preserve surround sound for their USB DAC
                // You'd add this boolean to your AudioPreferences
                val forceStereoDownmix = AudioPreferences.isStereoDownmixForced()

                audioProcessorManager.applyBalance(EqualizerPreferences.getBalance())
                audioProcessorManager.applyStereoWidth(EqualizerPreferences.getStereoWidth())
                audioProcessorManager.applyTapeSaturationDrive(EqualizerPreferences.getTapeSaturationDrive())
                audioProcessorManager.applyKaraokeMode(EqualizerPreferences.isKaraokeModeEnabled())
                audioProcessorManager.applyNightMode(EqualizerPreferences.isNightModeEnabled())
                // applyEqualizerState covers 10-band EQ, bass, treble, preamp, and enabled flag.
                audioProcessorManager.applyEqualizerState()
                // Reverb is applied after all tone-shaping so it adds only spatial depth.
                audioProcessorManager.applyReverb(
                        EqualizerPreferences.getReverbMix(),
                        EqualizerPreferences.getReverbDecay(),
                        EqualizerPreferences.getReverbDamp(),
                        EqualizerPreferences.getReverbSize()
                )

                // Build the processor array dynamically
                val processors = mutableListOf<AudioProcessor>()

                if (AudioPreferences.isSkipSilenceEnabled()) {
                    // Trim digital silence first while the stream is uncolored.
                    processors.add(audioProcessorManager.silenceTrimmingProcessor)
                }

                if (forceStereoDownmix) {
                    processors.add(audioProcessorManager.downmixProcessor)
                }

                // Vocal removal runs before the EQ/effects chain so center-channel
                // subtraction is not colored by subsequent tonal processing.
                processors.add(audioProcessorManager.karaokeProcessor)

                // Unified native DSP: EQ → bass/treble shelves → M/S widening → balance → saturation.
                // Also feeds the processed mono downmix to the shared FFTContext.
                processors.add(audioProcessorManager.nativeDspProcessor)

                // Dynamic range compression runs after all tonal/spatial effects so it
                // can respond to the final loudness of the mix.
                processors.add(audioProcessorManager.nightModeProcessor)

                // Visualizer always goes last so the spectrum display reflects every
                // active effect in the chain.
                processors.add(audioProcessorManager.visualizerProcessor)

                val audioSink = DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(hiresEnabled)
                    // CRITICAL FOR USB DACs: Tell ExoPlayer to read the USB/HDMI capabilities
                    .setAudioCapabilities(AudioCapabilities.getCapabilities(context))
                    .setAudioProcessors(processors.toTypedArray())
                    .build()

                // If the user has a home theater / USB DAC, we MIGHT want offload for Atmos/Dolby
                val offloadMode = if (!forceStereoDownmix) {
                    if (AudioPreferences.isGaplessPlaybackEnabled()) {
                        DefaultAudioSink.OFFLOAD_MODE_ENABLED_GAPLESS_REQUIRED
                    } else {
                        DefaultAudioSink.OFFLOAD_MODE_ENABLED_GAPLESS_NOT_REQUIRED
                    }
                } else {
                    DefaultAudioSink.OFFLOAD_MODE_DISABLED
                }

                audioSink.setOffloadMode(offloadMode)

                /**
                 * Wrap the [DefaultAudioSink] with [FelicityAudioSink] as an exclusive router.
                 * The wrapper selects exactly one output path — USB DAC, AAudio, Oboe, or the
                 * standard AudioTrack — and routes all audio there. The [DefaultAudioSink] is
                 * only used when the AudioTrack path is active; for native paths it is kept
                 * idle (via the factory) so no AudioTrack is ever created unnecessarily.
                 */
                return FelicityAudioSink(
                        defaultSinkProvider = { audioSink },
                        context = context,
                        nativeDsp = audioProcessorManager.nativeDspProcessor,
                        visualizer = audioProcessorManager.visualizerProcessor)
            }

            override fun buildAudioRenderers(
                    context: Context,
                    extensionRendererMode: Int,
                    mediaCodecSelector: MediaCodecSelector,
                    enableDecoderFallback: Boolean,
                    audioSink: AudioSink,
                    eventHandler: Handler,
                    eventListener: AudioRendererEventListener,
                    out: ArrayList<Renderer>
            ) {
                super.buildAudioRenderers(
                        context,
                        extensionRendererMode,
                        mediaCodecSelector,
                        enableDecoderFallback,
                        audioSink,
                        eventHandler,
                        eventListener,
                        out
                )
            }
        }

        // Build the initial player instance
        buildPlayer()

        statTracker = PlaybackStatTracker(
                getPlayer = { playerManager.activePlayer!! },
                serviceScope = serviceScope,
                audioRepository = audioRepository,
                songStatRepository = songStatRepository
        )

        errorRecoveryManager = PlayerErrorRecoveryManager(
                getPlayer = { playerManager.activePlayer!! },
                playbackErrorNotifier = playbackErrorNotifier,
                releasePlayer = { playerManager.release() },
                buildPlayerWithExtensionMode = { mode -> buildPlayerWithExtensionMode(mode) },
                updateSessionPlayer = {
                    val p = playerManager.getSessionPlayer()
                    if (p != null) sessionDelegate.updatePlayer(p)
                }
        )

        prefsObserver = PlayerPreferencesObserver(
                audioProcessorManager = audioProcessorManager,
                playerManager = playerManager,
                onReplayGainPreferenceChanged = { onReplayGainPreferenceChanged() },
                switchDecoder = { switchDecoder() },
                switchAudioMode = { switchAudioMode() },
                configureGaplessPlayback = { configureGaplessPlayback() },
                applyPlaybackParameters = { speed, pitch -> applyPlaybackParameters(speed, pitch) }
        )

        SharedPreferences.registerSharedPreferencesListener(prefsObserver)

        sessionDelegate = PlayerSessionDelegate(
                service = this,
                player = playerManager.getSessionPlayer()!!,
                serviceScope = serviceScope,
                audioRepository = audioRepository,
                getCachedSongList = { cachedSongList },
                onRepeatModeChanged = { next -> applyRepeatMode(next) }
        )

        // Detect the current output device and subscribe to future device changes so the
        // snapshot is refreshed whenever headphones or a BT device is connected / disconnected.
        currentOutputDevice = detectActiveOutputDevice()
        val audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        audioManager.registerAudioDeviceCallback(audioDeviceCallback, Handler(Looper.getMainLooper()))

        // Respond to on-demand snapshot requests emitted by the UI (e.g., AudioPipelineDialog
        // opening). The collect runs on the main dispatcher so player APIs are safe to call.
        serviceScope.launch(Dispatchers.Main.immediate) {
            AudioPipelineManager.refreshRequestFlow.collect {
                buildAndPushSnapshot()
            }
        }

        // Keep an up-to-date song list in memory. Room emits a fresh list every time the
        // library changes (scan, delete, etc.) so we always have current data
        // without a blocking database call when the MediaBrowser requests children.
        serviceScope.launch {
            audioRepository.getAllAudio().collect { list ->
                cachedSongList = list
            }
        }
    }

    /**
     * configures the RenderersFactory based on user preferences and builds a new ExoPlayer instance.
     * If a player already exists, it is released before creating the new one.
     */
    private fun buildPlayer() {
        // Configure extension mode based on preferences
        val extensionMode = if (AudioPreferences.getAudioDecoder() == AudioPreferences.FFMPEG) {
            DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
        } else {
            DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF
        }

        // Configure LoadControl with optimized buffer settings based on hi-res mode
        val hiresEnabled = AudioPreferences.isHiresOutputEnabled()

        val loadControl = if (hiresEnabled) {
            // Hi-Res mode: 32-bit float processing requires larger buffers
            DefaultLoadControl.Builder()
                .setBufferDurationsMs(
                        /* minBufferMs = */ 5000,   // 5s minimum for smooth float processing
                        /* maxBufferMs = */ 15000,  // 15s maximum for hi-res content
                        /* bufferForPlaybackMs = */ 2000,   // 2s to start playback
                        /* bufferForPlaybackAfterRebufferMs = */ 3000  // 3s rebuffer threshold
                )
                .setPrioritizeTimeOverSizeThresholds(false) // Prioritize size for hi-res
                .build()
        } else {
            // Standard mode: 16-bit PCM processing uses smaller, efficient buffers
            DefaultLoadControl.Builder()
                .setBufferDurationsMs(
                        /* minBufferMs = */ 2500,   // 2.5s minimum for standard playback
                        /* maxBufferMs = */ 10000,  // 10s maximum for efficiency
                        /* bufferForPlaybackMs = */ 1000,   // 1s quick start
                        /* bufferForPlaybackAfterRebufferMs = */ 2000  // 2s rebuffer threshold
                )
                .setPrioritizeTimeOverSizeThresholds(true) // Prioritize time for responsiveness
                .build()
        }

        Log.i(TAG, "LoadControl configured for ${if (hiresEnabled) "Hi-Res" else "Standard"} mode")

        // Build new player manager instance
        val defaultAudioSink = DefaultAudioSink.Builder(this)
            .setEnableFloatOutput(hiresEnabled)
            .setAudioCapabilities(AudioCapabilities.getCapabilities(this))
            // Apply Post-Mix Processors here so AudioTrack gets EQ/Visualizer if it falls back
            .setAudioProcessors(audioProcessorManager.getPostMixProcessors(AudioPreferences.isStereoDownmixForced()))
            .build()

        val sharedMixer = SharedAudioMixer(FelicityAudioSink(
                defaultSinkProvider = { defaultAudioSink },
                context = this,
                nativeDsp = audioProcessorManager.nativeDspProcessor,
                visualizer = audioProcessorManager.visualizerProcessor
        ))

        playerManager = CrossfadePlayerManager(this, sharedMixer, audioProcessorManager, extensionMode, loadControl)
        playerManager.crossfadeDurationMs = if (AudioPreferences.isCrossfadeEnabled()) AudioPreferences.getCrossfadeDuration() else 0L
        playerManager.eventListener = playerListener
        playerManager.analyticsListener = analyticsListener
        playerManager.onActivePlayerChanged = { newPlayer ->
            if (::sessionDelegate.isInitialized) {
                sessionDelegate.updatePlayer(newPlayer)
            }
        }
        playerManager.replayGainResolver = ::resolveReplayGainLinear

        // Set initial silence state based on preferences
        setSilenceState()

        // Configure gapless playback
        configureGaplessPlayback()

        // Apply saved repeat mode
        applyRepeatMode(PlayerPreferences.getRepeatMode())

        // Restore the saved playback speed and pitch so the user's settings are honored
        // from the very first song — no need to touch a knob to get it going.
        applyPlaybackParameters(
                EqualizerPreferences.getPlaybackSpeed(),
                EqualizerPreferences.getPitch()
        )
    }

    /**
     * Handles the dynamic switching of the audio decoder.
     * Captures current playback state (full queue + position), rebuilds the player with new
     * decoder settings, restores the entire queue and resumes from the same track/position.
     */
    private fun switchDecoder() {
        val mediaItems = (0 until player.mediaItemCount).map { player.getMediaItemAt(it) }
        val currentIndex = player.currentMediaItemIndex
        val currentPos = player.currentPosition
        val playWhenReady = player.playWhenReady || MediaPlaybackManager.isPlaybackActive()

        // Release the old player to free up codecs/resources
        playerManager.release()

        // Build the new player with updated Factory settings
        buildPlayer()

        // Restore the full queue and position
        if (mediaItems.isNotEmpty()) {
            player.setMediaItems(mediaItems, currentIndex, currentPos)
            player.playWhenReady = playWhenReady
            player.prepare()
        }

        // Update the session to point to the new player instance
        sessionDelegate.updatePlayer(playerManager.getSessionPlayer()!!)
    }

    /**
     * Handles the dynamic switching between hi-res and standard audio modes.
     * Captures current playback state, rebuilds the player with new audio output settings,
     * restores the state seamlessly for real-time mode switching.
     */
    private fun switchAudioMode() {
        val mediaItems = (0 until player.mediaItemCount).map { player.getMediaItemAt(it) }
        val currentIndex = player.currentMediaItemIndex
        val currentPos = player.currentPosition
        val playWhenReady = player.playWhenReady || MediaPlaybackManager.isPlaybackActive()
        val hiresEnabled = AudioPreferences.isHiresOutputEnabled()

        Log.i(TAG, "Switching audio mode to: ${if (hiresEnabled) "Hi-Res (32-bit Float)" else "Standard (16-bit PCM)"}")

        // Release the old player to free up audio resources
        playerManager.release()

        // Build the new player with updated audio sink and buffer settings
        buildPlayer()

        // Restore the full queue and position seamlessly
        if (mediaItems.isNotEmpty()) {
            player.setMediaItems(mediaItems, currentIndex, currentPos)
            player.playWhenReady = playWhenReady
            player.prepare()
        }

        // Update the session to point to the new player instance
        sessionDelegate.updatePlayer(playerManager.getSessionPlayer()!!)

        Log.i(TAG, "Audio mode switch completed successfully")
    }

    /**
     * Configures gapless playback based on user preferences.
     * When enabled, the player will seamlessly transition between tracks without silence.
     */
    private fun configureGaplessPlayback() {
        val gaplessEnabled = AudioPreferences.isGaplessPlaybackEnabled()
        player.pauseAtEndOfMediaItems = !gaplessEnabled
    }

    private fun applyRepeatMode(repeatMode: Int) {
        when (repeatMode) {
            MediaConstants.REPEAT_ONE -> {
                player.repeatMode = Player.REPEAT_MODE_ONE
            }
            MediaConstants.REPEAT_QUEUE -> {
                player.repeatMode = Player.REPEAT_MODE_ALL
            }
            else -> { // REPEAT_OFF
                player.repeatMode = Player.REPEAT_MODE_OFF
            }
        }
        MediaPlaybackManager.notifyRepeatMode(repeatMode)
        // Push the updated repeat button to the media notification alongside the favorite button
        if (::sessionDelegate.isInitialized) {
            sessionDelegate.updateCustomLayout()
        }
        Log.d(TAG, "Repeat mode applied: $repeatMode")
    }

    private fun setSilenceState() {
        // Skip silence is always disabled for natural audio playback
        player.skipSilenceEnabled = AudioPreferences.isSkipSilenceEnabled()
    }

    /**
     * Variant of [buildPlayer] that uses a specific [extensionMode] directly, bypassing the
     * shared-preference read. Used for transient fallback / restore operations.
     */
    private fun buildPlayerWithExtensionMode(extensionMode: Int) {
        val hiresEnabled = AudioPreferences.isHiresOutputEnabled()
        val loadControl = if (hiresEnabled) {
            DefaultLoadControl.Builder()
                .setBufferDurationsMs(5000, 15000, 2000, 3000)
                .setPrioritizeTimeOverSizeThresholds(false)
                .build()
        } else {
            DefaultLoadControl.Builder()
                .setBufferDurationsMs(2500, 10000, 1000, 2000)
                .setPrioritizeTimeOverSizeThresholds(true)
                .build()
        }

        val defaultAudioSink = DefaultAudioSink.Builder(this)
            .setEnableFloatOutput(hiresEnabled)
            .setAudioCapabilities(AudioCapabilities.getCapabilities(this))
            .setAudioProcessors(audioProcessorManager.getPostMixProcessors(AudioPreferences.isStereoDownmixForced()))
            .build()

        val sharedMixer = SharedAudioMixer(FelicityAudioSink(
                defaultSinkProvider = { defaultAudioSink },
                context = this,
                nativeDsp = audioProcessorManager.nativeDspProcessor,
                visualizer = audioProcessorManager.visualizerProcessor
        ))

        playerManager = CrossfadePlayerManager(this, sharedMixer, audioProcessorManager, extensionMode, loadControl)
        playerManager.crossfadeDurationMs = if (AudioPreferences.isCrossfadeEnabled()) AudioPreferences.getCrossfadeDuration() else 0L
        playerManager.eventListener = playerListener
        playerManager.analyticsListener = analyticsListener
        playerManager.onActivePlayerChanged = { newPlayer ->
            sessionDelegate.updatePlayer(newPlayer)
        }
        playerManager.replayGainResolver = ::resolveReplayGainLinear

        setSilenceState()
        configureGaplessPlayback()
        applyRepeatMode(PlayerPreferences.getRepeatMode())
        applyPlaybackParameters(
                EqualizerPreferences.getPlaybackSpeed(),
                EqualizerPreferences.getPitch()
        )
    }

    /**
     * Parses an embedded ReplayGain gain string (e.g. "+5.32 dB" or "-2.1dB") into a float
     * in dB. Returns 0.0 if the string is null, empty, or cannot be parsed.
     *
     * The function strips the trailing " dB" / "dB" suffix (case-insensitive) and any
     * leading/trailing whitespace before parsing the number, so it handles all common
     * tag formats from EAC, foobar2000, MusicBrainz Picard, and mp3gain.
     */
    private fun parseReplayGainDb(audio: Audio, mode: String): Float {
        val raw = if (mode == EqualizerPreferences.REPLAY_GAIN_MODE_ALBUM) {
            audio.replayGainAlbumGain ?: audio.replayGainTrackGain
        } else {
            audio.replayGainTrackGain ?: audio.replayGainAlbumGain
        } ?: return 0f

        return try {
            raw.trim()
                .replace(Regex("(?i)\\s*dB$"), "")
                .trim()
                .toFloat()
        } catch (_: NumberFormatException) {
            Log.w(TAG, "Could not parse ReplayGain string: '$raw'")
            0f
        }
    }

    /**
     * Linear ReplayGain for [item], called on the main thread by the player manager. Returns 1.0
     * when auto-RG is off or the gain is not known yet; in the latter case the tag is looked up
     * in the background and the manager is asked to re-apply the gain once it is cached.
     */
    private fun resolveReplayGainLinear(item: MediaItem?): Float {
        val mediaId = item?.mediaId ?: return 1.0f
        if (!EqualizerPreferences.isAutoReplayGainEnabled()) return 1.0f

        val cachedDb = replayGainDbCache[mediaId]
        if (cachedDb != null) return replayGainDbToLinear(cachedDb)

        val audioId = mediaId.toLongOrNull() ?: return 1.0f
        if (!replayGainLookups.add(mediaId)) return 1.0f

        val generation = replayGainGeneration
        val mode = EqualizerPreferences.getReplayGainMode()
        serviceScope.launch(Dispatchers.IO) {
            try {
                val audio = audioRepository.getAudioById(audioId)
                val db = if (audio != null) parseReplayGainDb(audio, mode) else 0f
                if (generation != replayGainGeneration) return@launch
                if (replayGainDbCache.size >= REPLAY_GAIN_CACHE_LIMIT) replayGainDbCache.clear()
                replayGainDbCache[mediaId] = db
                if (db != 0f) Log.d(TAG, "Auto-RG resolved: ${db}dB for track: ${audio?.title}")
                mainHandler.post {
                    if (generation == replayGainGeneration && ::playerManager.isInitialized) {
                        playerManager.refreshReplayGain()
                    }
                }
            } finally {
                replayGainLookups.remove(mediaId)
            }
        }
        return 1.0f
    }

    private fun replayGainDbToLinear(db: Float): Float = 10f.pow(db.coerceIn(-30f, 30f) / 20f)

    /** Drops cached gains and re-applies ReplayGain to what is playing, after a mode change. */
    private fun onReplayGainPreferenceChanged() {
        replayGainGeneration++
        replayGainDbCache.clear()
        replayGainLookups.clear()
        if (::playerManager.isInitialized) playerManager.refreshReplayGain()
    }

    /**
     * Applies playback speed and pitch to the ExoPlayer instance.
     *
     * Speed is a direct multiplier in [0.5 .. 2.0] (1.0 = normal). Pitch is supplied
     * as a semitone offset in [-12 .. +12] and is converted here using the standard
     * equal-temperament formula (multiplier = 2^(n/12)) before being handed off to
     * ExoPlayer, keeping the math in one place and the stored preferences human-readable.
     *
     * @param speed          Playback speed multiplier in [0.5 .. 2.0]. 1.0 = normal.
     * @param pitchSemitones Pitch offset in semitones. 0 = concert pitch, ±12 = ±1 octave.
     */
    private fun applyPlaybackParameters(speed: Float, pitchSemitones: Float) {
        val pitchMultiplier = 2f.pow(pitchSemitones / 12f).coerceIn(0.5f, 2.0f)
        player.playbackParameters = PlaybackParameters(speed, pitchMultiplier)
    }

    private val playerListener = object : Player.Listener {
        override fun onAudioSessionIdChanged(audioSessionId: Int) {
            super.onAudioSessionIdChanged(audioSessionId)
            Log.d(TAG, "Audio session ID changed: $audioSessionId")
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            val format = player.audioFormat
            if (format != null && format.pcmEncoding != C.ENCODING_INVALID) {
                val encodingName = when (format.pcmEncoding) {
                    C.ENCODING_PCM_16BIT -> "16-bit"
                    C.ENCODING_PCM_FLOAT -> "32-bit Float"
                    C.ENCODING_PCM_24BIT -> "24-bit"
                    C.ENCODING_PCM_32BIT -> "32-bit"
                    else -> "Other (${format.pcmEncoding})"
                }
                Log.i(TAG, "Audio Engine: ${format.sampleRate}Hz | Output: $encodingName")
                Log.i(TAG, "Song Info: Channels: ${format.channelCount}, Encoding: ${format.pcmEncoding}, Sample Rate: ${format.sampleRate}")
            }

            if (isPlaying) {
                MediaPlaybackManager.notifyPlaybackState(MediaConstants.PLAYBACK_PLAYING)
                startPeriodicStateSaving()
                startSnapshotPulse() // internally calls buildAndPushSnapshot() immediately, no need to call it again here
                broadcastWidgetUpdate()
            } else if (player.playbackState == Player.STATE_READY) {
                MediaPlaybackManager.notifyPlaybackState(MediaConstants.PLAYBACK_PAUSED)
                stopPeriodicStateSaving()
                stopSnapshotPulse()
                savePlaybackStateToDatabase() // Save immediately when paused
                broadcastWidgetUpdate()
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (!playWhenReady) {
                FelicityAudioSink.requestImmediatePause()
            }

            statTracker.onPlayWhenReadyChanged(playWhenReady, reason)

            if (AudioPreferences.isGaplessPlaybackEnabled().not()) {
                if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) {
                    serviceScope.launch(Dispatchers.Main) {
                        delay(GAP_DURATION_MS.milliseconds) // time of silence
                        player.play() // Move on to the next track
                    }
                }
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            when (playbackState) {
                Player.STATE_BUFFERING -> MediaPlaybackManager.notifyPlaybackState(MediaConstants.PLAYBACK_BUFFERING)
                Player.STATE_READY -> {
                    MediaPlaybackManager.notifyPlaybackState(MediaConstants.PLAYBACK_READY)
                    if (player.playWhenReady) MediaPlaybackManager.notifyPlaybackState(MediaConstants.PLAYBACK_PLAYING)
                    else MediaPlaybackManager.notifyPlaybackState(MediaConstants.PLAYBACK_PAUSED)
                    statTracker.onPlaybackStateChanged(playbackState)
                    buildAndPushSnapshot()
                }
                Player.STATE_ENDED -> {
                    if (PlayerPreferences.getRepeatMode() == MediaConstants.REPEAT_OFF) {
                        MediaPlaybackManager.handleQueueEnded()
                    }
                    stopPeriodicStateSaving()
                    stopSnapshotPulse()
                    savePlaybackStateToDatabase()
                }
                Player.STATE_IDLE -> {
                    MediaPlaybackManager.notifyPlaybackState(MediaConstants.PLAYBACK_STOPPED)
                    stopPeriodicStateSaving()
                    stopSnapshotPulse()
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            errorRecoveryManager.handlePlayerError(error)
            if (error.errorCode != PlaybackException.ERROR_CODE_DECODING_FAILED &&
                    error.errorCode != PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED &&
                    error.errorCode != PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED &&
                    error.errorCode != PlaybackException.ERROR_CODE_DECODER_INIT_FAILED &&
                    error.errorCode != PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED &&
                    error.errorCode != PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND) {
                stopPeriodicStateSaving()
            }
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            errorRecoveryManager.handleMediaItemTransition(mediaItem)
            statTracker.onMediaItemTransition(mediaItem, reason)

            MediaPlaybackManager.notifyCurrentPosition(player.currentMediaItemIndex)
            statTracker.checkDeferredPlayAfterPositionNotify()

            savePlaybackStateToDatabase() // Save when track changes
            buildAndPushSnapshot()
            broadcastWidgetUpdate()

            sessionDelegate.updateCustomLayout()
        }

        override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
        ) {
            super.onPositionDiscontinuity(oldPosition, newPosition, reason)
            val isItemSwitch = oldPosition.mediaItemIndex != newPosition.mediaItemIndex

            if (reason == Player.DISCONTINUITY_REASON_SEEK && !isItemSwitch) {
                debouncedSavePlaybackState()
            }
            statTracker.onPositionDiscontinuity(oldPosition, newPosition, reason)
        }
    }

    /**
     * Captures decoder initialization and compressed-source format changes so the
     * [AudioPipelineSnapshot] always reflects the active decoder name and track format.
     *
     * Both callbacks fire on the main thread, so accessing [player] and calling
     * [buildAndPushSnapshot] is safe without any additional dispatching.
     */
    private val analyticsListener = object : AnalyticsListener {

        override fun onAudioDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long
        ) {
            currentDecoderName = decoderName
            Log.d(TAG, "Audio decoder initialized: $decoderName")
            buildAndPushSnapshot()
        }

        override fun onAudioInputFormatChanged(
                eventTime: AnalyticsListener.EventTime,
                format: Format,
                decoderReuseEvaluation: DecoderReuseEvaluation?
        ) {
            currentAudioInputFormat = format
            Log.d(TAG, "Audio input format changed: ${format.sampleMimeType} @ ${format.sampleRate}Hz")
            buildAndPushSnapshot()
        }
    }

    /**
     * Listens for audio output device additions and removals (e.g., plugging in wired
     * headphones or connecting a Bluetooth device). On each change the active output device
     * is re-detected and a fresh snapshot is pushed.
     */
    private val audioDeviceCallback = object : AudioDeviceCallback() {

        override fun onAudioDevicesAdded(addedDevices: Array<AudioDeviceInfo>) {
            currentOutputDevice = detectActiveOutputDevice()
            Log.d(TAG, "Audio device added: ${addedDevices.firstOrNull()?.productName}")
            buildAndPushSnapshot()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<AudioDeviceInfo>) {
            currentOutputDevice = detectActiveOutputDevice()
            Log.d(TAG, "Audio device removed: ${removedDevices.firstOrNull()?.productName}")
            buildAndPushSnapshot()
        }
    }

    /**
     * Tracks USB DAC connect/disconnect events so the pipeline snapshot is refreshed
     * any time the direct USB output path is activated or deactivated.
     *
     * When the DAC attaches, the snapshot will reflect the new direct USB output. When it
     * detaches, the snapshot reverts to showing whichever path (AAudio or AudioTrack) takes
     * over. The actual audio rerouting is handled inside [FelicityAudioSink], not here.
     */
    private val usbDacManagerListener = object : UsbDacManager.Listener {
        override fun onUsbDacAttached(sampleRate: Int, channelCount: Int) {
            currentOutputDevice = detectActiveOutputDevice()
            Log.i(TAG, "USB DAC stream active — rebuilding pipeline snapshot " +
                    "(DAC negotiated at $sampleRate Hz / $channelCount ch)")
            buildAndPushSnapshot()
        }

        override fun onUsbDacDetached() {
            currentOutputDevice = detectActiveOutputDevice()
            Log.i(TAG, "USB DAC stream stopped — reverting pipeline snapshot")
            buildAndPushSnapshot()
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = sessionDelegate.mediaSession

    override fun onTaskRemoved(rootIntent: Intent?) {
        savePlaybackStateToDatabase()
        if (!(player.playWhenReady || player.mediaItemCount == 0 || MediaPlaybackManager.isPlaybackActive())) {
            stopSelf()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        savePlaybackStateToDatabase()

        SharedPreferences.unregisterListener(prefsObserver)

        // Remove the service-level USB DAC listener first so it no longer receives
        // attach/detach events during the rest of teardown.
        UsbDacManager.removeListener(usbDacManagerListener)

        // Stop the periodic snapshot pulse before releasing resources.
        stopSnapshotPulse()

        // Unregister the audio-device-change callback so no stale reference is held after teardown.
        val audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        audioManager.unregisterAudioDeviceCallback(audioDeviceCallback)

        // Clear the snapshot so observers know the pipeline is no longer active.
        AudioPipelineManager.updateSnapshot(null)

        // Detach the equalizer processor reference before releasing the player so the
        // manager does not hold a stale reference after teardown.
        EqualizerManager.detachProcessor()

        // Clear the visualizer processor reference so no stale direct-output connection
        // remains after the service has been destroyed.
        VisualizerManager.processor = null

        // Release the player and media session first. ExoPlayer.release() blocks until its
        // internal playback thread finishes, which includes FelicityAudioSink.release().
        // That call removes the sink's USB DAC listener from UsbDacManager on the correct
        // playback thread. Only after this is safe to call UsbDacDriver.detach(), because
        // notifyDetached() will find no sink listener left and won't try to release
        // DefaultAudioSink from the wrong thread (which is what was crashing before).
        sessionDelegate.release()
        playerManager.release()

        // Now it is safe to tear down the USB driver. The sink listener is already gone,
        // so notifyDetached() won't cascade into DefaultAudioSink.release().
        UsbDacDriver.getInstance(applicationContext).detach()

        super.onDestroy()
    }

    private fun savePlaybackStateToDatabase() {
        if (!isPlayerInitialized) return

        serviceScope.launch(Dispatchers.Main.immediate) {
            val seek = player.currentPosition

            PlaybackStateManager.saveCurrentPlaybackState(
                    applicationContext,
                    TAG,
                    seekOverride = seek
            )
        }
    }

    private fun debouncedSavePlaybackState() {
        seekStateSaveJob?.cancel()
        seekStateSaveJob = serviceScope.launch(Dispatchers.Main.immediate) {
            delay(1000.milliseconds) // Wait 1 second after last seek
            savePlaybackStateToDatabase()
        }
    }

    /**
     * Sends a broadcast to the home screen widget so it can redraw itself with the
     * latest song info and play/pause icon — no polling required.
     *
     * The broadcast is targeted at the app's package so it reaches all widgets
     * dynamically. The song metadata is attached as Intent extras; the
     * widget saves them to WidgetStatePreferences on receipt so the next cold draw
     * (days later) still shows the correct song title.
     *
     * Called from the player listener whenever the song or isPlaying state changes.
     */
    private fun broadcastWidgetUpdate() {
        val mediaItem = player.currentMediaItem ?: return
        val currentSong = MediaPlaybackManager.getCurrentSong()
        val title = currentSong?.getProperTitle()
        val artist = currentSong?.getProperArtists()
        val isPlaying = player.isPlaying
        val songId = mediaItem.mediaId.toLongOrNull() ?: -1L

        val intent = Intent("app.simple.felicity.ACTION_WIDGET_UPDATE").apply {
            setPackage(applicationContext.packageName)
            putExtra("extra_title", title)
            putExtra("extra_artist", artist)
            putExtra("extra_is_playing", isPlaying)
            putExtra("extra_song_id", songId)
        }

        sendBroadcast(intent)
    }

    /**
     * Starts a coroutine that pushes a refreshed [AudioPipelineSnapshot] to
     * [AudioPipelineManager] every 3 seconds while playback is active.
     *
     * The coroutine runs on the main dispatcher so [player] state can be read safely.
     * If a pulse job is already active this is a no-op.
     */
    private fun startSnapshotPulse() {
        if (snapshotPulseJob?.isActive == true) return

        snapshotPulseJob = serviceScope.launch(Dispatchers.Main.immediate) {
            buildAndPushSnapshot() // fire once immediately so the UI never waits
            while (isActive) {
                delay(3_000L.milliseconds)
                buildAndPushSnapshot()
            }
        }

        Log.d(TAG, "Started snapshot pulse")
    }

    /**
     * Cancels the running snapshot pulse and any pending debounced push.
     */
    private fun stopSnapshotPulse() {
        snapshotPulseJob?.cancel()
        snapshotPulseJob = null
        snapshotDebounceJob?.cancel()
        snapshotDebounceJob = null
        Log.d(TAG, "Stopped snapshot pulse")
    }

    /**
     * Assembles a fully-populated [AudioPipelineSnapshot] from live system sources and
     * pushes it to [AudioPipelineManager].
     *
     * Every field here is read directly from the player, the system's AudioManager, or the
     * DSP processor's own state — never from user preferences — so the snapshot always
     * reflects what is actually happening in the audio pipeline rather than what the user
     * asked for.
     *
     * Must be called from the main thread because several [ExoPlayer] API calls
     * (e.g., [ExoPlayer.audioFormat]) are not thread-safe. All call sites guarantee
     * this by using [Dispatchers.Main] or being inside main-thread callbacks.
     *
     * This method is debounced: rapid successive calls (e.g. during a song transition when
     * the analytics listener, player listener, and snapshot pulse all fire within ~200ms)
     * are coalesced into a single trailing push. Only the last call in a burst wins.
     */
    private fun buildAndPushSnapshot() {
        if (!isPlayerInitialized) return
        snapshotDebounceJob?.cancel()
        snapshotDebounceJob = serviceScope.launch(Dispatchers.Main) {
            delay(SNAPSHOT_DEBOUNCE_MS.milliseconds)
            buildAndPushSnapshotNow()
        }
    }

    /**
     * Performs the actual snapshot assembly and push without any debounce guard.
     * All callers must route through [buildAndPushSnapshot] for debounce protection;
     * this function exists only as the target of the debounced coroutine.
     */
    private fun buildAndPushSnapshotNow() {
        if (!isPlayerInitialized) return

        val inputFormat = currentAudioInputFormat
        val dspInputFormat = audioProcessorManager.nativeDspProcessor.currentInputFormat

        val outputDevice = currentOutputDevice ?: detectActiveOutputDevice().also {
            currentOutputDevice = it
        }

        // Track metadata from the compressed source format
        val trackFormat = mimeTypeToFormatString(inputFormat?.sampleMimeType)
        val bitDepth = when {
            inputFormat?.pcmEncoding != null && inputFormat.pcmEncoding != Format.NO_VALUE -> {
                pcmEncodingToBitDepth(inputFormat.pcmEncoding)
            }
            else -> 16
        }
        val sampleRateHz = inputFormat?.sampleRate?.takeIf { it > 0 } ?: 0
        val bitrateKbps = (inputFormat?.bitrate?.takeIf { it != Format.NO_VALUE } ?: 0) / 1000
        val channels = inputFormat?.channelCount?.takeIf { it > 0 } ?: 0

        // Decoder info
        val decoderLabel = when {
            currentDecoderName.contains("ffmpeg", ignoreCase = true) -> "Felicity Native FFmpeg Decoder"
            currentDecoderName.contains("c2.", ignoreCase = true) -> currentDecoderName
            currentDecoderName != "Unknown" -> currentDecoderName
            AudioPreferences.getAudioDecoder() == AudioPreferences.FFMPEG -> "Felicity Native FFmpeg Decoder (pending)"
            else -> "Android Built-in (pending)"
        }

        // Resampler state: keep source and DSP rates for later characterization
        val inputSampleRate = sampleRateHz

        // The DSP processor runs at the same sample rate the decoder hands it, which in normal
        // operation equals the source track's rate. However, `dspInputFormat` can briefly hold
        // a stale value from the previous track because ExoPlayer fires `onAudioInputFormatChanged`
        // (which updates `sampleRateHz`) before it reconfigures the audio processor chain for
        // the new track. Trusting `dspInputFormat.sampleRate` unconditionally during that window
        // would produce phantom "SW + HW resampling" entries on every track transition.
        //
        // The safe rule: use `dspInputFormat.sampleRate` only when it agrees with the source
        // rate, meaning the processor chain has been freshly configured for this track. If they
        // disagree, the source rate IS the ground truth (ExoPlayer does not resample between
        // its decoder and our processor chain under standard conditions).
        val dspSampleRateHz = when {
            sampleRateHz > 0 && dspInputFormat.sampleRate == sampleRateHz -> dspInputFormat.sampleRate
            sampleRateHz > 0 -> sampleRateHz
            dspInputFormat.sampleRate > 0 -> dspInputFormat.sampleRate
            else -> 0
        }

        // DSP state
        val dspFormatStr = pcmEncodingToFormatString(dspInputFormat.encoding)
        val activeEqName = when {
            !EqualizerPreferences.isEqEnabled() -> null
            EqualizerPreferences.getAllBandGains().all { it == 0f }
                    && EqualizerPreferences.getBassDb() == 0f
                    && EqualizerPreferences.getTrebleDb() == 0f -> "Flat"
            else -> "Custom"
        }
        val stereoExpandPercent = (EqualizerPreferences.getStereoWidth() * 100).roundToInt()

        // Buffer and latency estimation from actual AudioTrack minimum buffer size
        val (buffersStr, latencyEstimateMs) = computeBufferInfo(dspInputFormat)

        // Forward the current pipeline latency to the native DSP engine so the FFT
        // visualizer pre-delays its input by exactly this amount. This call covers all
        // trigger paths — playback start, track transition, format change, and device
        // change — because every one of them routes through buildAndPushSnapshot().
        audioProcessorManager.applyOutputLatency(latencyEstimateMs)

        // The PCM encoding that reaches the AudioSink is whatever the DSP processor is
        // configured to receive — it is the last processor in the chain before the sink.
        // We deliberately do NOT use `player.audioFormat?.pcmEncoding` here because that
        // returns the encoding from the compressed container metadata (e.g., 24-bit FLAC),
        // not the decoded PCM encoding. ExoPlayer's decoders truncate 24-bit PCM to 16-bit
        // unless the hi-res float output path is active, so `dspInputFormat.encoding` is the
        // only source that reflects the actual bit depth flowing through the pipeline right now.
        val deviceBitDepthIn = pcmEncodingToBitDepth(
                dspInputFormat.encoding.takeIf { it != Format.NO_VALUE } ?: C.ENCODING_PCM_16BIT
        )

        // The hardware HAL mixer rate is what AudioFlinger actually runs at, which may differ
        // from the source or DSP rate. Reading it directly from AudioManager avoids the guess
        // work of picking from a device's supported-rates list.
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val halNativeSampleRate = audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull() ?: 0

        // Hardware output device info
        val deviceName = outputDevice?.productName?.toString() ?: "Unknown"
        val deviceBitDepthOut = getDeviceBitDepth(outputDevice, deviceBitDepthIn)

        // Use the HAL's declared native rate as the true hardware sample rate, falling back
        // to probing the device's supported rates list if the property isn't available.
        val deviceSampleRate = if (halNativeSampleRate > 0) {
            halNativeSampleRate
        } else {
            getDeviceSampleRate(outputDevice, sampleRateHz)
        }

        // Full resampler characterisation — requires deviceSampleRate to detect HAL-level resampling.
        // SW resampling: ExoPlayer/Android pipeline changes rate before AudioTrack.
        // HW resampling: the AudioTrack/HAL resamples because its native rate ≠ what we write.
        val swResampling = inputSampleRate > 0 && inputSampleRate != dspSampleRateHz
        val hwResampling = dspSampleRateHz > 0 && dspSampleRateHz != deviceSampleRate
        val resamplerType = when {
            swResampling && hwResampling -> "SW + HW"
            swResampling -> "Software"
            hwResampling -> "Hardware (HAL)"
            else -> "None"
        }
        val resamplerQuality = when {
            swResampling && hwResampling -> "Android SRC + HAL"
            swResampling -> "Android SRC"
            hwResampling -> "HAL Native"
            else -> "Passthrough"
        }
        // Nyquist anti-aliasing cutoff = min rate in the chain ÷ 2
        val resamplerCutoffHz = if (swResampling || hwResampling) {
            listOf(inputSampleRate, dspSampleRateHz, deviceSampleRate)
                .filter { it > 0 }
                .minOrNull()
                ?.div(2) ?: 0
        } else {
            0
        }

        // Determine the true boundaries of the resampling chain for the UI
        // If SW resampling happens, the chain starts at the input file's rate. Otherwise, it starts at the DSP rate.
        val effectiveInRate = if (swResampling) inputSampleRate else dspSampleRateHz

        // If HW resampling happens, the chain ends at the hardware's forced rate. Otherwise, it ends at the DSP rate.
        val effectiveOutRate = if (hwResampling) deviceSampleRate else dspSampleRateHz

        // Reflect the true active output sink, not just user preferences. The priority matches
        // FelicityAudioSink's own routing logic: USB DAC beats AAudio, which beats AudioTrack.
        // If AAudio was enabled but the stream failed to open, this correctly shows "AudioTrack"
        // instead of falsely advertising a low-latency path that isn't actually running.
        val audioOutputMode = when {
            UsbDacManager.isActive -> "USB DAC (Direct)"
            FelicityAudioSink.isAAudioStreamActive -> "AAudio"
            FelicityAudioSink.isOboeStreamActive -> "Oboe"
            else -> "AudioTrack"
        }

        val mediaId = player.currentMediaItem?.mediaId
        val audioId = mediaId?.toLongOrNull()
        val audio = audioId?.let { id -> cachedSongList.find { it.id == id } }

        val snapshot = AudioPipelineSnapshot(
                trackFormat = trackFormat,
                bitDepth = bitDepth,
                sampleRateHz = sampleRateHz,
                bitrateKbps = bitrateKbps,
                channels = channels,
                decoderName = decoderLabel,
                inputSampleRate = inputSampleRate,
                outputSampleRate = dspSampleRateHz,
                resamplerType = resamplerType,
                resamplerQuality = resamplerQuality,
                resamplerCutoffHz = resamplerCutoffHz,
                effectiveInputSampleRate = effectiveInRate,
                effectiveOutputSampleRate = effectiveOutRate,
                dspFormat = dspFormatStr,
                dspSampleRate = dspSampleRateHz,
                activeEqName = activeEqName,
                stereoExpandPercent = stereoExpandPercent,
                buffers = buffersStr,
                latencyMs = latencyEstimateMs,
                visualizerLatencyMs = latencyEstimateMs,
                replayGainTrackGain = audio?.replayGainTrackGain,
                replayGainTrackPeak = audio?.replayGainTrackPeak,
                replayGainAlbumGain = audio?.replayGainAlbumGain,
                replayGainAlbumPeak = audio?.replayGainAlbumPeak,
                appliedReplayGainDb = mediaId?.let { replayGainDbCache[it] } ?: 0f,
                audioOutputMode = audioOutputMode,
                deviceName = deviceName,
                deviceBitDepthIn = deviceBitDepthIn,
                deviceBitDepthOut = deviceBitDepthOut,
                deviceSampleRate = deviceSampleRate
        )

        AudioPipelineManager.updateSnapshot(snapshot)
        Log.v(TAG, "Pipeline snapshot updated: $trackFormat @ ${sampleRateHz}Hz via $decoderLabel → $deviceName")
    }

    /**
     * Converts a MIME type string (e.g., `"audio/flac"`) to a short human-readable format
     * label (e.g., `"FLAC"`). Falls back to the subtype in uppercase for unknown types.
     *
     * @param mimeType The MIME type from [Format.sampleMimeType], or `null`.
     * @return A short uppercase label describing the audio format.
     */
    private fun mimeTypeToFormatString(mimeType: String?): String = when {
        mimeType == null -> "Unknown"
        mimeType.contains("flac", ignoreCase = true) -> "FLAC"
        mimeType.contains("mp4a") || mimeType.contains("aac") -> "AAC"
        mimeType.contains("mpeg") || mimeType.contains("mp3") -> "MP3"
        mimeType.contains("vorbis") -> "OGG"
        mimeType.contains("opus") -> "OPUS"
        mimeType.contains("wav") || mimeType.contains("wave") -> "WAV"
        mimeType.contains("alac") -> "ALAC"
        mimeType.contains("aiff") -> "AIFF"
        mimeType.contains("wma") -> "WMA"
        mimeType.contains("raw") -> "PCM"
        mimeType.contains("dsd") || mimeType.contains("dsf") -> "DSD"
        mimeType.contains("ape") -> "APE"
        else -> mimeType.substringAfterLast('/', mimeType).uppercase()
    }

    /**
     * Maps a Media3 [C.ENCODING_PCM_*] constant to a bit-depth integer.
     *
     * @param encoding A PCM encoding constant from [C].
     * @return The bit depth (8, 16, 24, or 32), defaulting to 16 for unknown encodings.
     */
    private fun pcmEncodingToBitDepth(encoding: Int): Int = when (encoding) {
        C.ENCODING_PCM_8BIT -> 8
        C.ENCODING_PCM_16BIT -> 16
        C.ENCODING_PCM_24BIT -> 24
        C.ENCODING_PCM_32BIT -> 32
        C.ENCODING_PCM_FLOAT -> 32
        else -> 16
    }

    /**
     * Maps a Media3 [C.ENCODING_PCM_*] constant to a human-readable DSP format string.
     *
     * @param encoding A PCM encoding constant from [C].
     * @return A display string such as `"PCM 16-bit"` or `"Float32"`.
     */
    private fun pcmEncodingToFormatString(encoding: Int): String = when (encoding) {
        C.ENCODING_PCM_8BIT -> "PCM 8-bit"
        C.ENCODING_PCM_16BIT -> "PCM 16-bit"
        C.ENCODING_PCM_24BIT -> "PCM 24-bit"
        C.ENCODING_PCM_32BIT -> "PCM 32-bit"
        C.ENCODING_PCM_FLOAT -> "Float32"
        else -> "Unknown"
    }

    /**
     * Estimates the AudioTrack double-buffer size and total audio chain latency for the
     * given [dspInputFormat].
     *
     * Uses [AudioTrack.getMinBufferSize] to derive the minimum frame count at the
     * DSP sample rate, then estimates end-to-end latency as twice the buffer duration
     * plus a fixed 15 ms hardware/driver overhead.
     *
     * @param dspInputFormat The [AudioProcessor.AudioFormat] currently active in [NativeDspAudioProcessor].
     * @return A pair of (human-readable buffer string, estimated latency in ms).
     */
    private fun computeBufferInfo(dspInputFormat: AudioProcessor.AudioFormat): Pair<String, Int> {
        val sr = dspInputFormat.sampleRate.takeIf { it > 0 } ?: 44100
        val ch = dspInputFormat.channelCount.takeIf { it > 0 } ?: 2

        val channelConfig = if (ch == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val afEncoding = when (dspInputFormat.encoding) {
            C.ENCODING_PCM_FLOAT, C.ENCODING_PCM_32BIT -> AudioFormat.ENCODING_PCM_FLOAT
            else -> AudioFormat.ENCODING_PCM_16BIT
        }

        val minBufBytes = AudioTrack.getMinBufferSize(sr, channelConfig, afEncoding).coerceAtLeast(1)
        val bytesPerFrame = when (dspInputFormat.encoding) {
            C.ENCODING_PCM_FLOAT, C.ENCODING_PCM_32BIT -> 4 * ch
            C.ENCODING_PCM_24BIT -> 3 * ch
            else -> 2 * ch
        }

        val framesInBuffer = minBufBytes / bytesPerFrame.coerceAtLeast(1)
        val bufferMs = framesInBuffer * 1000 / sr
        // Double-buffer (2×) is ExoPlayer's DefaultAudioSink default; add 15 ms for hardware latency.
        val latencyEstimate = bufferMs * 2 + 15

        return Pair("2x (${bufferMs}ms, $framesInBuffer frames)", latencyEstimate)
    }

    /**
     * Selects the highest-priority active audio output device from the system device list.
     *
     * Priority order: USB headset / USB device → Bluetooth A2DP → Bluetooth SCO →
     * wired headset → wired headphones → built-in earpiece → built-in speaker → other.
     *
     * @return The best-matching [AudioDeviceInfo], or `null` if no output devices are found.
     */
    private fun detectActiveOutputDevice(): AudioDeviceInfo? {
        val audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        val devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return devices.maxByOrNull { outputDevicePriority(it.type) }
    }

    /**
     * Returns a numeric priority for the given [AudioDeviceInfo] type so the most
     * desirable (highest fidelity) output device wins in [detectActiveOutputDevice].
     *
     * @param type An [AudioDeviceInfo.TYPE_*] constant.
     * @return Priority integer; higher means more preferred.
     */
    private fun outputDevicePriority(type: Int): Int = when (type) {
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_USB_HEADSET -> 100
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> 80
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> 75
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> 60
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> 55
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> 20
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> 10
        else -> 0
    }

    /**
     * Returns the maximum PCM bit depth supported by [device] by inspecting
     * [AudioDeviceInfo.getEncodings]. Falls back to [fallback] when the device
     * reports no encodings or when [device] is `null`.
     *
     * @param device   The output device to inspect, or `null`.
     * @param fallback Bit depth to return when no encoding info is available.
     * @return Maximum supported bit depth: 8, 16, 24, or 32.
     */
    private fun getDeviceBitDepth(device: AudioDeviceInfo?, fallback: Int): Int {
        device ?: return fallback
        val encodings = device.encodings
        if (encodings.isEmpty()) return fallback
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                    && encodings.contains(AudioFormat.ENCODING_PCM_32BIT) -> 32
            encodings.contains(AudioFormat.ENCODING_PCM_FLOAT) -> 32
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                    && encodings.contains(AudioFormat.ENCODING_PCM_24BIT_PACKED) -> 24
            encodings.contains(AudioFormat.ENCODING_PCM_16BIT) -> 16
            else -> fallback
        }
    }

    /**
     * Returns the best matching sample rate supported by [device] for the given [sourceSampleRate].
     *
     * Prefers the highest rate that does not exceed [sourceSampleRate] so the hardware
     * does not up-sample unnecessarily. If all device rates are above the source rate the
     * minimum device rate is returned. Returns [sourceSampleRate] when [device] is `null`
     * or its sample-rate list is empty.
     *
     * @param device           The output device to inspect, or `null`.
     * @param sourceSampleRate The source track's sample rate in Hz.
     * @return The best-matching hardware sample rate in Hz.
     */
    private fun getDeviceSampleRate(device: AudioDeviceInfo?, sourceSampleRate: Int): Int {
        device ?: return sourceSampleRate
        val rates = device.sampleRates
        if (rates.isEmpty()) return sourceSampleRate
        return rates.filter { it <= sourceSampleRate }.maxOrNull()
            ?: rates.minOrNull()
            ?: sourceSampleRate
    }

    private fun startPeriodicStateSaving() {
        if (periodicStateSaveJob?.isActive == true) return

        periodicStateSaveJob = serviceScope.launch {
            while (isActive) {
                delay(10000.milliseconds) // Save every 10 seconds
                savePlaybackStateToDatabase()
            }
        }

        Log.d(TAG, "Started periodic state saving")
    }

    private fun stopPeriodicStateSaving() {
        periodicStateSaveJob?.cancel()
        periodicStateSaveJob = null
        Log.d(TAG, "Stopped periodic state saving")
    }

    companion object {
        private const val TAG = "FelicityPlayerService"
        private const val REPLAY_GAIN_CACHE_LIMIT = 512
        private const val GAP_DURATION_MS = 800L // Duration of silence gap when gapless playback is disabled

        /**
         * Cooldown window in milliseconds that coalesces rapid-fire [buildAndPushSnapshot]
         * calls during a song transition. Up to 6 callbacks can fire within
         * ~200ms of each other. This debounce ensures only the last call in a burst
         * produces a snapshot, reducing duplicate pipeline updates.
         */
        private const val SNAPSHOT_DEBOUNCE_MS = 200L
    }
}