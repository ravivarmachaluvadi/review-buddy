package io.github.ravivarmachaluvadi.reviewbuddy.diff

import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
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
 * Both functions return once IntelliJ has read the files. Not on the UI thread, and not inside a read action (the
 * refresh needs a write action on the UI thread).
 */
internal object FreshFiles {

    /**
     * [paths], relative to [root]: each file IntelliJ knows is checked again (a deleted one is then gone); for a file new
     * to it, the folder holding it reloads its list of files, or with that folder new too, the nearest folder it knows,
     * all levels down.
     */
    fun reread(root: Path, paths: Collection<String>) {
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
        if (deepFolders.isNotEmpty()) VfsUtil.markDirtyAndRefresh(false, true, true, *deepFolders.toTypedArray())
    }

    /** Every file under [root], as Ctrl+Alt+Y does for the whole project. */
    fun repository(root: Path) {
        val dir = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root) ?: return
        VfsUtil.markDirtyAndRefresh(false, true, true, dir)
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
