package app.simple.felicity.core.utils

import java.text.Normalizer

object StringUtils {

    private val COMBINING_MARKS_REGEX = Regex("\\p{Mn}+")

    fun String?.ifNullOrBlank(default: String): String {
        return if (this.isNullOrBlank()) default else this
    }

    fun StringBuilder.appendInfo(string: String?) {
        if (isNullOrEmpty()) {
            append(string)
        } else {
            append(" • $string")
        }
    }

    fun sanitizeString(input: String): String {
        val utf8Bytes = input.toByteArray(Charsets.UTF_8)
        val sanitizedString = String(utf8Bytes, Charsets.UTF_8)
        return sanitizedString
    }

    /**
     * Normalizes a string for search by decomposing to Unicode NFD, stripping combining marks,
     * converting to lowercase, and replacing common characters that have no NFD decomposition.
     */
    fun String.normalizeForSearch(): String {
        return Normalizer.normalize(this, Normalizer.Form.NFD)
            .replace(COMBINING_MARKS_REGEX, "")
            .lowercase()
            .replace("ø", "o")
            .replace("æ", "ae")
            .replace("ß", "ss")
            .replace("ł", "l")
            .replace("đ", "d")
    }
}