package io.github.ravivarmachaluvadi.reviewbuddy.diff

import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.VcsException
import com.intellij.openapi.vfs.LocalFileSystem
import git4idea.commands.Git
import git4idea.commands.GitBinaryHandler
import git4idea.commands.GitCommand
import git4idea.commands.GitCommandResult
import git4idea.commands.GitLineHandler
import org.jetbrains.annotations.TestOnly
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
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
    /** Which of the branch's changes these are (phase 7b). For anything but the whole branch [base] is only a name to show. */
    val scope: CompareScope = CompareScope.Branch,
    /** The commit shown, for [CompareScope.Commit]. */
    val commit: BranchCommit? = null,
    /** The commit checked out. Not always [head]: that is the side compared, [WORKING_TREE] for uncommitted work. */
    val checkedOut: String = head,
    /** Where the whole branch left its base; null when it has none. */
    val branchPoint: String? = mergeBase,
    /** What the list of single commits offers, newest first: the branch's own, merges included, else the latest ones. */
    val offered: List<BranchCommit> = commits,
    /**
     * For one commit: the files that are different on disk now, by their path now, with their path in the commit (null: it
     * didn't have them). IntelliJ knows only the code on disk, so what it says about these isn't about the commit.
     */
    val since: Map<String, String?> = emptyMap(),
) : BranchDiffResult {

    /** The name ticks are saved under: each scope has its own, so one never sets or clears another's. No branch has a space in its name. */
    val tickName: String
        get() = when (scope) {
            CompareScope.Branch -> branch
            CompareScope.Uncommitted -> "$branch (not committed)"
            is CompareScope.Commit -> "$branch (commit ${scope.sha})"
        }

    /** [tickName] as a tab shows it: a commit by its short id. */
    val shownTickName: String get() = if (scope is CompareScope.Commit) "$branch (commit ${scope.sha.take(7)})" else tickName

    companion object {
        /** Stands for a commit where the files on disk are meant. Not a name git accepts, so it can't be one. */
        const val WORKING_TREE = ":files on disk:"
    }
}

/**
 * The base is a local branch (master) older than its remote copy ([remote], e.g. origin/master), and the branch was started
 * from the newer remote copy: [inBranch] of the remote's [ahead] newer commits are in the branch, so comparing with the
 * local base lists their changes as if the branch made them. Comparing with [remote] leaves them out.
 */
data class RemoteAhead(val remote: String, val ahead: Int, val inBranch: Int)

/** One of the branch's own commits: its short hash and subject line, its full hash ([id]) and how many [parents] it has. */
data class BranchCommit(val sha: String, val subject: String, val id: String = sha, val parents: Int = 1)

/** The commit [sha] can't be shown: it isn't on [branch] (any more), or, [cutOff], a shallow clone doesn't have its parent. */
data class CommitNotShown(val branch: String, val sha: String, val cutOff: Boolean) : BranchDiffResult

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
     * @param scope the whole branch, or only a part of it (phase 7b): a part needs no base branch
     */
    fun compare(root: Path, compareWith: String? = null, scope: CompareScope = CompareScope.Branch): BranchDiffResult {
        val branch = currentBranch(root)
        when (scope) {
            CompareScope.Branch -> Unit
            CompareScope.Uncommitted -> return uncommitted(root, branch, compareWith)
            is CompareScope.Commit -> return commit(root, branch, compareWith, scope)
        }
        val base = if (compareWith != null) {
            BaseCandidate(compareWith, compareWith).takeIf { exists(root, it) } ?: return NoBaseBranch(branch, listOf(compareWith), fromSetting = true)
        } else {
            BASE_CANDIDATES.firstOrNull { exists(root, it) } ?: return NoBaseBranch(branch, BASE_CANDIDATES.map { it.name })
        }
        val head = output(root, GitCommand.REV_PARSE, "HEAD").trim()
        val shared = run(root, GitCommand.MERGE_BASE, base.ref, head)
        // Exit code 1 and no message is git's way to say there is none: a branch started with --orphan, or a shallow clone
        if (shared.exitCode == 1) throw VcsException("$branch and ${base.name} have no commit in common, so there is nothing to compare. Pick another branch in \"Compare with\", or fetch the whole history (git fetch --unshallow) if this clone is shallow.")
        if (!shared.success()) throw VcsException("git merge-base ${base.ref} $head failed: ${shared.errorOutputAsJoinedString}")
        val mergeBase = shared.outputAsJoinedString.trim()

        val files = changedFiles(root, mergeBase, head)
        val own = ownCommits(root, mergeBase, head)
        val shallow = output(root, GitCommand.REV_PARSE, "--is-shallow-repository").trim() == "true"
        // A remote base (origin/master) has no remote copy to be behind
        val remoteAhead = if (compareWith != null || base.ref.startsWith("refs/heads/")) remoteAhead(root, base.name, mergeBase, head) else null
        return BranchDiff(branch, base.name, mergeBase, files, head, own.filter { it.parents < 2 }, shallow, remoteAhead, offered = own.ifEmpty { latestCommits(root, head) })
    }

    /** What `git diff` lists between [revisions]: two commits, or one and the files on disk. */
    private fun changedFiles(root: Path, vararg revisions: String): List<ChangedFile> {
        val options = arrayOf("-z", "-M", "--no-ext-diff", "--no-color", *revisions, "--")
        val statuses = parseNameStatus(output(root, GitCommand.DIFF, "--name-status", *options))
        val counts = parseNumstat(output(root, GitCommand.DIFF, "--numstat", *options))
        return statuses.map { (status, oldPath, path) -> changedFile(path, oldPath, status, counts[path]) }.sortedBy { it.path }
    }

    private fun changedFile(path: String, oldPath: String?, status: FileChangeStatus, count: LineCount?) =
        ChangedFile(path, oldPath, status, count?.insertions ?: 0, count?.deletions ?: 0, count?.binary ?: false)

    // ---- a part of the branch (phase 7b) ----

    /**
     * The files on disk against HEAD: `git diff HEAD` (staged or not), and the new files git doesn't track yet, which it
     * leaves out. Ignored files stay out. A file moved without `git mv` is a deleted and a new one, as `git status` says.
     */
    private fun uncommitted(root: Path, branch: String, compareWith: String?): BranchDiff {
        val head = output(root, GitCommand.REV_PARSE, "HEAD").trim()
        val files = changedFiles(root, head).associateByTo(LinkedHashMap()) { it.path }
        for (path in untracked(root)) {
            ProgressManager.checkCanceled()
            if (path !in files) {
                files[path] = changedFile(path, null, FileChangeStatus.ADDED, countLines(root.resolve(path)))
                continue
            }
            // Only taken out of the index (`git rm --cached`): deleted and new to git, but the same file, still on disk
            val count = parseNumstat(output(root, GitCommand.DIFF, "--numstat", "-z", "--no-ext-diff", "--no-color", "$head:$path", "--", path)).values.firstOrNull()
            if (count == null) files.remove(path) else files[path] = changedFile(path, null, FileChangeStatus.MODIFIED, count)
        }
        val branchPoint = branchPoint(root, compareWith, head)
        return BranchDiff(
            branch, "the last commit", head, files.values.sortedBy { it.path }, BranchDiff.WORKING_TREE,
            commits = emptyList(), scope = CompareScope.Uncommitted, checkedOut = head, branchPoint = branchPoint, offered = offered(root, branchPoint, head),
        )
    }

    /** One commit of the branch against its first parent (for a merge: what it brought into the branch); the first one against nothing. */
    private fun commit(root: Path, branch: String, compareWith: String?, scope: CompareScope.Commit): BranchDiffResult {
        val sha = scope.sha
        val head = output(root, GitCommand.REV_PARSE, "HEAD").trim()
        if (!run(root, GitCommand.MERGE_BASE, "--is-ancestor", sha, head).success()) return CommitNotShown(branch, sha, cutOff = false)
        val commit = parseCommits(output(root, GitCommand.LOG, "-1", COMMIT_FORMAT, sha)).single()
        val before = if (commit.parents > 0) {
            output(root, GitCommand.REV_PARSE, "$sha^1").trim()
        } else {
            // In a shallow clone git hides the parent it doesn't have; the commit itself still names it
            val raw = output(root, GitCommand.CAT_FILE, "commit", sha).lineSequence().takeWhile(String::isNotBlank)
            if (raw.any { it.startsWith("parent ") }) return CommitNotShown(branch, sha, cutOff = true)
            if (sha.length > 40) EMPTY_TREE_SHA256 else EMPTY_TREE
        }
        val branchPoint = branchPoint(root, compareWith, head)
        return BranchDiff(
            branch, "the commit before it", before, changedFiles(root, before, sha), sha, commits = emptyList(), scope = scope, commit = commit,
            checkedOut = head, branchPoint = branchPoint, offered = offered(root, branchPoint, head), since = differentOnDisk(root, sha),
        )
    }

    /** The files on disk that aren't as they were in commit [sha], by path now, with the path there ([BranchDiff.since]). */
    private fun differentOnDisk(root: Path, sha: String): Map<String, String?> {
        val changed = parseNameStatus(output(root, GitCommand.DIFF, "--name-status", "-z", "-M", "--no-ext-diff", "--no-color", sha, "--"))
            .associateTo(LinkedHashMap()) { (status, oldPath, path) -> path to if (status == FileChangeStatus.ADDED) null else oldPath ?: path }
        untracked(root).forEach { changed.putIfAbsent(it, null) }
        return changed
    }

    /** New files git doesn't track yet, without the ignored ones. Another repository inside this one (`sub/`) isn't a file of it. */
    private fun untracked(root: Path): List<String> =
        paths(output(root, GitCommand.LS_FILES, "--others", "--exclude-standard", "-z")).filterNot { it.endsWith('/') }

    private fun branchPoint(root: Path, compareWith: String?, head: String): String? {
        val base = if (compareWith != null) BaseCandidate(compareWith, compareWith).takeIf { exists(root, it) } else BASE_CANDIDATES.firstOrNull { exists(root, it) }
        return base?.let { found -> run(root, GitCommand.MERGE_BASE, found.ref, head).takeIf { it.success() }?.outputAsJoinedString?.trim() }
    }

    private fun offered(root: Path, branchPoint: String?, head: String): List<BranchCommit> =
        branchPoint?.let { ownCommits(root, it, head) }.orEmpty().ifEmpty { latestCommits(root, head) }

    /** The branch's own commits and the merges into it, newest first; not the commits a merge brought. */
    private fun ownCommits(root: Path, branchPoint: String, head: String): List<BranchCommit> =
        parseCommits(output(root, GitCommand.LOG, "--first-parent", COMMIT_FORMAT, "$branchPoint..$head"))

    private fun latestCommits(root: Path, head: String): List<BranchCommit> =
        parseCommits(output(root, GitCommand.LOG, "--first-parent", "-$LATEST", COMMIT_FORMAT, head))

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
    fun filesAt(root: Path, revision: String, wanted: (String) -> Boolean): List<String> {
        if (revision != BranchDiff.WORKING_TREE) return paths(output(root, GitCommand.LS_TREE, "-r", "-z", "--name-only", revision)).filter(wanted)
        // A deleted file stays in the index until its deletion is staged, and an unmerged one is listed three times
        return paths(output(root, GitCommand.LS_FILES, "-z", "--cached", "--others", "--exclude-standard")).distinct().filter { wanted(it) && isFile(root.resolve(it)) }
    }

    private fun paths(output: String): List<String> = output.split('\u0000').map { it.trim('\n', '\r') }.filter(String::isNotEmpty)

    /** How many git processes this service has started. Tests use it to prove reads are batched. */
    @get:TestOnly
    internal val gitProcessCount: Int get() = processes.get()

    private val processes = AtomicInteger()

    /**
     * Reads many files at once: [fileText] for each (revision, path) request, in the same order, from one
     * `git cat-file --batch` process. One process per file cost ~65 ms each on Windows and made a 43-file refresh take
     * 12 s. Not on the UI thread.
     *
     * For [BranchDiff.WORKING_TREE] the file is read from disk. Then every text asked for gets LF line ends: with
     * `core.autocrlf` a file has others on disk than in git, and each method would look changed.
     */
    fun fileTexts(root: Path, requests: List<Pair<String, String>>): List<String?> {
        if (requests.isEmpty()) return emptyList()
        if (requests.any { it.first == BranchDiff.WORKING_TREE }) {
            val (onDisk, inGit) = requests.partition { it.first == BranchDiff.WORKING_TREE }
            val texts = inGit.zip(fileTexts(root, inGit)).toMap() + onDisk.associateWith { textOnDisk(root, it.second) }
            return requests.map { texts[it]?.replace("\r\n", "\n") }
        }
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
        if (revision == BranchDiff.WORKING_TREE) return textOnDisk(root, path)
        // The (Project, VirtualFile, ...) constructor: the (File, GitExecutable, ...) one is gone in IntelliJ 2026.2
        val rootDir = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root) ?: return null
        val handler = GitBinaryHandler(project, rootDir, GitCommand.CAT_FILE)
        handler.addParameters("blob", "$revision:$path")
        handler.setSilent(true)
        processes.incrementAndGet()
        val bytes = try {
            handler.run()
        } catch (e: VcsException) {
            // Mostly a file that isn't in that revision; the log says it when it was git
            thisLogger().info("Review Buddy: git has no $path at $revision: ${e.message}")
            return null
        }
        return decode(bytes, 0, bytes.size)
    }

    private fun textOnDisk(root: Path, path: String): String? {
        val file = root.resolve(path)
        if (!isFile(file)) return null
        return try {
            Files.readAllBytes(file).let { decode(it, 0, it.size) }
        } catch (_: IOException) {
            null // deleted, or locked by another program, a moment ago
        }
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

        /** Hash, full hash, parents and subject of a commit, tabs between them: a subject can have tabs too, so it is last. */
        private const val COMMIT_FORMAT = "--format=%h%x09%H%x09%P%x09%s"

        /** How many commits are offered when none is the branch's own. */
        const val LATEST = 30

        /** A tree with nothing in it, which git knows in every repository: what the first commit is compared with. */
        private const val EMPTY_TREE = "4b825dc642cb6eb9a060e54bf8d69288fbee4904"
        private const val EMPTY_TREE_SHA256 = "6ef19b41225c5369f1c104d45d8d85efa9b057b53b14b4b9b939dd74decc5321"

        /** Git looks for a zero byte this far to call a file binary, and past this size calls it that without looking. */
        private const val BINARY_CHECK = 8000
        private const val BIG_FILE = 512L * 1024 * 1024

        /** A link isn't followed: git keeps where it points, and what it points at may be outside the repository. */
        private fun isFile(path: Path): Boolean = Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)

        /** What `git diff --numstat` would say of a new file: its lines, the last one also without a line end. */
        private fun countLines(file: Path): LineCount? {
            if (Files.isSymbolicLink(file)) return LineCount(1, 0, binary = false)
            if (!isFile(file)) return null
            return try {
                if (Files.size(file) > BIG_FILE) return LineCount(0, 0, binary = true)
                Files.newInputStream(file).use { input ->
                    val buffer = ByteArray(64 * 1024)
                    var lines = 0
                    var read = 0L
                    var last = '\n'.code.toByte()
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        for (i in 0 until count) {
                            if (read + i < BINARY_CHECK && buffer[i] == 0.toByte()) return LineCount(0, 0, binary = true)
                            if (buffer[i] == '\n'.code.toByte()) lines++
                        }
                        if (count > 0) last = buffer[count - 1]
                        read += count
                    }
                    LineCount(if (last == '\n'.code.toByte()) lines else lines + 1, 0, binary = false)
                }
            } catch (_: IOException) {
                null
            }
        }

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

        /** `git log` with [COMMIT_FORMAT]: one line per commit. */
        private fun parseCommits(output: String): List<BranchCommit> = output.lines().filter(String::isNotBlank).map { line ->
            val (sha, id, parents, subject) = line.split('\t', limit = 4)
            BranchCommit(sha.trim(), subject.trim(), id, parents.split(' ').count(String::isNotEmpty))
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
