package io.github.ravivarmachaluvadi.reviewbuddy.diagram

import io.github.ravivarmachaluvadi.reviewbuddy.graph.MethodNode
import java.nio.file.Path

/** What the reviewer did in Flow Lens: double-clicked something, or took one step of a walk (← →). */
enum class DiagramAction { OPEN, WALK }

/**
 * One report from Flow Lens: a box ([node]: `ep`, `n1`… or a sequence participant `c`, `p1`…), a flowchart arrow ([edge],
 * from [from] to [to]) or a sequence message ([message], 1 = the first one written in the part, from [from] to [to]).
 */
data class DiagramHit(
    val action: DiagramAction,
    val node: String? = null,
    val edge: String? = null,
    val message: Int? = null,
    val from: String? = null,
    val to: String? = null,
)

/**
 * For a diagram that is built step by step (phase 9): its newest step, a message `m3` or an arrow `L_n1_n2_0`, or null before
 * the first. Flow Lens lights it and brings it into view.
 */
data class DiagramStep(val newest: String?)

/** What the caret lights on the diagram: a flowchart box, or a sequence message by its number in the part. */
sealed interface DiagramSelection {
    data class Box(val id: String) : DiagramSelection
    data class Message(val index: Int) : DiagramSelection
}

/**
 * The plain-text half of the Diagram tab's link with Flow Lens, kept apart from the browser so it can be tested:
 * - the messages Flow Lens sends through the IDE's JavaScript call, one line of tab-separated fields:
 *   `open|walk`, `node|edge|message`, then the id (or message number), then for an arrow or message its two ends;
 * - the method each report opens, using the id → method map [MermaidGenerator] made with the diagram;
 * - the reverse, the box or message the caret lights;
 * - the JavaScript the tab runs, with every text handed in as a safe string literal.
 */
object DiagramBridge {

    private const val TAB = '\t'

    /** What the page sends when it has finished a drawing ([loadScript]), also one it couldn't draw. */
    const val DRAWN = "drawn"

    /**
     * Shows the whole condition of an arrow while the mouse is on it or its label, from `window.reviewBuddyTips` (the arrow's
     * id → the text). A box of its own rather than a `title`: it keeps the lines, and it isn't part of the picture when that is
     * saved as SVG or PNG. The text is set as text, never as HTML.
     */
    val TIPS_SCRIPT: String = """
        (function () {
          var box = null;
          function hide() { if (box) box.style.display = 'none'; }
          document.addEventListener('mousemove', function (e) {
            var on = e.buttons === 0 && e.target.closest && e.target.closest('[data-fl-edge]');
            var tip = on && Object.prototype.hasOwnProperty.call(window.reviewBuddyTips || {}, on.getAttribute('data-fl-edge')) && window.reviewBuddyTips[on.getAttribute('data-fl-edge')];
            if (!tip) return hide();
            if (!box) {
              box = document.body.appendChild(document.createElement('div'));
              box.id = 'reviewBuddyTip';
              box.setAttribute('role', 'tooltip');
              box.style.cssText = 'position:fixed;z-index:99999;pointer-events:none;box-sizing:border-box;max-width:min(560px,96vw);max-height:70vh;overflow:hidden;' +
                'padding:6px 9px;border-radius:6px;background:#1F2937;color:#F9FAFB;border:1px solid #6B7280;font:13px/1.45 Consolas,Menlo,monospace;white-space:pre-wrap;overflow-wrap:anywhere';
            }
            box.textContent = tip;
            box.style.display = 'block';
            box.style.left = Math.max(4, Math.min(e.clientX + 14, window.innerWidth - box.offsetWidth - 4)) + 'px';
            box.style.top = (e.clientY + 18 + box.offsetHeight > window.innerHeight ? Math.max(4, e.clientY - 12 - box.offsetHeight) : e.clientY + 18) + 'px';
          }, true);
          ['mousedown', 'wheel', 'keydown', 'mouseleave'].forEach(function (name) { document.addEventListener(name, hide, {capture: true, passive: true}); });
        })();
    """.trimIndent()

    /** Hands the page the texts [TIPS_SCRIPT] shows. An empty map takes the last diagram's away. */
    fun tipsScript(tips: Map<String, String>): String =
        "window.reviewBuddyTips = " + tips.entries.joinToString(", ", "{", "}") { (id, text) -> jsString(id) + ": " + jsString(text) } + ";"

    /** Right and Left in a diagram built step by step (phase 9): Next and Back. Null: the message says something else. */
    fun stepPress(message: String): StepPress? = when (message) {
        "step${TAB}next" -> StepPress.Next
        "step${TAB}back" -> StepPress.Back
        else -> null
    }

    fun parse(message: String): DiagramHit? {
        val fields = message.split(TAB)
        val action = when (fields.getOrNull(0)) {
            "open" -> DiagramAction.OPEN
            "walk" -> DiagramAction.WALK
            else -> return null
        }
        val id = fields.getOrNull(2)?.takeIf { it.isNotEmpty() } ?: return null
        return when (fields[1]) {
            "node" -> DiagramHit(action, node = id)
            "edge" -> if (fields.size < 5) null else DiagramHit(action, edge = id, from = fields[3], to = fields[4])
            "message" -> id.toIntOrNull()?.takeIf { fields.size >= 5 }?.let { DiagramHit(action, message = it, from = fields[3], to = fields[4]) }
            else -> null
        }
    }

    /** The method a report opens: a box's own method, or the method an arrow or message calls (its far end). */
    fun target(diagram: Diagram, hit: DiagramHit): MethodNode? = when {
        hit.node != null -> diagram.targets[hit.node]
        hit.message != null -> diagram.targets["m${hit.message}"]
        hit.edge != null -> hit.to?.let { diagram.targets[it] }
        else -> null
    }

    /**
     * Where the method with [methodKey] is on the diagram. Flowchart: its box (not the entry oval `ep`, which opens the same
     * method). Sequence: the first message that calls it. A method drawn in another's box ([Diagram.aliases]: an interface
     * method with its only implementation) is where that one is.
     */
    fun selection(diagram: Diagram, methodKey: String): DiagramSelection? {
        val key = diagram.aliases[methodKey] ?: methodKey
        return when (diagram.kind) {
            DiagramKind.FLOWCHART -> diagram.targets.entries
                .firstOrNull { (id, method) -> id.startsWith("n") && method.key == key }
                ?.let { DiagramSelection.Box(it.key) }
            DiagramKind.SEQUENCE -> diagram.targets.entries
                .filter { (id, _) -> id.startsWith("m") }
                .firstOrNull { (_, method) -> method.key == key }
                ?.let { DiagramSelection.Message(it.key.removePrefix("m").toInt()) }
        }
    }

    /**
     * [text] as a JavaScript (and JSON) string literal. `<` and `>` are written as codes, so a `</script>` in a label can't
     * end a script block; U+2028 and U+2029 too, which older JavaScript reads as line ends.
     */
    fun jsString(text: String): String = buildString {
        append('"')
        text.forEach { ch ->
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '<' -> append("\\u003c")
                '>' -> append("\\u003e")
                '\u2028' -> append("\\u2028")
                '\u2029' -> append("\\u2029")
                else -> if (ch < ' ') append("\\u%04x".format(ch.code)) else append(ch)
            }
        }
        append('"')
    }

    /**
     * Whether [next] is [previous] drawn again (after an edit, a refresh or "Show simple calls"), which keeps the zoom and
     * position. The flowchart and the sequence diagram of a flow share a title, so the kind must match too.
     */
    fun keepsView(previous: Diagram?, next: Diagram): Boolean = previous != null && previous.title == next.title && previous.kind == next.kind

    /** Draws [source] and then sends [DRAWN]; [keepView] keeps the zoom and position, for a redraw of the same diagram. [tips]: [Diagram.tips]. */
    fun loadScript(source: String, keepView: Boolean, tips: Map<String, String> = emptyMap(), step: DiagramStep? = null): String =
        tipsScript(tips) + " FlowLens.load(${jsString(source)}, {keepView: $keepView${step?.let { ", step: ${it.newest?.let(::jsString)}" }.orEmpty()}}).then(window.reviewBuddyDrawn, window.reviewBuddyDrawn);"

    fun selectScript(selection: DiagramSelection?): String = when (selection) {
        is DiagramSelection.Box -> "FlowLens.select(${jsString(selection.id)});"
        is DiagramSelection.Message -> "FlowLens.select({message: ${selection.index}});"
        null -> "FlowLens.select(null);"
    }

    /** Zooms by [factor] around a point of the page, one step of a pinch. It may come before the page has loaded. */
    fun pinchScript(factor: Double, x: Int, y: Int): String = "window.FlowLens && FlowLens.pinch($factor, $x, $y);"

    fun themeScript(dark: Boolean): String = "FlowLens.theme(${jsString(if (dark) "dark" else "light")});"

    /**
     * Makes the browser paint the whole page again: the page is made a little less than opaque for two frames, which
     * Chromium can only show by painting all of it (no one sees 0.999). Phase 4j-2: after a theme switch the browser
     * sometimes painted only the diagram again; a resize would repaint, but asking for one at the same size may do nothing.
     */
    fun repaintScript(): String =
        "(function(){var s=document.documentElement.style;s.opacity='0.999';" +
            "requestAnimationFrame(function(){requestAnimationFrame(function(){s.opacity='';});});})();"

    /**
     * Tells Flow Lens to report double-clicks, walk steps, the keys for the next step and back, and finished drawings. [send] turns the name of a JavaScript variable holding the
     * message into code that hands it to the IDE (`JBCefJSQuery.inject`). Hovering an arrow shows its condition.
     */
    fun hookScript(send: (String) -> String): String = """
        (function () {
          if (!window.FlowLens) return;
          function report(action, info) {
            var id = info.kind === 'message' ? info.index : info.id;
            var fields = [action, info.kind, id];
            if (info.kind !== 'node') fields.push(info.from, info.to);
            var message = fields.join('\t');
            ${send("message")}
          }
          window.reviewBuddyDrawn = function () {
            var message = '$DRAWN';
            ${send("message")}
          };
          FlowLens.onOpen(function (info) { report('open', info); });
          FlowLens.onWalk(function (info) { report('walk', info); });
          FlowLens.onStep(function (where) {
            var message = 'step\t' + where;
            ${send("message")}
          });
        })();
    """.trimIndent() + "\n" + TIPS_SCRIPT
}

/** The Flow Lens page the plugin carries (`/web/flow-lens.html`), and what the Diagram tab does with it. */
object FlowLensPage {

    const val RESOURCE = "/web/flow-lens.html"

    private val LOCAL_SCHEMES = setOf("file", "data", "blob", "about")

    /**
     * The page with [source] written in as `window.FLOW_LENS_SOURCE`, which Flow Lens opens when it starts: the fallback's
     * "Open in browser". It goes just before the page's first script, so it runs before any of Flow Lens's own, and after
     * `<meta charset>`, which must stay near the top for the file to read as UTF-8. With [tips] the page also shows the arrows'
     * whole conditions on hover ([Diagram.tips]).
     */
    fun withSource(page: String, source: String, tips: Map<String, String> = emptyMap()): String {
        val head = page.indexOf("<head>")
        require(head >= 0) { "Flow Lens has no <head>: was it copied whole?" }
        val firstScript = page.indexOf("<script", head).takeIf { it >= 0 } ?: page.indexOf("</head>", head)
        require(firstScript >= 0) { "Flow Lens has no script and no </head> after its <head>" }
        val given = "<script>window.FLOW_LENS_SOURCE = ${DiagramBridge.jsString(source)};</script>" +
            if (tips.isEmpty()) "" else "<script>${DiagramBridge.tipsScript(tips)}\n${DiagramBridge.TIPS_SCRIPT}</script>"
        return page.substring(0, firstScript) + given + page.substring(firstScript)
    }

    /** The address of the page copied to [file], in embed mode with the IDE's theme. Spaces in the path are escaped. */
    fun url(file: Path, dark: Boolean): String = file.toUri().toString() + "?embed=1&theme=" + if (dark) "dark" else "light"

    /** Flow Lens is one file with everything inside it, so the page needs nothing but the file itself. */
    fun isLocal(url: String): Boolean {
        val colon = url.indexOf(':')
        return colon > 0 && url.substring(0, colon) in LOCAL_SCHEMES
    }
}
