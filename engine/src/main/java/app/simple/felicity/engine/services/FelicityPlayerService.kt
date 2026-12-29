package app.simple.felicity.engine.services

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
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
import androidx.media3.session.CommandButton
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import app.simple.felicity.engine.R
import app.simple.felicity.engine.audio.FelicityAudioSink
import app.simple.felicity.engine.audio.SharedAudioMixer
import app.simple.felicity.engine.managers.AudioPipelineManager
import app.simple.felicity.engine.managers.AudioProcessorManager
import app.simple.felicity.engine.managers.CrossfadePlayerManager
import app.simple.felicity.engine.managers.DecoderFallbackState
import app.simple.felicity.engine.managers.EqualizerManager
import app.simple.felicity.engine.managers.MediaPlaybackManager
import app.simple.felicity.engine.managers.PlaybackStateManager
import app.simple.felicity.engine.managers.VisualizerManager
import app.simple.felicity.engine.model.AudioPipelineSnapshot
import app.simple.felicity.engine.model.PipelineScorePreferences
import app.simple.felicity.engine.notifications.PlaybackErrorNotifier
import app.simple.felicity.engine.observers.VolumeObserver
import app.simple.felicity.engine.scoring.PipelineScorer
import app.simple.felicity.engine.usb.UsbDacDriver
import app.simple.felicity.engine.usb.UsbDacManager
import app.simple.felicity.engine.utils.MediaItemUtils.getProperMediaTitle
import app.simple.felicity.manager.SharedPreferences.initRegisterSharedPreferenceChangeListener
import app.simple.felicity.manager.SharedPreferences.unregisterSharedPreferenceChangeListener
import app.simple.felicity.preferences.AppearancePreferences
import app.simple.felicity.preferences.AudioPreferences
import app.simple.felicity.preferences.EqualizerPreferences
import app.simple.felicity.preferences.PlayerPreferences
import app.simple.felicity.preferences.ShufflePreferences
import app.simple.felicity.preferences.UserInterfacePreferences
import app.simple.felicity.preferences.VisualizerPreferences
import app.simple.felicity.repository.constants.MediaConstants
import app.simple.felicity.repository.database.instances.AudioDatabase
import app.simple.felicity.repository.models.Audio
import app.simple.felicity.repository.repositories.AudioRepository
import app.simple.felicity.repository.repositories.SongStatRepository
import app.simple.felicity.repository.utils.AudioUtils.getProperAlbum
import app.simple.felicity.repository.utils.AudioUtils.getProperArtists
import app.simple.felicity.repository.utils.AudioUtils.getProperTitle
import app.simple.felicity.shared.constants.WidgetExtras
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.EOFException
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
class FelicityPlayerService : MediaLibraryService(), SharedPreferences.OnSharedPreferenceChangeListener, LifecycleOwner {

    override val lifecycle: Lifecycle
        field = LifecycleRegistry(this)

    @Inject
    lateinit var audioRepository: AudioRepository

    @Inject
    lateinit var songStatRepository: SongStatRepository

    private var mediaSession: MediaLibrarySession? = null

    private lateinit var playerManager: CrossfadePlayerManager
    private val isPlayerInitialized: Boolean
        get() = ::playerManager.isInitialized && playerManager.activePlayer != null

    // Helper property to access the active ExoPlayer to minimize diffs
    private val player: ExoPlayer
        get() = playerManager.activePlayer ?: throw IllegalStateException("Player not initialized")

    private var renderersFactory: DefaultRenderersFactory? = null

    /**
     * The mediaId of the media item that was playing before the most recent item transition.
     * Used in conjunction with [previousItemEndPositionMs] and [previousItemDurationMs] to
     * decide whether the previous song was skipped.
     */
    private var previousItemMediaId: String? = null

    /**
     * The playback position (ms) captured just before the most recent item transition.
     * Populated in {@link Player.Listener#onPositionDiscontinuity}.
     */
    private var previousItemEndPositionMs: Long = 0L

    /**
     * The total duration (ms) of the previous media item captured just before the transition.
     * Populated in {@link Player.Listener#onPositionDiscontinuity}.
     */
    private var previousItemDurationMs: Long = 0L

    /**
     * Whether the player was actively playing audio just before the most recent item transition.
     * This acts as a gatekeeper so stats are only recorded for songs the user actually heard,
     * not ones they skipped past while the player was paused or idle.
     */
    private var wasPlayingBeforeTransition: Boolean = false

    private var sessionMediaId: String? = null
    private var sessionAudioHash: Long = 0L
    private var sessionStartEpochMs: Long = 0L
    private var sessionSegmentStartElapsedMs: Long = 0L
    private var sessionListenedMs: Long = 0L
    private var sessionUnflushedDurationMs: Long = 0L
    private var sessionPlayRecorded = false
    private var sessionCompleteRecorded = false

    /** Whether the current session's track has produced audio at least once. */
    private var sessionHeard = false

    /** Tracks that failed to play in a row, without any track becoming ready in between. */
    private var consecutivePlaybackFailures = 0
    private var sessionPendingReplay = false
    private var historyRowIdDeferred: kotlinx.coroutines.Deferred<Long>? = null
    private var isRebuildingPlayer = false

    private fun startSessionTracking(mediaId: String?, hash: Long, isReplay: Boolean = false) {
        val nowElapsed = android.os.SystemClock.elapsedRealtime()
        val nowEpoch = System.currentTimeMillis()
        sessionMediaId = mediaId
        sessionAudioHash = hash
        sessionStartEpochMs = nowEpoch
        sessionSegmentStartElapsedMs = nowElapsed
        sessionListenedMs = 0L
        sessionUnflushedDurationMs = 0L
        sessionPlayRecorded = false
        sessionCompleteRecorded = false
        sessionPendingReplay = isReplay
        historyRowIdDeferred = null
        // Gapless transitions never re-fire onIsPlayingChanged, so pick up the current state here.
        sessionHeard = ::playerManager.isInitialized && playerManager.activePlayer?.isPlaying == true
    }

    private fun finalizeSession(completed: Boolean) {
        if (sessionAudioHash != 0L) {
            flushSessionDurationAndCheckThreshold(completed)
            sessionMediaId = null
            sessionAudioHash = 0L
            historyRowIdDeferred = null
        }
    }

    private fun flushSessionDurationAndCheckThreshold(completed: Boolean, blocking: Boolean = false) {
        if (sessionAudioHash == 0L || isRebuildingPlayer) return
        val nowElapsed = android.os.SystemClock.elapsedRealtime()
        val currentPlayer = if (::playerManager.isInitialized) playerManager.activePlayer else null

        if (currentPlayer?.isPlaying == true) {
            val delta = nowElapsed - sessionSegmentStartElapsedMs
            if (delta > 0) {
                sessionListenedMs += delta
                sessionUnflushedDurationMs += delta
            }
            sessionSegmentStartElapsedMs = nowElapsed
        } else {
            sessionSegmentStartElapsedMs = nowElapsed // reset anchor anyway
        }

        val durationToFlush = sessionUnflushedDurationMs
        sessionUnflushedDurationMs = 0L

        val hash = sessionAudioHash
        // A track that failed to load can still be transitioned away from as "completed".
        val isComplete = (completed && sessionHeard) || sessionCompleteRecorded

        if (completed && sessionHeard && !sessionCompleteRecorded) {
            sessionCompleteRecorded = true
            if (blocking) {
                runBlocking(Dispatchers.IO) {
                    songStatRepository.recordComplete(hash)
                }
            } else {
                serviceScope.launch(Dispatchers.IO) {
                    songStatRepository.recordComplete(hash)
                }
            }
        }

        val currentDuration = currentItemDurationMs
        val threshold = minOf(15_000L, if (currentDuration > 0) (currentDuration * 0.30).toLong() else 15_000L).coerceAtLeast(3_000L)
        val shouldRecordPlay = !sessionPlayRecorded && (sessionListenedMs >= threshold || isComplete)

        val deferredRowId = historyRowIdDeferred
        val playListened = sessionListenedMs
        val pendingReplay = sessionPendingReplay
        if (shouldRecordPlay) {
            sessionPlayRecorded = true
            sessionPendingReplay = false
        }

        if (durationToFlush == 0L && !shouldRecordPlay && !completed) return

        val job: suspend () -> Unit = {
            if (durationToFlush > 0) {
                songStatRepository.addPlayDuration(hash, durationToFlush)
            }
            if (shouldRecordPlay) {
                val rowId = songStatRepository.recordPlay(hash)
                if (rowId != -1L) {
                    if (pendingReplay) {
                        songStatRepository.recordReplay(hash)
                    }
                    songStatRepository.updatePlayHistorySession(rowId, playListened, isComplete)
                }
            } else if (deferredRowId != null) {
                val rowId = deferredRowId.await()
                if (rowId != -1L) {
                    songStatRepository.updatePlayHistorySession(rowId, playListened, isComplete)
                }
            }
        }

        if (blocking) {
            runBlocking(Dispatchers.IO) {
                job()
            }
        } else {
            if (shouldRecordPlay) {
                historyRowIdDeferred = serviceScope.async(Dispatchers.IO) {
                    if (durationToFlush > 0) songStatRepository.addPlayDuration(hash, durationToFlush)
                    val rowId = songStatRepository.recordPlay(hash)
                    if (rowId != -1L) {
                        if (pendingReplay) songStatRepository.recordReplay(hash)
                        songStatRepository.updatePlayHistorySession(rowId, playListened, isComplete)
                    }
                    rowId
                }
            } else {
                serviceScope.launch(Dispatchers.IO) { job() }
            }
        }
    }

    private fun getAudioHashFromCache(mediaId: String?): Long {
        if (mediaId == null) return 0L
        val audioId = mediaId.toLongOrNull() ?: return 0L
        return cachedSongList.find { it.id == audioId }?.hash ?: 0L
    }

    /**
     * reading [player.duration] once the player reaches STATE_READY (the only state where
     * the duration is guaranteed to be accurate).
     *
     * Why do we need this? When the user skips a track, ExoPlayer fires
     * onPositionDiscontinuity AFTER it has already transitioned its internal state to the
     * new item. At that point, player.duration already reflects the INCOMING song (or
     * C.TIME_UNSET if it is still buffering) — not the outgoing one we actually want.
     * By caching the duration here we always have the correct value ready when we need it.
     */
    private var currentItemDurationMs: Long = 0L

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
    private var playbackParamsJob: Job? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    /** ReplayGain in dB per media id for the current mode; cleared whenever the RG preferences change. */
    private val replayGainDbCache = ConcurrentHashMap<String, Float>()
    private val replayGainLookups: MutableSet<String> = ConcurrentHashMap.newKeySet()

    @Volatile
    private var replayGainGeneration = 0
    private var periodicStateSaveJob: Job? = null

    /**
     * An in-memory copy of the full audio library, kept fresh by collecting the Room
     * Flow in [onCreate]. Using a Flow means we never need to hit the database on every
     * [onGetChildren] call — the list is always ready and up to date.
     *
     * Populated asynchronously on first launch; empty list is the safe default while
     * the first DB emission is still on its way.
     */
    private var cachedSongList: List<Audio> = emptyList()

    /**
     * Sticky FFmpeg fallback bookkeeping (#213).
     *
     * A track that the platform decoder cannot handle is retried once through the FFmpeg
     * extension renderer, which requires a full engine rebuild. The engine then *stays* on
     * FFmpeg for the rest of the queue instead of being rebuilt back to the user's decoder at
     * every following item — that second rebuild per track is what made sequential playback of
     * an ALAC library exhaust the heap. See [DecoderFallbackState] for the exact rules.
     */
    private val decoderFallback = DecoderFallbackState()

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
     * trailing push. During a song transition, up to 6 callbacks can fire within ~200ms
     * (decoder init, format change, item transition, state ready, playing changed, pulse).
     * Rather than pushing 6 duplicate snapshots, we cancel any pending push and schedule
     * one new push after a short cooldown — only the last call in the burst wins.
     */
    private var snapshotDebounceJob: Job? = null

    /**
     * Debounce job for saving playback state after manual seeking.
     */
    private var seekStateSaveJob: Job? = null

    private lateinit var volumeObserver: VolumeObserver

    override fun onCreate() {
        super.onCreate()
        lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)

        volumeObserver = VolumeObserver(context = applicationContext, ownerTag = TAG) {
            if (AudioPreferences.isUsbDacEnabled()) {
                UsbDacDriver.getInstance(applicationContext).syncSystemVolumeToDac()
            }
        }

        lifecycle.addObserver(volumeObserver)

        initRegisterSharedPreferenceChangeListener(applicationContext)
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
        }.apply {
            setEnableDecoderFallback(true)
        }

        // Build the initial player instance
        buildPlayer()

        // Initialize MediaSession
        val sessionActivityIntent = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE)
        }

        mediaSession = MediaLibrarySession.Builder(this, playerManager.getSessionPlayer()!!, LibraryCallback())
            .setSessionActivity(sessionActivityIntent!!)
            .setId("ExoPlayerServiceSession")
            .build()

        // Set initial repeat button in the notification
        mediaSession?.setCustomLayout(listOf(buildRepeatCommandButton(PlayerPreferences.getRepeatMode())))

        // Keep the notification's favorite button in sync with the currently playing song's
        // favorite state no matter where the toggle happened (notification button, in-app song
        // menu, mini/full player heart icon, etc.). Every one of those call sites eventually
        // calls MediaPlaybackManager.notifyCurrentSongUpdated() (or otherwise emits
        // songPositionFlow), so collecting it here guarantees both surfaces stay consistent.
        serviceScope.launch(Dispatchers.Main.immediate) {
            MediaPlaybackManager.songPositionFlow.collect {
                val isFavorite = MediaPlaybackManager.getCurrentSong()?.isFavorite ?: false
                val repeatMode = PlayerPreferences.getRepeatMode()
                mediaSession?.setCustomLayout(
                        listOf(buildRepeatCommandButton(repeatMode), buildFavoriteCommandButton(isFavorite))
                )
            }
        }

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
        // library changes (scan, delete, etc.) so onGetChildren always returns current data
        // without a blocking database call.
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
    private fun buildPlayer(keepStickyFallback: Boolean = true) {
        // Configure extension mode based on preferences, unless a sticky FFmpeg segment is still
        // active: rebuilding for an unrelated reason (Hi-Res toggle, output sink change, ...) must
        // not silently drop back to the platform decoder, or the next track would fail and rebuild
        // the engine again — the very churn this fix removes.
        val extensionMode = when {
            keepStickyFallback && decoderFallback.isSticky ->
                DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
            AudioPreferences.getAudioDecoder() == AudioPreferences.FFMPEG ->
                DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
            else -> DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF
        }
        // Keep the factory in sync as well: some rebuild paths read its mode back.
        renderersFactory?.setExtensionRendererMode(extensionMode)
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
            mediaSession?.player = newPlayer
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
        val playWhenReady = MediaPlaybackManager.resolvePlayWhenReady(player.playWhenReady)

        // The user just picked a decoder: whatever sticky fallback segment was running is over,
        // and the rebuild below must follow the new preference rather than keep FFmpeg.
        decoderFallback.clear()

        // Release the old player to free up codecs/resources
        playerManager.release()

        // Build the new player with updated Factory settings
        buildPlayer(keepStickyFallback = false)

        // Restore the full queue and position
        if (mediaItems.isNotEmpty()) {
            player.setMediaItems(mediaItems, currentIndex, currentPos)
            player.playWhenReady = playWhenReady
            player.prepare()
        }

        // Update the session to point to the new player instance
        mediaSession?.player = playerManager.getSessionPlayer()!!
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
        val playWhenReady = MediaPlaybackManager.resolvePlayWhenReady(player.playWhenReady)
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
        mediaSession?.player = playerManager.getSessionPlayer()!!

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
        val isFavorite = MediaPlaybackManager.getCurrentSong()?.isFavorite ?: false
        mediaSession?.setCustomLayout(listOf(buildRepeatCommandButton(repeatMode), buildFavoriteCommandButton(isFavorite)))
        Log.d(TAG, "Repeat mode applied: $repeatMode")
    }

    /** Builds a CommandButton representing the current repeat state for the notification. */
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

    /**
     * Builds a CommandButton for the notification that lets the user toggle the current song
     * as a favorite. The icon respects the user's preference for a heart vs. thumbs-up style.
     *
     * @param isFavorite Whether the current song is already marked as a favorite.
     */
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

    private fun setSilenceState() {
        // Skip silence is always disabled for natural audio playback
        player.skipSilenceEnabled = AudioPreferences.isSkipSilenceEnabled()
    }

    /**
     * Silently retries [failedItem] using the FFmpeg extension decoder.
     *
     * The full queue and playback position are preserved; only the renderer mode is changed.
     * The preference store is NOT modified so the user's chosen decoder is kept intact.
     * If [failedItem] is null the call is a no-op (track already gone).
     */
    private fun retryWithFfmpegFallback(failedItem: MediaItem?) {
        if (failedItem == null) {
            Log.w(TAG, "retryWithFfmpegFallback: no failed item, aborting.")
            decoderFallback.finishRetry()
            return
        }

        val mediaItems = (0 until player.mediaItemCount).map { player.getMediaItemAt(it) }
        val currentIndex = player.currentMediaItemIndex
        val resumePosition = player.currentPosition.coerceAtLeast(0L)

        /*
         * Never read the play/pause state from the failing player alone.
         *
         * A decoding error is reported after CrossfadePlayerManager has aborted its fade,
         * and by that point the active player may be the prerolled incoming slot, whose
         * playWhenReady is false because it was never started. Trusting that value rebuilds
         * the engine into a paused state, which is exactly the "the current song stops and
         * the one I tapped never starts" report. The manager's last reported state survives
         * the abort and reflects what the user actually asked for.
         */
        val wasPlayWhenReady = MediaPlaybackManager.resolvePlayWhenReady(player.playWhenReady)

        // Temporarily force the FFmpeg extension without touching user preferences.
        renderersFactory?.setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)

        playerManager.release()

        buildPlayerWithExtensionMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)

        // Re-attach the session before touching the new player: between release() and this
        // line the session still references the player that was just torn down, and any
        // command arriving in that window (notification, widget, MediaController) is lost.
        val rebuiltPlayer = playerManager.getSessionPlayer() ?: run {
            Log.w(TAG, "FFmpeg fallback: rebuilt player unavailable, aborting.")
            return
        }
        mediaSession?.player = rebuiltPlayer

        if (mediaItems.isEmpty()) {
            Log.w(TAG, "FFmpeg fallback: no media items to restore.")
            return
        }

        // Keep the position the user was at. The buffer belonged to the discarded player,
        // but the file itself is decoded from scratch by FFmpeg, so seeking is safe and
        // avoids the jump back to 0:00 that made the fallback look like a restart.
        player.setMediaItems(mediaItems, currentIndex, resumePosition)
        player.playWhenReady = wasPlayWhenReady
        player.prepare()

        Log.i(
                TAG, "FFmpeg fallback: re-trying '${failedItem.mediaId}' at ${resumePosition}ms " +
                "with FFmpeg (playWhenReady=$wasPlayWhenReady)."
        )
        Log.i(TAG, "DIAG fallback: engine rebuilt #1 with FFmpeg for '${failedItem.mediaId}'.")
    }

    /**
     * Restores the engine to [decoderMode] without writing to shared preferences.
     * Called after a failed FFmpeg fallback so the user sees no change in settings.
     */
    private fun restoreDecoderMode(decoderMode: Int) {
        val extensionMode = if (decoderMode == AudioPreferences.FFMPEG) {
            DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
        } else {
            DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF
        }

        // The segment is over the moment we start rebuilding: drop the sticky flag first so the
        // player rebuild below (and anything it triggers) cannot ask for another restore.
        decoderFallback.clear()

        val mediaItems = (0 until player.mediaItemCount).map { player.getMediaItemAt(it) }
        val currentIndex = player.currentMediaItemIndex
        val currentPos = player.currentPosition
        val playWhenReady = MediaPlaybackManager.resolvePlayWhenReady(player.playWhenReady)

        playerManager.release()

        buildPlayerWithExtensionMode(extensionMode)

        if (mediaItems.isNotEmpty()) {
            player.setMediaItems(mediaItems, currentIndex, currentPos)
            player.playWhenReady = playWhenReady
            player.prepare()
        }

        mediaSession?.player = playerManager.getSessionPlayer()!!
        Log.i(TAG, "DIAG restore: engine rebuilt with decoder $decoderMode (extensionMode=$extensionMode), user preference untouched.")
    }

    /**
     * Skips to the next track if available; otherwise restarts the current item.
     * Shared helper used by the fallback logic.
     */
    private fun skipOrRestartTrack() {
        // Stay on the failed track while paused so the queue position and seek are preserved.
        if (!player.playWhenReady) return

        // Every track in the queue has failed (e.g. storage unmounted), so stop cycling.
        if (++consecutivePlaybackFailures >= player.mediaItemCount) {
            consecutivePlaybackFailures = 0
            player.pause()
            return
        }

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

    /**
     * Variant of [buildPlayer] that uses a specific [extensionMode] directly, bypassing the
     * shared-preference read. Used for transient fallback / restore operations.
     */
    private fun buildPlayerWithExtensionMode(extensionMode: Int) {
        // Keep the factory in sync so a later plain rebuild cannot resurrect the previous mode.
        renderersFactory?.setExtensionRendererMode(extensionMode)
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
            mediaSession?.player = newPlayer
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
     * Delegates balance panning to [audioProcessorManager].
     *
     * @param pan Stereo pan value in the range [-1.0, 1.0].
     */
    private fun applyBalanceToProcessor(pan: Float) {
        audioProcessorManager.applyBalance(pan)
    }

    /**
     * Delegates stereo width to [audioProcessorManager].
     *
     * @param width Stereo width in the range [0.0, 2.0]. 1.0 = natural stereo (no change).
     */
    private fun applyStereoWidthToProcessor(width: Float) {
        audioProcessorManager.applyStereoWidth(width)
    }

    /**
     * Delegates tape saturation drive to [audioProcessorManager].
     *
     * @param drive Saturation drive in [0.0, 4.0]. 0.0 = off (clean bypass).
     */
    private fun applyTapeSaturationDriveToProcessor(drive: Float) {
        audioProcessorManager.applyTapeSaturationDrive(drive)
    }

    /**
     * Delegates karaoke mode toggle to [audioProcessorManager].
     *
     * @param enabled True to activate center-channel removal, false to bypass.
     */
    private fun applyKaraokeModeToProcessor(enabled: Boolean) {
        audioProcessorManager.applyKaraokeMode(enabled)
    }

    /**
     * Delegates night mode toggle to [audioProcessorManager].
     *
     * @param enabled True to activate the dynamic compressor, false to bypass.
     */
    private fun applyNightModeToProcessor(enabled: Boolean) {
        audioProcessorManager.applyNightMode(enabled)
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

    /** Applies a new pan value immediately to the processor and persists it. */
    fun setBalance(pan: Float) {
        EqualizerPreferences.setBalance(pan)
        audioProcessorManager.applyBalance(pan)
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
        playbackParamsJob?.cancel()
        playbackParamsJob = serviceScope.launch(Dispatchers.Main) {
            delay(RAPID_SUCCESSION_DEBOUNCE_DURATION.milliseconds) // Debounce rapid back-to-back updates
            val pitchMultiplier = 2f.pow(pitchSemitones / 12f).coerceIn(0.5f, 2.0f)
            player.playbackParameters = PlaybackParameters(speed, pitchMultiplier)
        }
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
                sessionHeard = true
                MediaPlaybackManager.notifyPlaybackState(MediaConstants.PLAYBACK_PLAYING)
                val currentId = player.currentMediaItem?.mediaId
                if (currentId != null && sessionMediaId == null) {
                    val hash = getAudioHashFromCache(currentId)
                    // The new session reads isPlaying itself, so it is marked as heard.
                    if (hash != 0L) startSessionTracking(currentId, hash, false)
                } else if (currentId != null) {
                    sessionSegmentStartElapsedMs = android.os.SystemClock.elapsedRealtime()
                }
                startPeriodicStateSaving()
                startSnapshotPulse() // internally calls buildAndPushSnapshot() immediately, no need to call it again here
                broadcastWidgetUpdate()
            } else {
                flushSessionDurationAndCheckThreshold(false)
                if (player.playbackState == Player.STATE_READY) {
                    MediaPlaybackManager.notifyPlaybackState(MediaConstants.PLAYBACK_PAUSED)
                    stopPeriodicStateSaving()
                    stopSnapshotPulse()
                    savePlaybackStateToDatabase() // Save immediately when paused
                    broadcastWidgetUpdate()
                }
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (!playWhenReady) {
                // Silence the active native route (AAudio/Oboe) right now, on this thread,
                // instead of waiting for the internal playback thread to get around to its
                // own queued pause(). That thread may still be working through a backlog of
                // already-decoded buffers, which is what used to make pause() take seconds
                // to actually go quiet. See FelicityAudioSink.requestImmediatePause for why
                // this is safe to call from here.
                FelicityAudioSink.requestImmediatePause()
            }

            if (playWhenReady) {
                if (sessionMediaId == null && player.currentMediaItem != null) {
                    val mediaId = player.currentMediaItem!!.mediaId
                    val hash = getAudioHashFromCache(mediaId)
                    if (hash != 0L) startSessionTracking(mediaId, hash, false)
                }
            }

            if (AudioPreferences.isGaplessPlaybackEnabled().not()) {
                if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) {
                    // The track ended and the player paused itself automatically.
                    // Now we introduce our artificial gap.
                    serviceScope.launch(Dispatchers.Main) {
                        delay(GAP_DURATION_MS.milliseconds) // time of silence
                        player.play() // Move on to the next track
                    }
                }
            } else {
                // If gapless is enabled, we don't need to do anything special here.
                // The player will handle seamless transitions automatically.
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            when (playbackState) {
                Player.STATE_BUFFERING -> MediaPlaybackManager.notifyPlaybackState(MediaConstants.PLAYBACK_BUFFERING)
                Player.STATE_READY -> {
                    consecutivePlaybackFailures = 0
                    // Emit the dedicated ready event first so observers (e.g. waveform loading)
                    // can react the moment the decoder is ready, regardless of whether the player
                    // will immediately start playing or remain paused.
                    MediaPlaybackManager.notifyPlaybackState(MediaConstants.PLAYBACK_READY)
                    if (player.playWhenReady) MediaPlaybackManager.notifyPlaybackState(MediaConstants.PLAYBACK_PLAYING)
                    else MediaPlaybackManager.notifyPlaybackState(MediaConstants.PLAYBACK_PAUSED)
                    // STATE_READY is the only moment when player.duration is guaranteed to be
                    // valid for the current track. We cache it here so that when the user skips
                    // the song, onPositionDiscontinuity can grab the outgoing track's duration
                    // from this field instead of asking player.duration (which by then already
                    // reflects the incoming track and is often C.TIME_UNSET while buffering).
                    if (player.duration > 0) {
                        currentItemDurationMs = player.duration
                    }
                    buildAndPushSnapshot()
                }
                Player.STATE_ENDED -> {
                    // Only treat as a true "ended" event in REPEAT_OFF mode.
                    // For REPEAT_ONE / REPEAT_QUEUE, ExoPlayer loops automatically and
                    // STATE_ENDED is never actually reached.
                    if (PlayerPreferences.getRepeatMode() == MediaConstants.REPEAT_OFF) {
                        MediaPlaybackManager.handleQueueEnded()
                    }
                    val currentId = player.currentMediaItem?.mediaId
                    if (currentId != null) {
                        finalizeSession(true)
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
            val currentPos = player.currentPosition
            val duration = player.duration
            val hasEofCause = generateSequence(error.cause) { it.cause }.any { it is EOFException }
            val isRecoverableEof = error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED ||
                    error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ||
                    hasEofCause

            if (isRecoverableEof && duration != C.TIME_UNSET && duration > 5_000L && currentPos > 0 && (duration - currentPos) <= 3_000L) {
                Log.w(
                        TAG,
                        "Ignoring near-EOF error (${error.errorCodeName}) for '${player.currentMediaItem?.mediaId}'. Treating as natural completion. (pos: $currentPos, dur: $duration)",
                        error
                )

                if (decoderFallback.isRetryInFlight) {
                    decoderFallback.finishRetry()
                }

                when {
                    PlayerPreferences.getRepeatMode() == MediaConstants.REPEAT_ONE -> {
                        player.seekToDefaultPosition()
                        player.prepare()
                        player.play()
                    }
                    player.hasNextMediaItem() -> {
                        player.seekToNextMediaItem()
                        player.prepare()
                        player.play()
                    }
                    else -> {
                        player.pause()
                        player.seekToDefaultPosition()
                        player.prepare()
                        if (PlayerPreferences.getRepeatMode() == MediaConstants.REPEAT_OFF) {
                            MediaPlaybackManager.handleQueueEnded()
                        }
                    }
                }
                return
            }

            // Log full error details for diagnostics
            Log.e(
                    TAG,
                    "onPlayerError: ${error.errorCodeName} (code: ${error.errorCode}) at pos: $currentPos, dur: $duration. Item: ${player.currentMediaItem?.mediaId}",
                    error
            )

            when (error.errorCode) {
                PlaybackException.ERROR_CODE_DECODING_FAILED,
                PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
                PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
                PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED -> {
                    Log.e(TAG, "Decoding error for current track: ${error.message} (code: ${error.errorCode})")

                    val failedItem = player.currentMediaItem

                    if (decoderFallback.isRetryInFlight) {
                        // FFmpeg also failed – give up on this track and skip it. The engine stays
                        // on FFmpeg (sticky): rebuilding it back here would only make the *next*
                        // track fail natively and trigger yet another rebuild.
                        Log.w(TAG, "FFmpeg fallback also failed for '${failedItem?.mediaId}', skipping track (engine stays on FFmpeg).")
                        decoderFallback.finishRetry()
                        // Notify user that the track could not be played by any available decoder.
                        playbackErrorNotifier.notifyPlaybackError(
                                failedItem.getProperMediaTitle(),
                                error
                        )
                        skipOrRestartTrack()
                    } else if (!decoderFallback.isSticky
                            && AudioPreferences.isFallbackToSoftwareDecoderEnabled()
                            && AudioPreferences.getAudioDecoder() != AudioPreferences.FFMPEG) {
                        // Primary decoder failed and fallback is enabled – try FFmpeg silently.
                        Log.i(TAG, "Primary decoder failed; silently retrying '${failedItem?.mediaId}' with FFmpeg.")
                        decoderFallback.startRetry(failedItem?.mediaId, AudioPreferences.getAudioDecoder())
                        retryWithFfmpegFallback(failedItem)
                    } else {
                        // Fallback disabled, already on FFmpeg, or the engine is already sticky –
                        // just skip. Retrying a sticky engine would rebuild it into the same mode.
                        Log.w(TAG, "Skipping track (fallback disabled, already on FFmpeg, or sticky fallback active).")
                        decoderFallback.finishRetry()
                        // Notify user why the track was skipped.
                        playbackErrorNotifier.notifyPlaybackError(
                                failedItem.getProperMediaTitle(),
                                error
                        )
                        skipOrRestartTrack()
                    }
                }
                PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND -> {
                    Log.e(TAG, "File not found: ${error.message} (code: ${error.errorCode})")
                    playbackErrorNotifier.notifyPlaybackError(
                            player.currentMediaItem.getProperMediaTitle(),
                            error
                    )
                    skipOrRestartTrack()
                }
                else -> {
                    Log.e(TAG, "Playback error: ${error.message} (code: ${error.errorCode})")
                    playbackErrorNotifier.notifyPlaybackError(
                            player.currentMediaItem.getProperMediaTitle(),
                            error
                    )
                    MediaPlaybackManager.notifyPlaybackState(MediaConstants.PLAYBACK_ERROR)
                    stopPeriodicStateSaving()
                }
            }
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            /*
             * Decide whether the sticky FFmpeg segment may end now.
             *
             * Leaving the failed item is not a reason to rebuild the engine: the old code did
             * exactly that, so every track in an ALAC library cost two rebuilds (native failure
             * → FFmpeg, then leave → restore) and the process ran out of memory after ~60 songs.
             * A rebuild is only affordable when the *queue* is replaced, i.e. once per album.
             */
            val restoreDecoder = decoderFallback.onMediaItemTransition(
                    mediaId = mediaItem?.mediaId,
                    isQueueReplaced = reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED
            )

            if (restoreDecoder != DecoderFallbackState.NO_DECODER) {
                Log.d(TAG, "Queue replaced; restoring decoder $restoreDecoder after the FFmpeg fallback segment.")
                restoreDecoderMode(restoreDecoder)
            } else if (decoderFallback.isSticky) {
                Log.v(TAG, "DIAG sticky: '${mediaItem?.mediaId}' (reason=$reason) keeps FFmpeg, no rebuild.")
            }

            // Only bother recording anything if the player was actually running before the
            // transition — there's no point counting stats for songs the user skipped while
            // the player was sitting paused in the background.
            val prevMediaId = previousItemMediaId
            if (wasPlayingBeforeTransition && prevMediaId != null) {
                // A skip is when the user actively moves FORWARD away from a song before hearing
                // at least 30% of it. Two things can trigger this in a forward direction:
                //   1. The user taps next / seeks to a later track (REASON_SEEK, going forward).
                //   2. The user swipes the current song out of the queue (REASON_PLAYLIST_CHANGED).
                // A natural song ending (REASON_AUTO) is never a skip — the song finished!
                // Going backward is also never a skip — that's a replay, handled separately below.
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

                finalizeSession(reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
            }

            // Record a play event for the newly active song, but only when the player is
            // actually going to play it — skip this if the queue is being browsed while paused.
            // Also check whether this was a backward navigation and count it as a replay if so.
            mediaItem?.let { item ->
                previousItemMediaId = item.mediaId

                val replacingQueue = MediaPlaybackManager.isQueueBeingReplaced
                if (player.playWhenReady && !replacingQueue) {
                    val hash = getAudioHashFromCache(item.mediaId)
                    val isBackwardNavigation = !MediaPlaybackManager.lastNavigationDirection
                    val isReplay = isBackwardNavigation && reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK
                    if (hash != 0L) startSessionTracking(item.mediaId, hash, isReplay)
                }
            } ?: run {
                previousItemMediaId = null
                finalizeSession(false)
            }

            MediaPlaybackManager.notifyCurrentPosition(player.currentMediaItemIndex)

            // After notifyCurrentPosition runs, the queue-replacement guard may have just been
            // lifted (it clears itself once ExoPlayer confirms the intended seek position).
            if (player.playWhenReady && !MediaPlaybackManager.isQueueBeingReplaced) {
                if (sessionMediaId == null && mediaItem != null) {
                    val hash = getAudioHashFromCache(mediaItem.mediaId)
                    if (hash != 0L) startSessionTracking(mediaItem.mediaId, hash, false)
                }
            }

            savePlaybackStateToDatabase() // Save when track changes
            buildAndPushSnapshot()
            broadcastWidgetUpdate()

            // ReplayGain is applied per source inside the mixer (see CrossfadePlayerManager), so the
            // post-mix DSP stays at unity and an outgoing track keeps its own gain while fading.

            // Refresh the notification custom layout so the favorite button reflects
            // the new song's favorite state straight away, without any extra user interaction.
            val isFavorite = MediaPlaybackManager.getCurrentSong()?.isFavorite ?: false
            val repeatMode = PlayerPreferences.getRepeatMode()

            mediaSession?.setCustomLayout(
                    listOf(buildRepeatCommandButton(repeatMode), buildFavoriteCommandButton(isFavorite)))
        }

        override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
        ) {
            super.onPositionDiscontinuity(oldPosition, newPosition, reason)
            // We want to capture the outgoing song's position and duration before ExoPlayer
            // hands control to the next item. This fires BEFORE onMediaItemTransition, so
            // player.duration still reflects the old track — perfect timing for us.
            //
            // We also handle DISCONTINUITY_REASON_REMOVE here because when the currently
            // playing song is swiped away from the queue, the new current item can land at
            // the same index slot (e.g., song 0 removed → song 1 becomes the new index 0),
            // so checking mediaItemIndex alone would miss that removal entirely.
            val isItemRemoved = reason == Player.DISCONTINUITY_REASON_REMOVE
            val isItemSwitch = oldPosition.mediaItemIndex != newPosition.mediaItemIndex

            if (reason == Player.DISCONTINUITY_REASON_SEEK || isItemRemoved || isItemSwitch) {
                if (isItemSwitch) {
                    val wasComplete = currentItemDurationMs > 0 && oldPosition.positionMs >= currentItemDurationMs * REPLAY_END_THRESHOLD
                    finalizeSession(wasComplete)
                } else if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                    val isReplaySeek = currentItemDurationMs > 0 && oldPosition.positionMs >= currentItemDurationMs * REPLAY_END_THRESHOLD && newPosition.positionMs <= currentItemDurationMs * REPLAY_START_THRESHOLD
                    if (isReplaySeek) {
                        finalizeSession(true)
                        val id = player.currentMediaItem?.mediaId
                        val hash = getAudioHashFromCache(id)
                        if (hash != 0L) startSessionTracking(id, hash, true)
                    } else {
                        flushSessionDurationAndCheckThreshold(false)
                    }
                } else {
                    flushSessionDurationAndCheckThreshold(false)
                }
            }

            if (reason == Player.DISCONTINUITY_REASON_SEEK && !isItemSwitch) {
                debouncedSavePlaybackState()

                if (currentItemDurationMs > 0
                        && oldPosition.positionMs >= currentItemDurationMs * REPLAY_END_THRESHOLD
                        && newPosition.positionMs <= currentItemDurationMs * REPLAY_START_THRESHOLD) {
                    val audioId = player.currentMediaItem?.mediaId?.toLongOrNull()
                    if (audioId != null) {
                        serviceScope.launch(Dispatchers.IO) {
                            val audio = audioRepository.getAudioById(audioId) ?: return@launch
                            songStatRepository.recordReplay(audio.hash)
                            Log.d(TAG, "Replay recorded for: ${audio.title} (seek to beginning)")
                        }
                    }
                }
            }

            if (isItemRemoved || isItemSwitch) {
                previousItemEndPositionMs = oldPosition.positionMs
                // Use our cached duration rather than player.duration — by this point
                // ExoPlayer has already pointed its internal state at the next item, so
                // player.duration would give us the INCOMING song's length (or C.TIME_UNSET
                // if it is still buffering), not the outgoing song we actually want to measure.
                previousItemDurationMs = currentItemDurationMs
                // Snapshot the playing intent NOW — by the time onMediaItemTransition fires the
                // player is often already buffering the next track, which makes isPlaying return
                // false even though the user is absolutely in "play" mode. Using playWhenReady
                // instead captures what the user actually wants, not a fleeting buffer state.
                // Moving off a failed track is not a user skip.
                wasPlayingBeforeTransition = player.playerError == null
                        && MediaPlaybackManager.resolvePlayWhenReady(player.playWhenReady)
                // Reset the cached duration so it does not bleed into the next track's skip
                // check in the unlikely event that STATE_READY is delayed for the new item.
                currentItemDurationMs = 0L
            }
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

            if (format.sampleMimeType == MimeTypes.AUDIO_RAW) {
                currentDecoderName = "PCM Bypass (Direct)"
            } else if (currentDecoderName == "PCM Bypass (Direct)") {
                currentDecoderName = "Unknown"
            }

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

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = mediaSession

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        when (key) {
            EqualizerPreferences.AUTO_REPLAY_GAIN_ENABLED,
            EqualizerPreferences.REPLAY_GAIN_MODE -> onReplayGainPreferenceChanged()
            AudioPreferences.AUDIO_DECODER -> {
                Log.d(TAG, "Audio decoder preference changed, switching decoder...")
                switchDecoder()
            }
            AudioPreferences.FFT_RESOLUTION -> {
                val newFftSize = AudioPreferences.getFftResolution()
                Log.d(TAG, "FFT resolution changed to: $newFftSize")
                audioProcessorManager.visualizerProcessor.updateFftResolution(newFftSize)
            }
            VisualizerPreferences.LATENCY_OFFSET_MS -> {
                Log.d(TAG, "Visualizer latency offset changed to: ${VisualizerPreferences.getLatencyOffsetMs()} ms")
                audioProcessorManager.applyVisualizerLatencyOffset()
            }
            AudioPreferences.HIRES_OUTPUT -> {
                val hiresEnabled = AudioPreferences.isHiresOutputEnabled()
                Log.d(TAG, "Hi-Res output preference changed to: $hiresEnabled")
                switchAudioMode()
            }
            AudioPreferences.GAPLESS_PLAYBACK -> {
                // Reconfigure gapless playback when preference changes
                configureGaplessPlayback()
                Log.d(TAG, "Gapless playback preference changed to: ${AudioPreferences.isGaplessPlaybackEnabled()}")
            }
            AudioPreferences.SKIP_SILENCE -> {
                setSilenceState()
                Log.d(TAG, "Skip silence preference changed to: ${AudioPreferences.isSkipSilenceEnabled()} (Note: Skip silence is currently disabled for all modes)")
            }
            AudioPreferences.IS_STEREO_DOWNMIX_FORCED -> {
                val enabled = AudioPreferences.isStereoDownmixForced()
                Log.d(TAG, "Stereo downmix preference changed to: $enabled — rebuilding audio pipeline...")
                // Rebuilding the player re-invokes buildAudioSink which re-reads the preference
                // and re-assembles the processor chain with or without the downmix processor.
                switchAudioMode()
            }
            AudioPreferences.OUTPUT_SINK -> {
                val sink = AudioPreferences.getOutputSink()
                if (UsbDacManager.isActive) {
                    // The USB DAC bypasses every other sink, so the preference has no effect on
                    // the live route. Rebuilding the player here would only interrupt playback;
                    // targetSinkType() re-reads the preference when the DAC is detached.
                    Log.d(TAG, "Output sink preference changed to: $sink — USB DAC active, keeping stream")
                    return
                }

                Log.d(TAG, "Output sink preference changed to: $sink — rebuilding audio pipeline...")
                // Rebuilding the player creates a fresh FelicityAudioSink, which will open the
                // correct stream immediately. Without this, the change only takes effect the
                // next time a song starts — the existing sink never learns about the preference flip.
                switchAudioMode()
            }
            AudioPreferences.CROSSFADE_DURATION,
            AudioPreferences.CROSSFADE_ENABLED -> {
                val duration = if (AudioPreferences.isCrossfadeEnabled()) {
                    AudioPreferences.getCrossfadeDuration()
                } else {
                    0L
                }
                playerManager.crossfadeDurationMs = duration
                Log.d(TAG, "Crossfade duration changed to: $duration ms")
            }
            PlayerPreferences.REPEAT_MODE -> {
                val repeatMode = PlayerPreferences.getRepeatMode()
                Log.d(TAG, "Repeat mode preference changed to: $repeatMode")
                applyRepeatMode(repeatMode)
            }
            ShufflePreferences.SHUFFLE -> {
                val shuffleEnabled = ShufflePreferences.isShuffleEnabled()
                Log.d(TAG, "Shuffle preference changed to: $shuffleEnabled")
                MediaPlaybackManager.setShuffleEnabled(shuffleEnabled)
            }
            AppearancePreferences.THEME,
            AppearancePreferences.ACCENT_COLOR -> {
                // Theme or accent color changed — nudge the widget so it redraws
                // with the fresh colors without waiting for the next song event.
                broadcastWidgetUpdate()
            }
            EqualizerPreferences.BALANCE -> {
                val pan = EqualizerPreferences.getBalance()
                Log.d(TAG, "Balance preference changed to: $pan")
                applyBalanceToProcessor(pan)
            }
            EqualizerPreferences.STEREO_WIDTH -> {
                val width = EqualizerPreferences.getStereoWidth()
                Log.d(TAG, "Stereo width preference changed to: $width")
                applyStereoWidthToProcessor(width)
            }
            EqualizerPreferences.TAPE_SATURATION_DRIVE -> {
                val drive = EqualizerPreferences.getTapeSaturationDrive()
                Log.d(TAG, "Tape saturation drive preference changed to: $drive")
                applyTapeSaturationDriveToProcessor(drive)
            }
            EqualizerPreferences.KARAOKE_MODE_ENABLED -> {
                val enabled = EqualizerPreferences.isKaraokeModeEnabled()
                Log.d(TAG, "Karaoke mode preference changed to: $enabled")
                applyKaraokeModeToProcessor(enabled)
            }
            EqualizerPreferences.NIGHT_MODE_ENABLED -> {
                val enabled = EqualizerPreferences.isNightModeEnabled()
                Log.d(TAG, "Night mode preference changed to: $enabled")
                applyNightModeToProcessor(enabled)
            }
            EqualizerPreferences.EQ_ENABLED -> {
                val enabled = EqualizerPreferences.isEqEnabled()
                Log.d(TAG, "Equalizer enabled preference changed to: $enabled")
                EqualizerManager.setEnabled(enabled)
            }
            EqualizerPreferences.EQ_MODE -> {
                // When the user flips between graphic and parametric mode, reload the
                // appropriate EQ state so the transition is seamless with no dead silence.
                val mode = EqualizerPreferences.getEqMode()
                Log.d(TAG, "EQ mode changed to: $mode")
                if (EqualizerPreferences.isParametricEqMode()) {
                    EqualizerManager.applyPeqBandsFromPreference()
                } else {
                    audioProcessorManager.applyEqualizerState()
                }
            }
            EqualizerPreferences.PEQ_BANDS_RAW -> {
                Log.d(TAG, "Parametric EQ bands preference changed")
                EqualizerManager.applyPeqBandsFromPreference()
            }
            EqualizerPreferences.PREAMP_DB -> {
                Log.d(TAG, "EQ preamp preference changed")
                EqualizerManager.applyPreampFromPreference()
            }
            EqualizerPreferences.BASS_DB -> {
                val db = EqualizerPreferences.getBassDb()
                Log.d(TAG, "Bass gain preference changed to: ${db}dB")
                audioProcessorManager.applyBass(db)
            }
            EqualizerPreferences.TREBLE_DB -> {
                val db = EqualizerPreferences.getTrebleDb()
                Log.d(TAG, "Treble gain preference changed to: ${db}dB")
                audioProcessorManager.applyTreble(db)
            }
            EqualizerPreferences.REVERB_MIX,
            EqualizerPreferences.REVERB_DECAY,
            EqualizerPreferences.REVERB_DAMP,
            EqualizerPreferences.REVERB_SIZE -> {
                val mix = EqualizerPreferences.getReverbMix()
                val decay = EqualizerPreferences.getReverbDecay()
                val damp = EqualizerPreferences.getReverbDamp()
                val size = EqualizerPreferences.getReverbSize()
                Log.d(TAG, "Reverb preference changed — mix=$mix, decay=$decay, damp=$damp, size=$size")
                audioProcessorManager.applyReverb(mix, decay, damp, size)
            }
            EqualizerPreferences.PITCH,
            EqualizerPreferences.PLAYBACK_SPEED -> {
                val pitch = EqualizerPreferences.getPitch()
                val speed = EqualizerPreferences.getPlaybackSpeed()
                Log.d(TAG, "Playback parameters changed — speed=${speed}x, pitch=${pitch}x")
                applyPlaybackParameters(speed, pitch)
            }
            else -> {
                // Handle each individual EQ band preference change
                if (key != null && key.startsWith(EqualizerPreferences.EQ_BAND_KEY_PREFIX)) {
                    val bandIndex = key.removePrefix(EqualizerPreferences.EQ_BAND_KEY_PREFIX).toIntOrNull()
                    if (bandIndex != null) {
                        Log.d(TAG, "EQ band $bandIndex preference changed")
                        EqualizerManager.applyBandFromPreference(bandIndex)
                    }
                }
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        savePlaybackStateToDatabaseBlocking()

        val currentPlayer = if (::playerManager.isInitialized) playerManager.activePlayer else null
        val shouldStop = currentPlayer == null || !(currentPlayer.playWhenReady || currentPlayer.mediaItemCount == 0 || MediaPlaybackManager.isPlaybackActive())

        if (shouldStop) {
            stopSelf()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)

        savePlaybackStateToDatabaseBlocking()
        unregisterSharedPreferenceChangeListener()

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
        mediaSession?.run {
            playerManager.release()
            release()
            mediaSession = null
        }

        // Now it is safe to tear down the USB driver. The sink listener is already gone,
        // so notifyDetached() won't cascade into DefaultAudioSink.release().
        UsbDacDriver.getInstance(applicationContext).detach()

        super.onDestroy()
    }

    private fun savePlaybackStateToDatabase() {
        serviceScope.launch(Dispatchers.Main.immediate) {
            // The debounced job may fire after the session/player was torn down (e.g. the
            // activity backgrounded while the timer was pending); saving nothing beats
            // crashing the whole process in that window.
            val currentPlayer = if (::playerManager.isInitialized) playerManager.activePlayer else null
            if (currentPlayer == null) return@launch

            val seek = currentPlayer.currentPosition

            PlaybackStateManager.saveCurrentPlaybackState(
                    applicationContext,
                    TAG,
                    seekOverride = seek
            )
        }
    }

    private fun savePlaybackStateToDatabaseBlocking() {
        val currentPlayer = if (::playerManager.isInitialized) playerManager.activePlayer else null
        if (currentPlayer == null) return

        val seek = currentPlayer.currentPosition

        runBlocking {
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
        val currentPlayer = if (::playerManager.isInitialized) playerManager.activePlayer else null
        if (currentPlayer == null) return

        val mediaItem = currentPlayer.currentMediaItem ?: return
        val currentSong = MediaPlaybackManager.getCurrentSong()
        val title = currentSong?.getProperTitle()
        val artist = currentSong?.getProperArtists()
        val isPlaying = currentPlayer.isPlaying
        val songId = mediaItem.mediaId.toLongOrNull() ?: -1L

        val intent = Intent("app.simple.felicity.ACTION_WIDGET_UPDATE").apply {
            setPackage(applicationContext.packageName)
            putExtra(WidgetExtras.EXTRA_TITLE, title)
            putExtra(WidgetExtras.EXTRA_ARTIST, artist)
            putExtra(WidgetExtras.EXTRA_IS_PLAYING, isPlaying)
            putExtra(WidgetExtras.EXTRA_SONG_ID, songId)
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
        val trackFormat = mimeTypeToFormatString(inputFormat?.containerMimeType ?: inputFormat?.sampleMimeType)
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

        // Output configuration from SharedAudioMixer (native resampler checks)
        val targetSampleRate = playerManager.sharedMixer.targetSampleRate
        val outputSampleRate = if (targetSampleRate > 0) targetSampleRate else dspSampleRateHz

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

        // Hardware output device info
        val deviceName = outputDevice?.productName?.toString() ?: "Unknown"
        val deviceBitDepthOut = getDeviceBitDepth(outputDevice, deviceBitDepthIn)

        // Determine the true physical output sample rate of the device.
        // 1. If we are actively bypassing the Android audio stack via direct USB DAC interface,
        //    the device sample rate is strictly what we are writing out to it (since we negotiate it natively).
        // 2. Otherwise, if the Android HAL reports a forced output mixer rate, the hardware runs at that rate.
        // 3. Otherwise, fall back to probing the audio device's supported rates list.
        val isDirectUsbPath = UsbDacManager.isActive
        val deviceSampleRate = if (isDirectUsbPath) {
            UsbDacDriver.getInstance(this).getNegotiatedSampleRate().takeIf { it > 0 } ?: outputSampleRate
        } else {
            getDeviceSampleRate(outputDevice, outputSampleRate)
        }

        // Full resampler characterisation — requires deviceSampleRate to detect HAL-level resampling.
        // SW resampling: the native Kaiser Sinc resampler in SharedAudioMixer changes rate before AudioTrack.
        // HW resampling: the AudioTrack/HAL resamples because its native rate ≠ what we write.
        val usbAdaptiveResampling = isDirectUsbPath && outputSampleRate != deviceSampleRate
        val swResampling = (inputSampleRate > 0 && inputSampleRate != outputSampleRate) || usbAdaptiveResampling
        val hwResampling = !isDirectUsbPath && deviceSampleRate > 0 && outputSampleRate > 0 && outputSampleRate != deviceSampleRate
        val resamplerType = when {
            swResampling && hwResampling -> "SW + HW"
            swResampling -> "Software (Native)"
            hwResampling -> "Hardware (HAL)"
            else -> "None"
        }
        val resamplerQuality = when {
            swResampling && hwResampling -> "Kaiser Sinc + HAL"
            swResampling -> "Felicity Native Sinc"
            hwResampling -> "HAL Native"
            else -> "Passthrough"
        }
        // Nyquist anti-aliasing cutoff = min rate in the chain ÷ 2
        val resamplerCutoffHz = if (swResampling || hwResampling) {
            listOf(inputSampleRate, outputSampleRate, deviceSampleRate)
                .filter { it > 0 }
                .minOrNull()
                ?.div(2) ?: 0
        } else {
            0
        }

        // Determine the true boundaries of the resampling chain for the UI
        // We only want to show the App's Native resampler boundaries here. Hardware resampling is
        // considered an external system detail and is reflected in the Output Device section.
        val effectiveInRate = inputSampleRate
        val effectiveOutRate = outputSampleRate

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

        val currentPlayer = if (::playerManager.isInitialized) playerManager.activePlayer else null
        if (currentPlayer == null) return

        // Lossless / ALAC flags derived from the MIME types rather than the display label,
        // because ALAC inside m4a/mp4 reports a container MIME that would otherwise be lost.
        val sampleMime = inputFormat?.sampleMimeType.orEmpty().lowercase()
        val containerMime = inputFormat?.containerMimeType.orEmpty().lowercase()
        val isLossless = sampleMime.contains("flac") ||
                sampleMime.contains("wav") ||
                sampleMime.contains("alac") ||
                sampleMime.contains("ape") ||
                sampleMime.contains("tta") ||
                sampleMime.contains("wavpack") ||
                sampleMime.contains("aiff") ||
                trackFormat in setOf("FLAC", "WAV", "AIFF", "AIFC", "ALAC", "APE", "TTA", "WV")
        val isAlac = sampleMime.contains("alac") || containerMime.contains("alac")
        val outputDeviceType = if (isDirectUsbPath) {
            "USB"
        } else {
            classifyOutputDevice(outputDevice)
        }

        // Container bit depth: what the container/extractor reports for the source itself,
        // kept separate from the decoded PCM depth in deviceBitDepthIn. Lossy codecs carry
        // no meaningful per-sample depth, and containers whose extractor does not report one
        // stay 0 so the scorer can distinguish "16-bit source" from "unknown".
        val containerBitDepth = if (isLossless && inputFormat != null) {
            when (inputFormat.pcmEncoding) {
                C.ENCODING_PCM_8BIT -> 8
                C.ENCODING_PCM_16BIT -> 16
                C.ENCODING_PCM_24BIT -> 24
                C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 32
                else -> 0
            }
        } else 0

        // Format the active output route actually runs at. Native routes (USB / AAudio /
        // Oboe) publish their negotiated rate and depth from FelicityAudioSink; on the
        // platform AudioTrack path we fall back to the device-reported rate/depth and label
        // it as such so the snapshot never claims a HAL format it did not observe.
        val nativeHalFormat = FelicityAudioSink.activeHalFormat
        val activeHalSampleRate = FelicityAudioSink.activeHalSampleRate
        // On the platform AudioTrack path there is no native stream object to query, so
        // use the system mixer's reported output rate (PROPERTY_OUTPUT_SAMPLE_RATE) as the
        // HAL rate, falling back to the device profile when the property is unavailable.
        val systemOutputRate = (getSystemService(AUDIO_SERVICE) as? AudioManager)
                ?.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
                ?.toIntOrNull() ?: 0
        val halSampleRate = when {
            activeHalSampleRate > 0 -> activeHalSampleRate
            audioOutputMode == "AudioTrack" -> systemOutputRate.takeIf { it > 0 } ?: deviceSampleRate
            else -> deviceSampleRate
        }
        val routeHalBitDepth = FelicityAudioSink.activeHalBitDepth
        // USB negotiated depth is the endpoint's own truth. AAudio/Oboe report the stream
        // format they opened (often float32), but if the device does not physically declare
        // 32-bit output the HAL is converting internally, so clamp those routes to the
        // device's reported depth. ENCODING_PCM_FLOAT is intentionally not counted as 32-bit
        // in getDeviceBitDepth() for the same reason.
        val halBitDepth = when {
            routeHalBitDepth <= 0 -> deviceBitDepthOut
            audioOutputMode == "AAudio" || audioOutputMode == "Oboe" ->
                minOf(routeHalBitDepth, deviceBitDepthOut)
            else -> routeHalBitDepth
        }
        val halFormat = if (nativeHalFormat.isNotBlank()) {
            nativeHalFormat
        } else {
            "AudioTrack (${halSampleRate} Hz / ${halBitDepth}-bit)"
        }

        // "Platform declares advanced output": a device-level capability, distinct from
        // whichever output route the app happens to have opened right now.
        val platformAdvancedOutput = packageManager.hasSystemFeature(
                PackageManager.FEATURE_AUDIO_LOW_LATENCY
        ) || packageManager.hasSystemFeature("android.hardware.audio.pro")

        // USB rate tiers: merge the native UAC descriptor list (UAC1 alt-settings / ranges)
        // with the Android USB device profile so UAC2 clock-managed DACs still report rates.
        val usbSupportedSampleRates = if (isDirectUsbPath) {
            val nativeRates = UsbDacDriver.getInstance(this).getSupportedSampleRates().toList()
            val deviceRates = outputDevice?.sampleRates?.toList().orEmpty()
            (nativeRates + deviceRates).filter { it > 0 }.distinct().sorted()
        } else {
            emptyList()
        }

        val mediaId = currentPlayer.currentMediaItem?.mediaId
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
                outputSampleRate = outputSampleRate,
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
                deviceSampleRate = deviceSampleRate,
                outputDeviceType = outputDeviceType,
                isLossless = isLossless,
                isAlac = isAlac,
                containerBitDepth = containerBitDepth,
                halSampleRate = halSampleRate,
                halBitDepth = halBitDepth,
                halFormat = halFormat,
                platformAdvancedOutput = platformAdvancedOutput,
                usbSupportedSampleRates = usbSupportedSampleRates
        )

        // Score the pipeline and attach the result to the snapshot so every observer
        // (the dialog in particular) receives the numbers together with the raw state.
        val scores = PipelineScorer.score(snapshot, PipelineScorePreferences.capture())
        val scoredSnapshot = snapshot.copy(
                fidelityScore = scores.fidelity,
                dspScore = scores.dsp
        )

        AudioPipelineManager.updateSnapshot(scoredSnapshot)
        Log.v(TAG, "Pipeline snapshot updated: $trackFormat @ ${sampleRateHz}Hz via $decoderLabel → $deviceName " +
                "[fidelity=${scores.fidelity.total}, dsp=${scores.dsp.total}]")
        Log.d(TAG, "Score detail: decoder='$decoderLabel' sourceRate=$sampleRateHz dspRate=$dspSampleRateHz " +
                "outRate=$outputSampleRate deviceRate=$deviceSampleRate halRate=$halSampleRate " +
                "containerDepth=$containerBitDepth pipelineDepth=$deviceBitDepthIn deviceOutDepth=$deviceBitDepthOut " +
                "halDepth=$halBitDepth deviceType=$outputDeviceType mode=$audioOutputMode " +
                "platformAdvanced=$platformAdvancedOutput hires=${AudioPreferences.isHiresOutputEnabled()} " +
                "usbRates=$usbSupportedSampleRates " +
                "| fidelity=${scores.fidelity.items} | dsp=${scores.dsp.items}")
    }

    /**
     * Classifies an [AudioDeviceInfo] into the small set of output classes the pipeline
     * scorer distinguishes. USB accessories are treated as USB, wired headsets/headphones
     * as HEADSET, Bluetooth A2DP/SCO as BLUETOOTH, and built-in transducers as SPEAKER.
     */
    private fun classifyOutputDevice(device: AudioDeviceInfo?): String = when (device?.type) {
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB"
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "HEADSET"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "BLUETOOTH"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "SPEAKER"
        else -> "UNKNOWN"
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
        mimeType.contains("aifc") -> "AIFC"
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
     *
     * Note: `ENCODING_PCM_FLOAT` is deliberately not treated as 32-bit capability here.
     * Android exposes float output on almost every device, including 16-bit hardware where
     * AudioFlinger converts; counting it as 32-bit would hide truncation in the system mixer.
     */
    private fun getDeviceBitDepth(device: AudioDeviceInfo?, fallback: Int): Int {
        device ?: return fallback
        val encodings = device.encodings
        if (encodings.isEmpty()) return fallback
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                    && encodings.contains(AudioFormat.ENCODING_PCM_32BIT) -> 32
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
        device ?: return 0
        val rates = device.sampleRates
        if (rates.isEmpty()) return 0
        return rates.filter { it <= sourceSampleRate }.maxOrNull()
            ?: rates.minOrNull()
            ?: 0
    }

    private fun startPeriodicStateSaving() {
        if (periodicStateSaveJob?.isActive == true) return

        periodicStateSaveJob = serviceScope.launch {
            while (isActive) {
                delay(10000.milliseconds) // Save every 10 seconds
                savePlaybackStateToDatabase()
            }
        }

        serviceScope.launch {
            while (isActive) {
                delay(30000.milliseconds) // Flush duration every 30 seconds
                withContext(Dispatchers.Main) {
                    flushSessionDurationAndCheckThreshold(false)
                }
            }
        }

        Log.d(TAG, "Started periodic state saving")
    }

    private fun stopPeriodicStateSaving() {
        periodicStateSaveJob?.cancel()
        periodicStateSaveJob = null
        Log.d(TAG, "Stopped periodic state saving")
    }

    private inner class LibraryCallback : MediaLibrarySession.Callback {

        private val toggleRepeatCommand = SessionCommand(COMMAND_TOGGLE_REPEAT, Bundle.EMPTY)
        private val toggleFavoriteCommand = SessionCommand(COMMAND_TOGGLE_FAVORITE, Bundle.EMPTY)

        /**
         * Advertise the custom repeat and favorite commands so the system notification controller can use them.
         */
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

        /**
         * Handle the repeat toggle and favorite toggle commands sent from the notification buttons.
         */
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
                applyRepeatMode(next)
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }

            if (customCommand.customAction == COMMAND_TOGGLE_FAVORITE) {
                val currentSong = MediaPlaybackManager.getCurrentSong()
                if (currentSong != null) {
                    val newFavoriteState = !currentSong.isFavorite
                    serviceScope.launch(Dispatchers.IO) {
                        audioRepository.setFavorite(currentSong.id, newFavoriteState)
                        // Update the in-memory Audio object so the button reflects the new state
                        // without waiting for the next database read to come through.
                        currentSong.isFavorite = newFavoriteState
                        val repeatMode = PlayerPreferences.getRepeatMode()
                        serviceScope.launch(Dispatchers.Main) {
                            // Notify the active player fragment so its favorite button updates too.
                            MediaPlaybackManager.notifyCurrentSongUpdated()
                            mediaSession?.setCustomLayout(
                                    listOf(
                                            buildRepeatCommandButton(repeatMode),
                                            buildFavoriteCommandButton(newFavoriteState)
                                    )
                            )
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
                params: LibraryParams?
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

        /**
         * Allow clients to browse content (essential for "Play Music" generally)
         */
        override fun onGetChildren(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                parentId: String,
                page: Int,
                pageSize: Int,
                params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = serviceScope.future {
            Log.d(TAG, "onGetChildren called for parentId: $parentId, page: $page, pageSize: $pageSize")

            when (parentId) {
                "root" -> {
                    // Use the cached list that Room keeps fresh via a Flow — no blocking DB call
                    // needed here, and no risk of an outdated list after a library rescan.
                    val songs = cachedSongList.ifEmpty {
                        // Cache hasn't populated yet on the very first call — fetch once as fallback.
                        audioRepository.getAllAudioList()
                    }

                    // Convert Audio models to MediaItems
                    val mediaItems = songs.map { audio ->
                        MediaItem.Builder()
                            .setMediaId(audio.id.toString())
                            .setUri(audio.uri)
                            .setMediaMetadata(
                                    MediaMetadata.Builder()
                                        .setTitle(audio.getProperTitle())
                                        .setArtist(audio.getProperArtists())
                                        .setAlbumTitle(audio.getProperAlbum())
                                        .setIsBrowsable(false) // Songs are leaves, not folders
                                        .setIsPlayable(true)
                                        .build()
                            )
                            .build()
                    }

                    // Handle pagination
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
                    // Unknown parent ID
                    Log.w(TAG, "Unknown parent ID: $parentId")
                    LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
                }
            }
        }

        /**
         * Handle "Play [Song Name]" commands from Assistant (Search Intent)
         */
        override fun onAddMediaItems(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo,
                mediaItems: MutableList<MediaItem>
        ): ListenableFuture<MutableList<MediaItem>> = serviceScope.future {
            Log.d(TAG, "onAddMediaItems called with ${mediaItems.size} items")

            val updatedMediaItems = mediaItems.mapNotNull { mediaItem ->
                // If the mediaItem comes from a search query, it often lacks a URI
                if (mediaItem.requestMetadata.searchQuery != null) {
                    val query = mediaItem.requestMetadata.searchQuery!!
                    Log.d(TAG, "Assistant requested search for: $query")

                    // Search for the song in the AudioRepository
                    // Try title search first, then artist search
                    val titleResults = audioRepository.searchByTitle(query)
                    val artistResults = audioRepository.searchByArtist(query)
                    val audio = titleResults.firstOrNull() ?: artistResults.firstOrNull()

                    if (audio != null) {
                        Log.d(TAG, "Found audio: ${audio.title} by ${audio.artist}")
                        // Return the fully populated MediaItem with URI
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
                    // Already has a URI, return as-is
                    mediaItem
                } else {
                    // Try to resolve by media ID
                    val mediaId = mediaItem.mediaId
                    if (mediaId.isNotEmpty()) {
                        val audioId = mediaId.toLongOrNull()
                        if (audioId != null) {
                            // Get audio by ID from database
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

        /**
         * Restores the last-known playback queue and position when the system starts this
         * service without an active player state — e.g. a media button event (Bluetooth
         * play/pause, headset button, or a resumption request from the system/Android Auto)
         * arriving while the app process is dead.
         *
         * Without this override, [Context.startForegroundService] is invoked by
         * [androidx.media3.session.MediaButtonReceiver] but the player never receives any
         * media items to play. Since nothing ever starts playing, [MediaSessionService]
         * never promotes the service to the foreground via [Service.startForeground], and
         * the framework kills the app with a
         * `ForegroundServiceDidNotStartInTimeException` a few seconds later.
         *
         * By returning the previously saved queue here, media3 automatically sets it on the
         * player and calls play(), which lets the service post its notification and call
         * startForeground() in time.
         */
        @Suppress("OVERRIDE_DEPRECATION")
        override fun onPlaybackResumption(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = serviceScope.future {
            Log.d(TAG, "onPlaybackResumption requested by: ${controller.packageName}")

            val db = AudioDatabase.getInstance(applicationContext)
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

            // Keep MediaPlaybackManager's in-memory state in sync so the widget, notification
            // favorite/repeat buttons, and stat recording all reflect the resumed queue —
            // mediaController is null at this point so this call only updates local state.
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

            Log.d(
                    TAG, "onPlaybackResumption: restoring ${mediaItems.size} items, " +
                    "startIndex=$savedIndex, startPositionMs=$savedPositionMs"
            )

            MediaSession.MediaItemsWithStartPosition(mediaItems, savedIndex, savedPositionMs)
        }
    }

    companion object {
        private const val TAG = "FelicityPlayerService"
        private const val REPLAY_GAIN_CACHE_LIMIT = 512
        private const val GAP_DURATION_MS = 800L // Duration of silence gap when gapless playback is disabled

        /**
         * Fraction of a song's duration that must have elapsed before a transition is NOT
         * counted as a skip. Songs navigated away from before this threshold increment
         * the skip counter in the song statistics database.
         */
        private const val SKIP_THRESHOLD = 0.30

        /**
         * Fraction of a song's duration that must have elapsed to be considered "near the end"
         * for the purpose of counting a replay when the user seeks back to the beginning.
         */
        private const val REPLAY_END_THRESHOLD = 0.85

        /**
         * Fraction of a song's duration that is considered the "beginning" for the purpose
         * of counting a replay when the user seeks back from near the end.
         */
        private const val REPLAY_START_THRESHOLD = 0.15

        /**
         * Debounce duration for rapid-fire speed and pitch adjustments.
         */
        private const val RAPID_SUCCESSION_DEBOUNCE_DURATION = 400L

        /**
         * Cooldown window in milliseconds that coalesces rapid-fire [buildAndPushSnapshot]
         * calls during a song transition. Up to 6 callbacks (decoder init, format change,
         * item transition, state ready, playing changed, snapshot pulse) can fire within
         * ~200ms of each other. This debounce ensures only the last call in a burst
         * produces a snapshot, reducing duplicate pipeline updates from 6 to 1.
         */
        private const val SNAPSHOT_DEBOUNCE_MS = 200L

        /** Custom session command sent when the user taps the repeat button in the notification. */
        const val COMMAND_TOGGLE_REPEAT = "app.simple.felicity.TOGGLE_REPEAT"

        /** Custom session command sent when the user taps the favorite button in the notification. */
        const val COMMAND_TOGGLE_FAVORITE = "app.simple.felicity.TOGGLE_FAVORITE"
    }
}