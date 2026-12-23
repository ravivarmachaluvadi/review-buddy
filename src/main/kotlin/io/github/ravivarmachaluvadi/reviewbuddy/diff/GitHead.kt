package io.github.ravivarmachaluvadi.reviewbuddy.diff

import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * Where HEAD points, read straight from the files in `.git`: no git process and nothing from IntelliJ's view of the
 * files, so it sees a commit or checkout made in a terminal at once. Cheap enough to read every 2 s: `HEAD`, then the
 * branch's loose ref file, or `packed-refs` when the branch has no loose file.
 *
 * A worktree's `.git` is a file (`gitdir: <folder>`): its HEAD is in that folder, and the branches are in the main
 * repository, which the folder's `commondir` file names. A repository using the newer reftable format keeps its
 * branches elsewhere; [read] then returns null (unknown), as it does for a folder that isn't a repository.
 */
internal object GitHead {

    /** The checked-out [branch] (null when HEAD is detached) and the [commit] HEAD is at (null on a branch with no commits yet). */
    data class State(val branch: String?, val commit: String?)

    private val sha = Regex("[0-9a-f]{40}([0-9a-f]{24})?")

    fun read(root: Path): State? {
        val gitDir = gitDir(root) ?: return null
        val head = text(gitDir.resolve("HEAD"))?.trim() ?: return null
        if (!head.startsWith("ref:")) return head.takeIf(sha::matches)?.let { State(null, it) }
        val ref = head.removePrefix("ref:").trim()
        // Reftable repositories point HEAD at this placeholder and keep the real refs in their own files
        if (ref == "refs/heads/.invalid") return null
        val common = commonDir(gitDir)
        val commit = text(common.resolve(ref))?.trim()?.takeIf(sha::matches) ?: packed(common, ref)
        return State(ref.removePrefix("refs/heads/"), commit)
    }

    /** `.git` itself, or for a worktree the folder its `.git` file names. */
    private fun gitDir(root: Path): Path? {
        val dotGit = root.resolve(".git")
        if (Files.isDirectory(dotGit)) return dotGit
        val pointer = text(dotGit)?.trim() ?: return null
        if (!pointer.startsWith("gitdir:")) return null
        return root.resolve(pointer.removePrefix("gitdir:").trim()).normalize().takeIf(Files::isDirectory)
    }

    /** Where the branches are: the main repository's `.git` for a worktree, else [gitDir] itself. */
    private fun commonDir(gitDir: Path): Path {
        val common = text(gitDir.resolve("commondir"))?.trim() ?: return gitDir
        return gitDir.resolve(common).normalize()
    }

    /** `packed-refs`: `<sha> <ref>` lines, after a `#` header; a `^<sha>` line peels the tag above it. */
    private fun packed(common: Path, ref: String): String? {
        val lines = text(common.resolve("packed-refs"))?.lineSequence() ?: return null
        return lines.firstOrNull { it.endsWith(" $ref") && !it.startsWith("#") && !it.startsWith("^") }
            ?.substringBefore(' ')
            ?.takeIf(sha::matches)
    }

    /** The file's text, or null when it doesn't exist or can't be read (git may be rewriting it right now). */
    private fun text(file: Path): String? = try {
        if (Files.isRegularFile(file)) String(Files.readAllBytes(file), StandardCharsets.UTF_8) else null
    } catch (_: IOException) {
        null
    }
}
