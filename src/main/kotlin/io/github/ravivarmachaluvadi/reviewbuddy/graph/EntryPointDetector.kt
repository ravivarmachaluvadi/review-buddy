package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiAnnotation
import com.intellij.psi.PsiAnnotationMemberValue
import com.intellij.psi.PsiArrayInitializerMemberValue
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassObjectAccessExpression
import com.intellij.psi.PsiExpression
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiLiteralExpression
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiModifierListOwner
import com.intellij.psi.PsiType
import com.intellij.psi.util.InheritanceUtil
import com.intellij.psi.util.PsiMethodUtil
import io.github.ravivarmachaluvadi.reviewbuddy.psi.JavaMembers

/**
 * [LIBRARY] is a method only a library calls, through its own interface or parent class (phase 6b). [METHOD] is never found
 * in code: it is a method the reviewer picked for "Flow from here" (phase 5d).
 */
enum class EntryPointKind { HTTP, KAFKA, JMS, RABBITMQ, SCHEDULED, EVENT, EXCEPTION_HANDLER, BEAN, MAIN, LIBRARY, METHOD }

/** Where outside work enters the code. [label] is what the reviewer sees: "POST /api/orders", "Kafka orders", ... */
data class EntryPoint(val kind: EntryPointKind, val label: String)

/**
 * Finds the methods where work enters the code: Spring web mappings (also through a team's own annotation that carries
 * one) and JAX-RS ones, both also when written on the interface a class implements; Kafka, JMS and RabbitMQ listeners,
 * scheduled jobs, event listeners, exception handlers, `@Bean` methods and `main`; and, for a method nothing in the
 * project calls, a library that calls it ([calledByLibrary]).
 * Annotations are matched by full name when they resolve. When they don't (Spring not on the classpath, a folder opened
 * without its build), the simple name is enough unless an import says it's someone else's. Methods in test code are
 * never entry points.
 */
object EntryPointDetector {

    private const val WEB = "org.springframework.web.bind.annotation."
    private const val REQUEST_MAPPING = WEB + "RequestMapping"
    private val httpVerbs = listOf("GetMapping" to "GET", "PostMapping" to "POST", "PutMapping" to "PUT", "DeleteMapping" to "DELETE", "PatchMapping" to "PATCH")
    private const val KAFKA_LISTENER = "org.springframework.kafka.annotation.KafkaListener"
    private const val KAFKA_HANDLER = "org.springframework.kafka.annotation.KafkaHandler"
    private const val JMS_LISTENER = "org.springframework.jms.annotation.JmsListener"
    private const val RABBIT = "org.springframework.amqp.rabbit.annotation."
    private const val SCHEDULED = "org.springframework.scheduling.annotation.Scheduled"
    private val eventListeners = listOf("org.springframework.context.event.EventListener", "org.springframework.transaction.event.TransactionalEventListener")
    private const val EXCEPTION_HANDLER = WEB + "ExceptionHandler"
    private const val BEAN = "org.springframework.context.annotation.Bean"
    private const val ALIAS_FOR = "org.springframework.core.annotation.AliasFor"
    private val controllers = listOf(WEB + "RestController", "org.springframework.stereotype.Controller")

    /** JAX-RS, under its current name and the one it had before 2020. */
    private val jaxRs = listOf("jakarta.ws.rs.", "javax.ws.rs.")
    private val jaxRsVerbs = listOf("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS")

    /** What HTTP allows as a verb. */
    private val verb = Regex("[A-Za-z0-9!#$%&'*+.^_`|~-]{1,40}")

    /** How many annotations deep a team's own annotation is searched for the mapping it carries. */
    private const val MAX_CARRIED = 3

    /** Null when [method] isn't an entry point. Call inside a read action. */
    fun detect(method: PsiMethod): EntryPoint? {
        if (ProjectCode.isTest(method)) return null
        return spring(method) ?: jaxRs(method) ?: kafka(method) ?: jms(method) ?: rabbit(method) ?: scheduled(method) ?: event(method) ?:
            exceptionHandler(method) ?: bean(method) ?: main(method)
    }

    /**
     * For a method nothing in the project calls: the library method it overrides or implements, through which that library
     * must call it. `Reconciler HTTPRouteReconciler.reconcile` for the Kubernetes client (apache/shenyu #9237), and the
     * same for a servlet `Filter`, a Quartz `Job` or Spring's `Validator`. Null when it has no code to run, and for what
     * Java itself declares: `Runnable.run`, `Comparable.compareTo` and `Object.toString` say nothing about where work
     * enters. Call inside a read action.
     */
    fun calledByLibrary(method: PsiMethod): EntryPoint? {
        if (method.body == null || ProjectCode.isTest(method)) return null
        // The deepest: `toString()` written down in a library's interface too is still every object's
        val declared = method.findDeepestSuperMethods().firstOrNull { !ProjectCode.isSource(it) && !CallTargets.isJdk(it) }
        val library = declared?.containingClass?.name ?: return null
        return EntryPoint(EntryPointKind.LIBRARY, "$library ${CallTargets.node(method).display}")
    }

    /**
     * The controllers a request reaches through [method], when it is an interface's (or an abstract) method that carries
     * the mapping: each of its implementations that is an entry point, with that entry point. Empty for any other method.
     */
    fun servedBy(method: PsiMethod): List<Pair<EntryPoint, PsiMethod>> {
        if (!CallTargets.isAbstract(method) || (mapping(method) ?: jaxRsMapping(method)) == null) return emptyList()
        return CallTargets.implementationsOf(method).mapNotNull { implementation -> (spring(implementation) ?: jaxRs(implementation))?.let { it to implementation } }
    }

    /** A request mapping: its HTTP method(s) ("GET", "GET, POST", "ANY") and its paths as written (none: ""). */
    private class Mapping(val verbs: String, val paths: List<String>)

    /** A Spring mapping on [method], or on the method it overrides when its class is a controller (Spring's own rule). */
    private fun spring(method: PsiMethod): EntryPoint? {
        val mapping = mapping(method)
            ?: overridden(method).firstNotNullOfOrNull(::mapping)?.takeIf { !CallTargets.isAbstract(method) && method.containingClass?.let(::isController) == true }
            ?: return null
        return http(mapping, method.containingClass, ::mapping)
    }

    /**
     * A JAX-RS mapping on [method], else on the method it overrides (JAX-RS's own rule). A method with no body is a
     * client's, whose requests go out, or is implemented by the class they come in to ([servedBy]).
     */
    private fun jaxRs(method: PsiMethod): EntryPoint? {
        if (CallTargets.isAbstract(method)) return null
        val mapping = jaxRsMapping(method) ?: overridden(method).firstNotNullOfOrNull(::jaxRsMapping) ?: return null
        return http(mapping, method.containingClass, ::jaxRsMapping)
    }

    /** [mapping] below the paths of [cls]: those [read] finds on it, else on the nearest class or interface above it. */
    private fun http(mapping: Mapping, cls: PsiClass?, read: (PsiModifierListOwner) -> Mapping?): EntryPoint {
        val classPaths = cls?.let { withParents(it).firstNotNullOfOrNull(read) }?.paths.orEmpty()
        val paths = classPaths.ifEmpty { listOf("") }.flatMap { prefix -> mapping.paths.ifEmpty { listOf("") }.map { joinPath(prefix, it) } }
        return EntryPoint(EntryPointKind.HTTP, "${mapping.verbs} ${paths.distinct().joinToString(", ")}")
    }

    /** The methods [method] overrides or implements, the nearest first; a parent class's before an interface's. */
    private fun overridden(method: PsiMethod): Sequence<PsiMethod> =
        nearestFirst(method) { it.findSuperMethods().sortedBy { above -> above.containingClass?.isInterface == true } }.drop(1)

    /** [cls], then the classes and interfaces above it, the nearest first. */
    private fun withParents(cls: PsiClass): Sequence<PsiClass> = nearestFirst(cls) { it.supers.sortedBy(PsiClass::isInterface) }

    private fun <T : Any> nearestFirst(start: T, above: (T) -> List<T>): Sequence<T> = sequence {
        val seen = hashSetOf(start)
        val queue = ArrayDeque(listOf(start))
        while (queue.isNotEmpty()) {
            val next = queue.removeFirst()
            yield(next)
            queue += above(next).filter(seen::add)
        }
    }

    /** `@Controller` or `@RestController` on [cls] or above it, or carried by an annotation there: Spring maps requests to no other class. */
    private fun isController(cls: PsiClass): Boolean =
        withParents(cls).any { type -> type.modifierList?.annotations.orEmpty().any { carriesController(it, depth = 0) } }

    private fun carriesController(annotation: PsiAnnotation, depth: Int): Boolean {
        if (controllers.any { isAnnotation(annotation, it) }) return true
        if (depth == MAX_CARRIED) return false
        val type = annotation.nameReferenceElement?.resolve() as? PsiClass ?: return false
        return type.modifierList?.annotations.orEmpty().any { carriesController(it, depth + 1) }
    }

    /**
     * JAX-RS: a verb (`@GET`, or a team's own annotation that carries `@HttpMethod`) and a `@Path`, each optional. A method
     * with only a `@Path` answers any verb: it returns the object that handles the rest of the request.
     */
    private fun jaxRsMapping(owner: PsiModifierListOwner): Mapping? {
        val annotations = owner.modifierList?.annotations.orEmpty()
        val verbs = annotations.mapNotNull(::jaxRsVerb)
        val path = annotations.firstOrNull { isJaxRs(it, "Path") }
        if (verbs.isEmpty() && path == null) return null
        return Mapping(verbs.joinToString(", ").ifEmpty { "ANY" }, path?.let { strings(it, "value") }.orEmpty())
    }

    private fun jaxRsVerb(annotation: PsiAnnotation): String? {
        jaxRsVerbs.firstOrNull { isJaxRs(annotation, it) }?.let { return it }
        val type = annotation.nameReferenceElement?.resolve() as? PsiClass ?: return null
        return type.modifierList?.annotations?.firstOrNull { isJaxRs(it, "HttpMethod") }?.let { strings(it, "value").firstOrNull() }?.takeIf(verb::matches)
    }

    private fun isJaxRs(annotation: PsiAnnotation, name: String): Boolean = jaxRs.any { isAnnotation(annotation, it + name) }

    /** Spring's own mapping annotations on [owner] first, then a team's own annotation that carries one. */
    private fun mapping(owner: PsiModifierListOwner): Mapping? {
        val annotations = owner.modifierList?.annotations.orEmpty()
        annotations.firstNotNullOfOrNull(::springMapping)?.let { return it }
        return annotations.firstNotNullOfOrNull { carried(it, depth = 1, seen = HashSet()) }
    }

    /** `@GetMapping` and its siblings, or `@RequestMapping` (no `method`: any, "ANY"). */
    private fun springMapping(annotation: PsiAnnotation): Mapping? {
        for ((name, verb) in httpVerbs) if (isAnnotation(annotation, WEB + name)) return Mapping(verb, strings(annotation, "value", "path"))
        if (!isAnnotation(annotation, REQUEST_MAPPING)) return null
        val verbs = annotation.findDeclaredAttributeValue("method")?.let(::values).orEmpty().map { it.text.substringAfterLast('.') }
        return Mapping(verbs.joinToString(", ").ifEmpty { "ANY" }, strings(annotation, "value", "path"))
    }

    /**
     * The mapping [annotation]'s type carries (`@ShopGet` written with `@GetMapping` on it), up to [MAX_CARRIED] deep.
     * The path is the nearest one written: [annotation]'s own `value` or `path` only when that attribute is an
     * `@AliasFor` of the mapping's path (Spring ignores one that isn't), else what the carried annotation says.
     */
    private fun carried(annotation: PsiAnnotation, depth: Int, seen: MutableSet<String>): Mapping? {
        val type = annotation.nameReferenceElement?.resolve() as? PsiClass ?: return null
        val name = type.qualifiedName ?: return null
        if (!type.isAnnotationType || name.startsWith("java.") || !seen.add(name)) return null
        for (meta in type.modifierList?.annotations.orEmpty()) {
            val inner = springMapping(meta) ?: if (depth < MAX_CARRIED) carried(meta, depth + 1, seen) else null
            if (inner != null) return aliasedPaths(annotation, type).takeIf { it.isNotEmpty() }?.let { Mapping(inner.verbs, it) } ?: inner
        }
        return null
    }

    /** [annotation]'s `value` or `path`, when its type declares that attribute as an `@AliasFor` of a mapping's path. */
    private fun aliasedPaths(annotation: PsiAnnotation, type: PsiClass): List<String> {
        for (attribute in listOf("value", "path")) {
            if (annotation.findDeclaredAttributeValue(attribute) == null) continue
            val declared = type.findMethodsByName(attribute, false).firstOrNull() ?: continue
            val alias = declared.modifierList.annotations.firstOrNull { isAnnotation(it, ALIAS_FOR) } ?: continue
            val target = (strings(alias, "attribute") + strings(alias, "value")).firstOrNull { it.isNotEmpty() } ?: attribute
            if (target in setOf("value", "path")) return strings(annotation, attribute)
        }
        return emptyList()
    }

    private fun joinPath(prefix: String, path: String): String =
        "/" + listOf(prefix, path).map { it.trim().trim('/') }.filter(String::isNotEmpty).joinToString("/")

    /** `@KafkaListener` on the method, or `@KafkaHandler` on a method of a class that carries `@KafkaListener`. */
    private fun kafka(method: PsiMethod): EntryPoint? {
        val listener = annotation(method, KAFKA_LISTENER)
            ?: method.containingClass?.takeIf { annotation(method, KAFKA_HANDLER) != null }?.let { annotation(it, KAFKA_LISTENER) }
            ?: return null
        val topics = strings(listener, "topics").ifEmpty { strings(listener, "topicPattern") }
        return EntryPoint(EntryPointKind.KAFKA, "Kafka ${topics.joinToString(", ").ifEmpty { "listener" }}")
    }

    private fun jms(method: PsiMethod): EntryPoint? {
        val listener = annotation(method, JMS_LISTENER) ?: return null
        return EntryPoint(EntryPointKind.JMS, "JMS ${strings(listener, "destination").firstOrNull() ?: "listener"}")
    }

    /** `@RabbitListener` on the method (one or more), or `@RabbitHandler` on a method of a class that carries it. */
    private fun rabbit(method: PsiMethod): EntryPoint? {
        val listeners = rabbitListeners(method).ifEmpty {
            method.containingClass?.takeIf { annotation(method, RABBIT + "RabbitHandler") != null }?.let(::rabbitListeners).orEmpty()
        }
        if (listeners.isEmpty()) return null
        return EntryPoint(EntryPointKind.RABBITMQ, "RabbitMQ ${listeners.flatMap(::queues).distinct().joinToString(", ").ifEmpty { "listener" }}")
    }

    private fun rabbitListeners(owner: PsiModifierListOwner): List<PsiAnnotation> {
        val annotations = owner.modifierList?.annotations.orEmpty()
        return annotations.filter { isAnnotation(it, RABBIT + "RabbitListener") } +
            annotations.filter { isAnnotation(it, RABBIT + "RabbitListeners") }.flatMap { nested(it, "value") }
    }

    /** The queues a listener reads: by name, or declared by it; one with no name of its own is said by its exchange. */
    private fun queues(listener: PsiAnnotation): List<String> {
        val bound = nested(listener, "bindings").mapNotNull { binding ->
            nested(binding, "value").firstNotNullOfOrNull(::nameOf) ?: nested(binding, "exchange").firstNotNullOfOrNull(::nameOf)?.let { "exchange $it" }
        }
        return strings(listener, "queues") + nested(listener, "queuesToDeclare").mapNotNull(::nameOf) + bound
    }

    /** `@Queue("orders")` or `@Queue(name = "orders")`; null when it has no name. */
    private fun nameOf(annotation: PsiAnnotation): String? = strings(annotation, "value", "name").firstOrNull { it.isNotEmpty() }

    /** The annotations written as [annotation]'s [attribute]. */
    private fun nested(annotation: PsiAnnotation, attribute: String): List<PsiAnnotation> =
        annotation.findDeclaredAttributeValue(attribute)?.let(::values).orEmpty().filterIsInstance<PsiAnnotation>()

    private fun scheduled(method: PsiMethod): EntryPoint? {
        val scheduled = annotation(method, SCHEDULED) ?: return null
        val cron = strings(scheduled, "cron").firstOrNull()
        val rate = strings(scheduled, "fixedRate", "fixedRateString").firstOrNull()
        val delay = strings(scheduled, "fixedDelay", "fixedDelayString").firstOrNull()
        val label = when {
            cron != null -> "Scheduled cron $cron"
            rate != null -> "Scheduled every $rate ms"
            delay != null -> "Scheduled $delay ms after each run"
            else -> "Scheduled"
        }
        return EntryPoint(EntryPointKind.SCHEDULED, label)
    }

    /** The event type comes from the annotation's classes, else from the method's first parameter. */
    private fun event(method: PsiMethod): EntryPoint? {
        val listener = eventListeners.firstNotNullOfOrNull { annotation(method, it) } ?: return null
        val declared = classNames(listener.findDeclaredAttributeValue("classes") ?: listener.findDeclaredAttributeValue("value"))
        val types = declared.ifEmpty { method.parameterList.parameters.take(1).map { it.type.presentableText } }
        return EntryPoint(EntryPointKind.EVENT, "Event ${types.joinToString(", ").ifEmpty { "listener" }}")
    }

    /**
     * Spring calls an `@ExceptionHandler` when handling a request fails with one of its exceptions: the annotation's
     * classes, else the method's exception parameter (Spring's own rule).
     */
    private fun exceptionHandler(method: PsiMethod): EntryPoint? {
        val handler = annotation(method, EXCEPTION_HANDLER) ?: return null
        val declared = classNames(handler.findDeclaredAttributeValue("value"))
        val types = declared.ifEmpty { method.parameterList.parameters.map { it.type }.filter(::isThrowable).take(1).map { it.presentableText } }
        return EntryPoint(EntryPointKind.EXCEPTION_HANDLER, "Exception handler ${types.joinToString(", ").ifEmpty { "any exception" }}")
    }

    /** A Throwable, or when the type doesn't resolve, a name that reads like one. */
    private fun isThrowable(type: PsiType): Boolean {
        if (InheritanceUtil.isInheritor(type, "java.lang.Throwable")) return true
        val name = type.presentableText
        return name.endsWith("Exception") || name.endsWith("Error") || name == "Throwable"
    }

    /** Spring calls a `@Bean` method once, when the application starts, to make the bean it returns. */
    private fun bean(method: PsiMethod): EntryPoint? {
        val bean = annotation(method, BEAN) ?: return null
        val names = strings(bean, "name", "value").ifEmpty { listOf(method.name) }
        return EntryPoint(EntryPointKind.BEAN, "Bean ${names.joinToString(", ")}")
    }

    /**
     * The `main` Java runs for the class, by IntelliJ's own rule: `public static void main(String[])` always, and from
     * Java 25 (JEP 512) also an instance or no-argument `main` in a class Java can create. When a class has both,
     * Java runs `main(String[])`, so only that one counts.
     */
    private fun main(method: PsiMethod): EntryPoint? {
        if (method.name != "main") return null
        val cls = method.containingClass ?: return null
        if (PsiMethodUtil.findMainMethod(cls) != method) return null
        return EntryPoint(EntryPointKind.MAIN, "main ${cls.name.orEmpty()}")
    }

    private fun annotation(owner: PsiModifierListOwner, fqn: String): PsiAnnotation? =
        owner.modifierList?.annotations?.firstOrNull { isAnnotation(it, fqn) }

    private fun isAnnotation(annotation: PsiAnnotation, fqn: String): Boolean {
        val ref = annotation.nameReferenceElement ?: return false
        val simpleName = fqn.substringAfterLast('.')
        if (ref.referenceName != simpleName) return false
        (ref.resolve() as? PsiClass)?.let { return it.qualifiedName == fqn }
        // Doesn't resolve: trust what's written. A full name must be this one; a simple name, unless imported from elsewhere
        if (ref.qualifier != null) return ref.text.filterNot(Char::isWhitespace) == fqn
        val imported = (annotation.containingFile as? PsiJavaFile)?.let(JavaMembers::importedNames)?.get(simpleName)
        return imported == null || imported == fqn
    }

    /** `OrderPlaced.class` or `{A.class, B.class}` as simple names. */
    private fun classNames(value: PsiAnnotationMemberValue?): List<String> =
        value?.let(::values).orEmpty().map { (it as? PsiClassObjectAccessExpression)?.operand?.type?.presentableText ?: it.text.removeSuffix(".class") }

    /** The values of the first of [names] the annotation sets, e.g. both paths of `@GetMapping({"/a", "/b"})`. */
    private fun strings(annotation: PsiAnnotation, vararg names: String): List<String> {
        for (name in names) {
            val value = annotation.findDeclaredAttributeValue(name) ?: continue
            return values(value).map(::text)
        }
        return emptyList()
    }

    private fun values(value: PsiAnnotationMemberValue): List<PsiAnnotationMemberValue> =
        if (value is PsiArrayInitializerMemberValue) value.initializers.toList() else listOf(value)

    /** A constant's value (`ORDERS + "/{id}"` → `/orders/{id}`), else the code as written. */
    private fun text(value: PsiAnnotationMemberValue): String {
        val constant = (value as? PsiExpression)?.let { JavaPsiFacade.getInstance(it.project).constantEvaluationHelper.computeConstantExpression(it) }
        return when {
            constant != null -> constant.toString()
            value is PsiLiteralExpression -> value.value?.toString() ?: value.text
            else -> value.text
        }
    }
}
