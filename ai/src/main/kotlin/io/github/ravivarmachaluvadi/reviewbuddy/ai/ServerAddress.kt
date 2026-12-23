package io.github.ravivarmachaluvadi.reviewbuddy.ai

import java.net.URI
import java.net.URISyntaxException
import java.util.Locale

/** The base URL of a model server, such as `http://localhost:1234/v1`, checked and without a slash at its end. */
@ConsistentCopyVisibility
data class ServerAddress private constructor(val url: String) {

    private val uri = URI(url)
    private val scheme = uri.scheme.lowercase(Locale.ROOT)
    private val host = uri.host.lowercase(Locale.ROOT)

    /** Scheme, host and port: a key belongs to them, so it never goes to another server or over another scheme. */
    val origin: String = "$scheme://$host:${if (uri.port >= 0) uri.port else if (scheme == "https") 443 else 80}"

    /** Host and port, short enough for a status line. */
    val shortName: String = if (uri.port >= 0) "$host:${uri.port}" else host

    val thisComputer: Boolean = host == "localhost" || host == "[::1]" || Regex("127(\\.\\d{1,3}){3}").matches(host)

    /** Plain http to another machine: whoever is on the way can read the code and the key. */
    val unencrypted: Boolean = scheme == "http" && !thisComputer

    companion object {
        fun of(text: String): ServerAddress? = if (problem(text) == null) ServerAddress(tidy(text)) else null

        /** What is wrong with [text] as an address, in plain words; null when nothing is. */
        fun problem(text: String): String? {
            val url = tidy(text)
            if (url.isEmpty()) return "Enter the server's address, for example http://localhost:1234/v1"
            if (!Regex("https?:.*", RegexOption.IGNORE_CASE).matches(url)) return "The address must start with http:// or https://"
            val uri = try {
                URI(url)
            } catch (_: URISyntaxException) {
                return "This address can't be read. An example: http://localhost:1234/v1"
            }
            return when {
                // Both would end up in the settings file and in messages, where a key must not be
                uri.rawUserInfo != null -> "Leave the name and password out of the address. A key goes into the API key field"
                uri.rawQuery != null || uri.rawFragment != null -> "Leave out the part from \"?\" or \"#\" on. A key goes into the API key field"
                uri.host == null -> "The server's name is missing or can't be used. An example: http://localhost:1234/v1"
                else -> null
            }
        }

        /** People also paste the full address of a question, OpenAI's or Claude's. */
        private fun tidy(text: String) = text.trim().trimEnd('/').removeSuffix("/chat/completions").removeSuffix("/v1/messages").trimEnd('/')
    }
}
