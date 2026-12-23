package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.diff.DiffContentFactory
import com.intellij.icons.AllIcons
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.diff.util.DiffUserDataKeys
import com.intellij.diff.util.Side
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Pair
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vcs.FileStatus
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiManager
import com.intellij.ui.JBColor
import com.intellij.ui.SimpleTextAttributes
import io.github.ravivarmachaluvadi.reviewbuddy.changes.FileReview
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiffService
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.FromHerePlace
import io.github.ravivarmachaluvadi.reviewbuddy.diff.FileChangeStatus
import io.github.ravivarmachaluvadi.reviewbuddy.graph.MethodNode
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberLocator
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType
import io.github.ravivarmachaluvadi.reviewbuddy.psi.readPsi
import io.github.ravivarmachaluvadi.reviewbuddy.sql.MapperXml
import javax.swing.Icon

/**
 * Which open or diff was asked for last, in the whole project. Their background parts can come back in any order, and a
 * line opened at once is newer than an open still waiting, so only the latest one may move the editor or show its diff,
 * as when opening was immediate. One number for the project, not one per tab: each tab has its own [CodeNavigator], and
 * a gutter marker or a "Flow from here" click makes a new one. UI thread only.
 */
@Service(Service.Level.PROJECT)
class LatestRequest {

    private var last = 0

    /** Registers a new request, newer than all before it, and returns its number. */
    fun next(): Int = ++last

    /** Whether nothing was asked for after request [number]. */
    fun isLatest(number: Int): Boolean = number == last
}

/**
 * Opening code and showing diffs, shared by the tabs. A changed member is found in the local file by its signature (its
 * lines may have moved since the commit); a deleted one has nothing to open, so its diff is shown instead.
 */
class CodeNavigator(
    private val project: Project,
    /** Moves the editor to a place, with or without the keyboard. Tests record the place instead. */
    private val navigate: (OpenFileDescriptor, Boolean) -> Unit = { descriptor, requestFocus -> descriptor.navigate(requestFocus) },
) {

    /**
     * Opens [member] (or the file, when null) in the editor; [requestFocus] false leaves the keyboard where it is. With a
     * [lineOffset], the line that many lines below the member's name (e.g. a hint about a catch inside it).
     *
     * The file and the place in it are found in the background first: finding a member by its signature reads the file's
     * code, which for a file IntelliJ hasn't loaded yet is a slow operation on the UI thread (SEVERE in the sandbox).
     */
    fun open(ready: ReviewSnapshot.Ready, review: FileReview, member: ChangedMember?, requestFocus: Boolean = true, lineOffset: Int = 0) {
        if (member?.kind == ChangeKind.DELETED) return showDiff(ready, review, member) // nothing to open on the branch side: show what it was
        openings++
        val ticket = latest.next()
        object : Task.Backgroundable(project, "Review Buddy: opening ${member?.signature ?: review.file.path}", true) {
            private var file: VirtualFile? = null
            private var offset: Int? = null

            override fun run(indicator: ProgressIndicator) {
                file = localFile(ready, review)
                offset = file?.let { placeIn(it, member, lineOffset) }
            }

            override fun onSuccess() {
                if (!latest.isLatest(ticket)) return // a later open or diff was asked for meanwhile; it alone moves the editor
                val file = file?.takeIf { it.isValid } ?: return showDiff(ready, review, member) // not on disk: show what it was
                navigate(offset?.let { OpenFileDescriptor(project, file, it) } ?: OpenFileDescriptor(project, file), requestFocus)
            }

            override fun onFinished() {
                openings--
            }
        }.queue()
    }

    private val latest: LatestRequest get() = project.service()

    /** How many [open]s still wait for their background part. UI thread only. */
    private var openings = 0

    /** True while an [open] waits for its background part; tests wait on it. */
    internal val isOpening: Boolean get() = openings > 0

    /** How many diffs are still being read in the background. UI thread only. */
    private var diffsRead = 0

    /** True while a diff asked for here is being read in the background; tests wait on it. */
    internal val isReadingDiff: Boolean get() = diffsRead > 0

    /**
     * Where [open] puts the caret in [file]: [lineOffset] lines below the member's name, on the line's first character;
     * otherwise on the member's name; otherwise (not in the file any more) at the start of the branch's line. Null when
     * the file has no text to place it in. Reads the file's code, so call it off the UI thread.
     */
    private fun placeIn(file: VirtualFile, member: ChangedMember?, lineOffset: Int): Int? = readPsi {
        val line = if (member != null && lineOffset != 0) localLine(file, member) else null
        if (line != null) lineStart(file, (line + lineOffset).coerceAtLeast(0))
        else member?.let { localOffset(file, it) } ?: lineStart(file, member?.line ?: 0, column = 0)
    }

    /** Opens an unchanged step of a flow at the line it was found on. Library methods have nowhere to open. */
    fun open(method: MethodNode, requestFocus: Boolean = true) {
        if (method.outsideProject) return
        val path = method.filePath ?: return
        val file = LocalFileSystem.getInstance().findFileByPath(path) ?: return
        latest.next() // newer than any open or diff still waiting for its background part
        navigate(lineDescriptor(file, method.line ?: 0, column = 0), requestFocus)
    }

    /** Where a click on the "Flow from here" diagram goes: a method, or the line where a call is written. */
    fun open(place: FromHerePlace, requestFocus: Boolean) = when (place) {
        is FromHerePlace.Method -> open(place.method, requestFocus)
        is FromHerePlace.Line -> openLine(place.filePath, place.line, requestFocus, place.column)
    }

    /** Opens [path] at the 0-based [line], at [column] (in characters), or by default on its first character that isn't a space. */
    fun openLine(path: String, line: Int, requestFocus: Boolean = true, column: Int? = null) {
        val file = LocalFileSystem.getInstance().findFileByPath(path) ?: return
        latest.next() // newer than any open or diff still waiting for its background part
        navigate(lineDescriptor(file, line, column), requestFocus)
    }

    /**
     * Where to open [file] at the 0-based [line] (kept inside the file): at [column], or by default on its first character
     * that isn't a space. Made from an offset worked out here: a descriptor made from a line and column reads the file's
     * code style for its tab size, which loads its PSI, a slow operation on the UI thread while indexes catch up.
     */
    internal fun lineDescriptor(file: VirtualFile, line: Int, column: Int? = null): OpenFileDescriptor =
        lineStart(file, line, column)?.let { OpenFileDescriptor(project, file, it) } ?: OpenFileDescriptor(project, file)

    /** The offset [lineDescriptor] opens at, or null when the file has no text to place it in. */
    private fun lineStart(file: VirtualFile, line: Int, column: Int? = null): Int? {
        val doc = FileDocumentManager.getInstance().getDocument(file) ?: return null
        if (doc.lineCount == 0) return 0
        val at = line.coerceIn(0, doc.lineCount - 1)
        val start = doc.getLineStartOffset(at)
        val end = doc.getLineEndOffset(at)
        val firstText = doc.getText(TextRange(start, end)).indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
        return minOf(start + (column ?: firstText), end)
    }

    /**
     * The file against the branch point, scrolled to [member], in Review Buddy's one diff tab ([ReviewDiffTab]): it
     * replaces the diff shown before. The right side is the local file, so it can be edited.
     */
    fun showDiff(ready: ReviewSnapshot.Ready, review: FileReview, member: ChangedMember?) =
        diffRequest(ready, review, member) { project.service<ReviewDiffTab>().show(it, focus = true) }

    /**
     * Builds the diff of [review]'s file against the branch point, scrolled to [member], and hands it to [show] on the UI
     * thread. Everything slow happens in the background first: both versions are read from git, and the local file and
     * the member's line in it are found there. For a file IntelliJ hasn't loaded yet, finding that line reads the file's
     * code through its indexes, which on the UI thread is a slow operation (SEVERE in the sandbox's idea.log).
     *
     * It counts as the latest request from any tab: an open still waiting won't bring the editor back over it, and
     * [show] isn't called when something newer was asked for meanwhile.
     */
    fun diffRequest(ready: ReviewSnapshot.Ready, review: FileReview, member: ChangedMember?, show: (SimpleDiffRequest) -> Unit) {
        val diff = ready.map.diff
        val file = review.file
        val ticket = latest.next()
        diffsRead++
        object : Task.Backgroundable(project, "Review Buddy: reading ${file.path} at the branch point", true) {
            private var baseText = ""
            private var branchText = ""
            private var local: VirtualFile? = null
            private var scroll: Pair<Side, Int>? = null

            override fun run(indicator: ProgressIndicator) {
                val git = project.service<BranchDiffService>()
                if (file.status != FileChangeStatus.ADDED) baseText = git.fileText(ready.root, diff.mergeBase, file.basePath).orEmpty()
                if (file.status != FileChangeStatus.DELETED) branchText = git.fileText(ready.root, diff.head, file.path).orEmpty()
                local = localFile(ready, review)
                scroll = member?.let { scrollTarget(local, it) }
            }

            override fun onSuccess() {
                if (!latest.isLatest(ticket)) return // a later open or diff was asked for meanwhile
                val factory = DiffContentFactory.getInstance()
                val fileType = FileTypeManager.getInstance().getFileTypeByFileName(file.path.substringAfterLast('/'))
                val local = local?.takeIf { it.isValid } // deleted from disk since the background part: show the branch's text
                val left = factory.create(project, baseText, fileType)
                val right = if (local != null) factory.create(project, local) else factory.create(project, branchText, fileType)
                val request = SimpleDiffRequest(
                    // IntelliJ titles the diff tab with this, so it is the file's name: a path is cut off at the tab's width
                    ReviewDiffTab.name(file.path, diff.base, diff.branch),
                    left,
                    right,
                    "${diff.base} at the branch point (${diff.mergeBase.take(7)})",
                    if (local != null) "${diff.branch} (your local file)" else diff.branch,
                )
                scroll?.let { request.putUserData(DiffUserDataKeys.SCROLL_TO_LINE, it) }
                show(request)
            }

            override fun onFinished() {
                diffsRead--
            }
        }.queue()
    }

    /**
     * Where the diff opens for [member]: a deleted one at its old line on the base side; any other at its line in the
     * [local] file now (found by its signature), or at the branch's line when there is no local file. Reads the local
     * file's code, so call it off the UI thread.
     */
    private fun scrollTarget(local: VirtualFile?, member: ChangedMember): Pair<Side, Int>? = when {
        member.kind == ChangeKind.DELETED -> member.baseLine?.let { Pair.create(Side.LEFT, it) }
        local != null -> localLine(local, member)?.let { Pair.create(Side.RIGHT, it) }
        else -> member.line?.let { Pair.create(Side.RIGHT, it) }
    }

    private fun localFile(ready: ReviewSnapshot.Ready, review: FileReview): VirtualFile? {
        if (review.file.status == FileChangeStatus.DELETED) return null
        return LocalFileSystem.getInstance().refreshAndFindFileByNioFile(ready.root.resolve(review.file.path))
    }

    /**
     * Where the member is in the local file now, found by its signature (lines may have moved since the commit); an SQL
     * statement by its id, at its opening tag, in the file's text (unsaved edits included).
     */
    private fun localOffset(file: VirtualFile, member: ChangedMember): Int? = readPsi {
        if (member.isStatement) {
            val text = FileDocumentManager.getInstance().getDocument(file)?.text
            return@readPsi MapperXml.parse(text)?.statement(member.name)?.offset
        }
        val psi = PsiManager.getInstance(project).findFile(file) as? PsiJavaFile
        psi?.let { MemberLocator.find(it, member) }?.textOffset
    }

    /**
     * The member's 0-based line in the local file now, or the branch's line when it isn't there any more. One read action
     * for the offset and the document, so it also works on a background thread.
     */
    private fun localLine(file: VirtualFile, member: ChangedMember): Int? = readPsi {
        val offset = localOffset(file, member)
        val document = offset?.let { FileDocumentManager.getInstance().getDocument(file) }
        if (offset != null && document != null) document.getLineNumber(offset) else member.line
    }
}

/** How a change kind is drawn in both tabs: git's colours for added, modified and deleted. */
internal object ChangeStyle {

    private val SIGNATURE_COLOR = JBColor(0xB35C00, 0xE0A050)

    /** "changed since you ticked it", in the Flows tab and the Tour. */
    val OUTDATED = SimpleTextAttributes(SimpleTextAttributes.STYLE_ITALIC, JBColor(0xB35C00, 0xE0A050))

    /** The method on a "no longer calls" row in the Flows tab: grey and struck through. */
    val NO_LONGER_CALLED = SimpleTextAttributes(SimpleTextAttributes.STYLE_STRIKEOUT, SimpleTextAttributes.GRAYED_ATTRIBUTES.fgColor)

    /**
     * A changed member's icon, the same in every tab: a statement of a mapper XML file has the database-table icon, in
     * a same-edit group or not. One place for it: in phase 4f-2b three tabs still drew group members as methods.
     */
    fun icon(member: ChangedMember): Icon = when (member.type) {
        MemberType.CLASS -> AllIcons.Nodes.Class
        MemberType.FIELD -> AllIcons.Nodes.Field
        MemberType.STATEMENT -> AllIcons.Nodes.DataTables
        MemberType.METHOD, MemberType.CONSTRUCTOR -> AllIcons.Nodes.Method
    }

    fun attributes(kind: ChangeKind): SimpleTextAttributes = when (kind) {
        ChangeKind.ADDED -> SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, FileStatus.ADDED.color)
        ChangeKind.MODIFIED -> SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, FileStatus.MODIFIED.color)
        ChangeKind.DELETED -> SimpleTextAttributes(SimpleTextAttributes.STYLE_STRIKEOUT, FileStatus.DELETED.color)
        ChangeKind.SIGNATURE_CHANGED -> SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, SIGNATURE_COLOR)
        ChangeKind.MECHANICAL -> SimpleTextAttributes.GRAYED_ATTRIBUTES
    }
}
