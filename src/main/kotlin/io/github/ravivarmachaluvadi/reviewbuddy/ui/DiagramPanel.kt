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
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.editor.Editor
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
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextArea
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.Diagram
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramAction
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramBridge
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramHit
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramKind
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.LegendEntry
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.LegendShape
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.MermaidGenerator
import io.github.ravivarmachaluvadi.reviewbuddy.graph.Flow
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowText
import io.github.ravivarmachaluvadi.reviewbuddy.graph.MethodNode
import io.github.ravivarmachaluvadi.reviewbuddy.graph.changedPathsOnly
import io.github.ravivarmachaluvadi.reviewbuddy.graph.withoutSimpleCalls
import io.github.ravivarmachaluvadi.reviewbuddy.psi.CaretMethod
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.CardLayout
import java.awt.Font
import java.awt.datatransfer.StringSelection
import java.nio.file.Path
import java.util.concurrent.Callable
import javax.swing.DefaultComboBoxModel
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingConstants
import javax.swing.Timer

/**
 * The Diagram tab: one flow of the branch as a diagram, drawn by Flow Lens.
 *
 * - Above it: which flow (by entry point), flowchart or sequence diagram, and which part of a sequence that was split.
 *   The flow follows the one picked in the Flows tab, and "Show simple calls" is the Flows tab's setting.
 * - With JCEF (the IDE's built-in browser): double-clicking a box or a message opens its method; each step of a walk
 *   (← →) moves the editor without taking the keyboard, so the walk can go on; moving the caret into a method on the
 *   diagram lights its box.
 * - Without JCEF: the Mermaid text, with Copy and "Open in browser" (a copy of Flow Lens opened by the system browser).
 */
class DiagramPanel internal constructor(
    private val project: Project,
    private val model: BranchReviewModel,
    jcefSupported: Boolean = DiagramPages.jcefAvailable(),
    private val browse: (Path) -> Unit = { BrowserUtil.browse(it) },
    /** Where a click goes, with or without the keyboard; null: to the editor. Tests record it instead. */
    private val go: ((MethodNode, Boolean) -> Unit)? = null,
    /** Tests put a stand-in for the browser in. */
    createView: (Disposable, (DiagramHit) -> Unit) -> DiagramView = { parent, onHit -> FlowLensBrowser(parent, onHit) },
) : SimpleToolWindowPanel(true, true), Disposable {

    private val navigator = CodeNavigator(project)
    private val flowBox = ComboBox<Choice>().apply { toolTipText = "The flow to draw, by its entry point" }
    private val kindBox = ComboBox(arrayOf("Flowchart", "Sequence diagram"))
    private val partBox = ComboBox<Choice>().apply { toolTipText = "A sequence diagram wider than 5 participants comes in parts" }
    private val statusLabel = JBLabel("", SwingConstants.CENTER)
    private val fallbackText = JBTextArea().apply {
        isEditable = false
        font = JBFont.create(Font(Font.MONOSPACED, Font.PLAIN, 12))
        border = JBUI.Borders.empty(6, 8)
    }
    private val cards = CardLayout()
    private val center = JPanel(cards)
    private val browser: DiagramView? = if (jcefSupported) createView(this, ::hit) else null

    val fallbackNote = DiagramPages.FALLBACK_NOTE

    private var ready: ReviewSnapshot.Ready? = null
    private var flows: List<Flow> = emptyList()
    private var diagrams: List<Diagram> = emptyList()
    private var shown: Diagram? = null

    /** What the browser was last handed: a refresh that gives the same text doesn't redraw it. */
    private var drawn: Diagram? = null

    /** The method whose box the diagram already shows as picked: the caret moving inside it changes nothing. */
    private var litKey: String? = null

    /** While the pickers are filled in code, their change events are ignored. */
    private var filling = false

    private var caretEditor: Editor? = null
    private var caretOffset = 0

    /** How many times the caret's place was read; tests wait on it. */
    internal var caretsRead = 0
        private set
    private val caretSettle = Timer(CARET_DELAY_MS) { caretEditor?.let { lightCaretMethod(it, caretOffset) } }.apply { isRepeats = false }

    /** What the box colours mean, from the styles the diagram itself uses, so the two can't drift apart. */
    val legend: List<LegendEntry> = MermaidGenerator.LEGEND

    /** One line under the pickers (it wraps in a narrow window), shown while a diagram is. */
    private val legendRow = JPanel(WrappingRowLayout(JBUI.scale(8), 0) { toolbarWidth() }).apply {
        border = JBUI.Borders.empty(0, 6, 4, 6)
        legend.forEach { entry ->
            add(JBLabel(entry.label, Swatch(entry), SwingConstants.LEFT).apply {
                font = JBUI.Fonts.smallFont()
                foreground = UIUtil.getContextHelpForeground()
            })
        }
        isVisible = false
    }

    val legendVisible: Boolean get() = legendRow.isVisible

    val isFallback: Boolean get() = browser == null
    val flowTitles: List<String> get() = flows.map { it.entryPoint.label }
    var flowIndex: Int
        get() = flowBox.selectedIndex
        set(value) {
            flowBox.selectedIndex = value
        }
    var kind: DiagramKind
        get() = if (kindBox.selectedIndex == 1) DiagramKind.SEQUENCE else DiagramKind.FLOWCHART
        set(value) {
            kindBox.selectedIndex = if (value == DiagramKind.SEQUENCE) 1 else 0
        }
    val partTitles: List<String> get() = diagrams.map { it.title }

    /** What the part picker lists: "Part 1 of 2" (the flow picker already names the flow). */
    val partLabels: List<String> get() = (0 until partBox.itemCount).map { partBox.getItemAt(it).toString() }

    /**
     * "Changed paths only" (phase 4i-3): draw only the paths that end in a change, and the calls no longer made. Off by
     * default; remembered for the project. Changing it draws a different diagram: from its part 1, fitted to the tab.
     */
    var changedPathsOnly: Boolean
        get() = PropertiesComponent.getInstance(project).getBoolean(CHANGED_PATHS_ONLY, false)
        set(value) {
            if (value == changedPathsOnly) return
            PropertiesComponent.getInstance(project).setValue(CHANGED_PATHS_ONLY, value, false)
            drawn = null // its title is the same, but don't keep the other drawing's zoom
            redraw(newDiagram = true)
        }

    /** The flow, kind and part pickers, for tests of where they are laid out. */
    internal val pickers: List<JComponent> get() = listOf(flowBox, kindBox, partBox)

    private val actions = ActionManager.getInstance().createActionToolbar("ReviewBuddy.Diagram", toolbarActions(), true).also {
        it.targetComponent = this
    }

    var part: Int
        get() = partBox.selectedIndex
        set(value) {
            partBox.selectedIndex = value
        }
    val shownSource: String? get() = shown?.source
    var status: String = ""
        private set

    init {
        center.add(statusLabel, STATUS)
        center.add(JPanel(BorderLayout()).apply {
            add(JBLabel("<html>$fallbackNote</html>").apply { border = JBUI.Borders.empty(6, 8) }, BorderLayout.NORTH)
            add(ScrollPaneFactory.createScrollPane(fallbackText), BorderLayout.CENTER)
        }, FALLBACK)
        browser?.let { center.add(it.component, BROWSER) }
        setContent(center)
        // The pickers wrap onto more rows in a narrow tab, beside the toolbar's buttons; the legend under them uses the
        // whole width. Each row works out its height from the tab's width now (see WrappingRowLayout).
        toolbar = JPanel(BorderLayout()).apply {
            add(JPanel(WrappingRowLayout(4, 2) { toolbarWidth() - actions.component.preferredSize.width }).apply {
                add(flowBox)
                add(kindBox)
                add(partBox)
            }, BorderLayout.CENTER)
            add(actions.component, BorderLayout.EAST)
            add(legendRow, BorderLayout.SOUTH)
        }
        partBox.isVisible = false

        flowBox.addActionListener { if (!filling) redraw(newDiagram = true) }
        kindBox.addActionListener { if (!filling) redraw(newDiagram = true) }
        partBox.addActionListener { if (!filling) diagrams.getOrNull(partBox.selectedIndex)?.let(::display) }

        model.addListener(this, ::show)
        model.addViewListener(this) { followFlowsTab() }
        if (browser != null) {
            EditorFactory.getInstance().eventMulticaster.addCaretListener(object : CaretListener {
                override fun caretPositionChanged(event: CaretEvent) {
                    if (event.editor.project != project) return
                    // Read here, where the editor holds the lock: a Swing timer later has no read access
                    caretEditor = event.editor
                    caretOffset = event.caret?.offset ?: return
                    caretSettle.restart()
                }
            }, this)
        }
    }

    /** The width the toolbar is about to be laid out in: the tab's now (a row's own width is the last layout's). */
    private fun toolbarWidth(): Int = width - insets.left - insets.right - (toolbar?.insets?.let { it.left + it.right } ?: 0)

    override fun dispose() {
        caretSettle.stop()
        caretEditor = null
    }

    internal fun show(snapshot: ReviewSnapshot) {
        when (snapshot) {
            is ReviewSnapshot.Comparing -> showStatus("Comparing with the base branch…")
            is ReviewSnapshot.Message -> {
                ready = null
                setFlows(emptyList())
                showStatus(snapshot.title)
            }
            is ReviewSnapshot.Ready -> {
                ready = snapshot
                val found = snapshot.flows
                when {
                    found == null -> {
                        setFlows(emptyList())
                        showStatus(snapshot.flowError ?: "Finding the flows…")
                    }
                    found.flows.isEmpty() -> {
                        setFlows(emptyList())
                        showStatus(if (snapshot.importing) FlowText.NOT_FOUND_YET else "No changed method on this branch is reached from an entry point")
                    }
                    else -> {
                        setFlows(found.flows)
                        redraw(newDiagram = false)
                    }
                }
            }
        }
    }

    /** Fills the flow picker, keeping the flow shown before (found again by its entry point) or else the Flows tab's. */
    private fun setFlows(next: List<Flow>) {
        val before = flows.getOrNull(flowBox.selectedIndex)
        flows = next
        val keep = listOfNotNull(before, model.selectedFlow).map { wanted -> next.indexOfFirst { sameFlow(it, wanted) } }.firstOrNull { it >= 0 } ?: 0
        filling = true
        try {
            flowBox.model = DefaultComboBoxModel(next.mapIndexed { i, flow -> Choice(i, flow.entryPoint.label) }.toTypedArray())
            if (next.isNotEmpty()) flowBox.selectedIndex = keep
        } finally {
            filling = false
        }
    }

    /** The Flows tab picked a flow, or "Show simple calls" changed. */
    private fun followFlowsTab() {
        val wanted = model.selectedFlow?.let { picked -> flows.indexOfFirst { sameFlow(it, picked) } } ?: -1
        if (wanted >= 0 && wanted != flowBox.selectedIndex) flowBox.selectedIndex = wanted else redraw(newDiagram = false)
    }

    /** Makes the diagrams of the picked flow and kind; [newDiagram] starts at part 1, otherwise the part is kept. */
    private fun redraw(newDiagram: Boolean) {
        val flow = flows.getOrNull(flowBox.selectedIndex) ?: return
        diagrams = when (kind) {
            DiagramKind.FLOWCHART -> listOf(MermaidGenerator.flowchart(flow, model.showSimpleCalls, changedPathsOnly))
            DiagramKind.SEQUENCE -> MermaidGenerator.sequence(flow, model.showSimpleCalls, changedPathsOnly = changedPathsOnly)
        }
        val keepPart = if (newDiagram) 0 else partBox.selectedIndex.coerceIn(0, diagrams.size - 1)
        filling = true
        try {
            partBox.model = DefaultComboBoxModel(diagrams.indices.map { i -> Choice(i, "Part ${i + 1} of ${diagrams.size}") }.toTypedArray())
            partBox.selectedIndex = keepPart
            partBox.isVisible = diagrams.size > 1
        } finally {
            filling = false
        }
        display(diagrams[keepPart])
    }

    private fun display(diagram: Diagram) {
        shown = diagram
        ActivityTracker.getInstance().inc() // the toolbar's buttons are asked again, not only at the next mouse move
        status = ""
        litKey = null
        legendRow.isVisible = true
        if (browser == null) {
            fallbackText.text = diagram.source
            fallbackText.caretPosition = 0
            cards.show(center, FALLBACK)
            return
        }
        if (diagram.source != drawn?.source) {
            // The same diagram drawn again (an edit, a refresh) keeps its zoom and position
            browser.load(diagram.source, keepView = DiagramBridge.keepsView(drawn, diagram))
            drawn = diagram
        }
        cards.show(center, BROWSER)
    }

    private fun showStatus(text: String) {
        shown = null
        ActivityTracker.getInstance().inc()
        diagrams = emptyList()
        status = text
        statusLabel.text = text
        partBox.isVisible = false
        legendRow.isVisible = false
        cards.show(center, STATUS)
    }

    // ---- diagram → editor ----

    /** A double-click opens the method and moves the keyboard there; a walk step only shows it, so ← → keep walking. */
    private fun hit(hit: DiagramHit) {
        val diagram = shown ?: return
        val method = DiagramBridge.target(diagram, hit) ?: return
        litKey = method.key // the caret is about to land in it: that's not a reason to pick it again
        (go ?: ::open)(method, hit.action == DiagramAction.OPEN)
    }

    /** A changed member is found by its signature in the file as it is now; any other method at the line it was found on. */
    private fun open(method: MethodNode, requestFocus: Boolean) {
        val ready = ready
        val item = ready?.flows?.readingOrder?.firstOrNull { it.member.key == method.key }
        val review = item?.let { found -> ready.map.files.firstOrNull { it.file.path == found.path } }
        if (item != null && review != null) navigator.open(ready, review, item.member, requestFocus) else navigator.open(method, requestFocus)
    }

    // ---- editor → diagram ----

    /** Runs from a Swing timer, which holds no read lock: everything that reads the code happens in the read action. */
    private fun lightCaretMethod(editor: Editor, offset: Int) {
        if (editor.isDisposed || shown == null) return
        val document = editor.document
        ReadAction.nonBlocking(Callable { PsiDocumentManager.getInstance(project).getPsiFile(document)?.let { CaretMethod.keyAt(it, offset) } })
            .expireWith(this)
            .finishOnUiThread(ModalityState.any()) { key ->
                caretsRead++
                val diagram = shown ?: return@finishOnUiThread
                if (key == null || key == litKey) return@finishOnUiThread
                val selection = DiagramBridge.selection(diagram, key) ?: return@finishOnUiThread
                litKey = key
                browser?.select(selection)
            }
            .submit(AppExecutorUtil.getAppExecutorService())
    }

    // ---- copy and open in browser ----

    fun copyMermaid() {
        shown?.let { CopyPasteManager.getInstance().setContents(StringSelection(it.source)) }
    }

    /** Writes Flow Lens with the shown diagram in (`<system folder>/review-buddy/diagrams/`) and opens it. */
    fun openInBrowser() {
        shown?.let { browse(DiagramPages.writeBrowserPage(it)) }
    }

    /** Tells other plugins' actions which flow is shown, with the steps drawn. */
    override fun uiDataSnapshot(sink: DataSink) {
        super.uiDataSnapshot(sink)
        val ready = ready ?: return
        val flow = flows.getOrNull(flowBox.selectedIndex)?.takeIf { shown != null } ?: return
        val steps = if (model.showSimpleCalls) flow.root else flow.root.withoutSimpleCalls()
        sink[SelectedFlow.KEY] = SelectedFlow(ready.root, ready.map, flow.copy(root = if (changedPathsOnly) steps.changedPathsOnly() else steps))
    }

    private fun toolbarActions() = DefaultActionGroup(
        object : DumbAwareAction("Refresh", "Compare the branch with its base again", AllIcons.Actions.Refresh) {
            override fun actionPerformed(e: AnActionEvent) = model.refresh()
        },
        object : DumbAwareAction("Copy as Mermaid", "Copy the diagram shown as Mermaid text", AllIcons.Actions.Copy) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = shown != null
            }
            override fun actionPerformed(e: AnActionEvent) = copyMermaid()
        },
        object : DumbAwareAction("Open in Browser", "Open the diagram shown in Flow Lens in your web browser", AllIcons.General.Web) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = shown != null
            }
            override fun actionPerformed(e: AnActionEvent) = openInBrowser()
        },
        object : ToggleAction("Changed Paths Only", "Draw only the paths that end in a change, and the calls no longer made", AllIcons.General.Filter), DumbAware {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun isSelected(e: AnActionEvent) = changedPathsOnly
            override fun setSelected(e: AnActionEvent, state: Boolean) {
                changedPathsOnly = state
            }
        },
        // Other plugins' actions for the flow shown; empty without one
        ActionManager.getInstance().getAction(SelectedFlow.ACTIONS),
    )

    /**
     * A legend entry's colours as a small box: its fill, and its border (dashed when the diagram's is). The SQL step's
     * entry is a small cylinder instead (phase 4f-2b), as the flowchart draws it.
     */
    internal class Swatch(private val entry: LegendEntry) : Icon {
        override fun getIconWidth() = JBUI.scale(14)
        override fun getIconHeight() = JBUI.scale(10)
        override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
            val g2 = g.create() as Graphics2D
            try {
                if (entry.shape == LegendShape.CYLINDER) return cylinder(g2, x, y)
                g2.color = Color.decode(entry.fill)
                g2.fillRect(x, y, iconWidth, iconHeight)
                g2.color = Color.decode(entry.stroke)
                if (entry.dashed) g2.stroke = BasicStroke(1f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 1f, floatArrayOf(3f, 2f), 0f)
                g2.drawRect(x, y, iconWidth - 1, iconHeight - 1)
            } finally {
                g2.dispose()
            }
        }

        /** An oval lid, straight sides and a rounded bottom: the top corners stay empty. */
        private fun cylinder(g2: Graphics2D, x: Int, y: Int) {
            val w = iconWidth - 1
            val lid = maxOf(2, iconHeight * 2 / 5) // the oval's height
            val bottom = y + iconHeight - 1
            val sidesFrom = y + lid / 2
            val sidesTo = bottom - lid / 2
            g2.color = Color.decode(entry.fill)
            g2.fillRect(x, sidesFrom, w + 1, sidesTo - sidesFrom + 1)
            g2.fillOval(x, bottom - lid, w + 1, lid + 1)
            g2.fillOval(x, y, w + 1, lid + 1)
            g2.color = Color.decode(entry.stroke)
            g2.drawOval(x, y, w, lid)
            g2.drawLine(x, sidesFrom, x, sidesTo)
            g2.drawLine(x + w, sidesFrom, x + w, sidesTo)
            g2.drawArc(x, bottom - lid, w, lid, 180, 180)
        }
    }

    /**
     * A picker entry. Two flows can have the same label (two jobs "Scheduled every 5000 ms"), and a combo box picks the
     * first entry equal to the one chosen, so each entry carries its place.
     */
    private data class Choice(val index: Int, val label: String) {
        override fun toString() = label
    }

    private companion object {
        const val STATUS = "status"
        const val FALLBACK = "fallback"
        const val BROWSER = "browser"

        /** "Changed paths only", for the project (phase 4i-3). */
        const val CHANGED_PATHS_ONLY = "reviewbuddy.diagram.changedPathsOnly"

        /** How long the caret rests before its box lights: moving through the code doesn't make the diagram flicker. */
        const val CARET_DELAY_MS = 250

        fun sameFlow(a: Flow, b: Flow) = a.entryPoint == b.entryPoint && a.root.method.key == b.root.method.key
    }
}
