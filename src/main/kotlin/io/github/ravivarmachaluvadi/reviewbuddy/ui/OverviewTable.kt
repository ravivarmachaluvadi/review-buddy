package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.vcs.FileStatus
import com.intellij.ui.ColoredTableCellRenderer
import com.intellij.ui.JBColor
import com.intellij.ui.SimpleColoredComponent
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.render.RenderingUtil
import com.intellij.ui.table.TableView
import com.intellij.util.ui.ColumnInfo
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.ListTableModel
import io.github.ravivarmachaluvadi.reviewbuddy.changes.FileReview
import io.github.ravivarmachaluvadi.reviewbuddy.changes.OverviewText
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ShortPath
import io.github.ravivarmachaluvadi.reviewbuddy.diff.FileChangeStatus
import java.awt.Component
import java.awt.Dimension
import java.awt.Insets
import java.awt.Rectangle
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.border.EmptyBorder
import javax.swing.table.TableCellRenderer
import kotlin.math.max
import kotlin.math.min

/** One table cell as the table's own renderer draws it, for tests: each line's text and the width it needs. */
internal data class DrawnCell(val column: String, val lines: List<String>, val needed: List<Int>, val height: Int, val width: Int) {
    val fits: Boolean get() = needed.all { it <= width }
}

/**
 * The Overview's table: one row per changed file, with its change, its line counts and its changed methods.
 *
 * Readable in a narrow tool window (phase 4g-3): at 40% of the screen, #18919's File column got about 280 px, which cut
 * `AlertPluginInstanceMapper.xml  dolphinscheduler-dao › mapper` after "dolphinsched", and Methods cut "2 statements
 * chang…". So Change, +/− and Methods are as wide as their widest text (or header), and the File column gets the rest.
 * When a file's name and place still don't fit on one line there, every row becomes two lines tall: the place under the
 * name, and Methods' same-edit count under its change count. All rows switch together, so the table stays even; widening
 * the window switches them back.
 */
internal class OverviewTable : TableView<FileReview>(ListTableModel<FileReview>()) {

    /** The changed methods that are in a same-edit group, for the Methods column. */
    private var grouped: Set<String> = emptySet()

    /** Each file's short place, told apart from same-name files. */
    private var places: Map<String, ShortPath> = emptyMap()

    /** True while the rows are two lines tall. */
    internal var twoLines: Boolean = false
        private set

    /** What the columns need, on one line (false) and on two (true); measured once per set of rows and per theme. */
    private var measured: MutableMap<Boolean, Needs>? = null

    /** The width the three small columns need, the widest File text, and the tallest cell. */
    private class Needs(val small: IntArray, val file: Int, val height: Int)

    init {
        setModelAndUpdateColumns(ListTableModel(FileColumn(), ChangeColumn, LinesColumn, MethodsColumn()))
        setShowGrid(false)
    }

    fun show(files: List<FileReview>, grouped: Set<String>, places: Map<String, ShortPath>) {
        this.grouped = grouped
        this.places = places
        measured = null
        listTableModel.items = files
        resizeAndRepaint()
    }

    private fun place(review: FileReview): ShortPath = places[review.file.path] ?: ShortPath.of(review.file.path)

    override fun updateUI() {
        super.updateUI()
        // Called by the superclass constructor too, before this class's fields are set; null is right then as well
        measured = null
    }

    /** Before the columns are laid out: sizes the small columns and picks one or two lines for this width. */
    override fun doLayout() {
        arrange()
        super.doLayout()
    }

    private fun arrange() {
        if (columnCount != SMALL.last + 1) return
        val one = needs(false)
        val fileWidth = width - one.small.sum() - columnModel.columnMargin
        val two = width > 0 && rowCount > 0 && one.file > fileWidth
        if (two != twoLines) {
            twoLines = two
            revalidate()
            repaint()
        }
        val sizes = if (two) needs(true) else one
        for (column in SMALL) {
            val tableColumn = columnModel.getColumn(column)
            val w = sizes.small[column - 1]
            tableColumn.maxWidth = Int.MAX_VALUE
            tableColumn.minWidth = w
            tableColumn.maxWidth = w
            tableColumn.preferredWidth = w
        }
    }

    /**
     * One row's height is IntelliJ's own (from the one-line renderers); two lines add the difference between the tallest
     * two-line cell and the tallest one-line cell, so the padding above and below stays the same.
     */
    override fun getRowHeight(): Int {
        if (!twoLines) return super.getRowHeight()
        // IntelliJ works its height out from the renderers the first time it is asked: make sure they draw one line then
        twoLines = false
        val one = try {
            super.getRowHeight()
        } finally {
            twoLines = true
        }
        return one + max(0, needs(true).height - needs(false).height)
    }

    private fun needs(two: Boolean): Needs {
        val cache = measured ?: HashMap<Boolean, Needs>().also { measured = it }
        return cache.getOrPut(two) { measure(two) }
    }

    /** What each column needs with the rows [two] lines tall: the widest line of any cell (up to [MAX_MEASURED] rows) or header. */
    private fun measure(two: Boolean): Needs {
        val was = twoLines
        twoLines = two
        try {
            val widest = IntArray(columnCount) { headerNeeded(it) }
            var tallest = 0
            for (row in 0 until min(rowCount, MAX_MEASURED)) {
                for (column in 0 until columnCount) {
                    val drawn = prepareRenderer(getCellRenderer(row, column), row, column)
                    widest[column] = max(widest[column], lines(drawn).maxOf { it.second })
                    tallest = max(tallest, drawn.preferredSize.height)
                }
            }
            val pad = columnModel.columnMargin + JBUI.scale(8)
            return Needs(IntArray(SMALL.last) { widest[it + 1] + pad }, widest[0], tallest)
        } finally {
            twoLines = was
        }
    }

    // ---- test hooks ----

    /** Lays the table out at [width] as a scroll pane of that width would. */
    internal fun layOutForTests(width: Int) {
        setSize(width, JBUI.scale(2000))
        doLayout()
    }

    /** Every cell, row by row, as the renderers draw it at the current column widths. */
    internal fun drawnCells(): List<List<DrawnCell>> = (0 until rowCount).map { row ->
        (0 until columnCount).map { column ->
            val drawn = prepareRenderer(getCellRenderer(row, column), row, column)
            val lines = lines(drawn)
            DrawnCell(getColumnName(column), lines.map { it.first }, lines.map { it.second }, drawn.preferredSize.height, getCellRect(row, column, false).width)
        }
    }

    /** Where each line of a cell is drawn, inside the cell, laid out at the cell's size. */
    internal fun drawnLines(row: Int, column: Int): List<Rectangle> {
        val drawn = prepareRenderer(getCellRenderer(row, column), row, column)
        val cell = getCellRect(row, column, false)
        drawn.setBounds(0, 0, cell.width, cell.height)
        if (drawn !is JPanel) return listOf(Rectangle(0, 0, cell.width, cell.height))
        drawn.doLayout()
        return drawn.components.map { it.bounds }
    }

    /** The width the [column]'s header needs. */
    internal fun headerNeeded(column: Int): Int =
        tableHeader.defaultRenderer.getTableCellRendererComponent(this, columnModel.getColumn(column).headerValue, false, false, -1, column).preferredSize.width

    private fun lines(drawn: Component): List<Pair<String, Int>> = when (drawn) {
        is SimpleColoredComponent -> listOf(drawn.getCharSequence(false).toString() to drawn.preferredSize.width)
        is JLabel -> listOf(drawn.text.orEmpty() to drawn.preferredSize.width)
        is JPanel -> drawn.components.flatMap(::lines)
        else -> listOf(drawn.toString() to drawn.preferredSize.width)
    }

    // ---- columns ----

    /** A cell's text: [main], then [detail] after [separator] on one line, or under it when the rows are two lines tall. */
    private class CellText(
        val main: String,
        val mainStyle: SimpleTextAttributes,
        val detail: String,
        val detailStyle: SimpleTextAttributes,
        val separator: String,
        val tooltip: String?,
    )

    /**
     * One line of a cell. A [tight] line, one of a cell's two, has no padding above or below its text (a cell's padding
     * goes around both lines), and the same padding left and right as a one-line cell, so the text lines up with it.
     */
    private class Line(private val tight: Boolean = false) : ColoredTableCellRenderer() {
        var draw: Line.() -> Unit = {}

        init {
            if (tight) {
                ipad = Insets(0, ipad.left, 0, ipad.right)
                myBorder = myBorder?.getBorderInsets(this)?.let { EmptyBorder(0, it.left, 0, it.right) }
            }
        }

        override fun customizeCellRenderer(table: JTable, value: Any?, selected: Boolean, hasFocus: Boolean, row: Int, column: Int) {
            draw()
            // The table's cell border (set for every cell) keeps only its sides
            if (tight) border = border?.getBorderInsets(this)?.let { EmptyBorder(0, it.left, 0, it.right) }
        }
    }

    /** Draws [text] on one line, or on two while [twoLines]; one renderer per column, reused for every row. */
    private inner class TextRenderer(private val text: (FileReview) -> CellText) : TableCellRenderer {
        private val single = Line()
        private val top = Line(tight = true)
        private val bottom = Line(tight = true)

        /** The two lines, one right under the other, centred in the cell; as tall as a one-line cell plus one line of text. */
        private val stacked = object : JPanel(null) {
            var oneLine = 0

            override fun doLayout() {
                val first = top.preferredSize.height
                val second = bottom.preferredSize.height
                val y = max(0, (height - first - second) / 2)
                top.setBounds(0, y, width, first)
                bottom.setBounds(0, y + first, width, second)
            }

            override fun getPreferredSize() = Dimension(max(top.preferredSize.width, bottom.preferredSize.width), oneLine + bottom.preferredSize.height)
        }.apply {
            isOpaque = true
            add(top)
            add(bottom)
        }

        override fun getTableCellRendererComponent(table: JTable, value: Any?, selected: Boolean, hasFocus: Boolean, row: Int, column: Int): Component {
            val cell = text(getRow(row))
            if (!twoLines || cell.detail.isEmpty()) {
                single.draw = {
                    append(cell.main, cell.mainStyle)
                    if (cell.detail.isNotEmpty()) append(cell.separator + cell.detail, cell.detailStyle)
                    toolTipText = plainTooltip(cell.tooltip)
                }
                return single.getTableCellRendererComponent(table, value, selected, hasFocus, row, column)
            }
            // A one-line cell's height, padding included: the two lines take that plus one more line of text
            single.draw = { append(cell.main, cell.mainStyle) }
            stacked.oneLine = single.getTableCellRendererComponent(table, value, selected, false, row, column).preferredSize.height
            top.draw = {
                append(cell.main, cell.mainStyle)
                toolTipText = plainTooltip(cell.tooltip)
            }
            bottom.draw = {
                append(cell.detail, cell.detailStyle)
                toolTipText = plainTooltip(cell.tooltip)
            }
            // No focus box: one around each line would look like two cells
            top.getTableCellRendererComponent(table, value, selected, false, row, column)
            bottom.getTableCellRendererComponent(table, value, selected, false, row, column)
            // The row's own colour under both lines, from the table (a line's colour can be its parent's: phase 4c's bug)
            stacked.background = RenderingUtil.getBackground(table, selected)
            stacked.toolTipText = plainTooltip(cell.tooltip)
            stacked.invalidate()
            return stacked
        }
    }

    /**
     * File name first (the part that tells rows apart), then its short place in grey ([ShortPath]). The full path and the
     * group are in the tooltip: there is no Group column because a narrow tool window can't fit it, and the tree below
     * shows the groups.
     */
    private inner class FileColumn : ColumnInfo<FileReview, String>("File") {
        private val renderer = TextRenderer { item ->
            val short = place(item)
            val was = item.file.oldPath?.let { " (was $it)" }.orEmpty()
            CellText(
                short.name, SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, statusColor(item)),
                short.place, SimpleTextAttributes.GRAYED_ATTRIBUTES, "  ",
                "${item.file.path}$was · ${item.group.title}",
            )
        }

        override fun valueOf(item: FileReview) = item.file.path
        override fun getRenderer(item: FileReview): TableCellRenderer = renderer
    }

    private object ChangeColumn : ColumnInfo<FileReview, String>("Change") {
        override fun valueOf(item: FileReview) = if (item.mechanical) "Mechanical" else item.file.status.label
    }

    private object LinesColumn : ColumnInfo<FileReview, String>("+/−") {
        override fun valueOf(item: FileReview) = OverviewTree.lines(item)
    }

    /**
     * "3 changed", and how many of them are in a same-edit group: "3 changed, 2 same edit". On two lines the first part
     * stays on top and the rest goes under it.
     */
    private inner class MethodsColumn : ColumnInfo<FileReview, String>("Methods") {
        private val renderer = TextRenderer { item ->
            val parts = valueOf(item).split(", ", limit = 2)
            CellText(parts[0], SimpleTextAttributes.REGULAR_ATTRIBUTES, parts.getOrElse(1) { "" }, SimpleTextAttributes.REGULAR_ATTRIBUTES, ", ", null)
        }

        override fun valueOf(item: FileReview): String = OverviewText.methods(item, grouped)
        override fun getRenderer(item: FileReview): TableCellRenderer = renderer
    }

    companion object {
        /** Change, +/− and Methods: sized to their text. */
        private val SMALL = 1..3

        /** Rows measured for the column widths: enough for any pull request a person reads. */
        private const val MAX_MEASURED = 2000

        /** A file name's colour: git's colour for its status, grey when only reformatted. */
        fun statusColor(review: FileReview) = when {
            review.mechanical -> JBColor.GRAY
            else -> when (review.file.status) {
                FileChangeStatus.ADDED -> FileStatus.ADDED.color
                FileChangeStatus.DELETED -> FileStatus.DELETED.color
                FileChangeStatus.RENAMED, FileChangeStatus.MODIFIED -> FileStatus.MODIFIED.color
            }
        }
    }
}
