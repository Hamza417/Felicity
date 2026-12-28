package app.simple.felicity.engine.scoring

import app.simple.felicity.engine.model.AudioPipelineSnapshot
import app.simple.felicity.engine.model.PipelineScore
import app.simple.felicity.engine.model.PipelineScoreItem
import app.simple.felicity.engine.model.PipelineScorePreferences
import app.simple.felicity.engine.model.PipelineScores
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure scoring engine behind the two numbers in the Audio Pipeline dialog.
 *
 * The scorer is deliberately free of Android dependencies: it takes an immutable
 * [AudioPipelineSnapshot] plus an immutable [PipelineScorePreferences] snapshot and returns
 * a [PipelineScores] with a total and itemised contributions for both axes. All
 * calculations use integer arithmetic (fractional weights are accumulated in hundredths)
 * so results never drift with floating point noise.
 *
 * ### Fidelity score
 * Rewards things that avoid signal loss: no resampling, matching rates, lossless codecs,
 * sufficient output depth, wired/direct output paths, gapless playback. Penalises
 * resampling across the 44.1 / 48 kHz families, decoded rates below the output rate, and
 * bit-depth truncation.
 *
 * ### DSP score
 * Rewards optional processing the user switched on: equalizer bands, tone shelves,
 * preamp, stereo width, reverb, saturation, night mode, speed/pitch, ReplayGain, fades.
 * The Poweramp reference's "processing rate ÷ 48 kHz" item is replaced by an active-chain
 * depth score, because Felicity's DSP rate is not user-controlled and would otherwise
 * measure internal sample rate rather than applied processing.
 *
 * Reference capabilities Felicity does not have (DSD bitstream, 64-bit pipeline, hardware
 * volume, bit-perfect passthrough, dither, device-bound presets, vendor variants, platform
 * effects, resume/beep triggers, custom volume modes) are omitted rather than scored zero,
 * matching issue #231.
 */
object PipelineScorer {

    /** Scale factor for fractional weights: 1.8 becomes 180, 2.25 becomes 225. */
    private const val SCALE = 100

    private val LOSSLESS_FORMATS = setOf(
            "FLAC", "WAV", "WAVE", "AIFF", "AIFC", "ALAC", "APE", "TTA", "WV", "DSF", "DSDIFF"
    )

    private const val REVERB_MAX_POINTS = 8
    private const val TONE_BASS_MAX_POINTS = 11
    private const val TONE_TREBLE_MAX_POINTS = 5
    private const val SATURATION_MAX_POINTS = 5

    /**
     * Scores both axes of [snapshot] using the user's [prefs].
     *
     * @param snapshot Immutable pipeline state captured by the player service.
     * @param prefs    Immutable preference snapshot captured on the same main-thread turn.
     */
    fun score(
            snapshot: AudioPipelineSnapshot,
            prefs: PipelineScorePreferences
    ): PipelineScores = PipelineScores(
            fidelity = scoreFidelity(snapshot, prefs),
            dsp = scoreDsp(snapshot, prefs)
    )

    // -------------------------------------------------------------------------
    // Fidelity
    // -------------------------------------------------------------------------

    private fun scoreFidelity(
            snapshot: AudioPipelineSnapshot,
            prefs: PipelineScorePreferences
    ): PipelineScore {
        val items = mutableListOf<PipelineScoreItem>()

        fun add(key: String, points: Int) {
            if (points != 0) items.add(PipelineScoreItem(key, points))
        }

        val sourceRate = snapshot.inputSampleRate.takeIf { it > 0 } ?: snapshot.sampleRateHz
        val outputRate = snapshot.outputSampleRate
        val deviceRate = snapshot.deviceSampleRate
        val sourceDepth = snapshot.bitDepth
        val pipelineDepth = snapshot.deviceBitDepthIn
        val resolvedDepth = snapshot.deviceBitDepthOut
        val format = snapshot.trackFormat.uppercase()

        // --- Additive items ---
        if (snapshot.resamplerType == "None") {
            add("no_resampling", 11)
        }

        if (sourceRate > 0 && snapshot.dspSampleRate > 0 && sourceRate == snapshot.dspSampleRate) {
            add("rate_matches_processing", 11)
        }

        if (snapshot.isLossless || format in LOSSLESS_FORMATS) {
            add("lossless_codec", 11)
        }

        if (snapshot.isAlac) {
            add("alac_in_mp4", 11)
        }

        if (sourceDepth > 0 && pipelineDepth >= sourceDepth) {
            add("output_depth_ge_source", 10)
        }

        val tierPoints = sampleRateTierPoints(deviceRate.takeIf { it > 0 } ?: outputRate)
        if (tierPoints > 0) {
            add("sample_rate_tier", tierPoints)
        }

        if (sourceDepth > 0) {
            add("source_depth", (sourceDepth / 8).coerceIn(0, 4))
        }

        if (snapshot.outputDeviceType == "HEADSET") {
            add("wired_headset", 5)
        }

        when (snapshot.audioOutputMode) {
            "USB DAC (Direct)" -> add("output_plugin_class", 5)
            "AAudio", "Oboe" -> add("output_plugin_class", 5)
            "AudioTrack" -> add("output_plugin_class", 3)
        }

        if (snapshot.audioOutputMode in setOf("USB DAC (Direct)", "AAudio", "Oboe")) {
            add("advanced_output", 6)
        }

        if (prefs.preampDb >= 0f) {
            add("no_headroom_attenuation", 3)
        }

        if (sourceRate > 0 && outputRate > 0 && outputRate <= sourceRate) {
            add("prefer_base_rate", 3)
        }

        if (prefs.gaplessEnabled) {
            add("gapless", 3)
        }

        // --- Penalties (only when the output rate is known) ---
        if (outputRate > 0) {
            if (sourceRate > 0 && sourceRate < outputRate) {
                // -min(24, ceil(out ÷ decoded × 3))
                val ratio = (outputRate * 3 + sourceRate - 1) / sourceRate
                add("decoded_rate_below_output", -ratio.coerceAtMost(24))
            }

            if (sourceRate > 0 && sampleRateFamily(sourceRate) != 0
                    && sampleRateFamily(outputRate) != 0
                    && sampleRateFamily(sourceRate) != sampleRateFamily(outputRate)) {
                add("cross_family_resample", -8)
            }

            if (resolvedDepth > 0 && pipelineDepth > 0 && resolvedDepth < pipelineDepth) {
                add("resolved_depth_below_pipeline", -6)
            }

            if (resolvedDepth > 0 && sourceDepth > 0 && resolvedDepth < sourceDepth) {
                add("resolved_depth_below_source", -6)
            }
        }

        return PipelineScore(items.sumOf { it.points }, items)
    }

    /**
     * Maps a sample rate to a 0..+7 bonus tier above the 44.1 kHz baseline.
     */
    private fun sampleRateTierPoints(rate: Int): Int = when {
        rate <= 0 -> 0
        rate >= 705_600 -> 7
        rate >= 352_800 -> 6
        rate >= 176_400 -> 5
        rate >= 96_000 -> 4
        rate >= 88_200 -> 3
        rate >= 48_000 -> 2
        rate >= 44_100 -> 1
        else -> 0
    }

    /**
     * Returns 1 for the 44.1 kHz family (multiples of 44.1 kHz) and 2 for the 48 kHz family
     * (multiples of 48 kHz), or 0 when the rate is not a multiple of either.
     */
    private fun sampleRateFamily(rate: Int): Int = when {
        rate <= 0 -> 0
        rate % 44_100 == 0 -> 1
        rate % 48_000 == 0 -> 2
        else -> 0
    }

    // -------------------------------------------------------------------------
    // DSP
    // -------------------------------------------------------------------------

    private fun scoreDsp(
            snapshot: AudioPipelineSnapshot,
            prefs: PipelineScorePreferences
    ): PipelineScore {
        val items = mutableListOf<PipelineScoreItem>()

        fun add(key: String, pointsScaled: Int) {
            val points = roundScaled(pointsScaled)
            if (points != 0) items.add(PipelineScoreItem(key, points))
        }

        val eq = equalizerStats(prefs)

        // Active-chain depth replaces the reference's "processing rate ÷ 48 kHz".
        // Each active stage contributes its depth weight: light stages (preamp, balance,
        // ReplayGain, speed, crossfade) = 1, medium (tone shelves, width, karaoke,
        // saturation) = 2, deep (EQ, reverb, night-mode compressor) = 3..4.
        var depth = 0
        if (eq.activeBands > 0) depth += 3
        if (abs(prefs.bassDb) > 0.05f) depth += 2
        if (abs(prefs.trebleDb) > 0.05f) depth += 2
        if (abs(prefs.preampDb) > 0.05f) depth += 1
        if (abs(prefs.stereoWidth - 1f) > 0.01f) depth += 2
        if (abs(prefs.balance) > 0.01f) depth += 1
        if (prefs.reverbMix > 0.001f) depth += 4
        if (prefs.tapeSaturationDrive > 0.01f) depth += 3
        if (prefs.nightModeEnabled) depth += 4
        if (prefs.karaokeEnabled) depth += 2
        if (abs(prefs.playbackSpeed - 1f) > 0.001f || abs(prefs.pitchSemitones) > 0.01f) depth += 2
        if (prefs.autoReplayGainEnabled && snapshot.appliedReplayGainDb != 0f) depth += 1
        if (prefs.crossfadeEnabled) depth += 1
        add("dsp_chain_depth", depth * SCALE)

        // Equalizer
        add("eq_active_bands", eq.activeBands * 180)
        if (prefs.parametricEq) {
            add("eq_parametric_q", eq.qChangedBands * 150)
            add("eq_parametric_filter_type", eq.typeChangedBands * 225)
        }

        if (prefs.hiresOutputEnabled) {
            add("hires_float_output", 5 * SCALE)
        }

        // Tone
        buildTonePoints(prefs.bassDb, 12f, TONE_BASS_MAX_POINTS)?.let {
            add("tone_bass", it * SCALE)
        }
        buildTonePoints(prefs.trebleDb, 12f, TONE_TREBLE_MAX_POINTS)?.let {
            add("tone_treble", it * SCALE)
        }

        // Reverb
        if (prefs.reverbMix > 0.001f) {
            add("reverb", (prefs.reverbMix.coerceIn(0f, 1f) * REVERB_MAX_POINTS * SCALE).roundToInt())
        }

        // Stereo width: +1..+4, nothing at natural 1.0
        val widthDelta = abs(prefs.stereoWidth - 1f)
        if (widthDelta > 0.01f) {
            val widthPoints = (1 + (widthDelta.coerceAtMost(1f) * 3).roundToInt())
            add("stereo_width", widthPoints * SCALE)
        }

        // Compressor / limiter
        if (prefs.nightModeEnabled) {
            add("limiter", 3 * SCALE)
        }

        // ReplayGain
        if (prefs.autoReplayGainEnabled && snapshot.appliedReplayGainDb != 0f) {
            add("replay_gain", 3 * SCALE)
        }

        // Resampling performed inside the app
        if (snapshot.resamplerType != "None") {
            val customResampler = snapshot.resamplerType.contains("Software", ignoreCase = true)
            val resamplePoints = if (customResampler) 6 else 3
            add("resampling", resamplePoints * SCALE)
        }

        // Tempo / speed / pitch
        if (abs(prefs.playbackSpeed - 1f) > 0.001f || abs(prefs.pitchSemitones) > 0.01f) {
            add("playback_speed", 2 * SCALE)
        }

        // Preamp
        if (abs(prefs.preampDb) > 0.05f) {
            add("preamp", 2 * SCALE)
        }

        // Fades
        if (prefs.crossfadeEnabled) {
            add("fade_crossfade", 2 * SCALE)
        }
        if (prefs.crossfadeEnabled && prefs.crossfadeManualSkip) {
            add("fade_manual_skip", 2 * SCALE)
        }

        // Mono downmix
        if (prefs.karaokeEnabled || prefs.stereoDownmixForced || prefs.stereoWidth <= 0.001f) {
            add("mono_downmix", 1 * SCALE)
        }

        // Balance off-centre
        if (abs(prefs.balance) > 0.01f) {
            add("balance", 1 * SCALE)
        }

        // Tape saturation (Felicity-specific stage, outside the reference rubric)
        if (prefs.tapeSaturationDrive > 0.01f) {
            val saturation = (prefs.tapeSaturationDrive.coerceIn(0f, 4f) / 4f * SATURATION_MAX_POINTS).roundToInt()
            add("tape_saturation", saturation * SCALE)
        }

        return PipelineScore(items.sumOf { it.points }, items)
    }

    /**
     * Scores a tone shelf scaled by its amount: full points at ±[ceiling] dB, none at 0 dB.
     */
    private fun buildTonePoints(db: Float, ceilingDb: Float, maxPoints: Int): Int? {
        val amount = abs(db)
        if (amount <= 0.05f) return null
        val ratio = (amount / ceilingDb).coerceIn(0f, 1f)
        return maxOf(1, (ratio * maxPoints).roundToInt())
    }

    /**
     * Aggregate equalizer state: number of active bands, active parametric bands whose Q
     * differs from 1.5, and active parametric bands with a non-default filter type.
     * Adjacent bands sharing a centre frequency are merged into one band for counting.
     */
    private data class EqualizerStats(
            val activeBands: Int,
            val qChangedBands: Int,
            val typeChangedBands: Int
    )

    private data class PeqBand(
            val gain: Float,
            val q: Float,
            val frequencyHz: Float,
            val type: Int
    )

    private fun equalizerStats(prefs: PipelineScorePreferences): EqualizerStats {
        if (!prefs.eqEnabled) return EqualizerStats(0, 0, 0)

        if (prefs.parametricEq) {
            val active = parsePeqBands(prefs.peqBandsRaw)
                    .filter { abs(it.gain) > 0.01f }
            // Merge bands that share a centre frequency (within 1 Hz): they act as one.
            val merged = active.distinctBy { it.frequencyHz.roundToInt() }
            return EqualizerStats(
                    activeBands = merged.size,
                    qChangedBands = merged.count { abs(it.q - PARAMETRIC_DEFAULT_Q) > 0.01f },
                    typeChangedBands = merged.count { it.type != 0 }
            )
        }

        val activeBands = prefs.eqBandGains.count { abs(it) > 0.01f }
        return EqualizerStats(activeBands, 0, 0)
    }

    /**
     * Parses the serialized PEQ configuration (`gain:q:freq[:color[:type]]|…`).
     */
    private fun parsePeqBands(raw: String?): List<PeqBand> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split("|").mapNotNull { segment ->
            val parts = segment.split(":")
            if (parts.size < 3) return@mapNotNull null
            val gain = parts[0].toFloatOrNull() ?: return@mapNotNull null
            val q = parts[1].toFloatOrNull() ?: return@mapNotNull null
            val frequency = parts[2].toFloatOrNull() ?: return@mapNotNull null
            val type = parts.getOrNull(4)?.toIntOrNull() ?: 0
            PeqBand(gain, q, frequency, type)
        }
    }

    /** Rounds a value expressed in hundredths to whole points, half away from zero. */
    private fun roundScaled(scaled: Int): Int {
        return if (scaled >= 0) {
            (scaled + SCALE / 2) / SCALE
        } else {
            -((-scaled + SCALE / 2) / SCALE)
        }
    }

    private const val PARAMETRIC_DEFAULT_Q = 1.5f
}
