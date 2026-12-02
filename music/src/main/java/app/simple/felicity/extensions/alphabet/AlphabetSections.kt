package app.simple.felicity.extensions.alphabet

import app.simple.felicity.constants.CommonPreferencesConstants
import app.simple.felicity.preferences.UserInterfacePreferences
import app.simple.felicity.repository.models.Audio
import app.simple.felicity.shared.utils.AlphabetIndex

/**
 * Maps a sorted song list onto the cells of [app.simple.felicity.decorations.fastscroll.AlphabetIndexBar].
 *
 * The bucket of every title comes from [AlphabetIndex], which follows the current app language,
 * so this object never looks at characters itself.
 *
 * @author Hamza417
 */
object AlphabetSections {

    /** One cell of the bar. [position] is the adapter position of the bucket's first item, -1 when empty. */
    data class Section(val label: String, val position: Int)

    /**
     * Builds the bar cells for the songs panel.
     *
     * @return `null` when this sort/style combination must not show the bar, so the caller keeps
     * the percentage slider instead.
     */
    fun forSongs(songs: List<Audio>,
                 sort: Int,
                 style: Int
    ): List<Section>? {
        if (sort != CommonPreferencesConstants.BY_TITLE) return null
        return forNames(songs.map { it.title ?: it.name }, style)
    }

    /**
     * Builds the bar cells for any panel that is already ordered by name, for example albums or
     * genres. The caller decides whether its current sort produces names; this only deals with
     * the buckets.
     */
    fun forNames(names: List<String?>, style: Int): List<Section>? {
        if (style != UserInterfacePreferences.SONG_LIST_SCROLL_STYLE_ALPHABET_INDEX) return null
        if (!AlphabetIndex.isAvailable()) return null // trimmed ROM: fall back to the slider

        val labels = AlphabetIndex.labels() // length varies with the language
        if (labels.size < 2) return null

        val firstPosition = IntArray(labels.size) { -1 }
        names.forEachIndexed { position, name ->
            val bucket = AlphabetIndex.bucketOf(name)
            if (bucket in firstPosition.indices && firstPosition[bucket] < 0) {
                firstPosition[bucket] = position
            }
        }

        // Buckets without songs are dropped on purpose. Multi-script locales have one label set
        // per script (Russian gets every Cyrillic letter plus the full Latin alphabet), so
        // keeping the empty ones would fill most of the bar with cells that look disabled and
        // do not jump anywhere.
        val sections = labels.mapIndexedNotNull { bucket, label ->
            val position = firstPosition[bucket]
            if (position < 0) {
                null
            } else {
                Section(label, position)
            }
        }
        if (sections.size < 2) return null

        // Descending order walks the list backwards, so the bar has to mirror it: without this
        // the cells would run A..Z while the rows run Z..A and every tap would jump the wrong way.
        return if (sections.first().position > sections.last().position) {
            sections.reversed()
        } else {
            sections
        }
    }
}
