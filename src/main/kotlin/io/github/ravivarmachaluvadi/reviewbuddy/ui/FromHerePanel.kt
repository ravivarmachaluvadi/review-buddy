package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.ActivityTracker
import com.intellij.ide.BrowserUtil
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DataSink
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ToggleAction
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
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiMethod
import com.intellij.psi.SmartPointerManager
import com.intellij.psi.SmartPsiElementPointer
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextArea
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.Diagram
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramAction
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramHit
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramSelection
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.FlowFromHere
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.FromHere
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.FromHereOptions
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.FromHerePlace
import io.github.ravivarmachaluvadi.reviewbuddy.graph.CallGraphBuilder
import io.github.ravivarmachaluvadi.reviewbuddy.graph.CallSequenceBuilder
import io.github.ravivarmachaluvadi.reviewbuddy.graph.EntryPoint
import io.github.ravivarmachaluvadi.reviewbuddy.graph.EntryPointKind
import io.github.ravivarmachaluvadi.reviewbuddy.graph.Flow
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ProjectCode
import io.github.ravivarmachaluvadi.reviewbuddy.graph.hasChange
import io.github.ravivarmachaluvadi.reviewbuddy.psi.CaretMethod
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.FlowLayout
import java.awt.Font
import java.awt.datatransfer.StringSelection
import java.awt.event.HierarchyEvent
import java.nio.file.Path
import java.util.concurrent.Callable
import javax.swing.BoxLayout
import javax.swing.JPanel
import javax.swing.SwingConstants
import javax.swing.Timer

/**
 * The "Flow from here" tab: the calls one method makes, in the order they run, as a numbered sequence diagram
 * ([FlowFromHere]). Started from the editor's right-click menu ([FlowFromHereAction]) on any Java method.
 *
 * - Above the diagram: the method, where it is reached from ("Reached from POST /orders"), and its size ("4 calls across 3
 *   classes").
 * - Toolbar: depth (1–6), and whether simple calls, library calls and private methods are drawn. Simple calls is the same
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
) : SimpleToolWindowPanel(true, true), Disposable {

    private val props = PropertiesComponent.getInstance(project)
    private val imports = project.service<ProjectImports>()
    private val depthBox = ComboBox((1..MAX_DEPTH).map { "Depth $it" }.toTypedArray()).apply {
        toolTipText = "How many levels of calls to follow: 1 is only the calls this method makes"
    }
    private val titleLabel = JBLabel().apply { font = JBFont.label().asBold() }
    private val reachedLabel = JBLabel()
    private val sizeLabel = JBLabel().apply { foreground = JBUI.CurrentTheme.ContextHelp.FOREGROUND }
    private val header = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        border = JBUI.Borders.empty(4, 8)
        add(titleLabel)
        add(reachedLabel)
        add(sizeLabel)
        isVisible = false
    }
    private val statusLabel = JBLabel("", SwingConstants.CENTER)
    private val fallbackText = JBTextArea().apply {
        isEditable = false
        font = JBFont.create(Font(Font.MONOSPACED, Font.PLAIN, 12))
        border = JBUI.Borders.empty(6, 8)
    }
    private val cards = CardLayout()
    private val center = JPanel(cards)
    private val browser: FlowLensBrowser? = if (jcefSupported) FlowLensBrowser(this, ::hit) else null

    /** Lights a step on the diagram, or none (null): Flow Lens, or [light] in the tests, which have no JCEF. */
    private val lightStep: ((DiagramSelection?) -> Unit)? = light ?: browser?.let { b -> { selection: DiagramSelection? -> b.select(selection) } }

    /** The method drawn from. A smart pointer follows it through edits and renames; it is null once the method is deleted. */
    private var pointer: SmartPsiElementPointer<PsiMethod>? = null

    /** Its name for the "no longer exists" line, kept from the last drawing. */
    private var methodName = ""

    private var current: FromHere? = null

    /** The text the browser (or the fallback) holds: a result with the same text isn't drawn again. */
    private var drawnSource: String? = null
    private var drawnTitle: String? = null

    /** The branch's changed methods, from the tool window's model, for the change colours. */
    private var changes: Map<String, ChangeKind> = emptyMap()

    /** The branch the tool window compared, for other plugins' actions; null while it is comparing. */
    private var compared: ReviewSnapshot.Ready? = null

    /** The "Show simple calls" value the drawing was made with: the model's view listener also fires for other reasons. */
    private var drawnWithSimpleCalls: Boolean? = null

    /** The step the diagram already shows as picked: the caret arriving there changes nothing. */
    private var lit: DiagramSelection? = null

    /** The next result goes to idea.log with its timing: a new start or Refresh, not every edit. */
    private var logNext = false

    private var filling = false

    /** Something changed while the tab was hidden, and the drawing hasn't been worked out since. */
    private var stale = false

    private val redrawTimer = Timer(redrawDelayMs) { recompute() }.apply { isRepeats = false }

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
        center.add(statusLabel, STATUS)
        center.add(JPanel(BorderLayout()).apply {
            add(JBLabel("<html>${DiagramPages.FALLBACK_NOTE}</html>").apply { border = JBUI.Borders.empty(6, 8) }, BorderLayout.NORTH)
            add(ScrollPaneFactory.createScrollPane(fallbackText), BorderLayout.CENTER)
        }, FALLBACK)
        browser?.let { center.add(it.component, BROWSER) }
        setContent(JPanel(BorderLayout()).apply {
            add(header, BorderLayout.NORTH)
            add(center, BorderLayout.CENTER)
        })
        toolbar = JPanel(BorderLayout()).apply {
            add(JPanel(FlowLayout(FlowLayout.LEFT, 4, 2)).apply { add(depthBox) }, BorderLayout.WEST)
            add(ActionManager.getInstance().createActionToolbar("ReviewBuddy.FromHere", toolbarActions(), true).also {
                it.targetComponent = this@FromHerePanel
            }.component, BorderLayout.EAST)
        }
        syncDepthBox(depth)
        depthBox.addActionListener { if (!filling) depth = depthBox.selectedIndex + 1 }
        showStatus(START)

        addHierarchyListener { event ->
            if (event.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && showing(this)) shown()
        }
        model.addListener(this, ::show)
        model.addViewListener(this) { if (drawnWithSimpleCalls != null && drawnWithSimpleCalls != model.showSimpleCalls) recompute() }
        // An import that began or ended: "No entry point found yet" comes or goes
        imports.addListener(this) { ApplicationManager.getApplication().invokeLater({ recompute() }, ModalityState.any(), project.disposed) }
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
        caretSettle.stop()
        caretDocument = null
    }

    /** Draws [method] from now on, and keeps it drawn as the code changes. On the UI thread. */
    fun drawFrom(method: PsiMethod) {
        pointer = SmartPointerManager.createPointer(method)
        methodName = listOfNotNull(method.containingClass?.name, method.name).joinToString(".")
        current = null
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
        if (app.isDispatchThread) redrawTimer.restart() else app.invokeLater({ redrawTimer.restart() }, ModalityState.any())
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
        val started = System.nanoTime()
        ReadAction.nonBlocking(Callable { work(pointer, options, changes) })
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

    private class Result(val drawn: FromHere, val reachedFrom: String)

    /** In a read action. Null when the method is gone. */
    private fun work(pointer: SmartPsiElementPointer<PsiMethod>, options: FromHereOptions, changes: Map<String, ChangeKind>): Result? {
        val method = pointer.element?.takeIf { it.isValid } ?: return null
        val drawn = FlowFromHere.draw(project, method, options, changes)
        val reached = FlowFromHere.reachedFrom(CallGraphBuilder(project).callersUp(method), ProjectCode.isTest(method), importing = imports.running)
        return Result(drawn, reached)
    }

    private fun showLine(label: JBLabel, text: String) {
        label.text = text
        label.toolTipText = plainTooltip(text)
    }

    private fun showResult(result: Result?, millis: Long) {
        computed++
        ActivityTracker.getInstance().inc()
        if (result == null) {
            current = null
            showStatus("$methodName no longer exists. $START")
            return
        }
        val diagram = result.drawn.diagram
        current = result.drawn
        methodName = diagram.title
        // A narrow tool window cuts a long line off (seen on apache/dolphinscheduler): hovering it shows all of it
        showLine(titleLabel, "From ${diagram.title}")
        showLine(reachedLabel, result.reachedFrom)
        showLine(sizeLabel, result.drawn.size)
        status = ""
        header.isVisible = true
        display(diagram)
        if (logNext || millis > SLOW_MS) LOG.info("Review Buddy: flow from ${diagram.title} worked out in $millis ms (${result.drawn.size})")
        logNext = false
    }

    private fun display(diagram: Diagram) {
        if (diagram.source != drawnSource) {
            draws++
            lit = null
            if (browser == null) {
                fallbackText.text = diagram.source
                fallbackText.caretPosition = 0
            } else {
                // The same method drawn again (an edit, a filter) keeps its zoom and position
                browser.load(diagram.source, keepView = diagram.title == drawnTitle)
            }
            drawnSource = diagram.source
            drawnTitle = diagram.title
        }
        cards.show(center, if (browser == null) FALLBACK else BROWSER)
    }

    private fun showStatus(text: String) {
        status = text
        statusLabel.text = text
        header.isVisible = false
        drawnSource = null
        cards.show(center, STATUS)
    }

    // ---- diagram → editor ----

    internal fun hit(hit: DiagramHit) {
        val drawn = current ?: return
        val place = FlowFromHere.place(drawn, hit) ?: return
        // The caret is about to land there: that's not a reason to pick the step again
        lit = hit.message?.let { DiagramSelection.Message(it) }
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
        val drawn = current?.takeIf { it.root.hasChange() } ?: return
        sink[SelectedFlow.KEY] = SelectedFlow(ready.root, ready.map, Flow(EntryPoint(EntryPointKind.METHOD, drawn.diagram.title), drawn.root), reachedFromLine)
    }

    private fun syncDepthBox(value: Int) {
        filling = true
        try {
            depthBox.selectedIndex = value - 1
        } finally {
            filling = false
        }
    }

    private fun toolbarActions() = DefaultActionGroup(
        toggle("Show Simple Calls", "Getters, setters, builder steps, exception constructors and result holders (the same setting as the Flows tab)",
            AllIcons.Actions.ToggleVisibility, { model.showSimpleCalls }, { model.showSimpleCalls = it }),
        toggle("Show Library Calls", "Library methods called on the project's types, e.g. a Spring Data repository's save",
            AllIcons.Nodes.PpLib, { libraryCalls }, { libraryCalls = it }),
        toggle("Show Private Methods", "Hidden private methods still show the calls they make",
            AllIcons.Nodes.C_private, { privateMethods }, { privateMethods = it }),
        object : DumbAwareAction("Refresh", "Work the diagram out again", AllIcons.Actions.Refresh) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = pointer != null
            }
            override fun actionPerformed(e: AnActionEvent) {
                logNext = true
                recompute()
            }
        },
        object : DumbAwareAction("Copy as Mermaid", "Copy the diagram as Mermaid text", AllIcons.Actions.Copy) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = current != null
            }
            override fun actionPerformed(e: AnActionEvent) = copyMermaid()
        },
        object : DumbAwareAction("Open in Browser", "Open the diagram in Flow Lens in your web browser", AllIcons.General.Web) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = current != null
            }
            override fun actionPerformed(e: AnActionEvent) = openInBrowser()
        },
        // Other plugins' actions for the calls drawn; empty without one
        ActionManager.getInstance().getAction(SelectedFlow.ACTIONS),
    )

    private fun toggle(text: String, description: String, icon: javax.swing.Icon, get: () -> Boolean, set: (Boolean) -> Unit) =
        object : ToggleAction(text, description, icon), DumbAware {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun isSelected(e: AnActionEvent) = get()
            override fun setSelected(e: AnActionEvent, state: Boolean) = set(state)
        }

    private companion object {
        val LOG = logger<FromHerePanel>()

        const val START = "Right-click a Java method and choose Flow from here"
        const val STATUS = "status"
        const val FALLBACK = "fallback"
        const val BROWSER = "browser"

        const val MAX_DEPTH = 6

        /** How long the code must rest before the diagram is drawn again. */
        const val REDRAW_DELAY_MS = 500

        /** How long the caret rests before its step lights. */
        const val CARET_DELAY_MS = 250

        /** A redraw slower than this goes to idea.log even when it came from an edit. */
        const val SLOW_MS = 500L

        const val DEPTH = "reviewbuddy.fromHere.depth"
        const val LIBRARY_CALLS = "reviewbuddy.fromHere.libraryCalls"
        const val PRIVATE_METHODS = "reviewbuddy.fromHere.privateMethods"
    }
}
