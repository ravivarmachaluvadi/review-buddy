package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.ActivityTracker
import com.intellij.ide.BrowserUtil
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.DataSink
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.CaretEvent
import com.intellij.openapi.editor.event.CaretListener
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiMethod
import com.intellij.psi.SmartPointerManager
import com.intellij.psi.SmartPsiElementPointer
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.ui.CollectionListModel
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.Diagram
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramAction
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramHit
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramKind
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramSelection
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramStep
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.FlowFromHere
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.FromHere
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.FromHereOptions
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.FromHerePlace
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.PictureSize
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.StepNext
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.StepPress
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.StepRun
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.StepTree
import io.github.ravivarmachaluvadi.reviewbuddy.graph.CallPath
import io.github.ravivarmachaluvadi.reviewbuddy.graph.CallSequence
import io.github.ravivarmachaluvadi.reviewbuddy.graph.CallSequenceBuilder
import io.github.ravivarmachaluvadi.reviewbuddy.graph.CallSite
import io.github.ravivarmachaluvadi.reviewbuddy.graph.EntryPoint
import io.github.ravivarmachaluvadi.reviewbuddy.graph.EntryPointKind
import io.github.ravivarmachaluvadi.reviewbuddy.graph.Flow
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ProjectCode
import io.github.ravivarmachaluvadi.reviewbuddy.graph.Way
import io.github.ravivarmachaluvadi.reviewbuddy.graph.WayFinder
import io.github.ravivarmachaluvadi.reviewbuddy.graph.Ways
import io.github.ravivarmachaluvadi.reviewbuddy.graph.hasChange
import io.github.ravivarmachaluvadi.reviewbuddy.psi.CaretMethod
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import java.awt.BorderLayout
import java.awt.datatransfer.StringSelection
import java.awt.event.HierarchyEvent
import java.nio.file.Path
import java.util.concurrent.Callable
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.ListSelectionModel
import javax.swing.ScrollPaneConstants
import javax.swing.Timer

/**
 * The "Flow from here" tab: the calls one method makes, in the order they run, as a numbered sequence diagram or a flowchart
 * ([FlowFromHere]). Started from the editor's right-click menu ([FlowFromHereAction]) on any Java method.
 *
 * - Above the diagram: the method, where it is reached from ("Reached from POST /orders"), and its size ("4 calls across 3
 *   classes"). Under them "How work gets here" (phase 7g): every way that leads to the method ([WayFinder]). The one picked
 *   is drawn in front of the method; the only one is picked at once.
 * - The picture doesn't wait for the ways: they are looked for after it, and only when the code changed. Only a new method
 *   waits for them [waysWaitMs], so that its picture isn't drawn twice in a moment.
 * - Under them the switch "Whole picture | Step by step" (phase 9, [StepBar]). Step by step, the picture holds the calls gone through so
 *   far ([StepRun]), the newest lit, and the editor shows the line of each. After an edit it goes on from the same step.
 * - Toolbar: kind of picture (remembered per project), depth (1–6), and whether simple calls, library calls and private methods are drawn. Simple calls is the same
 *   setting as in the Flows and Diagram tabs; the others are remembered per project. Refresh, Copy as Mermaid, Open in
 *   Browser.
 * - Live: any change to the code (unsaved edits included) draws it again [redrawDelayMs] later, worked out in the
 *   background. A result with the same text isn't drawn again, so the diagram doesn't flicker while typing elsewhere.
 *   While the tab is hidden nothing is worked out; what changed is drawn once, when it shows.
 * - While the tool window has a branch compared, the methods the branch changed keep their change colours.
 * - With JCEF: a double-click on a step opens the method it calls; a walk step (← →) opens the line where the call is
 *   written, without taking the keyboard; the caret on a call's line lights its step. Without JCEF: the Mermaid text.
 */
class FromHerePanel(
    private val project: Project,
    private val model: BranchReviewModel,
    jcefSupported: Boolean = DiagramPages.jcefAvailable(),
    private val browse: (Path) -> Unit = { BrowserUtil.browse(it) },
    private val open: (FromHerePlace, Boolean) -> Unit = { place, focus -> CodeNavigator(project).open(place, focus) },
    redrawDelayMs: Int = REDRAW_DELAY_MS,
    caretDelayMs: Int = CARET_DELAY_MS,
    light: ((DiagramSelection?) -> Unit)? = null,
    /** Whether the tab is on screen; tests, which show no window, say so themselves. */
    private val showing: (FromHerePanel) -> Boolean = { it.isShowing },
    waysWaitMs: Int = WAYS_WAIT_MS,
    private val findWays: (PsiMethod) -> Ways = { WayFinder(project).find(it) },
) : SimpleToolWindowPanel(true, true), Disposable {

    private val props = PropertiesComponent.getInstance(project)
    private val imports = project.service<ProjectImports>()
    private val depthBox = ComboBox((1..MAX_DEPTH).map { "Depth $it" }.toTypedArray()).apply {
        toolTipText = "How many levels of calls to follow: 1 is only the calls this method makes"
    }
    private val kindBox = ComboBox(DiagramPages.KINDS)
    private val titleLabel = JBLabel().apply { font = JBFont.label().asBold() }
    private val reachedLabel = JBLabel()
    private val sizeLabel = JBLabel().apply { foreground = JBUI.CurrentTheme.ContextHelp.FOREGROUND }
    private val waysLabel = JBLabel().apply { border = JBUI.Borders.emptyTop(6) }
    private val waysModel = CollectionListModel<String>()
    private val waysList = object : JBList<String>(waysModel) {
        override fun getScrollableTracksViewportWidth() = true // a long row ends in "…"; hovering it shows all of it
    }.apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        accessibleContext.accessibleName = WAYS
        cellRenderer = object : SimpleListCellRenderer<String>() {
            override fun customize(list: JList<out String>, row: String, index: Int, selected: Boolean, hasFocus: Boolean) {
                putClientProperty("html.disable", true) // paths and topics are the repository's text
                text = row
                toolTipText = plainTooltip(row)
                isEnabled = !isRest(index)
            }
        }
        addListSelectionListener { event -> if (!filling && !event.valueIsAdjusting) pick(selectedIndex) }
    }
    private val waysPane = ScrollPaneFactory.createScrollPane(waysList).apply {
        horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
        alignmentX = LEFT_ALIGNMENT
    }
    private val header = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        border = JBUI.Borders.empty(4, 8)
        add(titleLabel)
        add(reachedLabel)
        add(sizeLabel)
        add(waysLabel)
        add(waysPane)
        isVisible = false
    }
    private val browser: FlowLensBrowser? = if (jcefSupported) FlowLensBrowser(this, ::hit, ::press) else null
    private val cards = DiagramCards(browser)

    /** Lights a step on the diagram, or none (null): Flow Lens, or [light] in the tests, which have no JCEF. */
    private val lightStep: ((DiagramSelection?) -> Unit)? = light ?: browser?.let { b -> { selection: DiagramSelection? -> b.select(selection) } }

    /** The method drawn from. A smart pointer follows it through edits and renames; it is null once the method is deleted. */
    private var pointer: SmartPsiElementPointer<PsiMethod>? = null

    /** Its name for the "no longer exists" line, kept from the last drawing. */
    private var methodName = ""

    /** What the last drawing is made from: another way or kind is drawn from it at once. */
    private var picture: Picture? = null

    /** Where the reader is, step by step; kept while the whole picture shows. */
    private var run: StepRun? = null

    /** What the reader switched to for this method; null: the flow's size says. */
    private var switched: Boolean? = null

    /** Whether the flow was too large to read in this window when it was opened, or its kind of picture changed ([PictureSize]). */
    private var tooLarge = false

    /** The code of a call gone into is being read, and what was pressed meanwhile. */
    private var reading = false
    private val waiting = ArrayDeque<StepPress>()

    /** The line the editor was just sent to by a step: the caret landing there picks nothing. */
    private var followed: FromHerePlace.Line? = null
    internal val bar = StepBar({ stepByStep = it }, ::press, ::follow) { width }.apply { isVisible = false }
    private var current: FromHere? = null

    /** The ways to the method, null until they are known, and the state of the code they were found in. */
    private var ways: Ways? = null
    private var waysStamp = -1L

    /** The way picked, by [Way.id]; "" for "None"; null while the reader hasn't picked: then the only way there is. */
    private var pickedId: String? = null

    /** The text [cards] holds: a result with the same text isn't drawn again. */
    private var drawnSource: String? = null

    /** What it is a drawing of: the same drawn again (an edit, a filter) keeps its zoom and position. */
    private var drawnOf: List<Any?>? = null

    /** The branch's changed methods, from the tool window's model, for the change colours. */
    private var changes: Map<String, ChangeKind> = emptyMap()

    /** The branch the tool window compared, for other plugins' actions; null while it is comparing. */
    private var compared: ReviewSnapshot.Ready? = null

    /** The "Show simple calls" value the drawing was made with: the model's view listener also fires for other reasons. */
    private var drawnWithSimpleCalls: Boolean? = null
    private var drawnWithConditions: Boolean? = null

    /** The step the diagram already shows as picked: the caret arriving there changes nothing. */
    private var lit: DiagramSelection? = null

    /** The next result goes to idea.log with its timing: a new start or Refresh, not every edit. */
    private var logNext = false

    private var filling = false

    /** Something changed while the tab was hidden, and the drawing hasn't been worked out since. */
    private var stale = false

    private val redrawTimer = Timer(redrawDelayMs) { recompute() }.apply { isRepeats = false }

    /** While it runs, a new method's picture waits for the ways. */
    private val waysWait = Timer(waysWaitMs) { render() }.apply { isRepeats = false }

    private var caretDocument: Document? = null
    private var caretOffset = 0
    private var caretLine = 0
    private var caretColumn = 0
    private val caretSettle = Timer(caretDelayMs) { caretDocument?.let { lightCaret(it, caretOffset, caretLine, caretColumn) } }.apply { isRepeats = false }

    /** How many results were worked out, and how many of them changed what is drawn (for the tests). */
    var computed = 0
        private set
    var draws = 0
        private set

    /** How many caret positions were read and matched against the diagram (for the tests). */
    var caretsRead = 0
        private set

    val isFallback: Boolean get() = browser == null
    val shownSource: String? get() = current?.diagram?.source
    var status: String = START
        private set
    val titleLine: String get() = titleLabel.text
    val reachedFromLine: String get() = reachedLabel.text
    val sizeLine: String get() = sizeLabel.text
    val lineTooltips: List<String?> get() = listOf(titleLabel, reachedLabel, sizeLabel).map { it.toolTipText }

    /** What the page was told is the newest step; null for the whole picture (for the tests, as [stepping]). */
    internal var newest: DiagramStep? = null
        private set
    internal val stepping: Boolean get() = reading

    var stepByStep: Boolean
        get() = run != null && (switched ?: tooLarge)
        set(value) {
            switched = value
            if (picture != null) render()
        }

    val waysKnown: Boolean get() = ways != null
    val waysVisible: Boolean get() = waysPane.isVisible
    val waysTitle: String get() = waysLabel.text

    /** The list's rows: "None", the ways, and what isn't listed. */
    val wayRows: List<String> get() = waysModel.items
    val rowsInView: Int get() = waysList.visibleRowCount
    var pickedRow: Int
        get() = waysList.selectedIndex
        set(value) {
            waysList.selectedIndex = value
        }

    internal fun rowTooltip(index: Int): String? =
        (waysList.cellRenderer.getListCellRendererComponent(waysList, waysModel.getElementAt(index), index, false, false) as JComponent).toolTipText

    var kind: DiagramKind
        get() = if (props.getValue(KIND) == DiagramKind.FLOWCHART.name) DiagramKind.FLOWCHART else DiagramKind.SEQUENCE
        set(value) {
            if (value != kind) props.setValue(KIND, value.name, DiagramKind.SEQUENCE.name)
            syncKindBox()
            if (current == null) return
            judgeSize()
            render()
        }

    var depth: Int
        get() = props.getInt(DEPTH, CallSequenceBuilder.DEFAULT_DEPTH).coerceIn(1, MAX_DEPTH)
        set(value) {
            val next = value.coerceIn(1, MAX_DEPTH)
            syncDepthBox(next)
            if (next == depth) return
            props.setValue(DEPTH, next, CallSequenceBuilder.DEFAULT_DEPTH)
            recompute()
        }
    var libraryCalls: Boolean
        get() = props.getBoolean(LIBRARY_CALLS, true)
        set(value) {
            if (value == libraryCalls) return
            props.setValue(LIBRARY_CALLS, value, true)
            recompute()
        }
    var privateMethods: Boolean
        get() = props.getBoolean(PRIVATE_METHODS, true)
        set(value) {
            if (value == privateMethods) return
            props.setValue(PRIVATE_METHODS, value, true)
            recompute()
        }

    init {
        setContent(JPanel(BorderLayout()).apply {
            add(JPanel(BorderLayout()).apply {
                add(header, BorderLayout.NORTH)
                add(bar, BorderLayout.CENTER)
            }, BorderLayout.NORTH)
            add(cards, BorderLayout.CENTER)
        })
        toolbar = JPanel(BorderLayout()).apply {
            val actions = ActionManager.getInstance().createActionToolbar("ReviewBuddy.FromHere", toolbarActions(), true).also {
                it.targetComponent = this@FromHerePanel
            }.component
            // As in the Diagram tab: in a narrow window the two boxes go under each other
            add(JPanel(WrappingRowLayout(4, 2) { this@FromHerePanel.width - actions.preferredSize.width }).apply {
                add(kindBox)
                add(depthBox)
            }, BorderLayout.CENTER)
            add(actions, BorderLayout.EAST)
        }
        syncDepthBox(depth)
        syncKindBox()
        kindBox.addActionListener { if (!filling) kind = if (kindBox.selectedIndex == 0) DiagramKind.FLOWCHART else DiagramKind.SEQUENCE }
        depthBox.addActionListener { if (!filling) depth = depthBox.selectedIndex + 1 }
        showStatus(START)

        addHierarchyListener { event ->
            if (event.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && showing(this)) shown()
        }
        model.addListener(this, ::show)
        model.addViewListener(this) {
            if (drawnWithSimpleCalls != null && drawnWithSimpleCalls != model.showSimpleCalls) recompute()
            if (current != null && drawnWithConditions != model.showConditions) render()
        }
        // An import that began or ended: "No entry point found yet" comes or goes
        imports.addListener(this) {
            ApplicationManager.getApplication().invokeLater({
                waysStamp = -1
                recompute()
            }, ModalityState.any(), project.disposed)
        }
        project.messageBus.connect(this).subscribe(PsiModificationTracker.TOPIC, PsiModificationTracker.Listener { codeChanged() })
        if (lightStep != null) {
            EditorFactory.getInstance().eventMulticaster.addCaretListener(object : CaretListener {
                override fun caretPositionChanged(event: CaretEvent) {
                    if (event.editor.project != project || pointer == null) return
                    // Read here, where the editor holds the lock: a Swing timer later has no read access
                    val document = event.editor.document
                    val offset = event.caret?.offset ?: return
                    caretDocument = document
                    caretOffset = offset
                    caretLine = document.getLineNumber(offset)
                    // In characters, as the calls' columns are: a tab is one (the editor's own column counts it as several)
                    caretColumn = offset - document.getLineStartOffset(caretLine)
                    caretSettle.restart()
                }
            }, this)
        }
    }

    override fun dispose() {
        redrawTimer.stop()
        waysWait.stop()
        caretSettle.stop()
        caretDocument = null
        pointer = null // a change of the code that is still on its way to the UI thread starts nothing any more
    }

    /** Draws [method] from now on, and keeps it drawn as the code changes. On the UI thread. */
    fun drawFrom(method: PsiMethod) {
        pointer = SmartPointerManager.createPointer(method)
        methodName = listOfNotNull(method.containingClass?.name, method.name).joinToString(".")
        current = null
        picture = null
        run = null
        switched = null
        reading = false
        waiting.clear()
        ways = null
        waysStamp = -1
        pickedId = null
        waysWait.stop()
        logNext = true
        recompute()
    }

    /** The tool window's branch: its changed methods are coloured. "Comparing" keeps the old colours until the new ones come. */
    internal fun show(snapshot: ReviewSnapshot) {
        compared = snapshot as? ReviewSnapshot.Ready
        ActivityTracker.getInstance().inc() // the toolbar's buttons are asked again, not only at the next mouse move
        val next = when (snapshot) {
            is ReviewSnapshot.Ready -> FlowFromHere.changesOf(snapshot.map)
            is ReviewSnapshot.Message -> emptyMap()
            ReviewSnapshot.Comparing -> return
        }
        if (next == changes) return
        changes = next
        recompute()
    }

    /** The tab came on screen: what changed while it was hidden is worked out now, once. */
    private fun shown() {
        if (stale) recompute()
    }

    // ---- working it out ----

    /** Any change to the code: draw again once the typing settles. Called on whatever thread changed the code. */
    private fun codeChanged() {
        if (pointer == null) return
        val app = ApplicationManager.getApplication()
        if (app.isDispatchThread) redrawTimer.restart() else app.invokeLater({ if (pointer != null) redrawTimer.restart() }, ModalityState.any())
    }

    /**
     * Works the drawing out in the background (waiting for indexing if needed); a newer request cancels an older one. While
     * the tab is hidden it only notes that something changed (phase 4j-3): [shown] works it out.
     */
    private fun recompute() {
        val pointer = pointer ?: return
        redrawTimer.stop()
        stale = !showing(this)
        if (stale) return
        val options = FromHereOptions(depth = depth, simpleCalls = model.showSimpleCalls, libraryCalls = libraryCalls, privateMethods = privateMethods)
        val changes = changes
        val opened = run?.opened.orEmpty()
        val started = System.nanoTime()
        ReadAction.nonBlocking(Callable { work(pointer, options, changes, opened) })
            .inSmartMode(project)
            .expireWith(this)
            .coalesceBy(this)
            .finishOnUiThread(ModalityState.any()) { result ->
                if (pointer !== this.pointer) return@finishOnUiThread // another method was picked meanwhile
                drawnWithSimpleCalls = options.simpleCalls
                showResult(result, (System.nanoTime() - started) / 1_000_000)
            }
            .submit(AppExecutorUtil.getAppExecutorService())
    }

    private class Picture(val sequence: CallSequence, val steps: StepTree, val options: FromHereOptions, val changes: Map<String, ChangeKind>, val isTest: Boolean) {
        /** The whole of it, for its size and for other plugins' actions, whatever is drawn. */
        val whole: FromHere by lazy { FlowFromHere.diagram(sequence, options, changes) }
    }

    /** In a read action. Null when the method is gone. */
    private fun work(pointer: SmartPsiElementPointer<PsiMethod>, options: FromHereOptions, changes: Map<String, ChangeKind>, opened: Set<CallPath>): Picture? {
        val method = pointer.element?.takeIf { it.isValid } ?: return null
        return Picture(CallSequenceBuilder(project, options.depth).build(method), steps(method, opened, options), options, changes, ProjectCode.isTest(method))
    }

    /** A flow that can't be read in this window opens step by step. Not asked again for an edit or a new window size: the picture would change under the reader. */
    private fun judgeSize() {
        val picture = picture ?: return
        val whole = if (kind == DiagramKind.SEQUENCE) picture.whole else FlowFromHere.diagram(picture.sequence, picture.options, picture.changes, kind = kind, conditions = model.showConditions)
        val room = cards.size
        tooLarge = !PictureSize.readable(whole.diagram, if (room.width > 0) room.width else USUAL_WIDTH, if (room.height > 0) room.height else USUAL_HEIGHT)
    }

    private fun steps(method: PsiMethod, opened: Set<CallPath>, options: FromHereOptions) =
        StepTree(CallSequenceBuilder.steps(project, opened, privates = !options.privateMethods).build(method), opened)

    // ---- step by step ----

    /** A button of the [bar], or an arrow key on the picture. What can't be done now does nothing. */
    internal fun press(press: StepPress) {
        if (!stepByStep) return
        waiting += press
        if (!reading) pressWaiting()
    }

    private fun pressWaiting() {
        var moved = false
        var site: CallSite? = null
        while (true) {
            val press = waiting.firstOrNull() ?: break
            val run = run ?: break
            val opens = run.opens(press)
            if (opens != null) {
                read(opens)
                break
            }
            waiting.removeFirst()
            if (!run.can(press)) continue
            val next = run.press(press)
            this.run = next
            moved = true
            // The newest step's line, or that of the condition when nothing came before it
            site = if (next.step != run.step || next.next !is StepNext.Question) next.lastSite else (next.next as StepNext.Question).site
        }
        if (moved) {
            render()
            site?.let(::follow)
        }
    }

    /** Reads the code of a call that is gone into for the first time, in the background; then the presses go on. */
    private fun read(opened: Set<CallPath>) {
        val pointer = pointer ?: return
        val picture = picture ?: return
        reading = true
        ReadAction.nonBlocking(Callable { pointer.element?.takeIf { it.isValid }?.let { steps(it, opened, picture.options) } })
            .inSmartMode(project)
            .expireWith(this)
            .coalesceBy(this, bar)
            .finishOnUiThread(ModalityState.any()) { tree ->
                if (pointer !== this.pointer) return@finishOnUiThread
                reading = false
                val now = this.picture
                if (tree == null || now == null) {
                    waiting.clear()
                    return@finishOnUiThread
                }
                run = run?.with(tree, now.options, now.changes)
                pressWaiting()
            }
            .submit(AppExecutorUtil.getAppExecutorService())
    }

    /** The editor shows the line of a step, or of a condition, and the keyboard stays where it is. */
    private fun follow(site: CallSite) {
        val place = FromHerePlace.Line(site.filePath ?: return, site.line ?: return, site.column)
        followed = place
        open(place, false)
    }

    /** Looks for the ways to the method in the background, unless they are those of the code as it is. */
    private fun lookForWays() {
        val pointer = pointer ?: return
        if (ways != null && waysStamp == PsiModificationTracker.getInstance(project).modificationCount) return
        val started = System.nanoTime()
        ReadAction.nonBlocking(Callable {
            pointer.element?.takeIf { it.isValid }?.let { PsiModificationTracker.getInstance(project).modificationCount to findWays(it) }
        })
            .inSmartMode(project)
            .expireWith(this)
            .coalesceBy(this, WAYS)
            .finishOnUiThread(ModalityState.any()) { found ->
                if (found == null || pointer !== this.pointer) return@finishOnUiThread
                waysStamp = found.first
                ways = found.second
                val millis = (System.nanoTime() - started) / 1_000_000
                if (millis > SLOW_MS) LOG.info("Review Buddy: the ways to $methodName found in $millis ms")
                waysWait.stop()
                render()
            }
            .submit(AppExecutorUtil.getAppExecutorService())
    }

    /** The way to draw: the one picked, if it is still there; else the only one, unless "None" was picked. */
    private fun way(): Way? {
        val ways = ways ?: return null
        if (pickedId == "") return null
        return ways.ways.firstOrNull { it.id == pickedId } ?: ways.ways.singleOrNull()?.takeIf { ways.rest() == null }
    }

    /** Step by step begins with the method: the way to it is in front only when the reader picked it. */
    private fun drawnWay(): Way? = if (stepByStep && pickedId == null) null else way()

    /** A row picked in the list. The one that counts the rest is none: the row before stays. */
    private fun pick(row: Int) {
        val ways = ways ?: return
        if (row < 0) return
        if (isRest(row)) {
            fillWays()
            return
        }
        pickedId = if (row == 0) "" else ways.ways[row - 1].id
        render()
    }

    private fun isRest(row: Int) = ways?.let { row > it.ways.size } == true

    private fun fillWays() {
        val ways = ways
        val listed = ways != null && ways.ways.isNotEmpty()
        waysLabel.isVisible = listed
        waysPane.isVisible = listed
        filling = true
        try {
            val rows = if (ways == null || !listed) emptyList() else listOf(NO_WAY) + ways.rows() + listOfNotNull(ways.rest())
            if (rows != waysModel.items) waysModel.replaceAll(rows)
            if (ways == null || !listed) return
            val all = ways.ways.size + ways.more
            waysLabel.text = "$WAYS: ${if (ways.uncounted) "more than " else ""}$all ${if (all == 1) "way" else "ways"}"
            waysList.visibleRowCount = minOf(rows.size, if (stepByStep) SHOWN_ROWS_IN_STEPS else SHOWN_ROWS)
            val row = drawnWay()?.let { ways.ways.indexOf(it) + 1 } ?: 0
            if (row != waysList.selectedIndex) {
                waysList.selectedIndex = row
                waysList.ensureIndexIsVisible(row)
            }
        } finally {
            filling = false
        }
    }

    private fun showLine(label: JBLabel, text: String) {
        label.text = text
        label.toolTipText = plainTooltip(text)
    }

    private fun showResult(result: Picture?, millis: Long) {
        computed++
        ActivityTracker.getInstance().inc()
        if (result == null) {
            current = null
            picture = null
            run = null
            waysWait.stop()
            showStatus("$methodName no longer exists. $START")
            return
        }
        val first = picture == null
        picture = result
        val run = run
        if (run == null) {
            this.run = StepRun.start(result.steps, result.options, result.changes)
            judgeSize()
        } else if (result.steps.opened.containsAll(run.opened)) {
            this.run = run.with(result.steps, result.options, result.changes)
        } else {
            recompute() // a call was gone into while the code was read: once more, with that call
        }
        methodName = result.sequence.start.display
        if (logNext || millis > SLOW_MS) LOG.info("Review Buddy: flow from $methodName worked out in $millis ms")
        logNext = false
        lookForWays()
        if (ways == null && (first || waysWait.isRunning)) {
            if (first) waysWait.restart()
        } else {
            render()
        }
    }

    /** Draws the last picture with the way and the kind picked. On the UI thread; nothing is looked up. */
    private fun render() {
        val picture = picture ?: return
        val run = run.takeIf { stepByStep }
        val way = drawnWay()
        val drawn = if (run == null) {
            FlowFromHere.diagram(picture.sequence, picture.options, picture.changes, kind = kind, way = way, conditions = model.showConditions)
        } else {
            FlowFromHere.diagram(run, picture.options, picture.changes, kind, way, model.showConditions)
        }
        current = drawn
        drawnWithConditions = model.showConditions
        ActivityTracker.getInstance().inc()
        // A narrow tool window cuts a long line off (seen on apache/dolphinscheduler): hovering it shows all of it
        showLine(titleLabel, "From ${drawn.diagram.title}")
        showLine(reachedLabel, ways?.let { FlowFromHere.reachedFrom(it, picture.isTest, imports.running) } ?: LOOKING)
        showLine(sizeLabel, if (run == null) drawn.size else "In the whole picture: " + picture.whole.size.replaceFirstChar(Char::lowercase))
        bar.show(run != null, this.run)
        bar.isVisible = true
        depthBox.isEnabled = run == null
        fillWays()
        status = ""
        header.isVisible = true
        display(drawn.diagram, listOf(drawn.diagram.title, drawn.diagram.kind, way?.id, run != null), run?.let { DiagramStep(if (it.step == 0) null else drawn.callSites.keys.lastOrNull()) })
    }

    private fun display(diagram: Diagram, of: List<Any?>, step: DiagramStep?) {
        if (diagram.source != drawnSource || step != newest) {
            draws++
            lit = null
            newest = step
            cards.load(diagram, keepView = of == drawnOf, step)
            drawnSource = diagram.source
            drawnOf = of
        }
        cards.showDiagram()
    }

    private fun showStatus(text: String) {
        status = text
        header.isVisible = false
        bar.isVisible = false
        drawnSource = null
        cards.showStatus(text)
    }

    // ---- diagram → editor ----

    internal fun hit(hit: DiagramHit) {
        val drawn = current ?: return
        val place = FlowFromHere.place(drawn, hit) ?: return
        // The caret is about to land there: that's not a reason to pick the step again
        lit = hit.message?.let { DiagramSelection.Message(it) } ?: (hit.node ?: hit.to)?.let { DiagramSelection.Box(it) }
        open(place, hit.action == DiagramAction.OPEN)
    }

    // ---- editor → diagram ----

    /**
     * Lights the step the caret is on ([FlowFromHere.selection]); outside the drawn code it clears the highlight, once
     * (phase 4i-2: the last lit step stayed lit and the rest dimmed). Runs from a Swing timer, which holds no read lock:
     * everything that reads the code happens in the read action.
     */
    private fun lightCaret(document: Document, offset: Int, line: Int, column: Int) {
        if (current == null) return
        ReadAction.nonBlocking(Callable {
            val file = PsiDocumentManager.getInstance(project).getPsiFile(document)
            file?.virtualFile?.path to file?.let { CaretMethod.keyAt(it, offset) }
        })
            .expireWith(this)
            .finishOnUiThread(ModalityState.any()) { (path, key) ->
                caretsRead++
                val drawn = current ?: return@finishOnUiThread
                val selection = FlowFromHere.selection(drawn, path, line, key, column)
                val followed = followed
                this.followed = null
                if (followed != null && followed.filePath == path && followed.line == line) {
                    lit = selection
                    return@finishOnUiThread
                }
                if (selection == lit) return@finishOnUiThread
                lit = selection
                lightStep?.invoke(selection)
            }
            .submit(AppExecutorUtil.getAppExecutorService())
    }

    // ---- toolbar ----

    fun copyMermaid() {
        current?.let { CopyPasteManager.getInstance().setContents(StringSelection(it.diagram.source)) }
    }

    fun openInBrowser() {
        current?.let { browse(DiagramPages.writeBrowserPage(it.diagram, prefix = "from-")) }
    }

    /** Tells other plugins' actions what is drawn, if the branch changed any of it. */
    override fun uiDataSnapshot(sink: DataSink) {
        super.uiDataSnapshot(sink)
        val ready = compared ?: return
        // All of it also step by step: what these actions are about is the flow, not how far the reader is
        val drawn = (if (stepByStep) picture?.whole else current)?.takeIf { it.root.hasChange() } ?: return
        sink[SelectedFlow.KEY] = SelectedFlow(ready.root, ready.map, Flow(EntryPoint(EntryPointKind.METHOD, drawn.diagram.title), drawn.root), reachedFromLine.takeIf { ways != null })
    }

    private fun syncDepthBox(value: Int) {
        filling = true
        try {
            depthBox.selectedIndex = value - 1
        } finally {
            filling = false
        }
    }

    private fun syncKindBox() {
        filling = true
        try {
            kindBox.selectedIndex = if (kind == DiagramKind.FLOWCHART) 0 else 1
        } finally {
            filling = false
        }
    }

    private fun toolbarActions() = DefaultActionGroup(
        DiagramActions.toggle("Show Simple Calls", "Getters, setters, builder steps, exception constructors and result holders (the same setting as the Flows tab)",
            AllIcons.Actions.ToggleVisibility, { model.showSimpleCalls }, { model.showSimpleCalls = it }),
        DiagramActions.toggle("Show Library Calls", "Library methods called on the project's types, e.g. a Spring Data repository's save",
            AllIcons.Nodes.PpLib, { libraryCalls }, { libraryCalls = it }),
        DiagramActions.toggle("Show Private Methods", "Hidden private methods still show the calls they make",
            AllIcons.Nodes.C_private, { privateMethods }, { privateMethods = it }),
        DiagramActions.conditions(model),
        DiagramActions.button("Refresh", "Work the diagram out again", AllIcons.Actions.Refresh, { pointer != null }) {
            logNext = true
            waysStamp = -1
            recompute()
        },
        DiagramActions.button("Copy as Mermaid", "Copy the diagram as Mermaid text", AllIcons.Actions.Copy, { current != null }, ::copyMermaid),
        DiagramActions.button("Open in Browser", "Open the diagram in Flow Lens in your web browser", AllIcons.General.Web, { current != null }, ::openInBrowser),
        // Other plugins' actions for the calls drawn; empty without one
        ActionManager.getInstance().getAction(SelectedFlow.ACTIONS),
    )

    private companion object {
        val LOG = logger<FromHerePanel>()

        const val START = "Right-click a Java method and choose Flow from here"
        const val WAYS = "How work gets here"
        const val NO_WAY = "None: only what it calls"
        const val LOOKING = "Looking for what calls it…"

        /** Rows of the list shown before it scrolls. */
        const val SHOWN_ROWS = 6

        /** The buttons need room too, and what is left is the picture's. */
        const val SHOWN_ROWS_IN_STEPS = 2

        /** How long a new method's picture waits for the ways to it. */
        const val WAYS_WAIT_MS = 700

        const val MAX_DEPTH = 6

        /** How long the code must rest before the diagram is drawn again. */
        const val REDRAW_DELAY_MS = 500

        /** The room of a picture that isn't laid out yet. */
        const val USUAL_WIDTH = 700
        const val USUAL_HEIGHT = 600

        /** How long the caret rests before its step lights. */
        const val CARET_DELAY_MS = 250

        /** A redraw slower than this goes to idea.log even when it came from an edit. */
        const val SLOW_MS = 500L

        const val KIND = "reviewbuddy.fromHere.kind"
        const val DEPTH = "reviewbuddy.fromHere.depth"
        const val LIBRARY_CALLS = "reviewbuddy.fromHere.libraryCalls"
        const val PRIVATE_METHODS = "reviewbuddy.fromHere.privateMethods"
    }
}
