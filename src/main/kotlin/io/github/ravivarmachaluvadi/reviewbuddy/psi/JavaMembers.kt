package io.github.ravivarmachaluvadi.reviewbuddy.psi

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiCompiledElement
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiField
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiMember
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiModifierListOwner
import com.intellij.psi.PsiParameter
import com.intellij.psi.PsiTypeElement
import com.intellij.psi.PsiWhiteSpace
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

    /** e.g. `shop.OrderService#findAll(Map,int[])`: erased simple type names, so `java.util.Map<K, V>` and `Map` agree. Two overloads never have the same ([types]). */
    fun methodKey(classFqn: String, method: PsiMethod): String = "$classFqn#${method.name}(${types(method).joinToString(",")})"

    /** e.g. `findAll(Map, int[])`: what the reviewer sees. */
    fun methodSignature(method: PsiMethod): String = "${method.name}(${types(method).joinToString(", ")})"

    /** The short names, or the types as they are written where another method of the class has the same short ones: `on(Order.Event)` beside `on(Store.Event)` (phase 7o). */
    private fun types(method: PsiMethod): List<String> = shortTypes(method).let { short -> if (short.isNotEmpty() && alike(method).any { it != method }) writtenTypes(method) else short }

    fun shortTypes(method: PsiMethod): List<String> = method.parameterList.parameters.map(::typeKey)

    /** The types as the code writes them, without annotations and generics; a type parameter with what it extends: `T extends Order`. */
    fun writtenTypes(method: PsiMethod): List<String> = method.parameterList.parameters.map { parameter ->
        val written = plain(parameter.typeElement?.text ?: parameter.type.presentableText)
        val own = method.typeParameters.firstOrNull { it.name == written.substringBefore('[') } ?: return@map written
        "$written extends ${own.extendsList.referenceElements.joinToString(" & ") { plain(it.text) }.ifEmpty { "Object" }}"
    }

    /** The methods of [method]'s class with its name and its short types: itself, and seldom an overload. */
    private fun alike(method: PsiMethod): List<PsiMethod> {
        val cls = method.containingClass ?: return emptyList()
        return alike(method, if (cls is PsiCompiledElement) cls.findMethodsByName(method.name, false).toList() else methods(cls))
    }

    private fun alike(method: PsiMethod, among: List<PsiMethod>): List<PsiMethod> {
        val count = method.parameterList.parametersCount
        val named = among.filter { it.name == method.name && it.parameterList.parametersCount == count }
        return if (named.isEmpty() || named.singleOrNull() == method) named else shortTypes(method).let { short -> named.filter { shortTypes(it) == short } }
    }

    /** The one of [others], the methods of the same class in another version of its file, that [method] is; null when it isn't there. */
    fun find(method: PsiMethod, others: List<PsiMethod>): PsiMethod? {
        val found = alike(method, others)
        val written = writtenTypes(method)
        return found.firstOrNull { writtenTypes(it) == written } ?: found.singleOrNull()?.takeIf { one -> alike(method).none { writtenTypes(it) == writtenTypes(one) } }
    }

    fun fieldKey(classFqn: String, field: PsiField): String = "$classFqn#${field.name}"

    /** What callers depend on. If this differs, the change is SignatureChanged rather than Modified. */
    fun methodHeader(method: PsiMethod): String = listOf(
        visibility(method),
        if (method.hasModifierProperty(PsiModifier.STATIC)) "static" else "",
        squash(method.typeParameterList?.text),
        squash(method.returnTypeElement?.text),
        method.parameterList.parameters.joinToString(",") { squash(it.typeElement?.text) },
        squash(method.throwsList.text),
    ).joinToString("|")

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

    /** The class's own code: its annotations, declaration, initializers and braces, without its members. */
    fun ownTokens(cls: PsiClass): List<String> =
        tokens(cls) { it.parent == cls && (it is PsiMethod || it is PsiField || it is PsiClass) }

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

    /** [parameter]'s type as a key. A record's short constructor (`Range { … }`) writes no parameters: it takes the record's values. */
    private fun typeKey(parameter: PsiParameter): String =
        parameter.typeElement?.let(::typeKey) ?: typeKey(parameter.type.presentableText)

    /** A type as written, without annotations, generics or package: `java.util.Map<K, V>` → `Map`, `String...` → `String[]`. */
    fun typeKey(type: PsiTypeElement?): String {
        return typeKey(type?.text ?: return "?")
    }

    private fun typeKey(written: String): String = plain(written).replace(Regex("([\\w$]+\\.)+"), "")

    private fun plain(written: String): String = squash(stripGenerics(written.replace(Regex("@[\\w.]+(\\([^)]*\\))?"), ""))).replace("...", "[]")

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
