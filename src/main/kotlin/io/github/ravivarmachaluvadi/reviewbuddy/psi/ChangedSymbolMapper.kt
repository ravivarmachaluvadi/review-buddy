package io.github.ravivarmachaluvadi.reviewbuddy.psi

import com.intellij.ide.highlighter.JavaFileType
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.pom.java.LanguageLevel
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.PsiField
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.PsiImportList
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiMember
import com.intellij.psi.PsiMethod
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.util.PsiUtil

enum class ChangeKind(val label: String) {
    ADDED("Added"),
    MODIFIED("Modified"),
    DELETED("Deleted"),

    /** Parameter types, return type, visibility, `static`, type parameters or `throws` changed: callers may be affected. */
    SIGNATURE_CHANGED("Signature changed"),

    /** Only whitespace changed (inside a member), or only whitespace and imports (a whole file). Safe to skip. */
    MECHANICAL("Mechanical"),
}

/** [STATEMENT]: an SQL statement (or `<sql>` fragment) of a MyBatis mapper XML file (phase 4f). */
enum class MemberType { CLASS, METHOD, CONSTRUCTOR, FIELD, STATEMENT }

/**
 * One changed part of a Java file, or one SQL statement of a mapper XML file.
 *
 * @param classFqn the class it belongs to (for a CLASS, the class itself), e.g. `shop.Order.Line`; for a statement the
 *   mapper interface its file's namespace names
 * @param signature what the reviewer sees: `placeOrder(Order)`, `repository`, the class's simple name, or a statement's
 *   `select findOpen`
 * @param key stable identity used to find it again in the real file, e.g. `shop.OrderService#placeOrder(Order)`, or
 *   `shop.OrderMapper#sql:findOpen` for a statement
 * @param line 0-based line of its name on the branch; null when deleted
 * @param baseLine 0-based line of its name on the base; null when added
 */
data class ChangedMember(
    val type: MemberType,
    val classFqn: String,
    val name: String,
    val signature: String,
    val key: String,
    val kind: ChangeKind,
    val line: Int?,
    val baseLine: Int?,
) {
    val isMethod: Boolean get() = type == MemberType.METHOD || type == MemberType.CONSTRUCTOR

    val isStatement: Boolean get() = type == MemberType.STATEMENT
}

/**
 * By the key of each one's member. A class moved to another module is deleted in one file and added in another under the
 * same key: the member that is there now wins, whichever comes first. Of two that are both there, the last.
 */
fun <T> List<T>.byKey(member: (T) -> ChangedMember): Map<String, T> =
    sortedBy { member(it).kind != ChangeKind.DELETED }.associateBy { member(it).key }

/**
 * @param mechanical the file's texts differ, but only in whitespace and imports (and no import now points to a
 *   different class with the same name)
 * @param classAnnotations annotation names on the file's top-level classes (branch side, or base for a deleted file)
 * @param edits each Modified method's or constructor's edit, by member key, for finding the same edit in many places
 * @param calls the calls each Modified or Signature-changed method or constructor no longer makes and its new ones, by
 *   member key (on the branch); only methods whose calls changed are listed
 * @param syntaxErrors the branch's text has some (a file in the middle of an edit, a merge's conflict marks), so members may be missing
 */
data class FileMapping(
    val members: List<ChangedMember>,
    val mechanical: Boolean,
    val classAnnotations: Set<String>,
    val edits: Map<String, MemberEdit> = emptyMap(),
    val calls: Map<String, CallChange> = emptyMap(),
    val syntaxErrors: Boolean = false,
)

/**
 * Compares the base and branch versions of one Java file member by member: classes by full name, methods by name and
 * parameter types, fields by name. This is deliberately not done with git's changed-line ranges: those often include
 * the closing brace of the method above an insertion, and they report a method that only moved as changed.
 */
class ChangedSymbolMapper(private val project: Project) {

    /** [baseText] is null for a new file, [branchText] null for a deleted one. */
    fun map(fileName: String, baseText: String?, branchText: String?): FileMapping = readPsi {
        val base = baseText?.let { parse(fileName, it) }
        val branch = branchText?.let { parse(fileName, it) }
        val baseClasses = base?.let(JavaMembers::classes).orEmpty().associateBy(JavaMembers::classKey)
        val branchClasses = branch?.let(JavaMembers::classes).orEmpty().associateBy(JavaMembers::classKey)

        val members = ArrayList<ChangedMember>()
        val found = Found()
        for (fqn in (branchClasses.keys + baseClasses.keys).distinct()) {
            val before = baseClasses[fqn]
            val after = branchClasses[fqn]
            when {
                before == null -> members += everything(after!!, ChangeKind.ADDED)
                after == null -> members += everything(before, ChangeKind.DELETED)
                else -> {
                    if (JavaMembers.ownTokens(before) != JavaMembers.ownTokens(after)) members += classMember(after, before, ChangeKind.MODIFIED)
                    members += compareMembers(fqn, JavaMembers.methods(before), JavaMembers.methods(after), MemberKind.METHOD, found)
                    members += compareMembers(fqn, JavaMembers.fields(before), JavaMembers.fields(after), MemberKind.FIELD, found)
                }
            }
        }
        members.sortWith(compareBy({ it.line ?: it.baseLine ?: 0 }, { it.key }))

        FileMapping(
            members = members,
            mechanical = base != null && branch != null && isMechanical(base, branch),
            classAnnotations = (branch ?: base)?.let(JavaMembers::classAnnotations).orEmpty(),
            edits = found.edits,
            calls = found.calls,
            syntaxErrors = branch != null && PsiTreeUtil.findChildOfType(branch, PsiErrorElement::class.java) != null,
        )
    }

    /** What comparing a changed method's two versions finds besides its kind, by member key (on the branch). */
    private class Found {
        val edits = LinkedHashMap<String, MemberEdit>()
        val calls = LinkedHashMap<String, CallChange>()

        /** A Modified or Signature-changed method's or constructor's calls, kept when they changed. */
        fun calls(key: String, old: PsiMethod, new: PsiMethod) {
            val change = MemberCalls.of(old, new)
            if (!change.isEmpty) calls[key] = change
        }
    }

    private fun parse(fileName: String, text: String): PsiJavaFile = parse(project, fileName, text)

    companion object {
        /**
         * One version of a Java file, parsed on its own outside the project (the risk rules read both versions the same
         * way). Line numbers match the file's own, with Windows line ends turned into `\n`. Call inside a read action.
         */
        fun parse(project: Project, fileName: String, text: String): PsiJavaFile {
            val file = PsiFileFactory.getInstance(project)
                .createFileFromText(fileName, JavaFileType.INSTANCE, StringUtil.convertLineSeparators(text)) as PsiJavaFile
            // Parse records, text blocks, sealed types etc. whatever the project's own language level is
            file.putUserData(PsiUtil.FILE_LANGUAGE_LEVEL_KEY, LanguageLevel.HIGHEST)
            return file
        }
    }

    /** Whole-file check: everything outside the import list has the same tokens, and no imported name changed meaning. */
    private fun isMechanical(base: PsiJavaFile, branch: PsiJavaFile): Boolean {
        if (base.text == branch.text) return false
        val outsideImports = { file: PsiJavaFile -> JavaMembers.tokens(file) { it is PsiImportList } }
        if (outsideImports(base) != outsideImports(branch)) return false
        val before = JavaMembers.importedNames(base)
        val after = JavaMembers.importedNames(branch)
        return before.keys.intersect(after.keys).all { before[it] == after[it] }
    }

    /** A new or deleted class: the class and every method and field in it. Its inner classes are visited on their own. */
    private fun everything(cls: PsiClass, kind: ChangeKind): List<ChangedMember> {
        val fqn = JavaMembers.classKey(cls)
        val added = kind == ChangeKind.ADDED
        fun describeAll(members: List<PsiMember>, memberKind: MemberKind) = members.map {
            describe(fqn, it, memberKind, kind, line = if (added) lineOf(it) else null, baseLine = if (added) null else lineOf(it))
        }
        return listOf(classMember(cls.takeIf { added }, cls.takeUnless { added }, kind)) +
            describeAll(JavaMembers.methods(cls), MemberKind.METHOD) +
            describeAll(JavaMembers.fields(cls), MemberKind.FIELD)
    }

    private fun classMember(branch: PsiClass?, base: PsiClass?, kind: ChangeKind): ChangedMember {
        val cls = branch ?: base!!
        val fqn = JavaMembers.classKey(cls)
        return ChangedMember(MemberType.CLASS, fqn, cls.name.orEmpty(), cls.name.orEmpty(), fqn, kind, branch?.let(::lineOf), base?.let(::lineOf))
    }

    /** Also puts each Modified method's edit, and each Modified or Signature-changed method's calls, in [found]. */
    private fun <T : PsiMember> compareMembers(
        fqn: String,
        before: List<T>,
        after: List<T>,
        kind: MemberKind,
        found: Found,
    ): List<ChangedMember> {
        val result = ArrayList<ChangedMember>()
        val baseByKey = before.groupBy(kind::short)
        val branchByKey = after.groupBy(kind::short)
        val baseOnly = ArrayList<T>()
        val branchOnly = ArrayList<T>()

        for (key in (branchByKey.keys + baseByKey.keys).distinct()) {
            val olds = baseByKey[key].orEmpty()
            val news = branchByKey[key].orEmpty()
            // Of overloads whose types have the same short name, those written alike belong together (phase 7o)
            val oldsWritten = olds.groupBy(kind::written)
            val alike = news.groupBy(kind::written).flatMap { (written, same) -> oldsWritten[written].orEmpty().zip(same) }
            val pairs = alike + (olds - alike.map { it.first }.toSet()).zip(news - alike.map { it.second }.toSet())
            pairs.forEach { (old, new) -> compareMatched(fqn, old, new, kind, found)?.let(result::add) }
            baseOnly += olds - pairs.map { it.first }.toSet()
            branchOnly += news - pairs.map { it.second }.toSet()
        }

        // One unmatched member with the same name on each side is the same member with a new signature
        val baseByName = baseOnly.groupBy { it.name }
        val branchByName = branchOnly.groupBy { it.name }
        for (member in branchOnly) {
            val counterpart = baseByName[member.name]?.singleOrNull()?.takeIf { branchByName[member.name]?.size == 1 }
            if (counterpart != null) {
                result += describe(fqn, member, kind, ChangeKind.SIGNATURE_CHANGED, lineOf(member), lineOf(counterpart))
                if (kind == MemberKind.METHOD) found.calls(kind.key(fqn, member), counterpart as PsiMethod, member as PsiMethod)
                baseOnly.remove(counterpart)
            } else {
                result += describe(fqn, member, kind, ChangeKind.ADDED, lineOf(member), null)
            }
        }
        baseOnly.forEach { result += describe(fqn, it, kind, ChangeKind.DELETED, null, lineOf(it)) }
        return result
    }

    private fun <T : PsiMember> compareMatched(fqn: String, old: T, new: T, kind: MemberKind, found: Found): ChangedMember? {
        if (old.text == new.text) return null
        val change = when {
            kind.header(old) != kind.header(new) -> ChangeKind.SIGNATURE_CHANGED
            JavaMembers.tokens(old) == JavaMembers.tokens(new) -> ChangeKind.MECHANICAL
            else -> ChangeKind.MODIFIED
        }
        // Only a Modified method's edit can be another's: added, deleted and signature-changed ones carry their own name
        if (kind == MemberKind.METHOD && change == ChangeKind.MODIFIED) found.edits[kind.key(fqn, new)] = MemberEdits.of(old as PsiMethod, new as PsiMethod)
        if (kind == MemberKind.METHOD && change != ChangeKind.MECHANICAL) found.calls(kind.key(fqn, new), old as PsiMethod, new as PsiMethod)
        return describe(fqn, new, kind, change, lineOf(new), lineOf(old))
    }

    private fun describe(fqn: String, member: PsiMember, kind: MemberKind, change: ChangeKind, line: Int?, baseLine: Int?): ChangedMember {
        val type = when {
            kind == MemberKind.FIELD -> MemberType.FIELD
            (member as PsiMethod).isConstructor -> MemberType.CONSTRUCTOR
            else -> MemberType.METHOD
        }
        return ChangedMember(type, fqn, member.name.orEmpty(), kind.signature(member), kind.key(fqn, member), change, line, baseLine)
    }

    private fun lineOf(member: PsiMember): Int = StringUtil.offsetToLineNumber(member.containingFile.text, JavaMembers.nameOffset(member))

    /** Methods and fields are compared the same way; only how they are named and what counts as their signature differs. */
    private enum class MemberKind {
        METHOD {
            override fun key(fqn: String, member: PsiMember) = JavaMembers.methodKey(fqn, member as PsiMethod)
            override fun short(member: PsiMember) = "${member.name}(${JavaMembers.shortTypes(member as PsiMethod)})"
            override fun written(member: PsiMember) = JavaMembers.writtenTypes(member as PsiMethod).toString()
            override fun signature(member: PsiMember) = JavaMembers.methodSignature(member as PsiMethod)
            override fun header(member: PsiMember) = JavaMembers.methodHeader(member as PsiMethod)
        },
        FIELD {
            override fun key(fqn: String, member: PsiMember) = JavaMembers.fieldKey(fqn, member as PsiField)
            override fun short(member: PsiMember) = member.name.orEmpty()
            override fun written(member: PsiMember) = member.name.orEmpty()
            override fun signature(member: PsiMember) = member.name.orEmpty()
            override fun header(member: PsiMember) = JavaMembers.fieldHeader(member as PsiField)
        };

        abstract fun key(fqn: String, member: PsiMember): String

        /** The same for a member and its other version, and for few others: overloads whose types have the same short name are told apart by [written]. */
        abstract fun short(member: PsiMember): String
        abstract fun written(member: PsiMember): String
        abstract fun signature(member: PsiMember): String
        abstract fun header(member: PsiMember): String
    }
}
