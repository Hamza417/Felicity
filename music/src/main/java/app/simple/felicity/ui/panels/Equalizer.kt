package app.simple.felicity.ui.panels

import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.simple.felicity.R
import app.simple.felicity.databinding.FragmentEqualizerBinding
import app.simple.felicity.decorations.equalizer.FelicityEqualizer
import app.simple.felicity.decorations.equalizer.SpeakersWaveView
import app.simple.felicity.decorations.knobs.FelicityKnobListener
import app.simple.felicity.decorations.toggles.FelicityButtonGroup.Companion.Button
import app.simple.felicity.decorations.utils.TextViewUtils.setTextWithFade
import app.simple.felicity.dialogs.player.EqualizerBandInputDialog.Companion.showGraphicEqInputDialog
import app.simple.felicity.dialogs.player.EqualizerBandInputDialog.Companion.showPeqInputDialog
import app.simple.felicity.dialogs.player.SaveEqualizerPreset.Companion.showSaveEqualizerPreset
import app.simple.felicity.engine.managers.EqualizerManager
import app.simple.felicity.extensions.fragments.MediaFragment
import app.simple.felicity.preferences.EqualizerPreferences
import app.simple.felicity.repository.models.EqualizerPreset
import app.simple.felicity.shared.models.ParsedBand
import app.simple.felicity.ui.subpanels.EqualizerPresets
import app.simple.felicity.viewmodels.panels.EqualizerViewModel
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Fragment that presents all equalizer controls: the 10-band graphic EQ sliders, balance,
 * stereo widening, and tape saturation. Each control persists its state via
 * [EqualizerPreferences] which is observed by the player service for immediate processor
 * updates. The 10-band sliders also drive [EqualizerManager] directly so the hardware
 * [android.media.audiofx.Equalizer] effect is updated in real-time.
 *
 * All initial preference reads are offloaded to the IO thread through [EqualizerViewModel]
 * so that the main thread is never blocked during fragment startup. Speaker and reverb panel
 * knobs are configured lazily the first time each panel is shown, avoiding any work for
 * panels the user never opens in a given session.
 *
 * Band gains are kept in sync with [EqualizerManager.bandGainsFlow] so any external change
 * (e.g., a future preset loader) is reflected in the UI automatically.
 *
 * The preset name label between the "Save Preset" and "Reset" buttons always reflects the
 * active preset, or "Custom" when the current EQ curve does not match any saved preset.
 * The ViewModel does that comparison in the background whenever the gains change.
 *
 * @author Hamza417
 */
class Equalizer : MediaFragment() {

    private lateinit var binding: FragmentEqualizerBinding
    private val viewModel: EqualizerViewModel by viewModels()

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        binding = FragmentEqualizerBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        requireHiddenMiniPlayer()

        setupViewFlipper(savedInstanceState)

        // The mode is read from preferences and applied once the initial state arrives,
        // so we defer the slider mode assignment to applyInitialState().

        binding.equalizerScreen.eqSwitch.setOnCheckedChangeListener { _, isChecked ->
            EqualizerManager.setEnabled(isChecked)
        }

        binding.equalizerScreen.savePreset.setOnClickListener {
            if (EqualizerPreferences.isParametricEqMode()) {
                // Save the current parametric EQ bands as a PEQ preset.
                childFragmentManager.showSaveEqualizerPreset { name, category ->
                    val bands = binding.equalizerScreen.equalizerSliders
                        .getPeqBands()
                        .map { band ->
                            ParsedBand(band.gain, band.q, band.frequencyHz, band.color, band.type)
                        }
                    viewModel.savePeqPreset(
                            name = name,
                            bands = bands,
                            preampDb = EqualizerManager.getPreamp(),
                            category = category,
                            onDuplicate = { /* show warning */ },
                            onSuccess = { /* list auto-updates via Room */ }
                    )
                }
            } else {
                // Save the current 10-band graphic EQ gains as a normal preset.
                childFragmentManager.showSaveEqualizerPreset { name, category ->
                    viewModel.savePreset(
                            name = name,
                            gains = EqualizerManager.getAllGains(),
                            preampDb = EqualizerManager.getPreamp(),
                            category = category,
                            onDuplicate = { /* show warning */ },
                            onSuccess = { /* the preset list updates automatically via Room */ }
                    )
                }
            }
        }

        binding.equalizerScreen.reset.setOnClickListener {
            withSureDialog { sure ->
                if (sure) {
                    if (EqualizerPreferences.isParametricEqMode()) {
                        // In PEQ mode we keep the band layout (frequency + Q)
                        // and only zero the gains — the user's carefully placed
                        // nodes stay where they are, just silenced.
                        EqualizerManager.resetPeqGains()
                    } else {
                        EqualizerManager.resetAllBands()
                    }
                    EqualizerPreferences.setPreampDb(0f)
                }
            }
        }

        binding.equalizerScreen.switchMode.setOnClickListener {
            val isParametric = EqualizerPreferences.isParametricEqMode()
            switchEqMode(parametric = !isParametric)
        }

        // Open the presets panel so the user can browse, apply, or save EQ snapshots.
        // It's a full-screen panel pushed onto the back stack — clean and simple.
        binding.equalizerScreen.presetName.setOnClickListener {
            openFragment(EqualizerPresets.newInstance(), EqualizerPresets.TAG)
        }

        // Register live-update observers for the EQ sliders. Initial values are applied
        // once the ViewModel delivers its state below.
        setupEqualizerSliderObservers()

        // Keep the preset name label in sync whenever the ViewModel figures out a match.
        observeCurrentPresetName()

        // Observe the EQ enabled state so the UI stays in sync if it is enabled externally.
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                EqualizerManager.eqEnabledFlow.collect { isEnabled ->
                    if (binding.equalizerScreen.eqSwitch.isChecked != isEnabled) {
                        binding.equalizerScreen.eqSwitch.isChecked = isEnabled
                    }
                    updateEqualizerEnabledState(isEnabled, animate = true)
                }
            }
        }

        // Collect the ViewModel's initial state (loaded on the IO thread) to populate
        // all visible controls without blocking the main thread.
        viewLifecycleOwner.lifecycleScope.launch {
            val state = viewModel.initialState.filterNotNull().first()
            applyInitialState(state)
        }
    }

    /**
     * Applies the fully loaded [EqualizerViewModel.EqualizerInitialState] to the UI.
     *
     * Panel 0 (EQ screen) is set up immediately since it is always the default visible
     * panel. Panel 1 (speaker) and panel 2 (reverb) are set up here only when the user
     * has already swiped to them before the ViewModel state arrived; otherwise they are
     * deferred until the first swipe via the ViewFlipper listener.
     */
    private fun applyInitialState(state: EqualizerViewModel.EqualizerInitialState) {
        // Apply the saved EQ mode before touching any slider values so the layout
        // is already in the right mode when we start feeding in data.
        val sliderMode = if (state.isParametricMode) {
            FelicityEqualizer.Companion.Mode.PARAMETRIC
        } else {
            FelicityEqualizer.Companion.Mode.GRAPHIC
        }
        binding.equalizerScreen.equalizerSliders.mode = sliderMode

        // If there are saved PEQ bands, restore them into the slider right away.
        if (state.isParametricMode && state.peqBandsRaw != null) {
            val bands = parsePeqBandsRaw(state.peqBandsRaw)
            if (bands.isNotEmpty()) {
                binding.equalizerScreen.equalizerSliders.setPeqBands(bands)
            }
        }

        setupEqualizerSliders(state)
        setupEqKnobs(state)
        setupSpeakerKnobs(state)
        setupReverbKnobs(state)
        updateRadar()
    }

    /**
     * Switches the EQ mode between graphic and parametric.
     *
     * When switching to parametric the current PEQ bands in the slider are preserved.
     * When switching to graphic the slider reverts to showing the 10-band gain positions
     * that are already stored in preferences.
     *
     * @param parametric True to switch to parametric EQ, false to go back to graphic.
     */
    private fun switchEqMode(parametric: Boolean) {
        if (parametric) {
            EqualizerManager.setEqMode(EqualizerPreferences.EQ_MODE_PARAMETRIC)
            binding.equalizerScreen.equalizerSliders.mode =
                FelicityEqualizer.Companion.Mode.PARAMETRIC
        } else {
            // Persist the current PEQ bands before leaving so the user can come back.
            savePeqBandsToPreferences()
            EqualizerManager.setEqMode(EqualizerPreferences.EQ_MODE_GRAPHIC)
            binding.equalizerScreen.equalizerSliders.mode =
                FelicityEqualizer.Companion.Mode.GRAPHIC
        }
    }

    /**
     * Reads the current PEQ bands from the slider and saves them to preferences
     * so they survive app restarts and mode switches.
     */
    private fun savePeqBandsToPreferences() {
        val bands = binding.equalizerScreen.equalizerSliders.getPeqBands()
            .map {
                ParsedBand(it.gain, it.q, it.frequencyHz, it.color, it.type)
            }

        val raw = EqualizerPreset.peqBandsToRaw(bands)
        EqualizerPreferences.setPeqBandsRaw(raw)
    }

    /**
     * Parses the stored PEQ bands raw string back into a list of
     * [FelicityEqualizer.Companion.PeqBand] objects ready to be fed into the slider.
     */
    private fun parsePeqBandsRaw(raw: String): List<FelicityEqualizer.Companion.PeqBand> {
        return raw.split("|").mapNotNull { segment ->
            val parts = segment.split(":")
            if (parts.size < 3) null
            else {
                val gain = parts[0].toFloatOrNull() ?: return@mapNotNull null
                val q = parts[1].toFloatOrNull() ?: return@mapNotNull null
                val freq = parts[2].toFloatOrNull() ?: return@mapNotNull null
                val color = parts.getOrNull(3)?.toIntOrNull() ?: 0
                val type = parts.getOrNull(4)?.toIntOrNull() ?: 0
                FelicityEqualizer.Companion.PeqBand(
                        gain = gain,
                        q = q,
                        frequencyHz = freq,
                        color = color,
                        type = type
                )
            }
        }
    }

    fun setupViewFlipper(savedInstanceState: Bundle?) {
        val initialScreen = savedInstanceState?.getInt(SCREEN_STATE_KEY) ?: 0
        binding.viewFlipper.displayedChild = initialScreen

        binding.panelGroup.setButtons(
                listOf(
                        Button(iconResId = R.drawable.ic_tune_16dp),
                        Button(iconResId = R.drawable.ic_knob_16dp),
                        Button(iconResId = R.drawable.ic_speaker_16dp)
                )
        )

        binding.panelGroup.setSelectedIndex(initialScreen, animate = false, notifyListener = false)
        setHeaderTitle(initialScreen)

        binding.panelGroup.setOnButtonSelectedListener { index ->
            binding.viewFlipper.displayedChild = index
        }

        binding.viewFlipper.setOnScreenChangedListener { index ->
            binding.panelGroup.setSelectedIndex(index, animate = true, notifyListener = false)
            setHeaderTitle(index)
        }
    }

    // -------------------------------------------------------------------------
    // 10-band EQ sliders
    // -------------------------------------------------------------------------

    /**
     * Registers the live-update flow observers for the EQ sliders. Initial values are NOT
     * applied here — they come from the ViewModel's [EqualizerViewModel.initialState].
     * This split avoids any synchronous preference read on the main thread.
     */
    private fun setupEqualizerSliderObservers() {
        binding.equalizerScreen.equalizerSliders.setOnBandChangedListener { bandIndex, gain, fromUser ->
            if (fromUser) {
                Log.d(TAG, "Band $bandIndex changed to ${gain}dB by user")
                if (bandIndex == FelicityEqualizer.PREAMP_BAND_INDEX) {
                    EqualizerManager.setPreamp(gain)
                } else {
                    EqualizerManager.setBandGain(bandIndex, gain)
                }
            }
        }

        val cachedParsedBands = ArrayList<ParsedBand>()
        binding.equalizerScreen.equalizerSliders.setOnPeqBandChangedListener { bands ->
            if (cachedParsedBands.size != bands.size) {
                cachedParsedBands.clear()
                cachedParsedBands.addAll(bands.map { ParsedBand(it.gain, it.q, it.frequencyHz, it.color, it.type) })
            } else {
                for (i in bands.indices) {
                    val p = cachedParsedBands[i]
                    val b = bands[i]
                    p.gain = b.gain
                    p.q = b.q
                    p.frequencyHz = b.frequencyHz
                    p.color = b.color
                    p.type = b.type
                }
            }
            EqualizerManager.setPeqBands(cachedParsedBands)
            binding.equalizerScreen.equalizerWave.setPeqBands(cachedParsedBands)
        }

        binding.equalizerScreen.equalizerSliders.setOnBandLongClickListener { bandIndex, currentGain ->
            childFragmentManager.showGraphicEqInputDialog(currentGain) { newGain ->
                if (bandIndex == FelicityEqualizer.PREAMP_BAND_INDEX) {
                    EqualizerManager.setPreamp(newGain)
                } else {
                    EqualizerManager.setBandGain(bandIndex, newGain)
                }
            }
        }

        binding.equalizerScreen.equalizerSliders.setOnPeqBandEditClickListener { _, band ->
            childFragmentManager.showPeqInputDialog(band.gain, band.frequencyHz, band.q) { newGain, newFreq, newQ ->
                band.gain = newGain
                band.frequencyHz = newFreq
                band.q = newQ

                // Re-apply to UI
                val bands = binding.equalizerScreen.equalizerSliders.getPeqBands()
                val parsedBands = bands.map { ParsedBand(it.gain, it.q, it.frequencyHz, it.color, it.type) }
                EqualizerManager.setPeqBands(parsedBands)
                binding.equalizerScreen.equalizerWave.setPeqBands(parsedBands)
                binding.equalizerScreen.equalizerSliders.invalidate()
            }
        }

        var isFirstGainsRun = true
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                EqualizerManager.bandGainsFlow.collect { gains ->
                    binding.equalizerScreen.equalizerSliders.setAllGains(gains, animate = !isFirstGainsRun)
                    isFirstGainsRun = false
                    if (EqualizerManager.eqModeFlow.value == EqualizerPreferences.EQ_MODE_GRAPHIC) {
                        binding.equalizerScreen.equalizerWave.setGains(gains)
                    }
                }
            }
        }

        var isFirstPreampRun = true
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                EqualizerManager.preampFlow.collect { db ->
                    binding.equalizerScreen.equalizerSliders.setPreampGain(db, animate = !isFirstPreampRun)
                    isFirstPreampRun = false
                }
            }
        }

        // Watch for mode switches triggered by preset loading so the slider layout
        // flips between graphic and parametric automatically when the user comes back.
        var isFirstModeRun = true
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                EqualizerManager.eqModeFlow.collect { mode ->
                    val targetMode = if (mode == EqualizerPreferences.EQ_MODE_PARAMETRIC) {
                        FelicityEqualizer.Companion.Mode.PARAMETRIC
                    } else {
                        FelicityEqualizer.Companion.Mode.GRAPHIC
                    }

                    val targetText = getString(if (mode == EqualizerPreferences.EQ_MODE_PARAMETRIC) {
                        R.string.switch_to_graphic_eq
                    } else {
                        R.string.switch_to_peq
                    })

                    if (isFirstModeRun) {
                        binding.equalizerScreen.switchMode.text = targetText
                        isFirstModeRun = false
                    } else {
                        binding.equalizerScreen.switchMode.setTextWithFade(targetText)
                    }

                    if (binding.equalizerScreen.equalizerSliders.mode != targetMode) {
                        binding.equalizerScreen.equalizerSliders.mode = targetMode

                        if (targetMode == FelicityEqualizer.Companion.Mode.PARAMETRIC) {
                            binding.equalizerScreen.equalizerWave.setPeqBands(
                                    EqualizerManager.peqBandsFlow.value, animateReveal = true)
                        } else {
                            binding.equalizerScreen.equalizerWave.setGains(
                                    EqualizerManager.bandGainsFlow.value, animateReveal = true)
                        }
                    }
                }
            }
        }

        // Watch for PEQ band updates pushed by a preset and feed them straight into
        // the slider so the knobs snap to the new values without any manual interaction.
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                EqualizerManager.peqBandsFlow.collect { bands ->
                    if (bands.isNotEmpty()) {
                        val peqBands = bands.map { band ->
                            FelicityEqualizer.Companion.PeqBand(
                                    gain = band.gain,
                                    q = band.q,
                                    frequencyHz = band.frequencyHz,
                                    color = band.color,
                                    type = band.type
                            )
                        }
                        binding.equalizerScreen.equalizerSliders.setPeqBands(peqBands)
                        if (EqualizerManager.eqModeFlow.value == EqualizerPreferences.EQ_MODE_PARAMETRIC) {
                            binding.equalizerScreen.equalizerWave.setPeqBands(bands)
                        }
                    }
                }
            }
        }
    }

    /**
     * Applies the initial slider positions from [state]. Called once after the ViewModel
     * delivers its state, keeping the restore animation disabled so the UI is ready
     * before the user sees it.
     */
    private fun setupEqualizerSliders(state: EqualizerViewModel.EqualizerInitialState) {
        binding.equalizerScreen.equalizerSliders.setAllGains(state.bandGains, animate = false)
        binding.equalizerScreen.equalizerSliders.setPreampGain(state.preampDb, animate = false)

        if (state.isParametricMode && state.peqBandsRaw != null) {
            val peqBands = parsePeqBandsRaw(state.peqBandsRaw)
            if (peqBands.isNotEmpty()) {
                val parsedBands = peqBands.map {
                    ParsedBand(it.gain, it.q, it.frequencyHz, it.color, it.type)
                }

                binding.equalizerScreen.equalizerWave.setPeqBands(parsedBands)
            } else {
                binding.equalizerScreen.equalizerWave.setGains(state.bandGains)
            }
        } else {
            binding.equalizerScreen.equalizerWave.setGains(state.bandGains)
        }
    }

    private fun updateEqualizerEnabledState(isEnabled: Boolean, animate: Boolean = true) {
        if (animate) {
            binding.equalizerScreen.equalizerSliders
                .animate()
                .alpha(if (isEnabled) 1f else 0.5f)
                .setDuration(300)
                .start()

            binding.equalizerScreen.equalizerSliders.isEnabled = isEnabled
        } else {
            binding.equalizerScreen.equalizerSliders.alpha = if (isEnabled) 1f else 0.5f
            binding.equalizerScreen.equalizerSliders.isEnabled = isEnabled
        }
    }

    /**
     * Collects [EqualizerViewModel.currentPresetName] and keeps the preset name label
     * between the Save and Reset buttons up to date. The fade animation makes the
     * transition between "Custom" and a named preset look smooth rather than jarring.
     * Also hides the Save button when the current EQ curve already matches a saved preset.
     */
    private fun observeCurrentPresetName() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.currentPresetName.collect { name ->
                    binding.equalizerScreen.presetName.text = name

                    if (name == EqualizerViewModel.CUSTOM_PRESET_NAME) {
                        binding.equalizerScreen.savePreset.visibility = View.VISIBLE
                    } else {
                        binding.equalizerScreen.savePreset.visibility = View.GONE
                    }
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // EQ screen knobs (bass, treble)
    // -------------------------------------------------------------------------

    /**
     * Wires up the bass and treble knobs on the EQ screen using initial values from
     * [state]. These knobs are part of panel 0 so they are configured eagerly alongside
     * the EQ sliders.
     */
    private fun setupEqKnobs(state: EqualizerViewModel.EqualizerInitialState) {
        // Bass knob (low-shelf at 250 Hz).
        // Knob value 0-100 maps to gain -12 dB (full cut) ... 0 dB (center) ... +12 dB (full boost).
        binding.speakerScreen.bassKnob.centerSnapEnabled = true
        binding.speakerScreen.bassKnob.setTickTexts("-12", "+12")
        binding.speakerScreen.bassKnob.divisionCount = 48 * 2
        binding.speakerScreen.bassKnob.setKnobPosition(bassDbToKnobValue(state.bassDb), animate = false)
        binding.speakerScreen.bassKnob.setListener(object : FelicityKnobListener {
            override fun onIncrement(value: Float) {}

            override fun onRotate(value: Float) {
                val db = knobValueToBassDb(value)
                EqualizerPreferences.setBassDb(db)
                Log.d(TAG, "Bass gain updated: ${db}dB")
                updateRadar()
            }

            override fun onLabel(value: Float): String {
                val db = knobValueToBassDb(value)
                return when {
                    db > 0.05f -> "+${"%.1f".format(db)} dB"
                    db < -0.05f -> "${"%.1f".format(db)} dB"
                    else -> "0 dB"
                }
            }

            override fun onUserInteractionStart(value: Float) {
                binding.speakerScreen.speakersRadar.setActiveAxis(SpeakersWaveView.Axis.BASS)
            }

            override fun onUserInteractionEnd(value: Float) {
                binding.speakerScreen.speakersRadar.setActiveAxis(null)
            }
        })

        // Treble knob (high-shelf at 4000 Hz).
        // Knob value 0-100 maps to gain -12 dB (full cut) ... 0 dB (center) ... +12 dB (full boost).
        binding.speakerScreen.trebleKnob.centerSnapEnabled = true
        binding.speakerScreen.trebleKnob.setTickTexts("-12", "+12")
        binding.speakerScreen.trebleKnob.divisionCount = 48 * 2
        binding.speakerScreen.trebleKnob.setKnobPosition(trebleDbToKnobValue(state.trebleDb), animate = false)
        binding.speakerScreen.trebleKnob.setListener(object : FelicityKnobListener {
            override fun onIncrement(value: Float) {}

            override fun onRotate(value: Float) {
                val db = knobValueToTrebleDb(value)
                EqualizerPreferences.setTrebleDb(db)
                Log.d(TAG, "Treble gain updated: ${db}dB")
                updateRadar()
            }

            override fun onLabel(value: Float): String {
                val db = knobValueToTrebleDb(value)
                return when {
                    db > 0.05f -> "+${"%.1f".format(db)} dB"
                    db < -0.05f -> "${"%.1f".format(db)} dB"
                    else -> "0 dB"
                }
            }

            override fun onUserInteractionStart(value: Float) {
                binding.speakerScreen.speakersRadar.setActiveAxis(SpeakersWaveView.Axis.TREBLE)
            }

            override fun onUserInteractionEnd(value: Float) {
                binding.speakerScreen.speakersRadar.setActiveAxis(null)
            }
        })
    }

    // -------------------------------------------------------------------------
    // Speaker screen knobs (stereo widening, tape saturation)
    // -------------------------------------------------------------------------

    /**
     * Wires up the knobs on the speaker screen. Called lazily the first time
     * the user swipes to panel 1.
     */
    private fun setupSpeakerKnobs(state: EqualizerViewModel.EqualizerInitialState) {
        binding.speakerScreen.speakersRadar.listener = object : SpeakersWaveView.Listener {
            override fun onBassChanged(bassDb: Float) {
                EqualizerPreferences.setBassDb(bassDb)
                binding.speakerScreen.bassKnob.setKnobPosition(bassDbToKnobValue(bassDb), animate = false)
            }

            override fun onTrebleChanged(trebleDb: Float) {
                EqualizerPreferences.setTrebleDb(trebleDb)
                binding.speakerScreen.trebleKnob.setKnobPosition(trebleDbToKnobValue(trebleDb), animate = false)
            }
        }

        // Stereo widening knob (mid/side matrix).
        // Knob value 0-100 maps to width 0.0 (mono) ... 1.0 (normal) ... 2.0 (max wide).
        binding.speakerScreen.stereoWideningKnob.centerSnapEnabled = true
        binding.speakerScreen.stereoWideningKnob.setTickTexts("M", "W")
        binding.speakerScreen.stereoWideningKnob.setKnobPosition(widthToKnobValue(state.stereoWidth), animate = false)
        binding.speakerScreen.stereoWideningKnob.divisionCount = 10 * 10
        binding.speakerScreen.stereoWideningKnob.setListener(object : FelicityKnobListener {
            override fun onIncrement(value: Float) {}

            override fun onRotate(value: Float) {
                val width = knobValueToWidth(value)
                EqualizerPreferences.setStereoWidth(width)
                Log.d(TAG, "Stereo width updated: width=$width")
                updateRadar()
            }

            override fun onLabel(value: Float): String {
                val width = knobValueToWidth(value)
                return when {
                    width < 0.02f -> "Mono"
                    width in 0.98f..1.02f -> getString(R.string.normal)
                    width > 1.0f -> "+${"%.0f".format((width - 1f) * 100)}%"
                    else -> "-${"%.0f".format((1f - width) * 100)}%"
                }
            }

            override fun onUserInteractionStart(value: Float) {
                binding.speakerScreen.speakersRadar.setActiveAxis(SpeakersWaveView.Axis.STEREO)
            }

            override fun onUserInteractionEnd(value: Float) {
                binding.speakerScreen.speakersRadar.setActiveAxis(null)
            }
        })

        // Tape saturation knob (algebraic soft-clip drive).
        // Knob value 0-100 maps to drive 0.0 (clean/off) ... 4.0 (maximum saturation).
        binding.speakerScreen.tapeSaturationKnob.setTickTexts("0", "4")
        binding.speakerScreen.tapeSaturationKnob.setKnobPosition(driveToKnobValue(state.tapeSaturationDrive), animate = false)
        binding.speakerScreen.tapeSaturationKnob.divisionCount = 4 * 10
        binding.speakerScreen.tapeSaturationKnob.setListener(object : FelicityKnobListener {
            override fun onIncrement(value: Float) {}

            override fun onRotate(value: Float) {
                val drive = knobValueToDrive(value)
                EqualizerPreferences.setTapeSaturationDrive(drive)
                Log.d(TAG, "Tape saturation drive updated: drive=$drive")
                updateRadar()
            }

            override fun onLabel(value: Float): String {
                val drive = knobValueToDrive(value)
                return if (drive < 0.05f) "Off" else "%.1f".format(drive)
            }

            override fun onUserInteractionStart(value: Float) {
                binding.speakerScreen.speakersRadar.setActiveAxis(SpeakersWaveView.Axis.TAPE)
            }

            override fun onUserInteractionEnd(value: Float) {
                binding.speakerScreen.speakersRadar.setActiveAxis(null)
            }
        })

    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(SCREEN_STATE_KEY, binding.viewFlipper.displayedChild)
    }

    private fun updateRadar() {
        binding.speakerScreen.speakersRadar.setState(
                bass = EqualizerPreferences.getBassDb(),
                treble = EqualizerPreferences.getTrebleDb(),
                stereoWidth = EqualizerPreferences.getStereoWidth(),
                tapeSaturation = EqualizerPreferences.getTapeSaturationDrive()
        )
    }

    // -------------------------------------------------------------------------
    // Reverb screen knobs (mix, fade, size, damp)
    // -------------------------------------------------------------------------

    /**
     * Wires up the four reverb knobs on the reverb screen. Called lazily the first time
     * the user swipes to panel 2.
     *
     * Each knob writes to [EqualizerPreferences], which is observed by the player service
     * and forwarded to the native DSP engine in real-time.
     */
    private fun updateReverbRadar() {
        binding.reverbScreen.reverbRadar.setState(
                mix = EqualizerPreferences.getReverbMix(),
                fade = EqualizerPreferences.getReverbDecay(),
                size = EqualizerPreferences.getReverbSize(),
                damp = EqualizerPreferences.getReverbDamp()
        )
    }

    private fun setupReverbKnobs(state: EqualizerViewModel.EqualizerInitialState) {
        // Init radar state
        binding.reverbScreen.reverbRadar.setState(state.reverbMix, state.reverbDecay, state.reverbSize, state.reverbDamp)

        binding.reverbScreen.reverbRadar.listener = object : app.simple.felicity.decorations.equalizer.ReverbWaveView.Listener {
            override fun onMixChanged(mix: Float) {
                EqualizerPreferences.setReverbMix(mix)
                binding.reverbScreen.reverbMixKnob.setKnobPosition(reverbMixToKnob(mix), animate = false)
            }

            override fun onFadeChanged(fade: Float) {
                EqualizerPreferences.setReverbDecay(fade)
                binding.reverbScreen.reverbFadeKnob.setKnobPosition(reverbDecayToKnob(fade), animate = false)
            }
        }

        // Mix knob — wet/dry ratio.
        // Knob value 0-100 maps to mix 0.0 (dry) ... 1.0 (fully wet).
        binding.reverbScreen.reverbMixKnob.setTickTexts("0%", "100%")
        binding.reverbScreen.reverbMixKnob.divisionCount = 100
        binding.reverbScreen.reverbMixKnob.setKnobPosition(
                reverbMixToKnob(state.reverbMix), animate = false)
        binding.reverbScreen.reverbMixKnob.setListener(object : FelicityKnobListener {
            override fun onIncrement(value: Float) {}

            override fun onRotate(value: Float) {
                val mix = knobToReverbMix(value)
                EqualizerPreferences.setReverbMix(mix)
                binding.reverbScreen.reverbRadar.setActiveAxis(app.simple.felicity.decorations.equalizer.ReverbWaveView.Axis.MIX)
                updateReverbRadar()
                Log.d(TAG, "Reverb mix updated: ${(mix * 100).toInt()}%")
            }

            override fun onLabel(value: Float): String {
                val mix = knobToReverbMix(value)
                return if (mix < 0.005f) "Off" else "${"%.0f".format(mix * 100)}%"
            }

            override fun onUserInteractionEnd(value: Float) {
                binding.reverbScreen.reverbRadar.setActiveAxis(null)
            }
        })

        // Fade knob — reverb decay time.
        // Knob value 0-100 maps to decay 0.0 (very short) ... 1.0 (very long hall).
        binding.reverbScreen.reverbFadeKnob.setTickTexts("S", "L")
        binding.reverbScreen.reverbFadeKnob.divisionCount = 100
        binding.reverbScreen.reverbFadeKnob.setKnobPosition(
                reverbDecayToKnob(state.reverbDecay), animate = false)
        binding.reverbScreen.reverbFadeKnob.setListener(object : FelicityKnobListener {
            override fun onIncrement(value: Float) {}

            override fun onRotate(value: Float) {
                val decay = knobToReverbDecay(value)
                EqualizerPreferences.setReverbDecay(decay)
                binding.reverbScreen.reverbRadar.setActiveAxis(app.simple.felicity.decorations.equalizer.ReverbWaveView.Axis.FADE)
                updateReverbRadar()
                Log.d(TAG, "Reverb decay updated: ${"%.2f".format(decay)}")
            }

            override fun onLabel(value: Float): String {
                val decay = knobToReverbDecay(value)
                return when {
                    decay < 0.05f -> "Short"
                    decay > 0.95f -> "Long"
                    else -> "${"%.0f".format(decay * 100)}%"
                }
            }

            override fun onUserInteractionEnd(value: Float) {
                binding.reverbScreen.reverbRadar.setActiveAxis(null)
            }
        })

        // Size knob — room size.
        // Knob value 0-100 maps to size 0.0 (small room) ... 1.0 (large hall).
        binding.reverbScreen.reverbSizeKnob.setTickTexts("S", "L")
        binding.reverbScreen.reverbSizeKnob.divisionCount = 100
        binding.reverbScreen.reverbSizeKnob.setKnobPosition(
                reverbSizeToKnob(state.reverbSize), animate = false)
        binding.reverbScreen.reverbSizeKnob.setListener(object : FelicityKnobListener {
            override fun onIncrement(value: Float) {}

            override fun onRotate(value: Float) {
                val size = knobToReverbSize(value)
                EqualizerPreferences.setReverbSize(size)
                binding.reverbScreen.reverbRadar.setActiveAxis(app.simple.felicity.decorations.equalizer.ReverbWaveView.Axis.SIZE)
                updateReverbRadar()
                Log.d(TAG, "Reverb size updated: ${"%.2f".format(size)}")
            }

            override fun onLabel(value: Float): String {
                val size = knobToReverbSize(value)
                return when {
                    size < 0.05f -> "S"
                    size > 0.95f -> "L"
                    else -> "${"%.0f".format(size * 100)}%"
                }
            }

            override fun onUserInteractionEnd(value: Float) {
                binding.reverbScreen.reverbRadar.setActiveAxis(null)
            }
        })

        // Damp knob — high-frequency damping, independent of the Fade (decay) knob.
        // Knob value 0-100 maps to damp 0.0 (brightest tail) ... 1.0 (darkest tail).
        // Decoupled from decay so long-but-dark and short-but-bright rooms are both possible.
        binding.reverbScreen.reverbDampKnob.setTickTexts("B", "D")
        binding.reverbScreen.reverbDampKnob.divisionCount = 100
        binding.reverbScreen.reverbDampKnob.setKnobPosition(
                reverbDampToKnob(state.reverbDamp), animate = false)
        binding.reverbScreen.reverbDampKnob.setListener(object : FelicityKnobListener {
            override fun onIncrement(value: Float) {}

            override fun onRotate(value: Float) {
                val damp = knobToReverbDamp(value)
                EqualizerPreferences.setReverbDamp(damp)
                binding.reverbScreen.reverbRadar.setActiveAxis(app.simple.felicity.decorations.equalizer.ReverbWaveView.Axis.DAMP)
                updateReverbRadar()
                Log.d(TAG, "Reverb damp updated: ${"%.2f".format(damp)}")
            }

            override fun onLabel(value: Float): String {
                val damp = knobToReverbDamp(value)
                return when {
                    damp < 0.05f -> "Bright"
                    damp > 0.95f -> "Dark"
                    else -> "${"%.0f".format(damp * 100)}%"
                }
            }

            override fun onUserInteractionEnd(value: Float) {
                binding.reverbScreen.reverbRadar.setActiveAxis(null)
            }
        })
    }

    private fun setHeaderTitle(position: Int) {
        val title = when (position) {
            0 -> getString(R.string.equalizer)
            1 -> getString(R.string.output)
            2 -> getString(R.string.reverb)
            else -> ""
        }

        binding.eqTitle.setTextWithFade(title)
    }

    override val wantsMiniPlayerVisible: Boolean
        get() = false

    companion object {
        fun newInstance(): Equalizer {
            val args = Bundle()
            val fragment = Equalizer()
            fragment.arguments = args
            return fragment
        }

        const val TAG = "Equalizer"

        /** Maps knob position [0..100] to stereo width [0..2]. */
        fun knobValueToWidth(knobValue: Float): Float = (knobValue / 50f).coerceIn(0f, 2f)

        /** Maps stereo width [0..2] to knob position [0..100]. */
        fun widthToKnobValue(width: Float): Float = (width * 50f).coerceIn(0f, 100f)

        /** Maps knob position [0..100] to tape saturation drive [0..4]. */
        fun knobValueToDrive(knobValue: Float): Float = (knobValue / 100f * 4f).coerceIn(0f, 4f)

        /** Maps tape saturation drive [0..4] to knob position [0..100]. */
        fun driveToKnobValue(drive: Float): Float = (drive / 4f * 100f).coerceIn(0f, 100f)

        /** Maps knob position [0..100] to bass/treble gain [-12..+12] dB. */
        fun knobValueToBassDb(knobValue: Float): Float = ((knobValue - 50f) / 50f * 12f).coerceIn(-12f, 12f)

        /** Maps bass gain [-12..+12] dB to knob position [0..100]. */
        fun bassDbToKnobValue(db: Float): Float = ((db / 12f * 50f) + 50f).coerceIn(0f, 100f)

        /** Maps knob position [0..100] to treble gain [-12..+12] dB. */
        fun knobValueToTrebleDb(knobValue: Float): Float = ((knobValue - 50f) / 50f * 12f).coerceIn(-12f, 12f)

        /** Maps treble gain [-12..+12] dB to knob position [0..100]. */
        fun trebleDbToKnobValue(db: Float): Float = ((db / 12f * 50f) + 50f).coerceIn(0f, 100f)

        /** Maps knob position [0..100] to reverb wet/dry mix [0..1]. */
        fun knobToReverbMix(knobValue: Float): Float = (knobValue / 100f).coerceIn(0f, 1f)

        /** Maps reverb wet/dry mix [0..1] to knob position [0..100]. */
        fun reverbMixToKnob(mix: Float): Float = (mix * 100f).coerceIn(0f, 100f)

        /** Maps knob position [0..100] to reverb decay parameter [0..1]. */
        fun knobToReverbDecay(knobValue: Float): Float = (knobValue / 100f).coerceIn(0f, 1f)

        /** Maps reverb decay parameter [0..1] to knob position [0..100]. */
        fun reverbDecayToKnob(decay: Float): Float = (decay * 100f).coerceIn(0f, 100f)

        /** Maps knob position [0..100] to reverb room-size parameter [0..1]. */
        fun knobToReverbSize(knobValue: Float): Float = (knobValue / 100f).coerceIn(0f, 1f)

        /** Maps reverb room-size parameter [0..1] to knob position [0..100]. */
        fun reverbSizeToKnob(size: Float): Float = (size * 100f).coerceIn(0f, 100f)

        /** Maps knob position [0..100] to reverb high-frequency damping [0..1]. */
        fun knobToReverbDamp(knobValue: Float): Float = (knobValue / 100f).coerceIn(0f, 1f)

        /** Maps reverb high-frequency damping [0..1] to knob position [0..100]. */
        fun reverbDampToKnob(damp: Float): Float = (damp * 100f).coerceIn(0f, 100f)

        private const val SCREEN_STATE_KEY = "screen_state"
    }
}