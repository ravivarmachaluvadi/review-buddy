package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiAnnotation
import com.intellij.psi.PsiAnonymousClass
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassInitializer
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiExpression
import com.intellij.psi.PsiExpressionList
import com.intellij.psi.PsiField
import com.intellij.psi.PsiForeachStatement
import com.intellij.psi.PsiJavaCodeReferenceElement
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiLambdaExpression
import com.intellij.psi.PsiLocalVariable
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiMember
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiMethodReferenceExpression
import com.intellij.psi.PsiNewExpression
import com.intellij.psi.PsiReferenceExpression
import com.intellij.psi.PsiVariable
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.InheritanceUtil
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.util.PsiUtil
import io.github.ravivarmachaluvadi.reviewbuddy.psi.JavaMembers
import io.github.ravivarmachaluvadi.reviewbuddy.psi.readPsiInSmartMode
import java.util.Locale

/**
 * The calls on the flows that IntelliJ can't follow, because something they need isn't there (phase 7q): a library or a module that isn't
 * loaded, a class in a language IntelliJ has no plugin for, one that only a build makes, or what Lombok writes while IntelliJ's plugin for it is off. Such a call is no step, up or down,
 * so the Overview says how many there are and what is missing. With everything loaded there are none, or a few in ten thousand.
 */
internal class UnknownCalls(private val project: Project) {

    private var calls = 0
    private val classes = HashMap<String, Int>()
    private var lombok = 0
    private var unexplained = 0
    private var firstUnexplained: String? = null

    /** A line for each cause, for the methods of [steps] and below them. Files that end in one of [saidElsewhere] have a line of their own. */
    fun lines(steps: Collection<FlowStep>, saidElsewhere: Set<String> = emptySet()): List<String> {
        val shown = LinkedHashMap<String, MutableSet<String>>()
        for (step in steps) step.visitAll { (method) -> method.filePath?.let { shown.getOrPut(it, ::HashSet) += method.key } }
        for ((path, keys) in shown) {
            ProgressManager.checkCanceled()
            if (saidElsewhere.any { path.endsWith("/$it") }) continue
            readPsiInSmartMode(project) { read(path, keys) }.forEach(::count)
        }
        val named = classes.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key }).map { it.key }
        return listOfNotNull(
            named.takeIf { it.isNotEmpty() }?.let { "${needing(classes.values.sum())} ${classes(it)}, which IntelliJ doesn't know: ${notShown(classes.values.sum())}. Is a library or a language plugin missing, or a build needed?" },
            lombok.takeIf { it > 0 }?.let { "${needing(it)} what Lombok writes, which IntelliJ doesn't see: ${notShown(it)}. Is its Lombok plugin off?" },
            unexplained.takeIf { it > 0 }?.let { "${of(it)}: IntelliJ can't tell what ${if (it == 1) "it runs" else "they run"}, so that isn't shown. ${if (it == 1) "It" else "The first"} is in $firstUnexplained" },
        )
    }

    private fun of(some: Int) = "${number(some)} of ${number(calls)} calls"

    private fun needing(some: Int) = "${of(some)} ${if (some == 1) "needs" else "need"}"

    private fun notShown(some: Int) = "what ${if (some == 1) "it runs" else "they run"} isn't shown"

    private fun number(count: Int) = "%,d".format(Locale.ENGLISH, count)

    private fun classes(names: List<String>) = when (names.size) {
        1 -> "the class ${names[0]}"
        2 -> "the classes ${names[0]} and ${names[1]}"
        else -> "${number(names.size)} classes, such as ${names[0]} and ${names[1]}"
    }

    /** A call: whether its target is known, else [why] not (null when the code doesn't tell), and the method it is in. */
    private class Call(val known: Boolean, val why: String?, val at: String)

    private fun count(call: Call) {
        calls++
        when {
            call.known -> Unit
            call.why == LOMBOK -> lombok++
            call.why != null -> classes.merge(call.why, 1, Int::plus)
            else -> {
                unexplained++
                if (firstUnexplained == null) firstUnexplained = call.at
            }
        }
    }

    /** The calls in the members of a file that have one of [keys], each once: a method can be written inside another one. */
    private fun read(path: String, keys: Set<String>): List<Call> {
        val file = file(path)?.let(PsiManager.getInstance(project)::findFile) as? PsiJavaFile ?: return emptyList()
        val found = LinkedHashMap<PsiElement, String>()
        for (member in PsiTreeUtil.findChildrenOfAnyType(file, PsiMethod::class.java, PsiField::class.java, PsiClassInitializer::class.java)) {
            val node = nodeOf(member)?.takeIf { it.key in keys } ?: continue
            PsiTreeUtil.findChildrenOfAnyType(member, PsiMethodCallExpression::class.java, PsiNewExpression::class.java, PsiMethodReferenceExpression::class.java)
                .forEach { if ((it as? PsiNewExpression)?.isArrayCreation != true) found.putIfAbsent(it, node.display) }
        }
        return found.map { (call, at) -> if (isKnown(call)) Call(true, null, at) else Call(false, Cause().of(call), at) }
    }

    private fun file(path: String): VirtualFile? =
        FilenameIndex.getVirtualFilesByName(path.substringAfterLast('/'), GlobalSearchScope.projectScope(project)).firstOrNull { it.path == path }

    private fun nodeOf(member: PsiMember): MethodNode? =
        if (member is PsiMethod) CallTargets.node(member) else member.containingClass?.let { CallTargets.initializer(member, it) }

    private companion object {
        const val LOMBOK = "\u0000Lombok"

        /** What Lombok writes under a name of its own, and a constructor (`<init>`). */
        val LOMBOKS_OWN = setOf("builder", "toBuilder", "log", "<init>")

        /** A constructor nobody wrote is known, too: there is nothing to show of it. */
        fun isKnown(call: PsiElement): Boolean = when (call) {
            is PsiMethodCallExpression -> call.resolveMethod() != null || isUnwritten(call)
            is PsiNewExpression -> {
                val made = classOf(call)?.resolve() as? PsiClass
                made != null && (call.resolveConstructor() != null || made.constructors.isEmpty() && call.argumentList?.isEmpty != false)
            }
            is PsiMethodReferenceExpression -> call.resolve() != null
            else -> true
        }

        /** `super()` of a class without a constructor. */
        private fun isUnwritten(call: PsiMethodCallExpression): Boolean {
            if (call.methodExpression.referenceName != "super" || !call.argumentList.isEmpty) return false
            return PsiTreeUtil.getParentOfType(call, PsiClass::class.java)?.superClass?.constructors?.isEmpty() == true
        }

        fun classOf(call: PsiNewExpression): PsiJavaCodeReferenceElement? = call.classReference ?: call.anonymousClass?.baseClassReference

        fun withParents(cls: PsiClass): Sequence<PsiClass> = sequenceOf(cls) + InheritanceUtil.getSuperClasses(cls)

        /** The first class above [cls] that IntelliJ doesn't know. */
        fun missingAbove(cls: PsiClass): PsiJavaCodeReferenceElement? =
            withParents(cls).flatMap { type ->
                listOfNotNull((type as? PsiAnonymousClass)?.baseClassReference) + listOfNotNull(type.extendsList, type.implementsList).flatMap { it.referenceElements.asIterable() }
            }.firstOrNull { it.resolve() == null }

        /** Whether Lombok's annotations on [cls] or on its fields write [name]: `getId` for the field `id`, `builder`, `log`, a constructor. */
        fun lombokWrites(cls: PsiClass, name: String): Boolean = withParents(cls).any { type ->
            val annotations = type.annotations.asSequence() + type.fields.asSequence().flatMap { it.annotations.asSequence() }
            (name in LOMBOKS_OWN || type.fields.any { isNamedAfter(it, name) }) && annotations.any(::isLomboks)
        }

        private fun isNamedAfter(field: PsiField, name: String): Boolean {
            val what = Regex("(?:get|is|set|with)(\\p{Lu}.*)").matchEntire(name)?.groupValues?.get(1) ?: name
            return what.equals(field.name, ignoreCase = true) || what.equals(field.name.removePrefix("is"), ignoreCase = true)
        }

        /** By its full name, by its import when the library isn't there, or by `import lombok.*`. */
        private fun isLomboks(annotation: PsiAnnotation): Boolean {
            val written = annotation.nameReferenceElement ?: return false
            (written.resolve() as? PsiClass)?.let { return it.qualifiedName.orEmpty().startsWith("lombok.") }
            if (written.isQualified) return written.qualifiedName.startsWith("lombok.")
            val file = annotation.containingFile as? PsiJavaFile ?: return false // not that of `written`: in a file that isn't open it stands in one of its own
            return JavaMembers.importedNames(file)[written.referenceName]?.startsWith("lombok.")
                ?: file.importList?.importStatements.orEmpty().any { it.isOnDemand && it.qualifiedName.orEmpty().let { from -> from == "lombok" || from.startsWith("lombok.") } }
        }
    }

    /**
     * What a call needs that isn't there: followed from the call to what it is called on, to its variables and their types, and last to what
     * it is handed, until a class or a method is reached that isn't known. Each place is looked at once.
     */
    private class Cause {
        private val seen = HashSet<PsiElement>()

        fun of(element: PsiElement?): String? {
            if (element == null || !seen.add(element)) return null
            return when (element) {
                is PsiMethodCallExpression -> {
                    val method = element.resolveMethod()
                    val called = element.methodExpression
                    (if (method == null) missing(called) else of(method.returnTypeElement) ?: of(called.qualifierExpression)) ?: of(element.argumentList)
                }
                is PsiNewExpression -> of(classOf(element)) ?: made(element) ?: of(element.argumentList)
                is PsiMethodReferenceExpression -> missing(element) ?: of(takenBy(element))
                is PsiReferenceExpression -> when (val target = element.resolve()) {
                    null -> missing(element)
                    is PsiVariable -> of(target.typeElement) ?: from(target)
                    else -> null
                }
                is PsiJavaCodeReferenceElement -> if (element.resolve() == null) nameOf(element) else inside(element)
                else -> inside(element)
            }
        }

        /** What says which method a `this::two` is: the call it is handed to, or the type of the variable. */
        private fun takenBy(reference: PsiMethodReferenceExpression): PsiElement? =
            callAround(reference) ?: (PsiUtil.skipParenthesizedExprUp(reference.parent) as? PsiVariable)?.typeElement

        private fun callAround(handedOver: PsiElement?): PsiElement? = (handedOver?.let { PsiUtil.skipParenthesizedExprUp(it.parent) } as? PsiExpressionList)?.parent

        private fun inside(element: PsiElement): String? = element.children.firstNotNullOfOrNull(::of)

        /** `new Order(1)`: the class is there, but not such a constructor. */
        private fun made(call: PsiNewExpression): String? =
            (classOf(call)?.resolve() as? PsiClass)?.let { if (lombokWrites(it, "<init>")) LOMBOK else missingAbove(it)?.let(::nameOf) }

        /** Where the value of a variable without a written type comes from: `var a = …`, `for (var a : …)`, `all.forEach(a -> …)`. */
        private fun from(variable: PsiVariable): String? {
            if (variable.typeElement?.isInferredType == false) return null
            val around = variable.parent
            return when {
                variable is PsiLocalVariable -> of(variable.initializer)
                around is PsiForeachStatement -> of(around.iteratedValue)
                // The call the lambda is handed to, or one further out: `all.collect(toMap(a -> a.key(), …))`
                else -> generateSequence(callAround(PsiTreeUtil.getParentOfType(variable, PsiLambdaExpression::class.java)), ::callAround)
                    .firstNotNullOfOrNull { call -> of((call as? PsiMethodCallExpression)?.methodExpression?.qualifierExpression) ?: of(call) }
            }
        }

        /** Why [reference], a method, a variable or a class, isn't found where it is looked for. */
        private fun missing(reference: PsiReferenceExpression): String? {
            val name = reference.referenceName?.let { if (it == "super" || it == "this") "<init>" else it } ?: return null
            val on = reference.qualifier
            return when {
                on == null -> staticallyImported(reference, name) ?: classesAround(reference).firstNotNullOfOrNull { lacking(it, name) } ?: staticallyImported(reference, null)
                else -> of(on) ?: typeOf(on)?.let { lacking(it, name) }
            } ?: if (reference is PsiMethodReferenceExpression || reference.parent is PsiMethodCallExpression) null else nameOf(reference)
        }

        private fun typeOf(on: PsiElement): PsiClass? =
            (on as? PsiReferenceExpression)?.resolve() as? PsiClass ?: PsiUtil.resolveClassInType((on as? PsiExpression)?.type)

        private fun classesAround(element: PsiElement): Sequence<PsiClass> = generateSequence(PsiTreeUtil.getParentOfType(element, PsiClass::class.java)) { PsiTreeUtil.getParentOfType(it, PsiClass::class.java) }

        /** [cls] is known, and has no [name], or none that fits: Lombok would write it, a class above it isn't known, or one its parameters name. */
        private fun lacking(cls: PsiClass, name: String): String? = when {
            lombokWrites(cls, name) -> LOMBOK
            else -> missingAbove(cls)?.let(::nameOf) ?: cls.findMethodsByName(name, true).firstNotNullOfOrNull { of(it.parameterList) }
        }

        /** `import static com.acme.Engine.start` of a class that isn't known; without a [name], `import static com.acme.Engine.*`. */
        private fun staticallyImported(reference: PsiElement, name: String?): String? =
            (reference.containingFile as? PsiJavaFile)?.importList?.importStaticStatements.orEmpty()
                .filter { if (name == null) it.isOnDemand else it.referenceName == name }.firstOrNull { it.resolveTargetClass() == null }
                ?.importReference?.let { if (name == null) it.referenceName else (it.qualifier as? PsiJavaCodeReferenceElement)?.referenceName }

        /**
         * The outermost class of [reference] that isn't known, by its simple name; null when it is no class: a package, a variable. A name in capitals
         * only is a class (`JSON`) where it is imported; else it can be a constant (`LOG`).
         */
        private fun nameOf(reference: PsiJavaCodeReferenceElement): String? {
            val on = reference.qualifier as? PsiJavaCodeReferenceElement
            val holder = on?.resolve()
            if (holder is PsiClass && reference.referenceName == "${holder.name}Builder" && lombokWrites(holder, "builder")) return LOMBOK
            if (on != null && holder == null) nameOf(on)?.let { return it }
            val imported by lazy { (reference.containingFile as? PsiJavaFile)?.let(JavaMembers::importedNames).orEmpty() }
            return reference.referenceName?.takeIf { it.first().isUpperCase() && (it.any(Char::isLowerCase) || it in imported) }
        }
    }
}
