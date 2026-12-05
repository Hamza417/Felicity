package app.simple.felicity.repository.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NaturalOrderTest {

    @Test
    fun `numbered file names sort by value`() {
        val names = listOf(
                "100 - Tucker Wetmore - Sunburn.flac",
                "10 - Ella Langley - Be Her.flac",
                "11 - Bruno Mars - Risk It All.flac",
                "09 - Olivia Dean - Man I Need.flac",
                "02 - Ella Langley - Boston.flac"
        )

        assertEquals(
                listOf(
                        "02 - Ella Langley - Boston.flac",
                        "09 - Olivia Dean - Man I Need.flac",
                        "10 - Ella Langley - Be Her.flac",
                        "11 - Bruno Mars - Risk It All.flac",
                        "100 - Tucker Wetmore - Sunburn.flac"
                ),
                names.sortedWith(compareBy(NaturalOrder) { it })
        )
    }

    @Test
    fun `whole paths sort by value inside the same folder`() {
        val folder = "/storage/emulated/0/Music/Billboard (2026)"
        val paths = listOf(
                "$folder/100 - Tucker Wetmore - Sunburn.flac",
                "$folder/10 - Ella Langley - Be Her.flac",
                "$folder/11 - Bruno Mars - Risk It All.flac"
        )

        assertEquals(
                listOf(
                        "$folder/10 - Ella Langley - Be Her.flac",
                        "$folder/11 - Bruno Mars - Risk It All.flac",
                        "$folder/100 - Tucker Wetmore - Sunburn.flac"
                ),
                paths.sortedWith(compareBy(NaturalOrder) { it })
        )
    }

    @Test
    fun `reversed order puts the highest number first`() {
        val names = listOf("10 - Be Her.flac", "100 - Sunburn.flac", "11 - Risk It All.flac")

        assertEquals(
                listOf("100 - Sunburn.flac", "11 - Risk It All.flac", "10 - Be Her.flac"),
                names.sortedWith(compareByDescending(NaturalOrder) { it })
        )
    }

    @Test
    fun `leading zeros do not change the value`() {
        assertEquals(0, NaturalOrder.compare("02 - Song.flac", "2 - Song.flac"))
        assertEquals(0, NaturalOrder.compare("002 - Song.flac", "2 - Song.flac"))
        assertTrue(NaturalOrder.compare("09 - Song.flac", "10 - Song.flac") < 0)
    }

    @Test
    fun `a shorter name sorts before the name it is a prefix of`() {
        assertTrue(NaturalOrder.compare("10", "10 - Song.flac") < 0)
        assertTrue(NaturalOrder.compare("Song", "Song.flac") < 0)
    }

    @Test
    fun `comparison ignores case`() {
        assertEquals(0, NaturalOrder.compare("apple.mp3", "APPLE.mp3"))
        assertTrue(NaturalOrder.compare("apple.mp3", "banana.mp3") < 0)
    }

    @Test
    fun `numbers come before letters`() {
        assertTrue(NaturalOrder.compare("2 - Song.flac", "A - Song.flac") < 0)
    }
}
