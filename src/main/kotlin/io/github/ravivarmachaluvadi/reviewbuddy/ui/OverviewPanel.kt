package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.actionSystem.ex.ComboBoxAction
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.util.ui.EmptyIcon
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.EditorNotificationPanel
import com.intellij.ui.InlineBanner
import com.intellij.ui.components.labels.LinkLabel
import git4idea.repo.GitRepositoryManager
import io.github.ravivarmachaluvadi.reviewbuddy.settings.CompareSettings
import java.nio.file.Path
import com.intellij.util.ui.UIUtil
import org.jetbrains.annotations.TestOnly
import java.util.concurrent.Future
import javax.swing.JComponent
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.DoubleClickListener
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SimpleColoredComponent
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.tree.TreeUtil
import io.github.ravivarmachaluvadi.reviewbuddy.changes.FileReview
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroup
import io.github.ravivarmachaluvadi.reviewbuddy.changes.OverviewText
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ShortPath
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowText
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import java.awt.BorderLayout
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

/** The items of the Overview's "Compare with" and "Repository" lists (phase 4g-2). */
internal object PickList {

    /**
     * One item, the chosen one ticked by its icon; picking the one already chosen does nothing. A plain action, not a toggle:
     * IntelliJ keeps a list open after a toggle action is clicked, so it stayed open still ticking the old choice (runIde).
     */
    fun item(name: String, selected: Boolean, pick: () -> Unit): AnAction =
        object : DumbAwareAction(name, null, if (selected) AllIcons.Actions.Checked else EmptyIcon.ICON_16) {
            override fun actionPerformed(e: AnActionEvent) {
                if (!selected) pick()
            }
        }

    /**
     * The branches to offer, sorted: not the checked-out branch ([current]: comparing a branch with itself shows nothing),
     * and not a remote's `HEAD`, which only names another of its branches.
     */
    fun branches(local: List<String>, remote: List<String>, current: String?): Pair<List<String>, List<String>> =
        local.filter { it != current }.sorted() to remote.filterNot { it.endsWith("/HEAD") }.sorted()
}

/**
 * The Overview tab: a header with the branch, base and counts; a walkthrough table (one row per changed file); and a
 * tree of importance group → file → class → changed member. Double-click or Enter opens the code; Diff shows it
 * against the branch point. The data comes from [BranchReviewModel], shared with the Flows tab.
 */
class OverviewPanel(private val project: Project, private val model: BranchReviewModel) : SimpleToolWindowPanel(true, true), Disposable {

    // A plain label: a "copyable" JBLabel drew its HTML in black on the dark theme, so the header was invisible
    private val header = JBLabel().apply { border = JBUI.Borders.empty(6, 8) }

    /** Holds the yellow "origin/master is ahead" line when the comparison found one, else nothing. */
    private val remoteAheadHolder = JPanel(BorderLayout()).apply {
        isOpaque = false
        border = JBUI.Borders.empty(6, 8, 0, 8)
        isVisible = false
    }
    private var remoteAheadShown: String? = null
    private var remoteAheadAction: LinkLabel<*>? = null

    private val table = OverviewTable().apply {
        emptyText.text = ReviewBuddyToolWindowFactory.emptyStateText()
    }
    private val treeRoot = DefaultMutableTreeNode()
    private val treeModel = DefaultTreeModel(treeRoot)
    private val tree = Tree(treeModel).apply {
        isRootVisible = false
        showsRootHandles = true
        toggleClickCount = 0 // double-click opens code; groups toggle in our own handler
        cellRenderer = NodeRenderer()
        emptyText.text = ""
    }

    private val actionToolbar = ActionManager.getInstance().createActionToolbar("ReviewBuddy.Overview", toolbarActions(), true).also {
        it.targetComponent = this
    }

    /** The latest toolbar refresh this panel asked for. */
    private var toolbarUpdate: Future<*>? = null

    private val navigator = CodeNavigator(project)
    private var loaded: ReviewSnapshot.Ready? = null
    private var treeSelectedLast = false

    init {
        val splitter = OnePixelSplitter(true, 0.45f).apply {
            firstComponent = ScrollPaneFactory.createScrollPane(table)
            secondComponent = ScrollPaneFactory.createScrollPane(tree)
        }
        setContent(JPanel(BorderLayout()).apply {
            add(JPanel(BorderLayout()).apply {
                isOpaque = false
                add(remoteAheadHolder, BorderLayout.NORTH)
                add(header, BorderLayout.CENTER)
            }, BorderLayout.NORTH)
            add(splitter, BorderLayout.CENTER)
        })
        toolbar = actionToolbar.component

        table.selectionModel.addListSelectionListener { if (table.selectedObject != null) treeSelectedLast = false }
        tree.addTreeSelectionListener { if (tree.selectionPath != null) treeSelectedLast = true }
        installOpenGestures()

        model.addListener(this, ::show)
    }

    override fun dispose() = Unit

    /** The yellow line's text while it shows, else null. */
    internal fun remoteAheadText(): String? = remoteAheadShown

    /** The yellow line's "Compare with origin/master" link while it shows, else null. */
    internal fun remoteAheadLink(): LinkLabel<*>? = remoteAheadAction

    /** The lines above the table, as HTML. */
    @get:TestOnly
    internal val headerText: String get() = header.text

    /** The latest toolbar refresh this panel asked for, for a test to wait on. */
    @get:TestOnly
    internal val toolbarUpdateForTests: Future<*>? get() = toolbarUpdate

    /** The "Compare with" drop-down's text as the toolbar draws it now. */
    @TestOnly
    internal fun compareWithText(): String? =
        UIUtil.findComponentsOfType(actionToolbar.component, ComboBoxAction.ComboBoxButton::class.java)
            .map { it.text }.firstOrNull { it.startsWith("Compare with") }

    /** Every tree row, folded or not, as the tree draws it. */
    internal fun drawnRows(): List<DrawnRow> = DrawnRows.of(tree, treeRoot) { it as SimpleColoredComponent }

    /** The table, for tests that lay it out at a given width. */
    internal fun tableForTests(): OverviewTable = table

    private fun show(snapshot: ReviewSnapshot) {
        showSnapshot(snapshot)
        // "Compare with" and "Repository" name what this snapshot compares. IntelliJ refreshes a toolbar only after input in
        // its window, and a pick in their lists is input in the list's own popup, so the toolbar went on naming the old one
        toolbarUpdate = actionToolbar.updateActionsAsync()
    }

    private fun showSnapshot(snapshot: ReviewSnapshot) {
        when (snapshot) {
            is ReviewSnapshot.Comparing -> header.text = "Comparing with the base branch…"
            is ReviewSnapshot.Message -> showMessage(snapshot.title, snapshot.detail)
            is ReviewSnapshot.Ready -> if (snapshot.map !== loaded?.map) showMap(snapshot) else showHeader(snapshot)
        }
    }

    /** A new change map: header, table and tree. When only the flows arrive, just the header changes. */
    private fun showMap(ready: ReviewSnapshot.Ready) {
        val map = ready.map
        loaded = ready
        showHeader(ready)
        showRemoteAhead(ready)

        val ordered = map.files.sortedWith(compareBy({ it.group.ordinal }, { it.file.path }))
        val grouped = map.sameEdits.flatMap { group -> group.members.map { it.member.key } }.toSet()
        table.show(ordered, grouped, map.shortPaths)
        table.emptyText.text = if (map.files.isEmpty()) OverviewText.counts(map) else ""

        treeRoot.removeAllChildren()
        OverviewTree.build(map).forEach { treeRoot.add(treeNode(it)) }
        treeModel.reload()
        TreeUtil.expandAll(tree)
        // Mechanical changes are safe to skip, so they start folded away
        for (i in 0 until treeRoot.childCount) {
            val groupNode = treeRoot.getChildAt(i) as DefaultMutableTreeNode
            if ((groupNode.userObject as OverviewNode.Group).group == ImportanceGroup.MECHANICAL) tree.collapsePath(TreePath(groupNode.path))
        }
    }

    private fun treeNode(row: OverviewRow): DefaultMutableTreeNode =
        DefaultMutableTreeNode(row.node).apply { row.children.forEach { add(treeNode(it)) } }

    /**
     * Branch and base; the branch's own commits (what it is for, in its authors' words); git's counts, changed methods and
     * where they are (main code or tests), and the entry points that reach them once the flows are found. The tooltip
     * lists every commit with its hash.
     */
    private fun showHeader(ready: ReviewSnapshot.Ready) {
        loaded = ready
        val map = ready.map
        val entryPoints = when {
            map.diff.files.isEmpty() -> ""
            ready.flows != null -> FlowText.entryPoints(ready.flows, importing = ready.importing)
            ready.flowError != null -> ready.flowError
            else -> "Finding entry points…"
        }
        val lines = (listOf(OverviewText.title(map.diff)) + OverviewText.commits(map.diff) +
            listOf(OverviewText.counts(map), OverviewText.methodCounts(map), OverviewText.methodSplit(map), entryPoints))
            .filter(String::isNotEmpty)
        header.text = "<html><b>${esc(lines[0])}</b><br>${lines.drop(1).joinToString("<br>") { esc(it) }}</html>"
        header.toolTipText = OverviewText.commitTooltip(map.diff).takeIf { it.isNotEmpty() }?.let { commits ->
            "<html>${commits.joinToString("<br>") { esc(it) }}</html>"
        }
    }

    /**
     * The yellow line when the local base is behind its remote copy in a way that changes this diff (phase 4g-2), with a
     * link that sets "Compare with" to the remote copy for this repository. Nothing otherwise.
     */
    private fun showRemoteAhead(ready: ReviewSnapshot.Ready?) {
        remoteAheadHolder.removeAll()
        remoteAheadShown = null
        remoteAheadAction = null
        val diff = ready?.map?.diff
        val ahead = diff?.remoteAhead
        if (ready != null && ahead != null) {
            val text = OverviewText.remoteAhead(ahead, diff.base)
            val banner = InlineBanner(text, EditorNotificationPanel.Status.Warning).showCloseButton(false)
            remoteAheadAction = banner.addAction("Compare with ${ahead.remote}", null) { model.compareWith(ready.root, ahead.remote) }
            remoteAheadHolder.add(banner, BorderLayout.CENTER)
            remoteAheadShown = text
        }
        remoteAheadHolder.isVisible = remoteAheadShown != null
        remoteAheadHolder.revalidate()
        remoteAheadHolder.repaint()
    }

    private fun showMessage(title: String, detail: String) {
        showRemoteAhead(null)
        loaded = null
        header.text = "<html><b>${esc(title)}</b><br>${esc(detail)}</html>"
        header.toolTipText = null
        table.show(emptyList(), emptySet(), emptyMap())
        table.emptyText.text = title
        treeRoot.removeAllChildren()
        treeModel.reload()
    }

    // ---- open and diff ----

    private data class Target(val review: FileReview, val member: ChangedMember?)

    private fun selectedTarget(): Target? {
        val node = (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject
        val fromTree = when (node) {
            is OverviewNode.File -> Target(node.review, null)
            is OverviewNode.Type -> Target(node.review, node.classMember ?: node.review.members.firstOrNull { it.classFqn == node.classFqn })
            is OverviewNode.Member -> Target(node.review, node.member)
            is OverviewNode.GroupMember -> Target(node.review, node.member.member)
            // A same-edit group opens at its first member with the group's own edit
            is OverviewNode.SameEdit -> loaded?.map?.files?.firstOrNull { it.file.path == node.lead.path }?.let { Target(it, node.lead.member) }
            else -> null
        }
        val fromTable = table.selectedObject?.let { Target(it, null) }
        return if (treeSelectedLast) fromTree ?: fromTable else fromTable ?: fromTree
    }

    private fun open(target: Target) {
        loaded?.let { navigator.open(it, target.review, target.member) }
    }

    private fun showDiff(target: Target) {
        loaded?.let { navigator.showDiff(it, target.review, target.member) }
    }

    private fun installOpenGestures() {
        object : DoubleClickListener() {
            override fun onDoubleClick(event: MouseEvent): Boolean {
                selectedTarget()?.let(::open) ?: return false
                return true
            }
        }.installOn(table)
        object : DoubleClickListener() {
            override fun onDoubleClick(event: MouseEvent): Boolean {
                val path = tree.getPathForLocation(event.x, event.y) ?: return false
                val node = (path.lastPathComponent as DefaultMutableTreeNode).userObject
                if (node is OverviewNode.Group || node is OverviewNode.SameEdit) {
                    if (tree.isExpanded(path)) tree.collapsePath(path) else tree.expandPath(path)
                    return true
                }
                selectedTarget()?.let(::open) ?: return false
                return true
            }
        }.installOn(tree)
        val enterOpens = object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ENTER) selectedTarget()?.let { open(it); e.consume() }
            }
        }
        table.addKeyListener(enterOpens)
        tree.addKeyListener(enterOpens)
    }

    private fun toolbarActions() = DefaultActionGroup(
        object : DumbAwareAction("Refresh", "Compare the branch with its base again", AllIcons.Actions.Refresh) {
            override fun actionPerformed(e: AnActionEvent) = model.refresh()
        },
        object : DumbAwareAction("Show Diff Against Base", "Compare with the branch point on the base branch", AllIcons.Actions.Diff) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = selectedTarget()?.let { !it.review.file.binary } == true
            }
            override fun actionPerformed(e: AnActionEvent) {
                selectedTarget()?.let(::showDiff)
            }
        }.also { it.registerCustomShortcutSet(ActionManager.getInstance().getAction("Diff.ShowDiff").shortcutSet, this) },
        object : DumbAwareAction("Open in Editor", "Open the selected file or member", AllIcons.Actions.EditSource) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = selectedTarget() != null
            }
            override fun actionPerformed(e: AnActionEvent) {
                selectedTarget()?.let(::open)
            }
        }.also { it.registerCustomShortcutSet(ActionManager.getInstance().getAction("EditSource").shortcutSet, this) },
        Separator.getInstance(),
        CompareWithAction(),
        RepositoryAction(),
    )

    // ---- what to compare with (phase 4g-2) ----

    /**
     * "Compare with: master ▾": Automatic (the first of master, main, origin/master, origin/main), or any local or remote
     * branch, saved for the repository being compared. Type to search a long list.
     */
    private inner class CompareWithAction : ComboBoxAction(), DumbAware {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT

        override fun update(e: AnActionEvent) {
            val root = model.comparedRoot ?: loaded?.root
            e.presentation.isEnabledAndVisible = root != null
            val chosen = root?.let { CompareSettings.getInstance(project).compareWith(it) }
            val base = chosen ?: loaded?.map?.diff?.base
            e.presentation.text = "Compare with: ${base ?: "…"}"
            e.presentation.description = if (chosen == null) "Automatic: $AUTOMATIC" else "Chosen for this repository"
        }

        override fun createPopupActionGroup(button: JComponent, dataContext: DataContext): DefaultActionGroup {
            val group = DefaultActionGroup()
            val root = model.comparedRoot ?: loaded?.root ?: return group
            val chosen = CompareSettings.getInstance(project).compareWith(root)
            group.add(choice("Automatic ($AUTOMATIC)", chosen == null) { model.compareWith(root, null) })
            val (local, remote) = branchNames(root)
            if (local.isNotEmpty()) group.addSeparator("Local branches")
            local.forEach { name -> group.add(choice(name, name == chosen) { model.compareWith(root, name) }) }
            if (remote.isNotEmpty()) group.addSeparator("Remote branches")
            remote.forEach { name -> group.add(choice(name, name == chosen) { model.compareWith(root, name) }) }
            return group
        }
    }

    /** "Repository: billing ▾", only in a project with several git roots; the choice is kept across restarts. */
    private inner class RepositoryAction : ComboBoxAction(), DumbAware {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT

        override fun update(e: AnActionEvent) {
            e.presentation.isEnabledAndVisible = model.repositories().size > 1
            e.presentation.text = "Repository: ${model.comparedRoot?.let(model::repositoryName) ?: "…"}"
            e.presentation.description = "Which of the project's git repositories to review"
        }

        override fun createPopupActionGroup(button: JComponent, dataContext: DataContext): DefaultActionGroup {
            val current = model.comparedRoot
            return DefaultActionGroup(model.repositories().map { root ->
                choice(model.repositoryName(root), root == current) { model.chooseRepository(root) }
            })
        }
    }

    private fun choice(name: String, selected: Boolean, pick: () -> Unit) = PickList.item(name, selected, pick)

    /** The branches to offer for the repository, as IntelliJ's git integration last read them (no git process). */
    private fun branchNames(root: Path): Pair<List<String>, List<String>> {
        val dir = LocalFileSystem.getInstance().findFileByNioFile(root) ?: return emptyList<String>() to emptyList()
        val repo = GitRepositoryManager.getInstance(project).getRepositoryForRootQuick(dir) ?: return emptyList<String>() to emptyList()
        val current = loaded?.takeIf { it.root == root }?.map?.diff?.branch ?: repo.currentBranchName
        return PickList.branches(repo.branches.localBranches.map { it.name }, repo.branches.remoteBranches.map { it.name }, current)
    }

    // ---- tree nodes and rendering ----

    private class NodeRenderer : ColoredTreeCellRenderer() {
        override fun customizeCellRenderer(tree: JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean) {
            when (val node = (value as? DefaultMutableTreeNode)?.userObject) {
                is OverviewNode.Group -> {
                    append(node.group.title, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                    append("  ${node.files} ${if (node.files == 1) "file" else "files"}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                }
                is OverviewNode.SameEdit -> {
                    icon = AllIcons.Actions.GroupBy
                    append(node.group.title, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                    append("  ${node.group.summary}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    toolTipText = plainTooltip("${node.group.title}: ${node.group.summary}")
                }
                is OverviewNode.GroupMember -> {
                    val member = node.member.member
                    icon = ChangeStyle.icon(member)
                    append(FlowText.describe(member), attributes(member.kind))
                    append("  ${member.kind.label}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    if (!node.member.identical) append(" · ${FlowsTree.OTHER_NAMES}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    toolTipText = plainTooltip(node.member.path)
                }
                is OverviewNode.File -> {
                    val file = node.review.file
                    val short = node.short
                    icon = FileTypeManager.getInstance().getFileTypeByFileName(short.name).icon
                    append(short.name, SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, OverviewTable.statusColor(node.review)))
                    if (short.place.isNotEmpty()) append("  ${short.place}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    append("  ${OverviewTree.lines(node.review)}", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                    toolTipText = plainTooltip(file.path)
                }
                is OverviewNode.Type -> {
                    // A mapper XML file's statements are listed under the interface its namespace names
                    icon = if (node.review.mapper) AllIcons.Nodes.Interface else AllIcons.Nodes.Class
                    append(node.classFqn.substringAfterLast('.'), node.classMember?.let { attributes(it.kind) } ?: SimpleTextAttributes.REGULAR_ATTRIBUTES)
                    node.classMember?.let { append("  ${it.kind.label}", SimpleTextAttributes.GRAYED_ATTRIBUTES) }
                }
                is OverviewNode.Member -> {
                    icon = ChangeStyle.icon(node.member)
                    append(node.member.signature, attributes(node.member.kind))
                    append("  ${node.member.kind.label}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    node.sameEdit?.let { append(" · ${OverviewTree.sameEditMark(it)}", SimpleTextAttributes.GRAYED_ATTRIBUTES) }
                }
                is OverviewNode.Info -> append(node.text, SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES)
            }
        }
    }

    private companion object {
        const val AUTOMATIC = "master, else main, origin/master, origin/main"

        fun attributes(kind: ChangeKind): SimpleTextAttributes = ChangeStyle.attributes(kind)

        fun esc(text: String): String = StringUtil.escapeXmlEntities(text)
    }
}
