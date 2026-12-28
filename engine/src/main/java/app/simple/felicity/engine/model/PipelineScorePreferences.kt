package app.simple.felicity.engine.model

import app.simple.felicity.preferences.AudioPreferences
import app.simple.felicity.preferences.EqualizerPreferences

/**
 * Immutable snapshot of every preference the pipeline scorer needs.
 *
 * Captured on the main thread when a snapshot is built so that [app.simple.felicity.engine.scoring.PipelineScorer]
 * stays a pure, testable function that never touches SharedPreferences itself.
 *
 * @property eqEnabled              Whether the equalizer section is active.
 * @property eqBandGains            Graphic EQ gains in dB, index 0 = 31 Hz … index 9 = 16 kHz.
 * @property parametricEq           True when the parametric EQ is the active EQ mode.
 * @property peqBandsRaw            Serialized PEQ bands (`gain:q:freq|…`), or `null` when unset.
 * @property bassDb                 Low-shelf gain in dB.
 * @property trebleDb               High-shelf gain in dB.
 * @property preampDb               Pre-EQ gain in dB; negative values attenuate headroom.
 * @property reverbMix              Reverb wet/dry mix in [0..1].
 * @property balance                Stereo balance pan in [-1..1]; 0 = center.
 * @property stereoWidth            Mid/side width in [0..2]; 1 = natural stereo.
 * @property tapeSaturationDrive    Tape saturation drive in [0..4].
 * @property nightModeEnabled       Dynamic compressor/limiter active.
 * @property karaokeEnabled         Center-channel removal (vocal downmix) active.
 * @property playbackSpeed          Tempo multiplier in [0.5..2]; 1 = normal.
 * @property pitchSemitones         Pitch offset in semitones; 0 = concert pitch.
 * @property autoReplayGainEnabled  ReplayGain tag application active.
 * @property replayGainMode         ReplayGain source: `"track"` (default) or `"album"`.
 * @property gaplessEnabled         Gapless playback enabled.
 * @property crossfadeEnabled       Automatic crossfade enabled.
 * @property crossfadeManualSkip    Crossfade also applied on manual skip.
 * @property hiresOutputEnabled     Float/hi-res output path enabled.
 * @property stereoDownmixForced    Forced stereo downmix active.
 */
data class PipelineScorePreferences(
        val eqEnabled: Boolean,
        val eqBandGains: List<Float>,
        val parametricEq: Boolean,
        val peqBandsRaw: String?,
        val bassDb: Float,
        val trebleDb: Float,
        val preampDb: Float,
        val reverbMix: Float,
        val balance: Float,
        val stereoWidth: Float,
        val tapeSaturationDrive: Float,
        val nightModeEnabled: Boolean,
        val karaokeEnabled: Boolean,
        val playbackSpeed: Float,
        val pitchSemitones: Float,
        val autoReplayGainEnabled: Boolean,
        val replayGainMode: String,
        val gaplessEnabled: Boolean,
        val crossfadeEnabled: Boolean,
        val crossfadeManualSkip: Boolean,
        val hiresOutputEnabled: Boolean,
        val stereoDownmixForced: Boolean
) {
    companion object {
        /**
         * Reads the current preference values into an immutable snapshot.
         * Must be called from the main thread together with the pipeline snapshot.
         */
        fun capture(): PipelineScorePreferences = PipelineScorePreferences(
                eqEnabled = EqualizerPreferences.isEqEnabled(),
                eqBandGains = EqualizerPreferences.getAllBandGains().toList(),
                parametricEq = EqualizerPreferences.isParametricEqMode(),
                peqBandsRaw = EqualizerPreferences.getPeqBandsRaw(),
                bassDb = EqualizerPreferences.getBassDb(),
                trebleDb = EqualizerPreferences.getTrebleDb(),
                preampDb = EqualizerPreferences.getPreampDb(),
                reverbMix = EqualizerPreferences.getReverbMix(),
                balance = EqualizerPreferences.getBalance(),
                stereoWidth = EqualizerPreferences.getStereoWidth(),
                tapeSaturationDrive = EqualizerPreferences.getTapeSaturationDrive(),
                nightModeEnabled = EqualizerPreferences.isNightModeEnabled(),
                karaokeEnabled = EqualizerPreferences.isKaraokeModeEnabled(),
                playbackSpeed = EqualizerPreferences.getPlaybackSpeed(),
                pitchSemitones = EqualizerPreferences.getPitch(),
                autoReplayGainEnabled = EqualizerPreferences.isAutoReplayGainEnabled(),
                replayGainMode = EqualizerPreferences.getReplayGainMode(),
                gaplessEnabled = AudioPreferences.isGaplessPlaybackEnabled(),
                crossfadeEnabled = AudioPreferences.isCrossfadeEnabled(),
                crossfadeManualSkip = AudioPreferences.isCrossfadeManualSkipEnabled(),
                hiresOutputEnabled = AudioPreferences.isHiresOutputEnabled(),
                stereoDownmixForced = AudioPreferences.isStereoDownmixForced()
        )

        /** Neutral defaults used by unit tests. */
        val DEFAULT = PipelineScorePreferences(
                eqEnabled = true,
                eqBandGains = List(10) { 0f },
                parametricEq = false,
                peqBandsRaw = null,
                bassDb = 0f,
                trebleDb = 0f,
                preampDb = 0f,
                reverbMix = 0f,
                balance = 0f,
                stereoWidth = 1f,
                tapeSaturationDrive = 0f,
                nightModeEnabled = false,
                karaokeEnabled = false,
                playbackSpeed = 1f,
                pitchSemitones = 0f,
                autoReplayGainEnabled = false,
                replayGainMode = "track",
                gaplessEnabled = false,
                crossfadeEnabled = false,
                crossfadeManualSkip = false,
                hiresOutputEnabled = false,
                stereoDownmixForced = false
        )
    }
}
