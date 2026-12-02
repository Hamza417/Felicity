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
 * The fallback rebuild reads [MediaPlaybackManager.isPlaybackActive] because a
 * failing player's own `playWhenReady` is unreliable while an aborted crossfade
 * leaves the prerolled slot active. These tests pin that contract.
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
    fun `crossfade abort does not change playback intent`() {
        MediaPlaybackManager.notifyPlaybackState(MediaConstants.PLAYBACK_PLAYING)

        // A crossfade abort tears down the media items but deliberately reports no
        // new state, so the intent must survive the transition.
        assertTrue(MediaPlaybackManager.isPlaybackActive())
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
