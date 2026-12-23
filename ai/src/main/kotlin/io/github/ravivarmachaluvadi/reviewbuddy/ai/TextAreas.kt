package io.github.ravivarmachaluvadi.reviewbuddy.ai

import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil

internal fun codeArea(text: String) = JBTextArea(text).apply {
    isEditable = false
    // With a fallback: models like signs the editor's font doesn't have, and those would be boxes
    font = EditorColorsManager.getInstance().globalScheme.let { UIUtil.getFontWithFallback(JBUI.Fonts.create(it.editorFontName, it.editorFontSize)) }
    margin = JBUI.insets(8)
    caretPosition = 0 // start at the top
}

/** A text area, not a label: a long list of methods wraps, and can be selected. */
internal fun labelArea() = JBTextArea().apply {
    isEditable = false
    isOpaque = false
    lineWrap = true
    wrapStyleWord = true
    font = JBUI.Fonts.label()
}
