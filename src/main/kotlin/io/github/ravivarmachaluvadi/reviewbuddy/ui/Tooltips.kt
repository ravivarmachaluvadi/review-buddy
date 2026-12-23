package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.util.text.StringUtil

/**
 * [text] as a tooltip that shows it as it is written. IntelliJ draws every tooltip as HTML, also one without `<html>`: a
 * `List<String>` in it would lose its `<String>`, and an `<img>` in a name, a note or a hint would fetch a picture from
 * wherever the branch's author wants. So every tooltip that holds a text of the branch goes through here.
 */
internal fun plainTooltip(text: String?): String? =
    if (text == null || text.none { it in "<>&" }) text else "<html>${StringUtil.escapeXmlEntities(text)}</html>"
