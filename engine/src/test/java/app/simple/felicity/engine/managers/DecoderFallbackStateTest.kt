package app.simple.felicity.engine.managers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression cover for #213: an ALAC / hi-res queue must not rebuild the engine twice per track.
 *
 * The engine rebuild is the expensive operation (two ExoPlayers, two native sinks, a mixer, a
 * load control and a HandlerThread), so the test counts *restore requests* — the only events that
 * force a rebuild back to the user's decoder — instead of asserting on internal flags alone.
 */
class DecoderFallbackStateTest {

    private val nativeDecoder = 0
    private val ffmpegDecoder = 1
    private val noRestore = DecoderFallbackState.NO_DECODER

    @Test
    fun `sequential fallback tracks request a restore once per queue, not per track`() {
        val state = DecoderFallbackState()
        var restores = 0

        // First ALAC track fails natively and is retried through FFmpeg. The rebuild re-sets the
        // queue on the new player: that transition is an artefact of the rebuild and must not end
        // the segment.
        state.startRetry("track-0", nativeDecoder)
        if (state.onMediaItemTransition("track-0", isQueueReplaced = true) != noRestore) restores++

        // 200 tracks then play one after another inside the same queue.
        for (i in 1..200) {
            if (state.onMediaItemTransition("track-$i", isQueueReplaced = false) != noRestore) restores++
        }

        assertEquals("no rebuild while the same queue keeps playing", 0, restores)
        assertEquals("the first decoder choice is kept for the whole segment", nativeDecoder, state.previousDecoder)
        assertTrue(state.isSticky)
        assertFalse(state.isRetryInFlight)

        // Only the user starting a different queue pays for a rebuild.
        assertEquals(nativeDecoder, state.onMediaItemTransition("other-album-1", isQueueReplaced = true))
        assertFalse(state.isSticky)
        assertEquals(noRestore, state.previousDecoder)
    }

    @Test
    fun `replacing the queue ends the segment with exactly one restore`() {
        val state = DecoderFallbackState()
        state.startRetry("alac", nativeDecoder)
        state.onMediaItemTransition("alac", isQueueReplaced = true)
        state.onMediaItemTransition("alac-2", isQueueReplaced = false)

        assertTrue(state.isSticky)

        val restores = mutableListOf<Int>()
        restores += state.onMediaItemTransition("mp3-1", isQueueReplaced = true)
        restores += state.onMediaItemTransition("mp3-2", isQueueReplaced = false)
        restores += state.onMediaItemTransition("mp3-3", isQueueReplaced = true)

        assertEquals(listOf(nativeDecoder, noRestore, noRestore), restores)
        assertFalse(state.isSticky)
        assertEquals(noRestore, state.previousDecoder)
    }

    @Test
    fun `restore is not requested when no segment ever started`() {
        val state = DecoderFallbackState()

        assertEquals(noRestore, state.onMediaItemTransition("mp3", isQueueReplaced = true))
        assertFalse(state.isSticky)
        assertEquals(noRestore, state.previousDecoder)
    }

    @Test
    fun `a failed ffmpeg retry keeps the engine sticky and only clears the retry flag`() {
        val state = DecoderFallbackState()
        state.startRetry("alac", nativeDecoder)
        state.onMediaItemTransition("alac", isQueueReplaced = true)

        assertTrue(state.isRetryInFlight)

        // FFmpeg failed for the same item; the service skips it instead of rebuilding again.
        state.finishRetry()

        assertFalse(state.isRetryInFlight)
        assertEquals(null, state.retryItemId)
        assertTrue(state.isSticky)
        // Skipping to the next item must not restore either.
        assertEquals(noRestore, state.onMediaItemTransition("alac-2", isQueueReplaced = false))
        assertTrue(state.isSticky)
    }

    @Test
    fun `a second failing track in the same segment keeps the first captured decoder`() {
        val state = DecoderFallbackState()
        state.startRetry("a", nativeDecoder)
        state.onMediaItemTransition("a", isQueueReplaced = true)

        // A later track fails as well while the engine is already sticky.
        state.startRetry("b", ffmpegDecoder)

        assertEquals(nativeDecoder, state.previousDecoder)
        assertTrue(state.isSticky)
    }

    @Test
    fun `explicit decoder change discards the segment`() {
        val state = DecoderFallbackState()
        state.startRetry("alac", nativeDecoder)
        state.onMediaItemTransition("alac", isQueueReplaced = true)

        state.clear()

        assertFalse(state.isSticky)
        assertFalse(state.isRetryInFlight)
        // Nothing left to restore on the next queue change: the user's new choice is already live.
        assertEquals(noRestore, state.onMediaItemTransition("mp3", isQueueReplaced = true))
    }

    @Test
    fun `a skipped retry item resolves the retry on the first transition away`() {
        val state = DecoderFallbackState()
        state.startRetry("alac", nativeDecoder)
        state.onMediaItemTransition("alac", isQueueReplaced = true)

        assertEquals(noRestore, state.onMediaItemTransition("alac-next", isQueueReplaced = false))
        assertFalse(state.isRetryInFlight)
        assertEquals(null, state.retryItemId)
        assertTrue(state.isSticky)
    }
}
