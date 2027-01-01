package app.simple.felicity.repository.sort

import androidx.appcompat.widget.AppCompatTextView
import app.simple.felicity.constants.CommonPreferencesConstants
import app.simple.felicity.preferences.SearchPreferences
import app.simple.felicity.repository.models.Audio
import app.simple.felicity.shared.R

object SearchSort {

    fun songComparator(
            songSort: Int = SearchPreferences.getSongSort(),
            sortingStyle: Int = SearchPreferences.getSortingStyle()
    ): Comparator<Audio>? {
        val descending = when (sortingStyle) {
            CommonPreferencesConstants.ASCENDING -> false
            CommonPreferencesConstants.DESCENDING -> true
            else -> return null
        }

        return when (songSort) {
            CommonPreferencesConstants.BY_TITLE -> stringComparator(descending) { it.title }
            CommonPreferencesConstants.BY_ARTIST -> stringComparator(descending) { it.artist }
            CommonPreferencesConstants.BY_ALBUM -> stringComparator(descending) { it.album }
            CommonPreferencesConstants.BY_PATH -> stringComparator(descending) { it.uri }
            CommonPreferencesConstants.BY_COMPOSER -> stringComparator(descending) { it.composer }
            CommonPreferencesConstants.BY_DATE_ADDED -> comparableComparator(descending) { it.dateAdded }
            CommonPreferencesConstants.BY_DATE_MODIFIED -> comparableComparator(descending) { it.dateModified }
            CommonPreferencesConstants.BY_DURATION -> comparableComparator(descending) { it.duration }
            CommonPreferencesConstants.BY_YEAR -> comparableComparator(descending) { it.year }
            CommonPreferencesConstants.BY_TRACK_NUMBER -> comparableComparator(descending) { it.trackNumber }
            else -> null
        }
    }

    fun List<Audio>.searchSorted(): List<Audio> {
        val comparator = songComparator() ?: return this
        return sortedWith(comparator)
    }

    private inline fun stringComparator(
            descending: Boolean,
            crossinline selector: (Audio) -> String?
    ): Comparator<Audio> {
        return if (descending) {
            compareByDescending(nullsFirst(String.CASE_INSENSITIVE_ORDER)) { selector(it) }
        } else {
            compareBy(nullsFirst(String.CASE_INSENSITIVE_ORDER)) { selector(it) }
        }
    }

    private inline fun <T : Comparable<T>> comparableComparator(
            descending: Boolean,
            crossinline selector: (Audio) -> T?
    ): Comparator<Audio> {
        return if (descending) {
            compareByDescending { selector(it) }
        } else {
            compareBy { selector(it) }
        }
    }

    fun AppCompatTextView.setSearchSort() {
        text = when (SearchPreferences.getSongSort()) {
            CommonPreferencesConstants.BY_TITLE -> context.getString(R.string.title)
            CommonPreferencesConstants.BY_ARTIST -> context.getString(R.string.artist)
            CommonPreferencesConstants.BY_ALBUM -> context.getString(R.string.album)
            CommonPreferencesConstants.BY_PATH -> context.getString(R.string.path)
            CommonPreferencesConstants.BY_DATE_ADDED -> context.getString(R.string.date_added)
            CommonPreferencesConstants.BY_DATE_MODIFIED -> context.getString(R.string.date_modified)
            CommonPreferencesConstants.BY_DURATION -> context.getString(R.string.duration)
            CommonPreferencesConstants.BY_YEAR -> context.getString(R.string.year)
            CommonPreferencesConstants.BY_TRACK_NUMBER -> context.getString(R.string.track_number)
            CommonPreferencesConstants.BY_COMPOSER -> context.getString(R.string.composer)
            else -> context.getString(R.string.unknown)
        }
    }

    fun AppCompatTextView.setSearchOrder() {
        text = when (SearchPreferences.getSortingStyle()) {
            CommonPreferencesConstants.ASCENDING -> context.getString(R.string.normal)
            CommonPreferencesConstants.DESCENDING -> context.getString(R.string.reversed)
            else -> context.getString(R.string.unknown)
        }
    }
}

