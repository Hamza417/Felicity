package app.simple.felicity.repository.covers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression cover for #213: a 3000 px album cover must never be decoded at full resolution.
 *
 * The service used to decode every `cover.jpg` as-is (34 MB per 3000×3000 image), and the pixel
 * memory only came back through a GC the tiny Java-side Bitmap never triggered, so sequential
 * playback grew the native heap without bound.
 */
class ArtworkSamplingTest {

    @Test
    fun `three thousand pixel covers decode at half size`() {
        assertEquals(2, artworkSampleSize(3000))
    }

    @Test
    fun `covers already under the cap are decoded as-is`() {
        assertEquals(1, artworkSampleSize(1024))
        assertEquals(1, artworkSampleSize(MAX_ARTWORK_DIMENSION))
        // Exactly twice the cap would still decode to the cap: 2560 / 2 == 1280.
        assertEquals(2, artworkSampleSize(MAX_ARTWORK_DIMENSION * 2))
    }

    @Test
    fun `very large covers step by powers of two`() {
        assertEquals(4, artworkSampleSize(6000))
        assertEquals(8, artworkSampleSize(20000))
    }

    @Test
    fun `sampled longest side never exceeds twice the cap`() {
        for (longest in intArrayOf(1290, 1500, 2048, 2999, 3000, 4096, 6000, 12000, 20000)) {
            val decoded = longest / artworkSampleSize(longest)
            assertTrue(
                    "longest=$longest decoded=$decoded",
                    decoded < MAX_ARTWORK_DIMENSION * 2
            )
        }
    }

    @Test
    fun `nonsense bounds fall back to a full decode`() {
        assertEquals(1, artworkSampleSize(0))
        assertEquals(1, artworkSampleSize(-1))
        assertEquals(1, artworkSampleSize(3000, 0))
    }
}
