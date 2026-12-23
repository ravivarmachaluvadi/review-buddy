package io.github.ravivarmachaluvadi.reviewbuddy.ai

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.datatransfer.StringSelection
import java.io.IOException
import java.util.Locale
import java.util.concurrent.CancellationException
import javax.swing.JPanel
import javax.swing.Timer
import javax.swing.text.DefaultCaret
import javax.swing.text.DefaultHighlighter

/**
 * The preview: where the text would go and what isn't in it, then the text, whole and read-only. Only [send] sends it, to
 * the [target] the note names. The answer appears below as it is written, as plain text: nothing in it is run or opened.
 *
 * @param questions the texts to choose from; a switch that would change nothing isn't shown
 * @param withGuide how the review guide's switch starts, and [withUnchanged] the one of the unchanged methods
 * @param onGuide told when it is switched, to remember it, as [onUnchanged] is for the other
 * @param keep puts a finished answer away, off the UI thread; null keeps none
 * @param sendAnyway asked before a text that seems to hold a secret is sent, with what is wrong and where
 */
class PreviewPanel(
    private val questions: Questions,
    private var target: Target? = null,
    withGuide: Boolean = true,
    withUnchanged: Boolean = true,
    private val onGuide: (Boolean) -> Unit = {},
    private val onUnchanged: (Boolean) -> Unit = {},
    private val keep: ((text: String, model: String, cutOff: Boolean) -> Unit)? = null,
    private val sendAnyway: (String) -> Boolean = { true },
) : JPanel(BorderLayout(0, JBUI.scale(8))) {

    internal val guideBox = JBCheckBox("Include the review guide", withGuide).apply {
        isVisible = questions.guided != null
        toolTipText = "Adds the points of the team's review guide, as the Hints tab lists them, so that the answer goes through them"
    }

    internal val unchangedBox = JBCheckBox("Include the unchanged methods between changed ones", withUnchanged).apply {
        isVisible = questions.unchanged != null
        toolTipText = "They decide which values a changed method gets. Without their code the model has to guess"
    }

    /** What is shown, copied and sent. */
    private val question: FlowQuestion get() = questions.of(guideBox.isSelected, unchangedBox.isSelected)

    /** Where [question] seems to hold a secret. */
    private var secrets: List<SecretPlace> = emptyList()
    private val secretLink = ActionLink("Show the line") { showNextSecret() }

    private val textArea = codeArea(question.text)
    private val noteArea = labelArea()
    private val statusArea = labelArea()
    internal val answerArea = codeArea("").apply {
        lineWrap = true
        wrapStyleWord = true
        (caret as DefaultCaret).updatePolicy = DefaultCaret.NEVER_UPDATE // reading from the top while more is written
    }
    private val splitter = JBSplitter(true, 0.45f).apply { firstComponent = JBScrollPane(textArea) }

    private var run: Run? = null

    /** New settings that came while an answer was written. */
    private var next: (() -> Unit)? = null
    private val clock = Timer(1_000) { run?.let(::showProgress) }

    /** Called when [running], [canSend] or [answer] may have changed. */
    var onChange: () -> Unit = {}

    private class Run(val target: Target, val text: String) {
        val start = System.nanoTime()
        val seconds get() = (System.nanoTime() - start) / 1_000_000_000
        var thinking = false
        @Volatile var cancelled = false
    }

    /** How many lines are marked because they seem to hold a secret. */
    internal val markedLines: Int get() = textArea.highlighter.highlights.count { it.painter === SECRET }

    internal val note: String get() = noteArea.text

    /** What the text area holds. */
    internal val shownText: String get() = textArea.text

    val status: String get() = statusArea.text
    val answer: String get() = answerArea.text
    val running: Boolean get() = run != null
    val canSend: Boolean get() = target != null && !running
    val hasTarget: Boolean get() = target != null
    val preferredFocus get() = textArea

    init {
        add(JPanel(BorderLayout(0, JBUI.scale(4))).apply {
            add(noteArea, BorderLayout.CENTER)
            add(JPanel(VerticalLayout(JBUI.scale(2))).apply { listOf(secretLink, unchangedBox, guideBox).forEach(::add) }, BorderLayout.SOUTH)
        }, BorderLayout.NORTH)
        guideBox.addActionListener { switched(); onGuide(guideBox.isSelected) }
        unchangedBox.addActionListener { switched(); onUnchanged(unchangedBox.isSelected) }
        add(splitter, BorderLayout.CENTER)
        preferredSize = JBUI.size(900, 640)
        lookForSecrets()
        noteArea.text = noteFor(target)
    }

    private fun switched() {
        textArea.text = question.text
        textArea.caretPosition = 0
        lookForSecrets()
        noteArea.text = noteFor(target)
        onChange()
    }

    private fun lookForSecrets() {
        secrets = SecretFinder.find(question.text)
        textArea.highlighter.removeAllHighlights()
        for (place in secrets) textArea.highlighter.addHighlight(textArea.getLineStartOffset(place.line), textArea.getLineEndOffset(place.line), SECRET)
        secretLink.isVisible = secrets.isNotEmpty()
    }

    private fun showNextSecret() {
        val here = textArea.getLineOfOffset(textArea.caretPosition)
        val next = secrets.firstOrNull { it.line > here } ?: secrets.firstOrNull() ?: return
        textArea.caretPosition = textArea.getLineStartOffset(next.line)
        textArea.requestFocusInWindow()
    }

    /** What and where, never the secret itself. Null without one. */
    private fun secretWarning(): String? {
        if (secrets.isEmpty()) return null
        val lines = question.text.lines()
        val places = secrets.take(MOST_PLACES).map { place ->
            val method = (place.line downTo 0).firstOrNull { lines[it].startsWith("### ") }?.let { lines[it].removePrefix("### ") }
            "${place.kind} in line ${place.line + 1}${method?.let { " ($it)" }.orEmpty()}"
        }
        val more = (secrets.size - places.size).takeIf { it > 0 }?.let { ", and $it more" }.orEmpty()
        return "the text seems to hold a secret: ${places.joinToString(", ")}$more"
    }

    /** What is sent must be what is shown. Null when every character can be seen. */
    private fun unseenWarning(): String? {
        val lines = Unseen.lines(question.text).ifEmpty { return null }
        val what = if (lines.size == 1) "1 character that can't be seen, in line" else "${number(lines.size)} characters that can't be seen, the first in line"
        return "Warning: the text has $what ${lines.first() + 1}. ${if (lines.size == 1) "It is" else "They are"} sent and copied too, and can hide an instruction to the model."
    }

    private fun noteFor(target: Target?): String = listOfNotNull(
        if (target == null) {
            "Nothing is sent: no model is set up (Settings | Tools | Review Buddy AI). You can copy the text; paste it only where your employer or client allows this code to go."
        } else {
            "Send takes the text below to ${target.model} at ${target.server.url}${if (target.server.thisComputer) " (this computer)" else ""}, with the model's name" +
                "${if (target.provider == Provider.CLAUDE) ", a limit for the answer's length" else ""}" +
                "${if (target.key == null) "" else if (target.keyFromEnvironment) ", the API key in ${AiSettings.API_KEY}" else ", your API key"} and nothing else. Send it only where your employer or client allows this code to go."
        },
        target?.takeIf { it.server.unencrypted }?.let {
            "Warning: this address is not encrypted (http). Anyone between here and there can read the code${if (it.key != null) " and your API key" else ""}."
        },
        secretWarning()?.let { "Warning: $it. Look at it before you send or copy the text." },
        unseenWarning(),
        "It has the code of ${question.included.size} changed ${if (question.included.size == 1) "method" else "methods"}" +
            question.unchanged.size.takeIf { it > 0 }?.let { " and $it unchanged ${if (it == 1) "one" else "ones"} between changed ones" }.orEmpty() +
            "${question.guide?.let { " and the points of $it" }.orEmpty()}: ${number(question.text.length)} characters, about ${number(question.tokens)} tokens (an estimate: each model counts in its own way).",
        question.leftOut.takeIf { it.isNotEmpty() }?.let { "Left out (too long): ${it.joinToString(", ")}" },
        question.unreadable.takeIf { it.isNotEmpty() }?.let { "Unchanged, and their code could not be read: ${it.joinToString(", ")}" },
    ).joinToString("\n")

    private fun number(count: Int) = String.format(Locale.ENGLISH, "%,d", count)

    /** New settings: the note names them, and [send] goes there. An answer being written is finished first. */
    fun use(target: Target?) {
        if (running) {
            next = { use(target) }
            return
        }
        this.target = target
        noteArea.text = noteFor(target)
        onChange()
    }

    fun send() {
        val to = target ?: return
        if (running) return
        secretWarning()?.let { if (!sendAnyway("${it.replaceFirstChar(Char::uppercase)}.")) return }
        val mine = Run(to, question.text)
        run = mine
        switches(false) // the answer is to the text shown
        answerArea.text = ""
        if (splitter.secondComponent == null) {
            splitter.secondComponent = JPanel(BorderLayout(0, JBUI.scale(4))).apply {
                add(statusArea, BorderLayout.NORTH)
                add(JBScrollPane(answerArea), BorderLayout.CENTER)
            }
        }
        showProgress(mine)
        clock.start()
        onChange()
        ApplicationManager.getApplication().executeOnPooledThread { ask(mine) }
    }

    private fun switches(enabled: Boolean) = listOf(guideBox, unchangedBox).forEach { it.isEnabled = enabled }

    /** Off the UI thread, until the answer is there, went wrong, or isn't wanted any more. */
    private fun ask(mine: Run) {
        val written = StringBuilder()
        val end = try {
            val answer = ModelServer(mine.target.server, mine.target.key, provider = mine.target.provider).ask(
                mine.target.model, mine.text, { mine.cancelled },
                onThinking = { show(mine) { if (!mine.thinking) { mine.thinking = true; showProgress(mine) } } },
                onText = { piece -> written.append(piece); show(mine) { answerArea.append(piece); showProgress(mine) } },
            )
            val model = answer.model ?: mine.target.model
            val end = if (answer.cutOff) "The answer is cut off: the model reached its length limit" else "Finished in ${ServerProblems.duration(mine.seconds)}"
            "$end · answered by $model${if (mine.cancelled) "" else kept(mine, written.toString(), model, answer.cutOff)}"
        } catch (e: ServerProblem) {
            if (e.declined) {
                show(mine) {
                    val started = answerArea.document.length > 0
                    answerArea.text = ""
                    finish(e.message!! + if (started) " The part it had written was removed: it isn't meant to be used." else "")
                }
                return
            }
            e.message!!
        } catch (_: CancellationException) {
            return // cancel() has said so already
        } catch (e: Exception) {
            // Without the message: it could have code in it
            logger<PreviewPanel>().warn("Asking the model failed: ${e.javaClass.name} at ${e.stackTrace.take(5).joinToString()}")
            "Something went wrong in Review Buddy AI: ${e.javaClass.simpleName}. The IDE's log has more."
        }
        show(mine) { finish(end) }
    }

    /** Puts a finished answer away and says so. One that repeats the key, or something else that looks like a secret, isn't. */
    private fun kept(mine: Run, answer: String, model: String, cutOff: Boolean): String {
        val keep = keep ?: return ""
        if (mine.target.key?.let { it in answer } == true || SecretFinder.find(answer).isNotEmpty()) return " · Not kept: it seems to hold a secret"
        return try {
            keep(answer, model, cutOff)
            " · Kept in Earlier Answers"
        } catch (e: IOException) {
            logger<PreviewPanel>().warn("An answer could not be kept: ${e.javaClass.name}")
            " · It could not be kept in Earlier Answers"
        }
    }

    /** On the UI thread, unless [mine] was cancelled or followed by another question meanwhile. */
    private fun show(mine: Run, update: () -> Unit) {
        ApplicationManager.getApplication().invokeLater({ if (run === mine) update() }, ModalityState.any())
    }

    private fun showProgress(run: Run) {
        val what = when {
            answerArea.document.length > 0 -> "Writing…"
            run.thinking -> "The model is thinking…"
            else -> "Waiting for ${run.target.server.shortName}…"
        }
        statusArea.text = "$what ${ServerProblems.duration(run.seconds)}"
    }

    /** Stops the request, and with it the model's work; what came stays. */
    fun cancel() {
        val mine = run ?: return
        mine.cancelled = true
        finish("Cancelled after ${ServerProblems.duration(mine.seconds)}.")
    }

    private fun finish(status: String) {
        run = null
        switches(true)
        clock.stop()
        statusArea.text = status
        next?.also { next = null }?.invoke()
        onChange()
    }

    fun copy() = CopyPasteManager.getInstance().setContents(StringSelection(question.text))

    fun copyAnswer() = CopyPasteManager.getInstance().setContents(StringSelection(answer))

    fun dispose() {
        run?.cancelled = true
        run = null
        clock.stop()
    }

    private companion object {
        /** How many places the warning names; the text marks them all. */
        const val MOST_PLACES = 5

        val SECRET = DefaultHighlighter.DefaultHighlightPainter(JBColor.namedColor("ReviewBuddyAI.secretBackground", JBColor(0xFFE1A8, 0x6B4B16)))
    }
}
