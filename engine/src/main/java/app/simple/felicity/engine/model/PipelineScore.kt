package app.simple.felicity.engine.model

/**
 * One line of a [PipelineScore]: a stable key identifying the rule that fired, and the
 * signed points it contributed. Keys are stable identifiers so the UI can map them to
 * localized explanations without parsing display text.
 *
 * @property key   Stable rule identifier, e.g. `"no_resampling"` or `"eq_band"`.
 * @property points Signed contribution in whole points; negative for penalties.
 */
data class PipelineScoreItem(
        val key: String,
        val points: Int
) {
    companion object {
        const val KEY_NO_RESAMPLING = "no_resampling"
        const val KEY_RATE_MATCHES_PROCESSING = "rate_matches_processing"
        const val KEY_LOSSLESS_CODEC = "lossless_codec"
        const val KEY_ALAC_IN_MP4 = "alac_in_mp4"
        const val KEY_OUTPUT_DEPTH_GE_SOURCE = "output_depth_ge_source"
        const val KEY_SAMPLE_RATE_TIER = "sample_rate_tier"
        const val KEY_SOURCE_DEPTH = "source_depth"
        const val KEY_WIRED_HEADSET = "wired_headset"
        const val KEY_OUTPUT_PLUGIN_CLASS = "output_plugin_class"
        const val KEY_USB_RATE_TIERS = "usb_rate_tiers"
        const val KEY_ADVANCED_OUTPUT = "advanced_output"
        const val KEY_PREFER_BASE_RATE = "prefer_base_rate"
        const val KEY_GAPLESS = "gapless"
        const val KEY_DECODED_RATE_BELOW_OUTPUT = "decoded_rate_below_output"
        const val KEY_CROSS_FAMILY_RESAMPLE = "cross_family_resample"
        const val KEY_HIRES_DEPTH_UNAVAILABLE = "hires_depth_unavailable"
        const val KEY_DECODED_DEPTH_BELOW_SOURCE = "decoded_depth_below_source"
        const val KEY_RESOLVED_DEPTH_BELOW_SOURCE = "resolved_depth_below_source"
        const val KEY_RESOLVED_DEPTH_BELOW_PIPELINE = "resolved_depth_below_pipeline"
        const val KEY_DSP_CHAIN_DEPTH = "dsp_chain_depth"
        const val KEY_EQ_ACTIVE_BANDS = "eq_active_bands"
        const val KEY_EQ_PARAMETRIC_Q = "eq_parametric_q"
        const val KEY_EQ_PARAMETRIC_FILTER_TYPE = "eq_parametric_filter_type"
        const val KEY_HIRES_FLOAT_OUTPUT = "hires_float_output"
        const val KEY_TONE_BASS = "tone_bass"
        const val KEY_TONE_TREBLE = "tone_treble"
        const val KEY_REVERB = "reverb"
        const val KEY_STEREO_WIDTH = "stereo_width"
        const val KEY_LIMITER = "limiter"
        const val KEY_REPLAY_GAIN = "replay_gain"
        const val KEY_RESAMPLING = "resampling"
        const val KEY_PLAYBACK_SPEED = "playback_speed"
        const val KEY_PREAMP = "preamp"
        const val KEY_FADE_CROSSFADE = "fade_crossfade"
        const val KEY_FADE_MANUAL_SKIP = "fade_manual_skip"
        const val KEY_MONO_DOWNMIX = "mono_downmix"
        const val KEY_BALANCE = "balance"
        const val KEY_TAPE_SATURATION = "tape_saturation"
    }
}

/**
 * Result of scoring one axis of the audio pipeline: the integer [total] plus the list of
 * [items] that produced it, so a breakdown can explain every point awarded or deducted.
 *
 * @property total Sum of all [items].
 * @property items Non-zero contributions only, in the order they were evaluated.
 */
data class PipelineScore(
        val total: Int,
        val items: List<PipelineScoreItem>
) {
    companion object {
        /** Neutral score used when no snapshot has been scored yet. */
        val EMPTY = PipelineScore(0, emptyList())
    }
}

/**
 * The two orthogonal scores shown at the top of the Audio Pipeline dialog.
 *
 * [fidelity] measures how much of the source signal survives the chain intact;
 * [dsp] measures how much optional processing the user has switched on. Changing the
 * equalizer never moves [fidelity], and swapping the output device never moves [dsp].
 *
 * @property fidelity Path fidelity score.
 * @property dsp      Signal processing score.
 */
data class PipelineScores(
        val fidelity: PipelineScore,
        val dsp: PipelineScore
) {
    companion object {
        val EMPTY = PipelineScores(PipelineScore.EMPTY, PipelineScore.EMPTY)
    }
}
