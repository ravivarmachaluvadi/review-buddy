package io.github.ravivarmachaluvadi.reviewbuddy.ai

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser

/**
 * Something went wrong with a model server. The message says what, in plain words, and never has the key in it.
 *
 * @param status the HTTP status, when the server answered with one
 * @param declined the model declined to answer, so what it had written before is not to be used
 */
class ServerProblem(message: String, val status: Int? = null, val declined: Boolean = false) : Exception(message)

/** Puts what went wrong with [address] into plain words. [key] is taken out of whatever the server says. */
internal class ServerProblems(private val address: ServerAddress, private val key: String?, private val addressHint: String) {

    private val https = address.url.startsWith("https", ignoreCase = true)

    fun nobodyThere() = ServerProblem("Nothing answers at ${address.url}. Is the server running, and is the address right?")

    /** A server that only speaks http often just stays silent when it is spoken to in https. */
    fun noConnectionInTime(seconds: Long) = ServerProblem(
        "No connection to ${address.shortName} within ${duration(seconds)}. Check the address and your network or VPN." +
            if (https) " $HTTP_HINT" else "",
    )

    fun unknownHost() = ServerProblem("There is no server called \"${address.shortName}\", or it can't be found from here. Check the address and your network or VPN.")

    fun notSecure(reason: String?) = ServerProblem("No secure connection to ${address.shortName} was possible.${says("The reason", reason)} $HTTP_HINT")

    fun noConnection(reason: String?) = ServerProblem("The connection to ${address.shortName} failed before an answer came.${says("The reason", reason)}")

    fun quiet(seconds: Long) = ServerProblem("Nothing came from ${address.shortName} for ${duration(seconds)}, so the wait was ended. The model may be too slow for a text this long.")

    fun stopped() = ServerProblem("The server stopped before the answer was finished.")

    fun notAnAnswer() = ServerProblem("${address.shortName} sent something that is not a model's answer. $addressHint A sign-in page on the way can do this too.")

    fun notAList() = ServerProblem("${address.shortName} sent no list of models. $addressHint You can also type the model's name.")

    fun keyCannotBeSent() = ServerProblem("The API key has a character that can't be sent. Copy it again; it is one line of plain letters, digits and signs.")

    fun filtered() = ServerProblem("The server's content filter stopped the answer.")

    /** [category] and [explanation] are the server's, and may both be missing. */
    fun declined(model: String, category: String?, explanation: String?) = ServerProblem(
        "$model declined to answer${category?.let { ": its safety rules on \"${clean(it)}\" stopped it" } ?: ""}. That can happen with harmless code too." +
            " Asking it again seldom helps; another model, chosen in the settings, may answer.${says("The server says", explanation)}",
        declined = true,
    )

    fun empty() = ServerProblem("The model finished without writing an answer.")

    fun redirect(status: Int, to: String?) = ServerProblem(
        "The server points to another address (status $status)${to?.let { ": ${clean(it)}" } ?: ""}. The question was not sent there. If that address is right, enter it in the settings.",
        status,
    )

    /**
     * An answer other than 200, or 200 with an error in it. Claude's errors have a type, which also tells what is wrong when
     * the error comes in the middle of an answer, where there is no status.
     *
     * @param retryAfter the seconds after which the server wants to be asked again, when it said so
     */
    fun refusal(status: Int, body: String, model: String?, retryAfter: Long? = null): ServerProblem {
        val words = words(body)
        val error = parse(body)?.takeIf { it.isJsonObject }?.asJsonObject?.child("error")
        val type = error?.text("type")
        val spent = error?.child("details")?.text("error_code") == "enforced_spend_limit_reached"
        val busy = !spent && (status == 429 || type == "rate_limit_error")
        val overloaded = status == 529 || type == "overloaded_error"
        val what = when {
            status == 403 && type == "permission_error" && key != null -> "The server does not allow this with your API key"
            status == 401 || status == 403 -> if (key == null) "The server needs an API key" else "The server did not accept the API key"
            model != null && unknownModel(body, words, type, model) -> "The server does not have the model \"$model\""
            status == 404 || status == 405 -> "The server has nothing at this address"
            status == 402 -> "There is a problem with the billing or the credit of your account there"
            spent -> "Your account there has reached its spending limit"
            busy -> "The server got too many requests, or your credit there is used up"
            overloaded -> "The server is overloaded"
            status >= 500 || status == 200 && (type == "api_error" || type == "timeout_error") -> "The server has a problem of its own"
            else -> "The server refused the request"
        }
        val hint = when {
            what.endsWith("this address") || words?.contains("unexpected endpoint", ignoreCase = true) == true -> " $addressHint"
            busy || overloaded -> if (retryAfter != null && retryAfter > 0) " Try again in ${duration(retryAfter)}." else " Try again later."
            else -> ""
        }
        return ServerProblem("$what${if (status == 200) "" else " (status $status)"}.$hint${says("The server says", words)}", status)
    }

    private fun unknownModel(body: String, words: String?, type: String?, model: String): Boolean =
        "model_not_found" in body ||
            words != null && model.lowercase() in words.lowercase() && (type == "not_found_error" || Regex("not found|not exist|n't exist|unknown|not available").containsMatchIn(words.lowercase()))

    private fun says(who: String, words: String?) = words?.let(::clean)?.takeIf(String::isNotBlank)?.let { " $who: $it" } ?: ""

    /** One line, not too long, and without the key: some servers repeat it. */
    private fun clean(text: String): String {
        val line = (if (key == null) text else text.replace(key, "(key)")).replace(Regex("\\s+"), " ").trim()
        return if (line.length <= MOST_WORDS) line else line.take(MOST_WORDS) + "…"
    }

    /** What an error's body says, wherever the server puts it; null for a web page. */
    private fun words(body: String): String? {
        val json = parse(body)?.takeIf { it.isJsonObject }?.asJsonObject ?: return body.takeIf { it.isNotBlank() && "<html" !in it.lowercase() && "<!doctype" !in it.lowercase() }
        return errorIn(json) ?: json.text("message") ?: json.text("detail") ?: body
    }

    companion object {
        private const val MOST_WORDS = 300
        private const val HTTP_HINT = "If the server only speaks http, the address must start with http://"

        fun duration(seconds: Long): String = if (seconds < 60) "$seconds s" else "${seconds / 60} min" + (if (seconds % 60 == 0L) "" else " ${seconds % 60} s")

        /** `{"error": "words"}` or `{"error": {"message": "words"}}`. */
        fun errorIn(json: JsonObject): String? {
            val error = json.get("error")?.takeUnless(JsonElement::isJsonNull) ?: return null
            return if (error.isJsonObject) error.asJsonObject.text("message") ?: error.toString() else json.text("error") ?: error.toString()
        }

        fun parse(text: String): JsonElement? = try {
            JsonParser.parseString(text)
        } catch (_: JsonParseException) {
            null
        }
    }
}

internal fun JsonObject.text(name: String): String? = get(name)?.takeIf { it.isJsonPrimitive }?.asString

internal fun JsonObject.child(name: String): JsonObject? = get(name)?.takeIf { it.isJsonObject }?.asJsonObject

internal fun JsonObject.list(name: String): List<JsonObject>? = get(name)?.takeIf { it.isJsonArray }?.asJsonArray?.filter { it.isJsonObject }?.map { it.asJsonObject }
