package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.CommonActionsManager
import com.intellij.ide.DefaultTreeExpander
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.components.service
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.ui.CheckboxTree
import com.intellij.ui.CheckboxTreeBase
import com.intellij.ui.CheckboxTreeListener
import com.intellij.ui.CheckedTreeNode
import com.intellij.ui.ColorUtil
import com.intellij.ui.DoubleClickListener
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.tree.TreeUtil
import io.github.ravivarmachaluvadi.reviewbuddy.hints.GuideItem
import io.github.ravivarmachaluvadi.reviewbuddy.hints.ReviewGuide
import io.github.ravivarmachaluvadi.reviewbuddy.hints.ReviewGuides
import io.github.ravivarmachaluvadi.reviewbuddy.review.ReviewState
import java.awt.BorderLayout
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.ToolTipManager
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel

/**
 * The Hints tab: the branch's risk hints grouped by rule, each group with why it matters (double-click a hint to open its
 * code), then the team's review guide (`REVIEW_GUIDE.md` or `.reviewbuddy/guide.md`) as tick boxes. Guide ticks are kept
 * per branch in the workspace file ([ReviewState]); the guide is read again whenever it is saved.
 *
 * @param go where a double-clicked hint goes; by default the editor (tests pass their own)
 */
class HintsPanel(
    private val project: Project,
    private val model: BranchReviewModel,
    private val go: ((ReviewSnapshot.Ready, HintTarget) -> Unit)? = null,
) : SimpleToolWindowPanel(true, true), Disposable {

    private val header = JBLabel().apply { border = JBUI.Borders.empty(6, 8) }
    private val root = CheckedTreeNode()
    private val tree = CheckboxTree(Renderer(), root, CheckboxTreeBase.CheckPolicy(false, false, false, false)).apply {
        isRootVisible = false
        showsRootHandles = true
        toggleClickCount = 0 // double-click opens code; groups toggle in our own handler
    }
    private val navigator = CodeNavigator(project)
    private val reviews = project.service<ReviewState>()

    private var ready: ReviewSnapshot.Ready? = null
    private var guide: ReviewGuide? = null
    private var disposed = false

    /** What the tree shows, as plain data. */
    internal var rows: List<HintsRow> = emptyList()
        private set

    /** The header's first line, e.g. "5 risk hints · checklist 2 of 7 ticked". */
    internal var title: String = ""
        private set

    init {
        setContent(JPanel(BorderLayout()).apply {
            add(header, BorderLayout.NORTH)
            add(ScrollPaneFactory.createScrollPane(tree), BorderLayout.CENTER)
        })
        toolbar = ActionManager.getInstance().createActionToolbar("ReviewBuddy.Hints", toolbarActions(), true).also {
            it.targetComponent = this
        }.component
        ToolTipManager.sharedInstance().registerComponent(tree) // long hints are cut off in a narrow window

        tree.addCheckboxTreeListener(object : CheckboxTreeListener {
            override fun nodeStateChanged(node: CheckedTreeNode) = ticked(node)

            // The tick-box tree reports double-clicks on its tick-box rows here, not to mouse listeners
            override fun mouseDoubleClicked(node: CheckedTreeNode) {
                (node.userObject as? HintsRow)?.let(::activate)
            }
        })
        installOpenGestures()

        // The guide was saved, created or deleted: show it again, keeping the ticks of the points that are still there
        project.messageBus.connect(this).subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun after(events: List<VFileEvent>) {
                if (ready == null) return
                // By the end of the path only: the repository's own path may be spelt differently (8.3 short names on
                // Windows). A guide saved in another repository costs one small re-read that changes nothing.
                if (events.none { event -> guideEnds.any { event.path.endsWith(it, ignoreCase = true) } }) return
                ApplicationManager.getApplication().invokeLater({ if (!disposed) reloadGuide() }, ModalityState.any())
            }
        })
        model.addListener(this, ::show)
    }

    override fun dispose() {
        disposed = true
    }

    internal fun show(snapshot: ReviewSnapshot) {
        when (snapshot) {
            ReviewSnapshot.Comparing -> setHeader("Comparing with the base branch…", "")
            is ReviewSnapshot.Message -> {
                ready = null
                guide = null
                setRows(emptyList())
                setHeader(snapshot.title, snapshot.detail)
                tree.emptyText.text = snapshot.title
            }
            is ReviewSnapshot.Ready -> {
                val before = ready
                val nextGuide = ReviewGuides.find(snapshot.root)
                ready = snapshot
                // Each refresh sends the same hints again with the flows: keep the tree (and what is folded) when nothing changed
                val same = before != null && before.hints === snapshot.hints && before.hintError == snapshot.hintError &&
                    before.map.diff.branch == snapshot.map.diff.branch && nextGuide == guide
                guide = nextGuide
                if (same) applyTicks() else redraw()
            }
        }
    }

    /** The tree as text, with the ticks as they are drawn. */
    internal fun lines(): List<String> {
        val ticked = tickNodes().filter { it.isChecked }.map { it.item.key }.toSet()
        return HintsTree.lines(rows, ticked::contains)
    }

    /** Every tree row, folded or not, as the tree draws it (the text part, without the tick box). */
    internal fun drawnRows(): List<DrawnRow> = DrawnRows.of(tree, root) { (tree.cellRenderer as CheckboxTree.CheckboxTreeCellRenderer).textRenderer }

    /** Ticks or unticks a guide point as a click on its box does. */
    internal fun setTicked(key: String, ticked: Boolean) {
        val node = tickNodes().firstOrNull { it.item.key == key } ?: error("no guide point $key")
        tree.setNodeState(node, ticked)
    }

    /** Double-click or Enter on [row]: a hint opens its code; other rows do nothing here. */
    internal fun activate(row: HintsRow) {
        val ready = ready ?: return
        val hint = row.hint ?: return
        val target = HintsTree.target(hint, ready.root, ready.map)
        go?.invoke(ready, target) ?: open(ready, target)
    }

    private fun open(ready: ReviewSnapshot.Ready, target: HintTarget) = when (target) {
        is HintTarget.Member -> navigator.open(ready, target.review, target.member, lineOffset = target.lineOffset)
        is HintTarget.Line -> navigator.openLine(FileUtil.toSystemIndependentName(target.path.toString()), target.line)
        is HintTarget.Diff -> navigator.showDiff(ready, target.review, null)
    }

    private fun showDiff(row: HintsRow) {
        val ready = ready ?: return
        val hint = row.hint ?: return
        val review = ready.map.files.firstOrNull { it.file.path == hint.path } ?: return
        navigator.showDiff(ready, review, hint.member)
    }

    private fun reloadGuide() {
        val ready = ready ?: return
        val next = ReviewGuides.find(ready.root)
        if (next == guide) return
        guide = next
        redraw()
    }

    private fun redraw() {
        val ready = ready ?: return
        setRows(HintsTree.build(ready.hints, ready.hintError, guide, ready.map.sameEdits))
        applyTicks()
    }

    private fun setRows(rows: List<HintsRow>) {
        this.rows = rows
        root.removeAllChildren()
        rows.forEach { root.add(node(it)) }
        (tree.model as DefaultTreeModel).reload()
        if (count(rows) <= EXPAND_ALL_UP_TO) TreeUtil.expandAll(tree) else TreeUtil.expand(tree, 1)
    }

    private fun node(row: HintsRow): DefaultMutableTreeNode {
        val node = row.guideItem?.let { TickNode(row, it) } ?: RowNode(row)
        row.children.forEach { node.add(node(it)) }
        return node
    }

    private fun count(rows: List<HintsRow>): Int = rows.sumOf { 1 + count(it.children) }

    private fun tickNodes(): List<TickNode> = TreeUtil.treeNodeTraverser(root).filterIsInstance<TickNode>().toList()

    // ---- ticks ----

    /** The user ticked or unticked a guide point. */
    private fun ticked(node: CheckedTreeNode) {
        val item = (node as? TickNode)?.item ?: return
        val branch = ready?.map?.diff?.branch ?: return
        if (node.isChecked) reviews.tickGuide(branch, item.key) else reviews.untickGuide(branch, item.key)
        updateHeader()
    }

    private fun applyTicks() {
        val branch = ready?.map?.diff?.branch ?: return
        tickNodes().forEach { it.isChecked = reviews.isGuideTicked(branch, it.item.key) }
        tree.repaint()
        updateHeader()
    }

    private fun updateHeader() {
        val ready = ready ?: return
        val branch = ready.map.diff.branch
        val ticked = guide?.items.orEmpty().count { reviews.isGuideTicked(branch, it.key) }
        setHeader(
            HintsTree.header(ready.hints, ready.hintError, guide, ticked),
            "Double-click a hint to open its code. Ticks are kept for $branch only, in this IDE.",
        )
    }

    private fun setHeader(title: String, detail: String) {
        this.title = title
        header.text = html(title, detail)
    }

    // ---- gestures and toolbar ----

    private fun selectedRow(): HintsRow? = (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? HintsRow

    private fun installOpenGestures() {
        object : DoubleClickListener() {
            override fun onDoubleClick(event: MouseEvent): Boolean {
                val path = tree.getPathForLocation(event.x, event.y) ?: return false
                val row = (path.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? HintsRow ?: return false
                if (row.hint == null) {
                    if (tree.isExpanded(path)) tree.collapsePath(path) else tree.expandPath(path)
                } else {
                    activate(row)
                }
                return true
            }
        }.installOn(tree)
        tree.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ENTER) selectedRow()?.takeIf { it.hint != null }?.let { activate(it); e.consume() }
            }
        })
    }

    private fun toolbarActions(): DefaultActionGroup {
        val expander = DefaultTreeExpander(tree)
        val actions = CommonActionsManager.getInstance()
        return DefaultActionGroup(
            object : DumbAwareAction("Refresh", "Compare the branch with its base again and read the review guide again", AllIcons.Actions.Refresh) {
                override fun actionPerformed(e: AnActionEvent) = model.refresh()
            },
            object : DumbAwareAction("Show Diff Against Base", "Compare the selected hint's file with the branch point", AllIcons.Actions.Diff) {
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = selectedRow()?.hint != null
                }
                override fun actionPerformed(e: AnActionEvent) {
                    selectedRow()?.let(::showDiff)
                }
            }.also { it.registerCustomShortcutSet(ActionManager.getInstance().getAction("Diff.ShowDiff").shortcutSet, this) },
            object : DumbAwareAction("Open in Editor", "Open the code the selected hint is about", AllIcons.Actions.EditSource) {
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = selectedRow()?.hint != null
                }
                override fun actionPerformed(e: AnActionEvent) {
                    selectedRow()?.let(::activate)
                }
            }.also { it.registerCustomShortcutSet(ActionManager.getInstance().getAction("EditSource").shortcutSet, this) },
            actions.createExpandAllAction(expander, tree),
            actions.createCollapseAllAction(expander, tree),
        )
    }

    // ---- tree nodes and rendering ----

    /** A point of the review guide: has a tick box. Speed search matches its text. */
    private class TickNode(val row: HintsRow, val item: GuideItem) : CheckedTreeNode(row) {
        init {
            isChecked = false
        }

        override fun toString() = row.label
    }

    /** A rule, a hint, a note or a heading: no tick box. */
    private class RowNode(val row: HintsRow) : DefaultMutableTreeNode(row) {
        override fun toString() = row.label
    }

    private inner class Renderer : CheckboxTree.CheckboxTreeCellRenderer(true, false) {
        override fun customizeRenderer(tree: JTree?, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean) {
            val hintsRow = (value as? DefaultMutableTreeNode)?.userObject as? HintsRow ?: return
            val text = textRenderer
            val hint = hintsRow.hint
            when {
                hintsRow.kind != null -> {
                    text.icon = AllIcons.General.Warning
                    text.append(hintsRow.label, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                }
                hint != null -> {
                    text.icon = hint.member?.let(ChangeStyle::icon) ?: FileTypeManager.getInstance().getFileTypeByFileName(hint.path.substringAfterLast('/')).icon
                    text.append(hintsRow.label, SimpleTextAttributes.REGULAR_ATTRIBUTES)
                }
                hintsRow.note -> text.append(hintsRow.label, SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES)
                hintsRow.guideItem != null -> text.append(hintsRow.label, SimpleTextAttributes.REGULAR_ATTRIBUTES)
                else -> { // the guide's own row and its headings
                    if (hintsRow.detail.isNotEmpty()) text.icon = AllIcons.Actions.ListFiles
                    text.append(hintsRow.label, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                }
            }
            if (hintsRow.detail.isNotEmpty()) text.append("  ${hintsRow.detail}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            toolTipText = plainTooltip(listOf(hintsRow.label, hintsRow.detail).filter(String::isNotEmpty).joinToString(" · "))
        }
    }

    private companion object {
        const val EXPAND_ALL_UP_TO = 300

        /** How a guide's path ends, as the file system reports it in a change event. */
        val guideEnds = ReviewGuides.PATHS.map { "/$it" }

        /** A bold first line and a grey second one. */
        fun html(title: String, detail: String): String {
            val grey = ColorUtil.toHex(UIUtil.getContextHelpForeground())
            val second = if (detail.isEmpty()) "" else "<br><span style='color:#$grey'>${StringUtil.escapeXmlEntities(detail)}</span>"
            return "<html><b>${StringUtil.escapeXmlEntities(title)}</b>$second</html>"
        }
    }
}
