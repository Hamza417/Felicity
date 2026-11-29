package app.simple.felicity.repository.sort

import android.icu.text.CollationKey
import app.simple.felicity.preferences.UserInterfacePreferences
import app.simple.felicity.shared.utils.AlphabetIndex

/**
 * Locale aware ordering shared by the panels that sort by a name, so the list and the alphabet
 * index bar always agree on where a letter starts.
 *
 * @author Hamza417
 */
object AlphabetSort {

    /** True when the alphabet index bar is selected and the platform can collate names. */
    fun isEnabled(): Boolean {
        return UserInterfacePreferences.getSongListScrollStyle() ==
                UserInterfacePreferences.SONG_LIST_SCROLL_STYLE_ALPHABET_INDEX &&
                AlphabetIndex.isAvailable()
    }
}

/** Orders by the locale's initial letter buckets, then collates inside each bucket. */
fun <T> List<T>.sortedByInitialLetter(ascending: Boolean, name: (T) -> String?): List<T> {
    val index = AlphabetIndex.immutable()
    val collator = AlphabetIndex.collator()
    val sorted = map { item ->
        val value = name(item) ?: ""
        Triple(item, index.getBucketIndex(value), collator.getCollationKey(value))
    }.sortedWith(compareBy<Triple<T, Int, CollationKey>> { it.second }
            .thenComparator { first, second -> first.third.compareTo(second.third) })
            .map { it.first }

    return if (ascending) sorted else sorted.reversed()
}
