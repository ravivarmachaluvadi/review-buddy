package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.util.text.StringUtil
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import java.util.Locale
import javax.swing.JLabel
import kotlin.math.max

/** A tooltip's text goes on in the next line here, so that it is read like a paragraph. */
private const val WIDTH = 600

/** Swing draws a `px` of HTML as so many of its own. */
private const val PX = 1.3

/** So many characters are about 500 pixels high. Nobody can scroll a tooltip, and one higher than the window is cut off. */
private const val MOST = 2_400

/** What a line takes of [MOST] at least. */
private const val LINE = 80

/**
 * [text] as a tooltip that shows it as it is written. IntelliJ draws every tooltip as HTML, also one without `<html>`: a
 * `List<String>` in it would lose its `<String>`, and an `<img>` in a name, a note or a hint would fetch a picture from
 * wherever the branch's author wants. So every tooltip that holds a text of the branch goes through here.
 */
internal fun plainTooltip(text: String?): String? =
    if (text == null || text.none { it in "<>&" } && !isWide(text)) text else plainTooltip(listOf(text))

/** [lines] below each other, in the same way; of very much text the rest is counted. */
internal fun plainTooltip(lines: List<String>): String {
    val shown = ArrayList<String>()
    var room = MOST
    for ((i, line) in lines.withIndex()) {
        if (room <= 0) {
            shown += "… and ${count(lines.size - i)} more"
            break
        }
        val part = line.take(room).dropLastWhile(Char::isHighSurrogate)
        shown += if (part.length == line.length) line else "$part… and ${count(line.length - part.length)} more characters"
        room -= max(line.length, LINE)
    }
    return tooltipHtml(shown, StringUtil::escapeXmlEntities)
}

/**
 * [lines], each made HTML by [html]. IntelliJ makes the tooltip of a long line as wide as the window and one line high, so what doesn't fit
 * in it is lost (phase 7r); in a box of its own width every line goes on below.
 */
internal fun tooltipHtml(lines: List<String>, html: (String) -> String): String {
    val text = lines.joinToString("<br>", transform = html)
    return if (lines.none(::isWide)) "<html>$text</html>" else "<html><div style=\"width: ${(JBUI.scale(WIDTH) / PX).toInt()}px; overflow-wrap: anywhere\">$text</div></html>"
}

private fun isWide(text: String): Boolean = JBFont.label().let { font -> JLabel().getFontMetrics(font).stringWidth(text) > JBUI.scale(WIDTH) }

private fun count(number: Int): String = String.format(Locale.US, "%,d", number)
