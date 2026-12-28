package app.simple.felicity.dialogs.app

import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.Log
import android.view.LayoutInflater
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
import app.simple.felicity.shared.utils.ColorUtils
import app.simple.felicity.shared.utils.ViewUtils.scrollToEndImmediate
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
    private var expandedScoreType: Int = 0 // 0 = none, 1 = fidelity, 2 = dsp

    companion object {
        private const val TAG = "AudioPipelineDialog"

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

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        binding = DialogAudioStateSnapshotBinding.inflate(LayoutInflater.from(context), null, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.scoreBreakdownText.setCustomHighlightColor(
                ColorUtils.changeAlpha(ThemeManager.theme.viewGroupTheme.highlightColor, 96))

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
        // Track Info
        binding.valueFormat.text = createSpannedString(
                getString(R.string.format),
                snapshot.trackFormat.ifBlank { "—" })

        binding.valueBitDepth.text = createSpannedString(
                getString(R.string.bit_depth),
                if (snapshot.bitDepth > 0) getString(R.string.format_bit_depth, snapshot.bitDepth) else "—")

        binding.valueSampleRate.text = createSpannedString(
                getString(R.string.sample_rate),
                if (snapshot.sampleRateHz > 0) getString(R.string.format_hz, snapshot.sampleRateHz) else "—")

        binding.valueBitrate.text = createSpannedString(
                getString(R.string.bitrate),
                if (snapshot.bitrateKbps > 0) getString(R.string.format_kbps, snapshot.bitrateKbps) else "—")

        binding.valueChannels.text = createSpannedString(
                getString(R.string.channels),
                when (snapshot.channels) {
                    0 -> "—"
                    1 -> getString(R.string.channel_mono)
                    2 -> getString(R.string.channel_stereo)
                    else -> "${snapshot.channels}"
                })

        // Decoder
        binding.valueDecoderName.text = snapshot.decoderName.ifBlank { "—" }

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

        binding.valueResamplerRates.text = createSpannedString(
                getString(R.string.io_rate),
                ioRateValue
        )

        binding.valueResamplerType.text = createSpannedString(
                getString(R.string.resampler_type),
                snapshot.resamplerType)

        binding.valueResamplerCutoff.text = createSpannedString(
                getString(R.string.resampler_cutoff),
                if (snapshot.resamplerCutoffHz > 0 && snapshot.inputSampleRate > 0) {
                    // Calculate percentage relative to the track's original Nyquist frequency
                    val originalNyquist = snapshot.inputSampleRate / 2
                    val cutOffPercent: Int = (snapshot.resamplerCutoffHz * 100 / originalNyquist).coerceAtMost(100)
                    getString(R.string.format_hz_cutoff, snapshot.resamplerCutoffHz, cutOffPercent)
                } else {
                    "— (Full Bandwidth)"
                })

        binding.valueResamplerQuality.text = createSpannedString(
                getString(R.string.quality),
                snapshot.resamplerQuality)

        // DSP
        binding.valueDspFormat.text = createSpannedString(
                getString(R.string.pcm_format),
                snapshot.dspFormat.ifBlank { "—" })

        binding.valueDspSampleRate.text = createSpannedString(
                getString(R.string.sample_rate),
                if (snapshot.dspSampleRate > 0) getString(R.string.format_hz, snapshot.dspSampleRate) else "—")

        binding.valueEqPreset.text = createSpannedString(
                getString(R.string.eq_preset),
                snapshot.activeEqName ?: getString(R.string.disabled))

        binding.valueStereoExpand.text = createSpannedString(
                getString(R.string.stereo_expand),
                getString(R.string.format_percent, snapshot.stereoExpandPercent))

        binding.valueRgTrackGain.text = createSpannedString(
                getString(R.string.rg_track_gain),
                snapshot.replayGainTrackGain?.let {
                    if (it.contains("dB", ignoreCase = true)) it else "$it dB"
                } ?: "—")

        binding.valueRgTrackPeak.text = createSpannedString(
                getString(R.string.rg_track_peak),
                snapshot.replayGainTrackPeak ?: "—")

        binding.valueRgAlbumGain.text = createSpannedString(
                getString(R.string.rg_album_gain),
                snapshot.replayGainAlbumGain?.let {
                    if (it.contains("dB", ignoreCase = true)) it else "$it dB"
                } ?: "—")

        binding.valueRgAlbumPeak.text = createSpannedString(
                getString(R.string.rg_album_peak),
                snapshot.replayGainAlbumPeak ?: "—")

        binding.valueAppliedRg.text = createSpannedString(
                getString(R.string.applied_rg),
                if (snapshot.appliedReplayGainDb != 0f) getString(R.string.format_db, snapshot.appliedReplayGainDb) else "—")

        binding.valueBuffers.text = createSpannedString(
                getString(R.string.buffers),
                snapshot.buffers.ifBlank { "—" })

        binding.valueLatency.text = createSpannedString(
                getString(R.string.latency),
                getString(R.string.format_approx_ms, snapshot.latencyMs))

        binding.valueVizLatency.text = createSpannedString(
                getString(R.string.visualizer_latency),
                getString(R.string.format_approx_ms, snapshot.visualizerLatencyMs))

        binding.valueAudioOutputMode.text = createSpannedString(
                getString(R.string.audio_output_mode),
                snapshot.audioOutputMode.ifBlank { "—" })

        // Output Device — bit depths are merged into one value using a format string
        binding.valueDeviceName.text = createSpannedString(
                getString(R.string.device_name),
                snapshot.deviceName.ifBlank { "—" })

        binding.valueDeviceBitDepth.text = createSpannedString(
                getString(R.string.bit_depth),
                getString(R.string.format_bit_depth_io, snapshot.deviceBitDepthIn, snapshot.deviceBitDepthOut))

        binding.valueDeviceSampleRate.text = createSpannedString(
                getString(R.string.sample_rate),
                if (snapshot.deviceSampleRate > 0) getString(R.string.format_hz, snapshot.deviceSampleRate) else "—")

        // Scores
        val fidelityScore = snapshot.fidelityScore
        if (fidelityScore != null) {
            binding.fidelityScore.text = getString(R.string.fidelity_score, fidelityScore.total)
            binding.fidelityScore.setOnClickListener {
                expandedScoreType = if (expandedScoreType == 1) 0 else 1
                updateScoreBreakdown(snapshot)
            }
            binding.fidelityScore.visibility = View.VISIBLE
        } else {
            binding.fidelityScore.visibility = View.GONE
        }

        val dspScore = snapshot.dspScore
        if (dspScore != null) {
            binding.dspScore.text = getString(R.string.dsp_score, dspScore.total)
            binding.dspScore.setOnClickListener {
                expandedScoreType = if (expandedScoreType == 2) 0 else 2
                updateScoreBreakdown(snapshot)
            }
            binding.dspScore.visibility = View.VISIBLE
        } else {
            binding.dspScore.visibility = View.GONE
        }

        updateScoreBreakdown(snapshot)
    }

    private fun updateScoreBreakdown(snapshot: AudioPipelineSnapshot) {
        when (expandedScoreType) {
            1 -> {
                binding.scoreBreakdownText.visibility = View.VISIBLE
                val items = snapshot.fidelityScore?.items ?: emptyList()
                val text = items.joinToString("\n") {
                    val sign = if (it.delta > 0) "+" else ""
                    "$sign${it.delta}  ${it.reason}"
                }
                binding.scoreBreakdownText.text = text
                binding.fidelityScore.alpha = 1.0f
                binding.dspScore.alpha = 0.5f
                binding.scrollView.scrollToEndImmediate()
            }
            2 -> {
                binding.scoreBreakdownText.visibility = View.VISIBLE
                val items = snapshot.dspScore?.items ?: emptyList()
                val text = items.joinToString("\n") {
                    val sign = if (it.delta > 0) "+" else ""
                    "$sign${it.delta}  ${it.reason}"
                }
                binding.scoreBreakdownText.text = text
                binding.fidelityScore.alpha = 0.5f
                binding.dspScore.alpha = 1.0f
                binding.scrollView.scrollToEndImmediate()
            }
            else -> {
                binding.scoreBreakdownText.visibility = View.GONE
                binding.fidelityScore.alpha = 1.0f
                binding.dspScore.alpha = 1.0f
                binding.scrollView.scrollToEndImmediate()
            }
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
