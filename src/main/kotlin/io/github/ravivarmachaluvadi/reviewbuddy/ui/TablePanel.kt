package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.ActivityTracker
import com.intellij.ide.CommonActionsManager
import com.intellij.ide.DefaultTreeExpander
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.progress.impl.BackgroundableProcessIndicator
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.psi.PsiMethod
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.PopupHandler
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleColoredComponent
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.concurrency.AppExecutorUtil
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ProjectEntryPoints
import io.github.ravivarmachaluvadi.reviewbuddy.sql.TableUse
import io.github.ravivarmachaluvadi.reviewbuddy.sql.TableUseList
import io.github.ravivarmachaluvadi.reviewbuddy.sql.TableUses
import java.awt.BorderLayout
import java.awt.Component
import java.awt.datatransfer.StringSelection
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.util.concurrent.Callable
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.ToolTipManager
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel

/**
 * The "Table" tab (phase 8e): every place in the project's main code that uses one table ([TableUses]). It comes with the first question,
 * asked by [TableAction] or typed here, and can be closed. When a branch is compared, the places it changes are marked.
 *
 * @param open where a double-clicked place goes; [draw]: what "Flow from here" does with its method; [search]: finds the uses (tests pass their own)
 */
class TablePanel(
    private val project: Project,
    model: BranchReviewModel,
    private val open: (TableUse) -> Unit = { CodeNavigator(project).openLine(it.filePath, it.line) },
    private val draw: (PsiMethod) -> Unit = { FlowFromHereAction.draw(project, it) },
    private val search: (String, (Double) -> Unit) -> TableUseList = TableUses(project)::find,
) : SimpleToolWindowPanel(true, true), Disposable {

    private val header = WrappedHeader()
    private val question = SearchTextField(false).apply { textEditor.emptyText.text = "A table's name, then Enter" }
    private val root = DefaultMutableTreeNode()
    private val tree = Tree(root).apply {
        isRootVisible = false
        showsRootHandles = true
        toggleClickCount = 0 // double-click opens code; groups toggle in our own handler
        cellRenderer = Renderer()
    }

    /** What was found last, with the state of the code then; null before the first answer, and when a search failed. */
    private var list: TableUseList? = null
    private var codeAt = -1L
    private var saidOlder = false
    private var marks = TableTree.marks(model.snapshot)
    private var error: String? = null

    /** The table asked for last. */
    internal var asked: String = ""
        private set

    /** The search running; a newer one, or closing the tab, stops it. */
    private var indicator: ProgressIndicator? = null
    private var number = 0
    internal val searching: Boolean get() = indicator != null

    /** What the tree shows, as plain data, and the header's two lines. */
    internal var rows: List<TableRow> = emptyList()
        private set
    internal var title: String = ""
        private set
    internal var detail: String = ""
        private set

    // Above init, which builds the toolbar with them
    private val openAction = onRow("Open in Editor", "Open the selected place", AllIcons.Actions.EditSource, { it.use != null }, ::activate).also {
        it.registerCustomShortcutSet(ActionManager.getInstance().getAction("EditSource").shortcutSet, this)
    }
    private val flowAction =
        onRow("Flow from here", "Draw the selected method's calls, and how work gets to it", AllIcons.Actions.Execute, { it.use?.method != null }, ::flowFromHere)

    init {
        setContent(JPanel(BorderLayout()).apply {
            add(header, BorderLayout.NORTH)
            add(ScrollPaneFactory.createScrollPane(tree), BorderLayout.CENTER)
        })
        toolbar = JPanel(BorderLayout()).apply {
            add(question, BorderLayout.CENTER)
            add(ActionManager.getInstance().createActionToolbar("ReviewBuddy.Table", toolbarActions(), true).also { it.targetComponent = this@TablePanel }.component, BorderLayout.EAST)
        }
        question.textEditor.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ENTER) find(question.text)
            }
        })
        ToolTipManager.sharedInstance().registerComponent(tree) // long rows are cut off in a narrow window
        installGestures()
        model.addListener(this) { snapshot ->
            if (snapshot == ReviewSnapshot.Comparing) return@addListener // the old marks stay until the new ones come
            val next = TableTree.marks(snapshot)
            if (next == marks) return@addListener
            marks = next
            fill()
        }
        project.messageBus.connect(this).subscribe(PsiModificationTracker.TOPIC, PsiModificationTracker.Listener {
            // Every keystroke comes here, on any thread; only the first one after a search changes the header
            ApplicationManager.getApplication().invokeLater({ if (!saidOlder && isOlder()) describe() }, ModalityState.any(), project.disposed)
        })
        describe()
    }

    override fun dispose() {
        indicator?.cancel()
    }

    private fun codeNow(): Long = PsiModificationTracker.getInstance(project).modificationCount

    private fun isOlder(): Boolean = list != null && indicator == null && codeAt != codeNow()

    // ---- looking for them ----

    /** Looks for every use of [table] in the background. An empty name only puts the cursor in the box. */
    fun find(table: String) {
        if (table.isBlank()) {
            question.textEditor.requestFocusInWindow()
            return
        }
        val wanted = table.trim()
        if (wanted != asked) list = null // another table's places aren't an answer to this question
        asked = wanted
        error = null
        if (question.text != wanted) question.text = wanted
        indicator?.cancel()
        val mine = ++number
        val code = codeNow()
        val started = System.nanoTime()
        object : Task.Backgroundable(project, "Review Buddy: finding who uses $wanted", true) {
            private var found: TableUseList? = null

            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = false
                found = search(wanted) { indicator.fraction = it }
            }

            override fun onSuccess() {
                if (mine != number) return
                list = found
                codeAt = code
                LOG.info("Review Buddy: ${found?.uses?.size} uses of a table found in ${found?.read} files in ${(System.nanoTime() - started) / 1_000_000} ms")
            }

            override fun onThrowable(problem: Throwable) {
                LOG.warn("Review Buddy: finding who uses a table failed", problem)
                if (mine == number) error = problem.message ?: problem.javaClass.simpleName
            }

            override fun onFinished() {
                if (mine != number) return
                this@TablePanel.indicator = null
                fill()
            }
        }.also { task ->
            val running = BackgroundableProcessIndicator(task)
            indicator = running
            fill()
            ProgressManager.getInstance().runProcessWithProgressAsynchronously(task, running)
        }
    }

    // ---- showing them ----

    private fun fill() {
        rows = list?.let { TableTree.build(it, marks) }.orEmpty()
        root.removeAllChildren()
        fun add(to: DefaultMutableTreeNode, row: TableRow) {
            to.add(RowNode(row).also { node -> row.children.forEach { add(node, it) } })
        }
        rows.forEach { add(root, it) }
        (tree.model as DefaultTreeModel).reload()
        // The groups are open, and the classes of a long one closed
        var i = 0
        while (i < tree.rowCount) {
            if (tree.getPathForRow(i).pathCount == 2) tree.expandRow(i)
            i++
        }
        describe()
    }

    /** The header, which says also what is being done and what the list may lack. */
    private fun describe() {
        val list = list
        saidOlder = isOlder()
        title = when {
            searching && list == null -> "Finding who uses $asked…"
            error != null -> "Couldn't find who uses $asked: $error"
            list != null -> TableTree.title(list)
            asked.isNotEmpty() -> "Stopped before all of the code was read"
            else -> "Type a table's name, or right-click one in a query, a mapper file or an entity"
        }
        detail = listOfNotNull(
            "Making the list new…".takeIf { list != null && searching },
            "The code changed since this list was made; Refresh makes it new.".takeIf { saidOlder },
            list?.takeIf { it.read < it.files }?.let { "Only ${it.read} of the ${it.files} files with this name in them were read." },
            NOT_SEEN,
        ).joinToString(" ")
        header.show(title, detail)
        tree.emptyText.text = title
        ActivityTracker.getInstance().inc() // the toolbar's buttons are asked again, not only after the next click
    }

    /** Every tree row, folded or not, as the tree draws it. */
    internal fun drawnRows(): List<DrawnRow> = DrawnRows.of(tree, root) { it as SimpleColoredComponent }

    /** The rows that show without unfolding anything. */
    internal fun openRows(): List<String> = (0 until tree.rowCount).map { (tree.getPathForRow(it).lastPathComponent as RowNode).row.label }

    /** For "Copy as Text": the project, the header, a blank line, then the tree, closed groups too. */
    fun copy() {
        if (list == null) return
        CopyPasteManager.getInstance().setContents(StringSelection((listOf("Review Buddy: who uses a table of ${project.name}", title, detail, "") + TableTree.lines(rows)).joinToString("\n")))
    }

    // ---- gestures and toolbar ----

    /** Double-click or Enter on [row]: the place it stands for. */
    internal fun activate(row: TableRow) {
        row.use?.let(open)
    }

    /** Draws [row]'s method on the "Flow from here" tab, which also says how work gets to it. */
    internal fun flowFromHere(row: TableRow) {
        val method = row.use?.method ?: return
        ReadAction.nonBlocking(Callable { listOf(ProjectEntryPoints(project).locate(method)) })
            .inSmartMode(project)
            .expireWith(this)
            .finishOnUiThread(ModalityState.defaultModalityState()) { it.single()?.takeIf(PsiMethod::isValid)?.let(draw) }
            .submit(AppExecutorUtil.getAppExecutorService())
    }

    private fun selectedRow(): TableRow? = (tree.lastSelectedPathComponent as? RowNode)?.row

    private fun installGestures() {
        val opened = { node: DefaultMutableTreeNode -> (node as? RowNode)?.row?.takeIf { it.use != null }?.let(::activate) != null }
        TreeTabs.openWith(tree, doubleClick = opened, enter = opened)
        tree.addMouseListener(object : PopupHandler() {
            override fun invokePopup(comp: Component, x: Int, y: Int) {
                tree.selectionPath = tree.getPathForLocation(x, y) ?: return
                if (selectedRow()?.use == null) return
                ActionManager.getInstance().createActionPopupMenu("ReviewBuddy.Table", DefaultActionGroup(openAction, flowAction)).component.show(comp, x, y)
            }
        })
    }

    private fun onRow(text: String, description: String, icon: javax.swing.Icon, isFor: (TableRow) -> Boolean, what: (TableRow) -> Unit) = object : DumbAwareAction(text, description, icon) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = selectedRow()?.let(isFor) == true
        }
        override fun actionPerformed(e: AnActionEvent) {
            selectedRow()?.let(what)
        }
    }

    private fun toolbarActions(): DefaultActionGroup {
        val expander = DefaultTreeExpander(tree)
        val actions = CommonActionsManager.getInstance()
        return DefaultActionGroup(
            whenAsked("Refresh", "Look for the table's uses again", AllIcons.Actions.Refresh, { asked.isNotEmpty() }) { find(asked) },
            openAction,
            flowAction,
            actions.createExpandAllAction(expander, tree),
            actions.createCollapseAllAction(expander, tree),
            whenAsked("Copy as Text", "Copy the list as plain text", AllIcons.Actions.Copy, { list != null }, ::copy),
        )
    }

    private fun whenAsked(text: String, description: String, icon: javax.swing.Icon, isReady: () -> Boolean, what: () -> Unit) = object : DumbAwareAction(text, description, icon) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = isReady()
        }
        override fun actionPerformed(e: AnActionEvent) = what()
    }

    // ---- tree nodes and rendering ----

    /** Speed search matches its text, and Ctrl+C copies it. */
    private class RowNode(val row: TableRow) : DefaultMutableTreeNode(row) {
        override fun toString() = TableTree.text(row)
    }

    private class Renderer : ColoredTreeCellRenderer() {
        override fun customizeCellRenderer(tree: JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean) {
            val shown = (value as? RowNode)?.row ?: return
            icon = when {
                shown.use == null -> null
                shown.use.method != null -> AllIcons.Nodes.Method
                else -> AllIcons.Nodes.Class
            }
            append(shown.label, if (shown.use == null) SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES else shown.change?.let(ChangeStyle::attributes) ?: SimpleTextAttributes.REGULAR_ATTRIBUTES)
            if (shown.mark.isNotEmpty()) append("  ${shown.mark}", ChangeStyle.OUTDATED) // first: a narrow window cuts off the end
            if (shown.detail.isNotEmpty()) append("  ${shown.detail}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            toolTipText = plainTooltip(value.toString())
        }
    }

    private companion object {
        val LOG = logger<TablePanel>()

        const val NOT_SEEN = "Not seen: names put together when the code runs, views and triggers in the database, other repositories, and code that isn't Java. " +
            "Not listed: tests, and migrations."
    }
}
