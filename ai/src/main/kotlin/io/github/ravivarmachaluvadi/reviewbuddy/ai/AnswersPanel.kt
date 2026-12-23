package io.github.ravivarmachaluvadi.reviewbuddy.ai

import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.JBSplitter
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.text.DateFormatUtil
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.datatransfer.StringSelection
import javax.swing.DefaultListModel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.ListSelectionModel

/** The answers kept, the newest first, and the one picked: as plain text, like in the preview. */
class AnswersPanel(private val store: AnswerStore) : JPanel(BorderLayout()) {

    private val entries = DefaultListModel<AnswerStore.Entry>()

    internal val list = JBList(entries).apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        emptyText.setText("No answers yet.").appendLine("The last ${AnswerStore.MOST} finished are kept.")
        cellRenderer = object : ColoredListCellRenderer<AnswerStore.Entry>() {
            override fun customizeCellRenderer(list: JList<out AnswerStore.Entry>, value: AnswerStore.Entry?, index: Int, selected: Boolean, hasFocus: Boolean) {
                val answer = value?.answer ?: return
                append(answer.flow)
                append("  ${answer.project} · ${DateFormatUtil.formatDateTime(answer.time)}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            }
        }
        addListSelectionListener { showPicked() }
    }
    private val aboutArea = labelArea()
    private val textArea = codeArea("").apply {
        lineWrap = true
        wrapStyleWord = true
    }

    /** Called when another answer is shown, or none. */
    var onChange: () -> Unit = {}

    val picked: AnswerStore.Entry? get() = list.selectedValue
    val isEmpty: Boolean get() = entries.isEmpty
    val shownText: String get() = textArea.text
    val about: String get() = aboutArea.text

    init {
        add(JBSplitter(false, 0.35f).apply {
            firstComponent = JBScrollPane(list)
            secondComponent = JPanel(BorderLayout(0, JBUI.scale(4))).apply {
                add(aboutArea, BorderLayout.NORTH)
                add(JBScrollPane(textArea), BorderLayout.CENTER)
            }
        })
        preferredSize = JBUI.size(900, 560)
    }

    fun show(found: List<AnswerStore.Entry>) {
        entries.clear()
        entries.addAll(found)
        list.selectedIndex = if (found.isEmpty()) -1 else 0
        showPicked()
    }

    private fun showPicked() {
        val answer = picked?.answer
        aboutArea.text = answer?.let {
            "${it.flow} · ${it.project}, branch ${it.branch}\n${DateFormatUtil.formatDateTime(it.time)}, answered by ${it.model}${if (it.cutOff) " · cut off: the model reached its length limit" else ""}"
        }.orEmpty()
        textArea.text = answer?.text.orEmpty()
        textArea.caretPosition = 0
        onChange()
    }

    fun copy() = CopyPasteManager.getInstance().setContents(StringSelection(shownText))

    /** The one picked; the next one is shown. */
    fun delete() {
        val entry = picked ?: return
        val index = list.selectedIndex
        store.delete(entry)
        entries.removeElementAt(index)
        list.selectedIndex = minOf(index, entries.size - 1)
        showPicked()
    }

    fun deleteAll() {
        store.deleteAll()
        entries.clear()
        showPicked()
    }
}
