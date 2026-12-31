package app.simple.felicity.core.utils

import app.simple.felicity.core.utils.StringUtils.normalizeForSearch
import org.junit.Assert.assertEquals
import org.junit.Test

class StringUtilsTest {

    @Test
    fun `normalizeForSearch strips diacritics transliterates special letters and lowercases`() {
        assertEquals("cafe naive resume", "Café Naïve Résumé".normalizeForSearch())
        assertEquals("o ae ss l d", "Ø Æ ß Ł Đ".normalizeForSearch())
        assertEquals("rock 2024", "ROCK 2024".normalizeForSearch())
        assertEquals("", "".normalizeForSearch())
    }
}
