package app.simple.felicity.engine.model

/**
 * Immutable snapshot of the complete audio pipeline state at a single point in time.
 *
 * Populated by [FelicityPlayerService.buildAndPushSnapshot] and pushed to
 * [AudioPipelineManager] for display in [AudioPipelineDialog]. Every field represents
 * a specific layer of the pipeline from the encoded source file through to the
 * hardware output device.
 *
 * @author Hamza417
 */
data class AudioPipelineSnapshot(
        // Track Info
        val trackFormat: String, // e.g., "FLAC"
        val bitDepth: Int,       // e.g., 16, 24
        val sampleRateHz: Int,   // e.g., 44100
        val bitrateKbps: Int,
        val channels: Int,

        // Decoder Info
        val decoderName: String, // e.g., "c2.android.flac.decoder", ffmpeg, etc.

        // Resampler State (From Audio Engine)
        val inputSampleRate: Int,
        val outputSampleRate: Int,
        /** Who is resampling: `"None"`, `"Software"`, `"Hardware (HAL)"`, or `"SW + HW"`. */
        val resamplerType: String,
        /** Resampler implementation quality: `"Passthrough"`, `"Android SRC"`, `"HAL Native"`, or `"Android SRC + HAL"`. */
        val resamplerQuality: String,
        /** Theoretical Nyquist anti-aliasing cutoff in Hz; `0` when resampling is bypassed. */
        val resamplerCutoffHz: Int,
        val effectiveInputSampleRate: Int, // Effective input sample rate after resampling (e.g., 44100, 48000, etc.)
        val effectiveOutputSampleRate: Int, // Effective output sample rate after resampling (e.g., 44100, 48000, etc.)

        // DSP State
        val dspFormat: String,   // e.g., "Float32"
        val dspSampleRate: Int,
        val activeEqName: String?,
        val stereoExpandPercent: Int,
        val buffers: String, // e.g., "e.g. 2x (40ms, 1800 audio frames)"
        val latencyMs: Int, // Total latency from source to output in milliseconds
        val visualizerLatencyMs: Int, // Latency of the visualizer data relative to the output signal in milliseconds
        val replayGainTrackGain: String?,
        val replayGainTrackPeak: String?,
        val replayGainAlbumGain: String?,
        val replayGainAlbumPeak: String?,
        val appliedReplayGainDb: Float,

        /**
         * Active audio output API mode.
         * "AudioTrack" for the standard Android pipeline; "AAudio (Low Latency)" when the
         * direct-to-HAL [app.simple.felicity.engine.processors.AAudioOutputProcessor] path is active.
         */
        val audioOutputMode: String,

        // Hardware Output Device
        val deviceName: String,         // e.g., "realme Buds T310"
        val deviceBitDepthIn: Int,      // e.g., 16
        val deviceBitDepthOut: Int,     // e.g., 24
        val deviceSampleRate: Int,

        /** Resolved output device class: `"USB"`, `"HEADSET"`, `"BLUETOOTH"`, `"SPEAKER"`, `"UNKNOWN"`. */
        val outputDeviceType: String = "UNKNOWN",

        /** True when the source codec is lossless (FLAC, WAV, ALAC, AIFF, APE, TTA, WV). */
        val isLossless: Boolean = false,

        /** True when the source is ALAC (including ALAC carried inside m4a/mp4). */
        val isAlac: Boolean = false,

        /**
         * Bit depth reported by the compressed container / extractor (e.g. 24 for a 24-bit
         * FLAC), independent of the decoded PCM depth in [deviceBitDepthIn]. 0 when the
         * container does not carry a meaningful depth (lossy codecs) or the extractor did
         * not report one.
         */
        val containerBitDepth: Int = 0,

        /** Sample rate the active HAL-level route actually runs at, or 0 when unknown. */
        val halSampleRate: Int = 0,

        /** Bit depth the active HAL-level route actually runs at, or 0 when unknown. */
        val halBitDepth: Int = 0,

        /** Human-readable description of the active HAL route format, e.g. `"PCM_FLOAT (32-bit)"`. */
        val halFormat: String = "",

        /**
         * True when the platform itself declares advanced audio support (pro audio or
         * low-latency feature), as opposed to the app merely opening a native route.
         */
        val platformAdvancedOutput: Boolean = false,

        /**
         * Sample rates advertised by the active direct USB DAC (UAC descriptor list merged
         * with the Android device profile), sorted ascending. Empty for non-USB routes.
         */
        val usbSupportedSampleRates: List<Int> = emptyList(),

        /** Path fidelity score computed by [app.simple.felicity.engine.scoring.PipelineScorer]. */
        val fidelityScore: PipelineScore = PipelineScore.EMPTY,

        /** Signal processing score computed by [app.simple.felicity.engine.scoring.PipelineScorer]. */
        val dspScore: PipelineScore = PipelineScore.EMPTY
) {
    override fun toString(): String {
        return "AudioPipelineSnapshot(trackFormat='$trackFormat'," +
                " bitDepth=$bitDepth," +
                " sampleRateHz=$sampleRateHz," +
                " bitrateKbps=$bitrateKbps," +
                " channels=$channels," +
                " decoderName='$decoderName'," +
                " inputSampleRate=$inputSampleRate," +
                " outputSampleRate=$outputSampleRate," +
                " resamplerType='$resamplerType'," +
                " resamplerQuality='$resamplerQuality'," +
                " resamplerCutoffHz=$resamplerCutoffHz," +
                " dspFormat='$dspFormat'," +
                " dspSampleRate=$dspSampleRate," +
                " activeEqName=$activeEqName," +
                " stereoExpandPercent=$stereoExpandPercent," +
                " buffers='$buffers'," +
                " latencyMs=$latencyMs," +
                " replayGainTrackGain=$replayGainTrackGain," +
                " replayGainTrackPeak=$replayGainTrackPeak," +
                " replayGainAlbumGain=$replayGainAlbumGain," +
                " replayGainAlbumPeak=$replayGainAlbumPeak," +
                " appliedReplayGainDb=$appliedReplayGainDb," +
                " audioOutputMode='$audioOutputMode'," +
                " deviceName='$deviceName'," +
                " deviceBitDepthIn=$deviceBitDepthIn," +
                " deviceBitDepthOut=$deviceBitDepthOut," +
                " deviceSampleRate=$deviceSampleRate," +
                " outputDeviceType='$outputDeviceType'," +
                " isLossless=$isLossless," +
                " isAlac=$isAlac," +
                " containerBitDepth=$containerBitDepth," +
                " halSampleRate=$halSampleRate," +
                " halBitDepth=$halBitDepth," +
                " halFormat='$halFormat'," +
                " platformAdvancedOutput=$platformAdvancedOutput," +
                " usbSupportedSampleRates=$usbSupportedSampleRates," +
                " fidelityScore=${fidelityScore.total}," +
                " dspScore=${dspScore.total})"
    }
}