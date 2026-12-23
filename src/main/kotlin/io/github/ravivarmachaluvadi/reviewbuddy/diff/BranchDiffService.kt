package io.github.ravivarmachaluvadi.reviewbuddy.diff

import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.VcsException
import com.intellij.openapi.vfs.LocalFileSystem
import git4idea.commands.Git
import git4idea.commands.GitBinaryHandler
import git4idea.commands.GitCommand
import git4idea.commands.GitCommandResult
import git4idea.commands.GitLineHandler
import org.jetbrains.annotations.TestOnly
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

enum class FileChangeStatus(val label: String) { ADDED("Added"), MODIFIED("Modified"), DELETED("Deleted"), RENAMED("Renamed") }

/**
 * One file in the branch's diff.
 *
 * @param path where the file is on the branch; for a deleted file, where it was
 * @param oldPath where a renamed file was before; null otherwise
 * @param binary git can't count lines in it; [insertions] and [deletions] are then 0, as in `git diff --stat`
 */
data class ChangedFile(
    val path: String,
    val oldPath: String?,
    val status: FileChangeStatus,
    val insertions: Int,
    val deletions: Int,
    val binary: Boolean,
) {
    /** Where to read the file on the base side. */
    val basePath: String get() = oldPath ?: path
}

sealed interface BranchDiffResult

/**
 * What changed on the checked-out branch since it left [base]: exactly `git diff base...HEAD`, i.e. from the merge-base
 * to HEAD. Commits made on the base after the branch point are not included, and neither are uncommitted edits.
 */
data class BranchDiff(
    val branch: String,
    val base: String,
    val mergeBase: String,
    val files: List<ChangedFile>,
    /** The commit the branch side was read from, so later reads agree even if HEAD moves meanwhile. */
    val head: String = "HEAD",
    /**
     * The branch's own commits, newest first: `git log --first-parent --no-merges <mergeBase>..<head>`. Commits merged in
     * from another branch and merge commits are left out: they aren't what this branch is for.
     */
    val commits: List<BranchCommit> = emptyList(),
    /** The clone is shallow: commits from before its cut-off can show in [commits] as if they were the branch's own. */
    val shallow: Boolean = false,
    /** The base is a local branch whose remote copy is ahead, and some of those newer commits are in this branch. */
    val remoteAhead: RemoteAhead? = null,
) : BranchDiffResult

/**
 * The base is a local branch (master) older than its remote copy ([remote], e.g. origin/master), and the branch was started
 * from the newer remote copy: [inBranch] of the remote's [ahead] newer commits are in the branch, so comparing with the
 * local base lists their changes as if the branch made them. Comparing with [remote] leaves them out.
 */
data class RemoteAhead(val remote: String, val ahead: Int, val inBranch: Int)

/** One of the branch's own commits: its short hash and subject line. */
data class BranchCommit(val sha: String, val subject: String)

/**
 * None of [tried] exists in the repository, so there is nothing to compare with. [fromSetting]: [tried] is the one branch
 * the "Compare with" setting names.
 */
data class NoBaseBranch(val branch: String, val tried: List<String>, val fromSetting: Boolean = false) : BranchDiffResult

/** Reads the branch's changes from local git through git4idea (the IDE's own git integration and settings). */
@Service(Service.Level.PROJECT)
class BranchDiffService(private val project: Project) {

    /**
     * Must not be called on the UI thread: it runs git. Throws [VcsException] when git fails (no commits, no git).
     *
     * @param compareWith the "Compare with" setting: a branch name such as `develop` or `origin/master`; null picks the first
     *   of master, main, origin/master, origin/main
     */
    fun compare(root: Path, compareWith: String? = null): BranchDiffResult {
        val branch = currentBranch(root)
        val base = if (compareWith != null) {
            BaseCandidate(compareWith, compareWith).takeIf { exists(root, it) } ?: return NoBaseBranch(branch, listOf(compareWith), fromSetting = true)
        } else {
            BASE_CANDIDATES.firstOrNull { exists(root, it) } ?: return NoBaseBranch(branch, BASE_CANDIDATES.map { it.name })
        }
        val head = output(root, GitCommand.REV_PARSE, "HEAD").trim()
        val mergeBase = output(root, GitCommand.MERGE_BASE, base.ref, head).trim()

        val diffOptions = arrayOf("-z", "-M", "--no-ext-diff", "--no-color", mergeBase, head)
        val statuses = parseNameStatus(output(root, GitCommand.DIFF, "--name-status", *diffOptions))
        val counts = parseNumstat(output(root, GitCommand.DIFF, "--numstat", *diffOptions))

        val files = statuses.map { (status, oldPath, path) ->
            val count = counts[path]
            ChangedFile(path, oldPath, status, count?.insertions ?: 0, count?.deletions ?: 0, count?.binary ?: false)
        }.sortedBy { it.path }
        val commits = parseLog(output(root, GitCommand.LOG, "--first-parent", "--no-merges", "--format=%h%x09%s", "$mergeBase..$head"))
        val shallow = output(root, GitCommand.REV_PARSE, "--is-shallow-repository").trim() == "true"
        // A remote base (origin/master) has no remote copy to be behind
        val remoteAhead = if (compareWith != null || base.ref.startsWith("refs/heads/")) remoteAhead(root, base.name, mergeBase, head) else null
        return BranchDiff(branch, base.name, mergeBase, files, head, commits, shallow, remoteAhead)
    }

    /**
     * Whether the local branch [base] is behind its remote copy in a way that changes this diff. The remote copy is the
     * branch [base] tracks, else `origin/<base>`. 1 git process when there is none (or [base] isn't a local branch), 2 when
     * the remote copy holds none of the branch's commits (the usual case: then the diff would be the same), 4 when it does.
     */
    private fun remoteAhead(root: Path, base: String, mergeBase: String, head: String): RemoteAhead? {
        val local = "refs/heads/$base"
        val origin = "refs/remotes/origin/$base"
        // One line per ref that exists: "<refname>\t<upstream, short>". A pattern also matches refs below it, so match exactly
        val refs = run(root, GitCommand.FOR_EACH_REF, "--format=%(refname)%09%(upstream:short)", local, origin)
            .takeIf { it.success() }?.output.orEmpty()
            .map { it.split('\t') }.associate { it[0] to it.getOrElse(1) { "" } }
        val tracked = refs[local] ?: return null // a tag or a commit, not a local branch
        val remote = tracked.ifEmpty { if (origin in refs) "origin/$base" else return null }

        // The newest commit the branch shares with the remote copy: the branch point it would have compared with that
        val remoteMergeBase = run(root, GitCommand.MERGE_BASE, remote, head).takeIf { it.success() }?.outputAsJoinedString?.trim() ?: return null
        if (remoteMergeBase == mergeBase) return null
        val ahead = count(root, "refs/heads/$base..$remote") ?: return null
        val inBranch = count(root, remoteMergeBase, "^refs/heads/$base") ?: return null
        return RemoteAhead(remote, ahead, inBranch).takeIf { ahead > 0 && inBranch > 0 }
    }

    private fun count(root: Path, vararg revisions: String): Int? =
        run(root, GitCommand.REV_LIST, "--count", *revisions, "--").takeIf { it.success() }?.outputAsJoinedString?.trim()?.toIntOrNull()

    /**
     * The files that differ between commits [from] and [to]: what a checkout from one to the other rewrites on disk (phase
     * 4g-4). A rename is listed at both paths. Null when git fails, e.g. for a commit it doesn't know. Runs git: not on the
     * UI thread.
     */
    fun filesChangedBetween(root: Path, from: String, to: String): List<String>? {
        val result = run(root, GitCommand.DIFF, "--name-only", "-z", "--no-renames", "--no-ext-diff", "--no-color", from, to, "--")
        if (!result.success()) return null
        return result.outputAsJoinedString.split('\u0000').map { it.trim('\n', '\r') }.filter(String::isNotEmpty)
    }

    /** The paths of the files at [revision] that [wanted] picks. Throws [VcsException] when git fails. Not on the UI thread. */
    fun filesAt(root: Path, revision: String, wanted: (String) -> Boolean): List<String> =
        output(root, GitCommand.LS_TREE, "-r", "-z", "--name-only", revision).split('\u0000').map { it.trim('\n', '\r') }.filter { it.isNotEmpty() && wanted(it) }

    /** How many git processes this service has started. Tests use it to prove reads are batched. */
    @get:TestOnly
    internal val gitProcessCount: Int get() = processes.get()

    private val processes = AtomicInteger()

    /**
     * Reads many files at once: [fileText] for each (revision, path) request, in the same order, from one
     * `git cat-file --batch` process. One process per file cost ~65 ms each on Windows and made a 43-file refresh take
     * 12 s. Not on the UI thread.
     */
    fun fileTexts(root: Path, requests: List<Pair<String, String>>): List<String?> {
        if (requests.isEmpty()) return emptyList()
        // Git takes one request a line, so a name with a line break in it would be two, and every file after it another's
        val (askable, odd) = requests.partition { (_, path) -> '\n' !in path }
        if (odd.isNotEmpty()) return askable.zip(fileTexts(root, askable)).toMap().let { texts -> requests.map(texts::get) }
        val rootDir = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root) ?: return requests.map { null }
        val handler = GitBinaryHandler(project, rootDir, GitCommand.CAT_FILE)
        handler.addParameters("--batch")
        handler.setSilent(true)
        // git4idea reads git's output on its own thread, so writing every request first can't block on a full pipe
        handler.setInputProcessor { stdin ->
            stdin.use { out -> requests.forEach { (revision, path) -> out.write("$revision:$path\n".toByteArray(StandardCharsets.UTF_8)) } }
        }
        processes.incrementAndGet()
        return parseBatch(handler.run(), requests.size)
    }

    /** The file's text at [revision] (exact bytes, read as UTF-8), or null when it doesn't exist there. Not on the UI thread. */
    fun fileText(root: Path, revision: String, path: String): String? {
        // The (Project, VirtualFile, ...) constructor: the (File, GitExecutable, ...) one is gone in IntelliJ 2026.2
        val rootDir = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root) ?: return null
        val handler = GitBinaryHandler(project, rootDir, GitCommand.CAT_FILE)
        handler.addParameters("blob", "$revision:$path")
        handler.setSilent(true)
        processes.incrementAndGet()
        val bytes = try {
            handler.run()
        } catch (_: VcsException) {
            return null
        }
        return decode(bytes, 0, bytes.size)
    }

    private fun currentBranch(root: Path): String {
        val name = output(root, GitCommand.REV_PARSE, "--abbrev-ref", "HEAD").trim()
        return if (name == "HEAD") output(root, GitCommand.REV_PARSE, "--short", "HEAD").trim() else name
    }

    private fun exists(root: Path, candidate: BaseCandidate): Boolean =
        run(root, GitCommand.REV_PARSE, "--verify", "--quiet", "${candidate.ref}^{commit}").success()

    private fun output(root: Path, command: GitCommand, vararg params: String): String {
        val result = run(root, command, *params)
        if (!result.success()) {
            throw VcsException("git $command ${params.joinToString(" ")} failed: ${result.errorOutputAsJoinedString}")
        }
        return result.outputAsJoinedString
    }

    private fun run(root: Path, command: GitCommand, vararg params: String): GitCommandResult {
        val handler = GitLineHandler(project, root.toFile(), command)
        handler.addParameters(*params)
        handler.setSilent(true)
        handler.setStdoutSuppressed(true)
        processes.incrementAndGet()
        return Git.getInstance().runCommand(handler)
    }

    private data class BaseCandidate(val name: String, val ref: String)

    private data class LineCount(val insertions: Int, val deletions: Int, val binary: Boolean)

    internal companion object {
        /** In this order; the first that exists is the base, unless the "Compare with" setting names one. */
        private val BASE_CANDIDATES = listOf(
            BaseCandidate("master", "refs/heads/master"),
            BaseCandidate("main", "refs/heads/main"),
            BaseCandidate("origin/master", "refs/remotes/origin/master"),
            BaseCandidate("origin/main", "refs/remotes/origin/main"),
        )

        /** `git diff --name-status -z -M`: `M\0path\0`, or `R100\0old\0new\0` for a rename. Copies count as added. */
        fun parseNameStatus(output: String): List<Triple<FileChangeStatus, String?, String>> {
            val parts = output.split('\u0000').filter(String::isNotEmpty)
            val result = ArrayList<Triple<FileChangeStatus, String?, String>>()
            var i = 0
            while (i < parts.size) {
                val code = parts[i].trim().firstOrNull()
                if (code == 'R' || code == 'C') {
                    // Two paths follow: where it was, where it is
                    val status = if (code == 'R') FileChangeStatus.RENAMED else FileChangeStatus.ADDED
                    result += Triple(status, parts[i + 1].takeIf { code == 'R' }, parts[i + 2])
                    i += 3
                } else {
                    val status = when (code) {
                        'A' -> FileChangeStatus.ADDED
                        'D' -> FileChangeStatus.DELETED
                        else -> FileChangeStatus.MODIFIED // M, T (type change), U, X
                    }
                    result += Triple(status, null, parts[i + 1])
                    i += 2
                }
            }
            return result
        }

        /** `git log --format=%h%x09%s`: one `<short hash>\t<subject>` line per commit. */
        fun parseLog(output: String): List<BranchCommit> = output.lines().filter(String::isNotBlank).map { line ->
            BranchCommit(line.substringBefore('\t').trim(), line.substringAfter('\t', "").trim())
        }

        /** Exact bytes as UTF-8, without a byte-order mark. */
        private fun decode(bytes: ByteArray, from: Int, length: Int): String =
            String(bytes, from, length, StandardCharsets.UTF_8).removePrefix("\uFEFF")

        /**
         * `git cat-file --batch` output: per request `<sha> <type> <size>\n<size bytes>\n`, or `<request> missing\n`
         * (also `ambiguous`). Anything that isn't a blob (a folder is a tree) reads as null, like [fileText].
         */
        fun parseBatch(output: ByteArray, count: Int): List<String?> {
            val result = ArrayList<String?>(count)
            var i = 0
            repeat(count) {
                val end = output.indexOf('\n'.code.toByte(), i)
                check(end >= 0) { "git cat-file --batch stopped after ${result.size} of $count files" }
                val header = String(output, i, end - i, StandardCharsets.UTF_8).split(' ')
                i = end + 1
                val size = header.getOrNull(2)?.toIntOrNull()
                if (header.size != 3 || size == null) {
                    result += null // "<request> missing" or "ambiguous"
                } else {
                    result += if (header[1] == "blob") decode(output, i, size) else null
                    i += size + 1
                }
            }
            return result
        }

        private fun ByteArray.indexOf(byte: Byte, from: Int): Int {
            for (k in from until size) if (this[k] == byte) return k
            return -1
        }

        /** `git diff --numstat -z -M`: `added\tdeleted\tpath\0`, or `added\tdeleted\t\0old\0new\0`; `-` for binary. */
        private fun parseNumstat(output: String): Map<String, LineCount> {
            val parts = output.split('\u0000').filter(String::isNotEmpty)
            val result = HashMap<String, LineCount>()
            var i = 0
            while (i < parts.size) {
                val fields = parts[i].trim('\n').split('\t', limit = 3)
                val path: String
                if (fields.getOrNull(2).isNullOrEmpty()) {
                    // A rename: the paths follow as two separate parts, old then new
                    path = parts[i + 2]
                    i += 3
                } else {
                    path = fields[2]
                    i += 1
                }
                val binary = fields[0] == "-"
                result[path] = LineCount(fields[0].toIntOrNull() ?: 0, fields[1].toIntOrNull() ?: 0, binary)
            }
            return result
        }
    }
}
