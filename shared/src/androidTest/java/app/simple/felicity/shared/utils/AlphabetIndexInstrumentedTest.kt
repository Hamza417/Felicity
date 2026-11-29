package app.simple.felicity.shared.utils

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

/**
 * Instrumented checks for [AlphabetIndex].
 *
 * [android.icu.text.AlphabeticIndex] only exists on a device and its data is what decides the
 * bucket labels, so the language matrix can only be asserted here. Every case sets the default
 * locale first, because the index follows the app language (and the cache drops on a tag change).
 *
 * The bar itself never hard-codes letters: these tests are the proof that the letters come from
 * the platform, not from Felicity.
 *
 * @author Hamza417
 */
@RunWith(AndroidJUnit4::class)
class AlphabetIndexInstrumentedTest {

    @Test
    fun defaultLocaleGroupsLatinTitlesAndDigits() {
        withLocale(Locale.ENGLISH) {
            val labels = AlphabetIndex.labels()
            assertTrue("English labels must contain A", labels.contains("A"))
            assertTrue("Underflow bucket must be labelled 0", labels.contains("0"))
            assertEquals("Overflow bucket must be labelled #", "#", labels.last())

            val underflow = labels.indexOf("0")
            assertEquals("Digits must fall into the underflow bucket", underflow, AlphabetIndex.bucketOf("123"))
            assertEquals("Fullwidth digits are digits too", underflow, AlphabetIndex.bucketOf("１００"))
            assertNotEquals("Letters must not land in the underflow bucket", underflow, AlphabetIndex.bucketOf("Adele"))
        }
    }

    @Test
    fun diacriticsFollowTheLocale() {
        // German, French and Italian fold the accented form into the base letter.
        withLocale(Locale.GERMAN) {
            assertEquals(AlphabetIndex.bucketOf("Arzte"), AlphabetIndex.bucketOf("Ärzte"))
        }
        withLocale(Locale.FRENCH) {
            assertEquals(AlphabetIndex.bucketOf("Edith"), AlphabetIndex.bucketOf("Édith"))
        }
        withLocale(Locale.ITALIAN) {
            assertEquals(AlphabetIndex.bucketOf("Anima"), AlphabetIndex.bucketOf("Ànima"))
        }
        // Spanish and Polish sort Ñ and Ł as letters of their own, so ICU gives each a bucket.
        withLocale(Locale.forLanguageTag("es")) {
            assertEquals("Ñ", AlphabetIndex.labels()[AlphabetIndex.bucketOf("Ñandú")])
        }
        withLocale(Locale.forLanguageTag("pl")) {
            assertEquals("Ł", AlphabetIndex.labels()[AlphabetIndex.bucketOf("Łzy")])
        }
    }

    @Test
    fun turkishKeepsItsOwnLetters() {
        withLocale(Locale.forLanguageTag("tr")) {
            val labels = AlphabetIndex.labels()
            assertTrue("Turkish labels must contain Ç", labels.contains("Ç"))
            assertTrue("Turkish labels must contain Ş", labels.contains("Ş"))
            // ı and I differ only by case, so they must share a bucket.
            assertEquals(AlphabetIndex.bucketOf("Irmak"), AlphabetIndex.bucketOf("ırmak"))
        }
    }

    @Test
    fun cyrillicLocalesUseCyrillicLabels() {
        withLocale(Locale.forLanguageTag("ru")) {
            val labels = AlphabetIndex.labels()
            assertTrue("Russian labels must contain П", labels.contains("П"))
            assertEquals("П", labels[AlphabetIndex.bucketOf("Привет")])
            // Ё is not an index character in Russian, so it shares the Е bucket.
            assertEquals(
                    "Ё must share the Е bucket",
                    AlphabetIndex.bucketOf("Елка"),
                    AlphabetIndex.bucketOf("Ёлка"))
        }
        withLocale(Locale.forLanguageTag("uk")) {
            val labels = AlphabetIndex.labels()
            assertTrue(
                    "Ukrainian labels must contain Ї or Ґ",
                    labels.contains("Ї") || labels.contains("Ґ")
            )
            assertEquals("Ї", labels[AlphabetIndex.bucketOf("Їжак")])
        }
    }

    @Test
    fun persianUsesPersianLabels() {
        withLocale(Locale.forLanguageTag("fa")) {
            val labels = AlphabetIndex.labels()
            val bucket = AlphabetIndex.bucketOf("سلام")
            val label = labels[bucket]
            assertTrue(
                    "A Persian title must not land in a Latin bucket, got $label",
                    label.isEmpty() || label[0].code !in 'A'.code..'Z'.code
            )
        }
    }

    @Test
    fun chineseIsGroupedByPinyin() {
        withLocale(Locale.SIMPLIFIED_CHINESE) {
            val labels = AlphabetIndex.labels()
            assertTrue("Chinese labels must expose A", labels.contains("A"))
            assertTrue("Chinese labels must expose Z", labels.contains("Z"))
            assertEquals("Z", labels[AlphabetIndex.bucketOf("周杰伦")])
            assertEquals("A", labels[AlphabetIndex.bucketOf("阿信")])
        }
    }

    /**
     * Guards the regression where a label budget trimmed the list and dropped Z from the bar.
     */
    @Test
    fun latinAlphabetsStayComplete() {
        listOf(Locale.ENGLISH, Locale.SIMPLIFIED_CHINESE).forEach { locale ->
            withLocale(locale) {
                val labels = AlphabetIndex.labels()
                ('A'..'Z').forEach { letter ->
                    assertTrue(
                            "$locale must expose $letter, got $labels",
                            labels.contains(letter.toString()))
                }
            }
        }
    }

    @Test
    fun mixedLibraryKeepsBothAlphabets() {
        withLocale(Locale.forLanguageTag("ru")) {
            val labels = AlphabetIndex.labels()
            val english = AlphabetIndex.bucketOf("Adele")
            val russian = AlphabetIndex.bucketOf("Привет")
            val englishLabel = labels[english]
            assertTrue(
                    "English titles must keep a Latin bucket, got $englishLabel",
                    englishLabel.isNotEmpty() && englishLabel[0] in 'A'..'Z'
            )
            assertEquals("П", labels[russian])
            assertNotEquals("Mixed libraries must not collapse into one bucket", english, russian)
        }
    }

    @Test
    fun switchingLocaleRebuildsTheIndex() {
        val englishLabels = withLocale(Locale.ENGLISH) { AlphabetIndex.labels() }
        val russianLabels = withLocale(Locale.forLanguageTag("ru")) { AlphabetIndex.labels() }

        assertTrue(englishLabels.contains("A"))
        assertTrue(russianLabels.contains("П"))
        assertTrue("The Latin and Cyrillic label sets must differ", englishLabels != russianLabels)

        withLocale(Locale.ENGLISH) {
            assertTrue("The cache must follow the locale tag", AlphabetIndex.isAvailable())
            assertEquals(englishLabels, AlphabetIndex.labels())
        }
    }

    private fun <T> withLocale(locale: Locale, block: () -> T): T {
        val original = Locale.getDefault()
        try {
            Locale.setDefault(locale)
            return block()
        } finally {
            Locale.setDefault(original)
        }
    }
}
