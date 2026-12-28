package app.simple.felicity.engine.scoring

import app.simple.felicity.engine.model.AudioPipelineSnapshot
import app.simple.felicity.engine.model.OutputDeviceType
import app.simple.felicity.engine.model.PipelineScore
import app.simple.felicity.engine.model.ScoreItem
import app.simple.felicity.preferences.AudioPreferences
import app.simple.felicity.preferences.EqualizerPreferences
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.roundToInt

object AudioPipelineScorer {
    fun score(
        snapshot: AudioPipelineSnapshot,
        // Since the requirements say "zero persisted state, no new settings", we'll just read from preferences directly.
        // The requirements say "(snapshot: AudioPipelineSnapshot, prefsSnapshot)". We can take the relevant pref values as parameters,
        // or just read them directly if they are fast, but passing them keeps it pure.
    ): Pair<PipelineScore, PipelineScore> {
        val fidelityItems = mutableListOf<ScoreItem>()
        var fidelityTotal = 0
        
        fun addFidelity(delta: Int, reason: String) {
            if (delta == 0) return
            fidelityItems.add(ScoreItem(delta, reason))
            fidelityTotal += delta
        }

        // --- Fidelity Score Rules ---
        
        val isResampled = snapshot.inputSampleRate != snapshot.outputSampleRate || 
                          snapshot.outputSampleRate != snapshot.deviceSampleRate
        
        if (!isResampled && snapshot.inputSampleRate > 0 && snapshot.deviceSampleRate > 0) {
            addFidelity(11, "No resampling between decoder and sink")
        }
        
        if (snapshot.sampleRateHz > 0 && snapshot.dspSampleRate > 0 && snapshot.sampleRateHz == snapshot.dspSampleRate) {
            addFidelity(11, "Source rate equals processing rate")
        }

        if (snapshot.isLossless) {
            addFidelity(11, "Lossless codec")
        }

        if (snapshot.isAlac) {
            addFidelity(11, "ALAC codec")
        }

        if (snapshot.deviceBitDepthOut >= snapshot.sourceBitDepth && snapshot.sourceBitDepth > 0) {
            addFidelity(10, "Output bit depth >= source bit depth")
        }

        if (snapshot.isDirectBitPerfect) {
            addFidelity(10, "Bit-perfect / direct USB passthrough")
        }

        // USB device-specific path rate tiers (if exposed, halved & capped): 0..+10
        val tiersCount = snapshot.usbSupportedRates?.size ?: 0
        if (tiersCount > 0) {
            val tierScore = min(10, tiersCount / 2)
            if (tierScore > 0) {
                addFidelity(tierScore, "USB DAC supported rate tiers")
            }
        }

        // Sample rate above 44.1 kHz baseline (44.1k -> 768k scaled): +1..+7
        val srScore = when (snapshot.sampleRateHz) {
            in 48000..88199 -> 1
            in 88200..95999 -> 2
            in 96000..176399 -> 3
            in 176400..191999 -> 4
            in 192000..352799 -> 5
            in 352800..383999 -> 6
            in 384000..Int.MAX_VALUE -> 7
            else -> 0
        }
        addFidelity(srScore, "Sample rate above 44.1 kHz baseline")

        // Source bit depth > 8-bit: +1..+4
        val depthScore = when {
            snapshot.sourceBitDepth >= 32 -> 4
            snapshot.sourceBitDepth >= 24 -> 3
            snapshot.sourceBitDepth >= 16 -> 2
            snapshot.sourceBitDepth > 8 -> 1
            else -> 0
        }
        addFidelity(depthScore, "Source bit depth > 8-bit")

        when (snapshot.outputDeviceType) {
            OutputDeviceType.WIRED_HEADSET -> addFidelity(5, "Wired headset output")
            else -> {}
        }

        when {
            snapshot.audioOutputMode.contains("USB") -> addFidelity(5, "Output path: USB")
            snapshot.audioOutputMode.contains("AAudio") || snapshot.audioOutputMode.contains("Oboe") -> addFidelity(5, "Output path: Exclusive")
            else -> addFidelity(3, "Output path: AudioTrack")
        }

        // No headroom attenuation
        if (EqualizerPreferences.getPreampDb() == 0f) {
            addFidelity(3, "No headroom attenuation")
        }

        // Prefer base rate (no upsampling) - upsampling means outputSampleRate > inputSampleRate
        if (snapshot.outputSampleRate <= snapshot.inputSampleRate && snapshot.inputSampleRate > 0) {
            addFidelity(3, "Prefer base rate (no upsampling)")
        }
        
        // Gapless active: +3
        if (AudioPreferences.isGaplessPlaybackEnabled()) {
            addFidelity(3, "Gapless active")
        }

        // Penalties
        if (snapshot.sampleRateHz > 0 && snapshot.outputSampleRate > 0 && snapshot.sampleRateHz < snapshot.outputSampleRate) {
            val penalty = min(24, ceil(snapshot.outputSampleRate.toDouble() / snapshot.sampleRateHz * 3).toInt())
            addFidelity(-penalty, "Decoded rate below output rate")
        }

        if (isResampled) {
            fun getFamily(rate: Int) = if (rate % 44100 == 0) 44100 else if (rate % 48000 == 0) 48000 else 0
            val inFam = getFamily(snapshot.inputSampleRate)
            val outFam = getFamily(snapshot.outputSampleRate)
            val devFam = getFamily(snapshot.deviceSampleRate)
            
            if ((inFam != 0 && outFam != 0 && inFam != outFam) || 
                (outFam != 0 && devFam != 0 && outFam != devFam)) {
                addFidelity(-8, "Resampled across clock families")
            }
        }

        if (snapshot.deviceBitDepthIn > 0 && snapshot.deviceBitDepthOut > 0 && snapshot.deviceBitDepthIn < snapshot.deviceBitDepthOut) {
            addFidelity(-6, "Resolved bit depth below pipeline output depth")
        }

        if (snapshot.deviceBitDepthIn > 0 && snapshot.sourceBitDepth > 0 && snapshot.deviceBitDepthIn < snapshot.sourceBitDepth) {
            addFidelity(-6, "Resolved bit depth below source depth")
        }

        // --- DSP Score Rules ---
        
        val dspItems = mutableListOf<ScoreItem>()
        var dspTotal = 0f
        
        fun addDsp(delta: Float, reason: String) {
            if (delta == 0f) return
            dspItems.add(ScoreItem(delta.roundToInt(), reason))
            dspTotal += delta
        }

        if (EqualizerPreferences.isEqEnabled()) {
            val gains = EqualizerPreferences.getAllBandGains()
            var activeBands = 0
            gains.forEach { if (it != 0f) activeBands++ }
            if (activeBands > 0) {
                addDsp(activeBands * 1.8f, "Active EQ bands")
            }

            // Custom / imported EQ preset: +10
            if (snapshot.activeEqName == "Custom") {
                addDsp(10f, "Custom EQ preset")
            }
        }

        val bass = EqualizerPreferences.getBassDb()
        val treble = EqualizerPreferences.getTrebleDb()
        if (bass != 0f) {
            addDsp(min(11f, (bass / 15f) * 11f), "Tone bass") 
        }
        if (treble != 0f) {
            addDsp(min(5f, (treble / 15f) * 5f), "Tone treble") 
        }

        val reverb = EqualizerPreferences.getReverbMix()
        if (reverb > 0f) {
            addDsp(reverb * 8f, "Reverb") 
        }

        val stereo = EqualizerPreferences.getStereoWidth()
        if (stereo != 1.0f) { 
            addDsp(2f, "Stereo Expand / width") 
        }

        if (EqualizerPreferences.isNightModeEnabled()) {
            addDsp(3f, "Limiter / compressor")
        }

        if (EqualizerPreferences.isAutoReplayGainEnabled()) {
            addDsp(3f, "ReplayGain active")
        }

        if (isResampled) {
            addDsp(3f, "Resampling occurred")
            if (snapshot.resamplerQuality != "Passthrough" && snapshot.resamplerQuality != "HAL Native" && snapshot.resamplerQuality != "Android SRC") {
                addDsp(3f, "Non-default resampler quality/type")
            }
        }

        val speed = EqualizerPreferences.getPlaybackSpeed()
        if (speed != 1.0f) {
            addDsp(2f, "Playback speed != 1.0x")
        }

        val preamp = EqualizerPreferences.getPreampDb()
        if (preamp != 0f) {
            addDsp(2f, "Preamp != 0 dB")
        }

        if (AudioPreferences.isCrossfadeEnabled()) {
            addDsp(2f, "Crossfade active")
        }

        if (stereo == 0f) {
            addDsp(1f, "Mono downmix")
        }

        val balance = EqualizerPreferences.getBalance()
        if (balance != 0f) {
            addDsp(1f, "Balance off-centre")
        }
        
        return Pair(
            PipelineScore(fidelityTotal, fidelityItems.filter { it.delta != 0 }),
            PipelineScore(dspTotal.roundToInt(), dspItems.filter { it.delta != 0 })
        )
    }
}
