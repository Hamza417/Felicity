package app.simple.felicity.engine.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes as FrameworkAudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat as FrameworkAudioFormat
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.annotation.RequiresApi
import androidx.media3.common.AudioAttributes
import androidx.media3.common.AuxEffectInfo
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import app.simple.felicity.engine.enums.USBOutputMode
import app.simple.felicity.engine.model.NativeBitPerfectStatus
import app.simple.felicity.engine.processors.AAudioOutputProcessor
import app.simple.felicity.engine.processors.NativeDspAudioProcessor
import app.simple.felicity.engine.processors.OboeOutputProcessor
import app.simple.felicity.engine.processors.VisualizerProcessor
import app.simple.felicity.engine.usb.UsbDacDriver
import app.simple.felicity.engine.usb.UsbDacManager
import app.simple.felicity.engine.utils.PcmUtils
import app.simple.felicity.preferences.AudioPreferences
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * An [AudioSink] that acts as an exclusive audio router, directing all PCM output
 * to exactly one output path at a time: Custom USB DAC Driver, Android 14+ Native
 * Bit-Perfect USB, AAudio, Oboe, or the standard [DefaultAudioSink] / AudioTrack fallback.
 *
 * Unlike a splitter-based design, this sink never runs two output paths simultaneously.
 * Whichever path [configure] (or a pending hot-plug/mode refresh) selects becomes the
 * sole active route until the next change.
 *
 * **Routing priority (exclusive):**
 *   1. Custom USB DAC Driver (when [UsbDacManager.isActive] and mode permits it)
 *   2. Android 14+ Native Bit-Perfect USB (when API 34+, mode is [USBOutputMode.AUTO]
 *      or [USBOutputMode.ANDROID_BIT_PERFECT], and a USB DAC is visible to [AudioManager])
 *   3. AAudio direct-to-HAL (when [AudioPreferences.SINK_AAUDIO])
 *   4. Oboe (when [AudioPreferences.SINK_OBOE])
 *   5. [DefaultAudioSink] / AudioTrack (fallback)
 *
 * **DSP model:**
 * - Native routes (AAudio, Oboe, Custom USB): DSP runs inline inside [handleBuffer].
 * - Android Native Bit-Perfect USB: DSP and software volume are bypassed so raw PCM bits
 *   reach the USB DAC unmodified; the visualizer still receives a read-only tap.
 * - [DefaultAudioSink]: DSP runs through Media3's AudioProcessor chain as normal.
 *
 * @param defaultSinkProvider Factory that creates the [DefaultAudioSink] on demand.
 * @param context             Application context used to query [AudioManager].
 * @param nativeDsp           Shared [NativeDspAudioProcessor] for direct-path processing.
 * @param visualizer          Shared [VisualizerProcessor] for the spectrum display.
 * @param usbModeProvider     Supplies the user's current [USBOutputMode] choice (wire to
 *                            [AudioPreferences] or your USB attach chooser state).
 *
 * @author Hamza417
 */
@OptIn(UnstableApi::class)
class FelicityAudioSink(
        private val defaultSinkProvider: () -> DefaultAudioSink,
        private val context: Context,
        private val nativeDsp: NativeDspAudioProcessor,
        private val visualizer: VisualizerProcessor,
        private val usbModeProvider: () -> USBOutputMode = { USBOutputMode.AUTO }
) : AudioSink {

    // -----------------------------------------------------------------------------------------
    // Internal route interface
    // -----------------------------------------------------------------------------------------

    private interface InternalSink {
        /** True when the underlying hardware stream was opened successfully. */
        val isReady: Boolean

        /** Sets up the route for the given format. May be a no-op for native routes. */
        fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?)

        /**
         * Processes and writes one buffer of audio. Returns true when the buffer
         * was fully consumed; false when the caller should retry with the same buffer.
         */
        fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean

        /** Returns the estimated playback position in microseconds. */
        fun getCurrentPositionUs(sourceEnded: Boolean): Long

        /** Tells ExoPlayer if the hardware buffer contains audio that hasn't played out yet. */
        fun hasPendingData(): Boolean

        /** Starts or resumes the output stream. */
        fun play()

        /** Pauses the output stream without closing it. */
        fun pause()

        /** Discards queued audio and leaves the stream ready for [play]. */
        fun flush()

        /** Stops the stream and frees all hardware resources. */
        fun release()

        /** Applies the given volume level (0.0–1.0) to the output. */
        fun setVolume(volume: Float)

        /**
         * Silences the hardware stream immediately from any thread, bypassing any
         * queued backlog on ExoPlayer's internal playback thread.
         */
        fun muteImmediately()
    }

    private data class CreatedSink(val sink: InternalSink, val type: SinkType)

    // -----------------------------------------------------------------------------------------
    // Route implementations
    // -----------------------------------------------------------------------------------------

    /**
     * Wraps [DefaultAudioSink] so it fits the [InternalSink] contract.
     */
    private inner class DefaultSinkWrapper : InternalSink {
        override val isReady = true
        override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) =
            defaultSink.configure(inputFormat, specifiedBufferSize, outputChannels)

        override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int) =
            defaultSink.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)

        override fun getCurrentPositionUs(sourceEnded: Boolean): Long =
            defaultSink.getCurrentPositionUs(sourceEnded)

        override fun hasPendingData(): Boolean = defaultSink.hasPendingData()
        override fun play() = defaultSink.play()
        override fun pause() = defaultSink.pause()
        override fun flush() = defaultSink.flush()
        override fun release() = defaultSink.release()
        override fun setVolume(volume: Float) = defaultSink.setVolume(volume)
        override fun muteImmediately() {
            // DefaultAudioSink pauses its own AudioTrack synchronously via ExoPlayer's pause().
        }
    }

    /**
     * Routes audio directly to a USB DAC using Android 14+
     * [AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT].
     *
     * Bypasses [nativeDsp] and software volume scaling so PCM bits reach the DAC untouched.
     * When the input is 24-bit packed PCM and the DAC only exposes a 32-bit bit-perfect
     * container, each 24-bit sample is losslessly zero-padded into the upper 24 bits of
     * a 32-bit little-endian word (`[0x00, b0, b1, b2]`).
     */
    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private inner class UsbBitPerfectSink(
            private val audioManager: AudioManager,
            private val usbDevice: AudioDeviceInfo,
            private val mediaAttrs: FrameworkAudioAttributes,
            private val track: AudioTrack,
            private val sampleRate: Int,
            private val channelCount: Int,
            private val outputBytesPerFrame: Int,
            private val pack24To32: Boolean
    ) : InternalSink {

        override val isReady: Boolean
            get() = track.state == AudioTrack.STATE_INITIALIZED && !overriddenBySystem

        @Volatile
        private var overriddenBySystem = false

        @Volatile
        private var immediateMuteRequested = false

        private var isFirstBuffer = true
        private var basePresentationTimeUs = 0L
        private var writtenFrames = 0L

        /** Staging buffer used only when [pack24To32] is true. */
        private var packBuf: ByteBuffer = ByteBuffer.allocateDirect(0).order(ByteOrder.LITTLE_ENDIAN)

        private val mixerListener =
            AudioManager.OnPreferredMixerAttributesChangedListener { _, device, attrs ->
                if (device.id == usbDevice.id &&
                        attrs?.mixerBehavior != AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT
                ) {
                    Log.w(TAG, "Bit-perfect mixer attributes overridden externally — scheduling reroute")
                    overriddenBySystem = true
                    systemUsbRerouteNeeded.set(true)
                }
            }

        init {
            audioManager.addOnPreferredMixerAttributesChangedListener(
                    context.mainExecutor,
                    mixerListener
            )
        }

        override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {}

        override fun hasPendingData(): Boolean =
            !isFirstBuffer && (packBuf.hasRemaining() || queuedFrames() > 0)

        override fun handleBuffer(
                buffer: ByteBuffer,
                presentationTimeUs: Long,
                encodedAccessUnitCount: Int
        ): Boolean {
            if ((isPaused || immediateMuteRequested) && !isFirstBuffer) {
                return false
            }

            if (!isPaused && !immediateMuteRequested && track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                track.play()
            }

            if (isFirstBuffer) {
                basePresentationTimeUs = presentationTimeUs
                isFirstBuffer = false
                audioSinkListener?.onPositionAdvancing(System.currentTimeMillis() + 30)
            }

            return if (pack24To32) {
                writePacked24To32(buffer)
            } else {
                writeDirect(buffer)
            }
        }

        private fun writeDirect(buffer: ByteBuffer): Boolean {
            val remaining = buffer.remaining()
            if (remaining <= 0) return true

            val startPos = buffer.position()
            // AudioTrack.write(ByteBuffer, ...) advances buffer.position() by bytes accepted.
            val written = track.write(buffer, remaining, AudioTrack.WRITE_NON_BLOCKING)
            if (written < 0) {
                Log.e(TAG, "Bit-perfect AudioTrack write error: $written — scheduling fallback")
                overriddenBySystem = true
                systemUsbRerouteNeeded.set(true)
                return false
            }
            if (written > 0) {
                writtenFrames += written / outputBytesPerFrame
                feedVisualizerSlice(buffer, startPos, written)
            }
            return !buffer.hasRemaining()
        }

        private fun writePacked24To32(buffer: ByteBuffer): Boolean {
            // 1. Drain any previously packed bytes that didn't fit on the last call.
            if (packBuf.hasRemaining()) {
                val written = track.write(packBuf, packBuf.remaining(), AudioTrack.WRITE_NON_BLOCKING)
                if (written < 0) {
                    Log.e(TAG, "Bit-perfect AudioTrack write error (24->32): $written")
                    overriddenBySystem = true
                    systemUsbRerouteNeeded.set(true)
                    return false
                }
                if (written > 0) {
                    writtenFrames += written / outputBytesPerFrame
                }
                if (packBuf.hasRemaining()) return false
            }

            // 2. Pack incoming 24-bit samples into 32-bit little-endian containers.
            val inputBytesPerFrame = 3 * channelCount
            val availableFrames = buffer.remaining() / inputBytesPerFrame
            if (availableFrames <= 0) {
                buffer.position(buffer.limit())
                return true
            }

            val inputBytes = availableFrames * inputBytesPerFrame
            val outputBytes = availableFrames * outputBytesPerFrame
            if (packBuf.capacity() < outputBytes) {
                packBuf = ByteBuffer.allocateDirect(outputBytes).order(ByteOrder.LITTLE_ENDIAN)
            }

            val startPos = buffer.position()
            feedVisualizerSlice(buffer, startPos, inputBytes)

            packBuf.clear()
            val sampleCount = availableFrames * channelCount
            for (i in 0 until sampleCount) {
                val b0 = buffer.get()
                val b1 = buffer.get()
                val b2 = buffer.get()
                packBuf.put(0.toByte()) // LSB zero-pad (bit-exact in 32-bit LE PCM)
                packBuf.put(b0)
                packBuf.put(b1)
                packBuf.put(b2)
            }
            packBuf.flip()

            val written = track.write(packBuf, packBuf.remaining(), AudioTrack.WRITE_NON_BLOCKING)
            if (written < 0) {
                Log.e(TAG, "Bit-perfect AudioTrack write error (24->32): $written")
                overriddenBySystem = true
                systemUsbRerouteNeeded.set(true)
                return false
            }
            if (written > 0) {
                writtenFrames += written / outputBytesPerFrame
            }

            return !buffer.hasRemaining() && !packBuf.hasRemaining()
        }

        private fun feedVisualizerSlice(source: ByteBuffer, startPos: Int, byteCount: Int) {
            if (byteCount <= 0) return
            val dup = source.duplicate().order(source.order())
            dup.position(startPos)
            dup.limit(startPos + byteCount)
            val samples = snapshotToFloat(dup, currentEncoding)
            if (samples > 0) {
                visualizer.feedFloat(floatScratchBuffer, samples, channelCount)
            }
        }

        private fun queuedFrames(): Long {
            val played = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
            return (writtenFrames - played).coerceAtLeast(0L)
        }

        fun queuedLatencyMs(): Long = (queuedFrames() * 1000L / sampleRate).coerceAtLeast(40L)

        override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
            if (isFirstBuffer) return Long.MIN_VALUE
            val playedFrames = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
            return basePresentationTimeUs + (playedFrames * 1_000_000L / sampleRate)
        }

        override fun play() {
            immediateMuteRequested = false
            if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                track.play()
            }
        }

        override fun pause() {
            track.pause()
        }

        override fun flush() {
            track.pause()
            track.flush()
            packBuf.clear()
            packBuf.limit(0)
            isFirstBuffer = true
            writtenFrames = 0L
            immediateMuteRequested = false
            if (!isPaused) {
                track.play()
            }
        }

        override fun release() {
            // Unregister listener BEFORE clearing attributes so teardown doesn't self-trigger.
            runCatching { audioManager.removeOnPreferredMixerAttributesChangedListener(mixerListener) }
            runCatching {
                track.pause()
                track.flush()
                track.release()
            }
            runCatching { audioManager.clearPreferredMixerAttributes(mediaAttrs, usbDevice) }
            isBitPerfectStreamActive = false
            Log.i(TAG, "Android Bit-Perfect USB sink released")
        }

        override fun setVolume(volume: Float) {
            // Intentionally ignored: software gain alters PCM bits.
            // Hardware volume is managed by the USB DAC via Android's AudioManager.
        }

        override fun muteImmediately() {
            immediateMuteRequested = true
            runCatching { track.pause() }
        }
    }

    /**
     * Routes audio to the native AAudio stream.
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

        @Volatile
        private var immediateMuteRequested = false

        override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {}

        override fun hasPendingData(): Boolean = !isFirstBuffer

        override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
            if (!isPaused && !immediateMuteRequested && !stream.isRunning) {
                stream.start()
                startClock()
            }

            if ((isPaused || immediateMuteRequested) && !isFirstBuffer) {
                return false
            }

            if (isFirstBuffer) {
                basePresentationTimeUs = presentationTimeUs
                isFirstBuffer = false
                if (!isPaused) startClock()

                val latencyMs = stream.getLatencyMs().coerceAtLeast(10)
                audioSinkListener?.onPositionAdvancing(System.currentTimeMillis() + latencyMs)
            }

            val snapshot = buffer.slice().order(buffer.order())
            val sampleCount = snapshotToFloat(snapshot, currentEncoding)
            if (sampleCount > 0) {
                nativeDsp.processInPlace(floatScratchBuffer, sampleCount)
                visualizer.feedFloat(floatScratchBuffer, sampleCount, channelCount)
                val samplesWritten = stream.write(floatScratchBuffer, sampleCount)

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
            immediateMuteRequested = true
            stream.pause()
        }
    }

    /**
     * Routes audio to the native Oboe stream.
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

        @Volatile
        private var immediateMuteRequested = false

        override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {}

        override fun hasPendingData(): Boolean = !isFirstBuffer

        override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
            if (!isPaused && !immediateMuteRequested && !stream.isRunning) {
                stream.start()
                startClock()
            }

            if ((isPaused || immediateMuteRequested) && !isFirstBuffer) {
                return false
            }

            if (isFirstBuffer) {
                basePresentationTimeUs = presentationTimeUs
                isFirstBuffer = false
                if (!isPaused) startClock()

                val latencyMs = stream.getLatencyMs().coerceAtLeast(10)
                audioSinkListener?.onPositionAdvancing(System.currentTimeMillis() + latencyMs)
            }

            val snapshot = buffer.slice().order(buffer.order())
            val sampleCount = snapshotToFloat(snapshot, currentEncoding)
            if (sampleCount > 0) {
                nativeDsp.processInPlace(floatScratchBuffer, sampleCount)
                visualizer.feedFloat(floatScratchBuffer, sampleCount, channelCount)
                val samplesWritten = stream.write(floatScratchBuffer, sampleCount)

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
            immediateMuteRequested = true
            stream.pause()
        }
    }

    /**
     * Routes audio to the USB DAC via Felicity's userspace isochronous ring buffer driver.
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

        @Volatile
        private var immediateMuteRequested = false

        private val streamRate: Int = driver.getNegotiatedSampleRate().takeIf { it > 0 } ?: sampleRate

        private val resampler: NativeResampler? =
            if (streamRate != sampleRate) {
                Log.i(TAG, "USB DAC adaptive quirk — resampling $sampleRate Hz → $streamRate Hz")
                NativeResampler(sampleRate, streamRate, channelCount, USB_RESAMPLER_QUALITY)
            } else null

        private var resampleScratch = FloatArray(0)
        private var deviceLostReported = false

        private fun reportDeviceLost() {
            if (deviceLostReported) return
            deviceLostReported = true
            Log.w(TAG, "USB DAC reported lost — triggering disconnect handling")
            mainHandler.post { driver.onDeviceLost() }
        }

        private fun fitInputSamples(incomingSamples: Int, freeSamples: Int): Int {
            val resampler = resampler
            if (resampler == null) {
                return minOf(incomingSamples, freeSamples - (freeSamples % channelCount))
            }
            val freeFrames = freeSamples / channelCount
            var inFrames = minOf(
                    incomingSamples / channelCount,
                    (freeFrames.toLong() * sampleRate / streamRate).toInt()
            )
            while (inFrames > 0) {
                val excess = resampler.maxOutputFrames(inFrames) - freeFrames
                if (excess <= 0) break
                inFrames -= (excess.toLong() * sampleRate / streamRate).toInt() + 1
            }
            return maxOf(inFrames, 0) * channelCount
        }

        override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {}

        override fun hasPendingData(): Boolean = !isFirstBuffer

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
            if ((isPaused || immediateMuteRequested) && !isFirstBuffer) {
                return false
            }

            if (isFirstBuffer) {
                basePresentationTimeUs = presentationTimeUs
                isFirstBuffer = false
                if (!isPaused) startClock()
                audioSinkListener?.onPositionAdvancing(System.currentTimeMillis() + 50)
            }

            if (driver.isDeviceLost()) {
                reportDeviceLost()
                return false
            }

            if (!isPaused && !immediateMuteRequested && !ensureStreamRunning()) {
                return false
            }

            val snapshot = buffer.slice().order(buffer.order())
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
                    val outFrames = resampler.process(
                            floatScratchBuffer,
                            inFrames,
                            resampleScratch,
                            0,
                            maxOutFrames,
                            1.0f
                    )
                    if (outFrames > 0) {
                        driver.nativePushPcm(resampleScratch, 0, outFrames * channelCount)
                    }
                }
            }

            if (sampleCount < incomingSamples) {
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
            val latencyUs = 50_000L
            val actualElapsedUs = (totalPlayedUs - latencyUs).coerceAtLeast(0L)

            return basePresentationTimeUs + actualElapsedUs
        }

        override fun play() {
            immediateMuteRequested = false
            if (driver.getFreeSamples() < 0) driver.startStream()
            startClock()
        }

        override fun pause() {
            rebaseOnStreamRestart()
            driver.stopStream()
            pauseClock()
        }

        @Synchronized
        private fun rebaseOnStreamRestart() {
            if (isFirstBuffer) return
            val playedUs = driver.getPlaybackPositionUs(channelCount, streamRate)
            if (playedUs > 0) basePresentationTimeUs += playedUs
        }

        fun queuedLatencyMs(): Long {
            val queuedFrames = driver.getBufferedSamples() / channelCount
            return queuedFrames * 1000L / streamRate + USB_PIPELINE_LATENCY_MS
        }

        override fun flush() {
            driver.flushRingBuffer()
            resampler?.reset()
            isFirstBuffer = true
            accumulatedPlayedUs = 0L
            isClockRunning = false
        }

        override fun release() {
            driver.stopStream()
            resampler?.release()
            Log.i(TAG, "USB DAC native sink released")
        }

        override fun setVolume(volume: Float) {
            // USB volume is set via UAC control transfers at negotiation time.
        }

        override fun muteImmediately() {
            immediateMuteRequested = true
            rebaseOnStreamRestart()
            driver.stopStream()
        }
    }

    // -----------------------------------------------------------------------------------------
    // Shared Mixer Direct Access & External Route Refresh
    // -----------------------------------------------------------------------------------------

    /**
     * Allows SharedAudioMixer to push directly to the active hardware sink.
     */
    fun pushMixedBuffer(
            buffer: ByteBuffer,
            presentationTimeUs: Long,
            encodedAccessUnitCount: Int = 1
    ): Boolean {
        return !isReleased && handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
    }

    /**
     * Requests a safe playback-thread re-evaluation of the active route.
     * Call this whenever the user changes [USBOutputMode] (e.g., from your USB attach
     * chooser dialog or Audio Settings).
     */
    fun requestRouteRefresh() {
        systemUsbRerouteNeeded.set(true)
    }

    // -----------------------------------------------------------------------------------------
    // Routing state
    // -----------------------------------------------------------------------------------------

    private enum class SinkType { DEFAULT, AAUDIO, OBOE, USB, USB_BIT_PERFECT }

    private val defaultSinkDelegate = lazy { defaultSinkProvider() }
    private val defaultSink: DefaultAudioSink by defaultSinkDelegate

    private var activeSink: InternalSink = DefaultSinkWrapper()
    private var activeSinkType = SinkType.DEFAULT

    private var audioSinkListener: AudioSink.Listener? = null

    // -----------------------------------------------------------------------------------------
    // Format state
    // -----------------------------------------------------------------------------------------

    private var currentEncoding: Int = C.ENCODING_PCM_16BIT
    private var currentSampleRate: Int = 0
    private var currentChannelCount: Int = 0

    /** Cached so mid-stream swaps/fallbacks to [DefaultSinkWrapper] can configure it safely. */
    private var lastInputFormat: Format? = null
    private var lastSpecifiedBufferSize: Int = 0
    private var lastOutputChannels: IntArray? = null

    // -----------------------------------------------------------------------------------------
    // Playback state
    // -----------------------------------------------------------------------------------------

    private var isPaused: Boolean = true
    private var currentStreamSafeBufferMode: Boolean = false
    private var floatScratchBuffer: FloatArray = FloatArray(0)

    private val rerouteNeeded = AtomicBoolean(false)
    private val usbAttachPending = AtomicBoolean(false)
    private val usbDetachPending = AtomicBoolean(false)
    private val systemUsbRerouteNeeded = AtomicBoolean(false)

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var isReleased = false

    private var nativeSourceEnded = false
    private var nativeEndDeadlineMs = 0L

    // -----------------------------------------------------------------------------------------
    // Device change & USB DAC callbacks
    // -----------------------------------------------------------------------------------------

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            if (addedDevices.any { it.isBluetoothType() }) {
                Log.i(TAG, "Bluetooth output device added — scheduling stream reroute")
                rerouteNeeded.set(true)
            }
            if (addedDevices.any { it.isUsbOutputType() }) {
                Log.i(TAG, "System USB audio device added — scheduling USB route re-evaluation")
                systemUsbRerouteNeeded.set(true)
            }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            if (removedDevices.any { it.isBluetoothType() }) {
                Log.i(TAG, "Bluetooth output device removed — scheduling stream reroute")
                rerouteNeeded.set(true)
            }
            if (removedDevices.any { it.isUsbOutputType() }) {
                Log.i(TAG, "System USB audio device removed — scheduling USB route re-evaluation")
                systemUsbRerouteNeeded.set(true)
            }
        }
    }

    private val usbDacListener = object : UsbDacManager.Listener {
        override fun onUsbDacAttached(sampleRate: Int, channelCount: Int) {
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
        activeInstance = this
    }

    // -----------------------------------------------------------------------------------------
    // AudioSink implementation — routing core
    // -----------------------------------------------------------------------------------------

    private fun applyPendingUsbAttach() {
        if (!usbAttachPending.compareAndSet(true, false)) return
        if (isReleased || activeSinkType == SinkType.USB) return
        if (currentSampleRate <= 0 || currentChannelCount <= 0) return

        // Respect user choice: do not jump to custom USB driver if user explicitly picked
        // Android Bit-Perfect or Standard (UsbDacManager should also stay unclaimed in those modes).
        val mode = usbModeProvider()
        if (mode == USBOutputMode.ANDROID_BIT_PERFECT || mode == USBOutputMode.STANDARD) return

        val bitDepth = encodingToBitDepth(currentEncoding)
        Log.i(TAG, "Custom USB DAC attached mid-stream — switching to USB route " +
                "($currentSampleRate Hz / ${bitDepth}-bit / $currentChannelCount ch)")
        swapToSink(SinkType.USB, currentSampleRate, currentChannelCount, autoPlayIfUnpaused = false)
    }

    private fun applyPendingUsbDetach() {
        if (!usbDetachPending.compareAndSet(true, false)) return
        if (isReleased) return

        Log.i(TAG, "Custom USB DAC detached mid-stream — reverting to configured output sink")
        if (currentSampleRate > 0 && currentChannelCount > 0) {
            swapToSink(targetSinkType(), currentSampleRate, currentChannelCount, autoPlayIfUnpaused = true)
        } else {
            activeSink.release()
            activeSink = DefaultSinkWrapper()
            activeSinkType = SinkType.DEFAULT
        }
    }

    private fun applyPendingSystemUsbReroute() {
        if (!systemUsbRerouteNeeded.compareAndSet(true, false)) return
        if (isReleased || currentSampleRate <= 0 || currentChannelCount <= 0) return

        val desiredType = targetSinkType()
        if (desiredType == activeSinkType && activeSink.isReady) return

        Log.i(TAG, "System USB / mode change — switching route ($activeSinkType → $desiredType)")
        swapToSink(desiredType, currentSampleRate, currentChannelCount, autoPlayIfUnpaused = true)
    }

    /**
     * Releases the current sink, creates [desiredType] (recording its actual resolved type in
     * case of fallback), configures [DefaultSinkWrapper] if resolved to DEFAULT, and resumes
     * playback if requested and unpaused.
     */
    private fun swapToSink(
            desiredType: SinkType,
            sr: Int,
            ch: Int,
            autoPlayIfUnpaused: Boolean
    ) {
        activeSink.release()
        isAAudioStreamActive = false
        isOboeStreamActive = false
        isBitPerfectStreamActive = false

        val created = createSink(desiredType, sr, ch)
        activeSink = created.sink
        activeSinkType = created.type

        if (activeSinkType == SinkType.DEFAULT) {
            lastInputFormat?.let { fmt ->
                activeSink.configure(fmt, lastSpecifiedBufferSize, lastOutputChannels)
            }
        }
        if (autoPlayIfUnpaused && !isPaused) {
            activeSink.play()
        }
    }

    @Throws(AudioSink.ConfigurationException::class)
    override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
        val prevEnc = currentEncoding
        val enc = inputFormat.pcmEncoding.takeIf { it != Format.NO_VALUE } ?: currentEncoding
        currentEncoding = enc

        val sr = inputFormat.sampleRate.takeIf { it > 0 } ?: return
        val ch = inputFormat.channelCount.takeIf { it > 0 } ?: return

        val prevSr = currentSampleRate
        val prevCh = currentChannelCount
        currentSampleRate = sr
        currentChannelCount = ch

        lastInputFormat = inputFormat
        lastSpecifiedBufferSize = specifiedBufferSize
        lastOutputChannels = outputChannels

        val audioFormat = AudioProcessor.AudioFormat(sr, ch, currentEncoding)
        nativeDsp.configure(audioFormat)
        nativeDsp.flush()

        val targetType = targetSinkType()
        usbAttachPending.set(false)
        systemUsbRerouteNeeded.set(false)

        // Include encoding changes so bit-perfect and USB routes reopen on 16 <-> 24 <-> 32-bit switches.
        val formatChanged = sr != prevSr || ch != prevCh || enc != prevEnc
        val typeChanged = targetType != activeSinkType
        val streamBroken = !activeSink.isReady

        if (typeChanged || formatChanged || streamBroken) {
            activeSink.release()
            isAAudioStreamActive = false
            isOboeStreamActive = false
            isBitPerfectStreamActive = false

            val created = createSink(targetType, sr, ch)
            activeSink = created.sink
            activeSinkType = created.type
        }

        activeSink.configure(inputFormat, specifiedBufferSize, outputChannels)
    }

    @Throws(AudioSink.InitializationException::class, AudioSink.WriteException::class)
    override fun handleBuffer(
            buffer: ByteBuffer,
            presentationTimeUs: Long,
            encodedAccessUnitCount: Int
    ): Boolean {
        if (rerouteNeeded.compareAndSet(true, false)) {
            rerouteStreamForDeviceChange()
        }
        applyPendingUsbAttach()
        applyPendingUsbDetach()
        applyPendingSystemUsbReroute()
        return activeSink.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
    }

    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        return activeSink.getCurrentPositionUs(sourceEnded)
    }

    override fun play() {
        applyPendingUsbAttach()
        applyPendingUsbDetach()
        applyPendingSystemUsbReroute()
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
        applyPendingSystemUsbReroute()
        nativeSourceEnded = false
        nativeEndDeadlineMs = 0L
        visualizer.clearPendingFrames()
        activeSink.flush()
    }

    @Throws(AudioSink.WriteException::class)
    override fun playToEndOfStream() {
        if (activeSinkType == SinkType.DEFAULT) {
            defaultSink.playToEndOfStream()
        } else {
            nativeSourceEnded = true
            val latencyMs = when (activeSinkType) {
                SinkType.AAUDIO -> (activeSink as? AaudioNativeSink)
                    ?.stream?.getLatencyMs()?.coerceAtLeast(40) ?: 100
                SinkType.OBOE -> (activeSink as? OboeNativeSink)
                    ?.stream?.getLatencyMs()?.coerceAtLeast(40) ?: 100
                SinkType.USB_BIT_PERFECT -> (activeSink as? UsbBitPerfectSink)
                    ?.queuedLatencyMs()?.toInt()?.coerceAtLeast(40) ?: 100
                else -> (activeSink as? UsbNativeSink)
                    ?.queuedLatencyMs()?.toInt()?.coerceAtLeast(40) ?: 200
            }
            nativeEndDeadlineMs = System.currentTimeMillis() + latencyMs
        }
    }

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
        isBitPerfectStreamActive = false
    }

    override fun release() {
        isReleased = true
        UsbDacManager.removeListener(usbDacListener)
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        audioManager?.unregisterAudioDeviceCallback(audioDeviceCallback)
        activeSink.release()
        if (defaultSinkDelegate.isInitialized()) defaultSink.release()

        isAAudioStreamActive = false
        isOboeStreamActive = false
        isBitPerfectStreamActive = false

        if (activeInstance === this) activeInstance = null
    }

    // -----------------------------------------------------------------------------------------
    // AudioSink implementation — ExoPlayer state methods delegated to DefaultAudioSink
    // -----------------------------------------------------------------------------------------

    override fun setListener(listener: AudioSink.Listener) {
        audioSinkListener = listener
        defaultSink.setListener(listener)
    }

    override fun supportsFormat(format: Format): Boolean = defaultSink.supportsFormat(format)

    override fun getFormatSupport(format: Format): Int = defaultSink.getFormatSupport(format)

    override fun hasPendingData(): Boolean = activeSink.hasPendingData()

    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
        defaultSink.playbackParameters = playbackParameters
    }

    override fun getPlaybackParameters(): PlaybackParameters = defaultSink.playbackParameters

    override fun setSkipSilenceEnabled(skipSilenceEnabled: Boolean) {
        defaultSink.setSkipSilenceEnabled(skipSilenceEnabled)
    }

    override fun getSkipSilenceEnabled(): Boolean = defaultSink.skipSilenceEnabled

    override fun handleDiscontinuity() {
        if (activeSinkType == SinkType.DEFAULT) {
            defaultSink.handleDiscontinuity()
        } else {
            audioSinkListener?.onPositionDiscontinuity()
        }
    }

    override fun setAudioAttributes(audioAttributes: AudioAttributes) {
        defaultSink.setAudioAttributes(audioAttributes)
    }

    override fun getAudioAttributes(): AudioAttributes = defaultSink.audioAttributes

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
                ?: 40_000L
            SinkType.OBOE -> (activeSink as? OboeNativeSink)
                ?.stream?.getLatencyMs()
                ?.coerceAtLeast(10)
                ?.let { it * 1000L }
                ?: 40_000L
            SinkType.USB_BIT_PERFECT -> (activeSink as? UsbBitPerfectSink)
                ?.queuedLatencyMs()
                ?.times(1000L)
                ?: 100_000L
            SinkType.USB -> 200_000L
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

    private fun configuredStandardSinkType(): SinkType = when (AudioPreferences.getOutputSink()) {
        AudioPreferences.SINK_AAUDIO -> SinkType.AAUDIO
        AudioPreferences.SINK_OBOE -> SinkType.OBOE
        else -> SinkType.DEFAULT
    }

    /**
     * Resolves the desired [SinkType] using the user's [USBOutputMode], active USB state,
     * and Android 14+ system USB DAC visibility.
     */
    private fun targetSinkType(): SinkType {
        val usbMode = usbModeProvider()

        return when (usbMode) {
            USBOutputMode.STANDARD -> configuredStandardSinkType()

            USBOutputMode.CUSTOM_DRIVER -> {
                if (UsbDacManager.isActive) SinkType.USB else configuredStandardSinkType()
            }

            USBOutputMode.ANDROID_BIT_PERFECT -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                        !UsbDacManager.isActive &&
                        findSystemUsbOutputDevice(context) != null
                ) {
                    SinkType.USB_BIT_PERFECT
                } else {
                    configuredStandardSinkType()
                }
            }

            USBOutputMode.AUTO -> {
                when {
                    UsbDacManager.isActive -> SinkType.USB
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                            findSystemUsbOutputDevice(context) != null -> SinkType.USB_BIT_PERFECT
                    else -> configuredStandardSinkType()
                }
            }
        }
    }

    /**
     * Opens and returns the [CreatedSink] (actual sink + resolved [SinkType]).
     * Always falls back cleanly if the requested hardware route cannot be opened.
     */
    private fun createSink(type: SinkType, sr: Int, ch: Int): CreatedSink = when (type) {
        SinkType.DEFAULT -> CreatedSink(DefaultSinkWrapper(), SinkType.DEFAULT)

        SinkType.AAUDIO -> {
            val useSafeBuffers = isBluetoothOutputActive()
            if (useSafeBuffers) Log.i(TAG, "Bluetooth detected — opening AAudio stream in safe-buffer mode")
            val stream = AAudioOutputProcessor(sr, ch, useSafeBuffers)
            if (stream.isReady) {
                currentStreamSafeBufferMode = useSafeBuffers
                isAAudioStreamActive = true
                Log.i(TAG, "AAudio route created — $sr Hz / $ch ch / " +
                        "${stream.getActualFormatName()} / safeBuffers=$useSafeBuffers")
                CreatedSink(AaudioNativeSink(stream, ch), SinkType.AAUDIO)
            } else {
                Log.e(TAG, "AAudio stream creation failed for $sr Hz / $ch ch — falling back to AudioTrack")
                isAAudioStreamActive = false
                CreatedSink(DefaultSinkWrapper(), SinkType.DEFAULT)
            }
        }

        SinkType.OBOE -> {
            val useSafeBuffers = isBluetoothOutputActive()
            if (useSafeBuffers) Log.i(TAG, "Bluetooth detected — opening Oboe stream in safe-buffer mode")
            val stream = OboeOutputProcessor(sr, ch, useSafeBuffers)
            if (stream.isReady) {
                currentStreamSafeBufferMode = useSafeBuffers
                isOboeStreamActive = true
                Log.i(TAG, "Oboe route created — $sr Hz / $ch ch / " +
                        "api=${stream.getActualApiName()} / safeBuffers=$useSafeBuffers")
                CreatedSink(OboeNativeSink(stream, ch), SinkType.OBOE)
            } else {
                Log.e(TAG, "Oboe stream creation failed for $sr Hz / $ch ch — falling back to AudioTrack")
                isOboeStreamActive = false
                CreatedSink(DefaultSinkWrapper(), SinkType.DEFAULT)
            }
        }

        SinkType.USB -> {
            val bitDepth = encodingToBitDepth(currentEncoding)
            val driver = UsbDacDriver.getInstance(context)
            driver.negotiateFormat(sr, bitDepth, ch)
            Log.i(TAG, "Custom USB DAC route created — $sr Hz / ${bitDepth}-bit / $ch ch")
            CreatedSink(UsbNativeSink(driver, sr, ch), SinkType.USB)
        }

        SinkType.USB_BIT_PERFECT -> {
            val bpSink = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                createBitPerfectSinkOrNull(sr, ch, currentEncoding)
            } else {
                null
            }
            if (bpSink != null) {
                isBitPerfectStreamActive = true
                CreatedSink(bpSink, SinkType.USB_BIT_PERFECT)
            } else {
                Log.w(TAG, "Android Bit-Perfect unavailable for $sr Hz / $ch ch / enc=$currentEncoding — falling back")
                isBitPerfectStreamActive = false
                createSink(configuredStandardSinkType(), sr, ch)
            }
        }
    }

    /**
     * Attempts to configure [AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT] on the connected
     * USB output device and build a matching [AudioTrack].
     *
     * Tries an exact encoding match first, then falls back to lossless 24-in-32 zero-padding
     * if the track is 24-bit and the DAC only exposes a 32-bit bit-perfect container.
     */
    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun createBitPerfectSinkOrNull(
            sr: Int,
            ch: Int,
            media3Encoding: Int
    ): UsbBitPerfectSink? {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return null
        val usbDevice = findSystemUsbOutputDevice(context) ?: return null
        val desiredFrameworkEncoding = media3ToFrameworkEncoding(media3Encoding) ?: return null
        val channelMask = Util.getAudioTrackChannelConfig(ch)
        if (channelMask == FrameworkAudioFormat.CHANNEL_INVALID) return null

        val supported = runCatching { audioManager.getSupportedMixerAttributes(usbDevice) }
            .onFailure { Log.w(TAG, "getSupportedMixerAttributes failed", it) }
            .getOrNull()
            ?: return null

        val bitPerfectCandidates = supported.filter {
            it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT &&
                    it.format.sampleRate == sr &&
                    it.format.channelMask == channelMask
        }

        // 1. Exact format match
        var pack24To32 = false
        var chosen = bitPerfectCandidates.firstOrNull {
            it.format.encoding == desiredFrameworkEncoding
        }

        // 2. Lossless 24-bit -> 32-bit container fallback for DACs that only advertise 32-bit
        if (chosen == null && media3Encoding == C.ENCODING_PCM_24BIT) {
            chosen = bitPerfectCandidates.firstOrNull {
                it.format.encoding == FrameworkAudioFormat.ENCODING_PCM_32BIT
            }
            if (chosen != null) pack24To32 = true
        }

        val mixerAttrs = chosen ?: return null

        // USAGE_MEDIA is required for USB preferred mixer attributes.
        val mediaAttrs = FrameworkAudioAttributes.Builder()
            .setUsage(FrameworkAudioAttributes.USAGE_MEDIA)
            .setContentType(FrameworkAudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

        val applied = runCatching {
            audioManager.setPreferredMixerAttributes(mediaAttrs, usbDevice, mixerAttrs)
        }.onFailure {
            Log.w(TAG, "setPreferredMixerAttributes failed (is MODIFY_AUDIO_SETTINGS in manifest?)", it)
        }.getOrDefault(false)

        if (!applied) return null

        val format = mixerAttrs.format
        val minBufSize = AudioTrack.getMinBufferSize(format.sampleRate, format.channelMask, format.encoding)
        if (minBufSize <= 0) {
            runCatching { audioManager.clearPreferredMixerAttributes(mediaAttrs, usbDevice) }
            return null
        }

        val outputBytesPerSample = frameworkBytesPerSample(format.encoding)
        val outputBytesPerFrame = outputBytesPerSample * ch
        val bufferSizeBytes = ((minBufSize * 2) / outputBytesPerFrame).coerceAtLeast(1) * outputBytesPerFrame

        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(mediaAttrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferSizeBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.onFailure {
            Log.e(TAG, "Failed to build bit-perfect AudioTrack", it)
            runCatching { audioManager.clearPreferredMixerAttributes(mediaAttrs, usbDevice) }
        }.getOrNull() ?: return null

        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            runCatching { audioManager.clearPreferredMixerAttributes(mediaAttrs, usbDevice) }
            return null
        }

        track.preferredDevice = usbDevice

        Log.i(TAG, "Android Bit-Perfect USB route created — " +
                "${format.sampleRate} Hz / ${outputBytesPerSample * 8}-bit / $ch ch " +
                "(pack24To32=$pack24To32, device=${usbDevice.productName})")

        return UsbBitPerfectSink(
                audioManager = audioManager,
                usbDevice = usbDevice,
                mediaAttrs = mediaAttrs,
                track = track,
                sampleRate = format.sampleRate,
                channelCount = ch,
                outputBytesPerFrame = outputBytesPerFrame,
                pack24To32 = pack24To32
        )
    }

    private fun rerouteStreamForDeviceChange() {
        if (currentSampleRate <= 0 || currentChannelCount <= 0) return
        if (activeSinkType == SinkType.USB || activeSinkType == SinkType.USB_BIT_PERFECT) return

        val sink = AudioPreferences.getOutputSink()
        if (sink != AudioPreferences.SINK_AAUDIO && sink != AudioPreferences.SINK_OBOE) return

        val needSafeBuffers = isBluetoothOutputActive()
        if (needSafeBuffers == currentStreamSafeBufferMode && activeSink.isReady) {
            Log.d(TAG, "Route change detected but stream mode is already correct (safeBuffers=$needSafeBuffers) — skipping")
            return
        }

        Log.i(TAG, "Rerouting — safeBuffers: $currentStreamSafeBufferMode → $needSafeBuffers")
        val targetType = if (sink == AudioPreferences.SINK_AAUDIO) SinkType.AAUDIO else SinkType.OBOE
        swapToSink(targetType, currentSampleRate, currentChannelCount, autoPlayIfUnpaused = true)
    }

    // -----------------------------------------------------------------------------------------
    // PCM conversion & device helpers
    // -----------------------------------------------------------------------------------------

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

    private fun encodingToBitDepth(encoding: Int): Int = when (encoding) {
        C.ENCODING_PCM_8BIT -> 8
        C.ENCODING_PCM_16BIT -> 16
        C.ENCODING_PCM_24BIT -> 24
        C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 32
        else -> 16
    }

    private fun media3ToFrameworkEncoding(encoding: Int): Int? = when (encoding) {
        C.ENCODING_PCM_8BIT -> FrameworkAudioFormat.ENCODING_PCM_8BIT
        C.ENCODING_PCM_16BIT -> FrameworkAudioFormat.ENCODING_PCM_16BIT
        C.ENCODING_PCM_24BIT -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            FrameworkAudioFormat.ENCODING_PCM_24BIT_PACKED
        } else null
        C.ENCODING_PCM_32BIT -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            FrameworkAudioFormat.ENCODING_PCM_32BIT
        } else null
        else -> null // Float PCM is not supported for bit-perfect USB mixer behavior
    }

    private fun frameworkBytesPerSample(frameworkEncoding: Int): Int = when (frameworkEncoding) {
        FrameworkAudioFormat.ENCODING_PCM_8BIT -> 1
        FrameworkAudioFormat.ENCODING_PCM_16BIT -> 2
        FrameworkAudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
        FrameworkAudioFormat.ENCODING_PCM_32BIT, FrameworkAudioFormat.ENCODING_PCM_FLOAT -> 4
        else -> 2
    }

    private fun isBluetoothOutputActive(): Boolean {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return false
        return audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.isBluetoothType() }
    }

    private fun AudioDeviceInfo.isBluetoothType(): Boolean {
        return type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        (type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                                type == AudioDeviceInfo.TYPE_BLE_SPEAKER))
    }

    companion object {
        private const val TAG = "FelicityAudioSink"

        private const val MIN_PARTIAL_PUSH_SAMPLES = 4096
        private const val USB_RESAMPLER_QUALITY = 32
        private const val USB_PIPELINE_LATENCY_MS = 100L
        private const val STREAM_RESTART_BACKOFF_NS = 500_000_000L

        @Volatile
        var isAAudioStreamActive: Boolean = false

        @Volatile
        var isOboeStreamActive: Boolean = false

        @Volatile
        var isBitPerfectStreamActive: Boolean = false

        @SuppressLint("StaticFieldLeak")
        @Volatile
        private var activeInstance: FelicityAudioSink? = null

        private fun AudioDeviceInfo.isUsbOutputType(): Boolean =
            type == AudioDeviceInfo.TYPE_USB_DEVICE || type == AudioDeviceInfo.TYPE_USB_HEADSET

        private fun findSystemUsbOutputDevice(context: Context): AudioDeviceInfo? {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                ?: return null
            return audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .firstOrNull { it.isUsbOutputType() }
        }

        /**
         * Probes live Android 14+ bit-perfect availability for your Settings UI
         * or USB-attach chooser dialog.
         */
        fun probeNativeBitPerfectSupport(context: Context): NativeBitPerfectStatus {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                return NativeBitPerfectStatus.RequiresAndroid14
            }
            if (UsbDacManager.isActive) {
                return NativeBitPerfectStatus.HeldByCustomDriver
            }
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                ?: return NativeBitPerfectStatus.NoUsbDacVisible
            val usbDevice = findSystemUsbOutputDevice(context)
                ?: return NativeBitPerfectStatus.NoUsbDacVisible

            val rates = runCatching { audioManager.getSupportedMixerAttributes(usbDevice) }
                .getOrDefault(emptyList())
                .filter { it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT }
                .map { it.format.sampleRate }

            return if (rates.isNotEmpty()) {
                NativeBitPerfectStatus.Available(
                        maxSampleRate = rates.max(),
                        deviceName = usbDevice.productName?.toString().orEmpty()
                )
            } else {
                NativeBitPerfectStatus.UnsupportedByOemOrDac
            }
        }

        /**
         * Silences whichever native route is currently active immediately from any thread.
         */
        fun requestImmediatePause() {
            activeInstance?.activeSink?.muteImmediately()
        }

        /**
         * Triggers a safe playback-thread route switch after the user changes [USBOutputMode]
         * or dismisses a USB-attach chooser dialog.
         */
        fun requestRouteRefresh() {
            activeInstance?.requestRouteRefresh()
        }
    }
}
