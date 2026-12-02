package app.simple.felicity.repository.loader

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Locks down the key folding used by [PlaylistDatabaseLoader] when it matches M3U
 * entries against SAF document IDs.
 */
class MatchKeyTest {

    @Test
    fun nfcAndNfdSpellingsShareAKey() {
        val composed = "Después"
        val decomposed = "Despu\u0065\u0301s"

        assertEquals(composed.matchKey(), decomposed.matchKey())
    }

    @Test
    fun caseIsFolded() {
        assertEquals("02. TRACK.MP3".matchKey(), "02. track.mp3".matchKey())
    }

    @Test
    fun asciiNamesKeepTheirShape() {
        assertEquals("02. track.mp3", "02. Track.mp3".matchKey())
    }

    @Test
    fun pathSegmentsFoldIndependently() {
        val composed = "primary:Music/Café/02. Después.m4a".matchKey()
        val decomposed = "primary:Music/Cafe\u0301/02. Despu\u0065\u0301s.m4a".matchKey()

        assertEquals(composed, decomposed)
    }
}
