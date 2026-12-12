package app.simple.felicity.dialogs.app

import android.content.Context
import android.database.ContentObserver
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.dynamicanimation.animation.SpringForce
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.lifecycleScope
import app.simple.felicity.databinding.DialogVolumeKnobBinding
import app.simple.felicity.decorations.knobs.FelicityKnobListener
import app.simple.felicity.dialogs.app.VolumeKnob.Companion.VOLUME_REPEAT_DELAY_MS
import app.simple.felicity.engine.usb.UsbDacDriver
import app.simple.felicity.extensions.dialogs.ScopedBottomSheetFragment
import app.simple.felicity.preferences.EqualizerPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlin.math.pow
import kotlin.math.roundToInt

class VolumeKnob : ScopedBottomSheetFragment() {

    private var audioManager: AudioManager? = null
    private lateinit var binding: DialogVolumeKnobBinding

    /**
     * Holds the latest target volume index (0..maxVolume). A value of -1 is the
     * sentinel used before the first rotation event so the collector skips it.
     *
     * Using [MutableStateFlow] instead of launching a coroutine per [FelicityKnobListener.onRotate]
     * call prevents flooding the system with redundant [AudioManager.setStreamVolume] requests:
     * the collector only processes the latest distinct value, and the main-thread update is a
     * simple field assignment with no allocation or scheduling overhead.
     */
    private val volumeFlow = MutableStateFlow(-1)

    private var isEventConsumed = false

    /**
     * When the user holds down a volume button, this runnable keeps firing at a fixed interval,
     * nudging the volume up or down one step at a time so the change feels gradual rather than
     * jumping straight to the maximum or minimum.
     *
     * It reschedules itself every [VOLUME_REPEAT_DELAY_MS] milliseconds until the key is released.
     */
    private var volumeRepeatRunnable: Runnable? = null
    private var closeRunnable: Runnable? = null

    private var isInteractingWithVolume = false
    private val resetInteractingFlagRunnable = Runnable { isInteractingWithVolume = false }

    private val volumeRepeatHandler = Handler(Looper.getMainLooper())
    private val closeHandler = Handler(Looper.getMainLooper())

    /** Cached stream maximum so it is not queried inside every rotation callback. */
    private val maxVolume: Int by lazy {
        audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15
    }

    private val volumeObserver by lazy {
        object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                super.onChange(selfChange, uri)
                if (!isInteractingWithVolume) {
                    setVolumeKnobPosition()
                }
            }
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        binding = DialogVolumeKnobBinding.inflate(inflater, container, false)

        requireActivity().volumeControlStream = AudioManager.STREAM_MUSIC
        audioManager = requireActivity().getSystemService(Context.AUDIO_SERVICE) as AudioManager?

        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        startCloseRunnable()
        setVolumeKnobPosition()
        setVolumeKnobGravity()

        binding.dotsIndicator.setCount(3)
        binding.dotsIndicator.setCurrentPage(0)
        binding.dotsIndicator.useThemeColors = true
        binding.dotsIndicator.springStiffness = SpringForce.STIFFNESS_LOW

        // Single background collector — only the latest distinct index reaches the audio manager.
        // Launched on Dispatchers.IO because setStreamVolume is a synchronous binder (IPC) call
        // that must not block the main thread. Note: flowOn() only shifts upstream operators;
        // the collect block itself runs on whichever dispatcher the coroutine was launched on.
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            volumeFlow
                .filter { it >= 0 }
                .distinctUntilChanged()
                .collect { index ->
                    audioManager?.setStreamVolume(AudioManager.STREAM_MUSIC, index, 0)
                    syncDacVolume()
                }
        }

        // Balance knob (constant-power panning).
        // Knob value 0-100 maps to pan -1 (full left) ... 0 (center) ... +1 (full right).
        binding.volumeKnobLayout.balanceKnob.centerSnapEnabled = true
        binding.volumeKnobLayout.balanceKnob.setTickTexts("L", "R")
        binding.volumeKnobLayout.balanceKnob.setKnobPosition(panToKnobValue(EqualizerPreferences.getBalance()), animate = false)
        binding.volumeKnobLayout.balanceKnob.setListener(object : FelicityKnobListener {
            override fun onIncrement(value: Float) {}

            override fun onRotate(value: Float) {
                val pan = knobValueToPan(value)
                EqualizerPreferences.setBalance(pan)
                Log.d(TAG, "Balance updated: pan=$pan")
            }

            override fun onUserInteractionStart(value: Float) {
                stopCloseRunnable()
            }

            override fun onLabel(value: Float): String {
                val pan = knobValueToPan(value)
                return when {
                    pan < -0.02f -> "L ${"%.0f".format(-pan * 100)}%"
                    pan > 0.02f -> "R ${"%.0f".format(pan * 100)}%"
                    else -> "C"
                }
            }
        })

        // Volume Knob
        setVolumeKnobPosition()
        binding.volumeKnobLayout.volumeKnob.setTickTexts("0", "100")
        binding.volumeKnobLayout.volumeKnob.setListener(object : FelicityKnobListener {
            override fun onIncrement(value: Float) {

            }

            override fun onRotate(value: Float) {
                // Map the 0..100 knob value to a stream index and emit — the collector deduplicates
                // and serializes the actual AudioManager calls on a background thread.
                volumeFlow.value = ((value / 100.0f) * maxVolume).roundToInt()
            }

            /**
             * Stream volume is a step index, so the readout has to be a whole percent. The default
             * one-decimal formatting printed values like "28.8" against a 0/100 scale.
             */
            override fun onLabel(value: Float): String = value.roundToInt().coerceIn(0, 100).toString()

            override fun onUserInteractionStart(value: Float) {
                stopCloseRunnable()
                isInteractingWithVolume = true
                handler.removeCallbacks(resetInteractingFlagRunnable)
            }

            override fun onUserInteractionEnd(value: Float) {
                startCloseRunnable()
                handler.postDelayed(resetInteractingFlagRunnable, 500)
            }
        })

        // Bass knob (low-shelf at 250 Hz).
        // Knob value 0-100 maps to gain -12 dB (full cut) ... 0 dB (center) ... +12 dB (full boost).
        binding.toneKnobLayout.bassKnob.centerSnapEnabled = true
        binding.toneKnobLayout.bassKnob.setTickTexts("-12", "+12")
        binding.toneKnobLayout.bassKnob.divisionCount = 48 * 2
        binding.toneKnobLayout.bassKnob.setKnobPosition(bassDbToKnobValue(EqualizerPreferences.getBassDb()), animate = false)
        binding.toneKnobLayout.bassKnob.setListener(object : FelicityKnobListener {
            override fun onIncrement(value: Float) {}

            override fun onRotate(value: Float) {
                val db = knobValueToBassDb(value)
                EqualizerPreferences.setBassDb(db)
                Log.d(TAG, "Bass gain updated: ${db}dB")
            }

            override fun onUserInteractionStart(value: Float) {
                stopCloseRunnable()
            }

            override fun onLabel(value: Float): String {
                val db = knobValueToBassDb(value)
                return when {
                    db > 0.05f -> "+${"%.1f".format(db)} dB"
                    db < -0.05f -> "${"%.1f".format(db)} dB"
                    else -> "0 dB"
                }
            }
        })

        // Treble knob (high-shelf at 4000 Hz).
        // Knob value 0-100 maps to gain -12 dB (full cut) ... 0 dB (center) ... +12 dB (full boost).
        binding.toneKnobLayout.trebleKnob.centerSnapEnabled = true
        binding.toneKnobLayout.trebleKnob.setTickTexts("-12", "+12")
        binding.toneKnobLayout.trebleKnob.divisionCount = 48 * 2
        binding.toneKnobLayout.trebleKnob.setKnobPosition(trebleDbToKnobValue(EqualizerPreferences.getTrebleDb()), animate = false)
        binding.toneKnobLayout.trebleKnob.setListener(object : FelicityKnobListener {
            override fun onIncrement(value: Float) {}

            override fun onRotate(value: Float) {
                val db = knobValueToTrebleDb(value)
                EqualizerPreferences.setTrebleDb(db)
                Log.d(TAG, "Treble gain updated: ${db}dB")
            }

            override fun onUserInteractionStart(value: Float) {
                stopCloseRunnable()
            }

            override fun onLabel(value: Float): String {
                val db = knobValueToTrebleDb(value)
                return when {
                    db > 0.05f -> "+${"%.1f".format(db)} dB"
                    db < -0.05f -> "${"%.1f".format(db)} dB"
                    else -> "0 dB"
                }
            }
        })

        // Pitch knob — shifts the perceived musical pitch up or down by up to one full octave.
        // Knob 0 = -12 semitones (one octave down), center = 0 st (concert pitch), 100 = +12 st (one octave up).
        // The center snap makes returning to concert pitch effortless — you will spend 99 % of your time there.
        binding.speedKnobLayout.pitchKnob.centerSnapEnabled = true
        binding.speedKnobLayout.pitchKnob.setTickTexts("-12", "+12")
        binding.speedKnobLayout.pitchKnob.divisionCount = 24  // one division per semitone across the full range
        binding.speedKnobLayout.pitchKnob.setKnobPosition(pitchSemitonesToKnobValue(EqualizerPreferences.getPitch()), animate = false)
        binding.speedKnobLayout.pitchKnob.setListener(object : FelicityKnobListener {
            override fun onIncrement(value: Float) {}

            override fun onRotate(value: Float) {
                // The player cannot handle rapid-fire PlaybackParameters updates without
                // stuttering, so we wait for the user to finish dragging before committing.
            }

            override fun onUserInteractionStart(value: Float) {
                stopCloseRunnable()
            }

            override fun onUserInteractionEnd(value: Float) {
                val semitones = knobValueToPitchSemitones(value)
                EqualizerPreferences.setPitch(semitones)
                Log.d(TAG, "Pitch updated: $semitones st → ×${"%.3f".format(pitchSemitonesToMultiplier(semitones))}")

                // When locked, mirror pitch to speed using the natural tape-speed relationship:
                // going up an octave doubles the speed, going down halves it.
                if (EqualizerPreferences.isPitchSpeedLocked()) {
                    val linkedSpeed = pitchSemitonesToMultiplier(semitones)
                    EqualizerPreferences.setPlaybackSpeed(linkedSpeed)
                    binding.speedKnobLayout.speedKnob.setKnobPosition(speedToKnobValue(linkedSpeed), animate = true)
                    Log.d(TAG, "Pitch lock → speed synced to ${linkedSpeed}x")
                }

                startCloseRunnable()
            }

            override fun onLabel(value: Float): String {
                val st = knobValueToPitchSemitones(value)
                return when {
                    st > 0.05f -> "+${"%.1f".format(st)} st"
                    st < -0.05f -> "${"%.1f".format(st)} st"
                    else -> getString(app.simple.felicity.R.string.normal)
                }
            }
        })

        // Speed knob — speeds up or slows down playback without altering pitch.
        // Knob 0 = 0.5x (half speed), center = 1.0x (normal), 100 = 2.0x (double speed).
        // Like the pitch knob, the value is committed only when the user lifts their finger.
        binding.speedKnobLayout.speedKnob.centerSnapEnabled = true
        binding.speedKnobLayout.speedKnob.setTickTexts("0.5x", "2x")
        binding.speedKnobLayout.speedKnob.divisionCount = 100
        binding.speedKnobLayout.speedKnob.setKnobPosition(speedToKnobValue(EqualizerPreferences.getPlaybackSpeed()), animate = false)
        binding.speedKnobLayout.speedKnob.setListener(object : FelicityKnobListener {
            override fun onIncrement(value: Float) {}

            override fun onRotate(value: Float) {
                // Same reason as the pitch knob — we let the user finish before flushing.
            }

            override fun onUserInteractionStart(value: Float) {
                stopCloseRunnable()
            }

            override fun onUserInteractionEnd(value: Float) {
                val speed = knobValueToSpeed(value)
                EqualizerPreferences.setPlaybackSpeed(speed)
                Log.d(TAG, "Playback speed updated: ${speed}x")

                // When locked, derive the matching pitch from the speed so they always
                // stay in the tape-speed relationship (pitch = log2(speed) * 12 semitones).
                if (EqualizerPreferences.isPitchSpeedLocked()) {
                    val linkedSemitones = kotlin.math.log2(speed.toDouble()).toFloat() * 12f
                    EqualizerPreferences.setPitch(linkedSemitones)
                    binding.speedKnobLayout.pitchKnob.setKnobPosition(pitchSemitonesToKnobValue(linkedSemitones), animate = true)
                    Log.d(TAG, "Speed lock → pitch synced to $linkedSemitones st")
                }

                startCloseRunnable()
            }

            override fun onLabel(value: Float): String {
                val speed = knobValueToSpeed(value)
                return when {
                    speed in 0.99f..1.01f -> getString(app.simple.felicity.R.string.normal)
                    else -> "${"%.2f".format(speed)}x"
                }
            }
        })

        // Lock button — sits between the speed and pitch knobs. Tapping it toggles whether
        // both knobs move together following the tape-speed relationship (faster = higher pitch).
        val lockButton = binding.speedKnobLayout.lockPitchSpeedButton
        lockButton.setImageResource(
                if (EqualizerPreferences.isPitchSpeedLocked()) app.simple.felicity.R.drawable.ic_locked_16dp else app.simple.felicity.R.drawable.ic_unlocked_16dp
        )

        lockButton.setOnClickListener {
            val nowLocked = !EqualizerPreferences.isPitchSpeedLocked()
            EqualizerPreferences.setPitchSpeedLocked(nowLocked)
            lockButton.setImageResource(if (nowLocked) app.simple.felicity.R.drawable.ic_locked_16dp else app.simple.felicity.R.drawable.ic_unlocked_16dp)
            Log.d(TAG, "Pitch/speed lock toggled: $nowLocked")
            startCloseRunnable()
        }

        binding.speedKnobLayout.resetSpeedButton.setOnClickListener {
            EqualizerPreferences.setPlaybackSpeed(1.0f)
            EqualizerPreferences.setPitch(0.0f)
            binding.speedKnobLayout.speedKnob.setKnobPosition(speedToKnobValue(1.0f), animate = true)
            binding.speedKnobLayout.pitchKnob.setKnobPosition(pitchSemitonesToKnobValue(0.0f), animate = true)
            startCloseRunnable()
        }

        binding.viewFlipper.setOnScreenChangedListener {
            stopCloseRunnable()
            binding.dotsIndicator.setCurrentPage(it)

            // User has swiped, and we should assume we are in the interaction mode
            // So let the dialog be... unless volume is pressed/adjusted
            //            if (it == 0) {
            //                startCloseRunnable()
            //            }
        }

        //        binding.equalizer.setOnClickListener {
        //            volumeListener?.onEqualizerClicked().also {
        //                dismiss()
        //            }
        //        }

        // Hardware volume keys
        dialog?.setOnKeyListener { _, keyCode, event ->
            when (keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP -> {
                    when (event.action) {
                        KeyEvent.ACTION_DOWN -> {
                            binding.viewFlipper.displayedChild = 0
                            stopCloseRunnable()
                            isInteractingWithVolume = true
                            handler.removeCallbacks(resetInteractingFlagRunnable)

                            /**
                             * Only kick off the repeating runnable on the very first down event
                             * (repeatCount == 0). Subsequent hardware repeats are ignored here
                             * because our own handler takes over the pacing from that point on.
                             */
                            if (event.repeatCount == 0 && isEventConsumed.not()) {
                                isEventConsumed = true
                                startVolumeRepeat(raising = true)
                            }
                        }
                        KeyEvent.ACTION_UP -> {
                            isEventConsumed = false
                            stopVolumeRepeat()
                            startCloseRunnable()
                            handler.postDelayed(resetInteractingFlagRunnable, 500)
                        }
                    }

                    true
                }
                KeyEvent.KEYCODE_VOLUME_DOWN -> {
                    when (event.action) {
                        KeyEvent.ACTION_DOWN -> {
                            binding.viewFlipper.displayedChild = 0
                            stopCloseRunnable()
                            isInteractingWithVolume = true
                            handler.removeCallbacks(resetInteractingFlagRunnable)

                            /**
                             * Only kick off the repeating runnable on the very first down event
                             * (repeatCount == 0). Subsequent hardware repeats are ignored here
                             * because our own handler takes over the pacing from that point on.
                             */
                            if (event.repeatCount == 0 && isEventConsumed.not()) {
                                isEventConsumed = true
                                startVolumeRepeat(raising = false)
                            }
                        }
                        KeyEvent.ACTION_UP -> {
                            isEventConsumed = false
                            stopVolumeRepeat()
                            startCloseRunnable()
                            handler.postDelayed(resetInteractingFlagRunnable, 500)
                        }
                    }

                    true
                }

                else -> false
            }
        }
    }

    /**
     * Fires the appropriate step function immediately, then re-posts itself every
     * [VOLUME_REPEAT_DELAY_MS] ms so the volume climbs (or falls) one step at a time
     * for as long as the hardware button stays pressed.
     */
    private fun startVolumeRepeat(raising: Boolean) {
        stopVolumeRepeat()
        volumeRepeatRunnable = object : Runnable {
            override fun run() {
                if (raising) raiseByFivePercent() else lowerByFivePercent()
                volumeRepeatHandler.postDelayed(this, VOLUME_REPEAT_DELAY_MS)
            }
        }
        volumeRepeatRunnable?.run()
    }

    private fun startCloseRunnable() {
        stopCloseRunnable()
        closeRunnable = Runnable { dismissAllowingStateLoss() }
        closeHandler.postDelayed(closeRunnable!!, VOLUME_CLOSE_DELAY_MS)
    }

    /**
     * The first page used to hold a single knob, so the "Volume Knob Position" preference could
     * slide it left / center / right. With balance and volume sharing the page it fills the sheet
     * edge to edge and there is no room left to shift, which is also why the old
     * `root.gravity` calls became a no-op as soon as the row got wider than the sheet.
     *
     * Kept as a no-op (instead of deleting the setting) until the page decides what the preference
     * should mean for a two-knob layout; see the layout comment in sub_layout_volume_knob.xml.
     */
    private fun setVolumeKnobGravity() = Unit

    private fun stopCloseRunnable() {
        closeRunnable?.let { closeHandler.removeCallbacks(it) }
        closeRunnable = null
    }

    private fun stopVolumeRepeat() {
        volumeRepeatRunnable?.let { volumeRepeatHandler.removeCallbacks(it) }
        volumeRepeatRunnable = null
    }

    private fun raiseByFivePercent() {
        val currentVolume = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC)?.toFloat() ?: 0f
        val maxVolume = audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC)?.toFloat() ?: 1f
        val newVolume = (currentVolume + 0.05f * maxVolume).coerceAtMost(maxVolume)
        audioManager?.setStreamVolume(AudioManager.STREAM_MUSIC, newVolume.roundToInt(), 0)
        syncDacVolume()
        setVolumeKnobPosition()
    }

    private fun lowerByFivePercent() {
        val currentVolume = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC)?.toFloat() ?: 0f
        val maxVolume = audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC)?.toFloat() ?: 1f
        val newVolume = (currentVolume - 0.05f * maxVolume).coerceAtLeast(0f)
        audioManager?.setStreamVolume(AudioManager.STREAM_MUSIC, newVolume.roundToInt(), 0)
        syncDacVolume()
        setVolumeKnobPosition()
    }

    /**
     * Pushes the current system volume to the USB DAC's hardware Feature Unit so
     * the DAC output level stays paired with the Android media volume. Safe to call
     * even when no DAC is connected — [UsbDacDriver.setHardwareVolume] no-ops.
     */
    private fun syncDacVolume() {
        val context = context ?: return
        UsbDacDriver.getInstance(context).syncSystemVolumeToDac()
    }

    override fun onStart() {
        super.onStart()
        requireContext().contentResolver.registerContentObserver(
                Settings.System.CONTENT_URI, true, volumeObserver)
    }

    override fun onStop() {
        super.onStop()
        requireContext().contentResolver.unregisterContentObserver(volumeObserver)
    }

    private fun setVolumeKnobPosition() {
        val current = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC)?.toFloat() ?: 0f
        val max = audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC)?.toFloat() ?: 1f
        binding.volumeKnobLayout.volumeKnob.setKnobPosition((current / max) * 100f)
    }

    override fun onDestroy() {
        stopVolumeRepeat()
        stopCloseRunnable()
        closeHandler.removeCallbacksAndMessages(null)
        volumeRepeatHandler.removeCallbacksAndMessages(null)
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    companion object {

        fun newInstance(): VolumeKnob {
            val fragment = VolumeKnob()
            fragment.arguments = Bundle()
            return fragment
        }

        fun AppCompatActivity.showVolumeKnob(): VolumeKnob {
            if (!supportFragmentManager.isVolumeKnobShowing()) {
                val dialog = newInstance()
                dialog.show(supportFragmentManager, TAG)
                return dialog
            }
            return supportFragmentManager.findFragmentByTag(TAG) as VolumeKnob
        }

        private fun FragmentManager.isVolumeKnobShowing(): Boolean = findFragmentByTag(TAG) != null

        /** Maps knob position [0..100] to bass/treble gain [-12..+12] dB. */
        fun knobValueToBassDb(knobValue: Float): Float = ((knobValue - 50f) / 50f * 12f).coerceIn(-12f, 12f)

        /** Maps bass gain [-12..+12] dB to knob position [0..100]. */
        fun bassDbToKnobValue(db: Float): Float = ((db / 12f * 50f) + 50f).coerceIn(0f, 100f)

        /** Maps knob position [0..100] to treble gain [-12..+12] dB. */
        fun knobValueToTrebleDb(knobValue: Float): Float = ((knobValue - 50f) / 50f * 12f).coerceIn(-12f, 12f)

        /** Maps treble gain [-12..+12] dB to knob position [0..100]. */
        fun trebleDbToKnobValue(db: Float): Float = ((db / 12f * 50f) + 50f).coerceIn(0f, 100f)

        /**
         * Maps knob position [0..100] to a pitch offset in semitones [-12..+12].
         *
         * The mapping is intentionally linear so each physical degree of rotation
         * corresponds to the same number of semitones — musicians think in semitones,
         * so a linear feel here is actually the most intuitive choice.
         */
        fun knobValueToPitchSemitones(knobValue: Float): Float =
            ((knobValue - 50f) / 50f * 12f).coerceIn(-12f, 12f)

        /** Maps a pitch offset in semitones [-12..+12] to knob position [0..100]. */
        fun pitchSemitonesToKnobValue(semitones: Float): Float =
            ((semitones / 12f) * 50f + 50f).coerceIn(0f, 100f)

        /**
         * Converts a semitone offset to a raw pitch multiplier using the standard formula
         * multiplier = 2^(n/12). This is what ExoPlayer's PlaybackParameters actually wants.
         *
         * Examples: -12 st → 0.5x (one octave down), 0 st → 1.0x, +12 st → 2.0x.
         */
        fun pitchSemitonesToMultiplier(semitones: Float): Float =
            (2f).pow(semitones / 12f).coerceIn(0.5f, 2.0f)

        /**
         * Maps knob position [0..100] to a playback speed multiplier [0.5..2.0].
         *
         * A logarithmic curve is used so the knob feels balanced — the center (50)
         * lands precisely at 1.0x, the left half covers 0.5x–1.0x, and the right half
         * covers 1.0x–2.0x, giving equal perceived "distance" on each side.
         * Formula: speed = 2^((knob - 50) / 50)
         */
        fun knobValueToSpeed(knobValue: Float): Float =
            (2f).pow((knobValue - 50f) / 50f).coerceIn(0.5f, 2.0f)

        /** Maps a speed multiplier [0.5..2.0] to knob position [0..100]. */
        fun speedToKnobValue(speed: Float): Float =
            (kotlin.math.ln(speed.toDouble()) / kotlin.math.ln(2.0) * 50.0 + 50.0).toFloat().coerceIn(0f, 100f)

        fun panToKnobValue(pan: Float): Float = ((pan * 50f) + 50f).coerceIn(0f, 100f)

        fun knobValueToPan(knobValue: Float): Float = ((knobValue - 50f) / 50f).coerceIn(-1f, 1f)

        const val TAG = "VolumeKnob"

        /** How long to wait between each automatic volume step while the button is held down. */
        private const val VOLUME_REPEAT_DELAY_MS = 250L
        private const val VOLUME_CLOSE_DELAY_MS = 3000L
    }
}
