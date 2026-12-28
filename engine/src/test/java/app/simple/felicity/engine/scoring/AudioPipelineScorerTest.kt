package app.simple.felicity.engine.scoring

import app.simple.felicity.engine.model.AudioPipelineSnapshot
import app.simple.felicity.engine.model.OutputDeviceType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AudioPipelineScorerTest {

    @Before
    fun setup() {
        app.simple.felicity.manager.SharedPreferences.init(RuntimeEnvironment.getApplication())
    }

    private fun createBaseSnapshot() = AudioPipelineSnapshot(
        trackFormat = "FLAC",
        bitDepth = 16,
        sampleRateHz = 44100,
        bitrateKbps = 800,
        channels = 2,
        decoderName = "FLAC Decoder",
        inputSampleRate = 44100,
        outputSampleRate = 44100,
        resamplerType = "None",
        resamplerQuality = "Passthrough",
        resamplerCutoffHz = 0,
        effectiveInputSampleRate = 44100,
        effectiveOutputSampleRate = 44100,
        dspFormat = "Int16",
        dspSampleRate = 44100,
        activeEqName = null,
        stereoExpandPercent = 100,
        buffers = "2x",
        latencyMs = 20,
        visualizerLatencyMs = 20,
        replayGainTrackGain = null,
        replayGainTrackPeak = null,
        replayGainAlbumGain = null,
        replayGainAlbumPeak = null,
        appliedReplayGainDb = 0f,
        audioOutputMode = "AudioTrack",
        deviceName = "Default",
        deviceBitDepthIn = 16,
        deviceBitDepthOut = 16,
        deviceSampleRate = 44100,
        sourceBitDepth = 16,
        isLossless = true,
        isAlac = false,
        outputDeviceType = OutputDeviceType.SPEAKER,
        halFormat = "Int16",
        isDirectBitPerfect = false,
        usbSupportedRates = null
    )

    @Test
    fun `lossless bit-perfect USB DAC path`() {
        val snapshot = createBaseSnapshot().copy(
            isDirectBitPerfect = true,
            outputDeviceType = OutputDeviceType.USB,
            audioOutputMode = "USB DAC (Direct)"
        )
        val fidelity = AudioPipelineScorer.score(snapshot).first
        
        val reasons = fidelity.items.map { it.reason }
        assertTrue(reasons.contains("No resampling between decoder and sink"))
        assertTrue(reasons.contains("Source rate equals processing rate"))
        assertTrue(reasons.contains("Lossless codec"))
        assertTrue(reasons.contains("Output bit depth >= source bit depth"))
        assertTrue(reasons.contains("Bit-perfect / direct USB passthrough"))
        assertTrue(reasons.contains("Output path: USB"))
    }

    @Test
    fun `44_1 kHz to 48 kHz AudioTrack path triggers clock-family penalty`() {
        val snapshot = createBaseSnapshot().copy(
            outputSampleRate = 48000,
            deviceSampleRate = 48000,
            resamplerType = "Software"
        )
        val fidelity = AudioPipelineScorer.score(snapshot).first
        
        val reasons = fidelity.items.map { it.reason }
        assertTrue("Expected clock family penalty", reasons.contains("Resampled across clock families"))
        val penalty = fidelity.items.find { it.reason == "Resampled across clock families" }?.delta
        assertEquals(-8, penalty)
    }

    @Test
    fun `bit-depth truncation penalty`() {
        val snapshot = createBaseSnapshot().copy(
            sourceBitDepth = 24,
            deviceBitDepthIn = 16
        )
        val fidelity = AudioPipelineScorer.score(snapshot).first
        
        val reasons = fidelity.items.map { it.reason }
        assertTrue("Expected source bit depth penalty", reasons.contains("Resolved bit depth below source depth"))
        val penalty = fidelity.items.find { it.reason == "Resolved bit depth below source depth" }?.delta
        assertEquals(-6, penalty)
    }

    @Test
    fun `orthogonality check`() {
        val baseSnapshot = createBaseSnapshot()
        
        // Base score
        val fidelity = AudioPipelineScorer.score(baseSnapshot).first
        
        // Switching output path should change Fidelity
        val usbSnapshot = baseSnapshot.copy(audioOutputMode = "USB DAC (Direct)")
        val usbFidelity = AudioPipelineScorer.score(usbSnapshot).first
        
        assertTrue(usbFidelity.total > fidelity.total)
    }
    
    @Test
    fun `unknown zero snapshot fields handled safely`() {
        val snapshot = createBaseSnapshot().copy(
            inputSampleRate = 0,
            outputSampleRate = 0,
            deviceSampleRate = 0,
            sampleRateHz = 0,
            dspSampleRate = 0,
            deviceBitDepthIn = 0,
            deviceBitDepthOut = 0,
            sourceBitDepth = 0
        )
        val fidelity = AudioPipelineScorer.score(snapshot).first
        
        val reasons = fidelity.items.map { it.reason }
        assertTrue(!reasons.contains("Resampled across clock families"))
        assertTrue(!reasons.contains("Decoded rate below output rate"))
    }
}