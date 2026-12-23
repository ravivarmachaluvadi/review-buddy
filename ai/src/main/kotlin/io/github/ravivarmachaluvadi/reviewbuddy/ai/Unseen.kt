package io.github.ravivarmachaluvadi.reviewbuddy.ai

/**
 * Characters that are in a text but that nobody sees: control characters, text that runs backwards, zero width, the "tag"
 * letters, and signs that count as letters or accents but are drawn as nothing. A message can be hidden in them.
 */
internal object Unseen {

    private val TYPES = setOf(Character.CONTROL, Character.FORMAT, Character.SURROGATE, Character.PRIVATE_USE, Character.UNASSIGNED)

    /** Variation selectors (two blocks), and fillers and joiners of single scripts. */
    private val DRAWN_AS_NOTHING = listOf(0xFE00..0xFE0F, 0xE0100..0xE01EF, 0x034F..0x034F, 0x115F..0x1160, 0x17B4..0x17B5, 0x180B..0x180F, 0x3164..0x3164, 0xFFA0..0xFFA0)

    /** In ordinary code: tab and line ends; and what makes an emoji a coloured or a joined one. */
    private val USUAL = setOf(0x09, 0x0A, 0x0D, 0xFE0F, 0x200D)

    fun isUnseen(point: Int): Boolean = Character.getType(point).toByte() in TYPES || DRAWN_AS_NOTHING.any { point in it }

    /** The 0-based line of each one in [text] that ordinary code doesn't have. */
    fun lines(text: String): List<Int> {
        var line = 0
        val found = ArrayList<Int>()
        for (point in text.codePoints()) if (point == '\n'.code) line++ else if (point !in USUAL && isUnseen(point)) found += line
        return found
    }
}
