package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.project.Project
import com.intellij.ui.JBColor
import com.intellij.ui.ScrollPaneFactory
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import org.jetbrains.annotations.TestOnly
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Rectangle
import java.awt.event.FocusEvent
import java.awt.event.FocusListener
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.accessibility.AccessibleAction
import javax.accessibility.AccessibleContext
import javax.accessibility.AccessibleRole
import javax.accessibility.AccessibleState
import javax.accessibility.AccessibleStateSet
import javax.swing.AbstractAction
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.KeyStroke
import javax.swing.Scrollable
import javax.swing.SwingUtilities
import kotlin.math.max
import kotlin.math.min

/** Which of the Overview's sections are open, remembered per project in `.idea/workspace.xml`, so never in git. Both start open. */
internal enum class OverviewSections(private val key: String) {
    SUMMARY("reviewbuddy.overview.summary.open"),
    FILES("reviewbuddy.overview.files.open");

    fun isOpen(project: Project): Boolean = PropertiesComponent.getInstance(project).getBoolean(key, true)

    fun setOpen(project: Project, open: Boolean) = PropertiesComponent.getInstance(project).setValue(key, open, true)

    companion object {
        @TestOnly
        fun forget(project: Project) = entries.forEach { PropertiesComponent.getInstance(project).unsetValue(it.key) }
    }
}

/**
 * A section's title: an arrow, the [title], and while the section is closed the [detail] in grey. A click anywhere on it, Space or
 * Enter opens or closes the section; Right opens and Left closes, as in a tree. A screen reader hears a button that is
 * expanded or collapsed.
 */
internal class SectionTitle(val title: String, open: Boolean, private val toggled: (Boolean) -> Unit) : JPanel(null) {

    private val name = WrappedText(title, bold = true) { UIUtil.getLabelForeground() }
    private val grey = WrappedText { UIUtil.getContextHelpForeground() }

    /** What a closed section still says. */
    var detail: String = ""
        set(value) {
            field = value
            showDetail()
        }

    /** The detail as drawn now: nothing while the section is open, because its content says it. */
    val detailShown: String get() = grey.text

    var isOpen: Boolean = open
        set(value) {
            if (field == value) return
            field = value
            showDetail()
            accessibleContext?.firePropertyChange(
                AccessibleContext.ACCESSIBLE_STATE_PROPERTY, null, if (value) AccessibleState.EXPANDED else AccessibleState.COLLAPSED,
            )
            toggled(value)
        }

    init {
        isOpaque = false
        isFocusable = true
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        border = JBUI.Borders.empty(5, 8)
        add(name)
        add(grey)
        addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                requestFocusInWindow()
            }

            override fun mouseReleased(e: MouseEvent) {
                if (SwingUtilities.isLeftMouseButton(e) && contains(e.point)) isOpen = !isOpen
            }
        })
        addFocusListener(object : FocusListener {
            override fun focusGained(e: FocusEvent) = repaint()
            override fun focusLost(e: FocusEvent) = repaint()
        })
        onKey("SPACE") { isOpen = !isOpen }
        onKey("ENTER") { isOpen = !isOpen }
        onKey("LEFT") { isOpen = false }
        onKey("RIGHT") { isOpen = true }
    }

    private fun onKey(key: String, act: () -> Unit) {
        getInputMap(WHEN_FOCUSED).put(KeyStroke.getKeyStroke(key), key)
        actionMap.put(key, object : AbstractAction() {
            override fun actionPerformed(e: java.awt.event.ActionEvent) = act()
        })
    }

    private fun showDetail() {
        grey.text = if (isOpen) "" else detail
        revalidate()
        repaint()
    }

    private val arrow get() = if (isOpen) AllIcons.General.ArrowDown else AllIcons.General.ArrowRight
    private fun nameX() = insets.left + arrow.iconWidth + JBUI.scale(4)
    private fun greyX() = nameX() + name.preferredSize.width + JBUI.scale(10)

    fun preferredHeight(width: Int): Int =
        insets.top + insets.bottom + max(name.preferredSize.height, grey.preferredHeight(width - greyX() - insets.right))

    override fun getPreferredSize(): Dimension = Dimension(greyX() + insets.right, preferredHeight(if (width > 0) width else Int.MAX_VALUE))

    override fun doLayout() {
        val size = name.preferredSize
        name.setBounds(nameX(), insets.top, size.width, size.height)
        val room = max(0, width - greyX() - insets.right)
        grey.setBounds(greyX(), insets.top, room, grey.preferredHeight(room))
    }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        arrow.paintIcon(this, g, insets.left, insets.top + (name.preferredSize.height - arrow.iconHeight) / 2)
        if (isFocusOwner) {
            g.color = JBUI.CurrentTheme.Focus.focusColor()
            g.drawRect(1, 1, width - 3, height - 3)
        }
    }

    override fun getAccessibleContext(): AccessibleContext {
        if (accessibleContext == null) accessibleContext = Accessible()
        return accessibleContext
    }

    private inner class Accessible : AccessibleJPanel(), AccessibleAction {
        override fun getAccessibleRole(): AccessibleRole = AccessibleRole.PUSH_BUTTON
        override fun getAccessibleName(): String = if (detailShown.isEmpty()) title else "$title: $detailShown"
        override fun getAccessibleAction(): AccessibleAction = this
        override fun getAccessibleActionCount(): Int = 1
        override fun getAccessibleActionDescription(i: Int): String? = if (i == 0) (if (isOpen) "Close" else "Open") else null

        override fun doAccessibleAction(i: Int): Boolean {
            if (i != 0) return false
            isOpen = !isOpen
            return true
        }

        override fun getAccessibleStateSet(): AccessibleStateSet = super.getAccessibleStateSet().apply {
            add(AccessibleState.EXPANDABLE)
            add(if (isOpen) AccessibleState.EXPANDED else AccessibleState.COLLAPSED)
        }
    }
}

/** The summary's rows: the labels in a column of their own, the lines beside them, wrapped at the tool window's width. */
internal class SummaryRows : JPanel(null), Scrollable {

    private var cells: List<Pair<WrappedText, WrappedText>> = emptyList()

    /** The rows shown now. */
    var shown: List<SummaryRow> = emptyList()
        private set

    init {
        isOpaque = false
        isFocusable = true // the keyboard can scroll it, and a screen reader can read it
        border = JBUI.Borders.empty(0, 8, 8, 8)
    }

    fun show(rows: List<SummaryRow>) {
        shown = rows
        removeAll()
        cells = rows.map { row ->
            WrappedText(row.label) { UIUtil.getContextHelpForeground() } to WrappedText(row.lines.joinToString("\n")) { UIUtil.getLabelForeground() }
        }
        cells.forEach { (label, value) ->
            add(label)
            add(value)
        }
        getAccessibleContext().accessibleName = "Summary"
        accessibleContext.accessibleDescription = text()
        revalidate()
        repaint()
    }

    /** "Size: 3 files changed", a line for each row. */
    fun text(): String = shown.joinToString("\n") { row -> (if (row.label.isEmpty()) "" else "${row.label}: ") + row.lines.joinToString("\n") }

    /** Puts every row in its place for [width], and says how tall they are together. */
    private fun arrange(width: Int, place: Boolean): Int {
        val column = cells.filter { it.first.text.isNotEmpty() }.maxOfOrNull { it.first.preferredSize.width }?.plus(JBUI.scale(12)) ?: 0
        var y = insets.top
        for ((label, value) in cells) {
            val x = insets.left + if (label.text.isEmpty()) 0 else column
            val room = max(1, width - x - insets.right)
            val height = value.preferredHeight(room)
            if (place) {
                label.setBounds(insets.left, y, if (label.text.isEmpty()) 0 else label.preferredSize.width, label.preferredSize.height)
                value.setBounds(x, y, room, height)
            }
            y += height + JBUI.scale(3)
        }
        return y + insets.bottom
    }

    fun preferredHeight(width: Int): Int = arrange(width, place = false)

    override fun doLayout() {
        arrange(width, place = true)
    }

    override fun getPreferredSize(): Dimension = (parent?.width?.takeIf { it > 0 } ?: width).let { Dimension(it, preferredHeight(it)) }
    override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
    override fun getScrollableUnitIncrement(visible: Rectangle, orientation: Int, direction: Int): Int = getFontMetrics(font).height
    override fun getScrollableBlockIncrement(visible: Rectangle, orientation: Int, direction: Int): Int = visible.height
    override fun getScrollableTracksViewportWidth(): Boolean = true
    override fun getScrollableTracksViewportHeight(): Boolean = false
}

/**
 * The two sections, one under the other. The summary is as tall as it needs to be, but leaves the files half of the window (with
 * a scroll bar of its own then); an open list of files gets the rest. A closed section is only its title.
 */
internal class OverviewBody(private val summaryTitle: SectionTitle, private val rows: SummaryRows, private val filesTitle: SectionTitle, private val files: JScrollPane) : JPanel(null) {

    private val summary = ScrollPaneFactory.createScrollPane(rows, true).apply {
        horizontalScrollBarPolicy = JScrollPane.HORIZONTAL_SCROLLBAR_NEVER
        isOpaque = false
        viewport.isOpaque = false
    }

    init {
        isOpaque = false
        filesTitle.border = JBUI.Borders.compound(JBUI.Borders.customLineTop(JBColor.border()), filesTitle.border)
        listOf(summaryTitle, summary, filesTitle, files).forEach(::add)
    }

    /** The sections opened or closed, or the summary says something else. */
    fun changed() {
        summary.isVisible = summaryTitle.isOpen
        files.isVisible = filesTitle.isOpen
        revalidate()
        repaint()
    }

    override fun doLayout() {
        var y = 0
        fun put(c: JComponent, height: Int) {
            c.setBounds(0, y, width, height)
            y += height
        }
        val titles = summaryTitle.preferredHeight(width) + filesTitle.preferredHeight(width)
        val room = max(0, height - titles)
        put(summaryTitle, summaryTitle.preferredHeight(width))
        if (summaryTitle.isOpen) put(summary, min(rows.preferredHeight(width), if (filesTitle.isOpen) room / 2 else room))
        put(filesTitle, filesTitle.preferredHeight(width))
        if (filesTitle.isOpen) put(files, max(0, height - y))
    }

    override fun getPreferredSize(): Dimension = JBUI.size(400, 500)
    override fun getMinimumSize(): Dimension = JBUI.size(100, 100)
}
