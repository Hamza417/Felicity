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
            appliedReplayGainDb: Float = 0f,
            containerBitDepth: Int = -1,
            halSampleRate: Int = 0,
            halBitDepth: Int = 0,
            halFormat: String = "",
            platformAdvancedOutput: Boolean = false,
            decoderName: String = "Test Decoder",
            usbSupportedSampleRates: List<Int> = emptyList()
    ): AudioPipelineSnapshot = AudioPipelineSnapshot(
            trackFormat = trackFormat,
            bitDepth = bitDepth,
            sampleRateHz = sampleRateHz,
            bitrateKbps = 1_411,
            channels = 2,
            decoderName = decoderName,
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
            isAlac = isAlac,
            containerBitDepth = if (containerBitDepth < 0) bitDepth else containerBitDepth,
            halSampleRate = halSampleRate,
            halBitDepth = halBitDepth,
            halFormat = halFormat,
            platformAdvancedOutput = platformAdvancedOutput,
            usbSupportedSampleRates = usbSupportedSampleRates
    )

    private fun itemPoints(score: PipelineScore, key: String): Int =
            score.items.firstOrNull { it.key == key }?.points ?: 0

    @Test
    fun `lossless hi-res direct USB path scores full fidelity and zero DSP`() {
        val result = PipelineScorer.score(
                snapshot(platformAdvancedOutput = true),
                PipelineScorePreferences.DEFAULT.copy(gaplessEnabled = true)
        )

        assertEquals(67, result.fidelity.total)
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
                        isLossless = false,
                        containerBitDepth = 0
                ),
                PipelineScorePreferences.DEFAULT
        )

        assertEquals(3, result.fidelity.total)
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
                replayGainMode = "album",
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
        assertEquals(12, itemPoints(result.dsp, "dsp_chain_depth"))
        assertEquals(45, result.dsp.total)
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
                        preampDb = -3f,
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
        assertEquals(0, itemPoints(result.fidelity, "output_depth_ge_source"))
        // One truncation event = one -6 (source depth is the stricter reference here).
        assertEquals(0, itemPoints(result.fidelity, "resolved_depth_below_pipeline"))
        assertEquals(-6, itemPoints(result.fidelity, "resolved_depth_below_source"))
    }

    @Test
    fun `container bit depth is used as source depth instead of decoded depth`() {
        val result = PipelineScorer.score(
                snapshot(
                        bitDepth = 16,
                        containerBitDepth = 24,
                        deviceBitDepthIn = 16,
                        deviceBitDepthOut = 16,
                        halBitDepth = 16
                ),
                PipelineScorePreferences.DEFAULT
        )

        // 24-bit container earns 24 / 8 = 3, not the decoded 16 / 8 = 2.
        assertEquals(3, itemPoints(result.fidelity, "source_depth"))
        // The 16-bit output cannot satisfy the 24-bit source.
        assertEquals(0, itemPoints(result.fidelity, "output_depth_ge_source"))
        assertEquals(-6, itemPoints(result.fidelity, "decoded_depth_below_source"))
        assertEquals(0, itemPoints(result.fidelity, "resolved_depth_below_source"))
    }

    @Test
    fun `HAL actual format overrides the device maximum bit depth`() {
        val result = PipelineScorer.score(
                snapshot(
                        bitDepth = 24,
                        containerBitDepth = 24,
                        deviceBitDepthIn = 24,
                        deviceBitDepthOut = 32,
                        halBitDepth = 16
                ),
                PipelineScorePreferences.DEFAULT
        )

        // Device reports 32-bit support, but the HAL actually runs 16-bit.
        assertEquals(0, itemPoints(result.fidelity, "output_depth_ge_source"))
        assertEquals(0, itemPoints(result.fidelity, "resolved_depth_below_pipeline"))
        assertEquals(-6, itemPoints(result.fidelity, "resolved_depth_below_source"))
    }

    @Test
    fun `HAL resampling to another rate family is detected`() {
        val result = PipelineScorer.score(
                snapshot(
                        trackFormat = "FLAC",
                        bitDepth = 16,
                        sampleRateHz = 44_100,
                        inputSampleRate = 44_100,
                        outputSampleRate = 44_100,
                        deviceSampleRate = 44_100,
                        dspSampleRate = 44_100,
                        resamplerType = "Hardware (HAL)",
                        halSampleRate = 48_000,
                        halBitDepth = 16,
                        deviceBitDepthIn = 16,
                        deviceBitDepthOut = 16,
                        isLossless = true
                ),
                PipelineScorePreferences.DEFAULT
        )

        assertEquals(0, itemPoints(result.fidelity, "no_resampling"))
        assertEquals(-4, itemPoints(result.fidelity, "decoded_rate_below_output"))
        assertEquals(-8, itemPoints(result.fidelity, "cross_family_resample"))
        assertEquals(0, itemPoints(result.fidelity, "prefer_base_rate"))
        // HAL-only resampling is not app DSP activity.
        assertEquals(0, itemPoints(result.dsp, "resampling"))
    }

    @Test
    fun `unknown container depth on a lossless file does not award depth points`() {
        val result = PipelineScorer.score(
                snapshot(
                        bitDepth = 24,
                        isLossless = true,
                        containerBitDepth = 0,
                        deviceBitDepthIn = 24,
                        deviceBitDepthOut = 16,
                        halBitDepth = 16
                ),
                PipelineScorePreferences.DEFAULT
        )

        assertEquals(0, itemPoints(result.fidelity, "source_depth"))
        assertEquals(0, itemPoints(result.fidelity, "output_depth_ge_source"))
        assertEquals(0, itemPoints(result.fidelity, "resolved_depth_below_source"))
        assertEquals(-6, itemPoints(result.fidelity, "resolved_depth_below_pipeline"))
    }

    @Test
    fun `replay gain counts from the preference regardless of applied track gain`() {
        val result = PipelineScorer.score(
                snapshot(appliedReplayGainDb = 0f),
                PipelineScorePreferences.DEFAULT.copy(autoReplayGainEnabled = true, replayGainMode = "album")
        )

        assertEquals(3, itemPoints(result.dsp, "replay_gain"))
        assertEquals(1, itemPoints(result.dsp, "dsp_chain_depth"))
        assertEquals(4, result.dsp.total)

        // Album mode is the non-default ReplayGain source; track mode (default) does not
        // earn the "source non-default" bonus.
        val trackMode = PipelineScorer.score(
                snapshot(appliedReplayGainDb = 0f),
                PipelineScorePreferences.DEFAULT.copy(autoReplayGainEnabled = true, replayGainMode = "track")
        )
        assertEquals(0, itemPoints(trackMode.dsp, "replay_gain"))
        assertEquals(0, trackMode.dsp.total)
    }

    @Test
    fun `upsampling a 44_1 kHz source does not inflate the sample rate tier`() {
        val result = PipelineScorer.score(
                snapshot(
                        trackFormat = "FLAC",
                        bitDepth = 16,
                        sampleRateHz = 44_100,
                        inputSampleRate = 44_100,
                        outputSampleRate = 192_000,
                        deviceSampleRate = 192_000,
                        halSampleRate = 192_000,
                        dspSampleRate = 44_100,
                        resamplerType = "Software (Native)",
                        deviceBitDepthIn = 16,
                        deviceBitDepthOut = 16,
                        halBitDepth = 16,
                        isLossless = true
                ),
                PipelineScorePreferences.DEFAULT
        )

        // min(source 44.1k, final 192k) = 44.1k -> lowest tier, plus upsampling penalties.
        assertEquals(1, itemPoints(result.fidelity, "sample_rate_tier"))
        assertEquals(-14, itemPoints(result.fidelity, "decoded_rate_below_output"))
        assertEquals(-8, itemPoints(result.fidelity, "cross_family_resample"))
    }

    @Test
    fun `Hi-Res output on a device below 32-bit is penalised and earns no DSP bonus`() {
        val result = PipelineScorer.score(
                snapshot(
                        bitDepth = 16,
                        deviceBitDepthIn = 16,
                        deviceBitDepthOut = 16,
                        halBitDepth = 16
                ),
                PipelineScorePreferences.DEFAULT.copy(hiresOutputEnabled = true)
        )

        assertEquals(-6, itemPoints(result.fidelity, "hires_depth_unavailable"))
        assertEquals(0, itemPoints(result.fidelity, "resolved_depth_below_pipeline"))
        // DSP follows the user preference only; device capability is a fidelity penalty.
        assertEquals(5, itemPoints(result.dsp, "hires_float_output"))
        assertEquals(5, result.dsp.total)
    }

    @Test
    fun `Hi-Res output on a 32-bit capable path earns the DSP bonus and no penalty`() {
        val result = PipelineScorer.score(
                snapshot(
                        bitDepth = 24,
                        containerBitDepth = 24,
                        deviceBitDepthIn = 32,
                        deviceBitDepthOut = 32,
                        halBitDepth = 32
                ),
                PipelineScorePreferences.DEFAULT.copy(hiresOutputEnabled = true)
        )

        assertEquals(0, itemPoints(result.fidelity, "hires_depth_unavailable"))
        assertEquals(10, itemPoints(result.fidelity, "output_depth_ge_source"))
        assertEquals(5, itemPoints(result.dsp, "hires_float_output"))
        assertEquals(5, result.dsp.total)
    }

    @Test
    fun `stereo width rewards widening more than narrowing`() {
        val widened = PipelineScorer.score(
                snapshot(),
                PipelineScorePreferences.DEFAULT.copy(stereoWidth = 2f)
        )
        val narrowed = PipelineScorer.score(
                snapshot(),
                PipelineScorePreferences.DEFAULT.copy(stereoWidth = 0.5f)
        )

        assertEquals(4, itemPoints(widened.dsp, "stereo_width"))
        assertEquals(1, itemPoints(narrowed.dsp, "stereo_width"))
    }

    @Test
    fun `decoder truncation affects fidelity while decoder identity alone does not`() {
        // 24-bit FLAC decoded to 16-bit by the decoder even though the device can do 32-bit.
        val truncated = PipelineScorer.score(
                snapshot(
                        bitDepth = 24,
                        containerBitDepth = 24,
                        deviceBitDepthIn = 16,
                        deviceBitDepthOut = 32,
                        halBitDepth = 32
                ),
                PipelineScorePreferences.DEFAULT
        )
        // Same stream decoded at full 24-bit depth (e.g. software decoder).
        val fullDepth = PipelineScorer.score(
                snapshot(
                        bitDepth = 24,
                        containerBitDepth = 24,
                        deviceBitDepthIn = 24,
                        deviceBitDepthOut = 32,
                        halBitDepth = 32
                ),
                PipelineScorePreferences.DEFAULT
        )

        assertEquals(0, itemPoints(truncated.fidelity, "output_depth_ge_source"))
        assertEquals(-6, itemPoints(truncated.fidelity, "decoded_depth_below_source"))
        assertEquals(0, itemPoints(truncated.fidelity, "resolved_depth_below_source"))

        assertEquals(10, itemPoints(fullDepth.fidelity, "output_depth_ge_source"))
        assertEquals(0, itemPoints(fullDepth.fidelity, "decoded_depth_below_source"))
        assertEquals(16, fullDepth.fidelity.total - truncated.fidelity.total)
    }

    @Test
    fun `decoder identity alone does not change the score`() {
        val hardware = PipelineScorer.score(
                snapshot(decoderName = "c2.android.flac.decoder"),
                PipelineScorePreferences.DEFAULT
        )
        val software = PipelineScorer.score(
                snapshot(decoderName = "Felicity Native FFmpeg Decoder"),
                PipelineScorePreferences.DEFAULT
        )

        assertEquals(hardware.fidelity.total, software.fidelity.total)
        assertEquals(hardware.dsp.total, software.dsp.total)
        assertEquals(0, itemPoints(software.fidelity, "software_decoder"))
    }

    @Test
    fun `enabling Hi-Res on an unsupported output costs extra even when decoder already truncates`() {
        val base = snapshot(
                bitDepth = 24,
                containerBitDepth = 24,
                deviceBitDepthIn = 16,
                deviceBitDepthOut = 16,
                halBitDepth = 16
        )
        val off = PipelineScorer.score(base, PipelineScorePreferences.DEFAULT)
        val on = PipelineScorer.score(base, PipelineScorePreferences.DEFAULT.copy(hiresOutputEnabled = true))

        assertEquals(-6, itemPoints(off.fidelity, "decoded_depth_below_source"))
        assertEquals(0, itemPoints(off.fidelity, "hires_depth_unavailable"))
        assertEquals(-6, itemPoints(on.fidelity, "decoded_depth_below_source"))
        assertEquals(-6, itemPoints(on.fidelity, "hires_depth_unavailable"))
        assertEquals(-6, on.fidelity.total - off.fidelity.total)
    }

    @Test
    fun `USB rate tiers reward advertised standard rate classes capped at ten`() {
        val full = PipelineScorer.score(
                snapshot(usbSupportedSampleRates = listOf(44_100, 48_000, 96_000, 192_000, 384_000, 768_000)),
                PipelineScorePreferences.DEFAULT
        )
        val basic = PipelineScorer.score(
                snapshot(usbSupportedSampleRates = listOf(44_100, 48_000)),
                PipelineScorePreferences.DEFAULT
        )
        val nonUsb = PipelineScorer.score(
                snapshot(
                        audioOutputMode = "AudioTrack",
                        usbSupportedSampleRates = listOf(44_100, 48_000, 96_000, 192_000, 384_000, 768_000)
                ),
                PipelineScorePreferences.DEFAULT
        )

        assertEquals(10, itemPoints(full.fidelity, "usb_rate_tiers"))
        assertEquals(2, itemPoints(basic.fidelity, "usb_rate_tiers"))
        assertEquals(0, itemPoints(nonUsb.fidelity, "usb_rate_tiers"))
    }
}
