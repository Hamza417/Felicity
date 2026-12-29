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

    /** Bit depth required by the Hi-Res Output (32-bit float) mode. */
    private const val HIRES_OUTPUT_BIT_DEPTH = 32

    /**
     * Ceiling for the active-DSP-chain depth item. Depth replaces the reference's
     * "processing rate ÷ 48 kHz" item, but per-stage items already reward each active stage,
     * so depth is capped low to avoid paying twice in full for the same processing.
     */
    private const val MAX_CHAIN_DEPTH_POINTS = 12

    private const val REPLAY_GAIN_MODE_ALBUM = "album"

    /** USB rate-tier item: 2 points per advertised standard rate tier, capped at 10. */
    private const val USB_TIER_POINTS_EACH = 2
    private const val USB_TIER_MAX_POINTS = 10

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
        // Prefer the format the HAL/endpoint actually runs; fall back to the device-reported
        // values when the active route did not report one (platform AudioTrack path).
        val finalRate = snapshot.halSampleRate.takeIf { it > 0 } ?: snapshot.deviceSampleRate
        // Source depth only exists when the container/extractor actually reports one.
        // Lossy codecs and lossless containers without a reported depth stay unknown (0)
        // rather than borrowing the decoded PCM depth.
        val sourceDepth = snapshot.containerBitDepth.takeIf { it > 0 } ?: 0
        val pipelineDepth = snapshot.deviceBitDepthIn
        val resolvedDepth = snapshot.halBitDepth.takeIf { it > 0 } ?: snapshot.deviceBitDepthOut
        val format = snapshot.trackFormat.uppercase()

        // --- Additive items ---
        // Only trust "None" when both the source and output rates are known and agree: a
        // route that resamples inside the system mixer must not collect the bonus, and an
        // unknown source rate gives no evidence of an untouched path.
        val noResampling = sourceRate > 0 && outputRate > 0 &&
                snapshot.resamplerType == "None" &&
                sourceRate == outputRate &&
                (finalRate <= 0 || sourceRate == finalRate)
        if (noResampling) {
            add(PipelineScoreItem.KEY_NO_RESAMPLING, 11)
        }

        if (sourceRate > 0 && snapshot.dspSampleRate > 0 && sourceRate == snapshot.dspSampleRate) {
            add(PipelineScoreItem.KEY_RATE_MATCHES_PROCESSING, 11)
        }

        if (snapshot.isLossless || format in LOSSLESS_FORMATS) {
            add(PipelineScoreItem.KEY_LOSSLESS_CODEC, 11)
        }

        if (snapshot.isAlac) {
            add(PipelineScoreItem.KEY_ALAC_IN_MP4, 11)
        }

        // The decoder's identity is not scored: FFmpeg vs MediaCodec only changes Fidelity
        // through what actually comes out of the decoder, i.e. decoded_depth_below_source
        // and the output-depth checks below. When both produce the same PCM depth they are
        // equivalent for this axis; decoder choice otherwise affects compatibility/speed.

        // Output meets the source depth only if both the decoded pipeline depth and the
        // resolved output depth carry at least the source depth. A decoder that truncates
        // 24-bit to 16-bit before a 32-bit output can no longer pass this check.
        if (sourceDepth > 0 && pipelineDepth >= sourceDepth && resolvedDepth >= sourceDepth) {
            add(PipelineScoreItem.KEY_OUTPUT_DEPTH_GE_SOURCE, 10)
        }

        // Rate tier follows the lower of source and final rate so upsampling a 44.1 kHz
        // source to a higher output rate cannot buy tier points on its own. An unknown
        // source rate cannot establish a tier.
        val tierRate = if (sourceRate > 0) {
            if (finalRate > 0) minOf(sourceRate, finalRate) else sourceRate
        } else 0
        val tierPoints = sampleRateTierPoints(tierRate)
        if (tierPoints > 0) {
            add(PipelineScoreItem.KEY_SAMPLE_RATE_TIER, tierPoints)
        }

        if (sourceDepth > 0) {
            add(PipelineScoreItem.KEY_SOURCE_DEPTH, (sourceDepth / 8).coerceIn(0, 4))
        }

        if (snapshot.outputDeviceType == "HEADSET") {
            add(PipelineScoreItem.KEY_WIRED_HEADSET, 5)
        }

        when (snapshot.audioOutputMode) {
            "USB DAC (Direct)" -> add(PipelineScoreItem.KEY_OUTPUT_PLUGIN_CLASS, 5)
            "AAudio", "Oboe" -> add(PipelineScoreItem.KEY_OUTPUT_PLUGIN_CLASS, 5)
            "AudioTrack" -> add(PipelineScoreItem.KEY_OUTPUT_PLUGIN_CLASS, 3)
        }

        // USB device-specific path: reward how many standard sample-rate tiers the DAC
        // advertises (44.1/48 → 705.6/768 kHz), 2 points per tier capped at +10.
        if (snapshot.audioOutputMode == "USB DAC (Direct)" && snapshot.usbSupportedSampleRates.isNotEmpty()) {
            val tiers = usbRateTierCount(snapshot.usbSupportedSampleRates)
            val points = minOf(USB_TIER_MAX_POINTS, tiers * USB_TIER_POINTS_EACH)
            if (points > 0) add(PipelineScoreItem.KEY_USB_RATE_TIERS, points)
        }

        if (snapshot.platformAdvancedOutput &&
                snapshot.audioOutputMode in setOf("USB DAC (Direct)", "AAudio", "Oboe")) {
            add(PipelineScoreItem.KEY_ADVANCED_OUTPUT, 6)
        }

        // No headroom attenuation is intentionally omitted: in Felicity headroom is governed
        // by the user's preamp, which is a DSP control. Scoring it here would make changing
        // the preamp move the fidelity axis, breaking the orthogonality contract.

        // "Prefer base rate": only when the output actually stays at the source rate.
        // Downsampling is a rate change too and must not collect the untouched-rate bonus.
        if (sourceRate > 0 && finalRate > 0 && finalRate == sourceRate) {
            add(PipelineScoreItem.KEY_PREFER_BASE_RATE, 3)
        }

        if (prefs.gaplessEnabled) {
            add(PipelineScoreItem.KEY_GAPLESS, 3)
        }

        // --- Penalties (only when the output rate is known) ---
        // Use the highest rate the signal is actually carried at, so resampling done both by
        // the app and inside the system mixer is caught.
        val effectiveOutRate = maxOf(outputRate, finalRate)
        if (effectiveOutRate > 0) {
            if (sourceRate > 0 && sourceRate < effectiveOutRate) {
                // -min(24, ceil(out ÷ decoded × 3))
                val ratio = (effectiveOutRate * 3 + sourceRate - 1) / sourceRate
                add(PipelineScoreItem.KEY_DECODED_RATE_BELOW_OUTPUT, -ratio.coerceAtMost(24))
            }

            val families = listOf(sourceRate, outputRate, finalRate)
                    .filter { it > 0 }
                    .map { sampleRateFamily(it) }
                    .filter { it != 0 }
                    .toSet()
            if (families.size > 1) {
                add(PipelineScoreItem.KEY_CROSS_FAMILY_RESAMPLE, -8)
            }

            // Bit-depth chain truncation is one event (-6 max), while an unmet Hi-Res request
            // is a separate event: enabling Hi-Res on a non-32-bit path must visibly cost more
            // than leaving it off, even when a 24-bit source was already being truncated by
            // the decoder. So hires_depth_unavailable always applies, and the chain penalty
            // picks the first matching stage.
            val hiresDepthUnavailable = prefs.hiresOutputEnabled &&
                    resolvedDepth in 1 until HIRES_OUTPUT_BIT_DEPTH
            val decoderTruncated = pipelineDepth > 0 && sourceDepth > 0 &&
                    pipelineDepth < sourceDepth
            if (hiresDepthUnavailable) {
                add(PipelineScoreItem.KEY_HIRES_DEPTH_UNAVAILABLE, -6)
            }
            if (decoderTruncated) {
                add(PipelineScoreItem.KEY_DECODED_DEPTH_BELOW_SOURCE, -6)
            } else if (!hiresDepthUnavailable) {
                if (resolvedDepth > 0 && sourceDepth > 0 && resolvedDepth < sourceDepth) {
                    add(PipelineScoreItem.KEY_RESOLVED_DEPTH_BELOW_SOURCE, -6)
                } else if (resolvedDepth > 0 && pipelineDepth > 0 && resolvedDepth < pipelineDepth) {
                    add(PipelineScoreItem.KEY_RESOLVED_DEPTH_BELOW_PIPELINE, -6)
                }
            }
        }

        return PipelineScore(items.sumOf { it.points }, items)
    }

    /**
     * Counts how many standard USB sample-rate tiers a DAC advertises:
     * 44.1/48, 88.2/96, 176.4/192, 352.8/384 and 705.6/768 kHz.
     */
    private fun usbRateTierCount(supportedRates: List<Int>): Int {
        val rates = supportedRates.filter { it > 0 }.toSet()
        if (rates.isEmpty()) return 0
        fun hasAny(vararg candidates: Int): Boolean = candidates.any { it in rates }
        var tiers = 0
        if (hasAny(44_100, 48_000)) tiers++
        if (hasAny(88_200, 96_000)) tiers++
        if (hasAny(176_400, 192_000)) tiers++
        if (hasAny(352_800, 384_000)) tiers++
        if (hasAny(705_600, 768_000)) tiers++
        return tiers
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
        rate == 22_050 || rate == 11_025 || rate % 44_100 == 0 -> 1
        rate == 24_000 || rate == 16_000 || rate == 12_000 || rate == 8_000 ||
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

        // Resolve every stage to its rounded point value first, then let both the stage item
        // and the active-chain depth score derive from the same predicate, so a stage can
        // never contribute depth without points or vice versa.
        val bassPoints = tonePoints(prefs.bassDb, 12f, TONE_BASS_MAX_POINTS)
        val treblePoints = tonePoints(prefs.trebleDb, 12f, TONE_TREBLE_MAX_POINTS)
        val reverbPoints = (prefs.reverbMix.coerceIn(0f, 1f) * REVERB_MAX_POINTS).roundToInt()
        val widthDelta = abs(prefs.stereoWidth - 1f)
        // Widening scales up to +4; narrowing (including mono) is still an active stage but
        // gets only +1 instead of collecting the maximum widening bonus.
        val widthPoints = when {
            widthDelta <= 0.01f -> 0
            prefs.stereoWidth > 1f -> 1 + (widthDelta.coerceAtMost(1f) * 3).roundToInt()
            else -> 1
        }
        val saturationPoints = if (prefs.tapeSaturationDrive > 0.01f) {
            maxOf(1, (prefs.tapeSaturationDrive.coerceIn(0f, 4f) / 4f * SATURATION_MAX_POINTS).roundToInt())
        } else 0
        val preampActive = abs(prefs.preampDb) > 0.05f
        val balanceActive = abs(prefs.balance) > 0.01f
        val tempoActive = abs(prefs.playbackSpeed - 1f) > 0.001f || abs(prefs.pitchSemitones) > 0.01f
        // ReplayGain "source non-default": auto gain enabled and the non-default album source
        // selected. Tied to preferences, not per-track applied dB, so the score stays stable
        // across tracks; tags missing from a file simply mean no gain is applied, not an
        // off state of the setting.
        val replayGainActive = prefs.autoReplayGainEnabled &&
                prefs.replayGainMode == REPLAY_GAIN_MODE_ALBUM
        val monoDownmixActive = prefs.karaokeEnabled || prefs.stereoDownmixForced || prefs.stereoWidth <= 0.001f

        // Active-chain depth replaces the reference's "processing rate ÷ 48 kHz".
        // Weights: light stages (preamp, balance, ReplayGain, crossfade) = 1, medium
        // (tone shelves, width, karaoke, saturation, tempo) = 2, deep (EQ, reverb,
        // night-mode compressor) = 3. Capped at MAX_CHAIN_DEPTH_POINTS because each stage
        // also has its own scored item.
        var depth = 0
        if (eq.activeBands > 0) depth += 3
        if (bassPoints > 0) depth += 2
        if (treblePoints > 0) depth += 2
        if (preampActive) depth += 1
        if (widthPoints > 0) depth += 2
        if (balanceActive) depth += 1
        if (reverbPoints > 0) depth += 3
        if (saturationPoints > 0) depth += 2
        if (prefs.nightModeEnabled) depth += 3
        if (prefs.karaokeEnabled) depth += 2
        if (tempoActive) depth += 2
        if (replayGainActive) depth += 1
        if (prefs.crossfadeEnabled) depth += 1
        add(PipelineScoreItem.KEY_DSP_CHAIN_DEPTH, minOf(MAX_CHAIN_DEPTH_POINTS, depth) * SCALE)

        // Equalizer
        add(PipelineScoreItem.KEY_EQ_ACTIVE_BANDS, eq.activeBands * 180)
        if (prefs.parametricEq) {
            add(PipelineScoreItem.KEY_EQ_PARAMETRIC_Q, eq.qChangedBands * 150)
            add(PipelineScoreItem.KEY_EQ_PARAMETRIC_FILTER_TYPE, eq.typeChangedBands * 225)
        }

        // Hi-res float output path ("Float extended dynamic range"). This axis measures what
        // the user switched on, so it follows the preference only; whether the output device
        // can carry 32-bit is judged on the fidelity axis (see hires_depth_unavailable).
        if (prefs.hiresOutputEnabled) {
            add(PipelineScoreItem.KEY_HIRES_FLOAT_OUTPUT, 5 * SCALE)
        }

        // Tone
        if (bassPoints > 0) add(PipelineScoreItem.KEY_TONE_BASS, bassPoints * SCALE)
        if (treblePoints > 0) add(PipelineScoreItem.KEY_TONE_TREBLE, treblePoints * SCALE)

        // Reverb
        if (reverbPoints > 0) add(PipelineScoreItem.KEY_REVERB, reverbPoints * SCALE)

        // Stereo width: +1..+4, nothing at natural 1.0
        if (widthPoints > 0) add(PipelineScoreItem.KEY_STEREO_WIDTH, widthPoints * SCALE)

        // Compressor / limiter
        if (prefs.nightModeEnabled) {
            add(PipelineScoreItem.KEY_LIMITER, 3 * SCALE)
        }

        // ReplayGain: tied to the preference so enabling it counts consistently on every
        // track, including tracks whose applied gain happens to land on 0 dB.
        if (replayGainActive) {
            add(PipelineScoreItem.KEY_REPLAY_GAIN, 3 * SCALE)
        }

        // Resampling performed inside the app's own DSP chain. Hardware/HAL resampling is a
        // fidelity loss (penalised on the other axis), not something the user switched on,
        // so it must not move the DSP score when the output device changes.
        if (snapshot.resamplerType.contains("Software", ignoreCase = true)) {
            add(PipelineScoreItem.KEY_RESAMPLING, 6 * SCALE)
        }

        // Tempo / speed / pitch
        if (tempoActive) {
            add(PipelineScoreItem.KEY_PLAYBACK_SPEED, 2 * SCALE)
        }

        // Preamp
        if (preampActive) {
            add(PipelineScoreItem.KEY_PREAMP, 2 * SCALE)
        }

        // Fades
        if (prefs.crossfadeEnabled) {
            add(PipelineScoreItem.KEY_FADE_CROSSFADE, 2 * SCALE)
        }
        if (prefs.crossfadeEnabled && prefs.crossfadeManualSkip) {
            add(PipelineScoreItem.KEY_FADE_MANUAL_SKIP, 2 * SCALE)
        }

        // Mono downmix
        if (monoDownmixActive) {
            add(PipelineScoreItem.KEY_MONO_DOWNMIX, 1 * SCALE)
        }

        // Balance off-centre
        if (balanceActive) {
            add(PipelineScoreItem.KEY_BALANCE, 1 * SCALE)
        }

        // Tape saturation (Felicity-specific stage, outside the reference rubric)
        if (saturationPoints > 0) {
            add(PipelineScoreItem.KEY_TAPE_SATURATION, saturationPoints * SCALE)
        }

        return PipelineScore(items.sumOf { it.points }, items)
    }

    /**
     * Scores a tone shelf scaled by its amount: full points at ±[ceilingDb], 0 at flat.
     */
    private fun tonePoints(db: Float, ceilingDb: Float, maxPoints: Int): Int {
        val amount = abs(db)
        if (amount <= 0.05f) return 0
        val ratio = (amount / ceilingDb).coerceIn(0f, 1f)
        return maxOf(1, (ratio * maxPoints).roundToInt())
    }

    /**
     * Aggregate equalizer state: number of active bands, active parametric bands whose Q
     * differs from the app default (1.0), and active parametric bands with a non-default
     * filter type. Adjacent bands sharing a centre frequency are merged into one band.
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

    /**
     * Felicity's default PEQ band Q. The reference platform uses 1.5, but Felicity's default
     * bands are created with Q = 1.0, so a default band must not count as a Q change.
     */
    private const val PARAMETRIC_DEFAULT_Q = 1.0f
}
