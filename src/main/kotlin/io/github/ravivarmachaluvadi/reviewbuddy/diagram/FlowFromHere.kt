package io.github.ravivarmachaluvadi.reviewbuddy.diagram

import com.intellij.openapi.project.Project
import com.intellij.psi.PsiMethod
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.graph.BlockKind
import io.github.ravivarmachaluvadi.reviewbuddy.graph.BlockSteps
import io.github.ravivarmachaluvadi.reviewbuddy.graph.Boundaries
import io.github.ravivarmachaluvadi.reviewbuddy.graph.Boundary
import io.github.ravivarmachaluvadi.reviewbuddy.graph.CallSequence
import io.github.ravivarmachaluvadi.reviewbuddy.graph.CallSequenceBuilder
import io.github.ravivarmachaluvadi.reviewbuddy.graph.CallSite
import io.github.ravivarmachaluvadi.reviewbuddy.graph.EntryPoint
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowStep
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowText
import io.github.ravivarmachaluvadi.reviewbuddy.graph.MessageName
import io.github.ravivarmachaluvadi.reviewbuddy.graph.MethodNode
import io.github.ravivarmachaluvadi.reviewbuddy.graph.NoEntryPoint
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SeqBlock
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SeqBranch
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SeqCall
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SeqEvent
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SeqSend
import io.github.ravivarmachaluvadi.reviewbuddy.graph.UnlinkedSend
import io.github.ravivarmachaluvadi.reviewbuddy.graph.sentBy
import io.github.ravivarmachaluvadi.reviewbuddy.graph.Way
import io.github.ravivarmachaluvadi.reviewbuddy.graph.Ways
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.byKey

/**
 * What "Flow from here" draws: how many levels of calls ([depth], 1 = only the calls the method itself makes), and which
 * kinds of call it leaves out. [simpleCalls] are getters, setters and builder steps ([io.github.ravivarmachaluvadi.reviewbuddy.graph.TrivialCalls],
 * the same rule as the Flows and Diagram tabs); [libraryCalls] are library methods called on the project's types.
 */
data class FromHereOptions(
    val depth: Int = CallSequenceBuilder.DEFAULT_DEPTH,
    val simpleCalls: Boolean = false,
    val libraryCalls: Boolean = true,
    val privateMethods: Boolean = true,
)

/**
 * The diagram, where each message's call (`m1`, `m2`, …) or each arrow's (`L_n1_n2_0`) is written, and the size line, e.g. "12 calls across 7 classes".
 *
 * @param root the calls drawn as a flow's steps (phase 5d): each under the method that makes it, in run order, once under
 *   the same parent, and without the blocks they are in
 */
data class FromHere(val diagram: Diagram, val callSites: Map<String, CallSite>, val size: String, val root: FlowStep)

/** Where a click on the "Flow from here" diagram takes the editor: a method, or the line where a call is written. */
sealed interface FromHerePlace {
    data class Method(val method: MethodNode) : FromHerePlace
    /** [column]: where on the line the called method's name starts; null opens the line on its first character. */
    data class Line(val filePath: String, val line: Int, val column: Int? = null) : FromHerePlace
}

/**
 * "Flow from here": a method's calls as a numbered sequence diagram, in the order they run ([CallSequenceBuilder]), or since
 * phase 7g the same calls as a flowchart. A [Way] to the method can be drawn in front of it: then a Client sends the
 * request (an entry point) and the call into the method says "picked method".
 *
 * - The method drawn from is the first participant (`p1`); each class it reaches is another. Every call is a message,
 *   numbered by `autonumber` in the order written, which is the order the calls run. There is no Client and no return
 *   arrow, so step 1 is the first call the method makes. A call to another server is a dashed arrow ending "· RPC"
 *   (phase 4i-1, [io.github.ravivarmachaluvadi.reviewbuddy.graph.ClientChains]).
 *   A message on its way to a listener (phase 7c) is dashed too, and ends "· by message, Kafka orders"; one sent to no
 *   listener that is known is a note beside the sender, or a line in its box.
 * - Blocks: `alt`, `opt` and `loop`, labelled with the code's own condition (cut at 48 characters). A branch with no
 *   calls isn't drawn (phase 4i-1); see [tidy].
 * - Filters ([FromHereOptions]): a hidden private method's own calls stay, since they come from the same class. A client
 *   chain's setup steps count as simple calls (phase 4i-1), so the chain draws as its last call. A method the branch
 *   changed is always shown, in the same colour band as the branch's diagrams, and so is a simple call with a change
 *   under it. A block left with no calls isn't drawn.
 * - Above [MAX_PARTICIPANTS] participants the least-used classes share one participant, "Others", and their messages
 *   name the class (`D.go`). A split, as the branch's sequence diagrams do, would cut through `alt` and `loop` blocks.
 * - [Diagram.targets]: `p1` opens the method drawn from, each other participant the first method called on it, and
 *   `m1`, `m2`, … the method each message calls; [FromHere.callSites] says where each message's call is written.
 */
object FlowFromHere {

    /** As in the branch's sequence diagrams. */
    const val MAX_PARTICIPANTS = MermaidGenerator.MAX_PARTICIPANTS

    /** Step by step (phase 9): only what was gone through is there, and no class may change into "Others" halfway. */
    const val MAX_IN_STEPS = 14

    /** With a way to the method in front of it (phase 7g), the Client not counted. */
    const val MAX_WITH_WAY = 7

    /** Arrows in a flowchart. */
    const val MAX_ARROWS = MermaidGenerator.MAX_ARROWS

    /** Says which method on a way is the one picked. */
    private const val PICKED = "picked method"

    private const val MORE = "more inside"

    /** The merged participant's key: not a class name, so no class can take its place. */
    private const val OTHERS = "<others>"

    private const val SHOWN_ENTRY_POINTS = 3

    /** Walks [method] and draws it. Inside a read action, in smart mode. */
    fun draw(project: Project, method: PsiMethod, options: FromHereOptions = FromHereOptions(), changes: Map<String, ChangeKind> = emptyMap()): FromHere =
        diagram(CallSequenceBuilder(project, options.depth).build(method), options, changes)

    fun diagram(
        sequence: CallSequence,
        options: FromHereOptions = FromHereOptions(),
        changes: Map<String, ChangeKind> = emptyMap(),
        maxParticipants: Int? = null,
        kind: DiagramKind = DiagramKind.SEQUENCE,
        way: Way? = null,
        conditions: Boolean = true,
    ): FromHere = diagram(sequence, options, changes, maxParticipants, kind, way, conditions, steps = false)

    /** The steps taken so far (phase 9): a call that does more, and wasn't gone into, says "more inside". */
    fun diagram(run: StepRun, options: FromHereOptions, changes: Map<String, ChangeKind>, kind: DiagramKind, way: Way? = null, conditions: Boolean = true): FromHere =
        diagram(run.sequence, options, changes, MAX_IN_STEPS, kind, way, conditions, steps = true)

    private fun diagram(
        sequence: CallSequence,
        options: FromHereOptions,
        changes: Map<String, ChangeKind>,
        maxParticipants: Int?,
        kind: DiagramKind,
        way: Way?,
        conditions: Boolean,
        steps: Boolean,
    ): FromHere {
        val changed = changes.filterValues { it != ChangeKind.MECHANICAL }
        val before = Boundaries.before(way?.entryPoint)
        val first = Boundaries.enter(before, if (way == null) sequence.entering else way.entering, null, way?.methods?.first() ?: sequence.start)
        val plain = if (steps) sequence.events else Filter(options, changed).apply(sequence.events)
        val events = Boundaries.mark(way?.let { onto(it, plain) } ?: plain, first.inside, way?.methods?.first() ?: sequence.start)
        val picked = if (way != null && way.methods.size > 1) pickedCall(events, way.methods.size) else null
        val own = picked?.inner ?: events
        // The method's own size and steps, whatever is drawn in front of it
        val ownCalls = ArrayList<SeqCall>().also { collect(own, it) }
        val classes = (listOf(CallSequenceBuilder.classOf(sequence.start)) + ownCalls.flatMap { listOf(it.callerClass, classOf(it)) }).distinct().size
        val drawing = Drawing(way?.methods?.first() ?: sequence.start, way?.entryPoint, picked, pickedFirst = way != null && picked == null, changed, first, steps)
        val (diagram, sites, merged, cut) = when (kind) {
            DiagramKind.SEQUENCE -> sequence(sequence.start, drawing, events, maxParticipants ?: if (way == null) MAX_PARTICIPANTS else MAX_WITH_WAY)
            DiagramKind.FLOWCHART -> flowchart(sequence.start, drawing, events, conditions)
        }
        val size = sizeLine(ownCalls.size, classes, merged, sequence.truncated) + (if (steps) "" else below(ownCalls, options.depth)) + if (cut) " · the flowchart stops at $MAX_ARROWS arrows" else ""
        return FromHere(diagram, sites, size, steps(sequence.start, listOf(own), changed, emptySet()).copy(boundary = picked?.boundary ?: first))
    }

    /**
     * What both kinds of drawing start with: the method [first] on it, the [entryPoint] in front of that, and which call is
     * the one into the method picked ([picked]; or [pickedFirst]: it is [first] itself). [boundary]: what changes on the way into [first].
     */
    private class Drawing(
        val first: MethodNode,
        val entryPoint: EntryPoint?,
        private val picked: SeqCall?,
        val pickedFirst: Boolean,
        val changed: Map<String, ChangeKind>,
        val boundary: Boundary,
        private val steps: Boolean,
    ) {
        /** What this call does isn't drawn, and can be gone into. */
        fun hasMore(call: SeqCall): Boolean = steps && call.more

        /** By identity: the method picked may call itself, and that is a call like any other. */
        fun isPicked(call: SeqCall): Boolean = call === picked
    }

    private data class Drawn(val diagram: Diagram, val sites: Map<String, CallSite>, val merged: List<String>, val cut: Boolean)

    /** [own], what the method does, inside the calls of [way] that lead to it. The filters don't touch the way. */
    private fun onto(way: Way, own: List<SeqEvent>): List<SeqEvent> =
        way.calls.indices.reversed().fold(own) { inner, i ->
            val call = way.calls[i]
            listOf(SeqCall(way.methods[i + 1], CallSequenceBuilder.classOf(way.methods[i]), call.site, isPrivate = false, recursive = false, inner, remote = call.remote, under = call.under, message = call.message, entering = call.entering))
        }

    /** The last call of a way through [methods] methods: each is alone in the one before it. */
    private fun pickedCall(events: List<SeqEvent>, methods: Int): SeqCall =
        generateSequence(events.single() as SeqCall) { it.inner.single() as SeqCall }.take(methods - 1).last()

    private fun sequence(start: MethodNode, drawing: Drawing, events: List<SeqEvent>, maxParticipants: Int): Drawn {
        require(maxParticipants >= 3) { "merging needs room for the method's class, one other and Others" }
        val changed = drawing.changed
        val calls = ArrayList<SeqCall>().also { collect(events, it) }
        val startClass = CallSequenceBuilder.classOf(drawing.first)
        val classes = LinkedHashSet<String>().apply {
            add(startClass)
            calls.forEach { add(it.callerClass); add(classOf(it)) }
        }
        val merged = merged(classes.toList(), calls, setOf(startClass, CallSequenceBuilder.classOf(start)), maxParticipants)
        fun slot(cls: String) = if (cls in merged) OTHERS else cls

        // Participants in the order they first take part, each opening the first method called on it
        val order = LinkedHashSet<String>().apply {
            add(startClass)
            calls.forEach { add(slot(it.callerClass)); add(slot(classOf(it))) }
        }
        val firstCalled = HashMap<String, MethodNode>().apply { put(startClass, drawing.first) }
        calls.forEach { firstCalled.putIfAbsent(slot(classOf(it)), it.method) }
        val ids = order.withIndex().associate { (i, slot) -> slot to "p${i + 1}" }
        val position = order.withIndex().associate { (i, slot) -> slot to i }
        val names = MermaidGenerator.participantNames(classes.filter { it !in merged }.associateWith { firstCalled[it] })

        val lines = arrayListOf("sequenceDiagram", "  autonumber")
        if (drawing.entryPoint != null) lines += "  actor c as Client"
        ids.forEach { (slot, id) -> lines += "  participant $id as ${if (slot == OTHERS) "Others" else MermaidGenerator.escape(names.getValue(slot))}" }
        val targets = LinkedHashMap<String, MethodNode>()
        if (drawing.entryPoint != null) targets["c"] = drawing.first
        ids.forEach { (slot, id) -> firstCalled[slot]?.let { targets[id] = it } }
        val sites = LinkedHashMap<String, CallSite>()

        var number = 0
        fun arrow(text: String, change: ChangeKind?, indent: String) {
            val band = change?.let(MermaidGenerator.BAND::get)
            if (band == null) {
                lines += indent + text
            } else {
                lines += "${indent}rect $band"
                lines += "$indent  $text"
                lines += "${indent}end"
            }
        }
        drawing.entryPoint?.let { entryPoint ->
            number++
            val change = changed[drawing.first.key]
            val text = MermaidGenerator.escape("${entryPoint.label} → ${MermaidGenerator.callName(drawing.first)}")
            arrow("c->>${ids.getValue(startClass)}: $text${pickedMark(drawing.pickedFirst)}${change?.let { " · ${it.label}" } ?: ""}${drawing.boundary.shown?.let { " · $it" }.orEmpty()}", change, "  ")
            targets["m$number"] = drawing.first
        }
        fun emit(list: List<SeqEvent>, indent: String) {
            for (event in list) {
                when (event) {
                    is SeqCall -> {
                        number++
                        val to = slot(classOf(event))
                        val name = if (to == OTHERS) event.method.display else MermaidGenerator.callName(event.method)
                        val change = changed[event.method.key]
                        // Mermaid's dotted arrow: a call to another server (phase 4i-1)
                        val line = if (event.remote || event.message != null) "-->>" else "->>"
                        arrow("${ids.getValue(slot(event.callerClass))}$line${ids.getValue(to)}: ${MermaidGenerator.escape(name)}${pickedMark(drawing.isPicked(event))}${suffix(event, change)}${if (drawing.hasMore(event)) " · $MORE" else ""}", change, indent)
                        targets["m$number"] = event.method
                        sites["m$number"] = event.site
                        if (event.inner.isNotEmpty()) {
                            // What the called method does sits in a bar on its class (phase 4i-2)
                            lines += "${indent}activate ${ids.getValue(to)}"
                            emit(event.inner, indent)
                            lines += "${indent}deactivate ${ids.getValue(to)}"
                        }
                    }
                    is SeqBlock -> {
                        // How many participants the block spans, from its leftmost to its rightmost: how wide Mermaid draws it
                        val drawnAt = ArrayList<SeqCall>().also { collect(listOf(event), it) }
                            .flatMap { listOf(position.getValue(slot(it.callerClass)), position.getValue(slot(classOf(it)))) }
                        val span = if (drawnAt.isEmpty()) 1 else drawnAt.max() - drawnAt.min() + 1
                        event.branches.forEachIndexed { i, branch ->
                            val keyword = if (i == 0) event.kind.name.lowercase() else "else"
                            lines += indent + "$keyword ${BlockLabels.text(blockLabel(branch.label), span)}".trimEnd()
                            emit(branch.events, "$indent  ")
                        }
                        lines += "${indent}end"
                    }
                    is SeqSend -> lines += "${indent}Note right of ${ids.getValue(slot(event.callerClass))}: ${MermaidGenerator.escape(MermaidGenerator.sendsTo(event.send).joinToString(" "))}"
                }
            }
        }
        emit(events, "  ")

        return Drawn(Diagram(start.display, DiagramKind.SEQUENCE, lines.joinToString("\n"), targets), sites, merged.toList(), cut = false)
    }

    /**
     * The same calls as a flowchart (phase 7g): a box for each method, and an arrow for every call, in the order of the
     * sequence diagram's messages. So a method called twice has two arrows, and Flow Lens gives both kinds the same numbers.
     * With [conditions] an arrow says when its call runs (phase 7d), as the sequence diagram's blocks do.
     */
    private fun flowchart(start: MethodNode, drawing: Drawing, events: List<SeqEvent>, conditions: Boolean): Drawn {
        val ids = LinkedHashMap<String, String>()
        val targets = LinkedHashMap<String, MethodNode>()
        val sites = LinkedHashMap<String, CallSite>()
        val arrows = MermaidGenerator.Arrows()
        val sends = HashMap<String, LinkedHashSet<UnlinkedSend>>()
        val more = HashSet<String>()
        var cut = false

        fun id(method: MethodNode): String = ids.getOrPut(method.key) { "n${ids.size + 1}".also { targets[it] = method } }
        fun emit(list: List<SeqEvent>, from: String) {
            for (event in list) {
                when (event) {
                    is SeqBlock -> event.branches.forEach { emit(it.events, from) }
                    is SeqCall -> {
                        if (arrows.lines.size == MAX_ARROWS) {
                            cut = true
                            return
                        }
                        val to = id(event.method)
                        val arrow = arrows.add(from, to, if (conditions) event.under else emptyList(), note = "RPC".takeIf { event.remote }, dotted = event.remote, message = event.message, boundary = event.boundary)
                        sites[arrow] = event.site
                        if (drawing.hasMore(event)) more += to else more -= to
                        emit(event.inner, to)
                    }
                    is SeqSend -> sends.getOrPut(from) { LinkedHashSet() } += event.send
                }
            }
        }

        val lines = arrayListOf("flowchart TD")
        drawing.entryPoint?.let {
            lines += "  ep([\"${MermaidGenerator.escape(it.label)}\"])"
            targets["ep"] = drawing.first
            arrows.add("ep", id(drawing.first), boundary = drawing.boundary)
        }
        emit(events, id(drawing.first))

        val byStyle = LinkedHashMap<String, MutableList<String>>()
        if (drawing.entryPoint != null) byStyle.getOrPut(MermaidGenerator.UNCHANGED) { ArrayList() } += "ep"
        val picked = ids[start.key].takeIf { drawing.entryPoint != null || drawing.first.key != start.key }
        for ((id, method) in targets) {
            if (id == "ep") continue
            val change = drawing.changed[method.key]
            val text = listOfNotNull(method.display, PICKED.takeIf { id == picked }, change?.label ?: "outside this project".takeIf { method.outsideProject }, MORE.takeIf { id in more }) + sends[id].orEmpty().flatMap(MermaidGenerator::sendsTo)
            lines += "  " + MermaidGenerator.box(id, text, method.sql)
            byStyle.getOrPut(MermaidGenerator.styleOf(change, method.outsideProject)) { ArrayList() } += id
        }
        lines += arrows.lines
        lines += MermaidGenerator.styles(byStyle)
        if (picked != null) lines += "  style $picked stroke-width:4px"
        return Drawn(Diagram(start.display, DiagramKind.FLOWCHART, lines.joinToString("\n"), targets, tips = arrows.tips), sites, emptyList(), cut)
    }

    /**
     * Where a click takes the editor. A double-click on a message opens the method it calls; a walk step (← →) opens the
     * line where the call is written, so walking reads the code in the order it runs. A participant opens the first method
     * called on it. A walk step whose call has no known line falls back to the method.
     */
    fun place(drawn: FromHere, hit: DiagramHit): FromHerePlace? {
        val method = DiagramBridge.target(drawn.diagram, hit) ?: return null
        if (hit.action == DiagramAction.WALK) {
            val site = drawn.callSites[hit.message?.let { "m$it" } ?: hit.edge]
            if (site?.filePath != null && site.line != null) return FromHerePlace.Line(site.filePath, site.line, site.column)
        }
        return FromHerePlace.Method(method)
    }

    /**
     * The step (in a flowchart: the box) the caret lights, null for none (the panel then clears the highlight, phase 4i-2):
     * - on a line ([filePath], 0-based [line]) with drawn calls: the call whose method name starts at or before the caret's
     *   [column] (phase 4i-2: two calls on one line); before every one of them, or with no column, the first step written
     *   on that line;
     * - else the first step that calls the method the caret is in ([methodKey]).
     */
    fun selection(drawn: FromHere, filePath: String?, line: Int?, methodKey: String?, column: Int? = null): DiagramSelection? {
        if (filePath != null && line != null) {
            val onLine = drawn.callSites.entries.filter { (_, site) -> site.filePath == filePath && site.line == line }
            val atCaret = column?.let { caret -> onLine.filter { (_, site) -> site.column != null && site.column <= caret }.maxByOrNull { it.value.column!! } }
            (atCaret ?: onLine.firstOrNull())?.let { (id, _) ->
                // `m3`, or an arrow's `L_n1_n2_0`: the box it goes to
                return if (drawn.diagram.kind == DiagramKind.SEQUENCE) DiagramSelection.Message(id.removePrefix("m").toInt()) else DiagramSelection.Box(id.split('_')[2])
            }
        }
        return methodKey?.let { DiagramBridge.selection(drawn.diagram, it) }
    }

    /** The branch's changed methods by key, for the change colours. Whitespace-only changes aren't coloured. */
    fun changesOf(map: ChangeMap): Map<String, ChangeKind> =
        map.files.flatMap { it.members }.filter { it.isMethod && it.kind != ChangeKind.MECHANICAL }.byKey { it }.mapValues { it.value.kind }

    /**
     * The line above the diagram, from the ways up ([io.github.ravivarmachaluvadi.reviewbuddy.graph.WayFinder]):
     * "Reached from POST /orders", "Entry point: POST /orders" (a listener's with who sends to it), or why no entry point reaches it, as the Flows tab says it.
     * While the project is being imported ([importing]) that isn't known yet.
     */
    fun reachedFrom(ways: Ways, isTest: Boolean = false, importing: Boolean = false): String {
        if (isTest) return "Test code, run by the test runner"
        val labels = ways.entryLabels
        if (ways.isEntry) return "Entry point: ${labels.first()}" + sentBy(ways.sentBy, ways.isEvent)?.let { " · $it" }.orEmpty()
        if (labels.isNotEmpty()) {
            val more = labels.size - SHOWN_ENTRY_POINTS
            return "Reached from " + labels.take(SHOWN_ENTRY_POINTS).joinToString(", ") + if (more > 0) " and $more more" else ""
        }
        if (importing) return FlowText.NOT_FOUND_YET
        return "${NoEntryPoint.NOT_REACHED}: ${ways.why}"
    }

    // ---- helpers ----

    private fun classOf(call: SeqCall): String = CallSequenceBuilder.classOf(call.method)

    /**
     * A block's label (a line of code) as Mermaid sequence text. Mermaid wraps a label to its block and hyphenates long
     * words; a code such as `#gt;` inside a word was cut by the hyphen and drawn as garbage. So no code sits inside a word:
     * - `"` is left alone: only flowchart labels need it coded;
     * - `->`, `>=` and `<=` become → ≥ ≤, and any other `<` or `>` a code standing as a word of its own;
     * - `;` and `#` (which end a label or start a code) become look-alikes needing no code: the Greek question mark
     *   U+037E and the full-width number sign U+FF03.
     */
    private fun blockLabel(text: String): String = text
        .replace("->", "→").replace(">=", "≥").replace("<=", "≤")
        .replace(";", "\u037E").replace("#", "\uFF03")
        .replace("<", " #lt; ").replace(">", " #gt; ")
        .replace(Regex(" {2,}"), " ").trim()

    /**
     * [method] with the calls it makes as steps. A method called more than once under one caller is one step, with what
     * each of its calls ([made]) does below it; a call back to one of the methods [above] isn't a step again.
     */
    private fun steps(method: MethodNode, made: List<List<SeqEvent>>, changes: Map<String, ChangeKind>, above: Set<String>): FlowStep {
        val here = above + method.key
        val calls = made.flatMap(::callsIn).filter { it.method.key !in here }.groupBy { it.method.key }.values
        return FlowStep(
            method,
            changes[method.key],
            calls.map { same -> steps(same.first().method, same.map { it.inner }, changes, here).copy(
                    byMessage = same.mapNotNull { it.message }.takeIf { it.size == same.size }?.reduce(MessageName::and), boundary = Boundaries.either(same.map { it.boundary }),
                )
            },
            sends = made.flatMap(::sendsIn).distinct(),
        )
    }

    /** The calls of [events] themselves, in blocks or not, without what they call in turn. */
    private fun callsIn(events: List<SeqEvent>): List<SeqCall> = events.flatMap { event ->
        when (event) {
            is SeqCall -> listOf(event)
            is SeqBlock -> event.branches.flatMap { callsIn(it.events) }
            is SeqSend -> emptyList()
        }
    }

    /** The same for the messages that go to no listener that is known. */
    private fun sendsIn(events: List<SeqEvent>): List<UnlinkedSend> = events.flatMap { event ->
        when (event) {
            is SeqCall -> emptyList()
            is SeqBlock -> event.branches.flatMap { sendsIn(it.events) }
            is SeqSend -> listOf(event.send)
        }
    }

    private fun collect(events: List<SeqEvent>, into: MutableList<SeqCall>) {
        for (event in events) {
            when (event) {
                is SeqCall -> {
                    into += event
                    collect(event.inner, into)
                }
                is SeqBlock -> event.branches.forEach { collect(it.events, into) }
                is SeqSend -> Unit
            }
        }
    }

    /**
     * The classes that share "Others" when there are more than [max]: all but the [ends] (the method's own class, and with a
     * way in front of it the class that starts) and, as far as there is room, the classes in the most messages (on a tie,
     * the one that takes part first).
     */
    private fun merged(classes: List<String>, calls: List<SeqCall>, ends: Set<String>, max: Int): Set<String> {
        if (classes.size <= max) return emptySet()
        val uses = HashMap<String, Int>()
        calls.forEach { call -> setOf(call.callerClass, classOf(call)).forEach { uses.merge(it, 1, Int::plus) } }
        val others = classes.filterNot { it in ends }
        val kept = others.sortedWith(compareByDescending<String> { uses[it] ?: 0 }.thenBy { others.indexOf(it) }).take(max - 1 - ends.size).toSet()
        return others.filterNot { it in kept }.toCollection(LinkedHashSet())
    }

    private fun pickedMark(picked: Boolean) = if (picked) " · $PICKED" else ""

    private fun suffix(call: SeqCall, change: ChangeKind?): String = when {
        change != null -> " · ${change.label}"
        call.recursive -> " · recursive, not expanded"
        call.method.outsideProject -> " · outside this project"
        else -> ""
    } + (if (call.remote) " · RPC" else "") + call.message?.let { " · ${MermaidGenerator.escape(it.by())}" }.orEmpty() + call.boundary.shown?.let { " · $it" }.orEmpty()

    /**
     * A block as drawn, once its branches with no calls are left out (phase 4i-1: "if the deadline passed: nothing; else
     * …" read wrong). Null when no branch has calls. One branch left makes it an `opt`; a bare `else` or `default` left
     * alone says what it skips ("unless deadline ≤ 0", "unless case 1"). The first branch of "one of these runs" keeps
     * saying so.
     */
    internal fun tidy(block: SeqBlock): SeqBlock? {
        val kept = block.branches.filter { it.events.isNotEmpty() }
        if (kept.isEmpty()) return null
        if (kept.size == block.branches.size) return block
        var first = kept.first()
        val oneOf = CallSequenceBuilder.ONE_OF
        if (block.branches.first().label.startsWith(oneOf) && !first.label.startsWith(oneOf)) first = first.copy(label = oneOf + first.label)
        if (kept.size == 1 && (first.label.isEmpty() || first.label == "default")) {
            val skipped = block.branches.filter { it.events.isEmpty() }.map { it.label.removePrefix("if ") }
            first = first.copy(label = CallSequenceBuilder.label("unless " + skipped.joinToString(" or ")))
        }
        val branches = listOf(first) + kept.drop(1)
        return SeqBlock(if (branches.size == 1 && block.kind == BlockKind.ALT) BlockKind.OPT else block.kind, branches)
    }

    /** What the chosen level leaves out, or nothing (phase 7k). */
    private fun below(calls: List<SeqCall>, level: Int): String = when (val methods = calls.filter { it.more }.distinctBy { it.method.key }.size) {
        0 -> ""
        1 -> " · 1 method calls more below level $level"
        else -> " · $methods methods call more below level $level"
    }

    private fun sizeLine(calls: Int, classes: Int, merged: List<String>, truncated: Boolean): String {
        if (calls == 0) return "No calls"
        val parts = arrayListOf("${count(calls, "call", "calls")} across ${count(classes, "class", "classes")}")
        if (merged.isNotEmpty()) {
            val simple = merged.map { it.substringAfterLast('.') }
            val listed = when {
                simple.size == 1 -> simple[0]
                simple.size <= 3 -> simple.dropLast(1).joinToString(", ") + " and " + simple.last()
                else -> simple.take(3).joinToString(", ") + " and ${simple.size - 3} more"
            }
            parts += "$listed drawn as Others"
        }
        if (truncated) parts += "stopped at ${CallSequenceBuilder.MAX_CALLS} calls"
        return parts.joinToString(" · ")
    }

    private fun count(n: Int, one: String, many: String) = "$n ${if (n == 1) one else many}"

    /** A walk for going through step by step ([CallSequenceBuilder.steps]), without what [options] hides. */
    internal fun visible(events: List<SeqEvent>, options: FromHereOptions, changes: Map<String, ChangeKind>): List<SeqEvent> =
        Filter(options, changes.filterValues { it != ChangeKind.MECHANICAL }).apply(events)

    /**
     * Leaves out what [options] hides, keeping anything the branch changed (and the calls that lead to it). A client
     * chain's setup step counts as a simple call (phase 4i-1), with what it calls in turn.
     */
    private class Filter(private val options: FromHereOptions, private val changes: Map<String, ChangeKind>) {

        fun apply(events: List<SeqEvent>): List<SeqEvent> = events.flatMap { event ->
            when (event) {
                is SeqCall -> {
                    val changedHere = event.method.key in changes
                    when {
                        event.method.outsideProject && !options.libraryCalls && !changedHere -> emptyList()
                        (event.method.trivial || event.setup) && !options.simpleCalls && !hasChange(event) -> emptyList()
                        event.isPrivate && !options.privateMethods && !changedHere -> apply(event.inner).let { inner -> event.entering?.let { Boundaries.through(it, inner) } ?: inner }.let { inner ->
                            // Step by step, a `return` in it leaves it, and not the method it is shown in
                            if (event.path.isEmpty() || inner.isEmpty()) inner else listOf(SeqBlock(BlockKind.SCOPE, listOf(SeqBranch("", inner)), BlockSteps(BlockSteps.METHOD)))
                        }
                        else -> listOf(event.copy(inner = apply(event.inner)))
                    }
                }
                is SeqBlock -> event.copy(branches = event.branches.map { it.copy(events = apply(it.events)) }).let { if (it.steps == null) listOfNotNull(tidy(it)) else listOf(it) }
                is SeqSend -> listOf(event)
            }
        }

        private fun hasChange(event: SeqEvent): Boolean = when (event) {
            is SeqCall -> event.method.key in changes || event.inner.any(::hasChange)
            is SeqBlock -> event.branches.any { branch -> branch.events.any(::hasChange) }
            is SeqSend -> false
        }
    }
}
