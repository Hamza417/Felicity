package app.simple.felicity.repository.utils

/**
 * Compares paths and file names the way a file manager does: every run of digits is
 * compared by its numeric value instead of character by character, so `02 - Song`
 * comes before `10 - Song` and `100 - Song` comes after `99 - Song` instead of
 * landing between `10 - Song` and `11 - Song`. Everything else is compared
 * case-insensitively.
 */
object NaturalOrder : Comparator<String> {

    override fun compare(first: String, second: String): Int {
        var left = 0
        var right = 0

        while (left < first.length && right < second.length) {
            val leftChar = first[left]
            val rightChar = second[right]

            if (leftChar.isDigit() && rightChar.isDigit()) {
                val leftStart = left
                val rightStart = right

                while (left < first.length && first[left].isDigit()) {
                    left++
                }

                while (right < second.length && second[right].isDigit()) {
                    right++
                }

                val result = compareNumbers(first.substring(leftStart, left), second.substring(rightStart, right))

                if (result != 0) {
                    return result
                }

                continue
            }

            val result = leftChar.lowercaseChar().compareTo(rightChar.lowercaseChar())

            if (result != 0) {
                return result
            }

            left++
            right++
        }

        // A shorter name sorts before the name it is a prefix of, e.g. "10" before "10 - Song".
        return (first.length - left) - (second.length - right)
    }

    /** Compares two digit runs by their value, ignoring leading zeros. */
    private fun compareNumbers(first: String, second: String): Int {
        val firstValue = first.trimStart('0')
        val secondValue = second.trimStart('0')

        if (firstValue.length != secondValue.length) {
            return firstValue.length - secondValue.length
        }

        return firstValue.compareTo(secondValue)
    }
}
