package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.CommonActionsManager
import com.intellij.ide.DefaultTreeExpander
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SimpleColoredComponent
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.tree.TreeUtil
import io.github.ravivarmachaluvadi.reviewbuddy.changes.OverviewText
import java.awt.BorderLayout
import java.awt.datatransfer.StringSelection
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.ToolTipManager
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

/**
 * The "What to test" tab (phase 7a): per flow the changed methods, whether a test was found that reaches each, and what a test
 * should try. A double-click opens the method, the line a point is about, or the test.
 *
 * @param go where a double-clicked row goes; by default the editor (tests pass their own)
 */
class WhatToTestPanel(
    private val project: Project,
    private val model: BranchReviewModel,
    private val go: ((ReviewSnapshot.Ready, TestsRow) -> Unit)? = null,
) : SimpleToolWindowPanel(true, true), Disposable {

    private val header = JBLabel().apply { border = JBUI.Borders.empty(6, 8) }
    private val root = DefaultMutableTreeNode()
    private val tree = Tree(root).apply {
        isRootVisible = false
        showsRootHandles = true
        toggleClickCount = 0 // double-click opens code; flows toggle in our own handler
        cellRenderer = Renderer()
    }
    private val navigator = CodeNavigator(project)
    private var ready: ReviewSnapshot.Ready? = null

    /** What the tree shows, as plain data. */
    internal var rows: List<TestsRow> = emptyList()
        private set

    /** The header's two lines. */
    internal var title: String = ""
        private set
    internal var detail: String = ""
        private set

    init {
        setContent(JPanel(BorderLayout()).apply {
            add(header, BorderLayout.NORTH)
            add(ScrollPaneFactory.createScrollPane(tree), BorderLayout.CENTER)
        })
        toolbar = ActionManager.getInstance().createActionToolbar("ReviewBuddy.WhatToTest", toolbarActions(), true).also {
            it.targetComponent = this
        }.component
        ToolTipManager.sharedInstance().registerComponent(tree) // long names are cut off in a narrow window
        installOpenGestures()
        model.addListener(this, ::show)
    }

    override fun dispose() = Unit

    private fun show(snapshot: ReviewSnapshot) {
        when (snapshot) {
            ReviewSnapshot.Comparing -> setHeader("Comparing with the base branch…", "")
            is ReviewSnapshot.Message -> {
                ready = null
                setRows(emptyList())
                setHeader(snapshot.title, snapshot.detail)
            }
            is ReviewSnapshot.Ready -> {
                val before = ready
                ready = snapshot
                val tests = snapshot.tests
                if (tests == null) {
                    setRows(emptyList())
                    if (snapshot.testsError != null) setHeader("Couldn't find the tests: ${snapshot.testsError}", "")
                    else setHeader("Finding the tests…", "This comes last, and waits until IntelliJ has finished indexing.")
                    return
                }
                // The same tests sent again (the project's import began or ended): keep what is folded
                if (before?.tests !== tests || before.flows !== snapshot.flows) setRows(TestsTree.build(snapshot.map, snapshot.flows, tests))
                val notes = listOfNotNull(
                    "The project is still being imported, so tests may be missing.".takeIf { snapshot.importing },
                    "This project has no Java test code that IntelliJ sees.".takeIf { !tests.testCode },
                    NOT_SEEN,
                )
                setHeader(TestsTree.title(snapshot.map, tests), notes.joinToString(" "))
            }
        }
    }

    private fun setHeader(title: String, detail: String) {
        this.title = title
        this.detail = detail
        header.text = TreeTabs.header(title, detail)
        tree.emptyText.text = title
    }

    private fun setRows(rows: List<TestsRow>) {
        this.rows = rows
        root.removeAllChildren()
        rows.forEach { root.add(node(it)) }
        (tree.model as DefaultTreeModel).reload()
        TreeTabs.unfold(tree)
        TreeUtil.treeNodeTraverser(root).filterIsInstance<RowNode>().filter { it.row.again && !it.isLeaf }.forEach { tree.collapsePath(TreePath(it.path)) }
    }

    private fun node(row: TestsRow): DefaultMutableTreeNode = RowNode(row).also { node -> row.children.forEach { node.add(node(it)) } }

    /** The rows that show without unfolding anything. */
    internal fun openRows(): List<String> = (0 until tree.rowCount).map { (tree.getPathForRow(it).lastPathComponent as RowNode).row.label }

    /** Every tree row, folded or not, as the tree draws it. */
    internal fun drawnRows(): List<DrawnRow> = DrawnRows.of(tree, root) { it as SimpleColoredComponent }

    /** Double-click or Enter on [row]; a flow's row and "and 2 more" open nothing. */
    internal fun activate(row: TestsRow) {
        val ready = ready ?: return
        if (!opens(row)) return
        go?.invoke(ready, row) ?: open(ready, row)
    }

    private fun opens(row: TestsRow) = row.test != null || row.member != null

    private fun open(ready: ReviewSnapshot.Ready, row: TestsRow) {
        row.test?.let { return navigator.open(it) }
        val member = row.member ?: return
        val offset = if (row.line != null && member.line != null) row.line - member.line else 0
        row.review?.let { navigator.open(ready, it, member, lineOffset = offset) }
    }

    /** For "Copy as Text": which branch, the header, a blank line, then the tree. */
    internal fun copyText(): String? {
        val ready = ready ?: return null
        if (ready.tests == null) return null
        val diff = ready.map.diff
        return (listOf("Review Buddy: what to test on ${OverviewText.what(diff)}", title, detail, "") + TestsTree.lines(rows)).joinToString("\n")
    }

    // ---- gestures and toolbar ----

    private fun selectedRow(): TestsRow? = (tree.lastSelectedPathComponent as? RowNode)?.row

    private fun installOpenGestures() {
        val open = { node: DefaultMutableTreeNode -> (node as? RowNode)?.row?.takeIf(::opens)?.let(::activate) != null }
        TreeTabs.openWith(tree, doubleClick = open, enter = open)
    }

    private fun toolbarActions(): DefaultActionGroup {
        val expander = DefaultTreeExpander(tree)
        val actions = CommonActionsManager.getInstance()
        return DefaultActionGroup(
            object : DumbAwareAction("Refresh", "Compare the branch with its base again and look for the tests again", AllIcons.Actions.Refresh) {
                override fun actionPerformed(e: AnActionEvent) = model.refresh()
            },
            object : DumbAwareAction("Open in Editor", "Open the selected method or test", AllIcons.Actions.EditSource) {
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = selectedRow()?.let(::opens) == true
                }
                override fun actionPerformed(e: AnActionEvent) {
                    selectedRow()?.let(::activate)
                }
            }.also { it.registerCustomShortcutSet(ActionManager.getInstance().getAction("EditSource").shortcutSet, this) },
            actions.createExpandAllAction(expander, tree),
            actions.createCollapseAllAction(expander, tree),
            object : DumbAwareAction("Copy as Text", "Copy what to test as plain text, e.g. for a pull request comment", AllIcons.Actions.Copy) {
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = ready?.tests != null
                }
                override fun actionPerformed(e: AnActionEvent) {
                    copyText()?.let { CopyPasteManager.getInstance().setContents(StringSelection(it)) }
                }
            },
        )
    }

    // ---- tree nodes and rendering ----

    /** Speed search matches its text. */
    private class RowNode(val row: TestsRow) : DefaultMutableTreeNode(row) {
        override fun toString() = row.label
    }

    private class Renderer : ColoredTreeCellRenderer() {
        override fun customizeCellRenderer(tree: JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean) {
            val shown = (value as? RowNode)?.row ?: return
            icon = when (shown.kind) {
                TestsRow.Kind.FLOW -> AllIcons.Actions.Execute
                TestsRow.Kind.METHOD -> shown.member?.let(ChangeStyle::icon)
                TestsRow.Kind.POINT -> AllIcons.Actions.IntentionBulb
                TestsRow.Kind.TEST -> AllIcons.Nodes.Method
                TestsRow.Kind.NOTE -> null
            }
            append(
                shown.label,
                when (shown.kind) {
                    TestsRow.Kind.FLOW -> SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES
                    TestsRow.Kind.NOTE -> SimpleTextAttributes.GRAYED_ATTRIBUTES
                    else -> SimpleTextAttributes.REGULAR_ATTRIBUTES
                },
            )
            if (shown.detail.isNotEmpty()) append("  ${shown.detail}", if (shown.untested) ChangeStyle.OUTDATED else SimpleTextAttributes.GRAYED_ATTRIBUTES)
            toolTipText = plainTooltip(listOf(shown.label, shown.detail).filter(String::isNotEmpty).joinToString(" · "))
        }
    }

    private companion object {
        /** Why the tab says "no test found" and never "not tested". */
        const val NOT_SEEN = "Not seen: calls by reflection or to a URL (MockMvc), calls IntelliJ can't work out, and tests in other repositories. A call to a mock doesn't count. " +
            "A test that reaches a method may still skip some of its branches."
    }
}
