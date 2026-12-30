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
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiffService
import io.github.ravivarmachaluvadi.reviewbuddy.settings.CompareSettings
import java.nio.file.Path
import com.intellij.util.ui.UIUtil
import org.jetbrains.annotations.TestOnly
import java.util.concurrent.Future
import javax.swing.JComponent
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.tree.TreeUtil
import io.github.ravivarmachaluvadi.reviewbuddy.changes.FileReview
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroup
import io.github.ravivarmachaluvadi.reviewbuddy.changes.OverviewText
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchCommit
import io.github.ravivarmachaluvadi.reviewbuddy.diff.CompareScope
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowText
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import java.awt.BorderLayout
import javax.swing.JPanel
import javax.swing.ToolTipManager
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
            init {
                // As written: IntelliJ takes an underscore out of a name and underlines the letter after it
                templatePresentation.setText(name, false)
            }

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
 * The Overview tab, in two sections that open and close (phase 7f): "Summary", the branch, its size, methods, entry points and
 * commits as labelled rows; and "Changed files", a tree of importance group → file → class → changed member. Double-click or
 * Enter opens the code; Diff shows it against the branch point. The data comes from [BranchReviewModel], shared with the Flows tab.
 *
 * @param go where a row goes; by default the editor or the change view (tests pass their own)
 */
class OverviewPanel(
    private val project: Project,
    private val model: BranchReviewModel,
    private val go: ((Go, FileReview, ChangedMember?) -> Unit)? = null,
) : SimpleToolWindowPanel(true, true), Disposable {

    enum class Go { OPEN, DIFF }

    private val rows = SummaryRows()

    /** The titles of the two sections. */
    internal val summaryTitle = SectionTitle("Summary", OverviewSections.SUMMARY.isOpen(project)) { toggled(OverviewSections.SUMMARY, it) }
    internal val filesTitle = SectionTitle("Changed files", OverviewSections.FILES.isOpen(project)) { toggled(OverviewSections.FILES, it) }

    /** Holds the yellow "origin/master is ahead" line when the comparison found one, else nothing. */
    private val remoteAheadHolder = JPanel(BorderLayout()).apply {
        isOpaque = false
        border = JBUI.Borders.empty(6, 8, 0, 8)
        isVisible = false
    }
    private var remoteAheadShown: String? = null
    private var remoteAheadAction: LinkLabel<*>? = null

    private val treeRoot = DefaultMutableTreeNode()
    private val treeModel = DefaultTreeModel(treeRoot)
    private val tree = Tree(treeModel).apply {
        isRootVisible = false
        showsRootHandles = true
        toggleClickCount = 0 // double-click opens code; groups toggle in our own handler
        emptyText.text = ""
    }
    private val files = ScrollPaneFactory.createScrollPane(tree, true)
    private val body = OverviewBody(summaryTitle, rows, filesTitle, files)

    private val actionToolbar = ActionManager.getInstance().createActionToolbar("ReviewBuddy.Overview", toolbarActions(), true).also {
        it.targetComponent = this
    }

    /** The latest toolbar refresh this panel asked for. */
    private var toolbarUpdate: Future<*>? = null

    private val navigator = CodeNavigator(project)
    private var loaded: ReviewSnapshot.Ready? = null

    /** The commits to pick from, of the repository compared last: also while a commit that is gone shows only a message. */
    private var offered: Pair<Path, List<BranchCommit>>? = null

    init {
        WrappingTreeRenderer.install(tree, files.viewport, ::describe)
        ToolTipManager.sharedInstance().registerComponent(tree)
        body.changed()
        setContent(JPanel(BorderLayout()).apply {
            add(remoteAheadHolder, BorderLayout.NORTH)
            add(body, BorderLayout.CENTER)
        })
        toolbar = actionToolbar.component

        installOpenGestures()

        model.addListener(this, ::show)
    }

    override fun dispose() = Unit

    private fun toggled(section: OverviewSections, open: Boolean) {
        section.setOpen(project, open)
        body.changed()
    }

    /** The yellow line's text while it shows, else null. */
    internal fun remoteAheadText(): String? = remoteAheadShown

    /** The same line as the banner draws it. */
    internal fun remoteAheadHtml(): String? = remoteAheadShown?.let(StringUtil::escapeXmlEntities)

    /** The yellow line's "Compare with origin/master" link while it shows, else null. */
    internal fun remoteAheadLink(): LinkLabel<*>? = remoteAheadAction

    /** The summary as text, "Size: 3 files changed", open or closed. */
    @get:TestOnly
    internal val headerText: String get() = rows.text()

    /** The latest toolbar refresh this panel asked for, for a test to wait on. */
    @get:TestOnly
    internal val toolbarUpdateForTests: Future<*>? get() = toolbarUpdate

    /** The "Compare with" drop-down's text as the toolbar draws it now. */
    @TestOnly
    internal fun compareWithText(): String? =
        UIUtil.findComponentsOfType(actionToolbar.component, ComboBoxAction.ComboBoxButton::class.java)
            .map { it.text }.firstOrNull { !it.startsWith("Repository") }

    /** What "Compare with" offers besides the branches, the one shown in brackets. */
    @TestOnly
    internal fun scopeChoices(): List<String> {
        val root = loaded?.root ?: return emptyList()
        fun shown(action: AnAction) = if (action is Separator) action.text else action.templatePresentation.let { if (it.icon == AllIcons.Actions.Checked) "[${it.text}]" else it.text }
        return scopeActions(root).map { action ->
            if (action is DefaultActionGroup) "${action.templatePresentation.text}: ${action.childActionsOrStubs.joinToString(", ", transform = ::shown)}" else shown(action)
        }
    }

    /** Every tree row, folded or not, as the tree draws it. */
    internal fun drawnRows(): List<DrawnRow> =
        treeRoot.preorderEnumeration().toList().drop(1).mapNotNull(::describe).map { DrawnRow(it.text, it.icon) }

    private fun show(snapshot: ReviewSnapshot) {
        showSnapshot(snapshot)
        // "Compare with" and "Repository" name what this snapshot compares. IntelliJ refreshes a toolbar only after input in
        // its window, and a pick in their lists is input in the list's own popup, so the toolbar went on naming the old one
        toolbarUpdate = actionToolbar.updateActionsAsync()
    }

    private fun showSnapshot(snapshot: ReviewSnapshot) {
        when (snapshot) {
            is ReviewSnapshot.Comparing -> {
                notice("Comparing with the base branch…")
                tree.emptyText.text = ""
            }
            is ReviewSnapshot.Message -> showMessage(snapshot.title, snapshot.detail)
            is ReviewSnapshot.Ready -> if (snapshot.map !== loaded?.map) showMap(snapshot) else showHeader(snapshot)
        }
    }

    /** A new change map: summary and tree. When only the flows arrive, just the summary changes. */
    private fun showMap(ready: ReviewSnapshot.Ready) {
        val map = ready.map
        loaded = ready
        offered = ready.root to map.diff.offered
        showHeader(ready)
        showRemoteAhead(ready)

        val count = map.files.size
        filesTitle.detail = if (count == 0) "" else "$count ${OverviewText.plural(count, "file")}"
        tree.emptyText.text = if (map.files.isEmpty()) OverviewText.counts(map) else ""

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
        RowNode(row.node).apply { row.children.forEach { add(treeNode(it)) } }

    /**
     * The summary's rows ([OverviewSummary]), again when the flows arrive with the entry points. The tooltip lists every
     * commit with its hash.
     */
    private fun showHeader(ready: ReviewSnapshot.Ready) {
        loaded = ready
        rows.show(OverviewSummary.rows(ready))
        summaryTitle.detail = OverviewSummary.closed(ready)
        rows.toolTipText = OverviewText.commitTooltip(ready.map.diff).takeIf { it.isNotEmpty() }?.let { commits ->
            "<html>${commits.joinToString("<br>") { StringUtil.escapeXmlEntities(it) }}</html>"
        }
        body.changed()
    }

    /** Instead of the summary: what is going on, or why there is nothing to show. A closed summary shows its [title]. */
    private fun notice(title: String, detail: String = "") {
        rows.show(listOf(title, detail).filter(String::isNotEmpty).map { SummaryRow("", listOf(it)) })
        rows.toolTipText = null
        summaryTitle.detail = title
        body.changed()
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
            remoteAheadShown = text
            val banner = InlineBanner(remoteAheadHtml().orEmpty(), EditorNotificationPanel.Status.Warning).showCloseButton(false)
            remoteAheadAction = banner.addAction("Compare with ${ahead.remote}", null) { model.compareWith(ready.root, ahead.remote) }
            remoteAheadHolder.add(banner, BorderLayout.CENTER)
        }
        remoteAheadHolder.isVisible = remoteAheadShown != null
        remoteAheadHolder.revalidate()
        remoteAheadHolder.repaint()
    }

    private fun showMessage(title: String, detail: String) {
        showRemoteAhead(null)
        loaded = null
        notice(title, detail)
        filesTitle.detail = ""
        tree.emptyText.text = title
        treeRoot.removeAllChildren()
        treeModel.reload()
    }

    // ---- open and diff ----

    private data class Target(val review: FileReview, val member: ChangedMember?)

    private fun selectedTarget(): Target? {
        val node = (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject
        return when (node) {
            is OverviewNode.File -> Target(node.review, null)
            is OverviewNode.Type -> Target(node.review, node.classMember ?: node.review.members.firstOrNull { it.classFqn == node.classFqn })
            is OverviewNode.Member -> Target(node.review, node.member)
            is OverviewNode.GroupMember -> Target(node.review, node.member.member)
            // A same-edit group opens at its first member with the group's own edit
            is OverviewNode.SameEdit -> loaded?.map?.files?.firstOrNull { it.file.path == node.lead.path }?.let { Target(it, node.lead.member) }
            else -> null
        }
    }

    private fun open(target: Target) {
        loaded?.let { go?.invoke(Go.OPEN, target.review, target.member) ?: navigator.open(it, target.review, target.member) }
    }

    private fun showDiff(target: Target) {
        loaded?.let { go?.invoke(Go.DIFF, target.review, target.member) ?: navigator.showDiff(it, target.review, target.member) }
    }

    private fun installOpenGestures() {
        fun openSelected() = selectedTarget()?.let(::open) != null
        TreeTabs.openWith(
            tree,
            doubleClick = { node -> node.userObject !is OverviewNode.Group && node.userObject !is OverviewNode.SameEdit && openSelected() },
            enter = { openSelected() },
        )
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
     * branch, saved for the repository being compared. Type to search a long list. Above them, only a part of the branch
     * (phase 7b): what isn't committed yet, or one commit. Picking a branch shows the whole branch again.
     */
    private inner class CompareWithAction : ComboBoxAction(), DumbAware {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT

        override fun update(e: AnActionEvent) {
            val root = model.comparedRoot ?: loaded?.root
            e.presentation.isEnabledAndVisible = root != null
            val chosen = root?.let { CompareSettings.getInstance(project).compareWith(it) }
            when (val scope = shownScope(root)) {
                CompareScope.Branch -> {
                    val base = chosen ?: loaded?.map?.diff?.takeIf { it.scope == CompareScope.Branch }?.base
                    e.presentation.setText("Compare with: ${base ?: "…"}", false)
                    e.presentation.description = if (chosen == null) "Automatic: $AUTOMATIC" else "Chosen for this repository"
                }
                CompareScope.Uncommitted -> e.presentation.setText("Only what isn't committed", false)
                is CompareScope.Commit -> e.presentation.setText("Only commit ${scope.sha.take(7)}", false)
            }
            if (shownScope(root) != CompareScope.Branch) e.presentation.description = "Pick a branch to see the whole branch again"
        }

        override fun createPopupActionGroup(button: JComponent, dataContext: DataContext): DefaultActionGroup {
            val group = DefaultActionGroup()
            val root = model.comparedRoot ?: loaded?.root ?: return group
            val whole = shownScope(root) == CompareScope.Branch
            val chosen = CompareSettings.getInstance(project).compareWith(root)
            scopeActions(root).forEach(group::add)
            group.addSeparator("The whole branch")
            group.add(choice("Automatic ($AUTOMATIC)", whole && chosen == null) { model.compareWith(root, null) })
            val (local, remote) = branchNames(root)
            if (local.isNotEmpty()) group.addSeparator("Local branches")
            local.forEach { name -> group.add(choice(name, whole && name == chosen) { model.compareWith(root, name) }) }
            if (remote.isNotEmpty()) group.addSeparator("Remote branches")
            remote.forEach { name -> group.add(choice(name, whole && name == chosen) { model.compareWith(root, name) }) }
            return group
        }
    }

    /** What the tabs show, or after a commit that is gone, what was asked for. */
    private fun shownScope(root: Path?): CompareScope =
        loaded?.takeIf { it.root == root }?.map?.diff?.scope ?: root?.let { CompareSettings.getInstance(project).scope(it) } ?: CompareScope.Branch

    /** "Not committed yet" and "One commit ▸" (phase 7b), above the branches. */
    private fun scopeActions(root: Path): List<AnAction> {
        val shown = shownScope(root)
        val commits = offered?.takeIf { it.first == root }?.second.orEmpty()
        val one = DefaultActionGroup("One commit", true).apply {
            templatePresentation.icon = if (shown is CompareScope.Commit) AllIcons.Actions.Checked else EmptyIcon.ICON_16
            for (commit in commits.take(MAX_OFFERED)) {
                val name = "${commit.sha}  ${StringUtil.shortenTextWithEllipsis(commit.subject, 80, 0)}${if (commit.parents > 1) " (merge)" else ""}"
                add(choice(name, shown == CompareScope.Commit(commit.id)) { model.show(root, CompareScope.Commit(commit.id)) })
            }
            if (commits.size > MAX_OFFERED) addSeparator("and ${commits.size - MAX_OFFERED} older ones")
            if (commits.size == BranchDiffService.LATEST) addSeparator("older ones aren't listed")
        }
        return listOf(choice("Not committed yet", shown == CompareScope.Uncommitted) { model.show(root, CompareScope.Uncommitted) }) + listOfNotNull(one.takeIf { commits.isNotEmpty() })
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

    /** Copied, or read by a program, a row is its text. */
    private class RowNode(node: OverviewNode) : DefaultMutableTreeNode(node) {
        override fun toString() = OverviewTree.text(userObject as OverviewNode)
    }

    private fun describe(value: Any?): TreeRowText? = when (val node = (value as? DefaultMutableTreeNode)?.userObject) {
        is OverviewNode.Group -> TreeRowText(
            null, listOf(TextPiece(node.group.title, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES), grey("  ${node.files} ${OverviewText.plural(node.files, "file")}")),
        )
        is OverviewNode.SameEdit -> TreeRowText(
            AllIcons.Actions.GroupBy, listOf(TextPiece(node.group.title, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES), grey("  ${StringUtil.shortenTextWithEllipsis(node.group.summary, LONGEST, 0, true)}")),
            "${node.group.title}: ${node.group.summary}",
        )
        is OverviewNode.GroupMember -> {
            val member = node.member.member
            TreeRowText(
                ChangeStyle.icon(member),
                listOfNotNull(
                    TextPiece(FlowText.describe(member), attributes(member.kind)), grey("  ${member.kind.label}"),
                    grey(" · ${FlowsTree.OTHER_NAMES}").takeUnless { node.member.identical },
                ),
                node.member.path,
            )
        }
        is OverviewNode.File -> fileText(node)
        is OverviewNode.Type -> TreeRowText(
            // A mapper XML file's statements are listed under the interface its namespace names
            if (node.review.mapper) AllIcons.Nodes.Interface else AllIcons.Nodes.Class,
            listOfNotNull(
                TextPiece(node.classFqn.substringAfterLast('.'), node.classMember?.let { attributes(it.kind) } ?: SimpleTextAttributes.REGULAR_ATTRIBUTES),
                node.classMember?.let { grey("  ${it.kind.label}") },
            ),
        )
        is OverviewNode.Member -> TreeRowText(
            ChangeStyle.icon(node.member),
            listOfNotNull(
                TextPiece(node.member.signature, attributes(node.member.kind)), grey("  ${node.member.kind.label}"),
                node.sameEdit?.let { grey(" · ${OverviewTree.sameEditMark(it)}") },
            ),
        )
        is OverviewNode.Info -> TreeRowText(null, listOf(TextPiece(node.text, SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES)))
        else -> null
    }

    /** Name and place, then what the table said until phase 7f: the change, the lines, and how many methods. The full path is in the tooltip. */
    private fun fileText(node: OverviewNode.File): TreeRowText {
        val review = node.review
        val was = OverviewTree.was(review)
        val plain = SimpleTextAttributes.REGULAR_ATTRIBUTES
        return TreeRowText(
            FileTypeManager.getInstance().getFileTypeByFileName(node.short.name).icon,
            listOf(
                TextPiece(node.short.name, SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, ChangeStyle.statusColor(review))),
                grey("  ${node.short.place}"), TextPiece("  ${OverviewTree.change(review)}", plain),
                TextPiece("  ${OverviewTree.lines(review)}", plain), TextPiece("  ${node.methods}", plain), grey("  $was"),
            ).filter { it.text.isNotBlank() },
            review.file.path + if (was.isEmpty()) "" else " ($was)",
        )
    }

    private companion object {
        /** More would make the list slow to draw; an older commit is hardly looked for by scrolling. */
        const val MAX_OFFERED = 200

        /** One endless line of code would fill the window, now that rows wrap; the tooltip has it whole. */
        const val LONGEST = 400

        const val AUTOMATIC = "master, else main, origin/master, origin/main"

        fun attributes(kind: ChangeKind): SimpleTextAttributes = ChangeStyle.attributes(kind)

        fun grey(text: String) = TextPiece(text, SimpleTextAttributes.GRAYED_ATTRIBUTES)
    }
}
