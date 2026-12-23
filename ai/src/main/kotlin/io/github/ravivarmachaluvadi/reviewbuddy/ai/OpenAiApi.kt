package io.github.ravivarmachaluvadi.reviewbuddy.ai

import com.google.gson.JsonArray
import com.google.gson.JsonObject

/** OpenAI's chat API, which LM Studio, Ollama and most gateways understand. Their addresses end in /v1. */
internal object OpenAiApi : ModelApi {

    override fun modelsPath(server: ServerAddress) = "models"

    override fun askPath(server: ServerAddress) = "chat/completions"

    override val addressHint = "Check the address: most servers' ends in /v1."

    /** The model, the text and "stream", nothing else. */
    override fun body(model: String, text: String): String = JsonObject().apply {
        addProperty("model", model)
        add("messages", userMessage(text))
        addProperty("stream", true)
    }.toString()

    fun userMessage(text: String) = JsonArray().apply { add(JsonObject().apply { addProperty("role", "user"); addProperty("content", text) }) }

    override fun reader(question: Question) = object : AnswerReader(question) {

        override val cutOff get() = finish == "length"

        override fun badEnd() = if (finish == "content_filter") problems.filtered() else null

        override fun part(json: JsonObject) {
            json.text("model")?.let { answeredBy = it }
            val choice = json.list("choices")?.firstOrNull() ?: return
            val piece = choice.child("delta") ?: choice.child("message")
            if (listOf("reasoning", "reasoning_content").any { !piece?.text(it).isNullOrEmpty() }) question.onThinking()
            piece?.text("content")?.let(::write)
            choice.text("finish_reason")?.let { finish = it }
        }
    }
}
