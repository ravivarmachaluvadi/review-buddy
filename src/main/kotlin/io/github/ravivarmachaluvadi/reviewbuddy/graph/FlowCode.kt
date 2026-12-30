package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiMethod
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.changes.FileReview
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiffService
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedSymbolMapper
import io.github.ravivarmachaluvadi.reviewbuddy.psi.JavaMembers
import io.github.ravivarmachaluvadi.reviewbuddy.psi.readPsi
import io.github.ravivarmachaluvadi.reviewbuddy.sql.MapperStatements
import io.github.ravivarmachaluvadi.reviewbuddy.sql.MapperXml
import java.io.IOException
import java.nio.file.Path

/**
 * One changed method (or SQL statement) of a flow, with its whole code at the branch point ([before]) and on the branch
 * ([after]), without the indentation it has in its file.
 *
 * @param path its file on the branch
 * @param before null for an added one, or when it couldn't be read
 * @param after null when it couldn't be read
 */
data class MemberCode(val member: ChangedMember, val path: String, val before: String?, val after: String?) {

    /** Every side it should have was read. When not, showing the rest as a diff would call a changed method new. */
    val complete: Boolean get() = (before != null || member.kind == ChangeKind.ADDED) && (after != null || member.kind == ChangeKind.DELETED)
}

/**
 * One method (or SQL statement) of a flow that didn't change and is between two changed steps, as it is on the branch.
 *
 * @param path its file, relative to the repository; null when the file isn't in it
 * @param code null when it couldn't be read, or has no text of its own (a constructor nobody wrote)
 */
data class UnchangedCode(val method: MethodNode, val path: String?, val code: String?)

/**
 * Reads the code a flow changed, and only that: the changed methods and SQL statements that are steps on it. On request also
 * the unchanged ones [between] two of them, which decide what the lower one is given.
 */
object FlowCode {

    /** From git, as the branch was compared: uncommitted edits aren't in it. Runs git, so not on the UI thread. */
    fun read(project: Project, root: Path, map: ChangeMap, flow: Flow): List<MemberCode> =
        of(project, map, flow) { project.service<BranchDiffService>().fileTexts(root, it) }

    /**
     * Each changed step of [flow] once, callers before what they call. [texts] reads files, each a commit and a path, in
     * the order asked (null for one that isn't there).
     */
    fun of(project: Project, map: ChangeMap, flow: Flow, texts: (List<Pair<String, String>>) -> List<String?>): List<MemberCode> {
        val changed = changedSteps(flow.root).distinctBy { it.method.key }.mapNotNull { find(map, it.method) }
        val requests = changed.flatMap { (file, member) ->
            listOfNotNull(
                (map.diff.mergeBase to file.file.basePath).takeIf { member.kind != ChangeKind.ADDED },
                (map.diff.head to file.file.path).takeIf { member.kind != ChangeKind.DELETED },
            )
        }.distinct()
        val read = requests.zip(texts(requests)).toMap()
        return changed.map { (file, member) ->
            fun code(revision: String, path: String, line: Int?): String? {
                val text = read[revision to path] ?: return null
                return if (member.isStatement) statement(text, member, line) else line?.let { method(project, path, text, member, it) }
            }
            MemberCode(
                member,
                file.file.path,
                before = if (member.kind == ChangeKind.ADDED) null else code(map.diff.mergeBase, file.file.basePath, member.baseLine),
                after = if (member.kind == ChangeKind.DELETED) null else code(map.diff.head, file.file.path, member.line),
            )
        }
    }

    /** [between] from git, as the branch was compared. Runs git, so not on the UI thread. */
    fun readBetween(project: Project, root: Path, map: ChangeMap, flow: Flow): List<UnchangedCode> =
        between(project, root, map, flow) { project.service<BranchDiffService>().fileTexts(root, it) }

    /**
     * Each unchanged step of [flow] with a changed one above and below it, once, callers first. Not the unchanged steps above
     * the first change or below the last one, and nothing outside the project. [texts] as in [of].
     */
    fun between(project: Project, root: Path, map: ChangeMap, flow: Flow, texts: (List<Pair<String, String>>) -> List<String?>): List<UnchangedCode> {
        val found = stepsBetween(flow.root, changedAbove = false).distinctBy { it.key }.map { it to inRepository(root, it.filePath) }
        val requests = found.mapNotNull { (_, path) -> path?.let { map.diff.head to it } }.distinct()
        val read = if (requests.isEmpty()) emptyMap() else requests.zip(texts(requests)).toMap()
        return found.map { (method, path) -> UnchangedCode(method, path, path?.let { read[map.diff.head to it] }?.let { unchanged(project, path, it, method.key) }) }
    }

    private fun stepsBetween(step: FlowStep, changedAbove: Boolean): List<MethodNode> =
        listOfNotNull(step.method.takeIf { changedAbove && step.change == null && !it.outsideProject && step.hasChange() }) +
            step.children.flatMap { stepsBetween(it, changedAbove || step.change != null) }

    /**
     * [file] relative to the repository at [root], or null when it is outside it. The same folder can be written in two ways
     * (`C:\PROGRA~1` and its long name, a link), so when the names say outside, the folder's own name is tried.
     */
    internal fun inRepository(root: Path, file: String?): String? {
        if (file == null) return null
        relative(root, file)?.let { return it }
        val real = try {
            root.toRealPath()
        } catch (_: IOException) {
            return null
        }
        return if (real == root) null else relative(real, file)
    }

    private fun relative(root: Path, file: String): String? =
        FileUtil.getRelativePath(root.toString().replace('\\', '/'), file.replace('\\', '/'), '/')?.takeUnless { it == ".." || it.startsWith("../") }

    /** By its key: it didn't change, so the project's file and the branch's name it alike, unless it has uncommitted edits. */
    private fun unchanged(project: Project, path: String, text: String, key: String): String? = readPsi {
        if (STATEMENT in key) return@readPsi MapperXml.parse(text)?.statement(key.substringAfter(STATEMENT))?.let { cut(StringUtil.convertLineSeparators(text), it.offset, it.text) }
        val file = ChangedSymbolMapper.parse(project, path.substringAfterLast('/'), text)
        JavaMembers.classes(file).filter { key.startsWith("${it.qualifiedName}#") }
            .flatMap { cls -> JavaMembers.methods(cls).map { it to JavaMembers.methodKey(cls.qualifiedName!!, it) } + JavaMembers.fields(cls).map { it to JavaMembers.fieldKey(cls.qualifiedName!!, it) } }
            .firstOrNull { (_, itsKey) -> itsKey == key }
            ?.let { (member, _) -> cut(file.text, member.textRange.startOffset, member.text) }
    }

    /** In the key of an SQL statement, before its name. */
    private const val STATEMENT = "#sql:"

    private fun changedSteps(step: FlowStep): List<FlowStep> = listOfNotNull(step.takeIf { it.change != null }) + step.children.flatMap(::changedSteps)

    /** The changed member a step is. Two modules can have a class of the same name: then the one in the step's file. */
    private fun find(map: ChangeMap, method: MethodNode): Pair<FileReview, ChangedMember>? {
        val found = map.files.flatMap { file -> file.members.filter { it.key == method.key }.map { file to it } }
        return found.firstOrNull { (file, _) -> method.filePath?.endsWith("/${file.file.path}") == true } ?: found.firstOrNull()
    }

    /** By the line of its name, which the comparison took from this same text: its key isn't the same on both sides. */
    private fun method(project: Project, path: String, text: String, member: ChangedMember, line: Int): String? = readPsi {
        val file = ChangedSymbolMapper.parse(project, path.substringAfterLast('/'), text)
        JavaMembers.classes(file).filter { it.qualifiedName == member.classFqn }.flatMap(JavaMembers::methods)
            .firstOrNull { it.name == member.name && StringUtil.offsetToLineNumber(file.text, JavaMembers.nameOffset(it)) == line }
            ?.let { cut(file.text, offset(it), it.text) }
    }

    private fun offset(method: PsiMethod): Int = method.textRange.startOffset

    /** By its name, or by its line when it had another before: written for another database ([MapperStatements]). */
    private fun statement(text: String, member: ChangedMember, line: Int?): String? =
        MapperXml.parse(text)?.let { file -> file.statement(member.name) ?: file.statements.firstOrNull { it.line == line } }?.let { cut(StringUtil.convertLineSeparators(text), it.offset, it.text) }

    /** [code] at [offset] of [text], with its first line's indentation, so that all its lines can lose the same. */
    private fun cut(text: String, offset: Int, code: String): String {
        val before = text.substring(text.lastIndexOf('\n', offset - 1) + 1, offset)
        return ((if (before.isBlank()) before else "") + code).trimIndent()
    }
}
