package io.github.ravivarmachaluvadi.reviewbuddy.hints

import io.github.ravivarmachaluvadi.reviewbuddy.diff.FileChangeStatus
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember

/** The risk rules, in the order the Hints tab lists them. [why] tells a reviewer with no context why it matters. */
enum class HintKind(val title: String, val why: String) {
    PUBLIC_SIGNATURE(
        "Public signature changed",
        "Code outside this repository that calls it (other services, users of a library) breaks or behaves differently.",
    ),
    PUBLIC_METHOD_DELETED(
        "Public method deleted",
        "Code outside this repository that uses it (other services, plugins built against this module) no longer compiles, " +
            "or fails at run time with NoSuchMethodError if it was built against the old version.",
    ),
    NAMED_METHOD_DELETED(
        "Deleted method still named in the code",
        "A call by reflection looks its method up by name when it runs, so the build stays green and the call fails later.",
    ),
    TRANSACTIONAL(
        "@Transactional changed",
        "Where a transaction starts and ends decides what is saved or rolled back together when something fails.",
    ),
    CALL_IN_TRANSACTION(
        "Call to another service in a transaction",
        "The database connection stays taken until the other side answers, and what was sent isn't taken back when the transaction rolls back.",
    ),
    REPOSITORY_QUERY(
        "Repository query changed",
        "A new or changed query can be slow on real data (no index) or return different rows.",
    ),
    OUTBOUND_CALL(
        "New outbound call",
        "A call to another service can fail, be slow or time out: check its timeout, retries and error handling.",
    ),
    KAFKA(
        "Kafka listener or topic changed",
        "Producers and consumers are deployed separately: topics, consumer groups and message types must match on both sides.",
    ),
    MIGRATION(
        "Database migration changed",
        "A migration runs once on every database at deploy time and can't simply be undone.",
    ),
    EMPTY_CATCH(
        "Empty catch",
        "The error is swallowed without a log, so a failure goes unnoticed.",
    ),
    CONFIG_KEY(
        "New config key",
        "Every environment (test, staging, production) needs a value, or the code's default applies without anyone noticing.",
    ),
    CONFIG_KEY_REMOVED(
        "Config key removed",
        "Environments that still set it are now ignored without an error, and code that still reads it gets no value: " +
            "check nothing reads it any more, and that a renamed key is renamed in every environment.",
    ),
    DEPENDENCY_VERSION(
        "Dependency version changed",
        "Other people's code changes without showing in this diff: read its release notes, above all for a major version, " +
            "and test what uses it.",
    ),
}

/**
 * How many places in the open project call a method: in main code and in tests.
 *
 * @param perhaps where main code may call it though no such place was found, to follow "may be called" (phase 7p)
 */
data class CallerCount(val main: Int, val tests: Int, val perhaps: String? = null) {
    companion object {
        /**
         * As the reviewer reads it, the same in the Hints tab and the gutter markers: "4 callers (1 in tests)", "1 caller",
         * "no callers in this project", or, for null, that they couldn't be counted. With a [reason], where others may be.
         */
        fun words(callers: CallerCount?, reason: Boolean = true): String {
            if (callers == null) return "callers not counted (not found in the open project)"
            val total = callers.main + callers.tests
            val found = when {
                total > 0 -> "$total ${if (total == 1) "caller" else "callers"}" + if (callers.tests > 0) " (${callers.tests} in tests)" else ""
                callers.perhaps != null -> "no callers found"
                else -> "no callers in this project"
            }
            return found + if (reason && callers.perhaps != null) ", may be called ${callers.perhaps}" else ""
        }
    }
}

/**
 * One risk finding.
 *
 * @param message what was found, e.g. "OrderService.placeOrder(Order, String): parameters changed, was placeOrder(Order)"
 * @param path the file, relative to the repository (where it was, for a deleted file)
 * @param line 0-based line on the branch; null for a whole file, or when the code only exists on the base
 * @param baseLine 0-based line on the base, for code the branch deleted
 * @param member the changed member it's about, so the Hints tab can open it (a method, or an SQL statement of a mapper XML file); null for a hint on a whole file
 * @param callers only for [HintKind.PUBLIC_SIGNATURE]: its call sites, or null when they couldn't be counted
 * @param endpoints only for [HintKind.REPOSITORY_QUERY], once the flows are found: the entry points that reach its member
 *   ([HintEndpoints]); empty when none does, or before the flows
 * @param tables only for [HintKind.MIGRATION]: every table it is about, also those the message leaves out; a renamed one by both its names
 * @param basePath where the file was on the base (differs only for a rename): [baseLine] is a line of it
 */
data class Hint(
    val kind: HintKind,
    val message: String,
    val path: String,
    val line: Int?,
    val baseLine: Int? = null,
    val member: ChangedMember? = null,
    val callers: CallerCount? = null,
    val endpoints: List<String> = emptyList(),
    val tables: List<String> = emptyList(),
    val basePath: String = path,
) {
    /** The message with the caller count, or the endpoints that use a query, as the reviewer reads it. */
    val text: String
        get() = when {
            kind == HintKind.PUBLIC_SIGNATURE -> "$message · ${CallerCount.words(callers)}"
            endpoints.isNotEmpty() -> "$message · ${HintEndpoints.words(endpoints)}"
            else -> message
        }
}

/**
 * One changed file as the rules see it.
 *
 * @param path where the file is on the branch (where it was, for a deleted file)
 * @param basePath where it was on the base (differs only for a rename)
 * @param baseText null for an added file, or when no rule reads this kind of file
 * @param branchText null for a deleted file, or when no rule reads this kind of file
 * @param members the change map's changed members (of a Java file, or the statements of a mapper XML file)
 */
data class HintInput(
    val path: String,
    val basePath: String,
    val status: FileChangeStatus,
    val baseText: String?,
    val branchText: String?,
    val members: List<ChangedMember>,
)
