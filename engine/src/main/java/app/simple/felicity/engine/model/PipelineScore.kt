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
)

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
