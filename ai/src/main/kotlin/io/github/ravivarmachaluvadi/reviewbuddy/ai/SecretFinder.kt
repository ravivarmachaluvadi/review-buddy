package io.github.ravivarmachaluvadi.reviewbuddy.ai

/** Where a text seems to hold a secret, never the secret itself. [line] is 0-based; [kind] is e.g. "a password". */
data class SecretPlace(val line: Int, val kind: String)

/**
 * Looks for what must not leave this computer by mistake: private keys, tokens of known services, connection strings with a
 * password, and passwords, keys and tokens written as a value. It reads lines, not code, so it can miss one, and can take
 * something harmless for one: it is for a warning, not a promise.
 *
 * Every repetition below has an upper bound, so that a very long line takes no longer than its length.
 */
object SecretFinder {

    private val PRIVATE_KEY = Regex("-----BEGIN [A-Z ]{0,30}PRIVATE KEY-----")

    private val TOKENS = listOf(
        "\\bgh[opsur]_[A-Za-z0-9]{30}", "\\bgithub_pat_\\w{20}", "\\bglpat-[\\w-]{20}", "\\b(?:AKIA|ASIA)[0-9A-Z]{16}\\b", "\\bxox[abeprs]-[\\w-]{10}",
        "\\bsk-(?=[\\w-]{0,80}[0-9])(?=[\\w-]{0,80}[A-Z])[\\w-]{20}", "\\bAIza[\\w-]{35}", "\\bBearer (?=[\\w.~+/-]{0,80}[0-9])[\\w.~+/-]{20}",
        "\\beyJ[\\w-]{10,2000}\\.eyJ[\\w-]{10,4000}\\.[\\w-]{10}",
    ).map(::Regex)

    private const val PASSWORD = "(?:password|passwd|passphrase|pwd)"
    private const val KEY = "(?:secret|token|credentials?|(?:api|access|secret|private|auth)[_.-]?key)"

    /** `scheme://user:password@host`, and `;password=…` or `&password=…` inside a longer string. */
    private val CONNECTIONS = listOf(
        Regex("\\b[a-z][a-z0-9+.-]{1,30}://[^\\s:/@\"']{0,100}:([^\\s@/\"']{1,200})@", RegexOption.IGNORE_CASE),
        Regex("[;?&]$PASSWORD=([^\\s;&\"']{1,200})", RegexOption.IGNORE_CASE),
    )

    /** `name = "value"`, `setName("value")`, `"name", "value"`, `name: 'value'`, `name="name" value="value"`. */
    private fun quoted(name: String) =
        Regex("$name[\"']?(?:\\s{0,5}(?:=>|[=:,(])|\\s{1,5}value\\s{0,3}=)\\s{0,5}(?:\"([^\"]{1,300})\"|'([^']{1,300})')", RegexOption.IGNORE_CASE)

    /** `\${name:value}`, `name=value` without a space, and a line of a properties or YAML file. */
    private fun bare(name: String) = listOf(
        Regex("\\$\\{[\\w.-]{0,100}$name:([^}\"]{1,200})}", RegexOption.IGNORE_CASE),
        Regex("$name=((?=[^\\s\"';&(){}]{0,200}[0-9])[^\\s\"';&(){}]{4,200})", RegexOption.IGNORE_CASE),
        Regex("^[-+ ]?\\s{0,40}[\\w.-]{0,100}$name\\s{0,5}[=:]\\s{0,5}((?=[^\\s\"';(){}]{0,200}[0-9!#@])[^\\s\"';(){},]{4,200})\\s{0,5}$", RegexOption.IGNORE_CASE),
    )

    private val PASSWORDS = listOf(quoted(PASSWORD), Regex("identified\\s{1,5}by\\s{1,5}'([^']{1,200})'", RegexOption.IGNORE_CASE)) + bare(PASSWORD)
    private val KEYS = listOf(quoted(KEY)) + bare(KEY)

    /** One place a line, in the order of the lines. */
    fun find(text: String): List<SecretPlace> = text.lines().mapIndexedNotNull { number, line -> kind(line)?.let { SecretPlace(number, it) } }

    private fun kind(line: String): String? = when {
        PRIVATE_KEY.containsMatchIn(line) -> "a private key"
        TOKENS.any { it.containsMatchIn(line) } -> "a token"
        CONNECTIONS.any { has(it, line, ::isPassword) } -> "a connection string with a password"
        PASSWORDS.any { has(it, line, ::isPassword) } -> "a password"
        KEYS.any { has(it, line, ::isKey) } -> "a key or token"
        else -> null
    }

    private fun has(pattern: Regex, line: String, isSecret: (String) -> Boolean): Boolean =
        pattern.findAll(line).any { match -> match.groupValues.drop(1).any { it.isNotEmpty() && isSecret(it) } }

    /** Not a message, a place to fill in, or the name of a setting such as "spring.datasource.password". */
    private fun isPassword(value: String): Boolean = when {
        value.any(Char::isWhitespace) || value.any { it in "{}<>" } || "%s" in value -> false
        value.any { it.isLetter() && it.code > 127 } || PLACE.containsMatchIn(value) -> false // a translation, or a file
        value.toSet().size == 1 || value.lowercase() in setOf("null", "true", "false", "none") -> false
        else -> !(value.all { it.isLetter() || it in "_.-" } && NAMES.containsMatchIn(value))
    }

    private val PLACE = Regex("^(?:classpath\\*?|file|https?):")

    private val NAMES = Regex("pass|pwd|secret|token|key|credential|auth", RegexOption.IGNORE_CASE)

    /** Keys are made by machines: long, and with digits in them. Names such as "oauth2-client" have one at most. */
    private fun isKey(value: String): Boolean = value.length >= 12 && value.count(Char::isDigit) >= 2 && isPassword(value)
}
