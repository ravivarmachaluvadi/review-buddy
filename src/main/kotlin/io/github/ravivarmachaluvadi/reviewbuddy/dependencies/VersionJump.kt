package io.github.ravivarmachaluvadi.reviewbuddy.dependencies

/**
 * How big a version change is, from the two texts: the first number that differs is the major, the minor or a patch number.
 * A suffix (`-jre`, `.RELEASE`, `-M24`) isn't compared, only said when it is all that differs.
 */
object VersionJump {

    private val startsWithNumbers = Regex("""v?(\d+(?:[.\-_]\d+)*)(.*)""", RegexOption.DOT_MATCHES_ALL)

    /** More digits than a version number (or a year) has: the library uses dates, `20231013`, and a jump says nothing. */
    private const val LONGEST_NUMBER = 5

    /** "major", "minor" or "patch", with ", older than before" for a step back; null when there are no numbers to compare. */
    fun label(old: String, new: String): String? {
        val before = numbers(old) ?: return null
        val after = numbers(new) ?: return null
        val size = maxOf(before.size, after.size)
        val differs = (0 until size).firstOrNull { before.at(it) != after.at(it) } ?: return "same numbers, other suffix"
        val step = when (differs) {
            0 -> "major"
            1 -> "minor"
            else -> "patch"
        }
        return if (after.at(differs) < before.at(differs)) "$step, older than before" else step
    }

    private fun List<Long>.at(index: Int): Long = getOrElse(index) { 0 }

    private fun numbers(version: String): List<Long>? {
        val texts = startsWithNumbers.matchEntire(version.trim())?.groupValues?.get(1)?.split('.', '-', '_') ?: return null
        if (texts.first().length > LONGEST_NUMBER) return null
        return texts.map { it.toLongOrNull() ?: return null }
    }
}
