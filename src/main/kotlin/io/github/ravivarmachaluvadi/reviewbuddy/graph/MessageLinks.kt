package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.JavaRecursiveElementWalkingVisitor
import com.intellij.psi.PsiAnnotation
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiExpression
import com.intellij.psi.PsiExpressionList
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiLambdaExpression
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiMethodReferenceExpression
import com.intellij.psi.PsiModifierList
import com.intellij.psi.PsiModifierListOwner
import com.intellij.psi.PsiNewExpression
import com.intellij.psi.PsiReferenceExpression
import com.intellij.psi.PsiType
import com.intellij.psi.PsiAnnotationMemberValue
import com.intellij.psi.impl.java.stubs.index.JavaAnnotationIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.GlobalSearchScopesCore
import com.intellij.psi.search.PsiSearchHelper
import com.intellij.psi.search.UsageSearchContext
import com.intellij.psi.util.InheritanceUtil
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.psi.util.PsiTreeUtil
import io.github.ravivarmachaluvadi.reviewbuddy.psi.JavaMembers

/** When a `@TransactionalEventListener` hears an event. */
enum class Phase(val how: String) {
    BEFORE_COMMIT(", before the commit"),
    AFTER_COMMIT(", after the commit"),
    AFTER_ROLLBACK(", after a rollback"),
    AFTER_COMPLETION(", after the transaction"),
}

/** What such a listener waits for. [orAtOnce]: where there is no transaction it hears the event right away, as it says `fallbackExecution = true`. */
data class Waiting(val phase: Phase, val orAtOnce: Boolean)

/**
 * Where a message goes: "Kafka orders", "RabbitMQ exchange shop, key placed", or only "Kafka" when the name isn't known. Or, for
 * an [event] inside a Spring application (phase 8a), what it is: "OrderPlaced", or nothing when that isn't known.
 *
 * @param written the same without any value from the project's configuration files, "Kafka ${topics.orders}": for the
 *   add-on, which gives none of them to an AI
 * @param how what else there is to say of its way to a listener: ", after the commit, in another thread"
 * @param waiting for what, when the listener waits for the transaction of whoever publishes it (phase 8d)
 */
data class MessageName(val text: String, val written: String = text, val event: Boolean = false, val how: String = "", val waiting: Waiting? = null) {

    /** "by message" or "by event": how a step comes about that nobody calls. */
    val kind: String get() = if (event) "by event" else "by message"

    /** "by message, Kafka orders", "by event, OrderPlaced, after the commit". [name] is [text] or [written]. */
    fun by(name: String = text): String = "$kind, $name$how"

    /** "sends to Kafka orders", "publishes event OrderPlaced". */
    fun sends(name: String = text): String = if (!event) "sends to $name" else if (name.isEmpty()) "publishes an event" else "publishes event $name"

    /** The sender goes on only when the listener is done, so that one runs in its thread and its transaction (phase 8d). */
    val waits: Boolean get() = event && (how.isEmpty() || how == Phase.BEFORE_COMMIT.how)

    val inAnotherThread: Boolean get() = !event || how.endsWith(ANOTHER_THREAD)

    /** Both, when one method sends the same listener two of them. */
    fun and(other: MessageName): MessageName =
        if (text.split(AND).containsAll(other.text.split(AND))) this else copy(text = text + AND + other.text, written = written + AND + other.written)

    internal companion object {
        private const val AND = " and "
        const val ANOTHER_THREAD = ", in another thread"
    }
}

/** " · sent to by OrderEvents.placed": a listener's senders, the first few by name; those of an [event] publish it. */
internal fun sentBy(senders: List<String>, event: Boolean = false): String? =
    if (senders.isEmpty()) null else (if (event) "published by " else "sent to by ") + senders.take(SENDERS_SHOWN).joinToString(", ") + if (senders.size > SENDERS_SHOWN) " and ${senders.size - SENDERS_SHOWN} more" else ""

private const val SENDERS_SHOWN = 5

/**
 * A message sent to no listener that is known, and [why], in words that hold no value of a configuration file. An event can have listeners
 * and one of these too, for what they don't say: that it goes out of the application, or that somebody hears every event.
 */
data class UnlinkedSend(val message: MessageName, val why: String)

/**
 * One call that sends a message, or a method reference that does. Holds IntelliJ's parsed code: only for inside the read action it was made in.
 *
 * @param listeners who gets it, by name; empty: [why] says why nobody is known
 * @param conditions for a listener that is one of several handlers of its class, of which only one runs; or that hears only some of the events
 * @param messages for a listener with a word of its own on how it gets there
 * @param through the project's own method that hands it on, when [call] calls that one
 */
internal class Sent(
    val call: PsiExpression,
    val message: MessageName,
    val listeners: List<PsiMethod>,
    val why: String? = null,
    val conditions: Map<PsiMethod, Condition> = emptyMap(),
    private val messages: Map<PsiMethod, MessageName> = emptyMap(),
    val through: PsiMethod? = null,
) {
    fun to(listener: PsiMethod): MessageName = messages[listener] ?: message

    fun unlinked(): UnlinkedSend? = why?.let { UnlinkedSend(message, it) }
}

/**
 * From the code that sends a message to the listeners that get it, and back (phase 7c), for Kafka, RabbitMQ and JMS with Spring,
 * and Kafka's own `Producer`.
 *
 * A link needs the same name on both sides, both known from the code and the configuration ([MessageNames]), and the same
 * broker as far as that can be told: never another kind of broker, nor another address, nor an application that uses several.
 * Everything else gives no link and says why. A pattern a listener listens to isn't compared.
 *
 * An application's own events (`publishEvent`) go by their class, not by a name: [EventLinks] (phase 8a).
 *
 * Not seen: a name that a method gets from its callers, `@SendTo`, queues bound in `@Bean` methods, listeners written as a
 * class, and other libraries.
 *
 * Inside a read action, in smart mode. What it found is kept until something in the project is edited.
 */
internal class MessageLinks(private val project: Project) {

    private var known: Pair<Long, Reader>? = null

    private fun reader(): Reader {
        val now = PsiModificationTracker.getInstance(project).modificationCount
        return known?.takeIf { it.first == now }?.second ?: Reader(project).also { known = now to it }
    }

    /** Null when [call] sends no message. */
    fun sent(call: PsiExpression): Sent? = reader().sent(call)

    /**
     * Whether the broker [call] sends to is told to hold a message back until the transaction is over (phase 8d): the application sets it up,
     * by its configuration or in its code.
     */
    fun sendsWithTheTransaction(call: PsiMethodCallExpression): Boolean = reader().isHeldBack(call)

    /** Every message [method]'s own code sends, in the order written. */
    fun sends(method: PsiMethod): List<Sent> = sendsIn(method)

    /** The messages of the whole project's main code that [listener] gets, by file and position. Empty for any other method. */
    fun sendersOf(listener: PsiMethod): List<Sent> = reader().let { reader ->
        if (reader.listening.none { it.method == listener } && !reader.events.isListener(listener)) emptyList() else reader.sends.filter { listener in it.listeners }
    }

    /** The files that may send something, for reading them one at a time with [sendsIn]. */
    fun files(): List<VirtualFile> = reader().files()

    fun sendsIn(code: PsiElement): List<Sent> = reader().sendsIn(code)

    fun sendsIn(file: VirtualFile): List<Sent> = if (!file.isValid) emptyList() else PsiManager.getInstance(project).findFile(file)?.let(::sendsIn).orEmpty()

    /** The project as it is at one moment. */
    private class Reader(private val project: Project) {

        private val scope = GlobalSearchScopesCore.projectProductionScope(project)
        private val names = MessageNames(project)
        private val brokers = BrokerAddresses(project, names)
        private val sent = HashMap<PsiExpression, Sent?>()

        val events = EventLinks(project, names)

        val listening: List<Listening> by lazy(::listeners)

        val sends: List<Sent> by lazy {
            files().flatMap { file ->
                ProgressManager.checkCanceled()
                PsiManager.getInstance(project).findFile(file)?.let(::sendsIn).orEmpty()
            }
        }

        fun files(): List<VirtualFile> {
            val found = HashSet<VirtualFile>()
            for (name in SENDING + events.publishing) {
                ProgressManager.checkCanceled()
                PsiSearchHelper.getInstance(project).processAllFilesWithWord(name, Searches.java(scope), { file: PsiFile -> file.virtualFile?.let(found::add); true }, true)
            }
            return found.sortedBy { it.path }
        }

        fun sendsIn(code: PsiElement): List<Sent> {
            if (ProjectCode.isTest(code) || code.containingFile !is PsiJavaFile) return emptyList()
            val found = ArrayList<Sent>()
            code.accept(object : JavaRecursiveElementWalkingVisitor() {
                override fun visitMethodCallExpression(expression: PsiMethodCallExpression) {
                    super.visitMethodCallExpression(expression)
                    this@Reader.sent(expression)?.let(found::add)
                }

                override fun visitMethodReferenceExpression(expression: PsiMethodReferenceExpression) {
                    super.visitMethodReferenceExpression(expression)
                    this@Reader.sent(expression)?.let(found::add)
                }
            })
            return found
        }

        fun sent(call: PsiExpression): Sent? {
            val name = nameOf(call)
            if (name !in SENDING && name !in events.publishing) return null
            return sent.getOrPut(call) {
                (call as? PsiMethodCallExpression)?.takeIf { name in SENDING }?.let(::link) ?: if (name in events.publishing) events.published(call) else null
            }
        }

        private fun link(call: PsiMethodCallExpression): Sent? {
            val (broker, target) = target(call) ?: return null
            if (target is Target.Nowhere) return Sent(call, MessageName(broker.label), emptyList(), target.why)
            val message = target.message(broker)
            fun none(why: String) = Sent(call, message, emptyList(), why)
            val application = names.application(call)
            val own = broker.reasonAgainst(application, target)
            if (own != null) return none(own)
            val ofBroker = listening.filter { it.broker == broker }
            val same = ofBroker.filter { it.gets(target) }
            if (same.isEmpty()) {
                target.names.firstNotNullOfOrNull { it.doubt }?.let { return none(it) }
                if (target is Target.Exchange) return none("no listener in this project says it is bound to that exchange with that key")
                return none(NONE + unreadable(ofBroker))
            }
            val linked = same.filter { brokers.between(broker, application, it.application, it.address) == BrokerAddresses.Between.MAY_BE_ONE }
            if (linked.isEmpty()) {
                val away = same.map { it to brokers.between(broker, application, it.application, it.address) }
                return none(
                    when {
                        away.any { it.second == BrokerAddresses.Between.SENDER_HAS_SEVERAL } -> "this application uses more than one ${broker.label} broker"
                        away.any { it.second == BrokerAddresses.Between.LISTENER_HAS_SEVERAL } -> "${display(away.filter { it.second == BrokerAddresses.Between.LISTENER_HAS_SEVERAL }.map { it.first })} listens to that name, in an application that uses more than one ${broker.label} broker"
                        else -> "${display(same)} listens to that name on another broker"
                    },
                )
            }
            val listeners = linked.map { it.method }.distinct().sortedWith(compareBy({ CallTargets.node(it).display }, { CallTargets.node(it).key }, { CallTargets.node(it).filePath.orEmpty() }))
            val conditions = linked.filter { it.handledBy != null }.groupBy({ it.handledBy }, { it.method }).values.map { together -> listeners.filter(together::contains) }.filter { it.size > 1 }
                .flatMap { together -> together.map { it to Conditions.oneOf(together.map { one -> CallTargets.node(one).display }) } }.toMap()
            return Sent(call, message, listeners, conditions = conditions)
        }

        private fun display(listening: List<Listening>) = listening.map { CallTargets.node(it.method).display }.distinct().sorted().joinToString(", ")

        /** Listeners that may well be the ones: their names can't be read. */
        private fun unreadable(listening: List<Listening>): String {
            val some = listening.filter { it.unreadable }.map { CallTargets.node(it.method).display }.distinct().sorted()
            if (some.isEmpty()) return ""
            val listed = some.take(SHOWN).joinToString(", ") + if (some.size > SHOWN) " and ${some.size - SHOWN} more" else ""
            return "; ${some.size} ${if (some.size == 1) "listener has" else "listeners have"} a name that can't be read: $listed"
        }

        /** What makes the name alone say too little, in the application that sends. */
        private fun Broker.reasonAgainst(application: String, target: Target): String? = when {
            this == Broker.RABBITMQ && target is Target.Named && !target.toQueue && ownExchange(application) -> "a template of this application has an exchange of its own"
            this == Broker.JMS && mixesTopics(application) -> "this application has both queues and topics, which can share a name"
            else -> null
        }

        private val heldBack = HashMap<Pair<String, Broker>, Boolean>()

        fun isHeldBack(call: PsiMethodCallExpression): Boolean {
            val broker = broker(call.methodExpression.qualifierExpression) ?: return false
            val application = names.application(call)
            return heldBack.getOrPut(application to broker) {
                broker.heldBackBy.any { names.values(application, it).any { value -> !value.isNullOrEmpty() && value != "false" } } ||
                    broker.heldBackIn.any { set -> brokers.calls(set).any { names.application(it) == application && it.argumentList.expressions.singleOrNull()?.text != "false" } }
            }
        }

        private val exchanges = HashMap<String, Boolean>()
        private val topics = HashMap<String, Boolean>()

        private fun ownExchange(application: String) = exchanges.getOrPut(application) {
            names.values(application, "spring.rabbitmq.template.exchange").any { !it.isNullOrEmpty() } || callsOnTemplate(application, "setExchange", Broker.RABBITMQ)
        }

        private fun mixesTopics(application: String) = topics.getOrPut(application) {
            names.values(application, "spring.jms.pub-sub-domain").isNotEmpty() || brokers.calls("setPubSubDomain").any { names.application(it) == application }
        }

        private fun callsOnTemplate(application: String, method: String, broker: Broker) =
            brokers.calls(method).any { names.application(it) == application && broker(it.methodExpression.qualifierExpression) == broker }

        // ---- the side that sends ----

        /** The broker and the target of a call that sends; null for any other call, also of a project's own `send`. */
        private fun target(call: PsiMethodCallExpression): Pair<Broker, Target>? {
            val broker = broker(call.methodExpression.qualifierExpression) ?: return null
            val name = call.methodExpression.referenceName.orEmpty()
            if (name !in broker.sending) return null
            val resolved = call.resolveMethodGenerics()
            val method = resolved.element as? PsiMethod
            if (method != null && ProjectCode.isSource(method)) return null
            val arguments = call.argumentList.expressions
            val types = method?.parameterList?.parameters?.map { resolved.substitutor.substitute(it.type) }
            // Without the library only the arguments can tell: the last one is the message, whatever else is a name
            val upToMessage = if (types == null && name.startsWith("convert")) arguments.dropLastWhile(::isExtra) else arguments.toList()
            val strings = types?.takeWhile(::isString)?.size ?: upToMessage.takeWhile { isString(it.type) }.size.coerceAtMost(maxOf(0, upToMessage.size - 1))
            val application = names.application(call)
            // A name of an unknown type: it could be any of them
            if (types == null && strings == 0 && upToMessage.size > 1) return broker to Target.Nowhere(MessageNames.AT_RUN_TIME.why)
            return broker to when (broker) {
                Broker.KAFKA -> kafka(name, arguments, strings, application)
                Broker.RABBITMQ -> rabbit(arguments, strings)
                Broker.JMS -> when {
                    strings > 0 -> named(names.of(arguments.first()))
                    upToMessage.size > 1 && types?.first()?.let(::isObject) != true -> Target.Nowhere("its destination is an object, whose name isn't read")
                    else -> default(application, "spring.jms.template.default-destination")
                }
            }
        }

        /** What may follow the message: something that changes it once more, or says what the answer is. */
        private fun isExtra(argument: PsiExpression) = argument is PsiLambdaExpression || (argument.type as? PsiClassType)?.className in EXTRAS

        private fun isString(type: PsiType?) = type?.canonicalText == "java.lang.String"

        private fun isObject(type: PsiType) = type.canonicalText == "java.lang.Object"

        private fun named(name: Name): Target = when (name) {
            is Name.Known -> Target.Named(name)
            is Name.Unknown -> Target.Nowhere(name.why)
        }

        /** The name a template takes when the call has none. One set in the code isn't looked for. */
        private fun default(application: String, key: String): Target =
            if (names.values(application, key).isEmpty()) Target.Nowhere("it goes to the template's default, which the configuration files don't name") else named(names.value(key, null, application))

        private fun kafka(name: String, arguments: Array<PsiExpression>, strings: Int, application: String): Target {
            if (name == "sendDefault") return kafkaDefault(application)
            val first = arguments.firstOrNull() ?: return Target.Nowhere(MessageNames.AT_RUN_TIME.why)
            if (strings > 0 && (arguments.size > 1 || first.type?.let(::isString) == true)) return named(names.of(first))
            return record(names.followed(first), application)
        }

        private fun kafkaDefault(application: String): Target =
            if (callsOnTemplate(application, "setDefaultTopic", Broker.KAFKA)) Target.Nowhere("it goes to the template's default, which the code sets") else default(application, "spring.kafka.template.default-topic")

        /** `new ProducerRecord<>(topic, …)`, or a message with the topic in its header. */
        private fun record(sent: PsiExpression, application: String): Target {
            if (sent is PsiNewExpression) {
                val topic = sent.argumentList?.expressions?.firstOrNull()
                return if (sent.classReference?.referenceName == "ProducerRecord" && topic != null) named(names.of(topic)) else Target.Nowhere(MessageNames.AT_RUN_TIME.why)
            }
            var step: PsiExpression = sent
            while (step is PsiMethodCallExpression) {
                val arguments = step.argumentList.expressions
                val header = arguments.firstOrNull()
                if (step.methodExpression.referenceName == "setHeader" && arguments.size == 2 && header != null && isTopicHeader(header)) return named(names.of(arguments[1]))
                val qualifier = step.methodExpression.qualifierExpression ?: break
                if ((qualifier as? PsiReferenceExpression)?.referenceName == "MessageBuilder") return kafkaDefault(application)
                step = names.followed(qualifier)
            }
            return named(names.of(step).takeIf { it is Name.Unknown } ?: MessageNames.AT_RUN_TIME)
        }

        private fun isTopicHeader(name: PsiExpression) = names.constant(name) == "kafka_topic" || name.text.endsWith("KafkaHeaders.TOPIC") ||
            (name.containingFile as? PsiJavaFile)?.let(JavaMembers::importedNames)?.get(name.text)?.endsWith("KafkaHeaders.TOPIC") == true

        private fun rabbit(arguments: Array<PsiExpression>, strings: Int): Target {
            if (strings == 0) return Target.Nowhere("it goes to the template's default, which isn't looked for")
            if (strings == 1 || arguments.size < 3) return named(names.of(arguments.first()))
            val exchange = names.of(arguments[0])
            val key = names.of(arguments[1])
            return when {
                exchange is Name.Unknown -> Target.Nowhere(exchange.why)
                key is Name.Unknown -> Target.Nowhere(key.why)
                (exchange as Name.Known).id.isEmpty() -> Target.Named(key as Name.Known, toQueue = true)
                else -> Target.Exchange(exchange, key as Name.Known)
            }
        }

        private fun broker(on: PsiExpression?): Broker? {
            val type = on?.type as? PsiClassType ?: return null
            val cls = type.resolve()
            if (cls != null) return Broker.entries.firstOrNull { broker -> broker.templates.any { InheritanceUtil.isInheritor(cls, it) } }
            // The library isn't there: what the import says
            val imported = (on.containingFile as? PsiJavaFile)?.let(JavaMembers::importedNames)?.get(type.className) ?: return null
            return Broker.entries.firstOrNull { imported in it.templates }
        }

        // ---- the side that listens ----

        /** Also through a team's own annotation that carries the broker's, from a library too (phase 8b). */
        private fun listeners(): List<Listening> = Broker.entries.flatMap { broker ->
            val found = LinkedHashSet<PsiAnnotation>()
            closure(setOf(broker.listener.substringAfterLast('.'))) { name, _ ->
                ProgressManager.checkCanceled()
                JavaAnnotationIndex.getInstance().getAnnotations(name, project, GlobalSearchScope.allScope(project)).mapNotNull { annotation ->
                    if (annotation.containingFile?.virtualFile?.let(scope::contains) == true) found += annotation
                    ((annotation.owner as? PsiModifierList)?.parent as? PsiClass)?.takeIf { it.isAnnotationType }?.name
                }
            }
            found.flatMap { annotation ->
                ProgressManager.checkCanceled()
                val way = if (ProjectCode.isTest(annotation)) null else EntryPointDetector.way(annotation, broker.listener)
                way?.let { listening(broker, it) }.orEmpty()
            }
        }.sortedWith(compareBy({ it.method.containingFile?.virtualFile?.path }, { it.method.textOffset }))

        /** @param way from what stands on the method or class to the broker's own annotation */
        private fun listening(broker: Broker, way: List<PsiAnnotation>): List<Listening> {
            val annotation = way.first()
            val owner = PsiTreeUtil.getParentOfType(annotation, PsiModifierListOwner::class.java)
            val methods = when (owner) {
                is PsiMethod -> listOf(owner)
                // One for each type of message; a parent class may have written them (phase 7o)
                is PsiClass -> owner.allMethods.filter { broker.handler != null && EntryPointDetector.way(it, broker.handler) != null && owner.findMethodBySignature(it, true) == it }
                else -> emptyList()
            }
            if (methods.isEmpty()) return emptyList()
            var unreadable = false
            fun named(values: List<PsiAnnotationMemberValue>): List<Name.Known> = values.mapNotNull { value ->
                names.annotated(value).let { name -> (name as? Name.Known) ?: null.also { unreadable = true } }
            }
            fun written(on: List<PsiAnnotation>, vararg attributes: String): List<PsiAnnotationMemberValue> = EntryPointDetector.said(on, *attributes)?.let(EntryPointDetector::values).orEmpty()
            fun written(on: PsiAnnotation, vararg attributes: String) = written(listOf(on), *attributes)

            val bindings = ArrayList<Binding>()
            var address: Name? = null
            val queues = when (broker) {
                Broker.JMS -> named(written(way, "destination"))
                Broker.KAFKA -> {
                    if (written(way, "topicPattern").isNotEmpty()) unreadable = true
                    address = written(way, "properties").map(names::annotated).firstNotNullOfOrNull { property ->
                        (property as? Name.Known)?.takeIf { it.id.startsWith(BOOTSTRAP) }?.let { it.copy(id = it.id.substring(BOOTSTRAP.length).trimStart(' ', '=', ':')) }
                    }
                    named(written(way, "topics")) + EntryPointDetector.nested(way, "topicPartitions").flatMap { named(written(it, "topic")) }
                }
                Broker.RABBITMQ -> {
                    val bound = EntryPointDetector.nested(way, "bindings")
                    for (binding in bound) {
                        val exchange = EntryPointDetector.nested(binding, "exchange").firstOrNull() ?: continue
                        val name = named(written(exchange, "value", "name")).firstOrNull() ?: continue
                        val type = written(exchange, "type").firstOrNull()
                        val kind = type?.let { (names.constant(it) as? String) ?: it.text.substringAfterLast('.') }?.lowercase() ?: "direct"
                        bindings += Binding(name, kind, named(written(binding, "key")).ifEmpty { listOf(Name.Known("")) })
                    }
                    named(written(way, "queues")) + (EntryPointDetector.nested(way, "queuesToDeclare") + bound.flatMap { EntryPointDetector.nested(it, "value") }).flatMap { named(written(it, "value", "name")) }
                }
            }
            val application = names.application(annotation)
            return methods.map { Listening(it, broker, queues, bindings, unreadable, application, address, owner as? PsiClass) }
        }
    }

    companion object {
        const val NONE = "no listener of that name found in this project"

        private const val SHOWN = 3
        private val EXTRAS = setOf("MessagePostProcessor", "CorrelationData", "ParameterizedTypeReference")
        private const val BOOTSTRAP = "bootstrap.servers"

        /** The name of every method that sends: a look at it saves resolving each call of the project. */
        private val SENDING: Set<String> = Broker.entries.flatMap { it.sending }.toSet() + EventLinks.PUBLISHES

        private fun nameOf(call: PsiExpression): String? = (call as? PsiMethodCallExpression)?.methodExpression?.referenceName ?: (call as? PsiMethodReferenceExpression)?.referenceName
    }
}

/** What a call sends to. */
private sealed interface Target {
    val names: List<Name.Known> get() = emptyList()

    fun message(broker: Broker): MessageName = MessageName(broker.label)

    class Nowhere(val why: String) : Target

    /** A topic, a queue or a destination. [toQueue]: through RabbitMQ's nameless exchange, whatever the template's own is. */
    class Named(val name: Name.Known, val toQueue: Boolean = false) : Target {
        override val names get() = listOf(name)
        override fun message(broker: Broker) = MessageName("${broker.label} ${name.text}", "${broker.label} ${name.written}")
    }

    class Exchange(val exchange: Name.Known, val key: Name.Known) : Target {
        override val names get() = listOf(exchange, key)
        override fun message(broker: Broker): MessageName {
            fun words(name: (Name.Known) -> String) = "${broker.label} exchange ${name(exchange)}" + if (key.id.isEmpty()) "" else ", key ${name(key)}"
            return MessageName(words { it.text }, words { it.written })
        }
    }
}

/** A queue bound to an exchange, by the listener's own annotation. */
private class Binding(val exchange: Name.Known, val type: String, val keys: List<Name.Known>) {

    fun gets(target: Target.Exchange): Boolean = target.exchange.id == exchange.id && when (type) {
        "fanout" -> true
        "direct" -> keys.any { it.id == target.key.id }
        "topic" -> keys.any { it.id == target.key.id || it.doubt == null && target.key.doubt == null && matches(it.id.split('.'), target.key.id.split('.')) }
        else -> false
    }

    /** RabbitMQ's rule: `*` is one word, `#` any number of them, none too. */
    private fun matches(pattern: List<String>, key: List<String>): Boolean = when {
        pattern.isEmpty() -> key.isEmpty()
        pattern[0] == "#" -> (0..key.size).any { matches(pattern.drop(1), key.drop(it)) }
        key.isEmpty() -> false
        else -> (pattern[0] == "*" || pattern[0] == key[0]) && matches(pattern.drop(1), key.drop(1))
    }
}

/**
 * @param names the topics, queues or destinations it listens to
 * @param unreadable it listens to something more, or else, that isn't known: a pattern, or a name made at run time
 * @param address of a broker of its own, written in its annotation
 * @param handledBy the class that listens, when [method] is one of its handlers: only one of them gets a message
 */
private class Listening(
    val method: PsiMethod,
    val broker: Broker,
    val names: List<Name.Known>,
    val bindings: List<Binding>,
    val unreadable: Boolean,
    val application: String,
    val address: Name?,
    val handledBy: PsiClass?,
) {
    fun gets(target: Target): Boolean = when (target) {
        is Target.Nowhere -> false
        is Target.Named -> names.any { it.id == target.name.id }
        is Target.Exchange -> bindings.any { it.gets(target) }
    }
}

/** @param templates the library's types that send; [sending] their methods; [handler] on the methods of a class that listens */
internal enum class Broker(
    val label: String, val listener: String, val handler: String?, val templates: List<String>, val sending: List<String>, val heldBackBy: List<String> = emptyList(), val heldBackIn: List<String> = emptyList(),
) {
    KAFKA(
        "Kafka", EntryPointDetector.KAFKA_LISTENER, EntryPointDetector.KAFKA_HANDLER,
        listOf(
            "org.springframework.kafka.core.KafkaTemplate", "org.springframework.kafka.core.KafkaOperations", "org.springframework.kafka.requestreply.ReplyingKafkaTemplate",
            "org.springframework.kafka.core.reactive.ReactiveKafkaProducerTemplate", "org.apache.kafka.clients.producer.Producer", "org.apache.kafka.clients.producer.KafkaProducer",
        ),
        listOf("send", "sendDefault", "sendAndReceive"),
        heldBackBy = listOf("spring.kafka.producer.transaction-id-prefix"), heldBackIn = listOf("setTransactionIdPrefix"),
    ),
    RABBITMQ(
        "RabbitMQ", EntryPointDetector.RABBIT + "RabbitListener", EntryPointDetector.RABBIT + "RabbitHandler",
        listOf(
            "org.springframework.amqp.rabbit.core.RabbitTemplate", "org.springframework.amqp.rabbit.core.RabbitOperations", "org.springframework.amqp.core.AmqpTemplate",
            "org.springframework.amqp.rabbit.AsyncRabbitTemplate", "org.springframework.amqp.rabbit.core.RabbitMessagingTemplate", "org.springframework.amqp.rabbit.core.RabbitMessageOperations",
        ),
        listOf("send", "sendAndReceive", "convertAndSend", "convertSendAndReceive", "convertSendAndReceiveAsType"),
        heldBackIn = listOf("setChannelTransacted"),
    ),
    JMS(
        "JMS", EntryPointDetector.JMS_LISTENER, null,
        listOf("org.springframework.jms.core.JmsTemplate", "org.springframework.jms.core.JmsOperations", "org.springframework.jms.core.JmsMessagingTemplate", "org.springframework.jms.core.JmsMessageOperations"),
        listOf("send", "sendAndReceive", "convertAndSend", "convertSendAndReceive"),
        heldBackBy = listOf("spring.jms.template.session.transacted"), heldBackIn = listOf("setSessionTransacted"),
    ),
}

/** Whether two applications can be on one broker, by the addresses their code and configuration files give. */
private class BrokerAddresses(private val project: Project, private val names: MessageNames) {

    /** [MAY_BE_ONE]: nothing says otherwise. An address that isn't known never does. */
    enum class Between { MAY_BE_ONE, OTHERS, SENDER_HAS_SEVERAL, LISTENER_HAS_SEVERAL }

    private val inCode by lazy(::kafkaInCode)
    private val factories by lazy(::createdFactories)
    private val callsOf = HashMap<String, List<PsiMethodCallExpression>>()

    fun between(broker: Broker, sender: String, listener: String, listenersOwn: Name?): Between {
        if (broker != Broker.KAFKA) {
            if ((factories[sender]?.size ?: 0) > 1) return Between.SENDER_HAS_SEVERAL
            if ((factories[listener]?.size ?: 0) > 1) return Between.LISTENER_HAS_SEVERAL
            val keys = if (broker == Broker.RABBITMQ) RABBIT_KEYS else JMS_KEYS
            return if (keys.any { differ(configured(sender, it), configured(listener, it)) }) Between.OTHERS else Between.MAY_BE_ONE
        }
        val from = kafka(sender, sends = true)
        val to = if (listenersOwn != null) listOf(setOf(listenersOwn)) else kafka(listener, sends = false)
        return when {
            from.size > 1 -> Between.SENDER_HAS_SEVERAL
            to.size > 1 -> Between.LISTENER_HAS_SEVERAL
            differ(from.firstOrNull(), to.firstOrNull()) -> Between.OTHERS
            else -> Between.MAY_BE_ONE
        }
    }

    /** Every call of a method named [method] in main code. */
    fun calls(method: String): List<PsiMethodCallExpression> = callsOf.getOrPut(method) {
        words(method, UsageSearchContext.IN_CODE).mapNotNull { PsiTreeUtil.getParentOfType(it, PsiMethodCallExpression::class.java) }.filter { it.methodExpression.referenceName == method }
    }

    /** Each setting is a set: the values it has in the different profiles. The code's take the place of the configuration's. */
    private fun kafka(application: String, sends: Boolean): List<Set<Name>> {
        val role = if (sends) "producer" else "consumer"
        val code = inCode.filter { it.application == application && (it.role == null || it.role == role) }.map { it.address }
        if (code.isNotEmpty()) return code.map { setOf(it) }.distinct()
        return listOfNotNull(configured(application, "spring.kafka.$role.bootstrap-servers") ?: configured(application, "spring.kafka.bootstrap-servers"))
    }

    private fun configured(application: String, key: String): Set<Name>? =
        names.values(application, key).map { value -> value?.let { names.expand(it, application) } ?: MessageNames.AT_RUN_TIME }.toSet().ifEmpty { null }

    /** Both are known, whatever the profile, and have no server in common. */
    private fun differ(one: Set<Name>?, other: Set<Name>?): Boolean {
        fun servers(names: Set<Name>?): Set<String>? {
            val known = names?.map { (it as? Name.Known)?.takeIf { name -> name.doubt == null } ?: return null } ?: return null
            return known.flatMap { it.id.split(',') }.map(String::trim).toSet()
        }
        val here = servers(one) ?: return false
        val there = servers(other) ?: return false
        return here.none(there::contains)
    }

    private class InCode(val application: String, val role: String?, val address: Name.Known)

    /** `put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, address)`, `Map.of("bootstrap.servers", address, …)`. */
    private fun kafkaInCode(): List<InCode> = (words("BOOTSTRAP_SERVERS_CONFIG", UsageSearchContext.IN_CODE) + words("bootstrap", UsageSearchContext.IN_STRINGS)).mapNotNull { word ->
        val list = PsiTreeUtil.getParentOfType(word, PsiExpressionList::class.java) ?: return@mapNotNull null
        val key = list.expressions.firstOrNull { PsiTreeUtil.isAncestor(it, word, false) } ?: return@mapNotNull null
        if (names.constant(key) != "bootstrap.servers" && (key as? PsiReferenceExpression)?.referenceName != "BOOTSTRAP_SERVERS_CONFIG") return@mapNotNull null
        val address = PsiTreeUtil.getNextSiblingOfType(key, PsiExpression::class.java)?.let { names.of(it) } as? Name.Known ?: return@mapNotNull null
        val from = (key as? PsiReferenceExpression)?.qualifierExpression?.text.orEmpty().substringAfterLast('.')
        if (from == "AdminClientConfig") null else InCode(names.application(word), when (from) { "ProducerConfig" -> "producer"; "ConsumerConfig" -> "consumer"; else -> null }, address)
    }

    /** The different addresses connections are made with in each application's own code. */
    private fun createdFactories(): Map<String, Set<Name.Known>> {
        val found = HashMap<String, HashSet<Name.Known>>()
        for (type in listOf("CachingConnectionFactory", "ActiveMQConnectionFactory")) for (word in words(type, UsageSearchContext.IN_CODE)) {
            val made = PsiTreeUtil.getParentOfType(word, PsiNewExpression::class.java)?.takeIf { it.classReference?.referenceName == type } ?: continue
            val address = made.argumentList?.expressions?.firstOrNull()?.let { names.of(it) } as? Name.Known ?: continue
            found.getOrPut(names.application(word)) { HashSet() } += address
        }
        return found
    }

    private fun words(word: String, context: Short): List<PsiElement> {
        ProgressManager.checkCanceled()
        val found = ArrayList<PsiElement>()
        PsiSearchHelper.getInstance(project).processElementsWithWord({ element, _ ->
            if (element.containingFile is PsiJavaFile && element.firstChild == null && !ProjectCode.isTest(element)) found += element
            true
        }, Searches.java(GlobalSearchScopesCore.projectProductionScope(project)), word, context, true)
        return found
    }

    private companion object {
        val RABBIT_KEYS = listOf("spring.rabbitmq.addresses", "spring.rabbitmq.host", "spring.rabbitmq.port", "spring.rabbitmq.virtual-host")
        val JMS_KEYS = listOf("spring.activemq.broker-url", "spring.artemis.broker-url", "spring.artemis.host")
    }
}
