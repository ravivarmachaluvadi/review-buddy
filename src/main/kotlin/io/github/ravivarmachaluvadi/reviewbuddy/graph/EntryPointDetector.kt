package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiAnnotation
import com.intellij.psi.PsiAnnotationMemberValue
import com.intellij.psi.PsiAnnotationMethod
import com.intellij.psi.PsiArrayInitializerMemberValue
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassObjectAccessExpression
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiJavaCodeReferenceElement
import com.intellij.psi.PsiExpression
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiLiteralExpression
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiModifierListOwner
import com.intellij.psi.PsiType
import com.intellij.psi.PsiTypes
import com.intellij.psi.util.InheritanceUtil
import com.intellij.psi.util.PsiMethodUtil
import io.github.ravivarmachaluvadi.reviewbuddy.psi.JavaMembers

/**
 * What brings the work in, in the order the "Entry points" tab lists the groups (phase 7h). [LIBRARY] is a method only a library
 * calls, through its own interface or parent class (phase 6b). [METHOD] is never found in code: it is a method the reviewer
 * picked for "Flow from here" (phase 5d).
 *
 * @param one one of them in a sentence, [many] several
 */
enum class EntryPointKind(val one: String, val many: String = one + "s") {
    HTTP("HTTP endpoint"),
    GRAPHQL("GraphQL operation"),
    GRPC("gRPC method"),
    WEBSOCKET("WebSocket or RSocket handler"),
    AI_TOOL("AI tool"),
    KAFKA("Kafka listener"),
    RABBITMQ("RabbitMQ listener"),
    ROCKETMQ("RocketMQ listener"),
    JMS("JMS listener"),
    SQS("SQS listener"),
    PULSAR("Pulsar listener"),
    STREAM("Spring Cloud Stream consumer"),
    SCHEDULED("scheduled job"),
    QUARTZ("Quartz job"),
    BATCH("Spring Batch job or step", "Spring Batch jobs and steps"),
    EVENT("event listener"),
    STARTUP("start-up method"),
    MAIN("main method"),
    EXCEPTION_HANDLER("exception handler"),
    BEAN("bean"),
    ASPECT("aspect"),
    LIBRARY("method a library calls", "methods a library calls"),
    METHOD("method"),
}

/**
 * Where outside work enters the code. [label] is what the reviewer sees: "POST /api/orders", "Kafka orders", ...
 *
 * @param alsoCalled the project's own code may well call the method too (a `@PostConstruct` method, a `Lifecycle.start`): a walk
 *   up notes this entry point and still goes on to the callers, so no way from a request is lost (phase 7h)
 * @param inherited of a method that several classes run, each at an address of its own: which ones; null for any other (phase 7o)
 */
data class EntryPoint(val kind: EntryPointKind, val label: String, val alsoCalled: Boolean = false, val inherited: Inherited? = null) {

    /** With every address, where [label] says "and 2 more". */
    val whole: String get() = inherited?.label(Int.MAX_VALUE) ?: label

    /** What comes in to an object that is one of [classes] (null: any): no request to `/orders` reaches what only a UserController runs. */
    internal fun on(classes: Receivers.Self?): EntryPoint = if (inherited == null || classes == null) this else on(inherited, classes.names)

    /** What comes in by this or by [other], the same method's on other objects. */
    internal fun and(other: EntryPoint): EntryPoint = if (inherited == null || other.inherited == null) this else on(inherited, inherited.on + other.inherited.on)

    private fun on(all: Inherited, names: Set<String>): EntryPoint {
        val some = all.copy(on = names.intersect(all.addresses.keys).ifEmpty { all.addresses.keys })
        return copy(label = some.label(), inherited = some)
    }

    /**
     * The [addresses] at which a method answers in each class that runs it, by the class's name ([Receivers.nameOf]); [on]: the classes meant.
     *
     * @param what stands before them: "GET", "Kafka"
     */
    data class Inherited(val what: String, val addresses: Map<String, List<String>>, val on: Set<String> = addresses.keys) {
        fun label(most: Int = if (addresses.size == 1) Int.MAX_VALUE else MOST): String {
            val all = addresses.filterKeys(on::contains).values.flatten().distinct()
            return "$what ${all.take(most).joinToString(", ")}" + if (all.size > most) " and ${all.size - most} more" else ""
        }
    }

    private companion object {
        /** So many addresses of different classes a title names. */
        const val MOST = 3
    }
}

/**
 * Finds the methods where work enters the code: Spring web mappings (also through a team's own annotation that carries
 * one) and JAX-RS ones, both also when written on the interface a class implements; Kafka, JMS and RabbitMQ listeners,
 * scheduled jobs, event listeners, exception handlers, `@Bean` methods and `main`; since phase 7h also GraphQL, gRPC, WebSocket
 * and RSocket messages, SQS, Pulsar, Spring Cloud Stream, Quartz, Spring Batch, start-up code, servlets, and listeners that
 * implement their library's interface ([interfaces]); since phase 8b tools an AI calls, RocketMQ, XXL-Job, operations of Spring's actuator,
 * Guava's events and aspects, and all of Spring's also when a team's own annotation carries them ([way]); and, for a method nothing in the project calls, a library that calls it
 * ([calledByLibrary]).
 * Annotations are matched by full name when they resolve. When they don't (Spring not on the classpath, a folder opened
 * without its build), the simple name is enough unless an import says it's someone else's; for names as common as `@Tool` or `@Before` an
 * import has to say so ([isSurely]). Methods in test code are
 * never entry points.
 */
object EntryPointDetector {

    private const val WEB = "org.springframework.web.bind.annotation."
    private const val REQUEST_MAPPING = WEB + "RequestMapping"
    private val httpVerbs = listOf("GetMapping" to "GET", "PostMapping" to "POST", "PutMapping" to "PUT", "DeleteMapping" to "DELETE", "PatchMapping" to "PATCH")
    internal const val KAFKA_LISTENER = "org.springframework.kafka.annotation.KafkaListener"
    internal const val KAFKA_HANDLER = "org.springframework.kafka.annotation.KafkaHandler"
    internal const val JMS_LISTENER = "org.springframework.jms.annotation.JmsListener"
    internal const val RABBIT = "org.springframework.amqp.rabbit.annotation."
    private const val SCHEDULED = "org.springframework.scheduling.annotation.Scheduled"
    private const val TRANSACTIONAL_LISTENER = "org.springframework.transaction.event.TransactionalEventListener"

    /** Spring Modulith's: after the commit, in another thread, and in a transaction of its own. */
    private val moduleListeners = listOf("org.springframework.modulith.events.ApplicationModuleListener", "org.springframework.modulith.ApplicationModuleListener")
    private val eventListeners = listOf("org.springframework.context.event.EventListener", TRANSACTIONAL_LISTENER) + moduleListeners
    private const val EXCEPTION_HANDLER = WEB + "ExceptionHandler"
    private const val BEAN = "org.springframework.context.annotation.Bean"
    private const val ALIAS_FOR = "org.springframework.core.annotation.AliasFor"
    private val controllers = listOf(WEB + "RestController", "org.springframework.stereotype.Controller")

    /** JAX-RS, under its current name and the one it had before 2020. */
    private val jaxRs = listOf("jakarta.ws.rs.", "javax.ws.rs.")
    private val jaxRsVerbs = listOf("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS")

    private const val GRAPHQL = "org.springframework.graphql.data.method.annotation."
    private val graphQlRoots = listOf("QueryMapping" to "query", "MutationMapping" to "mutation", "SubscriptionMapping" to "subscription")
    private const val SCHEMA_MAPPING = GRAPHQL + "SchemaMapping"
    private const val MESSAGE_MAPPING = "org.springframework.messaging.handler.annotation.MessageMapping"
    private const val SUBSCRIBE_MAPPING = "org.springframework.messaging.simp.annotation.SubscribeMapping"

    /** Java's own WebSocket annotations, under both names. */
    private val webSocket = listOf("jakarta.websocket.", "javax.websocket.")
    private val webSocketEvents = listOf("OnOpen" to "open", "OnMessage" to "message", "OnClose" to "close", "OnError" to "error")
    private val sqsListeners = listOf(
        "io.awspring.cloud.sqs.annotation.SqsListener",
        "io.awspring.cloud.messaging.listener.annotation.SqsListener",
        "org.springframework.cloud.aws.messaging.listener.annotation.SqsListener",
    )
    private val pulsarListeners = listOf("org.springframework.pulsar.annotation.PulsarListener", "org.springframework.pulsar.reactive.config.annotation.ReactivePulsarListener")
    private const val STREAM_LISTENER = "org.springframework.cloud.stream.annotation.StreamListener"
    private const val STREAM_BRIDGE = "org.springframework.cloud.stream.function.StreamBridge"
    private val postConstructs = listOf("jakarta.annotation.PostConstruct", "javax.annotation.PostConstruct")
    private val servlets = listOf("jakarta.servlet.", "javax.servlet.")
    private val servletVerbs = listOf("doGet", "doPost", "doPut", "doDelete", "doPatch", "doHead", "doOptions").associateWith { it.removePrefix("do").uppercase() } + ("service" to "ANY")

    /**
     * What an AI may call, with the word for it: Spring AI's and LangChain4j's tools, and what a server of the Model Context Protocol offers
     * (Spring AI's own annotations for that, and those they came from).
     */
    private val aiTools: List<Pair<String, String>> = listOf("org.springframework.ai.tool.annotation.Tool", "dev.langchain4j.agent.tool.Tool").map { it to "AI tool" } +
        listOf("org.springframework.ai.mcp.annotation.", "org.springaicommunity.mcp.annotation.").flatMap { mcp ->
            listOf(mcp + "McpTool" to "AI tool", mcp + "McpResource" to "AI resource", mcp + "McpPrompt" to "AI prompt")
        }

    private const val ACTUATOR = "org.springframework.boot.actuate.endpoint."
    private val actuatorVerbs = listOf("ReadOperation" to "GET", "WriteOperation" to "POST", "DeleteOperation" to "DELETE")
    private const val SELECTOR = ACTUATOR + "annotation.Selector"

    /** Over the web. A `@JmxEndpoint` isn't one, and a `@ControllerEndpoint` has mappings of its own. */
    private val actuatorEndpoints = listOf(ACTUATOR + "annotation.Endpoint", ACTUATOR + "web.annotation.WebEndpoint")
    private const val ACTUATOR_EXTENSION = ACTUATOR + "web.annotation.EndpointWebExtension"

    private const val GUAVA_SUBSCRIBE = "com.google.common.eventbus.Subscribe"
    private const val XXL_JOB = "com.xxl.job.core.handler.annotation.XxlJob"
    private const val XXL_HANDLER = "com.xxl.job.core.handler.IJobHandler"

    /** Each type of RocketMQ's starters that gets messages, with its method; the second one also answers. The last is the client's of version 5. */
    private val rocketMq = listOf(
        "org.apache.rocketmq.spring.core.RocketMQListener" to "onMessage",
        "org.apache.rocketmq.spring.core.RocketMQReplyListener" to "onMessage",
        "org.apache.rocketmq.client.core.RocketMQListener" to "consume",
    )
    private val rocketMqTopics = listOf("org.apache.rocketmq.spring.annotation.RocketMQMessageListener", "org.apache.rocketmq.client.annotation.RocketMQMessageListener")

    private const val ASPECTJ = "org.aspectj.lang.annotation."
    private val advices = listOf("Around" to "Around", "Before" to "Before", "After" to "After", "AfterReturning" to "After returning from", "AfterThrowing" to "After a failure in")

    /** The class protoc writes for a service, `EventServiceGrpc.EventServiceImplBase`. Often not there before the first build. */
    private const val GRPC_BASE = "ImplBase"

    /** A library's interface or parent class [type], and its [method] with [parameters] parameters that the library calls. */
    private class CalledThrough(val type: String, val method: String, val parameters: Int, val kind: EntryPointKind, val label: (String, PsiMethod) -> String)

    /** Phase 7h. [CalledThrough.label] gets the name of the class the method is written in. */
    private val interfaces: List<CalledThrough> = run {
        val quartz = { cls: String, _: PsiMethod -> "Quartz job $cls" }
        val startUp = { cls: String, method: PsiMethod -> "At start-up $cls.${method.name}" }
        val message = { cls: String, _: PsiMethod -> "WebSocket message ($cls)" }
        val event = { _: String, method: PsiMethod -> "Event ${method.parameterList.parameters.first().type.presentableText}" }
        fun batch(what: String) = { cls: String, _: PsiMethod -> "Batch $what $cls" }
        fun listener(what: String) = { cls: String, _: PsiMethod -> "$what listener ($cls)" }
        val socket = "org.springframework.web.socket."
        // Spring Batch 6 moved its types into packages below these
        val steps = listOf("org.springframework.batch.core.step.tasklet.")
        val items = listOf("org.springframework.batch.item.", "org.springframework.batch.infrastructure.item.")
        listOf(
            CalledThrough("org.quartz.Job", "execute", 1, EntryPointKind.QUARTZ, quartz),
            CalledThrough("org.quartz.InterruptableJob", "execute", 1, EntryPointKind.QUARTZ, quartz),
            CalledThrough("org.quartz.StatefulJob", "execute", 1, EntryPointKind.QUARTZ, quartz),
            CalledThrough("org.springframework.scheduling.quartz.QuartzJobBean", "executeInternal", 1, EntryPointKind.QUARTZ, quartz),
            // With a parameter until version 2.3
            CalledThrough(XXL_HANDLER, "execute", 0, EntryPointKind.SCHEDULED) { cls, _ -> "XXL-Job $cls" },
            CalledThrough(XXL_HANDLER, "execute", 1, EntryPointKind.SCHEDULED) { cls, _ -> "XXL-Job $cls" },
            CalledThrough("org.springframework.boot.CommandLineRunner", "run", 1, EntryPointKind.STARTUP, startUp),
            CalledThrough("org.springframework.boot.ApplicationRunner", "run", 1, EntryPointKind.STARTUP, startUp),
            CalledThrough("org.springframework.beans.factory.InitializingBean", "afterPropertiesSet", 0, EntryPointKind.STARTUP, startUp),
            CalledThrough("org.springframework.beans.factory.SmartInitializingSingleton", "afterSingletonsInstantiated", 0, EntryPointKind.STARTUP, startUp),
            CalledThrough("org.springframework.context.Lifecycle", "start", 0, EntryPointKind.STARTUP, startUp),
            CalledThrough("org.springframework.context.SmartLifecycle", "start", 0, EntryPointKind.STARTUP, startUp),
            CalledThrough(socket + "WebSocketHandler", "handleMessage", 2, EntryPointKind.WEBSOCKET, message),
            CalledThrough(socket + "handler.AbstractWebSocketHandler", "handleTextMessage", 2, EntryPointKind.WEBSOCKET, message),
            CalledThrough(socket + "handler.AbstractWebSocketHandler", "handleBinaryMessage", 2, EntryPointKind.WEBSOCKET, message),
            CalledThrough(socket + "handler.TextWebSocketHandler", "handleTextMessage", 2, EntryPointKind.WEBSOCKET, message),
            CalledThrough(socket + "handler.BinaryWebSocketHandler", "handleBinaryMessage", 2, EntryPointKind.WEBSOCKET, message),
            CalledThrough("org.springframework.web.reactive.socket.WebSocketHandler", "handle", 1, EntryPointKind.WEBSOCKET, message),
            CalledThrough("org.springframework.context.ApplicationListener", "onApplicationEvent", 1, EntryPointKind.EVENT, event),
            CalledThrough("org.springframework.context.event.GenericApplicationListener", "onApplicationEvent", 1, EntryPointKind.EVENT, event),
            CalledThrough("org.springframework.context.event.SmartApplicationListener", "onApplicationEvent", 1, EntryPointKind.EVENT, event),
            CalledThrough("org.springframework.amqp.core.MessageListener", "onMessage", 1, EntryPointKind.RABBITMQ, listener("RabbitMQ")),
            CalledThrough("org.springframework.amqp.rabbit.listener.api.ChannelAwareMessageListener", "onMessage", 2, EntryPointKind.RABBITMQ, listener("RabbitMQ")),
            CalledThrough("org.springframework.kafka.listener.MessageListener", "onMessage", 1, EntryPointKind.KAFKA, listener("Kafka")),
            CalledThrough("org.springframework.jms.listener.SessionAwareMessageListener", "onMessage", 2, EntryPointKind.JMS, listener("JMS")),
        ) + listOf("", "Batch").flatMap { batch ->
            // They get the acknowledgment, the consumer, or both besides (phase 7m)
            listOf("Acknowledging" to 2, "ConsumerAware" to 2, "AcknowledgingConsumerAware" to 3).map { (more, parameters) ->
                CalledThrough("org.springframework.kafka.listener.$batch${more}MessageListener", "onMessage", parameters, EntryPointKind.KAFKA, listener("Kafka"))
            }
        } + CalledThrough("org.springframework.kafka.listener.BatchMessageListener", "onMessage", 1, EntryPointKind.KAFKA, listener("Kafka")) + listOf("jakarta.", "javax.").flatMap { java ->
            listOf(
                CalledThrough(java + "jms.MessageListener", "onMessage", 1, EntryPointKind.JMS, listener("JMS")),
                CalledThrough(java + "servlet.ServletContextListener", "contextInitialized", 1, EntryPointKind.STARTUP, startUp),
            )
        } + steps.flatMap { pkg ->
            listOf("Tasklet", "StoppableTasklet").map { CalledThrough(pkg + it, "execute", 2, EntryPointKind.BATCH, batch("tasklet")) }
        } + items.flatMap { pkg ->
            listOf("ItemReader", "ItemStreamReader").map { CalledThrough(pkg + it, "read", 0, EntryPointKind.BATCH, batch("reader")) } +
                CalledThrough(pkg + "ItemProcessor", "process", 1, EntryPointKind.BATCH, batch("processor")) +
                listOf("ItemWriter", "ItemStreamWriter").map { CalledThrough(pkg + it, "write", 1, EntryPointKind.BATCH, batch("writer")) }
        }
    }
    private val interfacesByMethod = interfaces.groupBy { it.method }
    private val runners = listOf("org.springframework.boot.CommandLineRunner", "org.springframework.boot.ApplicationRunner")
    private val batchJobs = listOf("org.springframework.batch.core.Job", "org.springframework.batch.core.job.Job")
    private val functions = listOf("java.util.function.Consumer", "java.util.function.Function")

    /** The simple names of the annotations that make a method hear events ([eventListener]). */
    internal val eventAnnotations: Set<String> = eventListeners.map(::simple).toSet()

    /**
     * The annotations a company may write on one of its own that comes in a library ([carried]): in the libraries only these are looked for.
     * On an annotation of the project itself every known one is found.
     */
    internal val carriedAnnotations: Set<String> = (httpVerbs.map { it.first } + "RequestMapping" + "HttpMethod").toSet() + eventAnnotations + graphQlRoots.map { it.first } +
        (listOf(KAFKA_LISTENER, KAFKA_HANDLER, JMS_LISTENER, RABBIT + "RabbitListener", RABBIT + "RabbitListeners", RABBIT + "RabbitHandler", SCHEDULED,
            SCHEMA_MAPPING, GRAPHQL + "BatchMapping", MESSAGE_MAPPING, SUBSCRIBE_MAPPING, STREAM_LISTENER) + sqsListeners + pulsarListeners).map(::simple)

    /** The simple name of every annotation [detect] knows, for finding the files that use one through the index (phase 7h). */
    internal val annotations: Set<String> = carriedAnnotations + jaxRsVerbs + "Path" + controllers.map(::simple) + webSocketEvents.map { it.first } + actuatorVerbs.map { it.first } +
        advices.map { it.first } + (listOf(EXCEPTION_HANDLER, BEAN, GUAVA_SUBSCRIBE, XXL_JOB) + postConstructs + aiTools.map { it.first }).map(::simple)

    /** The same for the types above a class, with their full names. gRPC's are named after the service: [isGrpcBase]. */
    internal val types: Set<String> = interfaces.map { it.type }.toSet() + servlets.map { it + "http.HttpServlet" } + rocketMq.map { it.first }

    internal fun isGrpcBase(name: String): Boolean = name.length > GRPC_BASE.length && name.endsWith(GRPC_BASE)

    private fun simple(fqn: String) = fqn.substringAfterLast('.')

    /** What HTTP allows as a verb. */
    private val verb = Regex("[A-Za-z0-9!#$%&'*+.^_`|~-]{1,40}")

    /** How many annotations deep a team's own annotation is searched for the mapping it carries. */
    private const val MAX_CARRIED = 3

    /** What these libraries' own annotations carry is their business: to Spring a `@KafkaListener` is a `@MessageMapping` too. */
    private val libraries = listOf("org.springframework.", "io.awspring.", "org.springaicommunity.", "java.", "javax.", "jakarta.")

    /** Null when [method] isn't an entry point. Call inside a read action. */
    fun detect(method: PsiMethod): EntryPoint? {
        if (ProjectCode.isTest(method)) return null
        return spring(method) ?: jaxRs(method) ?: kafka(method) ?: jms(method) ?: rabbit(method) ?: scheduled(method) ?: event(method) ?:
            graphQl(method) ?: grpc(method) ?: message(method) ?: webSocket(method) ?: sqs(method) ?: pulsar(method) ?: stream(method) ?:
            aiTool(method) ?: actuator(method) ?: xxlJob(method) ?: rocketMq(method) ?: guava(method) ?:
            servlet(method) ?: byInterface(method) ?: postConstruct(method) ?: exceptionHandler(method) ?: bean(method) ?: aspect(method) ?: main(method)
    }

    /**
     * For a method nothing in the project calls: the library method it overrides or implements, through which that library
     * must call it. `Reconciler HTTPRouteReconciler.reconcile` for the Kubernetes client (apache/shenyu #9237), and the
     * same for a servlet `Filter` or Spring's `Validator`. Null when it has no code to run, and for what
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
     * the mapping: each of its implementations that is an entry point, with that entry point. So for an event it is to hear (phase 8a).
     * Empty for any other method.
     */
    fun servedBy(method: PsiMethod): List<Pair<EntryPoint, PsiMethod>> {
        if (!CallTargets.isAbstract(method)) return emptyList()
        val entry: (PsiMethod) -> EntryPoint? = when {
            (mapping(method) ?: jaxRsMapping(method)) != null -> { it -> spring(it) ?: jaxRs(it) }
            eventListener(method) != null -> ::event
            else -> return emptyList()
        }
        return CallTargets.implementationsOf(method).filterNot(CallTargets::isAbstract).mapNotNull { implementation -> entry(implementation)?.let { it to implementation } }
    }

    /** A request mapping: its HTTP method(s) ("GET", "GET, POST", "ANY") and its paths as written (none: ""). */
    private class Mapping(val verbs: String, val paths: List<String>)

    /**
     * A Spring mapping on [method], or on the method it overrides when its class is a controller (Spring's own rule). A client's method
     * (`@FeignClient`) carries one too, for the request it sends: none comes in there. Of another method without a body it can't be told,
     * so the walk up notes it and goes on to who calls it.
     */
    private fun spring(method: PsiMethod): EntryPoint? {
        val bodiless = CallTargets.isAbstract(method)
        val mapping = mapping(method)
            ?: overridden(method).firstNotNullOfOrNull(::mapping)?.takeIf { !bodiless && method.containingClass?.let(::isController) == true }
            ?: return null
        if (bodiless && isClients(method)) return null
        return http(mapping, method, ::isController, ::mapping).copy(alsoCalled = bodiless)
    }

    /** Whether [method] sends the request its mapping describes: its interface is a client's, or one below it is (phase 7k). */
    private fun isClients(method: PsiMethod): Boolean = ClientChains.isRemote(method) || method.containingClass?.let { cls ->
        CallTargets.inheritorsOf(cls).any { it.isInterface && ClientChains.isRemote(it) }
    } == true

    /**
     * A JAX-RS mapping on [method], else on the method it overrides (JAX-RS's own rule). A method with no body is a
     * client's, whose requests go out, or is implemented by the class they come in to ([servedBy]).
     */
    private fun jaxRs(method: PsiMethod): EntryPoint? {
        if (CallTargets.isAbstract(method)) return null
        val mapping = jaxRsMapping(method) ?: overridden(method).firstNotNullOfOrNull(::jaxRsMapping) ?: return null
        return http(mapping, method, { cls -> above(cls, ::jaxRsMapping) != null }, ::jaxRsMapping, handedOut = "…")
    }

    /**
     * [mapping] below the paths of each class that runs [method] and [serves] requests: those [read] finds on it, else on the nearest class or
     * interface above it. With no such class in the project, below those of the class it is written in. [handedOut] begins the address where no
     * class has one: JAX-RS asks a class without `@Path` only when a method of another one hands it out (`@Path("token") Object token()`).
     */
    private fun http(mapping: Mapping, method: PsiMethod, serves: (PsiClass) -> Boolean, read: (PsiModifierListOwner) -> Mapping?, handedOut: String = ""): EntryPoint {
        fun paths(cls: PsiClass?): List<String> {
            val above = cls?.let { above(it, read) }
            val start = if (above == null) handedOut else ""
            return above?.paths.orEmpty().ifEmpty { listOf("") }.flatMap { prefix -> mapping.paths.ifEmpty { listOf("") }.map { start + joinPath(prefix, it) } }.distinct()
        }
        return entered(EntryPointKind.HTTP, mapping.verbs, method) { cls -> if (serves(cls)) paths(cls) else null }
            ?: EntryPoint(EntryPointKind.HTTP, "${mapping.verbs} ${paths(method.containingClass).joinToString(", ")}")
    }

    /**
     * What comes in to [method] at the [addresses] of each class that runs it (null: nothing comes in to that one). The address stands on the
     * class, and a method written in a parent class is run by the ones below it: `BaseController.get` answers `/users/{id}` in a
     * UserController (phase 7o). Null when nothing comes in to any.
     */
    private fun entered(kind: EntryPointKind, what: String, method: PsiMethod, alsoCalled: Boolean = false, addresses: (PsiClass) -> List<String>?): EntryPoint? {
        val found = Receivers.running(method).mapNotNull { cls -> addresses(cls)?.let { cls to it } }.ifEmpty { return null }
            .sortedWith(compareBy({ (cls, _) -> cls != method.containingClass }, { (_, at) -> at.joinToString() }, { (cls, _) -> Receivers.nameOf(cls) }))
        val inherited = EntryPoint.Inherited(what, found.associate { (cls, at) -> Receivers.nameOf(cls) to at })
        return EntryPoint(kind, inherited.label(), alsoCalled, inherited.takeIf { found.size > 1 })
    }

    /** What [read] finds on [cls], else on the nearest class or interface above it. */
    private fun <T : Any> above(cls: PsiClass, read: (PsiClass) -> T?): T? = withParents(cls).firstNotNullOfOrNull(read)

    /** The methods [method] overrides or implements, the nearest first; a parent class's before an interface's. */
    internal fun overridden(method: PsiMethod): Sequence<PsiMethod> =
        nearestFirst(method) { it.findSuperMethods().sortedBy { above -> above.containingClass?.isInterface == true } }.drop(1)

    /** [cls], then the classes and interfaces above it, the nearest first. */
    internal fun withParents(cls: PsiClass): Sequence<PsiClass> = nearestFirst(cls) { it.supers.sortedBy(PsiClass::isInterface) }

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
     * with only a `@Path` answers any verb: it returns the object that handles the rest of the request, so one that returns nothing
     * answers none (phase 7o).
     */
    private fun jaxRsMapping(owner: PsiModifierListOwner): Mapping? {
        val annotations = owner.modifierList?.annotations.orEmpty()
        val verbs = annotations.mapNotNull(::jaxRsVerb)
        val path = annotations.firstOrNull { isJaxRs(it, "Path") }
        if (verbs.isEmpty() && (path == null || (owner as? PsiMethod)?.returnType == PsiTypes.voidType())) return null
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
        // The path is the nearest one written: an annotation's own only when it is an `@AliasFor` of the mapping's (Spring ignores one that isn't)
        val way = annotations.firstNotNullOfOrNull { one -> carried(one) { springMapping(it) != null }.ifEmpty { null } } ?: return null
        val inner = springMapping(way.last()) ?: return null
        return way.dropLast(1).firstNotNullOfOrNull { aliasedPaths(it).ifEmpty { null } }?.let { Mapping(inner.verbs, it) } ?: inner
    }

    /** `@GetMapping` and its siblings, or `@RequestMapping` (no `method`: any, "ANY"). */
    private fun springMapping(annotation: PsiAnnotation): Mapping? {
        for ((name, verb) in httpVerbs) if (isAnnotation(annotation, WEB + name)) return Mapping(verb, strings(annotation, "value", "path"))
        if (!isAnnotation(annotation, REQUEST_MAPPING)) return null
        val verbs = annotation.findDeclaredAttributeValue("method")?.let(::values).orEmpty().map { it.text.substringAfterLast('.') }
        return Mapping(verbs.joinToString(", ").ifEmpty { "ANY" }, strings(annotation, "value", "path"))
    }

    /**
     * [annotation] itself when it is [wanted], or else the way to one that its type carries (`@ShopGet` written with `@GetMapping` on it), up
     * to [MAX_CARRIED] deep: [annotation] first, the wanted one last. Empty when there is none. What stands on one of the [libraries]' isn't looked at.
     */
    internal fun carried(annotation: PsiAnnotation, wanted: (PsiAnnotation) -> Boolean): List<PsiAnnotation> {
        fun way(from: PsiAnnotation, depth: Int): List<PsiAnnotation>? {
            if (wanted(from)) return listOf(from)
            if (depth > MAX_CARRIED) return null
            val type = typeOf(from) ?: return null
            if (!type.isAnnotationType || type.qualifiedName?.let { name -> libraries.any(name::startsWith) } != false) return null
            return type.modifierList?.annotations.orEmpty().firstNotNullOfOrNull { way(it, depth + 1) }?.let { listOf(from) + it }
        }
        return way(annotation, 1).orEmpty()
    }

    /**
     * The annotation on [owner] that is one of [wanted]; or the way to one through an annotation of the team's own that carries it
     * ([carried]), the wanted one last. Null without one.
     *
     * @param isSure for a common name: the code itself has to say whose it is
     */
    internal fun way(owner: PsiModifierListOwner, vararg wanted: String, isSure: Boolean = false): List<PsiAnnotation>? =
        owner.modifierList?.annotations.orEmpty().firstNotNullOfOrNull { way(it, *wanted, isSure = isSure) }

    internal fun way(annotation: PsiAnnotation, vararg wanted: String, isSure: Boolean = false): List<PsiAnnotation>? =
        carried(annotation) { one -> wanted.any { if (isSure) isSurely(one, it) else isAnnotation(one, it) } }.ifEmpty { null }

    /** What the last annotation of [way] is told with [attributes], which are names for the same ([said]). */
    private fun told(way: List<PsiAnnotation>, vararg attributes: String): List<String> = said(way, *attributes)?.let(::values).orEmpty().map(::text)

    /** The annotations the last one of [way] is told with [attribute]. */
    internal fun nested(way: List<PsiAnnotation>, attribute: String): List<PsiAnnotation> = said(way, attribute)?.let(::values).orEmpty().filterIsInstance<PsiAnnotation>()

    private fun typeOf(annotation: PsiAnnotation): PsiClass? = annotation.nameReferenceElement?.resolve() as? PsiClass

    /**
     * What the last annotation of [way] is told with one of [attributes], by itself or by one before it that hands it on with `@AliasFor`
     * ([carried]); the outermost has the last word, as in Spring. Null when nobody says it.
     */
    internal fun said(way: List<PsiAnnotation>, vararg attributes: String): PsiAnnotationMemberValue? {
        var found = way.lastOrNull()?.let { last -> attributes.firstNotNullOfOrNull(last::findDeclaredAttributeValue) }
        var names = attributes.toSet()
        for ((outer, inner) in way.zipWithNext().asReversed()) {
            val handedOn = typeOf(outer)?.methods.orEmpty().filter { declared ->
                val alias = declared.modifierList.annotations.firstOrNull { isAnnotation(it, ALIAS_FOR) } ?: return@filter false
                // One for another annotation beside it says nothing here
                val on = (alias.findDeclaredAttributeValue("annotation") as? PsiClassObjectAccessExpression)?.operand?.innermostComponentReferenceElement?.referenceName
                if (on != null && !isOrCarries(inner, on)) return@filter false
                ((strings(alias, "attribute") + strings(alias, "value")).firstOrNull(String::isNotEmpty) ?: declared.name) in names
            }
            if (handedOn.isEmpty()) break
            names = handedOn.map { it.name }.toSet()
            (names.firstNotNullOfOrNull(outer::findDeclaredAttributeValue) ?: handedOn.firstNotNullOfOrNull { (it as? PsiAnnotationMethod)?.defaultValue })?.let { found = it }
        }
        return found
    }

    /** Whether [annotation] is one named [name], or its type carries one: `@TransactionalEventListener` is an `@EventListener`. A type that isn't there could. */
    private fun isOrCarries(annotation: PsiAnnotation, name: String, depth: Int = 1): Boolean {
        if (annotation.nameReferenceElement?.referenceName == name) return true
        val type = typeOf(annotation) ?: return true
        return depth <= MAX_CARRIED && type.modifierList?.annotations.orEmpty().any { isOrCarries(it, name, depth + 1) }
    }

    /** [annotation]'s `value` or `path`, when its type declares that attribute as an `@AliasFor` of a mapping's path. */
    private fun aliasedPaths(annotation: PsiAnnotation): List<String> {
        val type = typeOf(annotation) ?: return emptyList()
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
        fun topics(listener: List<PsiAnnotation>) = told(listener, "topics").ifEmpty { told(listener, "topicPattern") }.ifEmpty { listOf("listener") }
        way(method, KAFKA_LISTENER)?.let { return EntryPoint(EntryPointKind.KAFKA, "Kafka ${topics(it).joinToString(", ")}") }
        if (way(method, KAFKA_HANDLER) == null) return null
        return entered(EntryPointKind.KAFKA, "Kafka", method) { cls -> above(cls) { way(it, KAFKA_LISTENER) }?.let(::topics) }
    }

    private fun jms(method: PsiMethod): EntryPoint? {
        val listener = way(method, JMS_LISTENER) ?: return null
        return EntryPoint(EntryPointKind.JMS, "JMS ${told(listener, "destination").firstOrNull() ?: "listener"}")
    }

    /** `@RabbitListener` on the method (one or more), or `@RabbitHandler` on a method of a class that carries it. */
    private fun rabbit(method: PsiMethod): EntryPoint? {
        fun queues(listeners: List<List<PsiAnnotation>>) = listeners.flatMap(::queues).distinct().ifEmpty { listOf("listener") }
        rabbitListeners(method).ifEmpty { null }?.let { return EntryPoint(EntryPointKind.RABBITMQ, "RabbitMQ ${queues(it).joinToString(", ")}") }
        if (way(method, RABBIT + "RabbitHandler") == null) return null
        return entered(EntryPointKind.RABBITMQ, "RabbitMQ", method) { cls -> above(cls) { rabbitListeners(it).ifEmpty { null } }?.let(::queues) }
    }

    private fun rabbitListeners(owner: PsiModifierListOwner): List<List<PsiAnnotation>> = owner.modifierList?.annotations.orEmpty().flatMap { one ->
        way(one, RABBIT + "RabbitListener")?.let { listOf(it) } ?: way(one, RABBIT + "RabbitListeners")?.let { nested(it, "value").map(::listOf) }.orEmpty()
    }

    /** The queues a listener reads: by name, or declared by it; one with no name of its own is said by its exchange. */
    private fun queues(listener: List<PsiAnnotation>): List<String> {
        val bound = nested(listener, "bindings").mapNotNull { binding ->
            nested(binding, "value").firstNotNullOfOrNull(::nameOf) ?: nested(binding, "exchange").firstNotNullOfOrNull(::nameOf)?.let { "exchange $it" }
        }
        return told(listener, "queues") + nested(listener, "queuesToDeclare").mapNotNull(::nameOf) + bound
    }

    /** `@Queue("orders")` or `@Queue(name = "orders")`; null when it has no name. */
    private fun nameOf(annotation: PsiAnnotation): String? = strings(annotation, "value", "name").firstOrNull { it.isNotEmpty() }

    /** The annotations written as [annotation]'s [attribute]. */
    internal fun nested(annotation: PsiAnnotation, attribute: String): List<PsiAnnotation> =
        annotation.findDeclaredAttributeValue(attribute)?.let(::values).orEmpty().filterIsInstance<PsiAnnotation>()

    private val timeUnits = mapOf("NANOSECONDS" to "ns", "MICROSECONDS" to "µs", "MILLISECONDS" to "ms", "SECONDS" to "s", "MINUTES" to "min", "HOURS" to "h", "DAYS" to "days")

    private fun scheduled(method: PsiMethod): EntryPoint? {
        val scheduled = way(method, SCHEDULED) ?: return null
        val cron = told(scheduled, "cron").firstOrNull()
        val rate = time(scheduled, "fixedRate")
        val delay = time(scheduled, "fixedDelay")
        val label = when {
            cron != null -> "Scheduled cron $cron"
            rate != null -> "Scheduled every $rate"
            delay != null -> "Scheduled $delay after each run"
            else -> "Scheduled"
        }
        return EntryPoint(EntryPointKind.SCHEDULED, label)
    }

    /**
     * "5 s": the number in [scheduled]'s [attribute], with its `timeUnit`, else milliseconds. A text (`fixedRateString`) can have a unit of its own
     * ("PT5S", "1h"), and what a setting like `${poll.rate}` says isn't known: then no unit is made up (phase 7q).
     */
    private fun time(scheduled: List<PsiAnnotation>, attribute: String): String? {
        val unit = said(scheduled, "timeUnit")?.text?.substringAfterLast('.')?.let { timeUnits[it] ?: it }
        told(scheduled, attribute).firstOrNull()?.let { return "$it ${unit ?: "ms"}" }
        val text = told(scheduled, attribute + "String").firstOrNull() ?: return null
        return when {
            text.toLongOrNull() != null -> "$text ${unit ?: "ms"}"
            unit != null && "\${" in text -> "$text $unit"
            else -> text
        }
    }

    /**
     * What makes [method] hear Spring's events (phase 8a): the annotation, after those that carry it ([carried]). Spring finds it on the
     * method this one overrides too. Null when there is none.
     */
    internal fun eventListener(method: PsiMethod): List<PsiAnnotation>? = (sequenceOf(method) + overridden(method)).firstNotNullOfOrNull { one ->
        one.modifierList.annotations.firstNotNullOfOrNull { annotation -> carried(annotation) { inner -> eventListeners.any { isAnnotation(inner, it) } }.ifEmpty { null } }
    }

    internal fun isModuleListener(annotation: PsiAnnotation): Boolean = moduleListeners.any { isAnnotation(annotation, it) }

    /** It hears an event only when the transaction around it is through, or nearly so. */
    internal fun isTransactional(annotation: PsiAnnotation): Boolean = isAnnotation(annotation, TRANSACTIONAL_LISTENER) || isModuleListener(annotation)

    /** The event type comes from the annotation's classes, else from the method's first parameter. */
    private fun event(method: PsiMethod): EntryPoint? {
        val declared = classNames(said(eventListener(method) ?: return null, "classes", "value"))
        val types = declared.ifEmpty { method.parameterList.parameters.take(1).map { it.type.presentableText } }
        return EntryPoint(EntryPointKind.EVENT, "Event ${types.joinToString(", ").ifEmpty { "listener" }}")
    }

    /**
     * Spring calls an `@ExceptionHandler` when handling a request fails with one of its exceptions: the annotation's
     * classes, else the method's exception parameter (Spring's own rule).
     */
    private fun exceptionHandler(method: PsiMethod): EntryPoint? {
        val handler = way(method, EXCEPTION_HANDLER) ?: return null
        val declared = classNames(said(handler, "value", "exception"))
        val types = declared.ifEmpty { method.parameterList.parameters.map { it.type }.filter(::isThrowable).take(1).map { it.presentableText } }
        return EntryPoint(EntryPointKind.EXCEPTION_HANDLER, "Exception handler ${types.joinToString(", ").ifEmpty { "any exception" }}")
    }

    /** A Throwable, or when the type doesn't resolve, a name that reads like one. */
    private fun isThrowable(type: PsiType): Boolean {
        if (InheritanceUtil.isInheritor(type, "java.lang.Throwable")) return true
        val name = type.presentableText
        return name.endsWith("Exception") || name.endsWith("Error") || name == "Throwable"
    }

    /**
     * Spring calls a `@Bean` method once, when the application starts, to make the bean it returns. For three types of bean that
     * is where work comes in (phase 7h): a runner's code runs at start-up, a Spring Batch job is started by name, and Spring Cloud
     * Stream, where it is on the classpath, feeds messages to a `Consumer` or `Function`.
     */
    private fun bean(method: PsiMethod): EntryPoint? {
        val bean = way(method, BEAN) ?: return null
        val names = told(bean, "name", "value").ifEmpty { listOf(method.name) }.joinToString(", ")
        val returned = method.returnTypeElement?.innermostComponentReferenceElement?.let(::typeNames).orEmpty()
        return when {
            runners.any(returned::contains) -> EntryPoint(EntryPointKind.STARTUP, "At start-up ${method.containingClass?.name}.${method.name}")
            batchJobs.any(returned::contains) -> EntryPoint(EntryPointKind.BATCH, "Batch job $names")
            functions.any(returned::contains) && JavaPsiFacade.getInstance(method.project).findClass(STREAM_BRIDGE, method.resolveScope) != null ->
                EntryPoint(EntryPointKind.STREAM, "Stream $names")
            else -> EntryPoint(EntryPointKind.BEAN, "Bean $names")
        }
    }

    /** `@QueryMapping` and its siblings; a `@SchemaMapping`'s type is its own, else its class's. The method's name is the default. */
    private fun graphQl(method: PsiMethod): EntryPoint? {
        fun named(way: List<PsiAnnotation>, vararg attributes: String) = told(way, *attributes).firstOrNull { it.isNotEmpty() }
        for ((name, operation) in graphQlRoots) {
            val mapping = way(method, GRAPHQL + name) ?: continue
            return EntryPoint(EntryPointKind.GRAPHQL, "GraphQL $operation ${named(mapping, "value", "name") ?: method.name}")
        }
        val field = way(method, SCHEMA_MAPPING) ?: way(method, GRAPHQL + "BatchMapping") ?: return null
        val name = named(field, "value", "field") ?: method.name
        named(field, "typeName")?.let { return EntryPoint(EntryPointKind.GRAPHQL, "GraphQL $it.$name") }
        return entered(EntryPointKind.GRAPHQL, "GraphQL", method) { cls -> above(cls) { way(it, SCHEMA_MAPPING) }?.let { named(it, "typeName") }?.let { listOf("$it.$name") } }
            ?: EntryPoint(EntryPointKind.GRAPHQL, "GraphQL field $name")
    }

    /** A method of the class protoc wrote for a service, overridden: the last parameter takes the answer. */
    private fun grpc(method: PsiMethod): EntryPoint? {
        val answers = method.parameterList.parameters.lastOrNull()?.type as? PsiClassType ?: return null
        if (answers.className != "StreamObserver" || !method.hasModifierProperty(PsiModifier.PUBLIC)) return null
        val base = withParents(method.containingClass ?: return null).firstNotNullOfOrNull { cls -> cls.extendsListTypes.firstOrNull { isGrpcBase(it.className) } } ?: return null
        if (method.modifierList.findAnnotation("java.lang.Override") == null && method.findSuperMethods().isEmpty()) return null
        return EntryPoint(EntryPointKind.GRPC, "gRPC ${base.className.removeSuffix(GRPC_BASE)}.${method.name}", alsoCalled = true)
    }

    /** Spring's `@MessageMapping` (STOMP over WebSocket, and RSocket) and `@SubscribeMapping`, below their class's `@MessageMapping`. */
    private fun message(method: PsiMethod): EntryPoint? {
        val mapping = way(method, MESSAGE_MAPPING)
        val own = mapping ?: way(method, SUBSCRIBE_MAPPING) ?: return null
        fun names(cls: PsiClass?): List<String> = cls?.let { above(it) { type -> way(type, MESSAGE_MAPPING) } }?.let { told(it, "value") }.orEmpty().ifEmpty { listOf("") }
            .flatMap { prefix -> told(own, "value").ifEmpty { listOf("") }.map { joinMessage(prefix, it) } }.filter(String::isNotEmpty).distinct().ifEmpty { listOf(method.name) }
        val what = if (mapping != null) "Message" else "Subscribe"
        return entered(EntryPointKind.WEBSOCKET, what, method, addresses = ::names) ?: EntryPoint(EntryPointKind.WEBSOCKET, "$what ${names(method.containingClass).joinToString(", ")}")
    }

    /** STOMP's destinations are paths; RSocket's routes have dots. */
    private fun joinMessage(prefix: String, name: String): String = when {
        prefix.isEmpty() || name.isEmpty() -> prefix + name
        '/' in prefix || '/' in name -> "${prefix.trimEnd('/')}/${name.trimStart('/')}"
        else -> "$prefix.$name"
    }

    /** `@OnMessage` and its siblings, with the path of the class's `@ServerEndpoint`; a client's class has none. */
    private fun webSocket(method: PsiMethod): EntryPoint? {
        val what = webSocketEvents.firstOrNull { (name, _) -> webSocket.any { annotation(method, it + name) != null } }?.second ?: return null
        val cls = method.containingClass ?: return null
        return entered(EntryPointKind.WEBSOCKET, "WebSocket $what", method) { type ->
            webSocket.firstNotNullOfOrNull { annotation(type, it + "server.ServerEndpoint") }?.let { strings(it, "value").take(1) }?.ifEmpty { null }
        }
            ?: EntryPoint(EntryPointKind.WEBSOCKET, "WebSocket $what (${cls.name})")
    }

    private fun sqs(method: PsiMethod): EntryPoint? {
        val listener = way(method, *sqsListeners.toTypedArray()) ?: return null
        return EntryPoint(EntryPointKind.SQS, "SQS ${told(listener, "value", "queueNames").joinToString(", ").ifEmpty { "listener" }}")
    }

    private fun pulsar(method: PsiMethod): EntryPoint? {
        val listener = way(method, *pulsarListeners.toTypedArray()) ?: return null
        return EntryPoint(EntryPointKind.PULSAR, "Pulsar ${told(listener, "topics").ifEmpty { told(listener, "topicPattern") }.joinToString(", ").ifEmpty { "listener" }}")
    }

    private fun stream(method: PsiMethod): EntryPoint? {
        val listener = way(method, STREAM_LISTENER) ?: return null
        return EntryPoint(EntryPointKind.STREAM, "Stream ${told(listener, "value", "target").joinToString(", ").ifEmpty { "listener" }}")
    }

    /** What a language model may decide to call. The project's own code can call it as well, as any method. */
    private fun aiTool(method: PsiMethod): EntryPoint? = aiTools.firstNotNullOfOrNull { (annotation, what) ->
        way(method, annotation, isSure = true)?.let { EntryPoint(EntryPointKind.AI_TOOL, "$what ${told(it, "name").firstOrNull(String::isNotEmpty) ?: method.name}", alsoCalled = true) }
    }

    /** An operation of an endpoint of Spring Boot's actuator, at the address it has unless the configuration moves them all. */
    private fun actuator(method: PsiMethod): EntryPoint? {
        val verb = actuatorVerbs.firstOrNull { (name, _) -> way(method, ACTUATOR + "annotation." + name, isSure = true) != null }?.second ?: return null
        val parts = method.parameterList.parameters.mapNotNull { parameter ->
            annotation(parameter, SELECTOR)?.let { if (it.findDeclaredAttributeValue("match")?.text?.endsWith("ALL_REMAINING") == true) "/{*${parameter.name}}" else "/{${parameter.name}}" }
        }.joinToString("")
        fun id(cls: PsiClass): String? = above(cls) { way(it, *actuatorEndpoints.toTypedArray(), isSure = true) }?.let { told(it, "id").firstOrNull() }
        return entered(EntryPointKind.HTTP, verb, method, alsoCalled = true) { cls ->
            // An extension only adds to the endpoint it names, or replaces an operation of it
            val extended = above(cls) { way(it, ACTUATOR_EXTENSION, isSure = true) }?.let { said(it, "endpoint") as? PsiClassObjectAccessExpression }
            (id(cls) ?: ((extended?.operand?.type as? PsiClassType)?.resolve())?.let(::id))?.let { listOf("/actuator/$it$parts") }
        }
    }

    /** `@XxlJob("clean")`, and the methods it names that run when its thread starts and ends. */
    private fun xxlJob(method: PsiMethod): EntryPoint? {
        fun name(job: List<PsiAnnotation>, on: PsiMethod) = told(job, "value").firstOrNull(String::isNotEmpty) ?: on.name
        way(method, XXL_JOB, isSure = true)?.let { return EntryPoint(EntryPointKind.SCHEDULED, "XXL-Job ${name(it, method)}", alsoCalled = true) }
        if (method.parameterList.parametersCount > 0) return null
        for (other in method.containingClass?.methods.orEmpty()) {
            val job = way(other, XXL_JOB, isSure = true) ?: continue
            listOf("init", "destroy").firstOrNull { method.name in told(job, it) }?.let { return EntryPoint(EntryPointKind.SCHEDULED, "XXL-Job ${name(job, other)}, $it", alsoCalled = true) }
        }
        return null
    }

    /** RocketMQ hands messages to a class; its topic stands on that class, or on one above it. */
    private fun rocketMq(method: PsiMethod): EntryPoint? {
        if (method.parameterList.parametersCount != 1 || rocketMq.none { it.second == method.name } || !isInherited(method)) return null
        val cls = method.containingClass ?: return null
        val through = typesAbove(cls).let { above -> rocketMq.firstOrNull { (type, name) -> name == method.name && type in above } } ?: return null
        if (isOverload(method, cls, through.first)) return null
        return entered(EntryPointKind.ROCKETMQ, "RocketMQ", method, alsoCalled = true) { type -> above(type) { way(it, *rocketMqTopics.toTypedArray()) }?.let { told(it, "topic") }?.ifEmpty { null } }
            ?: EntryPoint(EntryPointKind.ROCKETMQ, "RocketMQ listener (${cls.name})", alsoCalled = true)
    }

    /** Guava's event bus goes by the type of the one parameter. */
    private fun guava(method: PsiMethod): EntryPoint? =
        if (way(method, GUAVA_SUBSCRIBE, isSure = true) == null) null
        else EntryPoint(EntryPointKind.EVENT, "Event ${method.parameterList.parameters.firstOrNull()?.type?.presentableText ?: "listener"}", alsoCalled = true)

    /** Code that runs around other methods. No work comes in there, but nothing in the code calls it either. */
    private fun aspect(method: PsiMethod): EntryPoint? {
        val (advice, what) = advices.firstNotNullOfOrNull { (name, what) -> way(method, ASPECTJ + name, isSure = true)?.let { it to what } } ?: return null
        val where = (told(advice, "pointcut") + told(advice, "value")).firstOrNull(String::isNotBlank).orEmpty()
        return EntryPoint(EntryPointKind.ASPECT, "$what ${Pointcuts.short(where, method)}".trim(), alsoCalled = true)
    }

    /** What the project's own [annotation] of a `@Pointcut` method says. */
    internal fun pointcut(method: PsiMethod): String? = way(method, ASPECTJ + "Pointcut", isSure = true)?.let { told(it, "value").firstOrNull() }

    /** `doGet` and its siblings of an `HttpServlet`, with the paths its `@WebServlet` gives; one registered in code has none here. */
    private fun servlet(method: PsiMethod): EntryPoint? {
        val verb = servletVerbs[method.name] ?: return null
        val cls = method.containingClass ?: return null
        if (method.parameterList.parametersCount != 2 || !isInherited(method) || servlets.none { it + "http.HttpServlet" in typesAbove(cls) }) return null
        return entered(EntryPointKind.HTTP, verb, method, alsoCalled = true) { type ->
            servlets.firstNotNullOfOrNull { annotation(type, it + "annotation.WebServlet") }?.let { strings(it, "value", "urlPatterns") }?.ifEmpty { null }
        }
            ?: EntryPoint(EntryPointKind.HTTP, "$verb (servlet ${cls.name})", alsoCalled = true)
    }

    /** A method the library calls through its own interface or parent class, for the types in [interfaces]. */
    private fun byInterface(method: PsiMethod): EntryPoint? {
        val candidates = interfacesByMethod[method.name]?.filter { it.parameters == method.parameterList.parametersCount } ?: return null
        val cls = method.containingClass ?: return null
        if (candidates.isEmpty() || !isInherited(method)) return null
        val above = typesAbove(cls)
        val through = candidates.firstOrNull { it.type in above } ?: return null
        if (isOverload(method, cls, through.type)) return null
        return EntryPoint(through.kind, through.label(cls.name.orEmpty(), method), alsoCalled = true)
    }

    /** One with as many parameters as the library's method is the class's own. Only a library that is there can tell. */
    private fun isOverload(method: PsiMethod, cls: PsiClass, type: String): Boolean = withParents(cls).any { it.qualifiedName == type } && method.findSuperMethods().isEmpty()

    private fun postConstruct(method: PsiMethod): EntryPoint? =
        if (!isPostConstruct(method)) null
        else EntryPoint(EntryPointKind.STARTUP, "At start-up ${method.containingClass?.name.orEmpty()}.${method.name}", alsoCalled = true)

    internal fun isPostConstruct(method: PsiMethod): Boolean = postConstructs.any { annotation(method, it) != null }

    /** It can be what a library calls through a type: it has code to run and isn't the class's own business. */
    private fun isInherited(method: PsiMethod): Boolean =
        !CallTargets.isAbstract(method) && !method.hasModifierProperty(PsiModifier.STATIC) && !method.hasModifierProperty(PsiModifier.PRIVATE)

    /** The full names of the types above [cls], of those that don't resolve too. */
    private fun typesAbove(cls: PsiClass): Set<String> = withParents(cls).flatMap { type ->
        listOfNotNull(type.extendsList, type.implementsList).asSequence().flatMap { it.referenceElements.asSequence() }.flatMap(::typeNames)
    }.toSet()

    /**
     * The full name of the type [written] in the code. When it doesn't resolve (a library that isn't there), what its import says,
     * else each package imported whole; a name nothing explains is nobody's.
     */
    private fun typeNames(written: PsiJavaCodeReferenceElement): List<String> {
        (written.resolve() as? PsiClass)?.let { return listOfNotNull(it.qualifiedName) }
        val name = written.referenceName ?: return emptyList()
        if (written.isQualified) return listOf(written.qualifiedName)
        val file = written.containingFile as? PsiJavaFile ?: return emptyList()
        JavaMembers.importedNames(file)[name]?.let { return listOf(it) }
        return file.importList?.importStatements.orEmpty().filter { it.isOnDemand }.mapNotNull { it.qualifiedName }.map { "$it.$name" }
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

    internal fun annotation(owner: PsiModifierListOwner, fqn: String): PsiAnnotation? =
        owner.modifierList?.annotations?.firstOrNull { isAnnotation(it, fqn) }

    /** [fqn] by its full name, or by an import of it or of its package: every library and many a project has a `@Tool` or a `@Before`. */
    private fun isSurely(annotation: PsiAnnotation, fqn: String): Boolean =
        annotation.nameReferenceElement?.let { it.referenceName == simple(fqn) && fqn in typeNames(it) } == true

    /** The project's own annotations on [method], or on the one it overrides: "@MessageHandler". What they mean only the code that looks for them knows. */
    internal fun ownAnnotations(method: PsiMethod): List<String> = (sequenceOf(method) + overridden(method)).flatMap { it.modifierList.annotations.asSequence() }
        .filter { typeOf(it)?.let(ProjectCode::isSource) == true }.mapNotNull { it.nameReferenceElement?.referenceName }.distinct().map { "@$it" }.toList()

    internal fun isAnnotation(annotation: PsiAnnotation, fqn: String): Boolean {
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

    internal fun values(value: PsiAnnotationMemberValue): List<PsiAnnotationMemberValue> =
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
