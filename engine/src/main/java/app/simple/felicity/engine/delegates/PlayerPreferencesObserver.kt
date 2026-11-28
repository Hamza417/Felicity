package app.simple.felicity.engine.delegates

import android.content.SharedPreferences
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import app.simple.felicity.engine.managers.AudioProcessorManager
import app.simple.felicity.engine.managers.CrossfadePlayerManager
import app.simple.felicity.engine.managers.EqualizerManager
import app.simple.felicity.preferences.AudioPreferences
import app.simple.felicity.preferences.EqualizerPreferences
import app.simple.felicity.preferences.VisualizerPreferences

@OptIn(UnstableApi::class)
class PlayerPreferencesObserver(
        private val audioProcessorManager: AudioProcessorManager,
        private val playerManager: CrossfadePlayerManager,
        private val onReplayGainPreferenceChanged: () -> Unit,
        private val switchDecoder: () -> Unit,
        private val switchAudioMode: () -> Unit,
        private val configureGaplessPlayback: () -> Unit,
        private val applyPlaybackParameters: (speed: Float, pitch: Float) -> Unit
) : SharedPreferences.OnSharedPreferenceChangeListener {

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        when (key) {
            EqualizerPreferences.AUTO_REPLAY_GAIN_ENABLED,
            EqualizerPreferences.REPLAY_GAIN_MODE -> onReplayGainPreferenceChanged()
            AudioPreferences.AUDIO_DECODER -> {
                Log.d(TAG, "Audio decoder preference changed, switching decoder...")
                switchDecoder()
            }
            AudioPreferences.FFT_RESOLUTION -> {
                val newFftSize = AudioPreferences.getFftResolution()
                Log.d(TAG, "FFT resolution changed to: $newFftSize")
                audioProcessorManager.visualizerProcessor.updateFftResolution(newFftSize)
            }
            VisualizerPreferences.LATENCY_OFFSET_MS -> {
                Log.d(TAG, "Visualizer latency offset changed to: ${VisualizerPreferences.getLatencyOffsetMs()} ms")
                audioProcessorManager.applyVisualizerLatencyOffset()
            }
            AudioPreferences.HIRES_OUTPUT -> {
                val hiresEnabled = AudioPreferences.isHiresOutputEnabled()
                Log.d(TAG, "Hi-Res output preference changed to: $hiresEnabled")
                switchAudioMode()
            }
            AudioPreferences.GAPLESS_PLAYBACK -> {
                configureGaplessPlayback()
            }
            AudioPreferences.CROSSFADE_ENABLED,
            AudioPreferences.CROSSFADE_DURATION -> {
                val crossfadeDuration = if (AudioPreferences.isCrossfadeEnabled()) {
                    AudioPreferences.getCrossfadeDuration()
                } else {
                    0L
                }
                playerManager.crossfadeDurationMs = crossfadeDuration
                Log.d(TAG, "Crossfade duration changed to $crossfadeDuration ms")
            }
            EqualizerPreferences.PITCH,
            EqualizerPreferences.PLAYBACK_SPEED -> {
                val pitch = EqualizerPreferences.getPitch()
                val speed = EqualizerPreferences.getPlaybackSpeed()
                Log.d(TAG, "Playback parameters changed — speed=${speed}x, pitch=${pitch}x")
                applyPlaybackParameters(speed, pitch)
            }
            else -> {
                // Handle each individual EQ band preference change
                if (key != null && key.startsWith(EqualizerPreferences.EQ_BAND_KEY_PREFIX)) {
                    val bandIndex = key.removePrefix(EqualizerPreferences.EQ_BAND_KEY_PREFIX).toIntOrNull()
                    if (bandIndex != null) {
                        Log.d(TAG, "EQ band $bandIndex preference changed")
                        EqualizerManager.applyBandFromPreference(bandIndex)
                    }
                }
            }
        }
    }

    companion object {
        private const val TAG = "PlayerPrefsObserver"
    }
}
