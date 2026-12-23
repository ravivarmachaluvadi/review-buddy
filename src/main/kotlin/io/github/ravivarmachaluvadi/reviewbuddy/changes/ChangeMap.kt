package io.github.ravivarmachaluvadi.reviewbuddy.changes

import com.intellij.openapi.components.service
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiff
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiffService
import io.github.ravivarmachaluvadi.reviewbuddy.diff.ChangedFile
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
 * a changed fragment (phase 4f-2).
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
     * UI thread.
     */
    fun build(project: Project, root: Path, diff: BranchDiff): ChangeMap {
        val mapper = ChangedSymbolMapper(project)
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
            val statements = if (isXml(file)) MapperStatements.map(baseText, branchText) else null
            when {
                isJava(file) -> {
                    val mapping = mapper.map(file.path.substringAfterLast('/'), baseText, branchText)
                    FileReview(file, mapping.members, mapping.mechanical, ImportanceGroups.classify(file.path, mapping.classAnnotations, mapping.mechanical), mapping.edits, mapping.calls)
                }
                statements != null -> FileReview(
                    file, statements.members, statements.mechanical, ImportanceGroups.classify(file.path, emptySet(), statements.mechanical), statements.edits,
                    mapper = true, mapperFile = MapperXml.parse(branchText),
                )
                else -> FileReview(file, emptyList(), mechanical = false, ImportanceGroups.classify(file.path, emptySet(), mechanical = false))
            }
        }
        return ChangeMap(diff, reviews)
    }

    private fun isJava(file: ChangedFile): Boolean = !file.binary && (file.path.endsWith(".java") || file.basePath.endsWith(".java"))

    private fun isXml(file: ChangedFile): Boolean = !file.binary && (file.path.endsWith(".xml") || file.basePath.endsWith(".xml"))
}

/** The Overview header. The file counts copy git's own `--stat` summary line word for word, so the two can be compared. */
object OverviewText {

    /** Same wording as git: a zero count is left out unless both are zero. */
    fun gitStat(files: Int, insertions: Int, deletions: Int): String = buildString {
        append("$files ${plural(files, "file")} changed")
        if (insertions > 0 || deletions == 0) append(", $insertions ${plural(insertions, "insertion")}(+)")
        if (deletions > 0 || insertions == 0) append(", $deletions ${plural(deletions, "deletion")}(-)")
    }

    fun gitStat(diff: BranchDiff): String = gitStat(diff.files.size, diff.files.sumOf { it.insertions }, diff.files.sumOf { it.deletions })

    fun title(diff: BranchDiff): String = "${diff.branch} compared with ${diff.base} (branched at ${diff.mergeBase.take(7)})"

    /** An empty diff says so plainly; it must never look like "everything reviewed". */
    fun counts(map: ChangeMap): String = if (map.diff.files.isEmpty()) "No changes compared with ${map.diff.base}" else gitStat(map.diff)

    /**
     * "3 methods changed in 2 classes", then the SQL statements of mapper XML files, which aren't methods (phase 4f):
     * "…; 15 SQL statements changed". Whitespace-only changes are counted apart (methods) or left out (statements).
     */
    fun methodCounts(map: ChangeMap): String {
        if (map.diff.files.isEmpty()) return ""
        val methods = map.files.flatMap { it.members }.filter { it.isMethod }
        val real = methods.filter { it.kind != ChangeKind.MECHANICAL }
        val reformatted = methods.size - real.size
        val classes = real.map { it.classFqn }.distinct().size
        val text = when {
            real.isEmpty() && reformatted == 0 -> "No Java methods changed"
            real.isEmpty() -> "No methods changed, $reformatted only reformatted"
            reformatted == 0 -> "${real.size} ${plural(real.size, "method")} changed in $classes ${plural(classes, "class")}"
            else -> "${real.size} ${plural(real.size, "method")} changed in $classes ${plural(classes, "class")}, $reformatted more only reformatted"
        }
        val statements = map.files.flatMap { it.members }.count { it.isStatement && it.kind != ChangeKind.MECHANICAL }
        return if (statements == 0) text else "$text; $statements SQL ${plural(statements, "statement")} changed"
    }

    /**
     * Where the changed methods are, e.g. "9 in main code, 3 in tests": on real pull requests tests were two thirds of
     * the changed methods, so the total alone overstates the work. Whitespace-only changes are left out, as above.
     */
    fun methodSplit(map: ChangeMap): String {
        val methods = map.files.flatMap { file -> file.members.filter { it.isMethod && it.kind != ChangeKind.MECHANICAL }.map { ImportanceGroups.isTestPath(file.file.path) } }
        if (methods.isEmpty()) return ""
        val tests = methods.count { it }
        return "${methods.size - tests} in main code, $tests in tests"
    }

    /**
     * The Overview table's Methods column: "3 changed", "2 changed, 1 reformatted", for a mapper XML file "2 statements
     * changed" (phase 4f), "—" for any other file. A file with methods (or statements) in a same-edit group ([grouped]
     * holds their keys) adds how many: "3 changed, 2 same edit".
     */
    fun methods(review: FileReview, grouped: Set<String>): String {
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

    const val SHALLOW ="This clone is shallow: commits from before it was cut off may be listed too."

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

    private fun plural(count: Int, word: String): String = when {
        count == 1 -> word
        word.endsWith("s") -> "${word}es"
        else -> "${word}s"
    }
}
