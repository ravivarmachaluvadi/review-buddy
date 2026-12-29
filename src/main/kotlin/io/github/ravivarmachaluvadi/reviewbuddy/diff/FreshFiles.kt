package io.github.ravivarmachaluvadi.reviewbuddy.diff

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.fileTypes.FileTypeRegistry
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileVisitor
import com.intellij.openapi.vfs.newvfs.NewVirtualFile
import com.intellij.psi.PsiManager
import com.intellij.psi.search.FileTypeIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.util.indexing.FileBasedIndex
import io.github.ravivarmachaluvadi.reviewbuddy.psi.readPsi
import io.github.ravivarmachaluvadi.reviewbuddy.psi.readPsiInSmartMode
import java.nio.file.Path

/**
 * Makes IntelliJ read again files that changed on disk without it noticing (phase 4g-4).
 *
 * IntelliJ keeps its own record of each file (size, time, and for small files the text) and indexes the project from it;
 * it hears of a change from its file watcher. In 4g-1's and 4h-1's `runIde` the watcher reported none of the commits and
 * checkouts made in a terminal, so after a checkout the index still described the old files and the flow search failed
 * ("PSI and index do not match", 0 flows) until Ctrl+Alt+Y. Marking files as possibly changed and refreshing them makes
 * IntelliJ compare its record with the disk and send its "file changed" events, so each changed file is indexed again
 * before the next search reads it.
 *
 * The marking is the part that matters: while IntelliJ's file watcher runs, a refresh re-checks only files marked as
 * possibly changed (`LocalFileSystemImpl.markSuspiciousFilesDirty` marks just the watcher's own roots), and the watcher
 * reported nothing. Headless tests have no watcher, so there every refresh re-checks everything it is given, and a test
 * can't tell a refresh without the marking from this one; `runIde` is the proof.
 *
 * All functions return once IntelliJ has read the files and parsed them anew. Not on the UI thread, and not inside a read action (the
 * refresh needs a write action on the UI thread).
 */
internal object FreshFiles {

    /**
     * [paths], relative to [root]: each file IntelliJ knows is checked again (a deleted one is then gone); for a file new
     * to it, the folder holding it reloads its list of files, or with that folder new too, the nearest folder it knows,
     * all levels down.
     */
    fun reread(project: Project, root: Path, paths: Collection<String>) {
        if (paths.isEmpty()) return
        val fs = LocalFileSystem.getInstance()
        val files = LinkedHashSet<VirtualFile>()
        val folders = LinkedHashSet<VirtualFile>()
        val deepFolders = LinkedHashSet<VirtualFile>()
        for (path in paths) {
            val file = root.resolve(path)
            val known = fs.findFileByNioFile(file)
            if (known != null) {
                files += known
                continue
            }
            val parent = file.parent ?: continue
            val folder = fs.findFileByNioFile(parent)
            if (folder != null) {
                folders += folder
                continue
            }
            var above = parent.parent
            while (above != null && above.startsWith(root)) {
                val dir = fs.findFileByNioFile(above)
                if (dir != null) {
                    deepFolders += dir
                    break
                }
                above = above.parent
            }
        }
        if (files.isNotEmpty()) VfsUtil.markDirtyAndRefresh(false, false, false, *files.toTypedArray())
        if (folders.isNotEmpty()) VfsUtil.markDirtyAndRefresh(false, false, true, *folders.toTypedArray())
        if (deepFolders.isNotEmpty()) allLevels(deepFolders)
        waitUntilParsed(project)
    }

    /**
     * Every file under [root] and in [project], as Ctrl+Alt+Y does. A refresh and the marking before it pass over the folders
     * that aren't in memory, and right after IntelliJ started that is most of them: its own check at opening missed a branch
     * switched while it was closed (phase 7p). So the folders it has on its list are loaded first.
     */
    fun repository(project: Project, root: Path) {
        val folders = folders(project, root)
        folders.forEach { forEachKnown(it) { } }
        allLevels(folders)
        waitUntilParsed(project)
    }

    /**
     * IntelliJ takes over a changed file's text at once, but parses it anew only later, in the background, when it has parsed
     * the file before. Until then a search finds the new file and reads the old methods: Refresh and the comparison after a
     * checkout could show the old flow without a word (phase 7p, seen in a test on Linux).
     */
    private fun waitUntilParsed(project: Project) {
        if (!project.isDisposed) ReadAction.nonBlocking<Unit> { }.withDocumentsCommitted(project).executeSynchronously()
    }

    /**
     * Twice, because IntelliJ refreshes files by itself, too (when it opens a project, or its window gets the focus). One that
     * is just running takes along what is marked here; ours, next in line, finds nothing marked any more and is back before
     * the changes the other one found are applied, so the old files would be compared (phase 7p). By the second time the
     * other one has looked at everything: a change still waiting is found again, and waited for.
     */
    private fun allLevels(folders: Collection<VirtualFile>) = repeat(2) { VfsUtil.markDirtyAndRefresh(false, true, true, *folders.toTypedArray()) }

    /** The repository, and the project's folders that lie outside it (another repository, whose code may call this one's). */
    private fun folders(project: Project, root: Path): List<VirtualFile> {
        val repository = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root)
        val content = readPsi { ProjectRootManager.getInstance(project).contentRoots }
        return listOfNotNull(repository) + content.filter { it.isInLocalFileSystem && (repository == null || !VfsUtilCore.isAncestor(repository, it, false)) }
    }

    /**
     * Has IntelliJ index the files of the project's sources that it knows but never indexed, and returns them: no search
     * finds such a file, so its calls would be missing without a word. While a project opens, IntelliJ looks up the files of
     * its editor history by name. One that is new since the last time gets onto its list that way without an event, only
     * events make it index a file, and no refresh sends one later (phase 7p, twice in the test IDE). Waits for indexing.
     */
    fun indexMissing(project: Project, root: Path): List<VirtualFile> {
        val folders = folders(project, root)
        val missing = readPsiInSmartMode(project) {
            val sources = ProjectFileIndex.getInstance(project)
            val byType = HashMap<FileType, MutableList<VirtualFile>>()
            val types = FileTypeRegistry.getInstance()
            for (folder in folders) forEachKnown(folder) { if (!it.isDirectory) byType.getOrPut(types.getFileTypeByFileName(it.nameSequence), ::ArrayList) += it }
            byType.filterKeys { !it.isBinary }.flatMap { (type, files) ->
                val indexed = FileTypeIndex.getFiles(type, GlobalSearchScope.projectScope(project)).toHashSet()
                files.filter { it !in indexed && sources.isInSourceContent(it) && it.fileType == type }
            }.distinct()
        }
        if (missing.isEmpty()) return missing
        thisLogger().info("Review Buddy: ${missing.size} files were not in IntelliJ's index and are now, e.g. ${missing.first().name}")
        missing.forEach(FileBasedIndex.getInstance()::requestReindex)
        // IntelliJ keeps "there is no such class" and forgets it only when the UI thread has time: the next step searches now
        ApplicationManager.getApplication().invokeAndWait { if (!project.isDisposed) PsiManager.getInstance(project).dropPsiCaches() }
        return missing
    }

    /** Every file and folder IntelliJ has on its list below [dir], also of the folders it hasn't loaded since it started. */
    private fun forEachKnown(dir: VirtualFile, seen: (VirtualFile) -> Unit) {
        VfsUtilCore.visitChildrenRecursively(dir, object : VirtualFileVisitor<Unit>() {
            override fun visitFile(file: VirtualFile): Boolean {
                ProgressManager.checkCanceled()
                seen(file)
                return true
            }

            override fun getChildrenIterable(file: VirtualFile): Iterable<VirtualFile> =
                readPsi { if (file is NewVirtualFile && file.isValid && file.isDirectory) file.iterInDbChildren() else emptyList() }
        })
    }

    /**
     * IntelliJ found its index describing another version of a file than the one it parsed: "PSI and index do not match"
     * (from `StubTreeLoader`), or the "Outdated stub in index" it logs first. Looked for in the causes too.
     */
    fun isStaleIndex(error: Throwable): Boolean =
        generateSequence(error) { it.cause?.takeIf { cause -> cause !== it } }.take(10).any { e ->
            val message = e.message.orEmpty()
            message.startsWith("PSI and index do not match") || message.startsWith("Outdated stub in index") ||
                e.javaClass.name.contains("StubTreeAndIndexUnmatch")
        }
}
