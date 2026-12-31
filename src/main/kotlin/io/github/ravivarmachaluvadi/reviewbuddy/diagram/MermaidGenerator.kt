package io.github.ravivarmachaluvadi.reviewbuddy.diagram

import io.github.ravivarmachaluvadi.reviewbuddy.graph.Boundaries
import io.github.ravivarmachaluvadi.reviewbuddy.graph.Boundary
import io.github.ravivarmachaluvadi.reviewbuddy.graph.Condition
import io.github.ravivarmachaluvadi.reviewbuddy.graph.Conditions
import io.github.ravivarmachaluvadi.reviewbuddy.graph.Flow
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowStep
import io.github.ravivarmachaluvadi.reviewbuddy.graph.MessageName
import io.github.ravivarmachaluvadi.reviewbuddy.graph.MethodNode
import io.github.ravivarmachaluvadi.reviewbuddy.graph.UnlinkedSend
import io.github.ravivarmachaluvadi.reviewbuddy.graph.changedPathsOnly
import io.github.ravivarmachaluvadi.reviewbuddy.graph.visitAll
import io.github.ravivarmachaluvadi.reviewbuddy.graph.withoutSimpleCalls
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.sql.MapperStatements
import java.util.IdentityHashMap

enum class DiagramKind { FLOWCHART, SEQUENCE }

/** How a legend entry is drawn: a box for a change colour, a cylinder for an SQL step (phase 4f-2b). */
enum class LegendShape { BOX, CYLINDER }

/**
 * One entry of the Diagram tab's legend: what a box's colours mean, or (a [LegendShape.CYLINDER]) what a shape means.
 * [fill] and [stroke] are `#RRGGBB`.
 */
data class LegendEntry(val label: String, val fill: String, val stroke: String, val dashed: Boolean, val shape: LegendShape = LegendShape.BOX)

/**
 * One Mermaid diagram of a flow, ready for Flow Lens.
 *
 * @param title the flow's entry point, e.g. "POST /orders", with "· part 2 of 3" when a sequence was split
 * @param targets what each box or message opens. Flowchart: `ep` (the entry point) and `n1`, `n2`, … (the boxes).
 *   Sequence: `c` (the Client), `p1`, `p2`, … (participants, each opening the first of its methods in this part) and
 *   `m1`, `m2`, … (the messages, in the order written in this part, each opening the method it calls)
 * @param aliases a method drawn in another's box or message, by key → that method's key: an interface method drawn
 *   with its only implementation (phase 4i-3), so the caret in it lights the implementation's box
 * @param tips a flowchart's arrows that run only under a condition (phase 7d), or stand for a message (phase 7c): the arrow's id
 *   (`L_n1_n2_0`) → the whole condition, which its label may cut, and the message
 */
data class Diagram(
    val title: String,
    val kind: DiagramKind,
    val source: String,
    val targets: Map<String, MethodNode>,
    val aliases: Map<String, String> = emptyMap(),
    val tips: Map<String, String> = emptyMap(),
)

/**
 * Turns a flow into Mermaid text, two ways:
 * - a top-down flowchart: the entry point, then one box per method (a method called from two places is one box), with
 *   arrows in the order the code reads, coloured by change;
 * - a sequence diagram: a Client sends the entry call, each class is a participant, each call a message; changed calls
 *   sit in a coloured band and say how they changed. Above [MAX_PARTICIPANTS] participants it is split into parts, the
 *   numbers carried on from one part to the next.
 *
 * Simple calls (getters, setters, builder steps) are left out unless asked for, as in the Flows tab. The order is the
 * order the code reads, not the order it runs: `a(b())` lists `a` first. Phase 3b numbers calls as they run.
 *
 * An SQL step (phase 4f-2b: a mapper XML statement, or a method written with `@Select` and its siblings) is a cylinder
 * in the flowchart. In the sequence diagram a mapper XML statement is a message to a participant of its own, named by
 * its XML file (`ClusterMapper.xml`); an annotated method stays on its interface, its message marked "· SQL".
 *
 * A message on its way to a listener (phase 7c) is a dashed arrow that says "by message, Kafka orders". One sent to no listener
 * that is known is a line in the sender's box, or a note beside the sender.
 */
object MermaidGenerator {

    /** Participants in one sequence diagram, the Client included: wider diagrams don't fit a tool window. */
    const val MAX_PARTICIPANTS = 5

    /** Arrows and characters in one flowchart: Mermaid refuses more than 500 and 50,000, and draws an error instead (phase 7j). */
    const val MAX_ARROWS = 490
    const val MAX_TEXT = 49_000

    private const val CLIENT = ""

    /** Fixed text colours so the boxes read the same on a light and a dark page. */
    private val BOX_STYLE = linkedMapOf(
        "added" to "fill:#DCF3E2,stroke:#2E9E4F,color:#12361E",
        "modified" to "fill:#FFEFD1,stroke:#C98500,color:#3D2A00",
        "signature" to "fill:#FCE1DE,stroke:#CF4338,color:#3F0F0B",
        "deleted" to "fill:#E9E9E9,stroke:#7A7A7A,color:#333333,stroke-dasharray:2 2",
        "outside" to "fill:#ECEFF3,stroke:#8A93A0,color:#454D59,stroke-dasharray:4 3",
        // A neutral style of its own: Flow Lens's default box has a red border, close to "Signature changed" red
        "unchanged" to "fill:#F6F8FA,stroke:#8C959F,color:#24292F",
        // A method only a call no longer made reaches (phase 4e-2): grey and dashed, as its arrow is
        "removed" to "fill:#FFFFFF,stroke:#8C959F,color:#57606A,stroke-dasharray:6 4",
    )

    private val LEGEND_LABELS = mapOf(
        "added" to "Added",
        "modified" to "Modified",
        "signature" to "Signature changed",
        "deleted" to "Deleted",
        "outside" to "Outside the project",
        "unchanged" to "Unchanged",
        "removed" to "No longer called",
    )

    /**
     * The arrow of a call no longer made: Mermaid's dotted line, in the "removed" box's grey. No label colour: the label
     * sits on the theme's background (dark in Flow Lens's dark theme), so its text keeps the theme's colour.
     */
    private const val REMOVED_LINK = "stroke:#8C959F"

    private const val REMOVED_BOX = "removed"

    /**
     * What each box colour means, in the order the Diagram tab lists them, read from the styles the boxes use; then the
     * SQL step's cylinder, in the unchanged box's colours, since its colour comes from its change.
     */
    val LEGEND: List<LegendEntry> = BOX_STYLE.map { (name, style) ->
        fun part(key: String) = style.split(',').first { it.startsWith("$key:") }.substringAfter(':')
        LegendEntry(LEGEND_LABELS.getValue(name), part("fill"), part("stroke"), "stroke-dasharray" in style)
    }.let { boxes ->
        val unchanged = boxes.single { it.label == LEGEND_LABELS.getValue(UNCHANGED) }
        boxes + LegendEntry("SQL statement", unchanged.fill, unchanged.stroke, dashed = false, shape = LegendShape.CYLINDER)
    }

    /** See-through bands, so they work on both themes. */
    internal val BAND = mapOf(
        ChangeKind.ADDED to "rgba(46, 158, 79, 0.16)",
        ChangeKind.MODIFIED to "rgba(201, 133, 0, 0.18)",
        ChangeKind.SIGNATURE_CHANGED to "rgba(207, 67, 56, 0.16)",
        ChangeKind.DELETED to "rgba(122, 122, 122, 0.16)",
    )

    /**
     * [conditions] (phase 7d): the arrow of a call that runs only under a condition says it, and calls of one method under
     * different conditions have an arrow each, up to [Arrows.APART]. Off: one plain arrow for each pair of methods.
     *
     * A flow too big for Mermaid is cut ([fitting]), and a box says how many calls are left out.
     */
    fun flowchart(flow: Flow, showSimpleCalls: Boolean = false, changedPathsOnly: Boolean = false, conditions: Boolean = true): Diagram {
        val view = shown(flow, showSimpleCalls, changedPathsOnly)
        var arrows = MAX_ARROWS
        while (true) {
            val (root, left) = fitting(view.root, arrows, conditions)
            val diagram = flowchart(flow, view, root, left, conditions)
            if (diagram.source.length <= MAX_TEXT || arrows <= 1) return diagram
            arrows = minOf(arrows - 1, arrows * MAX_TEXT / diagram.source.length)
        }
    }

    /**
     * [root] with as many of its calls as [room] arrows can show, and how many calls that leaves out: the ways to a changed
     * method first, then the others; of both, what is nearest the entry point.
     */
    private fun fitting(root: FlowStep, room: Int, conditions: Boolean): Pair<FlowStep, Int> {
        val leads = IdentityHashMap<FlowStep, Boolean>()
        val all = HashSet<Pair<String, String>>()
        var needed = 1 // the entry point's own arrow
        fun arrows(step: FlowStep) = if (conditions) Arrows.apart(step.under).size else 1
        fun look(step: FlowStep): Boolean {
            val below = step.children.map { child ->
                if (all.add(step.method.key to child.method.key)) needed += arrows(child)
                look(child)
            }
            return (step.change != null || step.removed.isNotEmpty() || true in below).also { leads[step] = it }
        }
        look(root)
        val gone = HashSet<Pair<String, String>>()
        fun removed(step: FlowStep) {
            step.removed.mapTo(gone) { step.method.key to it.target.key }
            step.children.forEach(::removed)
        }
        removed(root)
        needed += gone.size
        if (needed <= room) return root to 0

        val kept = HashSet<Pair<String, String>>()
        var used = 1 + gone.size
        for (changesOnly in listOf(true, false)) {
            val queue = ArrayDeque(listOf(root))
            while (queue.isNotEmpty()) {
                val step = queue.removeFirst()
                for (child in step.children) {
                    if (changesOnly && !leads.getValue(child)) continue
                    val call = step.method.key to child.method.key
                    if (call !in kept) {
                        if (used + arrows(child) > room) continue
                        used += arrows(child)
                        kept += call
                    }
                    queue += child
                }
            }
        }
        fun cut(step: FlowStep): FlowStep = step.copy(children = step.children.filter { (step.method.key to it.method.key) in kept }.map(::cut))
        return cut(root) to all.size - kept.size
    }

    private fun flowchart(flow: Flow, view: Shown, root: FlowStep, left: Int, conditions: Boolean): Diagram {
        val ids = LinkedHashMap<String, String>()
        val boxes = ArrayList<FlowStep>()
        val calls = LinkedHashMap<Pair<String, String>, LinkedHashSet<List<Condition>>>()
        val sent = HashMap<Pair<String, String>, MessageName>()
        val boundaries = HashMap<Pair<String, String>, MutableList<Boundary>>()

        fun id(step: FlowStep): String = ids.getOrPut(step.method.key) {
            boxes += step
            "n${boxes.size}"
        }

        fun visit(step: FlowStep) {
            val from = id(step)
            for (child in step.children) {
                calls.getOrPut(from to id(child)) { LinkedHashSet() } += child.under
                child.byMessage?.let { sent[from to id(child)] = it }
                boundaries.getOrPut(from to id(child)) { ArrayList() } += child.boundary
                visit(child)
            }
        }
        visit(root)

        // Calls no longer made, after the calls made: to the method's own box when the flow still reaches it, else to a
        // box of its own (Deleted when the branch deleted it). "Reaches" means the whole flow: with "Changed paths only" a
        // method still called on a path left out is drawn plain, not as "no longer called"
        val removedOnly = HashSet<String>()
        val gone = LinkedHashSet<Pair<String, String>>()
        fun visitRemoved(step: FlowStep) {
            step.removed.forEach { call ->
                val target = view.drawnAs(call.target)
                if (target.key !in view.whole) removedOnly += target.key
                gone += ids.getValue(step.method.key) to id(FlowStep(target, ChangeKind.DELETED.takeIf { call.deleted }, emptyList()))
            }
            step.children.forEach(::visitRemoved)
        }
        visitRemoved(root)

        val lines = arrayListOf("flowchart TD", """  ep(["${escape(flow.entryPoint.label)}"])""")
        boxes.forEach { step ->
            val second = view.ownChange(step)?.label
                ?: if (step.method.key in removedOnly) "no longer called" else if (step.method.outsideProject) "outside this project" else null
            val text = listOfNotNull(step.method.display, second, view.declared[step.method.key]) + step.sends.flatMap(::sendsTo)
            lines += "  " + box(ids.getValue(step.method.key), text, step.method.sql)
        }
        val arrows = Arrows()
        arrows.add("ep", ids.getValue(root.method.key), boundary = root.boundary)
        calls.forEach { (ends, under) ->
            val boundary = Boundaries.either(boundaries.getValue(ends))
            (if (conditions) Arrows.apart(under) else listOf(emptyList())).forEach { arrows.add(ends.first, ends.second, it, message = sent[ends], boundary = boundary) }
        }
        val made = arrows.lines.size
        gone.forEach { (from, to) -> arrows.add(from, to, note = "no longer", dotted = true) }
        lines += arrows.lines
        // linkStyle counts arrows in the order written, from 0: ep's arrow, the calls made, then these
        if (gone.isNotEmpty()) lines += "  linkStyle ${(made until made + gone.size).joinToString(",")} $REMOVED_LINK"

        // The entry oval is the request coming in, not a method this branch changed
        val byStyle = LinkedHashMap<String, MutableList<String>>()
        byStyle.getOrPut(UNCHANGED) { ArrayList() } += "ep"
        boxes.forEach { step ->
            val style = if (step.method.key in removedOnly && step.change == null) REMOVED_BOX else styleOf(step.change, step.method.outsideProject)
            byStyle.getOrPut(style) { ArrayList() } += ids.getValue(step.method.key)
        }
        if (left > 0) {
            lines += "  " + box("more", listOf("$left more ${if (left == 1) "call isn't" else "calls aren't"} drawn:", "a diagram holds $MAX_ARROWS arrows"), sql = false)
            byStyle.getOrPut(REMOVED_BOX) { ArrayList() } += "more"
        }
        lines += styles(byStyle)

        val targets = LinkedHashMap<String, MethodNode>()
        targets["ep"] = root.method
        boxes.forEach { targets[ids.getValue(it.method.key)] = it.method }
        return Diagram(flow.entryPoint.label, DiagramKind.FLOWCHART, lines.joinToString("\n"), targets, view.aliases, arrows.tips)
    }

    fun sequence(flow: Flow, showSimpleCalls: Boolean = false, maxParticipants: Int = MAX_PARTICIPANTS, changedPathsOnly: Boolean = false): List<Diagram> {
        require(maxParticipants >= 2) { "a message needs room for two participants" }
        val view = shown(flow, showSimpleCalls, changedPathsOnly)
        val root = view.root

        fun message(from: MethodNode?, to: FlowStep, text: String) =
            Message(from, to.method, text, to.change, own = view.ownChange(to), declared = view.declared[to.method.key], sent = to.byMessage, boundary = to.boundary.words)

        val messages = arrayListOf(message(null, root, "${flow.entryPoint.label} → ${callName(root.method)}"))
        fun visit(step: FlowStep) {
            // The calls it no longer makes: a note beside it, right after the message into it (Flow Lens keeps a note with
            // the message above it)
            if (step.removed.isNotEmpty()) {
                val text = step.removed.joinToString(", ") { it.target.display + if (it.deleted) " (deleted)" else "" }
                messages += Message(step.method, step.method, "no longer calls $text", null, note = true)
            }
            step.sends.forEach { messages += Message(step.method, step.method, sendsTo(it).joinToString(" "), null, note = true, sent = it.message) }
            for (child in step.children) {
                messages += message(step.method, child, callName(child.method))
                visit(child)
            }
        }
        visit(root)

        val called = messages.flatMap { listOf(it.from, it.to) }.filterNotNull()
        // A mapper XML file is named by its file name, a class by its simple name (with its package where two clash)
        val names = participantNames(called.filterNot(::isXmlStatement).distinctBy(::classOf).associateBy(::classOf)) +
            called.filter(::isXmlStatement).associate { classOf(it) to xmlFileName(it) }
        val parts = ArrayList<List<Message>>()
        var current = ArrayList<Message>()
        var present = LinkedHashSet<String>()
        for (message in messages) {
            val ends = listOf(classOf(message.from), classOf(message.to)).distinct()
            if ((present + ends).size > maxParticipants && current.isNotEmpty()) {
                parts += current
                current = ArrayList()
                present = LinkedHashSet()
            }
            present += ends
            current += message
        }
        if (current.isNotEmpty()) parts += current

        var firstNumber = 1
        return parts.mapIndexed { index, part ->
            val title = if (parts.size == 1) flow.entryPoint.label else "${flow.entryPoint.label} · part ${index + 1} of ${parts.size}"
            sequencePart(title, part, firstNumber, root.method, names).copy(aliases = view.aliases).also { firstNumber += part.count { !it.note } }
        }
    }

    /**
     * One call: [from] is null for the Client's call into the entry point. A [note] (calls [from] no longer makes, or a message
     * to nobody known) is written beside [from] and isn't numbered. [sent]: not a call but this message. [boundary]: what changes on the way ([Boundary.words]). [change] colours its band; [own] is the change its label names (they
     * differ for an implementation drawn with its interface method, which [declared] names, phase 4i-3).
     */
    private data class Message(
        val from: MethodNode?,
        val to: MethodNode,
        val text: String,
        val change: ChangeKind?,
        val note: Boolean = false,
        val own: ChangeKind? = change,
        val declared: String? = null,
        val sent: MessageName? = null,
        val boundary: String = "",
    )

    /** What a message to no listener that is known says, in two lines. */
    internal fun sendsTo(send: UnlinkedSend): List<String> = listOf("${send.message.sends()}:", send.why)

    private fun sequencePart(title: String, messages: List<Message>, firstNumber: Int, entry: MethodNode, names: Map<String, String>): Diagram {
        val ids = LinkedHashMap<String, String>()
        val opens = LinkedHashMap<String, MethodNode>()
        fun id(method: MethodNode?): String {
            val cls = classOf(method)
            val id = ids.getOrPut(cls) { if (cls == CLIENT) "c" else "p${ids.keys.count { it != CLIENT } + 1}" }
            if (cls != CLIENT && method != null) opens.putIfAbsent(id, method)
            return id
        }

        val body = ArrayList<String>()
        messages.forEach { message ->
            if (message.note && message.sent != null) {
                body += "  Note right of ${id(message.from)}: ${escape(message.text)}"
                return@forEach
            }
            if (message.note) {
                body += "  rect ${BAND.getValue(ChangeKind.DELETED)}"
                body += "    Note right of ${id(message.from)}: ${escape(message.text)}"
                body += "  end"
                return@forEach
            }
            val arrow = "${id(message.from)}${if (message.sent != null) "-->>" else "->>"}${id(message.to)}: ${escape(message.text)}${suffix(message)}"
            val band = message.change?.let(BAND::get)
            if (band == null) {
                body += "  $arrow"
            } else {
                body += "  rect $band"
                body += "    $arrow"
                body += "  end"
            }
        }

        val lines = arrayListOf("sequenceDiagram", if (firstNumber == 1) "  autonumber" else "  autonumber $firstNumber")
        ids.forEach { (cls, id) ->
            lines += if (cls == CLIENT) "  actor c as Client" else "  participant $id as ${escape(names.getValue(cls))}"
        }
        lines += body

        val targets = LinkedHashMap<String, MethodNode>()
        if (CLIENT in ids) targets["c"] = entry
        targets.putAll(opens)
        messages.filterNot { it.note }.forEachIndexed { index, message -> targets["m${index + 1}"] = message.to }
        return Diagram(title, DiagramKind.SEQUENCE, lines.joinToString("\n"), targets)
    }

    /**
     * " · Modified", " · outside this project"; then " · SQL" for a method written with `@Select` (its XML file's name says
     * it for a statement); then, for an implementation drawn with its interface method, " · declared in Members: Added".
     */
    private fun suffix(message: Message): String = listOfNotNull(
        message.own?.label ?: "outside this project".takeIf { message.to.outsideProject },
        "SQL".takeIf { message.to.sql && !isXmlStatement(message.to) },
        message.declared,
        message.sent?.let(MessageName::by),
        message.boundary.ifEmpty { null },
    ).joinToString("") { " · ${escape(it)}" }

    /**
     * What a diagram of a flow draws ([root]), after "Show simple calls" and "Changed paths only", each interface method
     * merged with its only implementation ([Flow.implementations], phase 4i-3).
     *
     * @param whole the keys of the whole flow, before "Changed paths only": a call no longer made to a method still called
     *   elsewhere on the flow is drawn as that method, not as "no longer called", with the filter on or off
     * @param own an implementation's own change, by key, where the merged step carries its interface's (an unchanged
     *   implementation of a changed interface method is drawn in the interface's colour, and kept by "Changed paths only")
     * @param declared the line an implementation's box gets for its interface method: "declared in Members: Added"
     * @param aliases interface method → implementation, by key
     * @param implementations interface method's key → the implementation it is drawn as
     */
    private class Shown(
        val root: FlowStep,
        val whole: Set<String>,
        val own: Map<String, ChangeKind?>,
        val declared: Map<String, String>,
        val aliases: Map<String, String>,
        val implementations: Map<String, MethodNode> = emptyMap(),
    ) {
        fun ownChange(step: FlowStep): ChangeKind? = if (step.method.key in own) own[step.method.key] else step.change

        /** The method [method] is drawn as: its implementation's for an interface method drawn in that box. */
        fun drawnAs(method: MethodNode): MethodNode = implementations[method.key] ?: method
    }

    private fun shown(flow: Flow, showSimpleCalls: Boolean, changedPathsOnly: Boolean): Shown {
        val all = if (showSimpleCalls) flow.root else flow.root.withoutSimpleCalls()
        val steps = LinkedHashMap<String, FlowStep>() // the first step of each key
        all.visitAll { steps.putIfAbsent(it.method.key, it) }
        // Both still drawn after the filter for simple calls (which keeps a changed method, but can leave out an unchanged
        // implementation that only returns a field: then the interface method keeps its own box)
        val merge = flow.implementations.filter { (declared, implementation) -> declared in steps && implementation in steps }
        if (merge.isEmpty()) return Shown(if (changedPathsOnly) all.changedPathsOnly() else all, steps.keys, emptyMap(), emptyMap(), emptyMap())

        // implementation → its interface method's step (the first, if it implements two)
        val declaredBy = LinkedHashMap<String, FlowStep>()
        merge.forEach { (declared, implementation) -> declaredBy.putIfAbsent(implementation, steps.getValue(declared)) }
        val own = declaredBy.keys.associateWith { steps.getValue(it).change }
        fun change(implementation: String): ChangeKind? = own[implementation] ?: declaredBy.getValue(implementation).change

        fun merged(step: FlowStep): FlowStep {
            // The step itself too: a controller has the interface method that carries its mapping under it (phase 6b)
            val siblings = step.children.map { it.method.key }.toSet() + step.method.key
            // An interface method called beside its implementation adds nothing: its children (none: it has no body) go there
            val dropped = step.children.filter { merge[it.method.key] in siblings }
            val children = step.children.filterNot { it.method.key in merge && merge.getValue(it.method.key) in siblings }.map { child ->
                val implementation = merge[child.method.key]
                when {
                    implementation != null -> child.copy(method = steps.getValue(implementation).method, change = change(implementation))
                    child.method.key in declaredBy -> {
                        val more = dropped.filter { merge[it.method.key] == child.method.key }.flatMap { it.children }
                            .filter { extra -> child.children.none { it.method.key == extra.method.key } }
                        child.copy(change = change(child.method.key), children = child.children + more)
                    }
                    else -> child
                }
            }
            return step.copy(change = if (step.method.key in declaredBy) change(step.method.key) else step.change, children = children.map(::merged))
        }

        val whole = merged(all)
        val declared = declaredBy.mapValues { (_, step) ->
            "declared in ${step.method.display.substringBeforeLast('.')}: ${step.change?.label ?: "unchanged"}"
        }
        val drawnAs = merge.mapValues { (_, implementation) -> steps.getValue(implementation).method }
        return Shown(if (changedPathsOnly) whole.changedPathsOnly() else whole, steps.keys - merge.keys, own, declared, merge, drawnAs)
    }

    /** The arrows of a flowchart, in the order written, and the whole text of each one's conditions (phase 7d). */
    internal class Arrows {

        val lines = ArrayList<String>()

        /** By the arrow's id: [Diagram.tips]. */
        val tips = LinkedHashMap<String, String>()

        private val between = HashMap<Pair<String, String>, Int>()

        /** Adds an arrow for a call that runs [under] these conditions, and returns the id Mermaid gives it. [note]: "RPC", "no longer". A [message] is dotted. [boundary]: what changes on the way (phase 8d). */
        fun add(from: String, to: String, under: List<Condition> = emptyList(), note: String? = null, dotted: Boolean = false, message: MessageName? = null, boundary: Boundary = Boundary.NOTHING): String {
            // 0 for the first between two boxes, then 2, 3, …
            val before = between.merge(from to to, 1, Int::plus)!! - 1
            val id = "L_${from}_${to}_${if (before == 0) 0 else before + 1}"
            val label = when {
                under.isEmpty() && message == null && boundary.words.isEmpty() -> note?.let { "|$it|" }.orEmpty()
                else -> "|\"${BlockLabels.wrap(listOfNotNull(Conditions.short(under).ifEmpty { null }, note, message?.let(MessageName::by), boundary.shown).joinToString(" · "), ROOM).joinToString("<br>", transform = ::escapeCode)}\"|"
            }
            lines += "  $from ${if (dotted || message != null) "-.->" else "-->"}$label $to"
            listOfNotNull(Conditions.full(under).ifEmpty { null }, message?.let(MessageName::by), boundary.shown?.let { it + if (boundary.why.isEmpty()) "" else ": ${boundary.why}" }).takeIf { it.isNotEmpty() }?.let { tips[id] = it.joinToString("\n") }
            return id
        }

        companion object {
            /** Calls of one method under more different conditions than this share one arrow, so a big diagram stays readable. */
            const val APART = 3

            /** The widest line of a label, as [BlockLabels] measures (16 px; an arrow's label is drawn in 14 px, 170 px wide). */
            private const val ROOM = 194.0

            /** The conditions of each arrow between two boxes: one for each different set in [under], or one for all of them. */
            fun apart(under: Collection<List<Condition>>): List<List<Condition>> {
                val different = under.distinctBy(Conditions::full)
                return if (different.size <= APART) different.ifEmpty { listOf(emptyList()) } else listOf(Conditions.together(different))
            }
        }
    }

    internal const val UNCHANGED = "unchanged"

    /** A flowchart's box with its lines of [text]. Mermaid's `[( )]` is a cylinder, the usual sign for a database. */
    internal fun box(id: String, text: List<String>, sql: Boolean): String {
        val label = "\"${text.joinToString("<br>", transform = ::escape)}\""
        return id + if (sql) "[($label)]" else "[$label]"
    }

    /** The lines that colour a flowchart's boxes, from the ids of each style ([styleOf]). */
    internal fun styles(byStyle: Map<String, List<String>>): List<String> =
        BOX_STYLE.filterKeys(byStyle::containsKey).map { (name, style) -> "  classDef $name $style" } +
            BOX_STYLE.keys.mapNotNull { name -> byStyle[name]?.let { ids -> "  class ${ids.joinToString(",")} $name" } }

    internal fun styleOf(change: ChangeKind?, outsideProject: Boolean): String = when (change) {
        ChangeKind.ADDED -> "added"
        ChangeKind.MODIFIED -> "modified"
        ChangeKind.SIGNATURE_CHANGED -> "signature"
        ChangeKind.DELETED -> "deleted"
        ChangeKind.MECHANICAL, null -> if (outsideProject) "outside" else UNCHANGED
    }

    /**
     * The participant a method's message goes to: its class by full name (from its key,
     * `shop.order.OrderService#placeOrder(Order)`), or for a mapper XML statement its XML file (phase 4f rule 4).
     */
    private fun classOf(method: MethodNode?): String = when {
        method == null -> CLIENT
        isXmlStatement(method) -> XML + (method.filePath ?: method.key.substringBefore('#'))
        else -> method.key.substringBefore('#')
    }

    /** Starts the participant key of a mapper XML file, so it can't be taken for a class. */
    private const val XML = "xml:"

    private fun isXmlStatement(method: MethodNode): Boolean = method.sql && MapperStatements.isKey(method.key)

    /** `ClusterMapper.xml`: the statement's file name, or, with no path, its namespace's class name and `.xml`. */
    private fun xmlFileName(statement: MethodNode): String =
        statement.filePath?.replace('\\', '/')?.substringAfterLast('/') ?: "${statement.key.substringBefore('#').substringAfterLast('.')}.xml"

    /**
     * Participant names for classes given by full name, each with the first method of it in the picture: the simple name, with
     * the package added where two share one. A class without a full name (an anonymous one, an enum constant's, one inside a method)
     * comes with a key instead, `shop.Rules$@380`: it is named as its methods' boxes are ("anonymous Rule", "Size.SMALL",
     * "Late"), and where two share that, the class around it and the line are added (phase 7p).
     */
    internal fun participantNames(classes: Map<String, MethodNode?>): Map<String, String> {
        val names = classes.mapValues { (key, method) ->
            if ('@' in key && method != null) method.display.removePrefix("new ").substringBeforeLast('.') else key.substringAfterLast('.')
        }
        val shared = names.values.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
        return names.mapValues { (key, name) ->
            when {
                name !in shared -> name
                '@' in key -> "$name (${key.substringBefore('$').substringAfterLast('.')}${classes[key]?.line?.let { ", line ${it + 1}" }.orEmpty()})"
                '.' in key -> "$name (${key.substringBeforeLast('.')})"
                else -> name
            }
        }
    }

    /**
     * `placeOrder` for OrderService.placeOrder, `new DiscountPolicy` for a constructor, `select findOpen` for the statement
     * "OrderMapper: select findOpen".
     */
    internal fun callName(method: MethodNode): String = when {
        isXmlStatement(method) -> method.display.substringAfter(": ")
        method.display.startsWith("new ") -> method.display
        else -> method.display.substringAfterLast('.')
    }

    /**
     * [text], a piece of the repository's code, for a flowchart's label. Beyond [escape]: `&` would start an HTML code, a `\n`
     * in a string would break the line, `$$` start a formula, `%%` a comment and `fa:fa-` an icon.
     */
    internal fun escapeCode(text: String): String = text.split('&').joinToString("#amp;") { part ->
        escape(part).replace("\\", "#92;").replace("$", "#36;").replace("%", "#37;").replace(":fa-", "#58;fa-")
    }

    /**
     * Mermaid's entity codes for the characters that mean something in its text (`"` ends a label, `;` a statement,
     * `#` starts a code) or in an HTML label (`<`, `>`). One pass, so a code's own `#` and `;` aren't escaped again. A line
     * break becomes a space: it would end the statement, and what follows could be one of its own.
     */
    fun escape(text: String): String = buildString {
        text.forEach { ch ->
            append(
                when (ch) {
                    '#' -> "#35;"
                    '"' -> "#quot;"
                    ';' -> "#59;"
                    '<' -> "#lt;"
                    '>' -> "#gt;"
                    '\n', '\r', '\u0085', '\u2028', '\u2029' -> " "
                    else -> ch.toString()
                },
            )
        }
    }
}

/** What "Copy as Mermaid" puts on the clipboard. */
object MermaidText {

    /**
     * One part as plain Mermaid text, which Flow Lens and the Mermaid Live Editor take as is. A split diagram can't be one
     * Mermaid text, so its parts become Markdown: a heading and a `mermaid` block each (GitHub draws those, and Flow Lens
     * opens a saved .md file with them as a list).
     */
    fun sequence(parts: List<Diagram>): String = parts.singleOrNull()?.source
        ?: parts.joinToString("\n") { "### ${it.title}\n\n```mermaid\n${it.source}\n```\n" }
}
