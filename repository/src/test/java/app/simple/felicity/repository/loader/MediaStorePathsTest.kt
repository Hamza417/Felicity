package app.simple.felicity.repository.loader

import app.simple.felicity.repository.loader.MediaStorePaths.resolvePathByName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Unit tests for the file name based path resolution used to fill in
 * [app.simple.felicity.repository.models.Audio.getPath].
 *
 * The tag based lookup in [MediaStorePaths.buildMediaStorePathMap] is only covered
 * indirectly, since it needs a real [android.content.ContentResolver].
 *
 * @author Hamza417
 */
class MediaStorePathsTest {

    private val pathsByFileName = mapOf(
            "02 - stella lefty - boston.flac" to listOf(
                    "/storage/emulated/0/Music/Billboard Top 100/02 - STELLA LEFTY - Boston.flac",
                    "/storage/emulated/0/Music/UK Top 40/02 - STELLA LEFTY - Boston.flac"
            ),
            "04 - stella lefty - boston.flac" to listOf(
                    "/storage/emulated/0/Music/UK Top 40/04 - STELLA LEFTY - Boston.flac"
            )
    )

    @Test
    fun `a unique file name resolves without the folder`() {
        assertEquals(
                "/storage/emulated/0/Music/UK Top 40/04 - STELLA LEFTY - Boston.flac",
                resolvePathByName("primary:Music/Unknown/04 - STELLA LEFTY - Boston.flac", pathsByFileName)
        )
    }

    @Test
    fun `a shared file name is disambiguated by the folder in the document name`() {
        assertEquals(
                "/storage/emulated/0/Music/UK Top 40/02 - STELLA LEFTY - Boston.flac",
                resolvePathByName("primary:Music/UK Top 40/02 - STELLA LEFTY - Boston.flac", pathsByFileName)
        )
        assertEquals(
                "/storage/emulated/0/Music/Billboard Top 100/02 - STELLA LEFTY - Boston.flac",
                resolvePathByName("primary:Music/Billboard Top 100/02 - STELLA LEFTY - Boston.flac", pathsByFileName)
        )
    }

    @Test
    fun `an ambiguous file name resolves to null instead of guessing`() {
        assertNull(resolvePathByName("primary:Music/Somewhere Else/02 - STELLA LEFTY - Boston.flac", pathsByFileName))
    }

    @Test
    fun `file names are matched case insensitively`() {
        assertEquals(
                "/storage/emulated/0/Music/UK Top 40/04 - STELLA LEFTY - Boston.flac",
                resolvePathByName("primary:Music/UK Top 40/04 - stella lefty - boston.FLAC", pathsByFileName)
        )
    }

    @Test
    fun `a file name outside the map resolves to null`() {
        assertNull(resolvePathByName("primary:Music/UK Top 40/99 - missing.flac", pathsByFileName))
    }

    @Test
    fun `a blank scanned name resolves to null`() {
        assertNull(resolvePathByName(null, pathsByFileName))
        assertNull(resolvePathByName("", pathsByFileName))
    }
}
