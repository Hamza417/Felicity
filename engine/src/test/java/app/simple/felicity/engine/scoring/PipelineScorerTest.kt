package app.simple.felicity.engine.scoring

import app.simple.felicity.engine.model.AudioPipelineSnapshot
import app.simple.felicity.engine.model.PipelineScore
import app.simple.felicity.engine.model.PipelineScorePreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [PipelineScorer], covering the path-fidelity rules, the DSP rules, the
 * 44.1 / 48 kHz resampling penalties and the orthogonality guarantee between the axes.
 */
class PipelineScorerTest {

    private fun snapshot(
            trackFormat: String = "FLAC",
            bitDepth: Int = 24,
            sampleRateHz: Int = 96_000,
            inputSampleRate: Int = 96_000,
            outputSampleRate: Int = 96_000,
            deviceSampleRate: Int = 96_000,
            dspSampleRate: Int = 96_000,
            resamplerType: String = "None",
            dspFormat: String = "Float32",
            audioOutputMode: String = "USB DAC (Direct)",
            outputDeviceType: String = "USB",
            deviceBitDepthIn: Int = 24,
            deviceBitDepthOut: Int = 24,
            isLossless: Boolean = true,
            isAlac: Boolean = false,
            appliedReplayGainDb: Float = 0f
    ): AudioPipelineSnapshot = AudioPipelineSnapshot(
            trackFormat = trackFormat,
            bitDepth = bitDepth,
            sampleRateHz = sampleRateHz,
            bitrateKbps = 1_411,
            channels = 2,
            decoderName = "Test Decoder",
            inputSampleRate = inputSampleRate,
            outputSampleRate = outputSampleRate,
            resamplerType = resamplerType,
            resamplerQuality = "Passthrough",
            resamplerCutoffHz = 0,
            effectiveInputSampleRate = inputSampleRate,
            effectiveOutputSampleRate = outputSampleRate,
            dspFormat = dspFormat,
            dspSampleRate = dspSampleRate,
            activeEqName = null,
            stereoExpandPercent = 0,
            buffers = "2x",
            latencyMs = 10,
            visualizerLatencyMs = 10,
            replayGainTrackGain = null,
            replayGainTrackPeak = null,
            replayGainAlbumGain = null,
            replayGainAlbumPeak = null,
            appliedReplayGainDb = appliedReplayGainDb,
            audioOutputMode = audioOutputMode,
            deviceName = "Test Device",
            deviceBitDepthIn = deviceBitDepthIn,
            deviceBitDepthOut = deviceBitDepthOut,
            deviceSampleRate = deviceSampleRate,
            outputDeviceType = outputDeviceType,
            isLossless = isLossless,
            isAlac = isAlac
    )

    private fun itemPoints(score: PipelineScore, key: String): Int =
            score.items.firstOrNull { it.key == key }?.points ?: 0

    @Test
    fun `lossless hi-res direct USB path scores full fidelity and zero DSP`() {
        val result = PipelineScorer.score(snapshot(), PipelineScorePreferences.DEFAULT.copy(gaplessEnabled = true))

        assertEquals(70, result.fidelity.total)
        assertEquals(11, itemPoints(result.fidelity, "no_resampling"))
        assertEquals(11, itemPoints(result.fidelity, "rate_matches_processing"))
        assertEquals(11, itemPoints(result.fidelity, "lossless_codec"))
        assertEquals(10, itemPoints(result.fidelity, "output_depth_ge_source"))
        assertEquals(5, itemPoints(result.fidelity, "output_plugin_class"))
        assertEquals(6, itemPoints(result.fidelity, "advanced_output"))
        assertEquals(3, itemPoints(result.fidelity, "gapless"))
        assertEquals(0, result.dsp.total)
    }

    @Test
    fun `lossy resampled 44_1 to 48 playback is penalised`() {
        val result = PipelineScorer.score(
                snapshot(
                        trackFormat = "AAC",
                        bitDepth = 16,
                        sampleRateHz = 44_100,
                        inputSampleRate = 44_100,
                        outputSampleRate = 48_000,
                        deviceSampleRate = 48_000,
                        dspSampleRate = 44_100,
                        resamplerType = "Software (Native)",
                        audioOutputMode = "AudioTrack",
                        outputDeviceType = "BLUETOOTH",
                        deviceBitDepthIn = 16,
                        deviceBitDepthOut = 16,
                        isLossless = false
                ),
                PipelineScorePreferences.DEFAULT
        )

        assertEquals(19, result.fidelity.total)
        assertEquals(0, itemPoints(result.fidelity, "no_resampling"))
        assertEquals(-4, itemPoints(result.fidelity, "decoded_rate_below_output"))
        assertEquals(-8, itemPoints(result.fidelity, "cross_family_resample"))
        assertEquals(0, itemPoints(result.fidelity, "prefer_base_rate"))
        assertEquals(6, itemPoints(result.dsp, "resampling"))
        assertEquals(6, result.dsp.total)
    }

    @Test
    fun `dsp score accumulates enabled processing stages and weights`() {
        val prefs = PipelineScorePreferences.DEFAULT.copy(
                eqBandGains = listOf(3f, -2f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f),
                bassDb = 3f,
                trebleDb = -6f,
                preampDb = -1.5f,
                reverbMix = 0.5f,
                balance = 0.2f,
                stereoWidth = 1.5f,
                nightModeEnabled = true,
                karaokeEnabled = true,
                playbackSpeed = 1.25f,
                autoReplayGainEnabled = true,
                crossfadeEnabled = true,
                crossfadeManualSkip = true
        )

        val result = PipelineScorer.score(snapshot(appliedReplayGainDb = -3f), prefs)

        assertEquals(4, itemPoints(result.dsp, "eq_active_bands"))
        assertEquals(3, itemPoints(result.dsp, "tone_bass"))
        assertEquals(3, itemPoints(result.dsp, "tone_treble"))
        assertEquals(4, itemPoints(result.dsp, "reverb"))
        assertEquals(3, itemPoints(result.dsp, "stereo_width"))
        assertEquals(3, itemPoints(result.dsp, "limiter"))
        assertEquals(3, itemPoints(result.dsp, "replay_gain"))
        assertEquals(2, itemPoints(result.dsp, "playback_speed"))
        assertEquals(2, itemPoints(result.dsp, "preamp"))
        assertEquals(2, itemPoints(result.dsp, "fade_crossfade"))
        assertEquals(2, itemPoints(result.dsp, "fade_manual_skip"))
        assertEquals(1, itemPoints(result.dsp, "mono_downmix"))
        assertEquals(1, itemPoints(result.dsp, "balance"))
        assertEquals(25, itemPoints(result.dsp, "dsp_chain_depth"))
        assertEquals(58, result.dsp.total)
    }

    @Test
    fun `parametric EQ merges duplicate frequencies and counts Q and filter type changes`() {
        val prefs = PipelineScorePreferences.DEFAULT.copy(
                parametricEq = true,
                peqBandsRaw = "3:2.0:1000:0:1|2:2.0:1000:0:0|0:1.0:4000:0:0"
        )

        val result = PipelineScorer.score(snapshot(), prefs)

        assertEquals(2, itemPoints(result.dsp, "eq_active_bands"))
        assertEquals(2, itemPoints(result.dsp, "eq_parametric_q"))
        assertEquals(2, itemPoints(result.dsp, "eq_parametric_filter_type"))
        assertEquals(3, itemPoints(result.dsp, "dsp_chain_depth"))
    }

    @Test
    fun `changing equalizer never moves fidelity and changing device never moves DSP`() {
        val base = PipelineScorer.score(snapshot(), PipelineScorePreferences.DEFAULT)
        val eqHeavy = PipelineScorer.score(
                snapshot(),
                PipelineScorePreferences.DEFAULT.copy(
                        bassDb = 6f,
                        trebleDb = 4f,
                        reverbMix = 0.8f,
                        stereoWidth = 1.8f
                )
        )
        val btDevice = PipelineScorer.score(
                snapshot(
                        audioOutputMode = "AudioTrack",
                        outputDeviceType = "BLUETOOTH",
                        deviceBitDepthOut = 16
                ),
                PipelineScorePreferences.DEFAULT
        )

        assertEquals(base.fidelity.total, eqHeavy.fidelity.total)
        assertTrue(eqHeavy.dsp.total > base.dsp.total)
        assertEquals(base.dsp.total, btDevice.dsp.total)
        assertTrue(btDevice.fidelity.total < base.fidelity.total)
    }

    @Test
    fun `alac in mp4 gets lossless bonus and output below source is penalised`() {
        val result = PipelineScorer.score(
                snapshot(
                        trackFormat = "MP4",
                        bitDepth = 24,
                        sampleRateHz = 48_000,
                        inputSampleRate = 48_000,
                        outputSampleRate = 48_000,
                        deviceSampleRate = 48_000,
                        dspSampleRate = 48_000,
                        deviceBitDepthIn = 24,
                        deviceBitDepthOut = 16,
                        isAlac = true
                ),
                PipelineScorePreferences.DEFAULT
        )

        assertEquals(11, itemPoints(result.fidelity, "lossless_codec"))
        assertEquals(11, itemPoints(result.fidelity, "alac_in_mp4"))
        assertEquals(10, itemPoints(result.fidelity, "output_depth_ge_source"))
        assertEquals(-6, itemPoints(result.fidelity, "resolved_depth_below_pipeline"))
        assertEquals(-6, itemPoints(result.fidelity, "resolved_depth_below_source"))
    }
}
