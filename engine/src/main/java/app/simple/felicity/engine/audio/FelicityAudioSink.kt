package app.simple.felicity.engine.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.AuxEffectInfo
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import app.simple.felicity.engine.processors.AAudioOutputProcessor
import app.simple.felicity.engine.processors.NativeDspAudioProcessor
import app.simple.felicity.engine.processors.OboeOutputProcessor
import app.simple.felicity.engine.processors.VisualizerProcessor
import app.simple.felicity.engine.usb.UsbDacDriver
import app.simple.felicity.engine.usb.UsbDacManager
import app.simple.felicity.engine.utils.PcmUtils
import app.simple.felicity.preferences.AudioPreferences
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * An [AudioSink] that acts as an exclusive audio router, directing all PCM output
 * to exactly one output path at a time: USB DAC, AAudio, Oboe, or the standard
 * [DefaultAudioSink] / AudioTrack fallback.
 *
 * Unlike the previous splitter-based design, this sink never runs two output paths
 * simultaneously. Whichever path [configure] selects becomes the sole active route
 * until the next [configure] call changes it. The [DefaultAudioSink] is only
 * touched when it is the selected route — it is otherwise idle, so there is no
 * muting bookkeeping and no risk of the AudioTrack silently consuming audio behind
 * the native stream.
 *
 * **Routing priority (exclusive):**
 *   1. USB DAC direct (when [UsbDacManager.isActive] — bypasses Android mixer)
 *   2. AAudio direct-to-HAL (when [AudioPreferences.SINK_AAUDIO])
 *   3. Oboe (when [AudioPreferences.SINK_OBOE])
 *   4. [DefaultAudioSink] / AudioTrack (fallback)
 *
 * **DSP model:** For native routes (AAudio, Oboe, USB) the DSP is applied directly
 * inside [handleBuffer] before writing to the hardware stream, giving the same
 * full-quality signal regardless of which path is active. For the [DefaultAudioSink]
 * path the DSP runs through its AudioProcessor chain as normal.
 *
 * **Position source of truth:** Each route reports its own [getCurrentPositionUs]
 * using the hardware clock directly (AAudio/Oboe timestamps, USB ring-buffer depth)
 * rather than delegating to [DefaultAudioSink]. This is the key correctness fix that
 * allows dropping [DefaultAudioSink] as a clock when native outputs are active.
 *
 * @param defaultSinkProvider Factory that creates the [DefaultAudioSink] on demand.
 *                             It is called lazily the first time [DefaultSinkWrapper]
 *                             needs the sink — so if a native route is always used,
 *                             the [DefaultAudioSink] and its AudioTrack are never
 *                             created at all.
 * @param context             Application context used to query [AudioManager].
 * @param nativeDsp           Shared [NativeDspAudioProcessor] for direct-path processing.
 * @param visualizer          Shared [VisualizerProcessor] for the spectrum display.
 *
 * @author Hamza417
 */
@OptIn(UnstableApi::class)
class FelicityAudioSink(
        private val defaultSinkProvider: () -> DefaultAudioSink,
        private val context: Context,
        private val nativeDsp: NativeDspAudioProcessor,
        private val visualizer: VisualizerProcessor
) : AudioSink {

    // -----------------------------------------------------------------------------------------
    // Internal route interface
    // -----------------------------------------------------------------------------------------

    /**
     * The minimal contract that every output route must fulfill so [FelicityAudioSink]
     * can delegate to it without knowing which hardware is behind it.
     *
     * All implementations are private inner classes so they can freely access the
     * outer class's scratch buffers, format state, and audio processors.
     */
    private interface InternalSink {
        /** True when the underlying hardware stream was opened successfully. */
        val isReady: Boolean

        /** Sets up the route for the given format. Maybe a no-op for native routes. */
        fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?)

        /**
         * Processes and writes one buffer of audio. Returns true when the buffer
         * was fully consumed; false when the caller should retry with the same buffer.
         */
        fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean

        /** Returns the estimated playback position in microseconds. */
        fun getCurrentPositionUs(sourceEnded: Boolean): Long

        // Tells ExoPlayer if the hardware buffer contains audio that hasn't played out yet.
        fun hasPendingData(): Boolean

        /** Starts or resumes the output stream. */
        fun play()

        /** Pauses the output stream without closing it. */
        fun pause()

        /**
         * Discards queued audio and leaves the stream ready for [play] to restart
         * it from a fresh position.
         */
        fun flush()

        /** Stops the stream and frees all hardware resources. */
        fun release()

        /** Applies the given volume level (0.0–1.0) to the output. */
        fun setVolume(volume: Float)

        /**
         * Silences the hardware stream immediately, bypassing whatever backlog of already
         * decoded buffers ExoPlayer's internal thread may still be working through.
         *
         * Why this exists: [pause] normally runs on ExoPlayer's internal playback thread as
         * part of the same serialized queue as [InternalSink.handleBuffer]. If the decoder
         * has queued up several seconds of audio ahead of real time, that queue has to drain
         * before the real [pause] call gets its turn — which is what used to make pause()
         * take seconds to take effect. [FelicityAudioSink] calls this method the instant the
         * app is told to pause (see [FelicityAudioSink.requestImmediatePause]), straight from
         * the app's main thread, so the hardware goes silent right away. The proper [pause]
         * call still runs afterward on the playback thread and does the rest of the
         * bookkeeping (clock, running flags) — this method only needs to stop the sound.
         *
         * Must be safe to call concurrently with an in-flight [handleBuffer] write, since it
         * is invoked from a different thread on purpose. AAudio and Oboe both document their
         * pause/stop requests as safe to call from any thread while a write is in progress.
         */
        fun muteImmediately()
    }

    // -----------------------------------------------------------------------------------------
    // Route implementations
    // -----------------------------------------------------------------------------------------

    /**
     * Wraps [DefaultAudioSink] so it fits the [InternalSink] contract.
     * All calls forward straight through, letting the AudioProcessor chain
     * handle DSP the normal ExoPlayer way.
     */
    private inner class DefaultSinkWrapper : InternalSink {
        override val isReady = true
        override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) = defaultSink.configure(inputFormat, specifiedBufferSize, outputChannels)
        override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int) = defaultSink.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        override fun getCurrentPositionUs(sourceEnded: Boolean): Long = defaultSink.getCurrentPositionUs(sourceEnded)
        override fun hasPendingData(): Boolean = defaultSink.hasPendingData()
        override fun play() = defaultSink.play()
        override fun pause() = defaultSink.pause()
        override fun flush() = defaultSink.flush()
        override fun release() = defaultSink.release()
        override fun setVolume(volume: Float) = defaultSink.setVolume(volume)
        override fun muteImmediately() {
            // DefaultAudioSink already pauses its own AudioTrack synchronously from
            // ExoPlayer's normal pause() call, so there is no separate backlog to bypass here.
        }
    }

    /**
     * Routes audio to the native AAudio stream. The DSP and visualizer are applied
     * inline inside [handleBuffer] so the hardware always receives the fully-processed
     * signal, even though [DefaultAudioSink]'s processor chain is not involved.
     */
    private inner class AaudioNativeSink(
            val stream: AAudioOutputProcessor,
            private val channelCount: Int
    ) : InternalSink {
        override val isReady get() = stream.isReady

        private var isFirstBuffer = true
        private var basePresentationTimeUs = 0L
        private var startSystemTimeUs = 0L
        private var accumulatedPlayedUs = 0L
        private var isClockRunning = false

        /**
         * Set by [muteImmediately] the instant pause is requested from the app's main
         * thread, before the real [pause] call (queued behind any backlog of already
         * decoded buffers) has had a chance to run on the playback thread.
         *
         * Without this flag, [handleBuffer] would see `stream.isRunning == false` (because
         * [muteImmediately] already paused the native stream) while [isPaused] is still
         * `false` (because the real [pause] hasn't run yet), and its auto-start check below
         * would immediately call [stream].start() again for every buffer still in the
         * backlog — undoing the mute and letting audio keep playing until the backlog
         * finally drains. Checking this flag alongside [isPaused] keeps the stream paused
         * and stops accepting further buffers until [play] explicitly resumes it.
         */
        @Volatile
        private var immediateMuteRequested = false

        override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {}

        override fun hasPendingData(): Boolean {
            // If we have started writing data, there is audio pending in the hardware queue
            return !isFirstBuffer
        }

        override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
            // Only auto-start the stream if ExoPlayer is actively playing and no
            // immediate mute is pending. See [immediateMuteRequested] for why the
            // pending-mute check is necessary.
            if (!isPaused && !immediateMuteRequested && !stream.isRunning) {
                stream.start()
                startClock()
            }

            // If paused (or an immediate mute is pending the real pause() call), only
            // accept the very first buffer to establish the base presentation time.
            // Reject everything else so ExoPlayer stops decoding and feeding the void.
            if ((isPaused || immediateMuteRequested) && !isFirstBuffer) {
                return false
            }

            if (isFirstBuffer) {
                basePresentationTimeUs = presentationTimeUs
                isFirstBuffer = false

                // Only start the clock if we are actually playing.
                // If paused, play() will call startClock() later.
                if (!isPaused) {
                    startClock()
                }

                // For UsbNativeSink, adjust the latency calculation line accordingly as per your original code
                val latencyMs = stream.getLatencyMs().coerceAtLeast(10)
                audioSinkListener?.onPositionAdvancing(System.currentTimeMillis() + latencyMs)
            }

            val snapshot = buffer.slice().order(buffer.order())
            val sampleCount = snapshotToFloat(snapshot, currentEncoding)
            if (sampleCount > 0) {
                nativeDsp.processInPlace(floatScratchBuffer, sampleCount)
                visualizer.feedFloat(floatScratchBuffer, sampleCount, channelCount)
                val samplesWritten = stream.write(floatScratchBuffer, sampleCount)

                // The native write blocks for a short window (tens of milliseconds) waiting
                // for hardware buffer room, which is what keeps playback gap-free without
                // needing a separate writer thread. It only returns fewer samples than asked
                // when that window expires with the hardware still full — in which case we
                // advance past what was accepted and ask ExoPlayer to retry the remainder.
                //
                // pause() itself does not wait on this: see [muteImmediately], which is
                // called straight from the app thread the instant pause is requested, so the
                // hardware goes silent immediately even if this write is mid-flight.
                if (!isPaused && samplesWritten < sampleCount) {
                    val accepted = samplesWritten.coerceAtLeast(0)
                    val bytesPerSample = PcmUtils.bytesPerSample(currentEncoding)
                    buffer.position(buffer.position() + accepted * bytesPerSample)
                    return false
                }
            }
            buffer.position(buffer.limit())
            return true
        }

        private fun startClock() {
            if (!isClockRunning) {
                startSystemTimeUs = System.nanoTime() / 1000L
                isClockRunning = true
            }
        }

        private fun pauseClock() {
            if (isClockRunning) {
                val nowUs = System.nanoTime() / 1000L
                accumulatedPlayedUs += (nowUs - startSystemTimeUs)
                isClockRunning = false
            }
        }

        override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
            if (isFirstBuffer) return Long.MIN_VALUE

            val positionUs = stream.getPlaybackPositionUs(sourceEnded)
            if (positionUs >= 0) {
                return basePresentationTimeUs + positionUs
            }

            val currentElapsedUs = if (isClockRunning) {
                (System.nanoTime() / 1000L) - startSystemTimeUs
            } else 0L

            val totalPlayedUs = accumulatedPlayedUs + currentElapsedUs
            val latencyUs = stream.getLatencyMs().coerceAtLeast(0) * 1000L
            val actualElapsedUs = (totalPlayedUs - latencyUs).coerceAtLeast(0L)

            return basePresentationTimeUs + actualElapsedUs
        }

        override fun play() {
            immediateMuteRequested = false
            if (!stream.isRunning) stream.start()
            startClock()
        }

        override fun pause() {
            stream.pause()
            pauseClock()
        }

        override fun flush() {
            stream.stop()
            isFirstBuffer = true
            accumulatedPlayedUs = 0L
            isClockRunning = false
            immediateMuteRequested = false
            if (!isPaused) {
                stream.start()
                startClock()
            }
        }

        override fun release() {
            stream.release()
            isAAudioStreamActive = false
            Log.i(TAG, "AAudio native sink released")
        }

        override fun setVolume(volume: Float) {
            // Native streams run at unity gain; volume is applied upstream by the DSP chain.
        }

        override fun muteImmediately() {
            // Thread-safe per AAudio's own docs — safe to call while a write on another
            // thread is in flight. Only silences the hardware; the proper pause() call
            // (running later, possibly delayed, on the playback thread) does the rest of
            // the state bookkeeping. The flag stops handleBuffer's auto-restart check
            // (and further backlog buffers) from undoing this before that happens.
            immediateMuteRequested = true
            stream.pause()
        }
    }

    /**
     * Routes audio to the native Oboe stream. Structurally identical to [AaudioNativeSink] —
     * Oboe just provides a different backend that picks AAudio or OpenSL ES at runtime.
     */
    private inner class OboeNativeSink(
            val stream: OboeOutputProcessor,
            private val channelCount: Int
    ) : InternalSink {
        override val isReady get() = stream.isReady

        private var isFirstBuffer = true
        private var basePresentationTimeUs = 0L
        private var startSystemTimeUs = 0L
        private var accumulatedPlayedUs = 0L
        private var isClockRunning = false

        /** See [AaudioNativeSink.immediateMuteRequested] — identical reasoning applies here. */
        @Volatile
        private var immediateMuteRequested = false

        override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {}

        override fun hasPendingData(): Boolean = !isFirstBuffer

        override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
            // Respect the paused state to prevent micro-stutters. Also respect a pending
            // immediate mute — see [immediateMuteRequested] for why this check is necessary.
            if (!isPaused && !immediateMuteRequested && !stream.isRunning) {
                stream.start()
                startClock()
            }

            // If paused (or an immediate mute is pending the real pause() call), only
            // accept the very first buffer to establish the base presentation time.
            // Reject everything else so ExoPlayer stops decoding and feeding the void.
            if ((isPaused || immediateMuteRequested) && !isFirstBuffer) {
                return false
            }

            if (isFirstBuffer) {
                basePresentationTimeUs = presentationTimeUs
                isFirstBuffer = false

                // Only start the clock if we are actually playing.
                // If paused, play() will call startClock() later.
                if (!isPaused) {
                    startClock()
                }

                // For UsbNativeSink, adjust the latency calculation line accordingly as per your original code
                val latencyMs = stream.getLatencyMs().coerceAtLeast(10)
                audioSinkListener?.onPositionAdvancing(System.currentTimeMillis() + latencyMs)
            }

            val snapshot = buffer.slice().order(buffer.order())
            val sampleCount = snapshotToFloat(snapshot, currentEncoding)
            if (sampleCount > 0) {
                nativeDsp.processInPlace(floatScratchBuffer, sampleCount)
                visualizer.feedFloat(floatScratchBuffer, sampleCount, channelCount)
                val samplesWritten = stream.write(floatScratchBuffer, sampleCount)

                // The native write blocks for a short window waiting for hardware buffer
                // room, which is what keeps playback gap-free. It only returns fewer samples
                // than asked when that window expires with the hardware still full — in
                // which case we advance past what was accepted and ask ExoPlayer to retry
                // the remainder.
                //
                // pause() itself does not wait on this: see [muteImmediately], called
                // straight from the app thread the instant pause is requested, so the
                // hardware goes silent immediately even if this write is mid-flight.
                if (!isPaused && samplesWritten < sampleCount) {
                    val accepted = samplesWritten.coerceAtLeast(0)
                    val bytesPerSample = PcmUtils.bytesPerSample(currentEncoding)
                    buffer.position(buffer.position() + accepted * bytesPerSample)
                    return false
                }
            }
            buffer.position(buffer.limit())
            return true
        }

        private fun startClock() {
            if (!isClockRunning) {
                startSystemTimeUs = System.nanoTime() / 1000L
                isClockRunning = true
            }
        }

        private fun pauseClock() {
            if (isClockRunning) {
                val nowUs = System.nanoTime() / 1000L
                accumulatedPlayedUs += (nowUs - startSystemTimeUs)
                isClockRunning = false
            }
        }

        override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
            if (isFirstBuffer) return Long.MIN_VALUE

            val positionUs = stream.getPlaybackPositionUs(sourceEnded)
            if (positionUs >= 0) {
                return basePresentationTimeUs + positionUs
            }

            val currentElapsedUs = if (isClockRunning) {
                (System.nanoTime() / 1000L) - startSystemTimeUs
            } else 0L

            val totalPlayedUs = accumulatedPlayedUs + currentElapsedUs
            val latencyUs = stream.getLatencyMs().coerceAtLeast(0) * 1000L
            val actualElapsedUs = (totalPlayedUs - latencyUs).coerceAtLeast(0L)

            return basePresentationTimeUs + actualElapsedUs
        }

        override fun play() {
            immediateMuteRequested = false
            if (!stream.isRunning) stream.start()
            startClock()
        }

        override fun pause() {
            stream.pause()
            pauseClock()
        }

        override fun flush() {
            stream.stop()
            isFirstBuffer = true
            accumulatedPlayedUs = 0L
            isClockRunning = false
            immediateMuteRequested = false
            if (!isPaused) {
                stream.start()
                startClock()
            }
        }

        override fun release() {
            stream.release()
            isOboeStreamActive = false
            Log.i(TAG, "Oboe native sink released")
        }

        override fun setVolume(volume: Float) {
            // Unity gain — volume is handled upstream by the DSP chain.
        }

        override fun muteImmediately() {
            // Thread-safe per Oboe's own docs — safe to call while a write on another
            // thread is in flight. Only silences the hardware; the proper pause() call
            // (running later, possibly delayed, on the playback thread) does the rest of
            // the state bookkeeping. The flag stops handleBuffer's auto-restart check
            // (and further backlog buffers) from undoing this before that happens.
            immediateMuteRequested = true
            stream.pause()
        }
    }

    /**
     * Routes audio to the USB DAC via the isochronous ring buffer. DSP is applied
     * inline before each push so the DAC always hears the fully-processed signal.
     */
    private inner class UsbNativeSink(
            private val driver: UsbDacDriver,
            private val sampleRate: Int,
            private val channelCount: Int
    ) : InternalSink {
        override val isReady = true

        private var isFirstBuffer = true
        private var basePresentationTimeUs = 0L
        private var startSystemTimeUs = 0L
        private var accumulatedPlayedUs = 0L
        private var isClockRunning = false
        private var lastStreamStartAttemptNs = -1L

        /** Set by [muteImmediately] so a concurrent [handleBuffer] can't restart the stream. */
        @Volatile
        private var immediateMuteRequested = false

        /**
         * The rate the DAC actually runs at. It equals [sampleRate] unless an adaptive DAC could
         * not take that rate in whole frames per packet and the native negotiator promoted it
         * (e.g. 44100 → 48000); async DACs are never promoted and stay bit-perfect.
         */
        private val streamRate: Int = driver.getNegotiatedSampleRate().takeIf { it > 0 } ?: sampleRate

        /** Non-null only when [streamRate] differs from [sampleRate]. */
        private val resampler: NativeResampler? =
            if (streamRate != sampleRate) {
                Log.i(TAG, "USB DAC adaptive quirk — resampling $sampleRate Hz → $streamRate Hz")
                NativeResampler(sampleRate, streamRate, channelCount, USB_RESAMPLER_QUALITY)
            } else null

        private var resampleScratch = FloatArray(0)

        private var deviceLostReported = false

        /** How long to wait after a pause before tearing down the USB stream to save power. */
        private val teardownRunnable = Runnable {
            if (activeSinkType == SinkType.USB && activeSink === this@UsbNativeSink) {
                Log.i(TAG, "USB DAC paused for extended time (30s) — stopping stream to save power")
                driver.stopStream()
            }
        }

        /** Asks the driver to run its detach cleanup once, off the playback thread. */
        private fun reportDeviceLost() {
            if (deviceLostReported) return
            deviceLostReported = true
            Log.w(TAG, "USB DAC reported lost — triggering disconnect handling")
            mainHandler.post { driver.onDeviceLost() }
        }

        /**
         * How many of [incomingSamples] input samples (channel-aligned) fit into [freeSamples] of
         * ring-buffer space once converted to the stream rate.
         */
        private fun fitInputSamples(incomingSamples: Int, freeSamples: Int): Int {
            val resampler = resampler ?: return minOf(incomingSamples, freeSamples - (freeSamples % channelCount))
            val freeFrames = freeSamples / channelCount
            var inFrames = minOf(incomingSamples / channelCount,
                                 (freeFrames.toLong() * sampleRate / streamRate).toInt())
            // maxOutputFrames is an upper bound, so shrink until it is guaranteed to fit.
            while (inFrames > 0) {
                val excess = resampler.maxOutputFrames(inFrames) - freeFrames
                if (excess <= 0) break
                inFrames -= (excess.toLong() * sampleRate / streamRate).toInt() + 1
            }
            return maxOf(inFrames, 0) * channelCount
        }

        override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {}

        override fun hasPendingData(): Boolean = !isFirstBuffer

        /**
         * ExoPlayer can call [AudioSink.play] before [configure] has swapped this sink in
         * (cold start), so the play() never reaches us and the isochronous stream would stay
         * down. Start it lazily here; attempts are rate-limited in case the DAC refuses.
         *
         * @return true when the stream is running.
         */
        private fun ensureStreamRunning(): Boolean {
            if (driver.getFreeSamples() >= 0) return true

            val nowNs = System.nanoTime()
            if (lastStreamStartAttemptNs >= 0 && nowNs - lastStreamStartAttemptNs < STREAM_RESTART_BACKOFF_NS) {
                return false
            }
            lastStreamStartAttemptNs = nowNs
            driver.startStream()
            return driver.getFreeSamples() >= 0
        }

        override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
            // If paused (or an immediate mute is pending the real pause() call), only accept the
            // very first buffer to establish the base presentation time.
            // Reject everything else so ExoPlayer stops decoding and feeding the void.
            if ((isPaused || immediateMuteRequested) && !isFirstBuffer) {
                return false
            }

            if (isFirstBuffer) {
                basePresentationTimeUs = presentationTimeUs
                isFirstBuffer = false

                // Only start the clock if we are actually playing.
                // If paused, play() will call startClock() later.
                if (!isPaused) {
                    startClock()
                }

                audioSinkListener?.onPositionAdvancing(System.currentTimeMillis() + 50)
            }

            if (driver.isDeviceLost()) {
                reportDeviceLost()
                return false
            }

            // While playing, never accept audio without a live stream: it would be dropped and
            // ExoPlayer would race through the track.
            if (!isPaused && !immediateMuteRequested && !ensureStreamRunning()) {
                return false
            }

            val snapshot = buffer.slice().order(buffer.order())

            // The USB ring buffer never blocks and silently drops what doesn't fit, so we must
            // apply backpressure ourselves. Without this ExoPlayer decodes far faster than
            // real-time and most of the song is discarded, which sounds (and looks) like the
            // track racing forward.
            val bytesPerSample = PcmUtils.bytesPerSample(currentEncoding)
            val incomingSamples = snapshot.remaining() / bytesPerSample
            val freeSamples = driver.getFreeSamples()
            var samplesToPush = incomingSamples
            if (freeSamples >= 0) {
                val fitting = fitInputSamples(incomingSamples, freeSamples)
                if (fitting < incomingSamples) {
                    if (fitting < minOf(incomingSamples, MIN_PARTIAL_PUSH_SAMPLES)) {
                        return false
                    }
                    samplesToPush = fitting
                }
            }

            val sampleCount = snapshotToFloat(snapshot, currentEncoding, samplesToPush)
            if (sampleCount > 0) {
                nativeDsp.processInPlace(floatScratchBuffer, sampleCount)
                visualizer.feedFloat(floatScratchBuffer, sampleCount, channelCount)

                val gain = driver.softwareVolumeGain
                if (gain < 1.0f) {
                    for (i in 0 until sampleCount) {
                        floatScratchBuffer[i] *= gain
                    }
                }

                val resampler = resampler
                if (resampler == null) {
                    driver.nativePushPcm(floatScratchBuffer, 0, sampleCount)
                } else {
                    val inFrames = sampleCount / channelCount
                    val maxOutFrames = resampler.maxOutputFrames(inFrames)
                    if (resampleScratch.size < maxOutFrames * channelCount) {
                        resampleScratch = FloatArray(maxOutFrames * channelCount)
                    }
                    val outFrames = resampler.process(floatScratchBuffer, inFrames, resampleScratch, 0, maxOutFrames, 1.0f)
                    if (outFrames > 0) {
                        driver.nativePushPcm(resampleScratch, 0, outFrames * channelCount)
                    }
                }
            }

            if (sampleCount < incomingSamples) {
                // Only part of the buffer fit. Advance past what was pushed and let ExoPlayer
                // retry the remainder once the USB pipeline has drained some room.
                buffer.position(buffer.position() + sampleCount * bytesPerSample)
                return false
            }

            buffer.position(buffer.limit())
            return true
        }

        private fun startClock() {
            if (!isClockRunning) {
                startSystemTimeUs = System.nanoTime() / 1000L
                isClockRunning = true
            }
        }

        private fun pauseClock() {
            if (isClockRunning) {
                val nowUs = System.nanoTime() / 1000L
                accumulatedPlayedUs += (nowUs - startSystemTimeUs)
                isClockRunning = false
            }
        }

        override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
            if (isFirstBuffer) return Long.MIN_VALUE

            val positionUs = driver.getPlaybackPositionUs(channelCount, streamRate)
            if (positionUs >= 0) {
                return basePresentationTimeUs + positionUs
            }

            val currentElapsedUs = if (isClockRunning) {
                (System.nanoTime() / 1000L) - startSystemTimeUs
            } else 0L

            val totalPlayedUs = accumulatedPlayedUs + currentElapsedUs
            val latencyUs = 50_000L // 50ms estimated USB latency
            val actualElapsedUs = (totalPlayedUs - latencyUs).coerceAtLeast(0L)

            return basePresentationTimeUs + actualElapsedUs
        }

        override fun play() {
            immediateMuteRequested = false
            mainHandler.removeCallbacks(teardownRunnable)
            if (driver.getFreeSamples() < 0) {
                // The pipeline isn't running at all — cold start, or it was fully torn down
                // for a reason other than an ordinary pause (format renegotiation, a prior
                // device loss). Bring it up from scratch.
                driver.startStream()
            } else {
                // The common case: resuming from an ordinary pause. The isochronous pipeline
                // and the DAC's alt-setting were never touched, so just unmute — no USB
                // control transfers, no re-negotiation, no click/pop.
                driver.setMuted(false)
            }
            startClock()
        }

        override fun pause() {
            // Mute in place rather than driver.stopStream(): stopping cancels every URB and
            // parks the AS interface on Alt 0, and re-activating that alt-setting on resume
            // is exactly what makes many DAC chips emit an audible click/pop on every pause.
            // Muting keeps the pipeline — and the negotiated alt-setting — alive and silences
            // the output at the USB layer instead. See [UsbIsoStream.setMuted].
            driver.setMuted(true)
            pauseClock()
            mainHandler.postDelayed(teardownRunnable, USB_TEARDOWN_DELAY_MS)
        }

        /** Time the audio already queued for the DAC still needs to finish playing. */
        fun queuedLatencyMs(): Long {
            val queuedFrames = driver.getBufferedSamples() / channelCount
            return queuedFrames * 1000L / streamRate + USB_PIPELINE_LATENCY_MS
        }

        override fun flush() {
            // Keep the isochronous pipeline running — just drain the ring buffer.
            // A full stop/start cycle takes 20–500 ms and creates an audible gap
            // on every seek; flushing plays silence seamlessly until fresh audio arrives.
            driver.flushRingBuffer()
            resampler?.reset()
            isFirstBuffer = true
            accumulatedPlayedUs = 0L
            isClockRunning = false
        }

        override fun release() {
            mainHandler.removeCallbacks(teardownRunnable)
            driver.stopStream()
            resampler?.release()
            Log.i(TAG, "USB DAC native sink released")
        }

        override fun setVolume(volume: Float) {
            // USB volume is set via UAC control transfers at negotiation time.
        }

        override fun muteImmediately() {
            // See [pause] — mute in place instead of stopping the stream. This avoids the
            // same alt-setting click/pop a full stop would cause, and keeps resume (unmute)
            // instant instead of re-running the clock/alt-setting handshake.
            immediateMuteRequested = true
            driver.setMuted(true)
        }
    }

    // -----------------------------------------------------------------------------------------
    // Shared Mixer Direct Access
    // -----------------------------------------------------------------------------------------

    /**
     * Allows the SharedAudioMixer to push directly to the active hardware sink without going
     * through ExoPlayer's standard rendering loop.
     *
     * @param buffer The mixed PCM audio buffer
     * @param presentationTimeUs The presentation time
     * @return true if fully consumed, false if the mixer should retry
     */
    fun pushMixedBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int = 1): Boolean {
        return !isReleased && handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        // Goes through handleBuffer so a pending Bluetooth reroute is applied first.
    }

    // -----------------------------------------------------------------------------------------
    // Routing state
    // -----------------------------------------------------------------------------------------

    /** The four possible output destinations. */
    private enum class SinkType { DEFAULT, AAUDIO, OBOE, USB }

    /**
     * Lazily created [DefaultAudioSink]. It is only instantiated when the DEFAULT
     * route is selected or when ExoPlayer calls a method only [DefaultAudioSink]
     * can handle (like [supportsFormat]).
     */
    private val defaultSinkDelegate = lazy { defaultSinkProvider() }
    private val defaultSink: DefaultAudioSink by defaultSinkDelegate

    /** The route that is currently producing audio. Starts at DEFAULT. */
    private var activeSink: InternalSink = DefaultSinkWrapper()

    /** Which type of route [activeSink] represents. */
    private var activeSinkType = SinkType.DEFAULT

    /**
     * The listener that ExoPlayer's audio renderer registered via [setListener].
     * Stored here so native sinks can forward position and state callbacks directly
     * instead of routing them through the idle [DefaultAudioSink], which would never
     * fire those callbacks when a native route is active.
     */
    private var audioSinkListener: AudioSink.Listener? = null

    // -----------------------------------------------------------------------------------------
    // Format state
    // -----------------------------------------------------------------------------------------

    /** PCM encoding of the most recently configured format. */
    private var currentEncoding: Int = C.ENCODING_PCM_16BIT

    /** Sample rate of the most recently configured format, in Hz. */
    private var currentSampleRate: Int = 0

    /** Channel count of the most recently configured format. */
    private var currentChannelCount: Int = 0

    // -----------------------------------------------------------------------------------------
    // Playback state
    // -----------------------------------------------------------------------------------------

    /**
     * Whether the player is currently paused. Initialized to true so a [flush] during
     * ExoPlayer's initial preparation does not accidentally start the hardware stream
     * before the user has pressed play.
     */
    private var isPaused: Boolean = true

    /**
     * Whether the stream that is currently open was created with Bluetooth-safe settings.
     * Compared before rerouting so we only tear down and recreate when the mode actually
     * changes — not on every device-change event.
     */
    private var currentStreamSafeBufferMode: Boolean = false

    /**
     * Pre-allocated float buffer reused across every [handleBuffer] call to avoid
     * creating garbage that could trigger GC pauses at exactly the wrong time.
     * It grows only when an incoming frame needs more capacity than before.
     */
    private var floatScratchBuffer: FloatArray = FloatArray(0)

    /**
     * Set to true by [audioDeviceCallback] when a Bluetooth device is added or removed.
     * Checked at the top of [handleBuffer] so the reroute happens on the audio thread
     * that already owns all stream references — no extra locking needed.
     */
    private val rerouteNeeded = AtomicBoolean(false)

    /**
     * Set when the USB DAC becomes active. Consumed by [applyPendingUsbAttach] on the
     * playback thread, which is the only thread allowed to replace [activeSink].
     */
    private val usbAttachPending = AtomicBoolean(false)
    private val usbDetachPending = AtomicBoolean(false)

    /** Posts Bluetooth reroute requests to the main thread to avoid duplicate scheduling. */
    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * Flipped to true at the very start of [release] so that any USB DAC detach
     * notification that races in during teardown can see we are already shutting down
     * and skip trying to release the underlying sink a second time from the wrong thread.
     */
    @Volatile
    private var isReleased = false

    /**
     * Set to true when [playToEndOfStream] is called, which signals that no more
     * audio data will be written to this sink for the current track.
     */
    private var nativeSourceEnded = false

    /**
     * Wall-clock time in milliseconds at which [playToEndOfStream] was called plus the
     * estimated latency of the active stream. [isEnded] returns true only after this
     * timestamp, giving the hardware buffer time to play out all remaining audio.
     */
    private var nativeEndDeadlineMs = 0L

    // -----------------------------------------------------------------------------------------
    // Device change & USB DAC callbacks
    // -----------------------------------------------------------------------------------------

    /**
     * Fires when a Bluetooth device is added or removed. We set a flag here and let
     * [handleBuffer] pick it up on the audio thread, which is the safe place to
     * touch stream references.
     */
    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            if (addedDevices.any { it.isBluetoothType() }) {
                Log.i(TAG, "Bluetooth output device added — scheduling stream reroute")
                rerouteNeeded.set(true)
            }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            if (removedDevices.any { it.isBluetoothType() }) {
                Log.i(TAG, "Bluetooth output device removed — scheduling stream reroute")
                rerouteNeeded.set(true)
            }
        }
    }

    /**
     * Reacts to USB DAC connect/disconnect events so the active route can be
     * swapped immediately without waiting for a new ExoPlayer [configure] call.
     */
    private val usbDacListener = object : UsbDacManager.Listener {
        override fun onUsbDacAttached(sampleRate: Int, channelCount: Int) {
            // This fires on the main thread, while ExoPlayer's playback thread may be inside
            // handleBuffer() on the sink being replaced. Swapping here would race with it, so
            // only raise a flag and let the playback thread do the swap.
            usbAttachPending.set(true)
        }

        override fun onUsbDacDetached() {
            usbAttachPending.set(false)
            usbDetachPending.set(true)
        }
    }

    init {
        UsbDacManager.addListener(usbDacListener)
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        audioManager?.registerAudioDeviceCallback(audioDeviceCallback, mainHandler)

        // Record ourselves as the reachable instance so requestImmediatePause() can find
        // us from anywhere in the app without needing a reference threaded all the way
        // through the service and MediaSession machinery.
        activeInstance = this
    }

    // -----------------------------------------------------------------------------------------
    // AudioSink implementation — routing core
    // -----------------------------------------------------------------------------------------

    /**
     * Switches to the USB route if the DAC became active since the last call. Does
     * nothing when no format is known yet; [configure] will pick USB by itself then.
     * The isochronous stream is started lazily by the USB sink, not here, so a DAC that
     * attaches while ExoPlayer is idle never streams silence.
     */
    private fun applyPendingUsbAttach() {
        if (!usbAttachPending.compareAndSet(true, false)) return
        if (isReleased || activeSinkType == SinkType.USB) return
        if (currentSampleRate <= 0 || currentChannelCount <= 0) return

        val bitDepth = encodingToBitDepth(currentEncoding)
        Log.i(TAG, "USB DAC attached mid-stream — switching to USB route " +
                "($currentSampleRate Hz / ${bitDepth}-bit / $currentChannelCount ch)")
        activeSink.release()
        activeSink = createSink(SinkType.USB, currentSampleRate, currentChannelCount)
        activeSinkType = SinkType.USB
        isAAudioStreamActive = false
        isOboeStreamActive = false
    }

    private fun applyPendingUsbDetach() {
        if (!usbDetachPending.compareAndSet(true, false)) return
        if (isReleased) return

        Log.i(TAG, "USB DAC detached mid-stream — reverting to configured output sink")
        activeSink.release()
        if (currentSampleRate > 0 && currentChannelCount > 0) {
            val targetType = targetSinkType()
            activeSink = createSink(targetType, currentSampleRate, currentChannelCount)
            activeSinkType = targetType
            if (!isPaused) activeSink.play()
        } else {
            activeSink = DefaultSinkWrapper()
            activeSinkType = SinkType.DEFAULT
        }
    }

    /**
     * Selects the right output route for [inputFormat] and configures it. If the route
     * type or audio format has changed since the last call, the previous route is released
     * first and a fresh one is opened in its place.
     *
     * The DSP is always re-synchronized here so its filter coefficients match the new
     * format before the first [handleBuffer] call arrives.
     */
    @Throws(AudioSink.ConfigurationException::class)
    override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
        val enc = inputFormat.pcmEncoding.takeIf { it != Format.NO_VALUE } ?: currentEncoding
        currentEncoding = enc

        val sr = inputFormat.sampleRate.takeIf { it > 0 } ?: return
        val ch = inputFormat.channelCount.takeIf { it > 0 } ?: return

        val prevSr = currentSampleRate
        val prevCh = currentChannelCount
        currentSampleRate = sr
        currentChannelCount = ch

        // Re-configure the DSP before any audio reaches handleBuffer so the
        // filter coefficients are correct from the very first frame.
        val audioFormat = AudioProcessor.AudioFormat(sr, ch, currentEncoding)
        nativeDsp.configure(audioFormat)
        nativeDsp.flush()

        val targetType = targetSinkType()
        // configure() re-evaluates the route itself, so a pending USB switch is subsumed here.
        usbAttachPending.set(false)
        val formatChanged = sr != prevSr || ch != prevCh
        val typeChanged = targetType != activeSinkType
        val streamBroken = !activeSink.isReady

        if (typeChanged || formatChanged || streamBroken) {
            activeSink.release()
            activeSink = createSink(targetType, sr, ch)
            activeSinkType = targetType
        }

        activeSink.configure(inputFormat, specifiedBufferSize, outputChannels)
    }

    @Throws(AudioSink.InitializationException::class, AudioSink.WriteException::class)
    override fun handleBuffer(
            buffer: ByteBuffer,
            presentationTimeUs: Long,
            encodedAccessUnitCount: Int
    ): Boolean {
        // Pick up any pending Bluetooth reroute before writing audio, so the
        // stream objects are always in the right state before we touch them.
        if (rerouteNeeded.compareAndSet(true, false)) {
            rerouteStreamForDeviceChange()
        }
        applyPendingUsbAttach()
        applyPendingUsbDetach()
        return activeSink.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
    }

    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        return activeSink.getCurrentPositionUs(sourceEnded)
    }

    override fun play() {
        applyPendingUsbAttach()
        applyPendingUsbDetach()
        isPaused = false
        visualizer.setPlaybackPaused(false)
        activeSink.play()
    }

    override fun pause() {
        isPaused = true
        visualizer.setPlaybackPaused(true)
        activeSink.pause()
    }

    override fun flush() {
        applyPendingUsbAttach()
        applyPendingUsbDetach()
        nativeSourceEnded = false
        nativeEndDeadlineMs = 0L
        visualizer.clearPendingFrames()
        activeSink.flush()
    }

    /**
     * Called when all audio data for the current track has been submitted.
     * For native sinks (AAudio, Oboe, USB) the writes are synchronous, so the
     * hardware buffer already holds the last frames. We record a deadline that
     * is roughly the stream's current latency from now — [isEnded] returns true
     * once that window has elapsed, giving the hardware time to play the tail out.
     */
    @Throws(AudioSink.WriteException::class)
    override fun playToEndOfStream() {
        if (activeSinkType == SinkType.DEFAULT) {
            defaultSink.playToEndOfStream()
        } else {
            nativeSourceEnded = true
            // Give the hardware enough time to drain its buffer before signaling done.
            val latencyMs = when (activeSinkType) {
                SinkType.AAUDIO -> (activeSink as? AaudioNativeSink)
                    ?.stream?.getLatencyMs()?.coerceAtLeast(40) ?: 100
                SinkType.OBOE -> (activeSink as? OboeNativeSink)
                    ?.stream?.getLatencyMs()?.coerceAtLeast(40) ?: 100
                else -> (activeSink as? UsbNativeSink)?.queuedLatencyMs()?.toInt()?.coerceAtLeast(40) ?: 200
            }
            nativeEndDeadlineMs = System.currentTimeMillis() + latencyMs
        }
    }

    /**
     * Returns true when the active sink has finished playing all submitted audio.
     * For native sinks (synchronous writes) this becomes true shortly after
     * [playToEndOfStream] is called, once the hardware latency window elapses.
     */
    override fun isEnded(): Boolean {
        if (activeSinkType == SinkType.DEFAULT) return defaultSink.isEnded
        return nativeSourceEnded && System.currentTimeMillis() >= nativeEndDeadlineMs
    }

    override fun setVolume(volume: Float) {
        activeSink.setVolume(volume)
    }

    override fun reset() {
        nativeSourceEnded = false
        nativeEndDeadlineMs = 0L
        activeSink.release()
        activeSink = DefaultSinkWrapper()
        activeSinkType = SinkType.DEFAULT
        isAAudioStreamActive = false
        isOboeStreamActive = false
        clearHalFormat()
    }

    override fun release() {
        isReleased = true
        UsbDacManager.removeListener(usbDacListener)
        clearHalFormat()
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        audioManager?.unregisterAudioDeviceCallback(audioDeviceCallback)
        activeSink.release()
        if (defaultSinkDelegate.isInitialized()) defaultSink.release()

        if (activeInstance === this) activeInstance = null
    }

    // -----------------------------------------------------------------------------------------
    // AudioSink implementation — ExoPlayer state methods delegated to DefaultAudioSink
    //
    // These are calls ExoPlayer makes for stream management, format queries, and renderer
    // setup. They all go to the DefaultAudioSink because it is the only implementation that
    // has the full AudioTrack machinery needed to answer them correctly.
    // -----------------------------------------------------------------------------------------

    override fun setListener(listener: AudioSink.Listener) {
        // Store the listener locally so native sinks (AAudio, Oboe, USB) can forward
        // position and state callbacks directly. We still delegate to DefaultAudioSink
        // so that the DEFAULT route works exactly as before.
        audioSinkListener = listener
        defaultSink.setListener(listener)
    }

    override fun supportsFormat(format: Format): Boolean {
        return defaultSink.supportsFormat(format)
    }

    override fun getFormatSupport(format: Format): Int {
        return defaultSink.getFormatSupport(format)
    }

    override fun hasPendingData(): Boolean {
        // Delegate to the active route so ExoPlayer knows the hardware buffer isn't empty
        return activeSink.hasPendingData()
    }

    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
        defaultSink.playbackParameters = playbackParameters
    }

    override fun getPlaybackParameters(): PlaybackParameters {
        return defaultSink.playbackParameters
    }

    override fun setSkipSilenceEnabled(skipSilenceEnabled: Boolean) {
        defaultSink.setSkipSilenceEnabled(skipSilenceEnabled)
    }

    override fun getSkipSilenceEnabled(): Boolean {
        return defaultSink.skipSilenceEnabled
    }

    override fun handleDiscontinuity() {
        if (activeSinkType == SinkType.DEFAULT) {
            defaultSink.handleDiscontinuity()
        } else {
            // Notify ExoPlayer that the audio position has jumped (e.g. after a seek).
            // Without this the renderer may continue to report the old position and
            // the seekbar will not update until new audio data arrives.
            audioSinkListener?.onPositionDiscontinuity()
        }
    }

    override fun setAudioAttributes(audioAttributes: AudioAttributes) {
        defaultSink.setAudioAttributes(audioAttributes)
    }

    override fun getAudioAttributes(): AudioAttributes {
        return defaultSink.audioAttributes
    }

    override fun setAudioSessionId(audioSessionId: Int) {
        defaultSink.setAudioSessionId(audioSessionId)
    }

    override fun setAuxEffectInfo(auxEffectInfo: AuxEffectInfo) {
        defaultSink.setAuxEffectInfo(auxEffectInfo)
    }

    override fun getAudioTrackBufferSizeUs(): Long {
        return when (activeSinkType) {
            SinkType.DEFAULT -> defaultSink.getAudioTrackBufferSizeUs()
            SinkType.AAUDIO -> (activeSink as? AaudioNativeSink)
                ?.stream?.getLatencyMs()
                ?.coerceAtLeast(10)
                ?.let { it * 1000L }
                ?: 40_000L // ~40ms default for AAudio
            SinkType.OBOE -> (activeSink as? OboeNativeSink)
                ?.stream?.getLatencyMs()
                ?.coerceAtLeast(10)
                ?.let { it * 1000L }
                ?: 40_000L // ~40ms default for Oboe
            SinkType.USB -> 200_000L // ~200ms estimate for USB isochronous pipeline
        }
    }

    override fun enableTunnelingV21() {
        defaultSink.enableTunnelingV21()
    }

    override fun disableTunneling() {
        defaultSink.disableTunneling()
    }

    // -----------------------------------------------------------------------------------------
    // Routing helpers
    // -----------------------------------------------------------------------------------------

    /**
     * Figures out which [SinkType] should be active right now, given the current
     * USB connection state and the user's output preference. USB always wins when
     * a DAC is physically connected.
     */
    private fun targetSinkType(): SinkType = when {
        UsbDacManager.isActive -> SinkType.USB
        AudioPreferences.getOutputSink() == AudioPreferences.SINK_AAUDIO -> SinkType.AAUDIO
        AudioPreferences.getOutputSink() == AudioPreferences.SINK_OBOE -> SinkType.OBOE
        else -> SinkType.DEFAULT
    }

    /**
     * Opens and returns the appropriate [InternalSink] for [type]. If native stream
     * creation fails for any reason, it falls back transparently to [DefaultSinkWrapper]
     * so audio never stops playing due to a stream-open error.
     */
    private fun createSink(type: SinkType, sr: Int, ch: Int): InternalSink = when (type) {
        SinkType.DEFAULT -> {
            clearHalFormat()
            DefaultSinkWrapper()
        }

        SinkType.AAUDIO -> {
            val useSafeBuffers = isBluetoothOutputActive()
            if (useSafeBuffers) Log.i(TAG, "Bluetooth detected — opening AAudio stream in safe-buffer mode")
            val stream = AAudioOutputProcessor(sr, ch, useSafeBuffers)
            if (stream.isReady) {
                currentStreamSafeBufferMode = useSafeBuffers
                isAAudioStreamActive = true
                val actualBitDepth = when (stream.getActualFormat()) {
                    AAudioOutputProcessor.AAUDIO_FORMAT_PCM_FLOAT -> 32
                    AAudioOutputProcessor.AAUDIO_FORMAT_PCM_I16 -> 16
                    else -> 0
                }
                val actualSampleRate = stream.getActualSampleRate().takeIf { it > 0 } ?: sr
                recordHalFormat(actualSampleRate, actualBitDepth, stream.getActualFormatName())
                Log.i(TAG, "AAudio route created — ${sr} Hz (actual $actualSampleRate Hz) / $ch ch / " +
                        "${stream.getActualFormatName()} / safeBuffers=$useSafeBuffers")
                AaudioNativeSink(stream, ch)
            } else {
                Log.e(TAG, "AAudio stream creation failed for $sr Hz / $ch ch — falling back to AudioTrack")
                isAAudioStreamActive = false
                clearHalFormat()
                DefaultSinkWrapper()
            }
        }

        SinkType.OBOE -> {
            val useSafeBuffers = isBluetoothOutputActive()
            if (useSafeBuffers) Log.i(TAG, "Bluetooth detected — opening Oboe stream in safe-buffer mode")
            val stream = OboeOutputProcessor(sr, ch, useSafeBuffers)
            if (stream.isReady) {
                currentStreamSafeBufferMode = useSafeBuffers
                isOboeStreamActive = true
                val actualSampleRate = stream.getActualSampleRate().takeIf { it > 0 } ?: sr
                val actualFormat = stream.getActualFormat()
                val actualBitDepth = when (actualFormat) {
                    1 -> 16 // oboe::AudioFormat::I16
                    2 -> 32 // oboe::AudioFormat::Float
                    else -> 0
                }
                recordHalFormat(actualSampleRate, actualBitDepth,
                        "${stream.getActualFormatName()} / ${stream.getActualApiName()}")
                Log.i(TAG, "Oboe route created — ${sr} Hz (actual $actualSampleRate Hz) / $ch ch / " +
                        "${stream.getActualFormatName()} / api=${stream.getActualApiName()} / safeBuffers=$useSafeBuffers")
                OboeNativeSink(stream, ch)
            } else {
                Log.e(TAG, "Oboe stream creation failed for $sr Hz / $ch ch — falling back to AudioTrack")
                isOboeStreamActive = false
                clearHalFormat()
                DefaultSinkWrapper()
            }
        }

        SinkType.USB -> {
            val bitDepth = encodingToBitDepth(currentEncoding)
            val driver = UsbDacDriver.getInstance(context)
            driver.negotiateFormat(sr, bitDepth, ch)
            val negotiatedRate = driver.getNegotiatedSampleRate().takeIf { it > 0 } ?: sr
            val negotiatedDepth = driver.getNegotiatedBitDepth().takeIf { it > 0 } ?: bitDepth
            recordHalFormat(negotiatedRate, negotiatedDepth,
                    "USB Audio (${negotiatedRate} Hz / ${negotiatedDepth}-bit)")
            Log.i(TAG, "USB DAC route created — $sr Hz / ${bitDepth}-bit / $ch ch " +
                    "(negotiated $negotiatedRate Hz / $negotiatedDepth-bit)")
            UsbNativeSink(driver, sr, ch)
        }
    }

    /**
     * Tears down the current native stream and opens a fresh one with the updated
     * Bluetooth-safe buffer mode. Called from [handleBuffer] on the audio thread
     * when [rerouteNeeded] is raised by [audioDeviceCallback].
     *
     * Skips the teardown entirely when the safe-buffer mode has not actually changed,
     * so connecting a non-audio Bluetooth device (e.g. a keyboard) never interrupts
     * playback.
     */
    private fun rerouteStreamForDeviceChange() {
        if (currentSampleRate <= 0 || currentChannelCount <= 0) return
        if (UsbDacManager.isActive) return

        val sink = AudioPreferences.getOutputSink()
        if (sink != AudioPreferences.SINK_AAUDIO && sink != AudioPreferences.SINK_OBOE) return

        val needSafeBuffers = isBluetoothOutputActive()
        if (needSafeBuffers == currentStreamSafeBufferMode && activeSink.isReady) {
            Log.d(TAG, "Route change detected but stream mode is already correct (safeBuffers=$needSafeBuffers) — skipping")
            return
        }

        Log.i(TAG, "Rerouting — safeBuffers: $currentStreamSafeBufferMode → $needSafeBuffers")
        activeSink.release()
        val targetType = if (sink == AudioPreferences.SINK_AAUDIO) SinkType.AAUDIO else SinkType.OBOE
        activeSink = createSink(targetType, currentSampleRate, currentChannelCount)
        activeSinkType = targetType
        if (!isPaused) activeSink.play()
    }

    // -----------------------------------------------------------------------------------------
    // PCM conversion helpers
    // -----------------------------------------------------------------------------------------

    /**
     * Converts the PCM bytes in [snapshot] to interleaved float32 and fills
     * [floatScratchBuffer]. The scratch buffer only grows when the incoming frame
     * needs more capacity than before — in steady state, no heap allocation occurs.
     *
     * @param snapshot  A read-only view of the raw PCM bytes for one render cycle.
     * @param encoding  The Media3 encoding constant describing the sample layout.
     * @return Number of valid samples written into [floatScratchBuffer], or 0 if empty.
     */
    private fun snapshotToFloat(snapshot: ByteBuffer, encoding: Int, maxSamples: Int = Int.MAX_VALUE): Int {
        val bps = PcmUtils.bytesPerSample(encoding)
        val totalSamples = minOf(snapshot.remaining() / bps, maxSamples)
        if (totalSamples <= 0) return 0

        if (floatScratchBuffer.size < totalSamples) {
            floatScratchBuffer = FloatArray(totalSamples)
        }

        if (encoding == C.ENCODING_PCM_FLOAT) {
            snapshot.asFloatBuffer().get(floatScratchBuffer, 0, totalSamples)
        } else {
            for (i in 0 until totalSamples) {
                floatScratchBuffer[i] = PcmUtils.readFloat(snapshot, encoding)
            }
        }
        return totalSamples
    }

    /**
     * Maps a Media3 PCM encoding constant to the closest integer bit depth for
     * use in USB DAC format negotiation.
     */
    private fun encodingToBitDepth(encoding: Int): Int = when (encoding) {
        C.ENCODING_PCM_8BIT -> 8
        C.ENCODING_PCM_16BIT -> 16
        C.ENCODING_PCM_24BIT -> 24
        C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 32
        else -> 16
    }

    /**
     * Returns true when at least one Bluetooth A2DP or BLE audio output device is
     * currently connected, according to [AudioManager.getDevices].
     */
    private fun isBluetoothOutputActive(): Boolean {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return false
        return audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.isBluetoothType() }
    }

    /**
     * Returns true if this [AudioDeviceInfo] is any flavor of Bluetooth audio output
     * (A2DP classic, SCO, or the BLE audio types added in Android 12).
     */
    private fun AudioDeviceInfo.isBluetoothType(): Boolean {
        return type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        (type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                                type == AudioDeviceInfo.TYPE_BLE_SPEAKER))
    }

    companion object {
        private const val TAG = "FelicityAudioSink"

        /** Smallest chunk worth pushing to the USB ring buffer when only part of a buffer fits. */
        private const val MIN_PARTIAL_PUSH_SAMPLES = 4096

        /** Kaiser resampler quality used when an adaptive DAC forces a rate conversion. */
        private const val USB_RESAMPLER_QUALITY = 32

        /** Approximate depth of the in-flight URB pipeline that still has to play out. */
        private const val USB_PIPELINE_LATENCY_MS = 100L

        /** Minimum gap between attempts to (re)start the USB stream from handleBuffer. */
        private const val STREAM_RESTART_BACKOFF_NS = 500_000_000L

        /** How long to wait after a pause before tearing down the USB stream to save power. */
        private const val USB_TEARDOWN_DELAY_MS = 30_000L // 30 seconds

        /**
         * Whether the AAudio route is currently open and streaming.
         * The pipeline snapshot display reads this to show the real hardware state.
         */
        @Volatile
        var isAAudioStreamActive: Boolean = false

        /**
         * Whether the Oboe route is currently open and streaming.
         * The pipeline snapshot display reads this to show the real hardware state.
         */
        @Volatile
        var isOboeStreamActive: Boolean = false

        /**
         * Sample rate the active native route (USB / AAudio / Oboe) actually runs at, or 0
         * when the active route is the platform AudioTrack path or no stream is open.
         * This is the rate negotiated with the endpoint, not the rate the app requested.
         */
        @Volatile
        var activeHalSampleRate: Int = 0

        /**
         * Bit depth the active native route actually runs at (USB negotiated depth, AAudio
         * PCM_I16 / PCM_FLOAT, Oboe float output), or 0 when unknown.
         */
        @Volatile
        var activeHalBitDepth: Int = 0

        /**
         * Human-readable description of the format the active native route actually runs,
         * empty when the active route is the platform AudioTrack path or no stream is open.
         */
        @Volatile
        var activeHalFormat: String = ""

        /** Records the actual HAL-level format of the native route that just opened. */
        fun recordHalFormat(sampleRate: Int, bitDepth: Int, format: String) {
            activeHalSampleRate = sampleRate
            activeHalBitDepth = bitDepth
            activeHalFormat = format
        }

        /** Clears the recorded HAL format, e.g. when falling back to the platform sink. */
        fun clearHalFormat() {
            activeHalSampleRate = 0
            activeHalBitDepth = 0
            activeHalFormat = ""
        }

        /**
         * The most recently created [FelicityAudioSink], if any is still alive. Kept so
         * [requestImmediatePause] can reach the active sink without needing a reference
         * threaded all the way through the service and MediaSession callback chain.
         *
         * Always cleared in [release], so this never outlives the sink it points at and
         * cannot leak the [Context] the sink was built with.
         */
        @SuppressLint("StaticFieldLeak")
        @Volatile
        private var activeInstance: FelicityAudioSink? = null

        /**
         * Silences whichever native route is currently active right away, without waiting
         * for ExoPlayer's own [pause] call to make its way through the internal playback
         * thread's message queue.
         *
         * Call this the instant the app decides playback should pause — for example from a
         * [androidx.media3.common.Player.Listener.onPlayWhenReadyChanged] callback, which
         * fires on the app's own thread as soon as [androidx.media3.common.Player.pause] is
         * requested. That happens well before the internal playback thread necessarily gets
         * a chance to run its own queued [pause], since that thread may still be working
         * through a backlog of already-decoded buffers from [InternalSink.handleBuffer].
         *
         * This only stops the sound. The regular [pause] call still runs afterward and
         * handles the rest of the bookkeeping (position clock, running flags), so no state
         * gets skipped — it just no longer has to be fast for the pause to feel instant.
         */
        fun requestImmediatePause() {
            activeInstance?.activeSink?.muteImmediately()
        }
    }
}
