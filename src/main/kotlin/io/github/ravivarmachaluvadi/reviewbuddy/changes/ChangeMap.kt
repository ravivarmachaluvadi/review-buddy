package io.github.ravivarmachaluvadi.reviewbuddy.changes

import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiff
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiffService
import io.github.ravivarmachaluvadi.reviewbuddy.diff.ChangedFile
import io.github.ravivarmachaluvadi.reviewbuddy.diff.CommitNotShown
import io.github.ravivarmachaluvadi.reviewbuddy.diff.CompareScope
import io.github.ravivarmachaluvadi.reviewbuddy.diff.FileChangeStatus
import io.github.ravivarmachaluvadi.reviewbuddy.diff.NoBaseBranch
import io.github.ravivarmachaluvadi.reviewbuddy.diff.RemoteAhead
import io.github.ravivarmachaluvadi.reviewbuddy.psi.CallChange
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedSymbolMapper
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberEdit
import io.github.ravivarmachaluvadi.reviewbuddy.sql.MapperFile
import io.github.ravivarmachaluvadi.reviewbuddy.sql.MapperStatements
import io.github.ravivarmachaluvadi.reviewbuddy.sql.MapperXml
import java.nio.file.Path

/**
 * One changed file as the Overview shows it. [members] is empty for files other than Java and MyBatis mapper XML. [edits]
 * holds each Modified method's (or statement's) edit, by member key ([SameEdits] groups them); [calls] the calls each
 * Modified or Signature-changed method no longer makes and its new ones, by what the text says (the flows match them to
 * the project). [mapper]: a MyBatis mapper XML file, whose members are its changed statements (phase 4f); [mapperFile]
 * its statements on the branch (null when the branch deleted it), so the flows can find the statements that `<include>`
 * a changed fragment (phase 4f-2). [syntaxErrors]: a Java file whose version on the branch can't be read whole (phase 7m).
 * [failed]: comparing it ended in an error, so what changed in it isn't known (phase 7o).
 */
data class FileReview(
    val file: ChangedFile,
    val members: List<ChangedMember>,
    val mechanical: Boolean,
    val group: ImportanceGroup,
    val edits: Map<String, MemberEdit> = emptyMap(),
    val calls: Map<String, CallChange> = emptyMap(),
    val mapper: Boolean = false,
    val mapperFile: MapperFile? = null,
    val syntaxErrors: Boolean = false,
    val failed: Boolean = false,
) {
    val isJava: Boolean get() = file.path.endsWith(".java") || file.basePath.endsWith(".java")
}

/** Everything the Overview tab shows for one branch. */
data class ChangeMap(val diff: BranchDiff, val files: List<FileReview>) {

    /** The changed methods that got the same edit, worked out once and shared by every tab and the effort score. */
    val sameEdits: List<EditGroup> by lazy { SameEdits.find(this) }

    /** Each changed file's name and short place as rows show them, by path ([ShortPath.all]). */
    val shortPaths: Map<String, ShortPath> by lazy { ShortPath.all(files.map { it.file.path }) }
}

object ChangeMapBuilder {

    /**
     * Reads both versions of every changed Java and XML file from git (in one git call) and compares them: Java files
     * member by member, MyBatis mapper XML files statement by statement (any other XML file has no members). Not on the
     * UI thread. A file whose comparison ends in an error is only listed, and said to be: the others are shown (phase 7o).
     *
     * @param compare the comparison of one file, given its text before and after
     */
    fun build(project: Project, root: Path, diff: BranchDiff, compare: (ChangedFile, String?, String?) -> FileReview = comparison(project)): ChangeMap {
        val readFiles = diff.files.filter { isJava(it) || isXml(it) }
        val requests = readFiles.flatMap { file ->
            listOfNotNull(
                (diff.mergeBase to file.basePath).takeIf { file.status != FileChangeStatus.ADDED },
                (diff.head to file.path).takeIf { file.status != FileChangeStatus.DELETED },
            )
        }
        val texts = requests.zip(project.service<BranchDiffService>().fileTexts(root, requests)).toMap()

        val reviews = diff.files.map { file ->
            ProgressManager.checkCanceled()
            val baseText = if (file.status == FileChangeStatus.ADDED) null else texts[diff.mergeBase to file.basePath]
            val branchText = if (file.status == FileChangeStatus.DELETED) null else texts[diff.head to file.path]
            try {
                compare(file, baseText, branchText)
            } catch (e: ProcessCanceledException) {
                throw e
            } catch (e: Exception) {
                failed(file, e)
            } catch (e: StackOverflowError) {
                failed(file, e)
            }
        }
        return ChangeMap(diff, reviews)
    }

    private fun failed(file: ChangedFile, problem: Throwable): FileReview {
        thisLogger().warn("Review Buddy: comparing ${file.path} failed", problem)
        return unread(file).copy(failed = true)
    }

    private fun comparison(project: Project): (ChangedFile, String?, String?) -> FileReview {
        val mapper = ChangedSymbolMapper(project)
        return { file, baseText, branchText ->
            val statements = if (isXml(file)) MapperStatements.map(baseText, branchText) else null
            when {
                isJava(file) -> {
                    val mapping = mapper.map(file.path.substringAfterLast('/'), baseText, branchText)
                    FileReview(file, mapping.members, mapping.mechanical, ImportanceGroups.classify(file.path, mapping.classAnnotations, mapping.mechanical), mapping.edits, mapping.calls, syntaxErrors = mapping.syntaxErrors)
                }
                statements != null -> FileReview(
                    file, statements.members, statements.mechanical, ImportanceGroups.classify(file.path, emptySet(), statements.mechanical), statements.edits,
                    mapper = true, mapperFile = MapperXml.parse(branchText),
                )
                else -> unread(file)
            }
        }
    }

    private fun unread(file: ChangedFile) = FileReview(file, emptyList(), mechanical = false, ImportanceGroups.classify(file.path, emptySet(), mechanical = false))

    private fun isJava(file: ChangedFile): Boolean = !file.binary && (file.path.endsWith(".java") || file.basePath.endsWith(".java"))

    private fun isXml(file: ChangedFile): Boolean = !file.binary && (file.path.endsWith(".xml") || file.basePath.endsWith(".xml"))
}

/** The Overview's texts. The file counts copy git's own `--stat` summary line word for word, so the two can be compared. */
object OverviewText {

    /** Same wording as git: a zero count is left out unless both are zero. */
    fun gitStat(files: Int, insertions: Int, deletions: Int): String = buildString {
        append("$files ${plural(files, "file")} changed")
        if (insertions > 0 || deletions == 0) append(", $insertions ${plural(insertions, "insertion")}(+)")
        if (deletions > 0 || insertions == 0) append(", $deletions ${plural(deletions, "deletion")}(-)")
    }

    fun gitStat(diff: BranchDiff): String = gitStat(diff.files.size, diff.files.sumOf { it.insertions }, diff.files.sumOf { it.deletions })

    fun title(diff: BranchDiff): String = when (diff.scope) {
        CompareScope.Branch -> "${diff.branch} compared with ${diff.base} (branched at ${diff.mergeBase.take(7)})"
        CompareScope.Uncommitted -> "Not committed yet on ${diff.branch}, compared with the last commit (${diff.mergeBase.take(7)})"
        is CompareScope.Commit -> "Commit ${diff.head.take(7)} on ${diff.branch}: ${diff.commit?.subject.orEmpty()}"
    }

    /** An empty diff says so plainly; it must never look like "everything reviewed". */
    fun counts(map: ChangeMap): String = if (map.diff.files.isNotEmpty()) gitStat(map.diff) else when (map.diff.scope) {
        CompareScope.Branch -> "No changes compared with ${map.diff.base}"
        CompareScope.Uncommitted -> "Nothing to commit: your files are as in the last commit"
        is CompareScope.Commit -> "This commit changes no files"
    }

    /**
     * "3 methods changed in 2 classes", then the SQL statements of mapper XML files, which aren't methods (phase 4f):
     * "…; 15 SQL statements changed". Whitespace-only changes are counted apart (methods) or left out (statements).
     */
    fun methodCounts(map: ChangeMap): String {
        if (map.diff.files.isEmpty()) return ""
        val (changed, reformatted, classes, _, statements) = counted(map)
        val text = when {
            changed == 0 && reformatted == 0 -> NO_METHODS
            changed == 0 -> "No methods changed, $reformatted only reformatted"
            reformatted == 0 -> "$changed ${plural(changed, "method")} changed in $classes ${plural(classes, "class")}"
            else -> "$changed ${plural(changed, "method")} changed in $classes ${plural(classes, "class")}, $reformatted more only reformatted"
        }
        return if (statements == 0) text else "$text; $statements SQL ${plural(statements, "statement")} changed"
    }

    /** What the branch changed: methods, those only [reformatted], the [classes] of the changed ones, how many are [inTests], SQL [statements]. */
    data class Counted(val changed: Int, val reformatted: Int, val classes: Int, val inTests: Int, val statements: Int)

    fun counted(map: ChangeMap): Counted {
        val methods = map.files.flatMap { file -> file.members.filter { it.isMethod }.map { it to ImportanceGroups.isTestPath(file.file.path) } }
        val real = methods.filter { it.first.kind != ChangeKind.MECHANICAL }
        return Counted(
            real.size, methods.size - real.size, real.map { it.first.classFqn }.distinct().size, real.count { it.second },
            map.files.flatMap { it.members }.count { it.isStatement && it.kind != ChangeKind.MECHANICAL },
        )
    }

    const val NO_METHODS = "No Java methods changed"

    /**
     * Where the changed methods are, e.g. "9 in main code, 3 in tests": on real pull requests tests were two thirds of
     * the changed methods, so the total alone overstates the work. Whitespace-only changes are left out, as above.
     */
    fun methodSplit(map: ChangeMap): String {
        val counted = counted(map)
        return if (counted.changed == 0) "" else "${counted.changed - counted.inTests} in main code, ${counted.inTests} in tests"
    }

    /**
     * How many methods a file changed, as the pull request reports print it: "3 changed", "2 changed, 1 reformatted", for a mapper XML file "2 statements
     * changed" (phase 4f), "—" for any other file. A file with methods (or statements) in a same-edit group ([grouped]
     * holds their keys) adds how many: "3 changed, 2 same edit".
     */
    fun methods(review: FileReview, grouped: Set<String>): String {
        if (review.failed) return "not compared"
        if (review.mapper) {
            val statements = review.members.filter { it.isStatement && it.kind != ChangeKind.MECHANICAL }
            if (statements.isEmpty()) return "no statement changed"
            val text = "${statements.size} ${plural(statements.size, "statement")} changed"
            val same = statements.count { it.key in grouped }
            return if (same > 0) "$text, $same same edit" else text
        }
        if (!review.isJava) return "—"
        val methods = review.members.filter { it.isMethod }
        val real = methods.count { it.kind != ChangeKind.MECHANICAL }
        val reformatted = methods.size - real
        val text = when {
            real == 0 && reformatted == 0 -> "none"
            reformatted == 0 -> "$real changed"
            real == 0 -> "$reformatted reformatted"
            else -> "$real changed, $reformatted reformatted"
        }
        val same = methods.count { it.key in grouped }
        return if (same > 0) "$text, $same same edit" else text
    }

    /** [methods] in words, for a row without a column title (phase 7f): "3 methods changed, 2 same edit"; "" for a file without methods. */
    fun methodsInWords(review: FileReview, grouped: Set<String>): String {
        val text = methods(review, grouped)
        return when {
            review.mapper || review.failed -> text
            !review.isJava -> ""
            text == "none" -> "no method changed"
            else -> text.substringBefore(' ').let { "$it ${plural(it.toInt(), "method")} ${text.substringAfter(' ')}" }
        }
    }

    /** What is shown when it isn't the whole branch, and what an older commit can't show: in every tab (phase 7b). */
    fun scope(diff: BranchDiff, leftOut: Int = 0, editedSince: Boolean = false): List<String> = when (diff.scope) {
        CompareScope.Branch -> emptyList()
        CompareScope.Uncommitted -> listOfNotNull(
            "Only what isn't committed yet: your files compared with the last commit (${diff.mergeBase.take(7)})",
            "Files were edited since this comparison. Refresh shows them.".takeIf { editedSince },
        )
        is CompareScope.Commit -> {
            val before = when (diff.commit?.parents) {
                0 -> " (the first commit, everything in it is new)"
                null, 1 -> ""
                else -> " (a merge, compared with the branch before it)"
            }
            val traced = diff.since.keys.count { it.substringAfterLast('.') in TRACED }
            listOfNotNull("Only commit ${diff.head.take(7)}: ${diff.commit?.subject.orEmpty()}$before", notTodays(traced, leftOut).takeIf { traced > 0 })
        }
    }

    /** Files that callers, flows and messages are read from: a changed README can't make a flow go missing. */
    private val TRACED = setOf("java", "xml", "yml", "yaml", "properties")

    private fun notTodays(files: Int, leftOut: Int): String =
        "$files ${plural(files, "file")} ${if (files == 1) "is" else "are"} different today, and IntelliJ knows only today's code. So callers and tests are today's, and flows can be missing: " +
            "calls that are gone today aren't found, calls this commit didn't have aren't followed${if (leftOut > 0) " ($leftOut)" else ""}. Changes, hints and diffs are the commit's own."

    /** What is compared, in a line of its own: "feature/x compared with master". */
    fun what(diff: BranchDiff): String = when (diff.scope) {
        CompareScope.Branch -> "${diff.branch} compared with ${diff.base}"
        CompareScope.Uncommitted -> "what isn't committed yet on ${diff.branch}"
        is CompareScope.Commit -> "commit ${diff.head.take(7)} (${diff.commit?.subject.orEmpty()}) on ${diff.branch}"
    }

    fun notShown(result: CommitNotShown): String =
        if (result.cutOff) "Commit ${result.sha.take(7)} can't be compared: this shallow clone doesn't have the commit before it" else "Commit ${result.sha.take(7)} is not on ${result.branch}"

    fun notShownAdvice(result: CommitNotShown): String =
        (if (result.cutOff) "Fetch the whole history (git fetch --unshallow), pick another commit" else "Pick another commit") + " in \"Compare with\", or a branch to see the whole branch again."

    const val SHALLOW = "This clone is shallow: commits from before it was cut off may be listed too."

    /** Subjects shown in the header; the rest are counted, and all are in [commitTooltip]. */
    const val MAX_COMMITS = 10

    /**
     * What the branch is for, in its authors' words: "3 commits on this branch, newest first:" and a line per subject,
     * up to [MAX_COMMITS], then "and N more". Nothing when the branch has no commits of its own.
     */
    fun commits(diff: BranchDiff): List<String> {
        val commits = diff.commits
        if (commits.isEmpty()) return emptyList()
        val lines = ArrayList<String>()
        lines += if (commits.size == 1) "1 commit on this branch:" else "${commits.size} commits on this branch, newest first:"
        commits.take(MAX_COMMITS).forEach { lines += "· ${it.subject}" }
        if (commits.size > MAX_COMMITS) lines += "and ${commits.size - MAX_COMMITS} more"
        if (diff.shallow) lines += SHALLOW
        return lines
    }

    /** Every commit, with its short hash, for the header's tooltip. */
    fun commitTooltip(diff: BranchDiff): List<String> = diff.commits.map { "${it.sha} ${it.subject}" }

    /**
     * The Overview's warning when the local base is behind its remote copy in a way that changes the diff: "origin/master is
     * 12 commits ahead of master, and 3 of those are in this branch: their changes show here as if the branch made them."
     */
    fun remoteAhead(remoteAhead: RemoteAhead, base: String): String {
        val ahead = "${remoteAhead.ahead} ${plural(remoteAhead.ahead, "commit")}"
        val inBranch = if (remoteAhead.inBranch == 1) "1 of those is in this branch: its" else "${remoteAhead.inBranch} of those are in this branch: their"
        return "${remoteAhead.remote} is $ahead ahead of $base, and $inBranch changes show here as if the branch made them."
    }

    fun noBase(noBase: NoBaseBranch): String = when {
        noBase.fromSetting -> "No branch ${noBase.tried.single()} found (the \"Compare with\" setting)"
        else -> "No master or main branch found (tried ${noBase.tried.joinToString(", ")})"
    }

    /** What to do about [noBase]: shown under it. */
    fun noBaseAdvice(noBase: NoBaseBranch): String = when {
        noBase.fromSetting -> "Pick another branch in \"Compare with\", or Automatic."
        else -> "Create or fetch master or main to compare with, or pick a branch in \"Compare with\"."
    }

    fun plural(count: Int, word: String): String = when {
        count == 1 -> word
        word.endsWith("s") -> "${word}es"
        else -> "${word}s"
    }
}
