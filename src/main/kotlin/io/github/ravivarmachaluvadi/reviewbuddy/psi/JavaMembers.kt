package io.github.ravivarmachaluvadi.reviewbuddy.psi

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.psi.JavaTokenType
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiCompiledElement
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiField
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiJavaToken
import com.intellij.psi.PsiMember
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiModifierList
import com.intellij.psi.PsiModifierListOwner
import com.intellij.psi.PsiParameter
import com.intellij.psi.PsiTypeElement
import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.javadoc.PsiDocComment
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.JavaPsiRecordUtil
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.psi.util.PsiTreeUtil
import java.util.concurrent.Callable

/**
 * Runs [compute] with read access to PSI. On the UI thread (or inside a read action) it just runs it; on a background
 * thread it uses a non-blocking read action. Not `ReadAction.compute`: IntelliJ 2026.2 deprecates every blocking read
 * action, and its replacement doesn't exist in 2025.2. [compute] must be safe to restart (it may be, if a write
 * action interrupts it).
 */
internal fun <T> readPsi(compute: () -> T): T =
    if (ApplicationManager.getApplication().isReadAccessAllowed) compute()
    else ReadAction.nonBlocking(Callable { compute() }).executeSynchronously()

/**
 * Like [readPsi], for code that searches the project's indexes (finding callers, implementations): on a background
 * thread it first waits until IntelliJ has finished indexing. Inside a read action it can't wait, so it fails instead
 * of returning half an answer.
 */
internal fun <T> readPsiInSmartMode(project: Project, compute: () -> T): T =
    if (ApplicationManager.getApplication().isReadAccessAllowed) {
        check(!DumbService.isDumb(project)) { "IntelliJ is still indexing; flows need the indexes" }
        compute()
    } else {
        ReadAction.nonBlocking(Callable { compute() }).inSmartMode(project).executeSynchronously()
    }

/**
 * How Review Buddy names and compares the parts of a Java file. The mapper (base vs branch text) and the locator (the
 * real file in the editor) both use these, so a member found in one is found by the same key in the other.
 */
internal object JavaMembers {

    /** Named classes, outer before inner. Anonymous and local classes are part of the method that contains them. */
    fun classes(file: PsiJavaFile): List<PsiClass> = file.classes.flatMap(::withInnerClasses).filter { it.qualifiedName != null }

    /** The inner classes written in [cls], not those another plugin adds (`innerClasses` has the one Lombok makes for `@Builder`). */
    private fun withInnerClasses(cls: PsiClass): List<PsiClass> = listOf(cls) + PsiTreeUtil.getChildrenOfTypeAsList(cls, PsiClass::class.java).flatMap(::withInnerClasses)

    /** Methods and constructors written in this class (not inherited, not generated, not inside inner classes). */
    fun methods(cls: PsiClass): List<PsiMethod> = PsiTreeUtil.getChildrenOfTypeAsList(cls, PsiMethod::class.java)

    /** Fields and enum constants written in this class. */
    fun fields(cls: PsiClass): List<PsiField> = PsiTreeUtil.getChildrenOfTypeAsList(cls, PsiField::class.java)

    fun classKey(cls: PsiClass): String = cls.qualifiedName!!

    /**
     * e.g. `shop.OrderService#findAll(Map,int[])`: erased simple type names, so `java.util.Map<K, V>` and `Map` agree. Only where two methods
     * of the class would be called the same do their types stand in full: `of(shop.model.Order)` beside `of(stock.Order)` (phase 7p).
     */
    fun methodKey(classFqn: String, method: PsiMethod): String = "$classFqn#${method.name}(${types(method).joinToString(",")})"

    /** e.g. `findAll(Map, int[])`: what the reviewer sees. */
    fun methodSignature(method: PsiMethod): String = "${method.name}(${types(method).joinToString(", ")})"

    private fun types(method: PsiMethod): List<String> {
        val simple = simpleTypes(method)
        val isShared = sameNamed(method).any { it != method && simpleTypes(it) == simple }
        return if (isShared) fullTypes(method) else simple
    }

    /**
     * What to pair the methods of two versions of a class by. One version alone may have two that would be called the same, so [methodKey],
     * which looks at one version, can give a method another name in the other.
     */
    fun pairingKeys(before: List<PsiMethod>, after: List<PsiMethod>): (PsiMethod) -> List<String> {
        fun simple(method: PsiMethod) = listOf(method.name) + simpleTypes(method)
        val shared = listOf(before, after).flatMap { methods -> methods.groupingBy(::simple).eachCount().filterValues { it > 1 }.keys }.toSet()
        return { method -> simple(method).let { if (it in shared) listOf(method.name) + fullTypes(method) else it } }
    }

    /** The method that [method], of another version of the class, is in [cls]. */
    fun sameIn(cls: PsiClass, method: PsiMethod): PsiMethod? {
        val candidates = overloads(cls, method.name)
        val key = pairingKeys(candidates, sameNamed(method))
        return candidates.firstOrNull { key(it) == key(method) }
    }

    /** Whether another method, or constructor, written in its class is called the same. */
    fun isOneOfSeveral(method: PsiMethod): Boolean = sameNamed(method).size > 1

    private fun sameNamed(method: PsiMethod): List<PsiMethod> = method.containingClass?.let { overloads(it, method.name) } ?: listOf(method)

    /** The methods called [name] that are written in [cls]. Not those another plugin adds: only one of two versions has them. */
    private fun overloads(cls: PsiClass, name: String): List<PsiMethod> =
        if (cls is PsiCompiledElement) cls.findMethodsByName(name, false).toList()
        else CachedValuesManager.getCachedValue(cls) {
            CachedValueProvider.Result.create(methods(cls).groupBy { it.name }, PsiModificationTracker.MODIFICATION_COUNT)
        }[name].orEmpty()

    fun fieldKey(classFqn: String, field: PsiField): String = "$classFqn#${field.name}"

    /** What callers depend on. If this differs, the change is SignatureChanged rather than Modified. */
    fun methodHeader(method: PsiMethod): String = listOf(
        visibility(method),
        if (method.hasModifierProperty(PsiModifier.STATIC)) "static" else "",
        squash(method.typeParameterList?.text),
        squash(method.returnTypeElement?.text),
        writtenTypes(method).joinToString(",") { squash(it?.text) },
        squash(method.throwsList.text),
    ).joinToString("|")

    /** The parameters' types. A record's short constructor (`Range { … }`) writes none, and stands for the one that takes the record's values. */
    private fun writtenTypes(method: PsiMethod): List<PsiTypeElement?> =
        if (JavaPsiRecordUtil.isCompactConstructor(method)) method.containingClass!!.recordComponents.map { it.typeElement } else method.parameterList.parameters.map { it.typeElement }

    fun fieldHeader(field: PsiField): String = listOf(
        visibility(field),
        if (field.hasModifierProperty(PsiModifier.STATIC)) "static" else "",
        squash(field.typeElement?.text),
    ).joinToString("|")

    /**
     * The code with all whitespace between tokens dropped. Two texts with equal tokens differ only in layout. Whitespace
     * inside a token (a string literal, a comment) is kept, so `"a b"` and `"ab"` stay different.
     */
    fun tokens(element: PsiElement, skip: (PsiElement) -> Boolean = { false }): List<String> {
        val out = ArrayList<String>()
        fun walk(e: PsiElement) {
            if (skip(e)) return
            var child = e.firstChild
            if (child == null) {
                if (e !is PsiWhiteSpace && e.textLength > 0) out += e.text
                return
            }
            while (child != null) {
                walk(child)
                child = child.nextSibling
            }
        }
        walk(element)
        return out
    }

    /** The class's own code: its annotations, declaration, initializers and braces, without its members, what stands between them, and the comments [but] these. */
    fun ownTokens(cls: PsiClass, but: Set<String> = emptySet()): List<String> =
        tokens(cls) { it.parent == cls && (it is PsiMethod || it is PsiField || it is PsiClass || isSeparator(it) || it is PsiComment && it.text in but) }

    /** The comma after an enum's constant or a field, and the semicolon after the last one: a new constant changes no other and not the enum (phase 7p). */
    private fun isSeparator(element: PsiElement): Boolean = element is PsiJavaToken && (element.tokenType == JavaTokenType.COMMA || element.tokenType == JavaTokenType.SEMICOLON)

    /** A field's code in parts: its modifiers, its type and the rest. In `int a = 1, b = 2;` only the first one has the two in its own text (phase 7p). */
    fun fieldCode(field: PsiField): List<PsiElement> =
        listOfNotNull(field.modifierList, field.typeElement) + field.children.filterNot { it is PsiModifierList || it is PsiTypeElement || isSeparator(it) || it is PsiWhiteSpace }

    /** The comments above [member] that are no Javadoc; IntelliJ counts them as part of it. */
    fun commentsAbove(member: PsiMember): List<PsiComment> =
        generateSequence(member.firstChild) { it.nextSibling }.takeWhile { it is PsiWhiteSpace || it is PsiComment }.filterIsInstance<PsiComment>().filter { it !is PsiDocComment }.toList()

    /** Annotation names as written (`Service`, `RestController`), from the file's top-level classes. */
    fun classAnnotations(file: PsiJavaFile): Set<String> =
        file.classes.flatMap { cls -> cls.modifierList?.annotations.orEmpty().mapNotNull { it.nameReferenceElement?.referenceName } }.toSet()

    /** Simple name → full name for each single import, e.g. `List` → `java.util.List`. */
    fun importedNames(file: PsiJavaFile): Map<String, String> =
        file.importList?.allImportStatements.orEmpty()
            .filter { !it.isOnDemand }
            .mapNotNull { squash(it.importReference?.text).takeIf(String::isNotEmpty) }
            .associateBy { it.substringAfterLast('.') }

    fun nameOffset(member: PsiMember): Int = (member as? PsiClass)?.nameIdentifier?.textOffset
        ?: (member as? PsiMethod)?.nameIdentifier?.textOffset
        ?: (member as? PsiField)?.nameIdentifier?.textOffset
        ?: member.textOffset

    private fun visibility(owner: PsiModifierListOwner): String =
        listOf(PsiModifier.PUBLIC, PsiModifier.PROTECTED, PsiModifier.PRIVATE).firstOrNull(owner::hasModifierProperty) ?: "package"

    private fun simpleTypes(method: PsiMethod): List<String> = method.parameterList.parameters.map { withoutPackage(erased(it)) }

    /** The types with their package where the code or an import names it, and a type parameter with its bound. */
    private fun fullTypes(method: PsiMethod): List<String> {
        val imported = (method.containingFile as? PsiJavaFile)?.takeIf { it !is PsiCompiledElement }?.let(::importedNames).orEmpty()
        return method.parameterList.parameters.map { parameter ->
            val type = erased(parameter)
            val first = type.takeWhile(Char::isJavaIdentifierPart)
            val full = method.typeParameters.firstOrNull { it.name == first }?.let { withoutAnnotations(it.text).trim().replace(Regex("\\s+"), " ") } ?: imported[first] ?: first
            full + type.removePrefix(first)
        }
    }

    /**
     * [parameter]'s type as written, without annotations and generics; `byte b[]` is a `byte[]`. A record's short constructor
     * (`Range { … }`) writes no parameters: it takes the record's values.
     */
    private fun erased(parameter: PsiParameter): String {
        val behind = generateSequence(parameter.nameIdentifier?.nextSibling) { it.nextSibling }.count { it is PsiJavaToken && it.tokenType == JavaTokenType.LBRACKET }
        return erased(parameter.typeElement?.text ?: parameter.type.presentableText) + "[]".repeat(behind)
    }

    /** A type as written, without annotations, generics or package: `java.util.Map<K, V>` → `Map`, `String...` → `String[]`. */
    fun typeKey(type: PsiTypeElement?): String = withoutPackage(erased(type?.text ?: return "?"))

    private fun erased(type: String): String = squash(stripGenerics(withoutAnnotations(type))).replace("...", "[]")

    private fun withoutAnnotations(type: String): String = type.replace(Regex("@[\\w.]+(\\([^)]*\\))?"), "")

    private fun withoutPackage(type: String): String = type.replace(Regex("([\\w$]+\\.)+"), "")

    private fun stripGenerics(text: String): String = buildString {
        var depth = 0
        for (c in text) {
            when {
                c == '<' -> depth++
                c == '>' -> depth--
                depth == 0 -> append(c)
            }
        }
    }

    private fun squash(text: String?): String = text?.filterNot(Char::isWhitespace).orEmpty()
}
