package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.ex.EditorGutterComponentEx
import com.intellij.openapi.editor.impl.DocumentMarkupModel
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.project.Project

/**
 * The gutter markers of the project's comparison ([BranchReviewModel]), for [ChangeMarkerProvider] to read while IntelliJ
 * highlights a file. They appear with the change map, stay while a new comparison runs (no blinking after each commit),
 * and go when there is nothing to compare. Open editors are redrawn only when a marker changed: a refresh publishes up
 * to five snapshots, and most change nothing here.
 */
@Service(Service.Level.PROJECT)
class ChangeMarkers(private val project: Project) : Disposable {

    private val model = project.service<BranchReviewModel>()

    /** The comparison the markers come from (a click opens its diffs) and the markers. Read from any thread. */
    @Volatile
    var current: Pair<ReviewSnapshot.Ready, ChangeMarks>? = model.lastReady?.let { it to ChangeMarks.of(it) }
        private set

    /**
     * Asks IntelliJ to highlight the open files again, so their markers are worked out anew. `settingsChanged()` is the
     * one call that does it in both 2025.2 and 2026.2 without deprecated API (2026.2 deprecates both `restart` forms
     * 2025.2 has). Replaced in tests.
     */
    internal var redraw: () -> Unit = { DaemonCodeAnalyzer.getInstance(project).settingsChanged() }

    init {
        // Not called at once: this may be created by the provider during highlighting, which must not restart itself
        model.addLaterListener(this, ::show)
    }

    /** Starts the first comparison when an editor first asks for markers, so they come without opening the tool window. */
    fun ensureStarted() {
        // Tests show their own snapshots; a light test project isn't a git repository to compare
        if (!ApplicationManager.getApplication().isUnitTestMode) model.ensureStarted()
    }

    /** On the UI thread. */
    private fun show(snapshot: ReviewSnapshot) {
        val next = when (snapshot) {
            is ReviewSnapshot.Ready -> snapshot to ChangeMarks.of(snapshot)
            is ReviewSnapshot.Message -> null
            ReviewSnapshot.Comparing -> return
        }
        val changed = next?.second != current?.second
        current = next
        if (changed) redraw()
    }

    /**
     * Takes the icons out of the open editors. When the plugin is uninstalled or updated, IntelliJ redraws only the editors
     * on screen: an icon left in a background tab holds the plugin's classes, and IntelliJ then has to restart ("class
     * loader cannot be unloaded", phase 4j-4). By now the provider is gone, so nothing puts them back. When a project
     * closes, its editors are closed already and there is nothing to do.
     */
    override fun dispose() {
        EditorFactory.getInstance().allEditors.filter { it.project == project }.forEach { editor ->
            val markup = DocumentMarkupModel.forDocument(editor.document, project, false) ?: return@forEach
            markup.allHighlighters.filter { it.isOurIcon() }.forEach(markup::removeHighlighter)
            // The gutter keeps its own list of icons per line, and off screen nothing else makes it look again
            (editor.gutter as? EditorGutterComponentEx)?.revalidateMarkup()
        }
    }

    private fun RangeHighlighter.isOurIcon(): Boolean =
        (gutterIconRenderer as? LineMarkerInfo.LineMarkerGutterIconRenderer<*>)?.lineMarkerInfo?.icon === ChangeMarkerProvider.ICON
}
