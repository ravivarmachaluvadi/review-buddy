package io.github.ravivarmachaluvadi.reviewbuddy.ai

import com.google.gson.JsonObject

/** Claude's own API (https://platform.claude.com/docs/en/api/overview). Its address has no /v1, but one that has it works too. */
internal object ClaudeApi : ModelApi {

    const val ADDRESS = "https://api.anthropic.com"

    /** Only a suggestion for the settings: what is asked is the model named there. */
    const val SUGGESTED_MODEL = "claude-opus-5-6"

    /** The API wants a limit for the answer, the model's thinking included. Every current model takes this one. */
    private const val MOST_TOKENS = 64_000

    override val headers = mapOf("anthropic-version" to "2026-10-21")

    override val addressHint = "Check the address: Anthropic's is $ADDRESS."

    override fun modelsPath(server: ServerAddress) = versioned(server, "models?limit=1000")

    override fun askPath(server: ServerAddress) = versioned(server, "messages")

    private fun versioned(server: ServerAddress, path: String) = if (server.url.endsWith("/v1")) path else "v1/$path"

    /** Another model isn't offered for when this one declines: it would be one the preview didn't name. */
    override fun body(model: String, text: String): String = JsonObject().apply {
        addProperty("model", model)
        addProperty("max_tokens", MOST_TOKENS)
        add("messages", OpenAiApi.userMessage(text))
        addProperty("stream", true)
    }.toString()

    override fun reader(question: Question) = object : AnswerReader(question) {

        private var details: JsonObject? = null

        override val cutOff get() = finish == "max_tokens" || finish == "model_context_window_exceeded"

        override fun badEnd() = if (finish == "refusal") problems.declined(answeredBy ?: question.model, details?.text("category"), details?.text("explanation")) else null

        /** Kinds of events and pieces it doesn't know are skipped, as the API's rules ask: new ones may come any time. */
        override fun part(json: JsonObject) {
            when (json.text("type")) {
                "message_start" -> json.child("message")?.text("model")?.let { answeredBy = it }
                "content_block_start" -> json.child("content_block")?.let(::block)
                "content_block_delta" -> json.child("delta")?.let { delta ->
                    when (delta.text("type")) {
                        "text_delta" -> delta.text("text")?.let(::write)
                        "thinking_delta" -> question.onThinking()
                    }
                }
                "message_delta" -> json.child("delta")?.let(::end)
                // The whole answer at once, from a gateway that doesn't stream
                "message" -> {
                    json.text("model")?.let { answeredBy = it }
                    json.list("content")?.forEach(::block)
                    end(json)
                }
            }
        }

        private fun block(block: JsonObject) {
            when (block.text("type")) {
                "text" -> block.text("text")?.let(::write)
                "thinking", "redacted_thinking" -> question.onThinking()
            }
        }

        private fun end(json: JsonObject) {
            details = json.child("stop_details")
            json.text("stop_reason")?.let { finish = it }
        }
    }
}
