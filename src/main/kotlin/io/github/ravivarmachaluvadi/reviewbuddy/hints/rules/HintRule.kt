package io.github.ravivarmachaluvadi.reviewbuddy.hints.rules

import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiAnnotation
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiMember
import com.intellij.psi.PsiModifierListOwner
import com.intellij.psi.PsiVariable
import com.intellij.psi.util.PsiTreeUtil
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowText
import io.github.ravivarmachaluvadi.reviewbuddy.hints.Hint
import io.github.ravivarmachaluvadi.reviewbuddy.hints.HintInput
import io.github.ravivarmachaluvadi.reviewbuddy.hints.HintKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedSymbolMapper
import io.github.ravivarmachaluvadi.reviewbuddy.psi.JavaMembers
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType

/** One risk rule. Rules read both versions of a file by the names written in it: nothing is resolved through the project. */
internal interface HintRule {

    /** Whether this rule needs the text of a file at [path]; the engine reads only those from git. */
    fun reads(path: String): Boolean

    /** The rule's findings in one changed file. Called inside a read action. */
    fun check(file: ChangedText): List<Hint>
}

/**
 * One changed file as a rule sees it: its texts, both parsed versions (each parsed once, whichever rule asks first) and
 * the members the branch really changed (whitespace-only changes left out). [parents] is shared by every file of one
 * run, so each parent class is looked up in the source folders once. [all] are the files of the run, this one too, and
 * [keysBefore] what the configuration set.
 */
internal class ChangedText(
    private val project: Project,
    val input: HintInput,
    val parents: ParentClasses = ParentClasses(project),
    private val all: List<HintInput> = listOf(input),
    val keysBefore: KeysBefore = KeysBefore(emptyMap()),
) {

    val path: String get() = input.path
    val fileName: String get() = input.path.substringAfterLast('/')
    val isJava: Boolean get() = path.endsWith(".java")

    val members: List<ChangedMember> = input.members.filter { it.kind != ChangeKind.MECHANICAL }

    val base: PsiJavaFile? by lazy { input.baseText?.takeIf { isJava }?.let { ChangedSymbolMapper.parse(project, fileName, it) } }
    val branch: PsiJavaFile? by lazy { input.branchText?.takeIf { isJava }?.let { ChangedSymbolMapper.parse(project, fileName, it) } }

    /**
     * [members] for the rules that say what is new in the code. A class that moved to another package with its file is deleted and added in
     * [members], as its full name changed; here it is compared with what it was, so that nothing is new only because it moved.
     */
    val compared: List<ChangedMember> by lazy {
        val before = base?.packageStatement?.packageReference
        val moved = branch?.packageName.orEmpty()
        if (before == null || moved.isEmpty() || base?.packageName == moved) return@lazy members
        val range = before.textRange
        ChangedSymbolMapper(project).map(fileName, base!!.text.replaceRange(range.startOffset, range.endOffset, moved), input.branchText).members
            .filter { it.kind != ChangeKind.MECHANICAL }
            .map { if (it.kind == ChangeKind.DELETED) it.copy(classFqn = movedBack(it.classFqn, moved), key = movedBack(it.key, moved)) else it }
    }

    /** Whether a Java file of the change, this one or another, had one of [texts] before: what went to another class with its code isn't new. */
    fun wasWritten(vararg texts: String): Boolean = all.any { it.basePath.endsWith(".java") && texts.any(it.baseText.orEmpty()::contains) }

    private fun movedBack(name: String, moved: String): String = base!!.packageName + name.removePrefix(moved)

    /** The member as it was on the base; null when the branch added it. */
    fun baseOf(member: ChangedMember): PsiMember? = member.baseLine?.let { line -> base?.let { memberAt(it, member, line) } }

    /** The member as it is on the branch; null when the branch deleted it. */
    fun branchOf(member: ChangedMember): PsiMember? = member.line?.let { line -> branch?.let { memberAt(it, member, line) } }

    /** A finding about [member], at its line. */
    fun hint(kind: HintKind, message: String, member: ChangedMember, line: Int? = member.line): Hint =
        Hint(kind, message, path, line, member.baseLine, member, basePath = input.basePath)

    /** A finding about the whole file, or a line in it: on the branch, or for what only the base has, on the base. */
    fun fileHint(kind: HintKind, message: String, line: Int? = null, baseLine: Int? = null): Hint = Hint(kind, message, path, line, baseLine, basePath = input.basePath)

    /** Found by class, name and the line of its name, which the change map recorded for each side. */
    private fun memberAt(file: PsiJavaFile, member: ChangedMember, line: Int): PsiMember? {
        val names = setOf(member.classFqn, file.packageName + member.classFqn.removePrefix(branch?.packageName.orEmpty())) // it may have moved
        val cls = JavaMembers.classes(file).firstOrNull { JavaMembers.classKey(it) in names } ?: return null
        val candidates: List<PsiMember> = when (member.type) {
            MemberType.CLASS -> return cls
            MemberType.FIELD -> JavaMembers.fields(cls)
            MemberType.METHOD, MemberType.CONSTRUCTOR -> JavaMembers.methods(cls)
            MemberType.STATEMENT -> return null // in a mapper XML file, not Java
        }
        return candidates.firstOrNull { it.name == member.name && Code.line(file, JavaMembers.nameOffset(it)) == line }
    }
}

/** Small helpers the rules share. */
internal object Code {

    /** What the reviewer reads for a member: `OrderService.placeOrder(Order)`, `new OrderService(Repo)`, `class Order`. */
    fun describe(member: ChangedMember): String = FlowText.describe(member)

    fun line(file: PsiJavaFile, offset: Int): Int = StringUtil.offsetToLineNumber(file.viewProvider.contents, offset)

    /** 0-based line where [element] starts, in its own file. */
    fun line(element: PsiElement): Int = StringUtil.offsetToLineNumber(element.containingFile.viewProvider.contents, element.textOffset)

    /** The first annotation on [owner] written with one of [names] (simple names, as written). */
    fun annotation(owner: PsiModifierListOwner?, names: Set<String>): PsiAnnotation? =
        owner?.modifierList?.annotations?.firstOrNull { it.nameReferenceElement?.referenceName in names }

    /** Two annotations that differ only in layout are the same. */
    fun sameCode(a: PsiElement, b: PsiElement): Boolean = JavaMembers.tokens(a) == JavaMembers.tokens(b)

    /** Code on one line, as a reviewer would write it: `client.get().uri("/x")` from a chain spread over lines. */
    fun oneLine(text: String, max: Int = 140): String {
        val flat = text.replace(Regex("\\s*\\n\\s*"), " ").replace(" .", ".").replace("( ", "(").replace(" )", ")").trim()
        return if (flat.length <= max) flat else flat.take(max - 1) + "…"
    }

    /** The type a variable is declared with, without generics or package: `KafkaTemplate<String, Object>` → `KafkaTemplate`. */
    fun simpleType(variable: PsiVariable): String? = variable.typeElement?.text?.let(::simpleTypeName)

    /** The same for a type as written: `java.util.List<RestTemplate>` → `List`. */
    fun simpleTypeName(written: String): String? {
        val noAnnotations = written.replace(Regex("@[\\w.]+(\\([^)]*\\))?"), "")
        val noGenerics = buildString {
            var depth = 0
            for (c in noAnnotations) {
                when {
                    c == '<' -> depth++
                    c == '>' -> depth--
                    depth == 0 -> append(c)
                }
            }
        }
        return noGenerics.filterNot(Char::isWhitespace).substringAfterLast('.').takeIf { it.isNotEmpty() }
    }

    /** The classes around [element], innermost first. */
    fun enclosingClasses(element: PsiElement): Sequence<PsiClass> =
        generateSequence(PsiTreeUtil.getParentOfType(element, PsiClass::class.java)) { PsiTreeUtil.getParentOfType(it, PsiClass::class.java) }

    /** "added", "removed" or "changed", for a member's change. */
    fun verb(member: ChangedMember): String = when (member.kind) {
        ChangeKind.ADDED -> "added"
        ChangeKind.DELETED -> "removed"
        else -> "changed"
    }

    /** "a, b, c and 4 more". */
    fun list(items: List<String>, shown: Int = 5): String =
        items.take(shown).joinToString(", ") + if (items.size > shown) " and ${items.size - shown} more" else ""
}
