package app.simple.felicity.dialogs.app

import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.Log
import android.view.LayoutInflater
import android.widget.TextView
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.lifecycleScope
import app.simple.felicity.R
import app.simple.felicity.databinding.DialogAudioStateSnapshotBinding
import app.simple.felicity.decorations.popups.SharedDialogPopup
import app.simple.felicity.engine.managers.AudioPipelineManager
import app.simple.felicity.engine.model.AudioPipelineSnapshot
import app.simple.felicity.extensions.dialogs.MediaBottomDialogFragment
import app.simple.felicity.theme.managers.ThemeManager
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch

/**
 * Centered morph-dialog that displays a real-time [AudioPipelineSnapshot] for the
 * currently playing audio track.
 *
 * Extends [SharedDialogPopup] so the full [androidx.lifecycle.Lifecycle] and
 * [lifecycleScope] are available for collecting [AudioPipelineManager.snapshotFlow]
 * without requiring a Fragment or a bottom sheet.
 *
 * The dialog observes [AudioPipelineManager.snapshotFlow] and re-binds its views
 * whenever the service pushes an updated snapshot — e.g., on track change, decoder
 * initialization, output-device change, or the 3-second periodic pulse.
 *
 * Each pipeline stage is presented in order:
 *  1. Track Info (format, bit depth, sample rate, bitrate, channels)
 *  2. Decoder (active codec name)
 *  3. Resampler (input rate, output rate, quality)
 *  4. DSP (PCM format, sample rate, EQ preset, stereo expand, buffers, latency)
 *  5. Output Device (device name, bit depth in/out, hardware sample rate)
 *
 * @author Hamza417
 */
class AudioPipelineDialog : MediaBottomDialogFragment() {

    private lateinit var binding: DialogAudioStateSnapshotBinding

    /**
     * Which score's explanation is currently expanded below the header, if any.
     * `null` means the details panel is collapsed.
     */
    private var expandedScore: ScoreDetail? = null

    /** Latest snapshot so expanded score items can be rebuilt when a refresh arrives. */
    private var currentSnapshot: AudioPipelineSnapshot? = null

    /** Signature of the currently rendered breakdown rows, to skip needless rebuilds. */
    private var renderedItemsSignature: String? = null

    private enum class ScoreDetail {
        FIDELITY,
        DSP
    }

    companion object {
        private const val TAG = "AudioPipelineDialog"
        private const val KEY_EXPANDED_SCORE = "expanded_score"

        fun newInstance(): AudioPipelineDialog {
            val args = Bundle()
            val fragment = AudioPipelineDialog()
            fragment.arguments = args
            return fragment
        }

        fun FragmentManager.showAudioPipeline() {
            newInstance().show(this, TAG)
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? {
        binding = DialogAudioStateSnapshotBinding.inflate(LayoutInflater.from(context), null, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        // Restore the expanded score explanation across configuration changes.
        expandedScore = savedInstanceState?.getString(KEY_EXPANDED_SCORE)
                ?.let { name -> ScoreDetail.entries.firstOrNull { it.name == name } }

        binding.fidelityScoreContainer.setOnClickListener {
            toggleScoreDetail(ScoreDetail.FIDELITY)
        }
        binding.dspScoreContainer.setOnClickListener {
            toggleScoreDetail(ScoreDetail.DSP)
        }
        renderScoreDetail()

        // Immediately show whatever the service last pushed so the dialog never
        // opens blank when a snapshot is already available.
        AudioPipelineManager.snapshotFlow.value?.let {
            bindSnapshot(it)
        }

        // Ask the service to push a fresh snapshot right now. This is needed when
        // the dialog opens between periodic pulses, or when the player is paused.
        AudioPipelineManager.requestRefresh()

        lifecycleScope.launch {
            AudioPipelineManager.snapshotFlow
                .filterNotNull()
                .collect { snapshot ->
                    Log.d(TAG, "Received new snapshot: $snapshot")
                    bindSnapshot(snapshot)
                }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        expandedScore?.let { outState.putString(KEY_EXPANDED_SCORE, it.name) }
    }

    /**
     * Opens the explanation for [detail], or collapses it when the same score is tapped again.
     * Tapping the other score while one is open switches straight to that one.
     */
    private fun toggleScoreDetail(detail: ScoreDetail) {
        expandedScore = if (expandedScore == detail) null else detail
        renderScoreDetail()
    }

    /**
     * Syncs the details panel below the score header with [expandedScore]:
     * shows the matching localized explanation and its itemized contributions,
     * or hides the panel when collapsed.
     */
    private fun renderScoreDetail() {
        val detail = expandedScore
        if (detail == null) {
            binding.scoreDetails.text = ""
            binding.scoreDetails.visibility = View.GONE
            binding.scoreDetailsItems.removeAllViews()
            binding.scoreDetailsItems.visibility = View.GONE
            renderedItemsSignature = null
        } else {
            binding.scoreDetails.setText(
                    when (detail) {
                        ScoreDetail.FIDELITY -> R.string.fidelity_score_details
                        ScoreDetail.DSP -> R.string.dsp_score_details
                    })
            binding.scoreDetails.visibility = View.VISIBLE
            renderScoreItems(detail)
        }
    }

    /**
     * Builds one row per non-zero [PipelineScoreItem] for [detail]:
     * a bold signed point value plus a localized reason label. Falls back to the raw
     * key when a future scorer rule has no label mapping yet.
     */
    private fun renderScoreItems(detail: ScoreDetail) {
        val items = when (detail) {
            ScoreDetail.FIDELITY -> currentSnapshot?.fidelityScore?.items
            ScoreDetail.DSP -> currentSnapshot?.dspScore?.items
        }.orEmpty()

        val signature = detail.name + "|" + items.joinToString(",") { "${it.key}=${it.points}" }
        if (signature == renderedItemsSignature) return
        renderedItemsSignature = signature

        val container = binding.scoreDetailsItems
        container.removeAllViews()
        if (items.isEmpty()) {
            container.visibility = View.GONE
            return
        }
        container.visibility = View.VISIBLE
        val inflater = LayoutInflater.from(requireContext())
        for (item in items) {
            val row = inflater.inflate(R.layout.row_score_item, container, false)
            row.findViewById<TextView>(R.id.score_item_points).text =
                    getString(R.string.score_item_points, item.points)
            val labelRes = scoreItemLabelRes(item.key)
            row.findViewById<TextView>(R.id.score_item_label).text =
                    if (labelRes != 0) getString(labelRes) else item.key
            container.addView(row)
        }
    }

    /**
     * Maps stable [PipelineScoreItem.key] values to their localized labels.
     */
    private fun scoreItemLabelRes(key: String): Int = when (key) {
        "no_resampling" -> R.string.score_item_no_resampling
        "rate_matches_processing" -> R.string.score_item_rate_matches_processing
        "lossless_codec" -> R.string.score_item_lossless_codec
        "alac_in_mp4" -> R.string.score_item_alac_in_mp4
        "output_depth_ge_source" -> R.string.score_item_output_depth_ge_source
        "usb_rate_tiers" -> R.string.score_item_usb_rate_tiers
        "sample_rate_tier" -> R.string.score_item_sample_rate_tier
        "source_depth" -> R.string.score_item_source_depth
        "wired_headset" -> R.string.score_item_wired_headset
        "output_plugin_class" -> R.string.score_item_output_plugin_class
        "advanced_output" -> R.string.score_item_advanced_output
        "prefer_base_rate" -> R.string.score_item_prefer_base_rate
        "gapless" -> R.string.score_item_gapless
        "decoded_rate_below_output" -> R.string.score_item_decoded_rate_below_output
        "cross_family_resample" -> R.string.score_item_cross_family_resample
        "hires_depth_unavailable" -> R.string.score_item_hires_depth_unavailable
        "decoded_depth_below_source" -> R.string.score_item_decoded_depth_below_source
        "resolved_depth_below_source" -> R.string.score_item_resolved_depth_below_source
        "resolved_depth_below_pipeline" -> R.string.score_item_resolved_depth_below_pipeline
        "dsp_chain_depth" -> R.string.score_item_dsp_chain_depth
        "eq_active_bands" -> R.string.score_item_eq_active_bands
        "eq_parametric_q" -> R.string.score_item_eq_parametric_q
        "eq_parametric_filter_type" -> R.string.score_item_eq_parametric_filter_type
        "hires_float_output" -> R.string.score_item_hires_float_output
        "tone_bass" -> R.string.score_item_tone_bass
        "tone_treble" -> R.string.score_item_tone_treble
        "reverb" -> R.string.score_item_reverb
        "stereo_width" -> R.string.score_item_stereo_width
        "limiter" -> R.string.score_item_limiter
        "replay_gain" -> R.string.score_item_replay_gain
        "resampling" -> R.string.score_item_resampling
        "playback_speed" -> R.string.score_item_playback_speed
        "preamp" -> R.string.score_item_preamp
        "fade_crossfade" -> R.string.score_item_fade_crossfade
        "fade_manual_skip" -> R.string.score_item_fade_manual_skip
        "mono_downmix" -> R.string.score_item_mono_downmix
        "balance" -> R.string.score_item_balance
        "tape_saturation" -> R.string.score_item_tape_saturation
        else -> 0
    }

    /**
     * Populates every consolidated [app.simple.felicity.decorations.typeface.TypeFaceTextView]
     * in the layout with the data from [snapshot].
     *
     * Every field is rendered as a [Spanned] string produced by [createSpannedString]:
     * the label part uses the theme primary text color and the value part uses the
     * secondary text color. All labels are loaded from string resources; dynamic numeric
     * or compound values are formatted via string-resource format strings so the display
     * text never contains hard-coded English literals.
     *
     * @param snapshot The latest fully-populated pipeline snapshot from [AudioPipelineManager].
     */
    private fun bindSnapshot(snapshot: AudioPipelineSnapshot) {
        val b = binding
        currentSnapshot = snapshot

        // Track Info
        b.valueFormat.text = createSpannedString(
                getString(R.string.format),
                snapshot.trackFormat.ifBlank { "—" })

        b.valueBitDepth.text = createSpannedString(
                getString(R.string.bit_depth),
                if (snapshot.bitDepth > 0) getString(R.string.format_bit_depth, snapshot.bitDepth) else "—")

        b.valueSampleRate.text = createSpannedString(
                getString(R.string.sample_rate),
                if (snapshot.sampleRateHz > 0) getString(R.string.format_hz, snapshot.sampleRateHz) else "—")

        b.valueBitrate.text = createSpannedString(
                getString(R.string.bitrate),
                if (snapshot.bitrateKbps > 0) getString(R.string.format_kbps, snapshot.bitrateKbps) else "—")

        b.valueChannels.text = createSpannedString(
                getString(R.string.channels),
                when (snapshot.channels) {
                    0 -> "—"
                    1 -> getString(R.string.channel_mono)
                    2 -> getString(R.string.channel_stereo)
                    else -> "${snapshot.channels}"
                })

        // Decoder
        b.valueDecoderName.text = snapshot.decoderName.ifBlank { "—" }

        // Resampler — Build a detailed chain if multiple resampling stages exist
        val isDirectUsb = snapshot.audioOutputMode == "USB DAC (Direct)"
        val usbAdaptiveResampling = isDirectUsb && snapshot.outputSampleRate > 0 && snapshot.outputSampleRate != snapshot.deviceSampleRate

        val swResampling = (snapshot.inputSampleRate > 0 && snapshot.inputSampleRate != snapshot.outputSampleRate) || usbAdaptiveResampling
        val hwResampling = !isDirectUsb && snapshot.deviceSampleRate > 0 && snapshot.outputSampleRate > 0 && snapshot.outputSampleRate != snapshot.deviceSampleRate

        val ioRateValue = when {
            swResampling && hwResampling -> {
                val inStr = getString(R.string.format_hz, snapshot.inputSampleRate)
                val midStr = getString(R.string.format_hz, snapshot.outputSampleRate)
                val outStr = getString(R.string.format_hz, snapshot.deviceSampleRate)
                "$inStr ➔ $midStr (Felicity) ➔ $outStr (HAL)"
            }
            swResampling -> {
                if (snapshot.inputSampleRate != snapshot.outputSampleRate && usbAdaptiveResampling) {
                    val inStr = getString(R.string.format_hz, snapshot.inputSampleRate)
                    val midStr = getString(R.string.format_hz, snapshot.outputSampleRate)
                    val outStr = getString(R.string.format_hz, snapshot.deviceSampleRate)
                    "$inStr ➔ $midStr ➔ $outStr (Felicity Resampler)"
                } else {
                    val inStr = getString(R.string.format_hz, snapshot.inputSampleRate)
                    val outStr = if (usbAdaptiveResampling) getString(R.string.format_hz, snapshot.deviceSampleRate) else getString(R.string.format_hz, snapshot.outputSampleRate)
                    "$inStr ➔ $outStr (Felicity Resampler)"
                }
            }
            hwResampling -> {
                val inStr = getString(R.string.format_hz, snapshot.outputSampleRate)
                val outStr = getString(R.string.format_hz, snapshot.deviceSampleRate)
                "$inStr ➔ $outStr (Android HAL)"
            }
            else -> {
                if (snapshot.inputSampleRate > 0) {
                    if (isDirectUsb) {
                        getString(R.string.format_hz, snapshot.inputSampleRate)
                    } else {
                        val inStr = getString(R.string.format_hz, snapshot.inputSampleRate)
                        "$inStr ➔ Android Mixer"
                    }
                } else "—"
            }
        }

        b.valueResamplerRates.text = createSpannedString(
                getString(R.string.io_rate),
                ioRateValue
        )

        b.valueResamplerType.text = createSpannedString(
                getString(R.string.resampler_type),
                snapshot.resamplerType)

        b.valueResamplerCutoff.text = createSpannedString(
                getString(R.string.resampler_cutoff),
                if (snapshot.resamplerCutoffHz > 0 && snapshot.inputSampleRate > 0) {
                    // Calculate percentage relative to the track's original Nyquist frequency
                    val originalNyquist = snapshot.inputSampleRate / 2
                    val cutOffPercent: Int = (snapshot.resamplerCutoffHz * 100 / originalNyquist).coerceAtMost(100)
                    getString(R.string.format_hz_cutoff, snapshot.resamplerCutoffHz, cutOffPercent)
                } else {
                    "— (Full Bandwidth)"
                })

        b.valueResamplerQuality.text = createSpannedString(
                getString(R.string.quality),
                snapshot.resamplerQuality)

        // DSP
        b.valueDspFormat.text = createSpannedString(
                getString(R.string.pcm_format),
                snapshot.dspFormat.ifBlank { "—" })

        b.valueDspSampleRate.text = createSpannedString(
                getString(R.string.sample_rate),
                if (snapshot.dspSampleRate > 0) getString(R.string.format_hz, snapshot.dspSampleRate) else "—")

        b.valueEqPreset.text = createSpannedString(
                getString(R.string.eq_preset),
                snapshot.activeEqName ?: getString(R.string.disabled))

        b.valueStereoExpand.text = createSpannedString(
                getString(R.string.stereo_expand),
                getString(R.string.format_percent, snapshot.stereoExpandPercent))

        b.valueRgTrackGain.text = createSpannedString(
                getString(R.string.rg_track_gain),
                snapshot.replayGainTrackGain?.let {
                    if (it.contains("dB", ignoreCase = true)) it else "$it dB"
                } ?: "—")

        b.valueRgTrackPeak.text = createSpannedString(
                getString(R.string.rg_track_peak),
                snapshot.replayGainTrackPeak ?: "—")

        b.valueRgAlbumGain.text = createSpannedString(
                getString(R.string.rg_album_gain),
                snapshot.replayGainAlbumGain?.let {
                    if (it.contains("dB", ignoreCase = true)) it else "$it dB"
                } ?: "—")

        b.valueRgAlbumPeak.text = createSpannedString(
                getString(R.string.rg_album_peak),
                snapshot.replayGainAlbumPeak ?: "—")

        b.valueAppliedRg.text = createSpannedString(
                getString(R.string.applied_rg),
                if (snapshot.appliedReplayGainDb != 0f) getString(R.string.format_db, snapshot.appliedReplayGainDb) else "—")

        b.valueBuffers.text = createSpannedString(
                getString(R.string.buffers),
                snapshot.buffers.ifBlank { "—" })

        b.valueLatency.text = createSpannedString(
                getString(R.string.latency),
                getString(R.string.format_approx_ms, snapshot.latencyMs))

        b.valueVizLatency.text = createSpannedString(
                getString(R.string.visualizer_latency),
                getString(R.string.format_approx_ms, snapshot.visualizerLatencyMs))

        b.valueAudioOutputMode.text = createSpannedString(
                getString(R.string.audio_output_mode),
                snapshot.audioOutputMode.ifBlank { "—" })

        // Output Device — bit depths are merged into one value using a format string
        b.valueDeviceName.text = createSpannedString(
                getString(R.string.device_name),
                snapshot.deviceName.ifBlank { "—" })

        b.valueDeviceBitDepth.text = createSpannedString(
                getString(R.string.bit_depth),
                getString(R.string.format_bit_depth_io, snapshot.deviceBitDepthIn, snapshot.deviceBitDepthOut))

        b.valueDeviceSampleRate.text = createSpannedString(
                getString(R.string.sample_rate),
                if (snapshot.deviceSampleRate > 0) getString(R.string.format_hz, snapshot.deviceSampleRate) else "—")

        // Pipeline scores — big values in the dialog header, computed by PipelineScorer
        // in the engine and carried on every snapshot the dialog observes.
        b.fidelityScore.text = snapshot.fidelityScore.total.toString()
        b.dspScore.text = snapshot.dspScore.total.toString()

        // Keep the expanded breakdown in sync with the newest snapshot.
        if (expandedScore != null) {
            renderScoreDetail()
        }
    }

    /**
     * Builds a two-tone [Spanned] string in the form `"label: value"`.
     *
     * The label (including the `": "` separator) is colored with the theme's primary
     * text color so it reads as a subtle heading. The value is colored with the
     * secondary text color to visually distinguish it from the label.
     *
     * Colors are read from [ThemeManager.theme] at call time so they always reflect
     * the currently active theme without requiring any caching.
     *
     * @param label The descriptor shown before the colon (e.g., `"Sample Rate"`).
     * @param value The dynamic value shown after the colon (e.g., `"44100 Hz"`).
     * @return A fully-spanned [Spanned] ready to assign to any [android.widget.TextView].
     */
    private fun createSpannedString(label: String, value: String): Spanned {
        val separator = ": "
        val full = "$label$separator$value"
        val spannable = SpannableString(full)
        val valueStart = label.length + separator.length

        val primaryColor = ThemeManager.theme.textViewTheme.primaryTextColor
        val secondaryColor = ThemeManager.theme.textViewTheme.secondaryTextColor

        spannable.setSpan(
                ForegroundColorSpan(primaryColor),
                0, valueStart,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

        spannable.setSpan(
                ForegroundColorSpan(secondaryColor),
                valueStart, full.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

        return spannable
    }
}
