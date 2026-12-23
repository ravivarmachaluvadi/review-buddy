package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.JavaRecursiveElementWalkingVisitor
import com.intellij.psi.PsiAnnotation
import com.intellij.psi.PsiAnonymousClass
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassInitializer
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiExpression
import com.intellij.psi.PsiExpressionStatement
import com.intellij.psi.PsiField
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiMember
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiMethodReferenceExpression
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiNewExpression
import com.intellij.psi.PsiReferenceExpression
import com.intellij.psi.PsiTypeParameter
import com.intellij.psi.javadoc.PsiDocComment
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.GlobalSearchScopesCore
import com.intellij.psi.search.searches.ClassInheritorsSearch
import com.intellij.psi.search.searches.MethodReferencesSearch
import com.intellij.psi.search.searches.OverridingMethodsSearch
import com.intellij.psi.search.searches.ReferencesSearch
import com.intellij.psi.util.InheritanceUtil
import com.intellij.psi.util.PsiMethodUtil
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.util.PsiUtil
import io.github.ravivarmachaluvadi.reviewbuddy.psi.JavaMembers

/**
 * A method in a flow, as plain data: results never hold IntelliJ's parsed code, so they can be kept and shown after the
 * read action that produced them has ended.
 *
 * @param key the same key the change map uses, e.g. `shop.OrderService#placeOrder(Order)`
 * @param display what the reviewer sees: `OrderService.placeOrder`, or `new DiscountPolicy` for a constructor
 * @param filePath the file's full path; null outside this project
 * @param line 0-based line of the method's name; null outside this project
 * @param outsideProject a library method called on one of this project's types, e.g. `OrderRepository.save`
 * @param sql an SQL step (phase 4f-2): a statement of a mapper XML file (its [key] is the statement's member key,
 *   `shop.OrderMapper#sql:findOpen`), or a mapper method written with `@Select`, `@Insert`, `@Update` or `@Delete`
 */
data class MethodNode(
    val key: String,
    val display: String,
    val filePath: String?,
    val line: Int?,
    val outsideProject: Boolean = false,
    val trivial: Boolean = false,
    val sql: Boolean = false,
)

/** One way up from a method to an entry point. [methods] starts at the entry point's method and ends at the start. */
data class EntryPath(val entryPoint: EntryPoint, val methods: List<MethodNode>)

/**
 * Everything found walking up from one method.
 *
 * @param entryPaths one path per entry point reached, the shortest one. A path can pass through a field (or an
 *   initializer block) whose initializer makes the call, and a constructor that runs it (phase 4h-1)
 * @param dynamicTops methods at the top of a chain that aren't entry points and that nothing in the production code calls:
 *   something outside the code (reflection, XML wiring, events by name) must call them
 * @param cutAtDepth the walk stopped at the depth limit with callers still above it
 * @param uncreated classes at the top of a chain that nothing in the production code creates, by simple name: a framework
 *   (Spring) may create them, running their constructors and field initializers
 * @param loadedClasses classes whose static fields, `static { }` blocks or enum constants make a call on the chain: it
 *   runs once, when Java first uses the class, not from an entry point
 * @param neverCreated classes at the top of a chain whose private constructor nothing calls: a utility class's way of
 *   saying it is never created
 * @param runOrder for each step on [entryPaths] (by key), what it runs in the order it runs it ([RunOrder], phase 4h-2):
 *   the Flows tab lists the steps under it in that order
 */
data class CallerWalk(
    val start: MethodNode,
    val entryPaths: List<EntryPath>,
    val dynamicTops: List<MethodNode>,
    val cutAtDepth: Boolean,
    val uncreated: List<String> = emptyList(),
    val loadedClasses: List<String> = emptyList(),
    val neverCreated: List<String> = emptyList(),
    val runOrder: Map<String, List<String>> = emptyMap(),
)

/** Why walks up found no entry point, as the Flows tab and "Flow from here" both say it. */
object NoEntryPoint {

    /** Before the reason, where a line stands by itself. */
    const val NOT_REACHED = "Not reached from an entry point"

    fun why(walks: List<CallerWalk>, callerDepth: Int): String {
        val tops = walks.flatMap { it.dynamicTops }.distinctBy { it.key }
        val uncreated = walks.flatMap { it.uncreated }.distinct()
        val loaded = walks.flatMap { it.loadedClasses }.distinct()
        val never = walks.flatMap { it.neverCreated }.distinct()
        val reasons = ArrayList<String>()
        if (tops.isNotEmpty()) reasons += "may be called dynamically (nothing in the code calls ${tops.joinToString(", ") { it.display }})"
        if (uncreated.isNotEmpty()) reasons += "may be created by a framework (nothing in the code creates ${uncreated.joinToString(", ")})"
        if (never.isNotEmpty()) reasons += "not meant to be created (nothing in the code calls the private constructor of ${never.joinToString(", ")})"
        if (loaded.isNotEmpty()) reasons += "runs when ${loaded.joinToString(", ")} ${if (loaded.size == 1) "is" else "are"} first used"
        if (walks.any { it.cutAtDepth }) reasons += "no entry point within $callerDepth calls"
        return reasons.ifEmpty { listOf("may be called dynamically (no entry point found)") }.joinToString("; ")
    }
}

/** A method called from the one above it, with the methods it calls in turn. */
data class CalleeNode(val method: MethodNode, val callees: List<CalleeNode>)

/** How far the walks go: [callerDepth] steps up towards entry points, [calleeDepth] levels down from a changed method. */
data class GraphLimits(val callerDepth: Int = 8, val calleeDepth: Int = 2)

/**
 * Walks the calls around a method, using IntelliJ's indexes (so only in smart mode, inside a read action).
 *
 * Up: who calls it, and who calls those, until an entry point. Callers are found by searching for references to the
 * method and to the project methods it overrides, so a call through an interface counts. Only production code counts;
 * a call inside a lambda or an anonymous class belongs to the method around it.
 *
 * Down: what it calls, in the order it runs it (phase 4h-2). A call through an interface goes to the project's
 * implementations; a library method called on one of the project's types (`repository.save(order)`) is a last step,
 * marked outside the project.
 */
class CallGraphBuilder(private val project: Project, private val limits: GraphLimits = GraphLimits()) {

    private val productionScope = GlobalSearchScopesCore.projectProductionScope(project)

    /** Run orders already worked out, by key: one builder walks every changed method of a branch, over shared steps. */
    private val runOrders = HashMap<String, List<String>>()
    private val runOrder by lazy { RunOrder(project) }

    /**
     * Code a walk up passes through, keyed by its [node]'s key: a method or constructor; a field whose initializer (or an
     * initializer block that) makes the call; or the constructor Java writes for a class that has none.
     */
    private sealed interface Code {
        val node: MethodNode
    }

    private class MethodCode(val method: PsiMethod) : Code {
        override val node = CallTargets.node(method)
    }

    /** An initializer: a field's, or a `{ }` block. [isStatic] ones run when the class loads, the others when it's created. */
    private class InitCode(val cls: PsiClass, val member: PsiMember, override val node: MethodNode, val isStatic: Boolean) : Code

    /** The constructor of a class with none written: `new X()` and a subclass's constructors run it. */
    private class DefaultConstructor(val cls: PsiClass) : Code {
        override val node = CallTargets.defaultConstructor(cls)
    }

    /**
     * Breadth first, so each entry point is reached by its shortest path and each method is visited once (which is
     * also the cycle guard). Entry points end a path; so do methods nothing calls, which a library calls when they
     * override one of its own (phase 6b) and else are "may be called dynamically", constructors of classes nothing creates,
     * and static initializers, which run when their class loads. From an interface's method that carries a mapping the path
     * goes on to the controller that implements it, where the request enters.
     */
    fun callersUp(method: PsiMethod): CallerWalk {
        val start = MethodCode(method)
        val depth = LinkedHashMap<String, Int>().apply { put(start.node.key, 0) }
        val calledBy = HashMap<String, Code>() // caller's key -> the code it calls, one step closer to the start
        val queue = ArrayDeque<Code>(listOf(start))
        val entries = ArrayList<Pair<EntryPoint, Code>>()
        val tops = ArrayList<Code>()
        val uncreated = LinkedHashSet<String>()
        val never = LinkedHashSet<String>()
        val loaded = LinkedHashSet<String>()
        var cut = false

        while (queue.isNotEmpty()) {
            ProgressManager.checkCanceled()
            val current = queue.removeFirst()
            val served = (current as? MethodCode)?.let { EntryPointDetector.servedBy(it.method) }.orEmpty()
            if (served.isNotEmpty()) {
                for ((entryPoint, controller) in served) {
                    val code = MethodCode(controller)
                    calledBy[code.node.key] = current
                    entries += entryPoint to code
                }
                continue
            }
            val entryPoint = (current as? MethodCode)?.let { EntryPointDetector.detect(it.method) }
            if (entryPoint != null) {
                entries += entryPoint to current
                continue
            }
            if (current is InitCode && current.isStatic) {
                loaded += current.cls.name.orEmpty()
                continue
            }
            val callers = callersOf(current)
            val currentDepth = depth.getValue(current.node.key)
            when {
                callers.isEmpty() -> when {
                    isPrivateConstructor(current) -> never += createdClass(current).orEmpty()
                    createdClass(current) != null -> uncreated += createdClass(current)!!
                    else -> {
                        val library = (current as? MethodCode)?.let { EntryPointDetector.calledByLibrary(it.method) }
                        if (library != null) entries += library to current else tops += current
                    }
                }
                currentDepth >= limits.callerDepth -> cut = true
                else -> for (caller in callers) {
                    if (caller.node.key in depth) continue
                    depth[caller.node.key] = currentDepth + 1
                    calledBy[caller.node.key] = current
                    queue += caller
                }
            }
        }

        val chains = entries.map { (entryPoint, top) -> entryPoint to generateSequence(top) { calledBy[it.node.key] }.toList() }
        val paths = chains.map { (entryPoint, codes) -> EntryPath(entryPoint, codes.map { it.node }) }
        val order = LinkedHashMap<String, List<String>>()
        for (code in chains.flatMap { it.second }) {
            ProgressManager.checkCanceled()
            order[code.node.key] = runOrders.getOrPut(code.node.key) { runOrderOf(code) }
        }
        return CallerWalk(start.node, paths, tops.map { it.node }, cut, uncreated.toList(), loaded.toList(), never.toList(), order)
    }

    private fun runOrderOf(code: Code): List<String> = when (code) {
        is MethodCode -> runOrder.of(code.method)
        is InitCode -> runOrder.of(code.member)
        is DefaultConstructor -> runOrder.ofJavaWritten(code.cls)
    }

    private fun isPrivateConstructor(code: Code): Boolean =
        code is MethodCode && code.method.isConstructor && code.method.hasModifierProperty(PsiModifier.PRIVATE)

    /** The class [code] creates when it's a constructor, written or not; null for any other code. */
    private fun createdClass(code: Code): String? = when {
        code is DefaultConstructor -> code.cls.name
        code is MethodCode && code.method.isConstructor -> code.method.containingClass?.name
        else -> null
    }

    /** The methods [method] calls, [GraphLimits.calleeDepth] levels down, each level in the order they run ([RunOrder]). */
    fun calleesDown(method: PsiMethod): List<CalleeNode> = callees(method, level = 1, onPath = setOf(CallTargets.node(method).key))

    /** Production code that runs [code], sorted by file and position. */
    private fun callersOf(code: Code): List<Code> {
        val callers = LinkedHashMap<String, Code>()
        fun add(caller: Code?) {
            if (caller != null && caller.node.key != code.node.key) callers.putIfAbsent(caller.node.key, caller)
        }
        when (code) {
            is MethodCode -> {
                for (target in listOf(code.method) + CallTargets.projectSuperMethods(code.method)) {
                    // findAll, not a for loop: iterating a Query directly uses Query.iterator(), which IntelliJ will remove
                    for (reference in MethodReferencesSearch.search(target, productionScope, true).findAll()) {
                        reference.element.takeIf { isProductionCode(it) && !CallTargets.isAnnotationValue(it) }?.let { add(enclosingCode(it)) }
                    }
                }
                if (code.method.isConstructor && !code.method.hasParameters()) code.method.containingClass?.let(::launcher)?.let(::add)
            }
            // An instance initializer runs in each constructor that doesn't hand over to another with this(…)
            is InitCode -> creators(code.cls).forEach(::add)
            is DefaultConstructor -> {
                for (reference in ReferencesSearch.search(code.cls, productionScope).findAll()) {
                    val element = reference.element
                    if (isProductionCode(element) && createsWith(element)) add(enclosingCode(element))
                }
                // A subclass's constructors run it first, `super()` written or not; an anonymous one is a `new` above
                ClassInheritorsSearch.search(code.cls, productionScope, false).findAll()
                    .filter { it !is PsiAnonymousClass && isProductionCode(it) }
                    .forEach { subclass -> creators(subclass).forEach(::add) }
                launcher(code.cls)?.let(::add)
            }
        }
        return callers.values.sortedWith(compareBy({ it.node.filePath.orEmpty() }, { it.node.line ?: 0 }))
    }

    /**
     * An instance `main` [cls] declares (Java 25, JEP 512): Java creates [cls] with its no-argument constructor and then
     * runs it, so the walk treats that `main` as what creates the class, and its flow shows the creation under it.
     */
    private fun launcher(cls: PsiClass): Code? = CallTargets.instanceMain(cls)?.let(::MethodCode)

    private fun isProductionCode(element: PsiElement): Boolean =
        element.containingFile is PsiJavaFile && PsiTreeUtil.getParentOfType(element, PsiDocComment::class.java) == null && !ProjectCode.isTest(element)

    /** The constructors that create [cls] and run its instance initializers: the written ones, or Java's own. */
    private fun creators(cls: PsiClass): List<Code> {
        val written = cls.constructors
        if (written.isEmpty()) return listOf(DefaultConstructor(cls))
        return written.filterNot(::handsOver).map(::MethodCode)
    }

    /** A constructor that starts with `this(…)`: the one it hands over to runs the initializers. */
    private fun handsOver(constructor: PsiMethod): Boolean {
        val first = constructor.body?.statements?.firstOrNull() as? PsiExpressionStatement ?: return false
        return (first.expression as? PsiMethodCallExpression)?.methodExpression?.text == "this"
    }

    /** A reference to a class that creates one: `new X(…)`, `new X() { … }` or `X::new`. */
    private fun createsWith(reference: PsiElement): Boolean = when (val parent = reference.parent) {
        is PsiNewExpression -> parent.classReference == reference
        is PsiAnonymousClass -> parent.baseClassReference == reference && parent.parent is PsiNewExpression
        is PsiMethodReferenceExpression -> parent.isConstructor && parent.qualifier == reference
        else -> false
    }

    /**
     * The code a reference sits in: its method, or the field or initializer block whose initializer holds it. A lambda
     * is part of the code around it; so is an anonymous or local class. A subclass with no constructor written, which
     * IntelliJ reports as calling its parent's constructor, is its own Java-written constructor.
     */
    private fun enclosingCode(element: PsiElement): Code? {
        var member: PsiMember = PsiTreeUtil.getNonStrictParentOfType<PsiMember>(element, PsiMethod::class.java, PsiField::class.java, PsiClassInitializer::class.java)
            ?: return (element as? PsiClass)?.takeIf { it !is PsiAnonymousClass && !PsiUtil.isLocalClass(it) && it.constructors.isEmpty() }?.let(::DefaultConstructor)
        while (true) {
            val cls = member.containingClass ?: return null
            if (cls !is PsiAnonymousClass && !PsiUtil.isLocalClass(cls)) return code(member, cls)
            member = PsiTreeUtil.getParentOfType<PsiMember>(cls, PsiMethod::class.java, PsiField::class.java, PsiClassInitializer::class.java) ?: return null
        }
    }

    private fun code(member: PsiMember, cls: PsiClass): Code = when (member) {
        is PsiMethod -> MethodCode(member)
        else -> InitCode(cls, member, CallTargets.initializer(member, cls), member.hasModifierProperty(PsiModifier.STATIC))
    }

    private fun callees(method: PsiMethod, level: Int, onPath: Set<String>): List<CalleeNode> {
        val body = method.body ?: return emptyList()
        val found = LinkedHashMap<String, Pair<MethodNode, PsiMethod?>>()
        fun add(node: MethodNode, psi: PsiMethod?) {
            if (node.key !in onPath && node.key !in found) found[node.key] = node to psi
        }

        fun record(target: PsiMethod?, owner: PsiClass?) {
            if (target == null) return
            if (ProjectCode.isSource(target)) {
                if (ProjectCode.isTest(target)) return
                val implementations = if (CallTargets.isAbstract(target)) CallTargets.implementationsOf(target) else emptyList()
                if (implementations.isEmpty()) add(CallTargets.callee(target), target) else implementations.forEach { add(CallTargets.callee(it), it) }
            } else if (owner != null && ProjectCode.isSource(owner) && !CallTargets.isJdk(target)) {
                add(CallTargets.library(target, owner), null)
            }
        }

        // Finds every call (in the order the code reads); they are then put in the order they run, below
        body.accept(object : JavaRecursiveElementWalkingVisitor() {
            override fun visitMethodCallExpression(expression: PsiMethodCallExpression) {
                val target = expression.resolveMethod()
                record(target, target?.let { CallTargets.ownerOf(expression.methodExpression.qualifierExpression, it, expression) })
                super.visitMethodCallExpression(expression)
            }

            override fun visitNewExpression(expression: PsiNewExpression) {
                record(expression.resolveConstructor(), null)
                super.visitNewExpression(expression)
            }

            override fun visitMethodReferenceExpression(expression: PsiMethodReferenceExpression) {
                val target = expression.resolve() as? PsiMethod
                record(target, target?.let { CallTargets.ownerOf(expression.qualifierExpression, it, expression) })
                super.visitMethodReferenceExpression(expression)
            }
        })

        val order = runOrders.getOrPut(CallTargets.node(method).key) { runOrder.of(method) }
        return RunOrder.sort(found.values.toList(), order) { it.first.key }.map { (node, psi) ->
            val below = if (psi != null && level < limits.calleeDepth) callees(psi, level + 1, onPath + node.key) else emptyList()
            CalleeNode(node, below)
        }
    }
}

/**
 * What a call resolves to, shared by the walk down ([CallGraphBuilder.calleesDown]) and "Flow from here"
 * ([CallSequenceBuilder]), so both draw the same methods. Call inside a read action.
 */
internal object CallTargets {

    /**
     * The class a library method is called on, when that tells us something: `repository.save(..)` → OrderRepository.
     * An unqualified call counts only if the method is inherited, so a static-imported library method doesn't.
     */
    fun ownerOf(qualifier: PsiExpression?, target: PsiMethod, call: PsiElement): PsiClass? {
        if (qualifier == null) {
            val caller = PsiTreeUtil.getParentOfType(call, PsiClass::class.java) ?: return null
            val declaring = target.containingClass ?: return null
            return caller.takeIf { it.isInheritor(declaring, true) }
        }
        (qualifier as? PsiReferenceExpression)?.resolve()?.let { if (it is PsiClass) return it }
        return (qualifier.type as? PsiClassType)?.resolve()
    }

    /**
     * A reference that is a value written in an annotation: `@ShopGet("/x")` refers to `ShopGet.value()`, and IntelliJ's
     * usage search reports it, but it sets the attribute a framework reads; it doesn't call it. So it isn't a caller,
     * for the walk up or for the caller count (phase 4h-1, found in `runIde` on the demo). Java allows no calls inside
     * an annotation, so nothing real is lost.
     */
    fun isAnnotationValue(reference: PsiElement): Boolean = PsiTreeUtil.getNonStrictParentOfType(reference, PsiAnnotation::class.java) != null

    /**
     * The instance `main` Java starts [cls] with (Java 25, JEP 512), which first creates [cls]; null when Java runs a
     * static `main`, an inherited one, one in test code, or none. IntelliJ's own rule picks the one Java runs.
     */
    fun instanceMain(cls: PsiClass): PsiMethod? {
        val main = PsiMethodUtil.findMainMethod(cls) ?: return null
        if (main.containingClass != cls || main.hasModifierProperty(PsiModifier.STATIC) || ProjectCode.isTest(main)) return null
        return main
    }

    /**
     * A method the JDK declares (`Enum.ordinal`, `Object.equals`, `Throwable.getMessage`), here inherited by a project
     * type. It isn't the boundary into a framework that "outside this project" is meant to show, so it is left out.
     */
    /** Methods [method] overrides or implements, as far up as they are this project's own (not a library's: every
     * `runnable.run()` in the project would otherwise be a call to each `run()` written in it). */
    fun projectSuperMethods(method: PsiMethod): List<PsiMethod> {
        val found = LinkedHashSet<PsiMethod>()
        val queue = ArrayDeque(method.findSuperMethods().toList())
        while (queue.isNotEmpty()) {
            val superMethod = queue.removeFirst()
            if (ProjectCode.isSource(superMethod) && found.add(superMethod)) queue += superMethod.findSuperMethods()
        }
        return found.toList()
    }

    fun isJdk(method: PsiMethod): Boolean = method.containingClass?.qualifiedName?.startsWith("java.") == true

    fun isAbstract(method: PsiMethod): Boolean =
        method.body == null && (method.hasModifierProperty(PsiModifier.ABSTRACT) || method.containingClass?.isInterface == true)

    /** The project's implementations of an abstract method, by name; test code only when [includeTests]. */
    fun implementationsOf(method: PsiMethod, includeTests: Boolean = false): List<PsiMethod> =
        OverridingMethodsSearch.search(method, GlobalSearchScope.projectScope(method.project), true).findAll()
            .filter { ProjectCode.isSource(it) && (includeTests || !ProjectCode.isTest(it)) && !isAbstract(it) }
            .sortedBy { node(it).display }

    /** A method found walking down, marked when it is a simple call ([TrivialCalls]) the Flows tab and diagrams hide. */
    fun callee(method: PsiMethod): MethodNode = node(method).copy(trivial = TrivialCalls.isTrivial(method))

    /**
     * A library method called on [owner], one of this project's types: the last step, with nowhere to open. A type
     * parameter (`M extends BaseMapper<E>`) isn't a class to name: the step takes the bound that has the method (4j-3).
     */
    fun library(method: PsiMethod, owner: PsiClass): MethodNode = node(method, classFor(owner, method), outsideProject = true).copy(trivial = TrivialCalls.isTrivial(method))

    private fun classFor(owner: PsiClass, method: PsiMethod): PsiClass {
        if (owner !is PsiTypeParameter) return owner
        val declaring = method.containingClass ?: return owner
        val bound = owner.extendsListTypes.mapNotNull { it.resolve() }.firstOrNull { InheritanceUtil.isInheritorOrSelf(it, declaring, true) }
        return bound?.let { classFor(it, method) } ?: declaring
    }

    fun node(method: PsiMethod): MethodNode = node(method, method.containingClass, outsideProject = false)

    /**
     * A field whose initializer makes a call (`OrderService.rules`, keyed as the change map keys fields), or an
     * initializer block (`OrderService initializer`, `OrderService static initializer`; one node per class and kind).
     */
    fun initializer(member: PsiMember, cls: PsiClass): MethodNode {
        val fqn = cls.qualifiedName ?: cls.name.orEmpty()
        val static = member.hasModifierProperty(PsiModifier.STATIC)
        val (key, display) = when (member) {
            is PsiField -> JavaMembers.fieldKey(fqn, member) to "${cls.name}.${member.name}"
            else -> "$fqn#${if (static) "static {}" else "{}"}" to "${cls.name} ${if (static) "static initializer" else "initializer"}"
        }
        val offset = (member as? PsiField)?.nameIdentifier?.textOffset ?: member.textOffset
        return MethodNode(key, display, member.containingFile?.virtualFile?.path, lineOf(member, offset))
    }

    /** The constructor Java writes for a class with none: `new OrderService`, keyed as a written `OrderService()` would be. */
    fun defaultConstructor(cls: PsiClass): MethodNode {
        val fqn = cls.qualifiedName ?: cls.name.orEmpty()
        return MethodNode("$fqn#${cls.name}()", "new ${cls.name}", cls.containingFile?.virtualFile?.path, lineOf(cls, JavaMembers.nameOffset(cls)))
    }

    private fun lineOf(element: PsiElement, offset: Int): Int? =
        element.containingFile?.let { StringUtil.offsetToLineNumber(it.viewProvider.contents, offset) }

    private fun node(method: PsiMethod, owner: PsiClass?, outsideProject: Boolean): MethodNode {
        val className = owner?.name ?: "?"
        val display = if (method.isConstructor) "new $className" else "$className.${method.name}"
        val key = JavaMembers.methodKey(owner?.qualifiedName ?: className, method)
        if (outsideProject) return MethodNode(key, display, null, null, outsideProject = true)
        val file = method.containingFile
        val line = file?.let { StringUtil.offsetToLineNumber(it.viewProvider.contents, JavaMembers.nameOffset(method)) }
        return MethodNode(key, display, file?.virtualFile?.path, line, sql = isQueryMethod(method))
    }

    /** MyBatis's query annotations, by the name written (as the query rule reads them). */
    private val QUERY_ANNOTATIONS = setOf("Select", "Insert", "Update", "Delete")

    /**
     * A mapper interface method that carries its own SQL (`@Select("…")`): a flow shows it as an SQL step, as it shows a
     * statement of a mapper XML file (phase 4f-2).
     */
    fun isQueryMethod(method: PsiMethod): Boolean =
        method.containingClass?.isInterface == true && method.modifierList.annotations.any { it.nameReferenceElement?.referenceName in QUERY_ANNOTATIONS }
}
