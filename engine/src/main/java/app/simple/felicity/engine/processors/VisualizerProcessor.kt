package app.simple.felicity.engine.processors

import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import android.view.View
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import app.simple.felicity.engine.processors.VisualizerProcessor.Companion.MAX_QUEUED_NS
import app.simple.felicity.preferences.AudioPreferences
import java.lang.ref.WeakReference
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.pow

/**
 * An [AudioProcessor] that uses a PFFFT-backed native FFT to compute 40 logarithmically-spaced
 * frequency band magnitudes and delivers them via a lock-free twin-buffer mechanism.
 *
 * On each full [fftSize]-sample window the processor calls [nativeProcessInto], which
 * applies a Hann window, executes the PFFFT real-forward transform, and queues the
 * per-band magnitudes. A Choreographer callback on the main thread replays the queued
 * frames at real-time pace into the current back buffer of [DirectOutput], toggles the
 * [AtomicBoolean] to promote it to front, and invalidates the registered view. The audio
 * thread allocates nothing on this path, and bursty sinks (e.g. AudioTrack, which is fed
 * well ahead of playback) still yield a steady visual update rate.
 *
 * A legacy [VisualizerListener] interface is retained for backward-compatibility; it is
 * only invoked when no [DirectOutput] is connected (i.e., [setDirectOutput] has not been
 * called). In that case one [FloatArray] is allocated per FFT window to preserve the
 * existing listener contract.
 *
 * Output-latency compensation for the visualizer:
 *   Each mono downmix sample is written into a circular pre-delay ring buffer
 *   ([vizDelayBuf]) before it is accumulated in [sampleBuffer]. The read cursor lags the
 *   write cursor by [outputLatencySamples], a value derived from the hardware audio output
 *   latency set via [setOutputLatency]. This ensures that each FFT frame fed to
 *   [nativeProcessInto] corresponds to the audio the listener is actually hearing at that
 *   instant, eliminating the visible-before-audible artifact on sharp transients such as
 *   kick-drum bass impacts that would otherwise appear when the hardware buffer is large
 *   (e.g., Bluetooth A2DP at 175 ms).
 *
 * @author Hamza417
 */
@OptIn(UnstableApi::class)
class VisualizerProcessor : BaseAudioProcessor() {

    // Listener interface (legacy path)

    /** Callback interface used by the legacy flow-based path when no direct output is set. */
    interface VisualizerListener {
        /** Called from the audio thread with [BAND_COUNT] raw FFT-derived band magnitudes. */
        fun onSpectrumDataCaptured(bands: FloatArray)
    }

    private var listener: VisualizerListener? = null

    // Band & FFT configuration

    val bandCount: Int = BAND_COUNT

    @Volatile
    private var fftSize = 1024 // Default safe value, updated later via SharedPreferences if needed

    init {
        // Only attempt to read from SharedPreferences if it's already initialized.
        // During a cold boot from a widget broadcast, the AudioProcessorManager is instantiated
        // before the Application/Service has a chance to initialize SharedPreferences.
        try {
            fftSize = AudioPreferences.getFftResolution()
        } catch (_: NullPointerException) {
            // SharedPreferences not initialized yet, use default safe value.
        }
    }

    /** Circular buffer that accumulates mono PCM samples before each FFT window. */
    private var sampleBuffer = FloatArray(fftSize)
    private var bufferIndex = 0

    /** Logarithmically-spaced bin boundaries: `bandEdges[k]..bandEdges[k+1]` is the range for band k. */
    private val bandEdges = IntArray(BAND_COUNT + 1)

    /**
     * Capacity of the pre-delay ring buffer in samples (power of two).
     * At 48 kHz this covers approximately 5.4 seconds, comfortably exceeding
     * the worst-case Bluetooth A2DP output latency on any shipping Android device.
     */
    private val kDelayBufSize = 262144

    /** Bitmask equivalent to (kDelayBufSize - 1) for fast power-of-two modulo. */
    private val kDelayBufMask = kDelayBufSize - 1

    /**
     * Circular pre-delay ring buffer used for output-latency compensation.
     * Mono-downmixed samples are written at [vizDelayWritePos] and read back from a
     * position [outputLatencySamples] frames behind the write cursor before being fed
     * into [sampleBuffer]. Initialized to zeros so the first [outputLatencySamples]
     * samples fed to the FFT are silence, correctly representing the hardware latency
     * ramp-up at playback start.
     */
    private val vizDelayBuf = FloatArray(kDelayBufSize)

    /** Current write position within [vizDelayBuf], always in [0, kDelayBufSize). */
    private var vizDelayWritePos = 0

    /**
     * Number of samples by which the FFT accumulator input is delayed.
     * Derived from [outputLatencyMs] and [currentSampleRate].
     * 0 = no delay (default, disables the pre-delay path entirely).
     */
    @Volatile
    private var outputLatencySamples = 0

    /**
     * Cached output latency in milliseconds supplied by the service layer.
     * Stored so that [onConfigure] can recompute [outputLatencySamples] correctly
     * when the sample rate changes without requiring a redundant [setOutputLatency] call.
     */
    @Volatile
    private var outputLatencyMs = 0

    /** Most recently configured sample rate; used to convert milliseconds to sample counts. */
    private var currentSampleRate = DEFAULT_SAMPLE_RATE

    /**
     * When true, PFFFT computes peak magnitude plus a treble boost for visual impact.
     * When false, pure per-band RMS is computed for accurate frequency analysis.
     */
    @Volatile
    var isVisualizerOptimized: Boolean = true

    /** Switches between visualizer-optimized (true) and scientific RMS (false) mode. */
    fun setOptimizedMode(optimized: Boolean) {
        isVisualizerOptimized = optimized
    }

    // Native context

    /** Opaque pointer to the native `FFTContext`; 0 if the context was not created or was destroyed. */
    private var nativeHandle: Long = 0L

    // Raw PCM window tap

    /**
     * Optional callback invoked on the audio thread with the raw mono PCM window
     * immediately before each FFT pass.
     *
     * The [FloatArray] passed to [onPcmWindow] is the internal [sampleBuffer] — it
     * must NOT be retained past the call.  The callee should copy the data (or pass
     * it synchronously to a native buffer) before returning.
     */
    fun interface PcmWindowCallback {
        /**
         * @param samples Raw mono PCM samples for one FFT window.
         * @param count   Number of valid samples; always equal to [FFT_SIZE].
         */
        fun onPcmWindow(samples: FloatArray, count: Int)
    }

    @Volatile
    private var pcmWindowCallback: PcmWindowCallback? = null

    /**
     * When true, [queueInput] passes audio through without feeding the FFT accumulator.
     * This is set by [FelicityAudioSink] whenever AAudio or USB DAC is the active output,
     * because in that case [feedFloat] is used instead — feeding the FFT directly from the
     * fully-processed hardware-bound float samples so the visualizer always reflects what
     * the listener actually hears rather than the raw unprocessed delegate-chain audio.
     */
    @Volatile
    var isBypassedForDirectOutput: Boolean = false

    /**
     * Registers a [PcmWindowCallback] that receives each raw mono PCM window before
     * the FFT pass.  Pass null to unregister.
     *
     * Thread-safe: the assignment is guarded by [@Volatile] so the audio thread
     * always observes the latest value.
     *
     * @param callback Callback to receive PCM windows, or null to remove.
     */
    fun setPcmWindowCallback(callback: PcmWindowCallback?) {
        pcmWindowCallback = callback
    }

    // Direct twin-buffer output

    /**
     * Immutable snapshot of the direct-output connection.
     *
     * Stored as a single [Volatile] reference so the audio thread always sees a
     * fully constructed object — never a partially initialized one.
     */
    private class DirectOutput(
            val bufA: FloatArray,
            val bufB: FloatArray,
            val isAFront: AtomicBoolean,
            val view: WeakReference<View>
    )

    @Volatile
    private var directOutput: DirectOutput? = null

    // Frame pacing

    /**
     * Sinks hand audio over in uneven bursts (the AudioTrack path in particular, because
     * ExoPlayer writes several decoded chunks ahead of playback). Publishing every FFT frame
     * the moment it is computed means a burst of N frames collapses into a single visible
     * update. Frames are therefore queued here and replayed at real-time pace from the
     * main thread on each display frame, so the view always receives a steady stream.
     */
    private val frameRing = Array(FRAME_RING_CAPACITY) { FloatArray(BAND_COUNT) }
    private val frameDurationsNs = LongArray(FRAME_RING_CAPACITY)
    private val frameLock = Any()
    private var frameHead = 0
    private var frameCount = 0
    private var queuedNs = 0L

    /** Producer-owned scratch so the FFT never runs while [frameLock] is held. */
    private val scratchBands = FloatArray(BAND_COUNT)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val tickScheduled = AtomicBoolean(false)

    @Volatile
    private var isPlaybackPaused = false

    /** Main-thread only: time credit (ns) available to release queued frames. */
    private var paceBudgetNs = 0L
    private var lastTickNs = 0L

    private val startTick = Runnable {
        lastTickNs = 0L
        paceBudgetNs = 0L
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    private val frameCallback = Choreographer.FrameCallback { frameTimeNanos -> onVsync(frameTimeNanos) }

    // Lifecycle

    init {
        computeBandEdges(DEFAULT_SAMPLE_RATE)
        nativeHandle = nativeCreate(fftSize)
        if (nativeHandle != 0L) {
            nativeSetBandEdges(nativeHandle, bandEdges, BAND_COUNT)
        }
    }

    @Volatile
    private var pendingFftSize = -1

    /**
     * Dynamically updates the FFT resolution and re-allocates internal buffers.
     * Requests an update which will be processed safely on the audio thread.
     */
    fun updateFftResolution(newFftSize: Int) {
        if (fftSize == newFftSize) return
        pendingFftSize = newFftSize
    }

    private fun checkPendingFftSize() {
        val newSize = pendingFftSize
        if (newSize != -1) {
            pendingFftSize = -1

            val oldHandle = nativeHandle
            nativeHandle = 0L

            fftSize = newSize
            sampleBuffer = FloatArray(fftSize)
            bufferIndex = 0

            computeBandEdges(currentSampleRate)

            if (oldHandle != 0L) {
                nativeDestroy(oldHandle)
            }

            val newHandle = nativeCreate(fftSize)
            if (newHandle != 0L) {
                nativeSetBandEdges(newHandle, bandEdges, BAND_COUNT)
            }
            nativeHandle = newHandle
        }
    }

    // Public API

    /**
     * Registers a [VisualizerListener] for the legacy non-direct output path.
     * Ignored while a direct output is connected.
     *
     * @param listener Listener to receive band magnitudes, or null to unregister.
     */
    fun setListener(listener: VisualizerListener?) {
        this.listener = listener
    }

    /**
     * Establishes a lock-free direct connection between this processor and the visualizer view.
     *
     * After this call, [processAndEmit] writes FFT band magnitudes straight into the back
     * buffer (determined by [isAFront]), atomically flips [isAFront], and calls
     * [View.postInvalidate] on [view] — bypassing coroutines, SharedFlow, and any other
     * intermediate dispatch entirely.
     *
     * Must be called from the main thread. Safe to call again with a new view reference
     * (e.g., after a fragment recreation) — the previous connection is atomically replaced.
     *
     * @param bufA     Pre-allocated [FloatArray] of size [BAND_COUNT] for the A buffer.
     * @param bufB     Pre-allocated [FloatArray] of size [BAND_COUNT] for the B buffer.
     * @param isAFront [AtomicBoolean] tracking which buffer is currently the front.
     * @param view     Visualizer [View] to be invalidated after each write.
     */
    fun setDirectOutput(
            bufA: FloatArray,
            bufB: FloatArray,
            isAFront: AtomicBoolean,
            view: View
    ) {
        clearPendingFrames()
        directOutput = DirectOutput(bufA, bufB, isAFront, WeakReference(view))
    }

    /**
     * Removes the direct output connection.
     *
     * Should be called in [android.view.View.onDetachedFromWindow] or the host
     * fragment's [androidx.fragment.app.Fragment.onDestroyView] to prevent the audio
     * thread from holding a stale view reference.
     */
    fun clearDirectOutput() {
        directOutput = null
        clearPendingFrames()
    }

    /**
     * Discards all queued-but-not-yet-displayed frames. Call on seeks and pipeline flushes
     * so stale spectrum data from before the discontinuity is never replayed.
     */
    fun clearPendingFrames() {
        synchronized(frameLock) {
            frameHead = 0
            frameCount = 0
            queuedNs = 0L
        }
    }

    /**
     * Freezes or resumes the replay of queued frames. While paused the display holds the
     * last frame and the queue keeps its content, so the spectrum stays aligned with the
     * audio that is still sitting in the sink's buffer when playback resumes.
     */
    fun setPlaybackPaused(paused: Boolean) {
        isPlaybackPaused = paused
        if (!paused) scheduleTick()
    }

    /**
     * Updates the hardware output latency used to pre-delay the FFT accumulator input.
     *
     * When a non-zero value is provided, each mono downmix sample is written into the
     * pre-delay ring buffer and read back [outputLatencySamples] frames later, so the FFT
     * frame that triggers a UI redraw corresponds to the audio the listener is actually
     * hearing rather than the audio just written to the hardware queue. This eliminates the
     * visible-before-audible artifact on sharp transients such as kick-drum bass impacts.
     *
     * Obtain the latency from [android.media.AudioTrack.getTimestamp] or
     * [android.media.AudioManager.getOutputLatency] and call this method again whenever
     * the audio route changes (e.g., Bluetooth connect/disconnect, speaker/headphone switch).
     *
     * Passing 0 disables the compensation and restores immediate visualizer response.
     *
     * @param latencyMs Total audio output latency in milliseconds (>= 0). 0 = disable pre-delay.
     */
    fun setOutputLatency(latencyMs: Int) {
        outputLatencyMs = latencyMs.coerceAtLeast(0)
        outputLatencySamples = computeDelaySamples(outputLatencyMs, currentSampleRate)
    }

    /**
     * Converts a latency in milliseconds to a sample count at [sampleRate], clamped so the
     * read cursor can never overtake the write cursor accounting for the FFT window size:
     *   maxDelay = kDelayBufSize - FFT_SIZE - 1
     *
     * @param ms         Latency in milliseconds.
     * @param sampleRate Sample rate in Hz.
     * @return Sample count in [0, kDelayBufSize - FFT_SIZE - 1].
     */
    private fun computeDelaySamples(ms: Int, sampleRate: Int): Int {
        if (ms <= 0) return 0
        val samples = (ms.toLong() * sampleRate / 1000L).toInt()
        val maxDelay = kDelayBufSize - fftSize - 1
        return samples.coerceAtMost(maxDelay).coerceAtLeast(0)
    }

    // AudioProcessor overrides

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        return if (inputAudioFormat.encoding == C.ENCODING_PCM_16BIT ||
                inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        ) {
            currentSampleRate = inputAudioFormat.sampleRate
            computeBandEdges(inputAudioFormat.sampleRate)

            /**
             * Recompute the sample-count equivalent of the stored millisecond latency
             * whenever the sample rate changes. The millisecond value stays the same;
             * only the sample count differs between, e.g., 44100 Hz and 48000 Hz sessions.
             */
            outputLatencySamples = computeDelaySamples(outputLatencyMs, inputAudioFormat.sampleRate)

            if (nativeHandle == 0L) {
                nativeHandle = nativeCreate(fftSize)
            }
            if (nativeHandle != 0L) {
                nativeSetBandEdges(nativeHandle, bandEdges, BAND_COUNT)
            }
            inputAudioFormat
        } else {
            AudioProcessor.AudioFormat.NOT_SET
        }
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        checkPendingFftSize()
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return

        if (isBypassedForDirectOutput) {
            /**
             * The FFT is being fed by [feedFloat] on this frame, so we just pass the
             * bytes straight through without touching the sample accumulator.
             * Skipping the accumulation here prevents a double-feed that would corrupt
             * the FFT window timing and produce garbage band magnitudes.
             */
            val outputBuffer = replaceOutputBuffer(remaining)
            outputBuffer.put(inputBuffer)
            outputBuffer.flip()
            return
        }

        val outputBuffer = replaceOutputBuffer(remaining)
        inputBuffer.mark()

        val encoding = inputAudioFormat.encoding
        val frameSize = if (encoding == C.ENCODING_PCM_16BIT) 4 else 8

        while (inputBuffer.remaining() >= frameSize) {
            val leftSample: Float
            val rightSample: Float

            if (encoding == C.ENCODING_PCM_16BIT) {
                leftSample = inputBuffer.short.toFloat() / 32768f
                rightSample = inputBuffer.short.toFloat() / 32768f
            } else {
                leftSample = inputBuffer.float
                rightSample = inputBuffer.float
            }

            /**
             * Mono downmix of the current stereo frame. This value is either fed directly
             * into [sampleBuffer] (when no latency compensation is active) or written into
             * the pre-delay ring buffer and read back [outputLatencySamples] frames later,
             * aligning the FFT frame with the audio the listener is actually hearing.
             */
            val mono = (leftSample + rightSample) / 2f
            val delaySamples = outputLatencySamples

            /**
             * The ring is written unconditionally so the history is always valid when the
             * user raises the latency offset from zero while a track is playing.
             */
            vizDelayBuf[vizDelayWritePos] = mono
            val delayedMono = if (delaySamples > 0) {
                vizDelayBuf[(vizDelayWritePos - delaySamples + kDelayBufSize) and kDelayBufMask]
            } else {
                mono
            }
            vizDelayWritePos = (vizDelayWritePos + 1) and kDelayBufMask

            // Downmix stereo to mono for accurate frequency analysis.
            sampleBuffer[bufferIndex] = delayedMono
            bufferIndex++

            if (bufferIndex >= fftSize) {
                // Deliver raw mono PCM to any registered tap (e.g., the milkdrop renderer)
                // before the FFT pass consumes it.
                pcmWindowCallback?.onPcmWindow(sampleBuffer, fftSize)
                processAndEmit()
                bufferIndex = 0
            }
        }

        inputBuffer.reset()
        outputBuffer.put(inputBuffer)
        outputBuffer.flip()
    }

    /**
     * Feeds interleaved float PCM samples directly into the FFT accumulator, bypassing
     * the ByteBuffer chain. This is the path used when AAudio or USB DAC is the active
     * output — we get the fully-processed, hardware-bound float data straight from
     * [FelicityAudioSink.handleBuffer] rather than reading from the muted delegate chain.
     *
     * The samples are expected in the same interleaved layout as the hardware output:
     * L0 R0 L1 R1 … for stereo, or M0 M1 … for mono. Each frame is downmixed to mono
     * and fed through the same pre-delay ring buffer and FFT window logic used by
     * [queueInput], so output-latency compensation still works correctly.
     *
     * @param samples      Interleaved float samples from the hardware-bound buffer.
     * @param sampleCount  Total number of float values (frames × channelCount).
     * @param channelCount Number of audio channels per frame (1 = mono, 2 = stereo, etc.).
     */
    fun feedFloat(samples: FloatArray, sampleCount: Int, channelCount: Int) {
        checkPendingFftSize()

        if (nativeHandle == 0L || sampleCount == 0 || channelCount == 0) return
        val frameCount = sampleCount / channelCount

        for (i in 0 until frameCount) {
            val mono = when (channelCount) {
                1 -> samples[i]
                2 -> (samples[i * 2] + samples[i * 2 + 1]) * 0.5f
                else -> {
                    var sum = 0f
                    for (c in 0 until channelCount) sum += samples[i * channelCount + c]
                    sum / channelCount
                }
            }

            val delaySamples = outputLatencySamples

            vizDelayBuf[vizDelayWritePos] = mono
            val delayedMono = if (delaySamples > 0) {
                vizDelayBuf[(vizDelayWritePos - delaySamples + kDelayBufSize) and kDelayBufMask]
            } else {
                mono
            }
            vizDelayWritePos = (vizDelayWritePos + 1) and kDelayBufMask

            sampleBuffer[bufferIndex] = delayedMono
            bufferIndex++

            if (bufferIndex >= fftSize) {
                pcmWindowCallback?.onPcmWindow(sampleBuffer, fftSize)
                processAndEmit()
                bufferIndex = 0
            }
        }
    }

    override fun onReset() {

        /**
         * Clear the pre-delay ring buffer and reset the write cursor so stale samples from
         * the previous playback session cannot bleed into the next session's visualizer
         * timeline. [outputLatencyMs] is intentionally preserved so the correct delay is
         * immediately re-applied when [onConfigure] fires next.
         */
        vizDelayBuf.fill(0f)
        vizDelayWritePos = 0

        if (nativeHandle != 0L) {
            nativeDestroy(nativeHandle)
            nativeHandle = 0L
        }
    }

    // Core FFT dispatch

    /**
     * Executes one FFT window and routes the result to either the direct twin-buffer
     * output or the legacy listener, depending on which is connected.
     *
     * Direct path (zero allocations on audio thread):
     *  1. Call [nativeProcessInto] into [scratchBands].
     *  2. Append the frame to the pacing queue and make sure the vsync consumer is running.
     *  3. [onVsync] later releases frames at real-time pace into the view's back buffer,
     *     flips [DirectOutput.isAFront] and invalidates the view.
     *
     * Legacy path (one [FloatArray] allocation per window):
     *  - Compute magnitudes into a fresh array and deliver via [VisualizerListener].
     */
    private fun processAndEmit() {
        if (nativeHandle == 0L) return

        if (directOutput != null) {
            nativeProcessInto(nativeHandle, sampleBuffer, scratchBands, isVisualizerOptimized)
            enqueueFrame()
            scheduleTick()
        } else {
            val l = listener ?: return
            // Legacy path: allocate one array per window (listener may hold the ref async).
            val bands = FloatArray(BAND_COUNT)
            nativeProcessInto(nativeHandle, sampleBuffer, bands, isVisualizerOptimized)
            l.onSpectrumDataCaptured(bands)
        }
    }

    /** Appends [scratchBands] to the pacing queue, evicting the oldest frames when full or too far ahead. */
    private fun enqueueFrame() {
        val durationNs = fftSize * 1_000_000_000L / currentSampleRate.coerceAtLeast(1)
        synchronized(frameLock) {
            while (frameCount > 0 &&
                    (frameCount >= FRAME_RING_CAPACITY || queuedNs + durationNs > MAX_QUEUED_NS)) {
                queuedNs -= frameDurationsNs[frameHead]
                frameHead = (frameHead + 1) % FRAME_RING_CAPACITY
                frameCount--
            }
            val slot = (frameHead + frameCount) % FRAME_RING_CAPACITY
            scratchBands.copyInto(frameRing[slot])
            frameDurationsNs[slot] = durationNs
            frameCount++
            queuedNs += durationNs
        }
    }

    private fun scheduleTick() {
        if (tickScheduled.compareAndSet(false, true)) {
            mainHandler.post(startTick)
        }
    }

    private fun hasPendingFrames(): Boolean = synchronized(frameLock) { frameCount > 0 }

    /**
     * Runs on the main thread once per display frame while frames are queued. Releases as many
     * queued frames as the elapsed real time covers and publishes only the newest of them,
     * so the view receives a steady update stream regardless of how bursty the audio feed is.
     */
    private fun onVsync(frameTimeNanos: Long) {
        val out = directOutput
        if (out == null) {
            tickScheduled.set(false)
            return
        }

        val dt = if (lastTickNs == 0L) 0L else (frameTimeNanos - lastTickNs).coerceIn(0L, MAX_TICK_DELTA_NS)
        lastTickNs = frameTimeNanos

        var latest = -1
        if (!isPlaybackPaused) {
            paceBudgetNs += dt
            synchronized(frameLock) {
                while (frameCount > 0 && paceBudgetNs >= 0) {
                    latest = frameHead
                    paceBudgetNs -= frameDurationsNs[frameHead]
                    queuedNs -= frameDurationsNs[frameHead]
                    frameHead = (frameHead + 1) % FRAME_RING_CAPACITY
                    frameCount--
                }
                if (latest >= 0) {
                    val back = if (out.isAFront.get()) out.bufB else out.bufA
                    frameRing[latest].copyInto(back)
                    out.isAFront.set(!out.isAFront.get())
                }
                if (frameCount == 0 && paceBudgetNs > 0) paceBudgetNs = 0L
            }
            if (latest >= 0) out.view.get()?.invalidate()
        }

        if (!isPlaybackPaused && hasPendingFrames()) {
            Choreographer.getInstance().postFrameCallback(frameCallback)
        } else {
            tickScheduled.set(false)
            // A frame may have been queued between the check above and clearing the flag.
            if (!isPlaybackPaused && hasPendingFrames()) scheduleTick()
        }
    }

    // Band-edge computation

    /**
     * Computes logarithmically-spaced bin boundaries for [BAND_COUNT] bands spanning
     * 20 Hz to min(20 kHz, Nyquist) at the given [sampleRate].
     *
     * Results are stored in [bandEdges] (length [BAND_COUNT] + 1) with strict
     * monotonicity enforced so every band covers at least one FFT bin.
     *
     * @param sampleRate Sample rate in Hz used to derive the Nyquist frequency.
     */
    private fun computeBandEdges(sampleRate: Int) {
        val nyquist = sampleRate / 2.0
        val minFreq = 20.0
        
        /**
         * We intentionally cover the full human hearing range up to 20,000 Hz.
         * In heavily compressed lossy files (e.g. 128kbps MP3s), there is a steep
         * low-pass cutoff around 16kHz. Because of this, the highest visualizer
         * band (which logarithmically spans ~17kHz to 20kHz) will accurately 
         * report zero energy and remain idle. This behavior is expected and desired 
         * as it gives the user an accurate spectrum analysis of the audio data.
         */
        val maxFreq = minOf(20_000.0, nyquist)
        val halfSize = fftSize / 2

        val minBin = (minFreq / nyquist * halfSize).coerceAtLeast(1.0)
        val maxBin = (maxFreq / nyquist * halfSize).coerceAtMost((halfSize - 1).toDouble())
        val ratio = (maxBin / minBin).pow(1.0 / BAND_COUNT)

        for (i in 0..BAND_COUNT) {
            bandEdges[i] = (minBin * ratio.pow(i.toDouble())).toInt().coerceIn(1, halfSize - 1)
        }

        // Enforce strict monotonicity — each band must cover at least one bin.
        for (i in 1..BAND_COUNT) {
            if (bandEdges[i] <= bandEdges[i - 1]) bandEdges[i] = bandEdges[i - 1] + 1
        }
        for (i in 1..BAND_COUNT) {
            bandEdges[i] = bandEdges[i].coerceAtMost(halfSize - 1)
        }
    }

    // Native handle accessor

    /**
     * Returns the opaque native pointer to the underlying [FFTContext].
     *
     * Intended for use by [DspProcessor] only — the DSP engine binds to this context
     * at creation time so that the visualizer spectrum always reflects the post-FX signal.
     * Any caller other than [DspProcessor] must treat the returned value as opaque.
     */
    internal fun getNativeHandle(): Long = nativeHandle

    // JNI declarations

    /**
     * Allocates a PFFFT context for a real FFT of [fftSize] samples, pre-computing the
     * Hann window. Returns an opaque handle (pointer cast to Long), or 0 on failure.
     */
    private external fun nativeCreate(fftSize: Int): Long

    /**
     * Copies [bandCount] + 1 bin boundaries from [bandEdges] into the native context.
     * Must be called once after [nativeCreate] and again on every sample-rate change.
     */
    private external fun nativeSetBandEdges(handle: Long, bandEdges: IntArray, bandCount: Int)

    /**
     * Applies the Hann window to [rawSamples], runs the PFFFT real forward transform,
     * maps bins to frequency bands, and writes the results directly into [bandBuffer]
     * using `GetFloatArrayElements` + `ReleaseFloatArrayElements` with mode 0.
     *
     * Zero heap allocations. Safe to call from the audio thread.
     */
    private external fun nativeProcessInto(
            handle: Long,
            rawSamples: FloatArray,
            bandBuffer: FloatArray,
            isOptimized: Boolean
    )

    /** Frees all native resources associated with [handle]. */
    private external fun nativeDestroy(handle: Long)

    // Companion

    companion object {
        init {
            System.loadLibrary("felicity_audio_engine")
        }

        const val FFT_SIZE = 1024

        /** FFT window size — drop to 1024 if it causes stuttering on older devices. */
        const val FFT_SIZE_HQ = 4096

        /** Number of frequency bands produced per window. */
        const val BAND_COUNT = 40

        private const val DEFAULT_SAMPLE_RATE = 44_100

        /** Slots in the pacing queue; sized so even 256-point windows at 192 kHz fit within [MAX_QUEUED_NS]. */
        private const val FRAME_RING_CAPACITY = 1024

        /** Upper bound on how far ahead of the display the queue may run (covers the largest AudioTrack buffer). */
        private const val MAX_QUEUED_NS = 1_000_000_000L

        /** Clamp for a single vsync gap so a stalled UI doesn't release a huge burst at once. */
        private const val MAX_TICK_DELTA_NS = 100_000_000L
    }
}