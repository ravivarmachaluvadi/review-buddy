package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.diff.chains.SimpleDiffRequestChain
import com.intellij.diff.editor.ChainDiffVirtualFile
import com.intellij.diff.editor.DiffEditorTabFilesManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import org.jetbrains.annotations.TestOnly

/**
 * The one editor tab Review Buddy shows diffs in, shared by every tab of the tool window and the gutter markers: each
 * diff replaces the one before, so reviewing 38 methods leaves one tab, not 38. The tab is named by the file
 * ([name]), because a path cut off at the tab's width doesn't say which file it is. IntelliJ titles a diff tab with its
 * request's title (`ChainDiffVirtualFile.getEditorTabName`), so the request carries that name.
 */
@Service(Service.Level.PROJECT)
class ReviewDiffTab(private val project: Project) {

    /** The tab opened last; it is closed when the next one opens. UI thread only. */
    private var tab: VirtualFile? = null

    private var openTab: (VirtualFile, Boolean) -> Unit = { file, focus -> DiffEditorTabFilesManager.getInstance(project).showDiffFile(file, focus) }
    private var closeTab: (VirtualFile) -> Unit = { file ->
        val editors = FileEditorManager.getInstance(project)
        val ex = editors as? FileEditorManagerEx
        closeIn(
            ex?.windows.orEmpty().toList(), file,
            holds = { window, it -> window.isFileOpen(it) },
            close = { window, it -> ex?.closeFile(it, window) },
            fallback = { if (editors.isFileOpen(it)) editors.closeFile(it) },
        )
    }

    /** Whether the reviewer pinned [VirtualFile]'s tab in any editor window: a pinned tab is theirs to close. */
    private var isPinned: (VirtualFile) -> Boolean = { file ->
        val windows = (FileEditorManager.getInstance(project) as? FileEditorManagerEx)?.windows.orEmpty().toList()
        pinnedIn(windows, file, holds = { window, it -> window.isFileOpen(it) }, pinned = { window, it -> window.isFilePinned(it) })
    }

    /**
     * Shows [request] in a tab named by its title (or a window, if the IDE is set to open diffs in windows). [focus] moves
     * the keyboard to it; the Tour leaves it in the tool window so Next can be pressed again. UI thread only.
     */
    fun show(request: SimpleDiffRequest, focus: Boolean): VirtualFile {
        val file = ChainDiffVirtualFile(SimpleDiffRequestChain(request), request.title.orEmpty())
        openTab(file, focus)
        val previous = tab
        tab = file
        // Closed after the new one opens, so the editor never shows an empty area between the two. A tab the reviewer
        // pinned stays (closeFile would close it anyway); the new one is the tab reused from now on
        previous?.takeIf { it != file && !isPinned(it) }?.let(closeTab)
        return file
    }

    /**
     * Records tabs instead of opening them, until [parent] is disposed: a headless IDE can't open a diff tab (IntelliJ's
     * diff tabs need the real editor manager).
     */
    @TestOnly
    fun replaceTabsForTests(
        parent: Disposable,
        open: (VirtualFile, Boolean) -> Unit,
        close: (VirtualFile) -> Unit,
        pinned: ((VirtualFile) -> Boolean)? = { false },
    ) {
        val (oldOpen, oldClose, oldPinned) = Triple(openTab, closeTab, isPinned)
        openTab = open
        closeTab = close
        if (pinned != null) isPinned = pinned
        Disposer.register(parent) {
            openTab = oldOpen
            closeTab = oldClose
            isPinned = oldPinned
            tab = null
        }
    }

    companion object {
        /**
         * Whether one of [windows] pins [file]. [pinned] is asked only of a window that [holds] the file: IntelliJ's
         * `EditorWindow.isFilePinned` throws for any other, such as the main window when the diff opened in a window of
         * its own.
         */
        internal fun <W, F> pinnedIn(windows: List<W>, file: F, holds: (W, F) -> Boolean, pinned: (W, F) -> Boolean): Boolean =
            windows.any { holds(it, file) && pinned(it, file) }

        /**
         * Closes [file] in each of [windows] that [holds] it, or with [fallback] when none does. A diff set to open in a
         * window of its own is in that window's editors, and `FileEditorManager.closeFile` closes a file only among the
         * editors of the window in front (phase 4j-2: three Tour Nexts left three windows).
         */
        internal fun <W, F> closeIn(windows: List<W>, file: F, holds: (W, F) -> Boolean, close: (W, F) -> Unit, fallback: (F) -> Unit) {
            val holding = windows.filter { holds(it, file) }
            if (holding.isEmpty()) fallback(file) else holding.forEach { close(it, file) }
        }

        /** `OrderService.java: master → feature/discount`. */
        fun name(path: String, base: String, branch: String): String = "${path.substringAfterLast('/')}: $base → $branch"
    }
}
