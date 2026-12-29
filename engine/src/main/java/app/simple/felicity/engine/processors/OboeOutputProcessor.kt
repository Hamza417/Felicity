package app.simple.felicity.engine.processors

import android.util.Log

/**
 * JNI handle for a native Oboe output stream.
 *
 * Oboe is Google's C++ audio library that sits on top of both AAudio and OpenSL ES.
 * On devices running Android 8.0 (API 26) or higher it routes through AAudio for
 * low latency; on older devices it falls back to OpenSL ES automatically, giving you
 * the best available path without any extra code on the Kotlin side.
 *
 * This class is **not** an [androidx.media3.common.audio.AudioProcessor]. It is a thin
 * Kotlin wrapper around the native OboeContext defined in oboe-player.cpp and is
 * intended to be owned and driven exclusively by [FelicityAudioSink].
 *
 * Lifecycle:
 * ```
 * OboeOutputProcessor(sampleRate, channelCount, useSafeBuffers)
 *     .start()
 *     .write(floatPcm, length)   // audio thread
 *     .stop()
 *     .release()
 * ```
 *
 * @param sampleRate     Target sample rate in Hz.
 * @param channelCount   Number of interleaved output channels (1 = mono, 2 = stereo).
 * @param useSafeBuffers Pass `true` when a Bluetooth output device is active to use
 *                       a larger buffer size that prevents the A2DP stack from starving.
 *
 * @author Hamza417
 */
class OboeOutputProcessor(
        sampleRate: Int,
        channelCount: Int,
        useSafeBuffers: Boolean = false
) {

    private var nativeHandle: Long = 0L

    /**
     * Tracks whether the native stream is currently started and running.
     *
     * This delegates straight to the native `OboeContext::running` flag on every
     * read instead of caching a Kotlin-side boolean. That matters for disconnect
     * recovery: if the audio HAL forcibly disconnects the stream (most commonly
     * because a phone call took over the DSP), Oboe's own error callback flips
     * the native flag to `false` and reopens a fresh stream in the background.
     * Reading it live here is what lets [FelicityAudioSink]'s existing
     * `if (!isPaused && !stream.isRunning) stream.start()` auto-restart check in
     * `handleBuffer` notice the disconnect and resume playback automatically once
     * recovery finishes — with no extra plumbing on the Kotlin side.
     */
    val isRunning: Boolean
        get() = nativeHandle != 0L && nativeOboeIsRunning(nativeHandle)

    init {
        nativeHandle = nativeOboeCreate(sampleRate, channelCount, useSafeBuffers)
        if (nativeHandle == 0L) {
            Log.e(TAG, "nativeOboeCreate returned 0 — check logcat for native errors")
        }
    }

    /** True when the native stream was opened successfully and is ready to accept audio. */
    val isReady: Boolean
        get() = nativeHandle != 0L

    /**
     * Starts the stream so it is ready to receive audio data.
     *
     * @return True on success, false if the native stream was never opened.
     */
    fun start(): Boolean {
        if (nativeHandle == 0L) return false
        return nativeOboeStart(nativeHandle)
    }

    /**
     * Sends the first [length] samples from [pcmBuffer] to the hardware.
     * The native layer handles any format conversion the HAL requires.
     *
     * The write is non-blocking: the hardware buffer may be momentarily full,
     * in which case fewer than [length] samples are accepted. Callers must
     * check the returned count and retry with the remainder rather than
     * assuming the whole buffer was consumed — that assumption is what used
     * to make pause() wait for a whole backlog of already-decoded audio to
     * drain before it could take effect.
     *
     * @param pcmBuffer Interleaved float32 PCM scratch buffer.
     * @param length    Number of valid samples to write from the start of the array.
     * @return Number of samples actually accepted by the hardware, or -1 on error.
     */
    fun write(pcmBuffer: FloatArray, length: Int): Int {
        if (nativeHandle == 0L) return 0
        val buf = if (pcmBuffer.size == length) pcmBuffer else pcmBuffer.copyOf(length)
        return nativeOboeWrite(nativeHandle, buf)
    }

    /**
     * Returns the estimated output latency in milliseconds,
     * or -1 if the stream is not open or the value is unavailable.
     */
    fun getLatencyMs(): Int {
        if (nativeHandle == 0L) return -1
        return nativeOboeGetLatencyMs(nativeHandle)
    }

    /**
     * Returns the estimated playback position in microseconds using Oboe's
     * hardware timestamp API. Returns -1 when the stream is not running
     * or the timestamp is not yet available.
     *
     * @param sourceEnded True when the audio source has finished delivering data.
     */
    fun getPlaybackPositionUs(sourceEnded: Boolean): Long {
        if (nativeHandle == 0L) return -1L
        return nativeOboeGetPlaybackPositionUs(nativeHandle, sourceEnded)
    }

    /**
     * Returns a human-readable label describing the audio API Oboe chose at runtime
     * (either "AAudio" or "OpenSL ES"), suitable for the pipeline snapshot display.
     */
    fun getActualApiName(): String {
        if (nativeHandle == 0L) return "Unknown"
        return nativeOboeGetApiName(nativeHandle)
    }

    /**
     * Returns the PCM format Oboe/HAL actually negotiated: 1 = I16, 2 = Float,
     * or -1 when the stream is closed.
     */
    fun getActualFormat(): Int {
        if (nativeHandle == 0L) return -1
        return nativeOboeGetActualFormat(nativeHandle)
    }

    /**
     * Human-readable label for [getActualFormat], matching the AAudio labels used in
     * the pipeline snapshot.
     */
    fun getActualFormatName(): String = when (getActualFormat()) {
        FORMAT_I16 -> "PCM_I16 (16-bit, converted)"
        FORMAT_FLOAT -> "PCM_FLOAT (32-bit)"
        else -> "Unknown"
    }

    /** Actual sample rate reported by the opened stream, or 0 when closed. */
    fun getActualSampleRate(): Int {
        if (nativeHandle == 0L) return 0
        return nativeOboeGetActualSampleRate(nativeHandle)
    }

    /** Pauses output without closing the stream. Safe to restart via [start]. */
    fun pause() {
        if (nativeHandle == 0L) return
        nativeOboePause(nativeHandle)
    }

    /** Pauses output without closing the stream. Safe to restart via [start]. */
    fun stop() {
        if (nativeHandle == 0L) return
        nativeOboeStop(nativeHandle)
    }

    /** Stops, closes, and frees all native resources. Must not be used after this call. */
    fun release() {
        if (nativeHandle == 0L) return
        nativeOboeDestroy(nativeHandle)
        nativeHandle = 0L
        Log.i(TAG, "OboeOutputProcessor released")
    }

    private external fun nativeOboeCreate(sampleRate: Int, channelCount: Int, useSafeBuffers: Boolean): Long
    private external fun nativeOboeStart(handle: Long): Boolean

    /**
     * @return Number of samples actually written to the hardware buffer (may be
     *         less than [pcmBuffer]'s size when the buffer is momentarily full),
     *         or -1 on error.
     */
    private external fun nativeOboeWrite(handle: Long, pcmBuffer: FloatArray): Int
    private external fun nativeOboeGetLatencyMs(handle: Long): Int
    private external fun nativeOboeGetPlaybackPositionUs(handle: Long, sourceEnded: Boolean): Long
    private external fun nativeOboeGetApiName(handle: Long): String
    private external fun nativeOboeGetActualFormat(handle: Long): Int
    private external fun nativeOboeGetActualSampleRate(handle: Long): Int

    /** Live native running state — see [isRunning]. */
    private external fun nativeOboeIsRunning(handle: Long): Boolean
    private external fun nativeOboePause(handle: Long)
    private external fun nativeOboeStop(handle: Long)
    private external fun nativeOboeDestroy(handle: Long)

    companion object {
        private const val TAG = "OboeOutputProcessor"
        private const val FORMAT_I16 = 1
        private const val FORMAT_FLOAT = 2
    }
}

