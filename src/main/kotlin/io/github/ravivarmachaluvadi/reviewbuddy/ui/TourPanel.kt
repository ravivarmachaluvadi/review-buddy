package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CustomShortcutSet
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.DoubleClickListener
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import io.github.ravivarmachaluvadi.reviewbuddy.changes.FileReview
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowText
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ReadingItem
import io.github.ravivarmachaluvadi.reviewbuddy.tour.Tour
import io.github.ravivarmachaluvadi.reviewbuddy.tour.TourBuilder
import io.github.ravivarmachaluvadi.reviewbuddy.tour.TourFiles
import io.github.ravivarmachaluvadi.reviewbuddy.tour.TourNote
import io.github.ravivarmachaluvadi.reviewbuddy.tour.TourNotes
import io.github.ravivarmachaluvadi.reviewbuddy.tour.TourNotesState
import io.github.ravivarmachaluvadi.reviewbuddy.tour.TourStep
import io.github.ravivarmachaluvadi.reviewbuddy.tour.TourText
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Point
import java.awt.event.InputEvent
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.io.IOException
import javax.swing.BoxLayout
import javax.swing.DefaultListModel
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.ListCellRenderer
import javax.swing.ListSelectionModel
import javax.swing.SwingUtilities
import kotlin.math.abs

/**
 * The Tour tab: the branch's changes in reading order (the Flows tab's numbering, then the changed files no step covers),
 * one step at a time. Next and Previous open each step's diff in Review Buddy's one diff tab ([ReviewDiffTab]). The author's
 * notes, kept in `.reviewbuddy/tours/<branch>.json` and committed with the branch, show on their steps; Edit Note writes
 * them. Each step has the Flows tab's Reviewed tick ([BranchReviewModel.ticks]): "Reviewed, Next" ticks the step and opens
 * the next, and "Skip Reviewed" makes Next pass over ticked steps.
 *
 * A same-edit group (phase 4d) is one step, opening at its first member with the group's own edit; its members are listed
 * under it, each with its own tick box, and open on a double-click or Enter. The step's tick ticks them all, and shows
 * ticked when all of them are.
 *
 * @param go where a step opens; by default its diff, in the tour's tab (tests pass their own)
 * @param ask asks for a note's text (title, current text), null when cancelled; by default a dialog (tests pass their own)
 */
class TourPanel(
    private val project: Project,
    private val model: BranchReviewModel,
    private val go: ((ReviewSnapshot.Ready, TourStep, FileReview) -> Unit)? = null,
    private val ask: ((String, String) -> String?)? = null,
) : SimpleToolWindowPanel(true, true), Disposable {

    private val header = JBLabel().apply { border = JBUI.Borders.empty(6, 8, 2, 8) }
    private val aboutText = wrapped().apply { font = JBUI.Fonts.label().asItalic() }
    private val bannerRow = WrappedRow(WrappedText(code = true) { UIUtil.getLabelForeground() }, AllIcons.General.Warning, JBUI.Borders.empty(2, 8))
    private val stepTitle = WrappedRow(WrappedText(bold = true, code = true) { UIUtil.getLabelForeground() }, border = JBUI.Borders.empty(6, 8, 0, 8))
    private val stepWhere = JBLabel().apply {
        border = JBUI.Borders.empty(0, 8)
        foreground = UIUtil.getContextHelpForeground()
    }
    private val noteText = wrapped()
    private val listModel = DefaultListModel<Row>()
    private val list = object : JBList<Row>(listModel) {
        override fun processMouseEvent(e: MouseEvent) {
            // Before the list selects the row, which changes the box above it
            if (e.id == MouseEvent.MOUSE_PRESSED) press(e)
            clicking = e.id == MouseEvent.MOUSE_PRESSED || e.id == MouseEvent.MOUSE_RELEASED
            try {
                super.processMouseEvent(e)
            } finally {
                clicking = false
            }
            if (e.id == MouseEvent.MOUSE_RELEASED) top.released()
        }
    }.apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
    }
    private val top = SteadyTop(
        JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            listOf<JComponent>(header, aboutText, bannerRow, stepTitle, stepWhere, noteText).forEach {
                it.alignmentX = LEFT_ALIGNMENT
                add(it)
            }
        },
    ) { settle() }

    /** The row of the press before, its time and its place on the screen: what a double-click opens, wherever the list is by then. */
    private var clicked: Row? = null
    private var clickedWhen = 0L
    private var clickedAt: Point? = null

    /** This press is the second of a double-click. */
    private var again = false

    /** While the list handles a click: it must not scroll under the mouse. */
    private var clicking = false
    private val navigator = CodeNavigator(project)
    private val ticks = model.ticks
    private val renderer = Renderer()

    private var ready: ReviewSnapshot.Ready? = null
    private var notesState: TourNotesState? = null
    private var tour: Tour? = null
    private var currentKey: String? = null

    /** Each step's row in the list: a group's member rows come after its step's, so the two numberings differ. */
    private var stepRows: IntArray = IntArray(0)
    private var updatingList = false
    private var disposed = false

    /** The header's first line, e.g. "Step 3 of 15 · 4 notes from the author". */
    internal var title: String = ""
        private set

    /** What the box above the list says: the current step and its note, or how to start. */
    internal var card: List<String> = emptyList()
        private set

    /** "Not committed yet: …", or why the tour file can't be read; null when all is well. */
    internal var banner: String? = null
        private set

    /** The index of the current step in the list; null before the tour starts. */
    internal var current: Int? = null
        private set

    internal val canGoNext: Boolean get() = nextIndex() != null

    /** Next passes over ticked steps. Remembered per project. */
    internal var skipReviewed: Boolean
        get() = PropertiesComponent.getInstance(project).getBoolean(SKIP_REVIEWED, false)
        set(value) = PropertiesComponent.getInstance(project).setValue(SKIP_REVIEWED, value, false)
    internal val canGoBack: Boolean get() = (current ?: 0) > 0

    init {
        setContent(JPanel(BorderLayout()).apply {
            add(top, BorderLayout.NORTH)
            add(ScrollPaneFactory.createScrollPane(list), BorderLayout.CENTER)
        })
        toolbar = ActionManager.getInstance().createActionToolbar("ReviewBuddy.Tour", toolbarActions(), true).also {
            it.targetComponent = this
        }.component

        list.addListSelectionListener { event ->
            if (event.valueIsAdjusting || updatingList) return@addListSelectionListener
            when (val row = list.selectedValue) {
                is Row.Step -> select(row.index)
                // A group's member: its step is the current one; the member stays selected
                is Row.Member -> select(row.step)
                else -> {}
            }
        }
        object : DoubleClickListener() {
            override fun onDoubleClick(event: MouseEvent): Boolean {
                when (val row = clicked) {
                    // By its key: the tour can have been built again since the first click
                    is Row.Step -> activate(tour?.steps?.indexOfFirst { it.key == row.step.key } ?: return false)
                    is Row.Member -> openMember(row.item.member.key)
                    else -> return false
                }
                return true
            }
        }.installOn(list)
        list.cellRenderer = renderer
        list.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                val row = list.selectedValue
                when {
                    e.keyCode == KeyEvent.VK_ENTER && e.modifiersEx == 0 && row is Row.Step -> activate(row.index)
                    e.keyCode == KeyEvent.VK_ENTER && e.modifiersEx == 0 && row is Row.Member -> openMember(row.item.member.key)
                    e.keyCode == KeyEvent.VK_SPACE && row is Row.Step -> toggleReviewed(row.index)
                    e.keyCode == KeyEvent.VK_SPACE && row is Row.Member -> toggleMember(row.item.member.key)
                    else -> return
                }
                e.consume()
            }
        })
        // A click on a row's tick box ticks it (the click also selects the row, which opens nothing)
        list.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                if (e.button != MouseEvent.BUTTON1 || again) return
                val row = rowAt(e.point) ?: return
                val boxStart = if (row is Row.Member) renderer.memberIndent else 0
                if (e.x !in boxStart..boxStart + renderer.boxWidth) return
                when (row) {
                    is Row.Step -> toggleReviewed(row.index)
                    is Row.Member -> toggleMember(row.item.member.key)
                    else -> {}
                }
            }
        })
        ticks.addListener(this) { if (!disposed && tour != null) redraw() }

        // The tour file was saved, created, deleted or changed by git: show the notes again
        project.messageBus.connect(this).subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun after(events: List<VFileEvent>) {
                if (ready == null || events.none { "/${TourFiles.FOLDER}/" in it.path.replace('\\', '/') }) return
                ApplicationManager.getApplication().invokeLater({ if (!disposed) reloadNotes() }, ModalityState.any())
            }
        })
        model.addListener(this, ::show)
    }

    override fun dispose() {
        disposed = true
        top.stop()
    }

    /** The row at [point] of the list; null under the last one. */
    private fun rowAt(point: Point): Row? {
        val index = list.locationToIndex(point).takeIf { it >= 0 } ?: return null
        return listModel.getElementAt(index).takeIf { list.getCellBounds(index, index)?.contains(point) == true }
    }

    /** Remembers what was clicked. Two presses are one double-click for [DoubleClickListener] when they are as close as here, in time and place. */
    private fun press(e: MouseEvent) {
        top.pressed()
        val at = Point(e.point).also { SwingUtilities.convertPointToScreen(it, list) }
        again = e.`when` - clickedWhen <= UIUtil.getMultiClickInterval() && clickedAt?.let { abs(it.x - at.x) < NEAR && abs(it.y - at.y) < NEAR } == true
        if (!again) clicked = rowAt(e.point)
        clickedWhen = e.`when`
        clickedAt = at
    }

    /** The box above the list takes the height it needs. The step stays in sight, unless it was scrolled away since. */
    private fun settle() {
        if (disposed) return
        val row = list.selectedIndex
        val seen = row >= 0 && list.getCellBounds(row, row)?.intersects(list.visibleRect) == true
        top.revalidate()
        validate()
        if (seen) list.ensureIndexIsVisible(row)
    }

    internal fun show(snapshot: ReviewSnapshot) {
        when (snapshot) {
            ReviewSnapshot.Comparing -> showWaiting("Comparing with the base branch…", "")
            is ReviewSnapshot.Message -> {
                ready = null
                currentKey = null
                showWaiting(snapshot.title, snapshot.detail)
            }
            is ReviewSnapshot.Ready -> {
                if (snapshot.flows == null) {
                    ready = snapshot
                    showWaiting(snapshot.flowError ?: "Finding the reading order…", if (snapshot.flowError == null) "This waits until IntelliJ has finished indexing." else "")
                } else {
                    // Each refresh sends the same flows again with the hints: rebuild only when something the tour shows changed
                    val same = ready?.let { it.flows === snapshot.flows && it.tour == snapshot.tour } == true && tour != null
                    ready = snapshot
                    if (!same) reloadNotes()
                }
            }
        }
    }

    /** The tab as text: the header, the branch note, the banner, the step box, then the list ("> " marks the current step). */
    internal fun lines(): List<String> {
        val tour = tour ?: return listOf(title)
        val out = ArrayList<String>()
        out += title
        TourText.about(tour)?.let { out += it }
        banner?.let { out += it }
        out += card
        tour.steps.forEachIndexed { i, step ->
            val box = if (ticks.allTicked(step.tickKeys)) "[x] " else "[ ] "
            val stale = if (ticks.anyOutdated(step.tickKeys)) " · ${FlowsTree.OUTDATED_MARK}" else ""
            out += (if (i == current) "> " else "  ") + box + TourText.row(step, i + 1) + (if (step.notes.isNotEmpty()) " · note" else "") + stale
            // A group's members, indented under its step
            step.items.takeIf { step.group != null }.orEmpty().forEach { item ->
                val key = item.member.key
                val memberStale = if (ticks.isOutdated(key)) " · ${FlowsTree.OUTDATED_MARK}" else ""
                out += "      " + (if (ticks.isTicked(key)) "[x] " else "[ ] ") + TourText.memberRow(step, item) + memberStale
            }
        }
        if (tour.unmatched.isNotEmpty()) {
            out += TourText.unmatched(tour)
            tour.unmatched.forEach { out += "  ${it.label}: ${it.text}" }
        }
        return out
    }

    /** The colour the list paints step [index]'s row in, drawn as [selected] or not, the way the list draws it. */
    internal fun rowBackground(index: Int, selected: Boolean): Color {
        val row = (0 until listModel.size()).first { (listModel[it] as? Row.Step)?.index == index }
        return renderer.getListCellRendererComponent(list, listModel[row], row, selected, false).background
    }

    /** The list's own background and its selection colour. */
    internal val listColors: kotlin.Pair<Color, Color> get() = list.background to list.selectionBackground

    /** Every list row as the list draws it (the text part, without the tick box). */
    internal fun drawnRows(): List<DrawnRow> = (0 until listModel.size()).map { row ->
        renderer.getListCellRendererComponent(list, listModel[row], row, false, false)
        renderer.drawn
    }

    internal fun next() {
        nextIndex()?.let(::activate)
    }

    /** The step Next goes to: the one after the current, or with [skipReviewed] the first after it that isn't ticked. */
    private fun nextIndex(): Int? {
        val steps = tour?.steps ?: return null
        return ((current ?: -1) + 1 until steps.size).firstOrNull { !(skipReviewed && ticks.allTicked(steps[it].tickKeys)) }
    }

    /**
     * Ticks or unticks a step, as its tick box does; a same-edit group's step ticks or unticks all its members. The Flows
     * tab shows the same ticks.
     */
    internal fun toggleReviewed(index: Int) {
        val keys = tour?.steps?.getOrNull(index)?.tickKeys ?: return
        if (ticks.allTicked(keys)) ticks.untick(keys) else ticks.tick(keys.filterNot(ticks::isTicked))
    }

    /** "Reviewed, Next": ticks the current step and opens the next. Before the tour starts, the same as Next. */
    internal fun reviewedNext() {
        val step = current?.let { tour?.steps?.getOrNull(it) } ?: return next()
        ticks.tick(step.tickKeys.filterNot(ticks::isTicked))
        next()
    }

    /** The group step and the member row with the member [key] under it. */
    private fun memberOf(key: String): kotlin.Pair<Int, ReadingItem>? {
        val steps = tour?.steps ?: return null
        for ((index, step) in steps.withIndex()) {
            if (step.group == null) continue
            step.items.firstOrNull { it.member.key == key }?.let { return index to it }
        }
        return null
    }

    /** Ticks or unticks one member of a same-edit group, as its row's tick box does. */
    internal fun toggleMember(key: String) {
        if (memberOf(key) == null) return
        if (ticks.isTicked(key)) ticks.untick(key) else ticks.tick(key)
    }

    /** Opens one member of a same-edit group (a double-click or Enter on its row): its group's step is the current one. */
    internal fun openMember(key: String) {
        val ready = ready ?: return
        val (index, item) = memberOf(key) ?: return
        select(index)
        val review = ready.map.files.firstOrNull { it.file.path == item.path } ?: return
        val step = TourStep(key, item.path, item.member, FlowText.describe(item.member), item.member.kind.label, TourText.where(item), null)
        go?.invoke(ready, step, review) ?: openDiff(ready, step, review)
    }

    internal fun previous() {
        if (!canGoBack) return
        activate(current!! - 1)
    }

    /** A click on a step: shows it, opens nothing. */
    internal fun select(index: Int) {
        val step = tour?.steps?.getOrNull(index) ?: return
        currentKey = step.key
        current = index
        redraw()
    }

    /** Next, Previous, a double-click or Enter: shows the step and opens its diff. */
    internal fun activate(index: Int) {
        val ready = ready ?: return
        val step = tour?.steps?.getOrNull(index) ?: return
        select(index)
        val review = ready.map.files.firstOrNull { it.file.path == step.path } ?: return
        go?.invoke(ready, step, review) ?: openDiff(ready, step, review)
    }

    /** Asks for the current step's note and saves it in the tour file. An empty note removes it. */
    internal fun editNote() {
        val tour = tour ?: return
        val index = current ?: return
        val step = tour.steps[index]
        if (!canEdit()) return
        val text = askFor("Note on step ${index + 1}", step.note?.text.orEmpty(), "Your note on ${step.title}.") ?: return
        save(tour.withNote(step, text))
    }

    /** Asks for the note on the whole branch (shown above every step) and saves it. */
    internal fun editAbout() {
        val tour = tour ?: return
        if (!canEdit()) return
        val text = askFor("Note on the whole branch", tour.about, "What this branch is for, shown above every step.") ?: return
        save(tour.withAbout(text))
    }

    /** A tour file that can't be read isn't written over: the author's text in it would be lost. */
    private fun canEdit(): Boolean = notesState?.error == null && ready != null

    private fun askFor(title: String, initial: String, what: String): String? {
        ask?.let { return it(title, initial) }
        val path = notesState?.path ?: return null
        return Messages.showMultilineInputDialog(
            project,
            "$what\nSaved in $path: commit it so the reviewer sees it. Leave it empty to remove the note.",
            title,
            initial,
            null,
            null,
        )
    }

    private fun save(notes: TourNotes) {
        val ready = ready ?: return
        val path = notesState?.path ?: return
        val text = TourFiles.write(notes)
        try {
            WriteCommandAction.writeCommandAction(project).withName("Edit Tour Note").run<IOException> {
                val rootDir = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(ready.root) ?: throw IOException("can't find ${ready.root}")
                val folder = VfsUtil.createDirectoryIfMissing(rootDir, path.substringBeforeLast('/')) ?: throw IOException("can't make ${path.substringBeforeLast('/')}")
                val name = path.substringAfterLast('/')
                val file = folder.findChild(name) ?: folder.createChildData(this, name)
                // The exact bytes, LF line endings: a document save would use the IDE's line-ending setting (CRLF on Windows)
                VfsUtil.saveText(file, text)
            }
        } catch (e: IOException) {
            thisLogger().warn("Review Buddy: couldn't save the tour note", e)
            Messages.showErrorDialog(project, "Couldn't save $path: ${e.message}", "Review Buddy")
            return
        }
        reloadNotes()
    }

    // ---- showing ----

    private fun showWaiting(text: String, detail: String) {
        tour = null
        notesState = null
        current = null
        banner = null
        card = emptyList()
        setHeader(text, detail)
        aboutText.isVisible = false
        bannerRow.isVisible = false
        listOf(stepTitle, stepWhere, noteText).forEach { it.isVisible = false }
        updatingList = true
        listModel.clear()
        updatingList = false
        list.emptyText.text = text
    }

    /** Reads the tour file again and rebuilds the tour, staying on the same step. */
    private fun reloadNotes() {
        val ready = ready ?: return
        val flows = ready.flows ?: return
        val state = TourNotesState.load(ready.root, ready.map.diff.branch, ready.tour)
        notesState = state
        val built = TourBuilder.build(ready.map, flows, state.notes)
        tour = built
        current = currentKey?.let { key -> built.steps.indexOfFirst { it.key == key }.takeIf { it >= 0 } }
        banner = when {
            state.error != null -> TourText.unreadable(state.path, state.error)
            state.uncommitted -> TourText.uncommitted(state.path)
            else -> null
        }
        updatingList = true
        listModel.clear()
        stepRows = IntArray(built.steps.size)
        built.steps.forEachIndexed { i, step ->
            stepRows[i] = listModel.size()
            listModel.addElement(Row.Step(i, step))
            if (step.group != null) step.items.forEach { listModel.addElement(Row.Member(i, it, !step.identical(it))) }
        }
        if (built.unmatched.isNotEmpty()) {
            listModel.addElement(Row.Heading(TourText.unmatched(built) + if (built.part) "" else " (renamed or removed since?)"))
            built.unmatched.forEach { listModel.addElement(Row.Lost(it)) }
        }
        updatingList = false
        list.emptyText.text = TourText.header(built, null, reviewed(built))
        redraw()
    }

    /** The header, the branch note, the banner and the step box for the current step; the list's selection follows. */
    private fun redraw() {
        val tour = tour ?: return
        title = TourText.header(tour, current, reviewed(tour))
        card = TourText.card(tour, current)
        setHeader(title, if (tour.steps.isEmpty()) "" else "Next and Previous open each step's diff. Double-click a step to open it.")

        val about = TourText.about(tour)
        aboutText.text = about.orEmpty()
        aboutText.isVisible = about != null
        bannerRow.text.text = banner.orEmpty()
        bannerRow.isVisible = banner != null

        val step = current?.let(tour.steps::getOrNull)
        stepTitle.isVisible = card.isNotEmpty()
        stepTitle.text.text = card.firstOrNull().orEmpty()
        stepWhere.isVisible = step != null
        stepWhere.text = card.getOrNull(1)
        noteText.isVisible = step != null
        noteText.text = card.getOrNull(2).orEmpty()
        noteText.foreground = if (step?.notes?.isNotEmpty() == true) UIUtil.getLabelForeground() else UIUtil.getContextHelpForeground()

        updatingList = true
        val index = current
        val selected = list.selectedValue
        when {
            index == null -> list.clearSelection()
            // A member of the current group's step stays selected, so the arrow keys can walk the members
            selected is Row.Member && selected.step == index -> {}
            else -> {
                list.selectedIndex = stepRows[index]
                if (!clicking) list.ensureIndexIsVisible(stepRows[index])
            }
        }
        updatingList = false
        revalidate()
        repaint()
    }

    private fun reviewed(tour: Tour): Int = tour.steps.count { ticks.allTicked(it.tickKeys) }

    private fun setHeader(title: String, detail: String) {
        this.title = title
        header.text = TreeTabs.header(title, detail)
    }

    /**
     * The step's diff in Review Buddy's one diff tab: it replaces the diff shown before. The keyboard stays in the Tour,
     * so Next can be pressed again.
     */
    private fun openDiff(ready: ReviewSnapshot.Ready, step: TourStep, review: FileReview) {
        navigator.diffRequest(ready, review, step.member) { request ->
            if (!disposed) project.service<ReviewDiffTab>().show(request, focus = false)
        }
    }

    private fun openInEditor() {
        val ready = ready ?: return
        val step = current?.let { tour?.steps?.getOrNull(it) } ?: return
        val review = ready.map.files.firstOrNull { it.file.path == step.path } ?: return
        navigator.open(ready, review, step.member)
    }

    private fun toolbarActions(): DefaultActionGroup = DefaultActionGroup(
        object : DumbAwareAction("Previous Step", "Go back one step and open its diff", AllIcons.Actions.Back) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = canGoBack
            }
            override fun actionPerformed(e: AnActionEvent) = previous()
        },
        object : DumbAwareAction("Next Step", "Go to the next step and open its diff", AllIcons.Actions.Forward) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = canGoNext
            }
            override fun actionPerformed(e: AnActionEvent) = next()
        },
        object : DumbAwareAction("Reviewed, Next", "Tick the current step as reviewed and open the next (Ctrl+Enter)", AllIcons.Actions.Checked) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = tour?.steps?.isNotEmpty() == true
            }
            override fun actionPerformed(e: AnActionEvent) = reviewedNext()
        }.also { it.registerCustomShortcutSet(CustomShortcutSet(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, InputEvent.CTRL_DOWN_MASK)), this) },
        object : ToggleAction("Skip Reviewed", "Next passes over steps already ticked as reviewed", AllIcons.General.Filter), DumbAware {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun isSelected(e: AnActionEvent) = skipReviewed
            override fun setSelected(e: AnActionEvent, state: Boolean) {
                skipReviewed = state
            }
        },
        object : DumbAwareAction("Show Diff Against Base", "Open the current step's diff again", AllIcons.Actions.Diff) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = current != null
            }
            override fun actionPerformed(e: AnActionEvent) {
                current?.let(::activate)
            }
        }.also { it.registerCustomShortcutSet(ActionManager.getInstance().getAction("Diff.ShowDiff").shortcutSet, this) },
        object : DumbAwareAction("Open in Editor", "Open the current step's code", AllIcons.Actions.EditSource) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = current != null
            }
            override fun actionPerformed(e: AnActionEvent) = openInEditor()
        }.also { it.registerCustomShortcutSet(ActionManager.getInstance().getAction("EditSource").shortcutSet, this) },
        object : DumbAwareAction("Edit Note…", "Write the author's note on the current step, saved in the branch's tour file", AllIcons.Actions.Edit) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = current != null && canEdit()
            }
            override fun actionPerformed(e: AnActionEvent) = editNote()
        },
        object : DumbAwareAction("Edit Branch Note…", "Write the note on the whole branch, shown above every step", AllIcons.Actions.EditScheme) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = tour != null && canEdit()
            }
            override fun actionPerformed(e: AnActionEvent) = editAbout()
        },
        object : DumbAwareAction("Refresh", "Compare the branch with its base again and read the tour file again", AllIcons.Actions.Refresh) {
            override fun actionPerformed(e: AnActionEvent) = model.refresh()
        },
    )

    // ---- the list ----

    private sealed interface Row {
        data class Step(val index: Int, val step: TourStep) : Row

        /** A member of the same-edit group at step [step]; [other]: its edit has other names or values. */
        data class Member(val step: Int, val item: ReadingItem, val other: Boolean) : Row
        data class Heading(val text: String) : Row
        data class Lost(val note: TourNote) : Row
    }

    /** A tick box in front of each step and group member (headings and lost notes have none), then its text. */
    private inner class Renderer : ListCellRenderer<Row> {
        private val box = JBCheckBox().apply { isOpaque = false }
        private val text = Text()
        private val row = JPanel(BorderLayout()).apply {
            add(box, BorderLayout.WEST)
            add(text, BorderLayout.CENTER)
        }

        /** How far from a row's left edge a click lands on its tick box. */
        val boxWidth: Int get() = box.preferredSize.width

        /** How far a group member's row is indented, tick box included. */
        val memberIndent: Int get() = JBUI.scale(MEMBER_INDENT)

        /** The text and icon of the row drawn last. */
        val drawn: DrawnRow get() = DrawnRows.of(text)

        override fun getListCellRendererComponent(list: JList<out Row>, value: Row?, index: Int, selected: Boolean, hasFocus: Boolean): Component {
            val rendered = text.getListCellRendererComponent(list, value, index, selected, hasFocus)
            box.isSelected = when (value) {
                is Row.Step -> ticks.allTicked(value.step.tickKeys)
                is Row.Member -> ticks.isTicked(value.item.member.key)
                else -> return rendered
            }
            row.border = JBUI.Borders.emptyLeft(if (value is Row.Member) MEMBER_INDENT else 0)
            // From the list, not from the text: a text that isn't selected has no colour of its own and reports its
            // parent's, which is this panel, still in the selection colour if the row drawn before it was selected
            row.background = if (selected) list.selectionBackground else list.background
            row.isOpaque = true
            row.toolTipText = text.toolTipText
            return row
        }
    }

    private inner class Text : ColoredListCellRenderer<Row>() {
        override fun customizeCellRenderer(list: JList<out Row>, value: Row?, index: Int, selected: Boolean, hasFocus: Boolean) {
            when (value) {
                is Row.Step -> {
                    val step = value.step
                    val member = step.member
                    icon = member?.let(ChangeStyle::icon) ?: FileTypeManager.getInstance().getFileTypeByFileName(step.path.substringAfterLast('/')).icon
                    append("${value.index + 1}. ", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    // In front of the name, as in the Flows tab, so a long one can't push it out of view
                    if (ticks.anyOutdated(step.tickKeys)) append("${FlowsTree.OUTDATED_MARK} · ", ChangeStyle.OUTDATED)
                    if (step.group != null) {
                        icon = AllIcons.Actions.GroupBy
                        append(step.title, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                    } else if (member == null) {
                        // A whole file by its name and short place: the full path is in the tooltip
                        val short = step.short
                        append(short.name, SimpleTextAttributes.REGULAR_ATTRIBUTES)
                        if (short.place.isNotEmpty()) append("  ${short.place}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    } else {
                        append(step.title, ChangeStyle.attributes(member.kind))
                    }
                    if (step.notes.isNotEmpty()) append("  note", SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                    append("  ${step.change} · ${step.where}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    toolTipText = plainTooltip((listOf(TourText.row(step, value.index + 1)) + step.notes.map { "Author's note on ${it.label}: ${it.text}" }).joinToString(" · "))
                }
                is Row.Member -> {
                    val member = value.item.member
                    icon = ChangeStyle.icon(member)
                    if (ticks.isOutdated(member.key)) append("${FlowsTree.OUTDATED_MARK} · ", ChangeStyle.OUTDATED)
                    append(FlowText.describe(member), ChangeStyle.attributes(member.kind))
                    val detail = listOfNotNull(TourText.OTHER_NAMES.takeIf { value.other }, TourText.where(value.item))
                    append("  ${detail.joinToString(" · ")}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    toolTipText = plainTooltip("${value.item.path} · double-click or Enter opens its diff")
                }
                is Row.Heading -> append(value.text, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                is Row.Lost -> {
                    icon = AllIcons.General.Warning
                    append(value.note.label, SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    append("  ${value.note.text}", SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES)
                    toolTipText = plainTooltip("${value.note.label}: ${value.note.text}")
                }
                null -> {}
            }
        }
    }

    private companion object {
        const val SKIP_REVIEWED = "reviewbuddy.tour.skipReviewed"

        /** Two presses this many pixels apart are two clicks. */
        const val NEAR = 4

        /** A group member's row is indented by this much (unscaled) under its step. */
        const val MEMBER_INDENT = 24

        /** A read-only text that wraps at the tool window's width (a note can be long). */
        fun wrapped() = JBTextArea().apply {
            isEditable = false
            lineWrap = true
            wrapStyleWord = true
            isOpaque = false
            border = JBUI.Borders.empty(2, 8, 6, 8)
            font = JBUI.Fonts.label()
        }
    }
}
