package app.simple.felicity.engine.managers

import app.simple.felicity.repository.constants.MediaConstants
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Pure state-machine assertions for the engine transitions that #191 had to
 * verify by ear. No player, decoder or media file is involved: the only signal
 * under test is the state the service reports to [MediaPlaybackManager].
 *
 * Every rebuild path (decoder switch, audio-mode switch, FFmpeg fallback, decoder
 * restore) asks [MediaPlaybackManager.resolvePlayWhenReady] because a failing
 * player's own `playWhenReady` is unreliable while an aborted crossfade leaves the
 * prerolled slot active. The tests below pin both that intent and the rebuild
 * decision the service actually consults at those call sites.
 */
@RunWith(RobolectricTestRunner::class)
class PlaybackStateMachineTest {

    @Before
    fun setUp() {
        MediaPlaybackManager.notifyPlaybackState(MediaConstants.PLAYBACK_PAUSED)
    }

    @After
    fun tearDown() {
        MediaPlaybackManager.stopSeekPositionUpdates()
        MediaPlaybackManager.notifyPlaybackState(MediaConstants.PLAYBACK_PAUSED)
    }

    @Test
    fun `playing state carries playback intent`() {
        MediaPlaybackManager.notifyPlaybackState(MediaConstants.PLAYBACK_PLAYING)

        assertTrue(MediaPlaybackManager.isPlaybackActive())
    }

    @Test
    fun `rebuild resumes when intent is playing even if the old player reports paused`() {
        // The #191 regression: after an aborted crossfade the outgoing slot's
        // playWhenReady is false, but the user never paused. The rebuild decision the
        // service consults must therefore resume.
        MediaPlaybackManager.notifyPlaybackState(MediaConstants.PLAYBACK_PLAYING)

        assertTrue(MediaPlaybackManager.resolvePlayWhenReady(playerPlayWhenReady = false))
    }

    @Test
    fun `rebuild stays paused when the user paused and the old player reports paused`() {
        MediaPlaybackManager.notifyPlaybackState(MediaConstants.PLAYBACK_PAUSED)

        assertFalse(MediaPlaybackManager.resolvePlayWhenReady(playerPlayWhenReady = false))
    }

    @Test
    fun `rebuild honours an explicit play request from the old player`() {
        // playWhenReady on the outgoing player wins even if the last reported state is
        // stale, so an in-flight start is never dropped by the rebuild.
        MediaPlaybackManager.notifyPlaybackState(MediaConstants.PLAYBACK_PAUSED)

        assertTrue(MediaPlaybackManager.resolvePlayWhenReady(playerPlayWhenReady = true))
    }

    @Test
    fun `decoder swap reports buffering and the fallback rebuild reads intent`() {
        MediaPlaybackManager.notifyPlaybackState(MediaConstants.PLAYBACK_PLAYING)
        MediaPlaybackManager.notifyPlaybackState(MediaConstants.PLAYBACK_BUFFERING)

        // BUFFERING is what the service reports while a decoder swap rebuilds the
        // player at the saved position; it is not a user pause, but it must not be
        // treated as PLAYING either. The rebuild restores the position separately.
        assertFalse(MediaPlaybackManager.isPlaybackActive())

        MediaPlaybackManager.notifyPlaybackState(MediaConstants.PLAYBACK_PLAYING)
        assertTrue(MediaPlaybackManager.isPlaybackActive())
    }

    @Test
    fun `pause and resume across a rebuild follow the reported state`() {
        MediaPlaybackManager.notifyPlaybackState(MediaConstants.PLAYBACK_PLAYING)
        MediaPlaybackManager.notifyPlaybackState(MediaConstants.PLAYBACK_PAUSED)
        assertFalse(MediaPlaybackManager.isPlaybackActive())

        MediaPlaybackManager.notifyPlaybackState(MediaConstants.PLAYBACK_PLAYING)
        assertTrue(MediaPlaybackManager.isPlaybackActive())
    }
}
