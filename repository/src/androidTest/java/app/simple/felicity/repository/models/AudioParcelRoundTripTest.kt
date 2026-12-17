package app.simple.felicity.repository.models

import android.os.Parcel
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/**
 * `Audio` crosses configuration changes through [Parcel]: its constructor and `writeToParcel`
 * are a hand-maintained pair of column lists, and a single wrong width in one of them shifts
 * every field that follows.
 *
 * `size` was read with `readInt()` while `writeToParcel` wrote it with `writeLong()`. Four
 * bytes short, `albumArtist` came back empty, `year` received the album artist, `bitrate`
 * turned into garbage and `composer` read a length out of the middle of a string.
 *
 * Run with: ./gradlew :repository:connectedDebugAndroidTest
 */
@RunWith(AndroidJUnit4::class)
class AudioParcelRoundTripTest {

    @Test
    fun sizeAndTheFieldsAfterItSurviveARoundTrip() {
        val original = Audio().apply {
            id = 21L
            hash = 53_000_001L
            track = 7
            size = 8_000_000L
            title = "Björk"
            titleNormalized = "bjork"
            artist = "Sigur Rós"
            artistNormalized = "sigur ros"
            album = "Ágætis byrjun"
            albumNormalized = "agaetis byrjun"
            genre = "Post-Róck"
            genreNormalized = "post-rock"
            composer = "Jón Þór Birgisson"
            composerNormalized = "jon por birgisson"
            albumArtist = "Sigur Rós"
            year = "1999"
            bitrate = 320L
            duration = 431_000L
            path = "/storage/emulated/0/Music/agaetis/01 Intro.mp3"
        }

        val restored = roundTrip(original)

        // `size` itself, then one field for every position that follows it in the write order.
        assertEquals(8_000_000L, restored.size)
        assertEquals("Sigur Rós", restored.albumArtist)
        assertEquals("1999", restored.year)
        assertEquals(320L, restored.bitrate)
        assertEquals("Jón Þór Birgisson", restored.composer)
        assertEquals(431_000L, restored.duration)
        assertEquals("/storage/emulated/0/Music/agaetis/01 Intro.mp3", restored.path)

        // The normalised columns are written before `size`, so they must survive too.
        assertEquals("bjork", restored.titleNormalized)
        assertEquals("sigur ros", restored.artistNormalized)
        assertEquals("agaetis byrjun", restored.albumNormalized)
        assertEquals("post-rock", restored.genreNormalized)
        assertEquals("jon por birgisson", restored.composerNormalized)
    }

    @Test
    fun aMissingNormalisedColumnStaysNull() {
        val original = Audio().apply {
            id = 22L
            hash = 53_000_002L
            title = null
            titleNormalized = null
        }

        val restored = roundTrip(original)

        assertNull(restored.title)
        assertNull(restored.titleNormalized)
    }

    private fun roundTrip(audio: Audio): Audio {
        val parcel = Parcel.obtain()
        try {
            audio.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            return Audio.CREATOR.createFromParcel(parcel)
        } finally {
            parcel.recycle()
        }
    }
}
