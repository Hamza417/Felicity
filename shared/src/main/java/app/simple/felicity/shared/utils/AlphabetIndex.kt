package app.simple.felicity.shared.utils

import android.icu.text.AlphabeticIndex
import android.icu.text.RuleBasedCollator
import android.icu.util.ULocale
import java.util.Locale

/**
 * Locale-aware alphabet buckets for the song list index bar.
 *
 * The bucket labels, their order and the collation all come from the platform ICU
 * [AlphabeticIndex], so Russian gets А–Я, Persian gets its own alphabet, Chinese gets
 * pinyin-backed A–Z and Latin keeps A–Z. Hand-maintained alphabet tables are avoided.
 *
 * [labels] / [AlphabeticIndex] are not thread safe: call them from the thread that wires
 * the list. [bucketOf] and [immutable] are thread safe.
 *
 * @author Hamza417
 */
object AlphabetIndex {

    /** Keeps the vertical bar readable; ICU drops every nth label when exceeded. */

    @Volatile private var cachedTag: String? = null
    @Volatile private var cachedIndex: AlphabeticIndex<Unit>? = null
    @Volatile private var cachedImmutable: AlphabeticIndex.ImmutableIndex<Unit>? = null
    @Volatile private var cachedCollator: RuleBasedCollator? = null

    private fun indexFor(locale: Locale): AlphabeticIndex<Unit> {
        val tag = locale.toLanguageTag()
        cachedIndex?.let { if (cachedTag == tag) return it }
        synchronized(this) {
            cachedIndex?.let { if (cachedTag == tag) return it }
            val built = AlphabeticIndex<Unit>(ULocale.forLocale(locale))
                    // Mixed libraries: English titles get their own A–Z buckets instead of inflow.
                    .addLabels(Locale.ENGLISH)
                    // "0" for everything before the first letter, "#" for everything after the last.
                    .setUnderflowLabel("0")
                    .setOverflowLabel("#")
            cachedImmutable = built.buildImmutableIndex()
            // Cloned by ICU on every getCollator() call; a sort only ever needs one clone.
            cachedCollator = built.collator
            cachedTag = tag
            cachedIndex = built
            return built
        }
    }

    fun immutable(locale: Locale = Locale.getDefault()): AlphabeticIndex.ImmutableIndex<Unit> {
        indexFor(locale)
        return requireNotNull(cachedImmutable)
    }

    /** Labels in display order; length varies by language (28–36, including 0 and #). */
    fun labels(locale: Locale = Locale.getDefault()): List<String> {
        return indexFor(locale).bucketLabels
    }

    /** Bucket index for a display name; empty or null collapses into the underflow bucket. */
    fun bucketOf(name: String?, locale: Locale = Locale.getDefault()): Int {
        val text = name?.trim().orEmpty()
        if (text.isEmpty()) return 0
        return runCatching { immutable(locale).getBucketIndex(text) }.getOrDefault(0)
    }

    /** The exact collator backing the buckets; use it for the secondary sort key. */
    fun collator(locale: Locale = Locale.getDefault()): RuleBasedCollator {
        indexFor(locale)
        return requireNotNull(cachedCollator)
    }

    /** False when the platform lacks ICU index data (rare trimmed ROMs) — callers must fall back. */
    fun isAvailable(locale: Locale = Locale.getDefault()): Boolean {
        return runCatching { labels(locale).size >= 2 }.getOrDefault(false)
    }
}
