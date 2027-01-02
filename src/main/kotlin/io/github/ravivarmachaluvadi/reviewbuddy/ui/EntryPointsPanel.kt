package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.ActivityTracker
import com.intellij.ide.CommonActionsManager
import com.intellij.ide.DefaultTreeExpander
import com.intellij.lang.java.JavaLanguage
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.progress.impl.BackgroundableProcessIndicator
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ModuleRootEvent
import com.intellij.openapi.roots.ModuleRootListener
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.util.io.FileUtil
import com.intellij.psi.PsiMethod
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.PopupHandler
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleColoredComponent
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBUI
import io.github.ravivarmachaluvadi.reviewbuddy.graph.CallTargets
import io.github.ravivarmachaluvadi.reviewbuddy.graph.EntryPointKind
import io.github.ravivarmachaluvadi.reviewbuddy.graph.EntryPointList
import io.github.ravivarmachaluvadi.reviewbuddy.graph.MethodNode
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ProjectEntryPoints
import java.awt.BorderLayout
import java.awt.Component
import java.awt.datatransfer.StringSelection
import java.awt.event.HierarchyEvent
import java.util.concurrent.Callable
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.Timer
import javax.swing.ToolTipManager
import javax.swing.event.DocumentEvent
import javax.swing.event.TreeExpansionEvent
import javax.swing.event.TreeExpansionListener
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

/**
 * The "Entry points" tab (phase 7h): every place in the project's main code where work comes in, by kind, with a filter. It needs
 * no branch; when one is compared, the entry points it changes or that reach a change are marked.
 *
 * They are looked for in the background, the first time the tab is opened ([ProjectEntryPoints]). After an edit a line says that
 * the list is older, and opening the tab again makes it new; so do new modules and libraries, as an import adds them.
 *
 * @param open where a double-clicked method goes; [draw]: what "Flow from here" does with one (tests pass their own)
 */
class EntryPointsPanel(
    private val project: Project,
    private val model: BranchReviewModel,
    private val open: (MethodNode) -> Unit = { CodeNavigator(project).open(it) },
    private val draw: (PsiMethod) -> Unit = { FlowFromHereAction.draw(project, it) },
    private val showing: (EntryPointsPanel) -> Boolean = { it.isShowing },
    quietMillis: Int = QUIET_MILLIS,
) : SimpleToolWindowPanel(true, true), Disposable {

    private val header = JBLabel().apply { border = JBUI.Borders.empty(6, 8) }
    private val search = SearchTextField(false).apply { textEditor.emptyText.text = "Filter by path, topic, class or method" }
    private val root = DefaultMutableTreeNode()
    private val tree = Tree(root).apply {
        isRootVisible = false
        showsRootHandles = true
        toggleClickCount = 0 // double-click opens code; groups toggle in our own handler
        cellRenderer = Renderer()
    }

    /** What was found last; null before the first search ended. */
    private var list: EntryPointList? = null
    private var marks: Map<String, EntryPointsTree.Mark> = emptyMap()
    private var error: String? = null

    /** The kinds whose group is closed, as the user left them. The filter opens every group and changes nothing here. */
    private val closed = EntryPointsTree.ASIDE.toMutableSet()

    /** The rows are being set: what opens and closes now isn't the user's doing. */
    private var filling = false

    /** The search running; a newer one, or closing the project, stops it. */
    private var indicator: ProgressIndicator? = null
    private var number = 0

    /** Java's change counter when [list] was looked for: another number now means that the list may be older than the code. */
    private var codeAt = -1L

    /** The header says that the list is older than the code. */
    private var saidOlder = false

    /** The project's modules or libraries changed after [list] was looked for. */
    private var projectNew = false
    private val quiet = Timer(quietMillis) { if (showing(this)) refresh() }.apply { isRepeats = false }

    /** What the tree shows, as plain data. */
    internal var rows: List<EntryPointsRow> = emptyList()
        private set

    /** The header's two lines. */
    internal var title: String = ""
        private set
    internal var detail: String = ""
        private set

    /** How many searches were started, and whether one runs (for the tests). */
    internal var searches = 0
        private set
    internal val searching: Boolean get() = indicator != null

    internal var filter: String
        get() = search.text
        set(value) {
            search.text = value
        }

    // Above init, which builds the toolbar with them
    private val openAction = onRow("Open in Editor", "Open the selected entry point's method", AllIcons.Actions.EditSource, ::activate).also {
        it.registerCustomShortcutSet(ActionManager.getInstance().getAction("EditSource").shortcutSet, this)
    }
    private val flowAction =
        onRow("Flow from here", "Draw the calls the selected entry point makes, in the order they run", AllIcons.Actions.Execute, ::flowFromHere)

    init {
        setContent(JPanel(BorderLayout()).apply {
            add(header, BorderLayout.NORTH)
            add(ScrollPaneFactory.createScrollPane(tree), BorderLayout.CENTER)
        })
        toolbar = JPanel(BorderLayout()).apply {
            add(search, BorderLayout.CENTER)
            add(ActionManager.getInstance().createActionToolbar("ReviewBuddy.EntryPoints", toolbarActions(), true).also {
                it.targetComponent = this@EntryPointsPanel
            }.component, BorderLayout.EAST)
        }
        ToolTipManager.sharedInstance().registerComponent(tree) // long rows are cut off in a narrow window
        installGestures()
        search.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = fill()
        })
        model.addListener(this) { snapshot ->
            if (snapshot == ReviewSnapshot.Comparing) return@addListener // the old marks stay until the new ones come
            val next = EntryPointsTree.marks(snapshot)
            if (next == marks) return@addListener
            marks = next
            fill()
        }
        val connection = project.messageBus.connect(this)
        connection.subscribe(PsiModificationTracker.TOPIC, PsiModificationTracker.Listener { later(::codeChanged) })
        connection.subscribe(ModuleRootListener.TOPIC, object : ModuleRootListener {
            override fun rootsChanged(event: ModuleRootEvent) = later(::projectChanged)
        })
        project.service<ProjectImports>().addListener(this) { later(::projectChanged) }
        addHierarchyListener { event ->
            if (event.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && showing(this)) shown()
        }
        fill()
    }

    override fun dispose() {
        quiet.stop()
        indicator?.cancel()
    }

    /** These events come on any thread. */
    private fun later(what: () -> Unit) {
        val app = ApplicationManager.getApplication()
        if (app.isDispatchThread) what() else app.invokeLater({ what() }, ModalityState.any(), project.disposed)
    }

    // ---- looking for them ----

    /** The tab came on screen: only now is anything looked for, and again only when something changed since. */
    private fun shown() {
        if (indicator == null && (list == null || projectNew || isOlder())) refresh()
    }

    private fun isOlder(): Boolean = list != null && codeAt != codeNow()

    /** Every keystroke in Java code comes here; only the first one after a search changes the header. */
    private fun codeChanged() {
        if (!searching && !saidOlder && isOlder()) describe()
    }

    private fun codeNow(): Long = PsiModificationTracker.getInstance(project).forLanguage(JavaLanguage.INSTANCE).modificationCount

    /** Modules or libraries changed, or an import began or ended. An import does so many times, so the list waits for the last. */
    internal fun projectChanged() {
        if (list == null && indicator == null) return // nobody has asked yet
        projectNew = true
        quiet.restart()
        describe()
    }

    /** Looks for them again in the background; the old list stays until the new one is there. */
    fun refresh() {
        quiet.stop()
        indicator?.cancel()
        val mine = ++number
        searches++
        projectNew = false
        val code = codeNow()
        val started = System.nanoTime()
        object : Task.Backgroundable(project, "Review Buddy: finding the entry points", true) {
            private var found: EntryPointList? = null

            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = false
                found = ProjectEntryPoints(project).find { indicator.fraction = it }
            }

            override fun onSuccess() {
                if (mine != number) return
                list = found
                codeAt = code
                error = null
                LOG.info("Review Buddy: ${found?.found?.size} entry points found in ${(System.nanoTime() - started) / 1_000_000} ms")
            }

            override fun onThrowable(problem: Throwable) {
                LOG.warn("Review Buddy: finding the entry points failed", problem)
                if (mine == number) error = problem.message ?: problem.javaClass.simpleName
            }

            override fun onFinished() {
                if (mine != number) return
                this@EntryPointsPanel.indicator = null
                fill()
            }
        }.also { task ->
            val running = BackgroundableProcessIndicator(task)
            indicator = running
            describe()
            ProgressManager.getInstance().runProcessWithProgressAsynchronously(task, running)
        }
    }

    // ---- showing them ----

    private fun fill() {
        val list = list
        rows = list?.let { EntryPointsTree.build(it, marks, filter, repositories()) }.orEmpty()
        val selected = selectedRow()?.entry?.method?.key
        filling = true
        try {
            root.removeAllChildren()
            rows.forEach { group -> root.add(RowNode(group).also { node -> group.children.forEach { node.add(RowNode(it)) } }) }
            (tree.model as DefaultTreeModel).reload()
            for (node in groupNodes()) if (filter.isNotBlank() || node.row.kind !in closed) tree.expandPath(TreePath(node.path))
        } finally {
            filling = false
        }
        if (selected != null) groupNodes().flatMap { it.children().asSequence().filterIsInstance<RowNode>() }.firstOrNull { it.row.entry?.method?.key == selected }?.let {
            val path = TreePath(it.path)
            if (tree.isExpanded(path.parentPath)) tree.selectionPath = path
        }
        describe()
    }

    private fun groupNodes(): Sequence<RowNode> = root.children().asSequence().filterIsInstance<RowNode>()

    /** The name of the repository a file is in, when the project has several; the innermost one when they are nested. */
    private fun repositories(): (String) -> String? {
        val roots = model.repositories()
        if (roots.size < 2) return { null }
        val named = roots.map { FileUtil.toSystemIndependentName(it.toString()).trimEnd('/') + "/" to model.repositoryName(it) }.sortedByDescending { it.first.length }
        return { path -> named.firstOrNull { path.startsWith(it.first) }?.second }
    }

    /** The header, which says also what is being done and what the list may lack. */
    private fun describe() {
        val list = list
        saidOlder = !searching && isOlder()
        title = when {
            list != null -> EntryPointsTree.title(list, rows, filter)
            error != null -> "Couldn't find the entry points: $error"
            searching -> "Finding the entry points…"
            else -> "The entry points are looked for when this tab is opened"
        }
        detail = listOfNotNull(
            "Making the list new…".takeIf { list != null && searching },
            "The code changed since this list was made; Refresh makes it new.".takeIf { saidOlder || projectNew && list != null && !searching },
            "Making it new failed: $error.".takeIf { list != null && error != null },
            "The project is still being imported, so some may be missing.".takeIf { project.service<ProjectImports>().running },
            NOT_SEEN,
        ).joinToString(" ")
        header.text = TreeTabs.header(title, detail)
        tree.emptyText.text = title
        ActivityTracker.getInstance().inc() // the toolbar's buttons are asked again, not only after the next click
    }

    /** The rows that show without unfolding anything. */
    internal fun openRows(): List<String> = (0 until tree.rowCount).map { (tree.getPathForRow(it).lastPathComponent as RowNode).row.label }

    /** Opens or closes the group called [group], as a click on its arrow does. */
    internal fun toggle(group: String) = toggle(TreePath(groupNodes().single { it.row.label == group }.path))

    private fun toggle(path: TreePath) = if (tree.isExpanded(path)) tree.collapsePath(path) else tree.expandPath(path)

    /** Every tree row, folded or not, as the tree draws it. */
    internal fun drawnRows(): List<DrawnRow> = DrawnRows.of(tree, root) { it as SimpleColoredComponent }

    /** For "Copy as Text": the project, the header, a blank line, then the tree, closed groups too; with a filter only what it shows. */
    fun copy() {
        if (list == null) return
        val text = (listOf("Review Buddy: entry points of ${project.name}", title, detail, "") + EntryPointsTree.lines(rows)).joinToString("\n")
        CopyPasteManager.getInstance().setContents(StringSelection(text))
    }

    // ---- gestures and toolbar ----

    /** Double-click or Enter on [row]: its method, where it is now. A group's row opens nothing. */
    internal fun activate(row: EntryPointsRow) {
        val method = row.entry?.method ?: return
        // Gone since: the place it was
        find(method, { it?.let(CallTargets::node) ?: method }) { open(it) }
    }

    /** Draws [row]'s method on the "Flow from here" tab. */
    internal fun flowFromHere(row: EntryPointsRow) {
        val method = row.entry?.method ?: return
        find(method, { it }) { found -> found?.takeIf(PsiMethod::isValid)?.let(draw) }
    }

    private fun <T> find(method: MethodNode, read: (PsiMethod?) -> T, then: (T) -> Unit) {
        ReadAction.nonBlocking(Callable { listOf(read(ProjectEntryPoints(project).locate(method))) })
            .inSmartMode(project)
            .expireWith(this)
            .finishOnUiThread(ModalityState.defaultModalityState()) { then(it.single()) }
            .submit(AppExecutorUtil.getAppExecutorService())
    }

    private fun selectedRow(): EntryPointsRow? = (tree.lastSelectedPathComponent as? RowNode)?.row

    private fun installGestures() {
        val open = { node: DefaultMutableTreeNode -> (node as? RowNode)?.row?.takeIf { it.entry != null }?.let(::activate) != null }
        TreeTabs.openWith(tree, doubleClick = open, enter = open)
        tree.addTreeExpansionListener(object : TreeExpansionListener {
            override fun treeExpanded(event: TreeExpansionEvent) = moved(event) { closed -= it }
            override fun treeCollapsed(event: TreeExpansionEvent) = moved(event) { closed += it }
        })
        tree.addMouseListener(object : PopupHandler() {
            override fun invokePopup(comp: Component, x: Int, y: Int) {
                val path = tree.getPathForLocation(x, y) ?: return
                tree.selectionPath = path
                if (selectedRow()?.entry == null) return
                ActionManager.getInstance().createActionPopupMenu("ReviewBuddy.EntryPoints", DefaultActionGroup(openAction, flowAction)).component.show(comp, x, y)
            }
        })
    }

    private fun moved(event: TreeExpansionEvent, note: (EntryPointKind) -> Unit) {
        if (filling || filter.isNotBlank()) return
        (event.path.lastPathComponent as? RowNode)?.row?.takeIf { it.entry == null }?.let { note(it.kind) }
    }

    private fun onRow(text: String, description: String, icon: javax.swing.Icon, what: (EntryPointsRow) -> Unit) = object : DumbAwareAction(text, description, icon) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = selectedRow()?.entry != null
        }
        override fun actionPerformed(e: AnActionEvent) {
            selectedRow()?.let(what)
        }
    }

    private fun toolbarActions(): DefaultActionGroup {
        val expander = DefaultTreeExpander(tree)
        val actions = CommonActionsManager.getInstance()
        return DefaultActionGroup(
            object : DumbAwareAction("Refresh", "Look for the entry points again", AllIcons.Actions.Refresh) {
                override fun actionPerformed(e: AnActionEvent) = refresh()
            },
            openAction,
            flowAction,
            actions.createExpandAllAction(expander, tree),
            actions.createCollapseAllAction(expander, tree),
            object : DumbAwareAction("Copy as Text", "Copy the list as plain text", AllIcons.Actions.Copy) {
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = list != null
                }
                override fun actionPerformed(e: AnActionEvent) = copy()
            },
        )
    }

    // ---- tree nodes and rendering ----

    /** Speed search matches its text, and Ctrl+C copies it. */
    private class RowNode(val row: EntryPointsRow) : DefaultMutableTreeNode(row) {
        override fun toString() = listOf(row.label, row.mark, row.detail).filter(String::isNotEmpty).joinToString(" · ")
    }

    private class Renderer : ColoredTreeCellRenderer() {
        override fun customizeCellRenderer(tree: JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean) {
            val shown = (value as? RowNode)?.row ?: return
            icon = if (shown.entry == null) null else AllIcons.Nodes.Method
            append(shown.label, if (shown.entry == null) SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES else shown.change?.let(ChangeStyle::attributes) ?: SimpleTextAttributes.REGULAR_ATTRIBUTES)
            if (shown.mark.isNotEmpty()) append("  ${shown.mark}", ChangeStyle.OUTDATED) // first: a narrow window cuts off the end
            if (shown.detail.isNotEmpty()) append("  ${shown.detail}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            toolTipText = plainTooltip(value.toString())
        }
    }

    private companion object {
        val LOG = logger<EntryPointsPanel>()

        /** How long the project's modules and libraries must rest before the list is made again. */
        const val QUIET_MILLIS = 2_000

        const val NOT_SEEN = "Not seen: routes built at run time (a RouterFunction, a gateway's configuration), calls by reflection, callers in other repositories, " +
            "and code that isn't Java. Not listed: other methods only a library calls, such as a filter's; Flows shows those."
    }
}
