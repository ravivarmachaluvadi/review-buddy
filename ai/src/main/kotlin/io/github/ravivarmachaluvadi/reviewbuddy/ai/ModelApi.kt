package io.github.ravivarmachaluvadi.reviewbuddy.ai

import com.google.gson.JsonObject

/** What differs from one kind of model server to the next: the words of a request and of an answer. Sends nothing itself. */
internal interface ModelApi {

    /** Added to the server's address, which has no slash at its end. */
    fun modelsPath(server: ServerAddress): String

    fun askPath(server: ServerAddress): String

    /** Besides the key and what every request has. */
    val headers: Map<String, String> get() = emptyMap()

    /** Said when something else than a model server seems to be at the address. */
    val addressHint: String

    /** The whole body of a question: [text] and as little else as the server takes. */
    fun body(model: String, text: String): String

    fun reader(question: Question): AnswerReader
}

/** One question while its answer is read. [onText] gets each piece of the answer, [onThinking] each sign of thinking. */
internal class Question(val model: String, val problems: ServerProblems, val onThinking: () -> Unit, val onText: (String) -> Unit)

/** Collects an answer from the lines of a stream of events ("data: {…}"), or from one whole piece of JSON. */
internal abstract class AnswerReader(protected val question: Question) {

    protected val problems get() = question.problems

    /** The model that says it answered. */
    protected var answeredBy: String? = null

    /** Why the answer ended, in the server's word; null while it goes on. */
    protected var finish: String? = null
    private var done = false
    private var wrote = false
    private var events = false
    private val other = StringBuilder()

    /** One event, or the whole answer from a server that doesn't stream. */
    protected abstract fun part(json: JsonObject)

    protected abstract val cutOff: Boolean

    /** What is wrong with an answer that ended with [finish], when that alone says so. */
    protected abstract fun badEnd(): ServerProblem?

    protected fun write(text: String) {
        if (text.isEmpty()) return
        wrote = true
        question.onText(text)
    }

    /** False when nothing more is needed. */
    fun line(line: String): Boolean {
        if (line.startsWith("data:")) {
            events = true
            val data = line.removePrefix("data:").trim()
            if (data == "[DONE]") done = true else if (data.isNotEmpty()) read(data)
        } else if (!Regex("(:|event:|id:|retry:).*").matches(line)) {
            other.appendLine(line)
        }
        return !done && finish == null
    }

    private fun read(data: String) {
        val json = ServerProblems.parse(data)?.takeIf { it.isJsonObject }?.asJsonObject ?: throw problems.notAnAnswer()
        if (ServerProblems.errorIn(json) != null) throw problems.refusal(200, data, question.model)
        part(json)
    }

    /** After the last line. */
    fun answer(): Answer {
        if (!events && other.isNotBlank()) {
            read(other.toString())
            if (!wrote && finish == null) throw problems.notAnAnswer()
            done = true
        }
        if (!done && finish == null) throw problems.stopped()
        badEnd()?.let { throw it }
        if (!wrote && !cutOff) throw problems.empty()
        return Answer(answeredBy, cutOff)
    }
}
