package app.simple.felicity.shared.utils

import android.icu.text.MeasureFormat
import android.icu.text.RelativeDateTimeFormatter
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import java.util.Locale
import java.util.concurrent.TimeUnit

object TimeUtils {

    /**
     * Converts a duration in milliseconds to a human-readable string.
     *
     * Trims out the seconds part of the time and formats only till the minutes.
     *
     * @return A human-readable string representation of the duration.
     */
    fun Long.toLocalizedDurationString(
            locale: Locale = Locale.getDefault(),
            width: MeasureFormat.FormatWidth = MeasureFormat.FormatWidth.SHORT
    ): String {
        var millis = coerceAtLeast(0L)

        val days = TimeUnit.MILLISECONDS.toDays(millis)
        millis -= TimeUnit.DAYS.toMillis(days)
        val hours = TimeUnit.MILLISECONDS.toHours(millis)
        millis -= TimeUnit.HOURS.toMillis(hours)
        val minutes = TimeUnit.MILLISECONDS.toMinutes(millis)

        val measures = buildList {
            if (days > 0) add(Measure(days, MeasureUnit.DAY))
            if (hours > 0) add(Measure(hours, MeasureUnit.HOUR))
            if (minutes > 0 || isEmpty()) add(Measure(minutes, MeasureUnit.MINUTE))
        }.toTypedArray()

        return MeasureFormat.getInstance(locale, width).formatMeasures(*measures)
    }

    fun Long.toDynamicTimeString(): String {
        var millis = this
        val days = TimeUnit.MILLISECONDS.toDays(millis)
        millis -= TimeUnit.DAYS.toMillis(days)
        val hours = TimeUnit.MILLISECONDS.toHours(millis)
        millis -= TimeUnit.HOURS.toMillis(hours)
        val minutes = TimeUnit.MILLISECONDS.toMinutes(millis)
        millis -= TimeUnit.MINUTES.toMillis(minutes)
        val seconds = TimeUnit.MILLISECONDS.toSeconds(millis)

        val parts = mutableListOf<String>()
        if (days > 0) parts.add(days.toString())
        if (hours > 0 || parts.isNotEmpty()) parts.add(hours.toString().padStart(2, '0'))
        if (minutes > 0 || parts.isNotEmpty()) parts.add(minutes.toString().padStart(2, '0'))
        parts.add(seconds.toString().padStart(2, '0'))

        return parts.joinToString(":")
    }

    fun getLocalizedRelativeTime(timeInMillis: Long, targetLocale: Locale): String {
        val now = System.currentTimeMillis()
        val diffMillis = now - timeInMillis

        val formatter = RelativeDateTimeFormatter.getInstance(targetLocale)

        val diffSeconds = diffMillis / 1000
        val diffMinutes = diffSeconds / 60
        val diffHours = diffMinutes / 60
        val diffDays = diffHours / 24

        return when {
            diffDays > 0 -> {
                formatter.format(
                        /* quantity = */ diffDays.toDouble(),
                        /* direction = */ RelativeDateTimeFormatter.Direction.LAST,
                        /* unit = */ RelativeDateTimeFormatter.RelativeUnit.DAYS)
            }
            diffHours > 0 -> {
                formatter.format(
                        /* quantity = */ diffHours.toDouble(),
                        /* direction = */ RelativeDateTimeFormatter.Direction.LAST,
                        /* unit = */ RelativeDateTimeFormatter.RelativeUnit.HOURS)
            }
            diffMinutes > 0 -> {
                formatter.format(
                        /* quantity = */ diffMinutes.toDouble(),
                        /* direction = */ RelativeDateTimeFormatter.Direction.LAST,
                        /* unit = */ RelativeDateTimeFormatter.RelativeUnit.MINUTES)
            }
            else -> {
                formatter.format(
                        /* quantity = */ diffSeconds.toDouble(),
                        /* direction = */ RelativeDateTimeFormatter.Direction.LAST,
                        /* unit = */ RelativeDateTimeFormatter.RelativeUnit.SECONDS)
            }
        }
    }

    fun Long.toHighlightedTimeString(color: Int): SpannableString {
        var millis = this
        val days = TimeUnit.MILLISECONDS.toDays(millis)
        millis -= TimeUnit.DAYS.toMillis(days)
        val hours = TimeUnit.MILLISECONDS.toHours(millis)
        millis -= TimeUnit.HOURS.toMillis(hours)
        val minutes = TimeUnit.MILLISECONDS.toMinutes(millis)
        millis -= TimeUnit.MINUTES.toMillis(minutes)
        val seconds = TimeUnit.MILLISECONDS.toSeconds(millis)

        val timeString = "%02d:%02d:%02d:%02d".format(days, hours, minutes, seconds)
        val spannable = SpannableString(timeString)

        var start = 0
        val units = listOf(days, hours, minutes, seconds)
        for ((i, value) in units.withIndex()) {
            val end = start + 2
            if (value > 0) {
                spannable.setSpan(ForegroundColorSpan(color), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            start = end + 1 // Skip colon
        }
        return spannable
    }
}