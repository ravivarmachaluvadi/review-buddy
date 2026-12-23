package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.CommonActionsManager
import com.intellij.ide.DefaultTreeExpander
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DataSink
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.CheckboxTree
import com.intellij.ui.CheckboxTreeBase
import com.intellij.ui.CheckboxTreeListener
import com.intellij.ui.CheckedTreeNode
import com.intellij.ui.ColorUtil
import com.intellij.ui.DoubleClickListener
import com.intellij.ui.JBColor
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.tree.TreeUtil
import io.github.ravivarmachaluvadi.reviewbuddy.changes.EditGroup
import io.github.ravivarmachaluvadi.reviewbuddy.changes.FileReview
import io.github.ravivarmachaluvadi.reviewbuddy.changes.OverviewText
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.MermaidGenerator
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.MermaidText
import io.github.ravivarmachaluvadi.reviewbuddy.graph.EntryPoint
import io.github.ravivarmachaluvadi.reviewbuddy.graph.EntryPointKind
import io.github.ravivarmachaluvadi.reviewbuddy.graph.Flow
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowMap
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowText
import io.github.ravivarmachaluvadi.reviewbuddy.graph.NoEntryPoint
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ReadingItem
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ReadingSection
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ReadingStep
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ReadingSteps
import io.github.ravivarmachaluvadi.reviewbuddy.graph.withoutSimpleCalls
import io.github.ravivarmachaluvadi.reviewbuddy.review.ReviewState
import org.jetbrains.annotations.TestOnly
import java.awt.BorderLayout
import java.awt.datatransfer.StringSelection
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

/**
 * The Flows tab: the effort score and "x of y reviewed" at the top, then the flows (entry point → steps → changed
 * methods, with what they call), the changes on no flow and the tests. Each changed member has a Reviewed tick box.
 *
 * The ticks are the Tour's too ([BranchReviewModel.ticks]): a tick is saved with a fingerprint of the member's code, and
 * a tick whose code changed since shows unticked, with "changed since you ticked it" in front of the name.
 */
class FlowsPanel(private val project: Project, private val model: BranchReviewModel) : SimpleToolWindowPanel(true, true), Disposable {

    private val header = JBLabel().apply { border = JBUI.Borders.empty(6, 8) }
    private val root = CheckedTreeNode()
    private val tree = CheckboxTree(Renderer(), root, CheckboxTreeBase.CheckPolicy(false, false, false, false)).apply {
        isRootVisible = false
        showsRootHandles = true
        toggleClickCount = 0 // double-click opens code; sections toggle in our own handler
    }
    private val navigator = CodeNavigator(project)
    private val ticks = model.ticks

    /** "Show simple calls": getters, setters, builder steps and the like, hidden by default. Shared with the Diagram tab. */
    private var showSimpleCalls: Boolean
        get() = model.showSimpleCalls
        set(value) {
            model.showSimpleCalls = value
        }

    private var ready: ReviewSnapshot.Ready? = null
    private var flows: FlowMap? = null

    /** The reading order in steps, a same-edit group as one: what "x of y reviewed" counts. */
    private var steps: List<ReadingStep> = emptyList()

    private val groups: List<EditGroup> get() = ready?.map?.sameEdits.orEmpty()

    /** "3 of 14 reviewed", as the header shows it. */
    internal var progress: String = ""
        private set

    init {
        setContent(JPanel(BorderLayout()).apply {
            add(header, BorderLayout.NORTH)
            add(ScrollPaneFactory.createScrollPane(tree), BorderLayout.CENTER)
        })
        toolbar = ActionManager.getInstance().createActionToolbar("ReviewBuddy.Flows", toolbarActions(), true).also {
            it.targetComponent = this
        }.component

        tree.addCheckboxTreeListener(object : CheckboxTreeListener {
            override fun nodeStateChanged(node: CheckedTreeNode) = ticked(node)

            // The tick-box tree takes double-clicks on its tick-box rows and reports them here, not to mouse listeners
            override fun mouseDoubleClicked(node: CheckedTreeNode) {
                (node.userObject as? FlowsRow)?.let(::open)
            }
        })
        installOpenGestures()
        // The Diagram tab shows the flow picked here
        tree.addTreeSelectionListener { selectedFlow()?.let { model.selectedFlow = it } }

        ticks.addListener(this) { applyTicks() }
        model.addListener(this, ::show)
    }

    override fun dispose() = Unit

    private fun show(snapshot: ReviewSnapshot) {
        when (snapshot) {
            is ReviewSnapshot.Comparing -> header.text = "Comparing with the base branch…"
            is ReviewSnapshot.Message -> showEmpty(null, snapshot.title, snapshot.detail)
            is ReviewSnapshot.Ready -> {
                val found = snapshot.flows
                when {
                    found == null -> showEmpty(snapshot, snapshot.flowError ?: "Finding the flows…", if (snapshot.flowError == null) "This waits until IntelliJ has finished indexing." else "")
                    found !== flows -> showFlows(snapshot, found)
                    // The project's import began or ended: the rows stay as they are
                    snapshot.importing != ready?.importing -> {
                        ready = snapshot
                        updateHeader()
                    }
                }
            }
        }
    }

    private fun showEmpty(ready: ReviewSnapshot.Ready?, title: String, detail: String) {
        this.ready = ready
        flows = null
        steps = emptyList()
        setRows(emptyList())
        header.text = html(title, detail)
        header.toolTipText = null
        tree.emptyText.text = title
    }

    private fun showFlows(ready: ReviewSnapshot.Ready, found: FlowMap) {
        this.ready = ready
        flows = found
        steps = ReadingSteps.of(found, groups)
        setRows(FlowsTree.build(found, showSimpleCalls, groups))
        tree.emptyText.text = if (found.readingOrder.isEmpty()) OverviewText.counts(ready.map) else ""
        applyTicks()
    }

    private fun setRows(rows: List<FlowsRow>) {
        root.removeAllChildren()
        rows.forEach { root.add(node(it)) }
        (tree.model as DefaultTreeModel).reload()
        // A big branch starts with only its flows and sections showing
        if (count(rows) <= EXPAND_ALL_UP_TO) TreeUtil.expandAll(tree) else TreeUtil.expand(tree, 1)
        // In a long section the classes come first, folded: a flat list of a hundred changes says little (phase 6a)
        TreeUtil.treeNodeTraverser(root).filterIsInstance<RowNode>()
            .filter { it.row.file != null && ((it.parent as? RowNode)?.row?.changes ?: 0) > CLASSES_OPEN_UP_TO }
            .forEach { tree.collapsePath(TreePath(it.path)) }
    }

    private fun node(row: FlowsRow): DefaultMutableTreeNode {
        val node = when {
            row.item != null -> TickNode(row)
            row.group != null -> GroupNode(row)
            else -> RowNode(row)
        }
        row.children.forEach { node.add(node(it)) }
        return node
    }

    private fun count(rows: List<FlowsRow>): Int = rows.sumOf { 1 + count(it.children) }

    // ---- ticks ----

    /** The user clicked a tick box (or pressed Space on it). A same-edit group's box ticks or unticks all its members. */
    private fun ticked(node: CheckedTreeNode) {
        val keys = (node.userObject as? FlowsRow)?.tickKeys.orEmpty()
        if (keys.isEmpty()) return
        if (node.isChecked) ticks.tick(keys.filterNot(ticks::isTicked)) else ticks.untick(keys)
    }

    /** Shows the shared ticks: after any tick, here or in the Tour, and after the fingerprints are taken again. */
    private fun applyTicks() {
        if (flows == null) return
        TreeUtil.treeNodeTraverser(root).forEach { node ->
            when (node) {
                is TickNode -> node.isChecked = ticks.isTicked(node.row.item!!.member.key)
                is GroupNode -> node.isChecked = ticks.allTicked(node.row.tickKeys)
            }
        }
        tree.repaint()
        updateHeader()
    }

    private fun isOutdated(item: ReadingItem): Boolean = ticks.isOutdated(item.member.key)

    /** Steps reviewed, as the Tour counts them: a same-edit group is one, reviewed when all its members are ticked. */
    private fun progressText(): String = ReviewState.progressText(steps.count { ticks.allTicked(it.keys) }, steps.size)

    private fun updateHeader() {
        val found = flows ?: return
        progress = progressText()
        val note = if (ready?.importing == true) "The project is still being imported, so flows may be missing." else ""
        header.text = html("Effort ${found.effort.score} of 5 · $progress", found.effort.breakdown, note)
        header.toolTipText = found.effort.breakdown
    }

    private fun tickNode(key: String): TickNode? =
        TreeUtil.treeNodeTraverser(root).filterIsInstance<TickNode>().firstOrNull { it.row.item!!.member.key == key }

    /** Whether [key]'s box shows ticked. */
    internal fun isTicked(key: String): Boolean = tickNode(key)?.isChecked == true

    /** Every tree row, folded or not, as the tree draws it (the text part, without the tick box). */
    internal fun drawnRows(): List<DrawnRow> = DrawnRows.of(tree, root) { (tree.cellRenderer as CheckboxTree.CheckboxTreeCellRenderer).textRenderer }

    /** Clicks [key]'s box, as the reviewer does. */
    internal fun setTicked(key: String, checked: Boolean) {
        tickNode(key)?.let { tree.setNodeState(it, checked) }
    }

    private fun groupNode(group: EditGroup): GroupNode? =
        TreeUtil.treeNodeTraverser(root).filterIsInstance<GroupNode>().firstOrNull { it.row.group == group }

    /** Whether [group]'s box shows ticked. */
    internal fun isGroupTicked(group: EditGroup): Boolean = groupNode(group)?.isChecked == true

    /** Clicks [group]'s box, as the reviewer does. */
    internal fun setGroupTicked(group: EditGroup, checked: Boolean) {
        groupNode(group)?.let { tree.setNodeState(it, checked) }
    }

    // ---- open and diff ----

    private fun selectedRow(): FlowsRow? = (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? FlowsRow

    private fun reviewOf(item: ReadingItem): FileReview? = ready?.map?.files?.firstOrNull { it.file.path == item.path }

    /**
     * A changed member's row opens the member; a same-edit group's, its first member with the group's own edit. Any other
     * row opens its method; a changed one (a method no longer called may be one) through the change map, so a deleted
     * method shows its diff.
     */
    private fun open(row: FlowsRow) {
        val ready = ready ?: return
        val item = row.item ?: row.lead ?: row.method?.let { method -> flows?.readingOrder?.firstOrNull { it.member.key == method.key } }
        if (item != null) {
            reviewOf(item)?.let { navigator.open(ready, it, item.member) }
        } else {
            row.method?.let(navigator::open)
        }
    }

    private fun showDiff(row: FlowsRow) {
        val ready = ready ?: return
        val item = row.item ?: row.lead ?: return
        reviewOf(item)?.let { navigator.showDiff(ready, it, item.member) }
    }

    private fun installOpenGestures() {
        object : DoubleClickListener() {
            override fun onDoubleClick(event: MouseEvent): Boolean {
                val path = tree.getPathForLocation(event.x, event.y) ?: return false
                val row = (path.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? FlowsRow ?: return false
                if (row.item == null && row.method == null) {
                    if (tree.isExpanded(path)) tree.collapsePath(path) else tree.expandPath(path)
                } else {
                    open(row)
                }
                return true
            }
        }.installOn(tree)
        tree.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ENTER) selectedRow()?.let { open(it); e.consume() }
            }
        })
    }

    private fun toolbarActions(): DefaultActionGroup {
        val expander = DefaultTreeExpander(tree)
        val actions = CommonActionsManager.getInstance()
        val actionManager = ActionManager.getInstance()
        return DefaultActionGroup(
            object : DumbAwareAction("Refresh", "Compare the branch with its base again", AllIcons.Actions.Refresh) {
                override fun actionPerformed(e: AnActionEvent) = model.refresh()
            },
            object : DumbAwareAction("Show Diff Against Base", "Compare the selected change with the branch point", AllIcons.Actions.Diff) {
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = selectedRow()?.let { it.item ?: it.lead } != null
                }
                override fun actionPerformed(e: AnActionEvent) {
                    selectedRow()?.let(::showDiff)
                }
            }.also { it.registerCustomShortcutSet(ActionManager.getInstance().getAction("Diff.ShowDiff").shortcutSet, this) },
            object : DumbAwareAction("Open in Editor", "Open the selected method", AllIcons.Actions.EditSource) {
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = selectedRow()?.let { it.item != null || it.lead != null || it.removed?.deleted == true || it.method?.outsideProject == false } == true
                }
                override fun actionPerformed(e: AnActionEvent) {
                    selectedRow()?.let(::open)
                }
            }.also { it.registerCustomShortcutSet(ActionManager.getInstance().getAction("EditSource").shortcutSet, this) },
            actions.createExpandAllAction(expander, tree),
            actions.createCollapseAllAction(expander, tree),
            object : ToggleAction("Show Simple Calls", "Show getters, setters, builder steps, exception constructors and result holders", AllIcons.Actions.ToggleVisibility), DumbAware {
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
                override fun isSelected(e: AnActionEvent) = showSimpleCalls
                override fun setSelected(e: AnActionEvent, state: Boolean) {
                    showSimpleCalls = state
                    redraw()
                }
            },
            DefaultActionGroup("Copy as Mermaid", true).apply {
                templatePresentation.description = "Copy the selected flow as a Mermaid diagram, e.g. to open in Flow Lens or paste into a pull request"
                templatePresentation.icon = AllIcons.FileTypes.Diagram
                add(object : DumbAwareAction("Flowchart", "Copy the selected flow as a Mermaid flowchart", null) {
                    override fun getActionUpdateThread() = ActionUpdateThread.EDT
                    override fun update(e: AnActionEvent) {
                        e.presentation.isEnabled = selectedFlow() != null
                    }
                    override fun actionPerformed(e: AnActionEvent) {
                        selectedFlow()?.let { copy(MermaidGenerator.flowchart(it, showSimpleCalls).source) }
                    }
                })
                add(object : DumbAwareAction("Sequence Diagram", "Copy the selected flow as a Mermaid sequence diagram (in parts when it is wide)", null) {
                    override fun getActionUpdateThread() = ActionUpdateThread.EDT
                    override fun update(e: AnActionEvent) {
                        e.presentation.isEnabled = selectedFlow() != null
                    }
                    override fun actionPerformed(e: AnActionEvent) {
                        selectedFlow()?.let { copy(MermaidText.sequence(MermaidGenerator.sequence(it, showSimpleCalls))) }
                    }
                })
            },
            object : DumbAwareAction("Copy as Text", "Copy the flows, ticks and effort as plain text, e.g. for a pull request comment", AllIcons.Actions.Copy) {
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = flows != null
                }
                override fun actionPerformed(e: AnActionEvent) {
                    copyText()?.let(::copy)
                }
            },
            // Other plugins' actions for the selected flow; empty without one
            actionManager.getAction(SelectedFlow.ACTIONS),
        )
    }

    /** Tells the toolbar's actions, other plugins' too, which flow is selected. */
    override fun uiDataSnapshot(sink: DataSink) {
        super.uiDataSnapshot(sink)
        val ready = ready ?: return
        val flow = selectedFlow()
        val item = selectedOffFlow()
        val step = flow?.root ?: item?.let { flows?.offFlow?.get(it.member.key) } ?: return
        sink[SelectedFlow.KEY] = SelectedFlow(
            ready.root,
            ready.map,
            (flow ?: Flow(EntryPoint(EntryPointKind.METHOD, step.method.display), step)).copy(root = if (showSimpleCalls) step else step.withoutSimpleCalls()),
            reachedFrom = when {
                flow != null -> null
                ready.importing -> FlowText.NOT_FOUND_YET
                else -> item?.note?.let { "${NoEntryPoint.NOT_REACHED}: $it" }
            },
        )
    }

    /** The change "Not on any flow" the selected row is, or is under (a call it no longer makes); null on a flow. */
    private fun selectedOffFlow(): ReadingItem? =
        generateSequence(tree.lastSelectedPathComponent as? DefaultMutableTreeNode) { it.parent as? DefaultMutableTreeNode }
            .firstNotNullOfOrNull { (it.userObject as? FlowsRow)?.item }?.takeIf { it.section == ReadingSection.NO_FLOW }

    private fun copy(text: String) = CopyPasteManager.getInstance().setContents(StringSelection(text))

    /** Shows the flows again, with or without simple calls; the ticks stay as they were. */
    private fun redraw() {
        val found = flows ?: return
        setRows(FlowsTree.build(found, showSimpleCalls, groups))
        applyTicks()
    }

    /** The flow the selected row sits in, if any. */
    private fun selectedFlow(): Flow? {
        val found = flows ?: return null
        var node = tree.lastSelectedPathComponent as? DefaultMutableTreeNode
        while (node != null) {
            val row = node.userObject as? FlowsRow
            if (row?.entryPoint != null) return found.flows.firstOrNull { it.entryPoint == row.entryPoint && it.root.method.key == row.method?.key }
            node = node.parent as? DefaultMutableTreeNode
        }
        return null
    }

    /** What the tab shows, as text (null while there are no flows). Uses the ticks as they are drawn now. */
    private fun copyText(): String? {
        val found = flows ?: return null
        val diff = ready?.map?.diff ?: return null
        val ticked = TreeUtil.treeNodeTraverser(root).filterIsInstance<TickNode>().filter { it.isChecked }.map { it.row.item!!.member.key }.toSet()
        val stale = found.readingOrder.filter(::isOutdated).map { it.member.key }.toSet()
        return FlowsTree.text(diff.branch, diff.base, found.effort, progressText(), FlowsTree.build(found, showSimpleCalls, groups), ticked::contains, stale::contains)
    }

    /** Selects the first row with [label], as a click on it does. */
    @TestOnly
    internal fun select(label: String) {
        val node = TreeUtil.treeNodeTraverser(root).filterIsInstance<DefaultMutableTreeNode>().first { (it.userObject as? FlowsRow)?.label == label }
        TreeUtil.selectNode(tree, node)
    }

    /** The two or three lines above the tree, as HTML. */
    @get:TestOnly
    internal val headerText: String get() = header.text

    /** The rows in sight without opening any, top to bottom. */
    @TestOnly
    internal fun visibleLabels(): List<String> =
        (0 until tree.rowCount).mapNotNull { ((tree.getPathForRow(it).lastPathComponent as? DefaultMutableTreeNode)?.userObject as? FlowsRow)?.label }

    // ---- tree nodes and rendering ----

    /** A changed member: has a tick box. Speed search matches its label. */
    private class TickNode(val row: FlowsRow) : CheckedTreeNode(row) {
        init {
            isChecked = false
        }

        override fun toString() = row.label
    }

    /** A same-edit group: its tick box ticks every member under it, and shows ticked when all of them are. */
    private class GroupNode(val row: FlowsRow) : CheckedTreeNode(row) {
        init {
            isChecked = false
        }

        override fun toString() = row.label
    }

    /** A flow, a section or an unchanged step: no tick box. */
    private class RowNode(val row: FlowsRow) : DefaultMutableTreeNode(row) {
        override fun toString() = row.label
    }

    /** Each box shows its own member only: a parent isn't drawn half-ticked because a method under it is ticked. */
    private inner class Renderer : CheckboxTree.CheckboxTreeCellRenderer(true, false) {
        override fun customizeRenderer(tree: JTree?, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean) {
            val flowsRow = (value as? DefaultMutableTreeNode)?.userObject as? FlowsRow ?: return
            val text = textRenderer
            val item = flowsRow.item
            when {
                flowsRow.group != null -> {
                    // "4. Same edit in 20 methods (2 with other names or values)  removed `x = escape(x);`"
                    text.icon = AllIcons.Actions.GroupBy
                    FlowsTree.pieces(flowsRow, ticks.anyOutdated(flowsRow.tickKeys)).forEach { piece ->
                        text.append(
                            piece.text,
                            when (piece.kind) {
                                FlowsTree.PieceKind.ORDER, FlowsTree.PieceKind.DETAIL -> SimpleTextAttributes.GRAYED_ATTRIBUTES
                                FlowsTree.PieceKind.OUTDATED -> ChangeStyle.OUTDATED
                                FlowsTree.PieceKind.LABEL -> SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES
                            },
                        )
                    }
                }
                flowsRow.entryPoint != null -> {
                    text.icon = AllIcons.Actions.Execute
                    text.append(flowsRow.label, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                    text.append("  ${flowsRow.detail}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                }
                item != null -> {
                    // A method written with @Select is an SQL row here too; every other member as in the other tabs
                    text.icon = if (FlowsTree.isSql(flowsRow)) AllIcons.Nodes.DataTables else ChangeStyle.icon(item.member)
                    // "changed since you ticked it" comes before the name, so a long signature can't push it out of view
                    FlowsTree.pieces(flowsRow, isOutdated(item)).forEach { piece ->
                        text.append(
                            piece.text,
                            when (piece.kind) {
                                FlowsTree.PieceKind.ORDER, FlowsTree.PieceKind.DETAIL -> SimpleTextAttributes.GRAYED_ATTRIBUTES
                                FlowsTree.PieceKind.OUTDATED -> ChangeStyle.OUTDATED
                                FlowsTree.PieceKind.LABEL -> ChangeStyle.attributes(item.member.kind)
                            },
                        )
                    }
                }
                flowsRow.removed != null -> {
                    // "no longer calls ParameterUtils.handleEscapes  deleted on this branch", the method struck through
                    text.icon = AllIcons.Nodes.Method
                    text.append("${FlowsTree.NO_LONGER_CALLS} ", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    text.append(flowsRow.label, ChangeStyle.NO_LONGER_CALLED)
                    if (flowsRow.detail.isNotEmpty()) text.append("  ${flowsRow.detail}", SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES)
                }
                flowsRow.file != null -> {
                    text.icon = if (flowsRow.file.endsWith(".java")) AllIcons.Nodes.Class else FileTypeManager.getInstance().getFileTypeByFileName(flowsRow.file.substringAfterLast('/')).icon
                    text.append(flowsRow.label, SimpleTextAttributes.REGULAR_ATTRIBUTES)
                    text.append("  ${flowsRow.detail}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    toolTipText = plainTooltip(flowsRow.file)
                }
                flowsRow.method == null -> {
                    text.append(flowsRow.label, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                    text.append("  ${flowsRow.detail}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                }
                else -> {
                    // An unchanged SQL step: e.g. the statement that includes a changed fragment
                    text.icon = if (FlowsTree.isSql(flowsRow)) AllIcons.Nodes.DataTables else AllIcons.Nodes.Method
                    val outside = flowsRow.method.outsideProject
                    text.append(flowsRow.label, if (outside) SimpleTextAttributes.GRAYED_ATTRIBUTES else SimpleTextAttributes.REGULAR_ATTRIBUTES)
                    if (flowsRow.detail.isNotEmpty()) text.append("  ${flowsRow.detail}", SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES)
                }
            }
        }
    }

    private companion object {
        const val EXPAND_ALL_UP_TO = 300

        /** How many changes "Not on any flow" or "Tests" may have for its classes to start open. */
        const val CLASSES_OPEN_UP_TO = 20

        /** A bold first line and a grey second one. */
        fun html(title: String, detail: String, note: String = ""): String {
            val grey = ColorUtil.toHex(UIUtil.getContextHelpForeground())
            val second = if (detail.isEmpty()) "" else "<br><span style='color:#$grey'>${StringUtil.escapeXmlEntities(detail)}</span>"
            val third = if (note.isEmpty()) "" else "<br>${StringUtil.escapeXmlEntities(note)}"
            return "<html><b>${StringUtil.escapeXmlEntities(title)}</b>$second$third</html>"
        }
    }
}
