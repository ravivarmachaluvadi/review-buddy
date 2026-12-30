package io.github.ravivarmachaluvadi.reviewbuddy.hints.rules

import com.intellij.psi.PsiAnnotation
import com.intellij.psi.PsiElement
import com.intellij.psi.util.PsiTreeUtil
import io.github.ravivarmachaluvadi.reviewbuddy.hints.ConfigKeys
import io.github.ravivarmachaluvadi.reviewbuddy.hints.Hint
import io.github.ravivarmachaluvadi.reviewbuddy.hints.HintInput
import io.github.ravivarmachaluvadi.reviewbuddy.hints.HintKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType

/**
 * Config keys the branch adds: keys in Spring's `application*` / `bootstrap*` YAML or properties files that the base
 * version didn't have (one hint per file), and `${key}` placeholders a changed member reads with `@Value` and nothing
 * in the base version of the changed files did (a key that moves from a field to the constructor isn't new, phase 7p, nor
 * one that goes to another class with its code), nor one the application's configuration set already ([KeysBefore]).
 * A placeholder without a default stops the application from starting wherever the key isn't set.
 *
 * And config keys it removes ([HintKind.CONFIG_KEY_REMOVED], phase 4e-1): keys the base version of such a file had and
 * the branch's doesn't, all of a deleted file's keys. A renamed key is both a new and a removed key.
 */
internal object ConfigKeyRule : HintRule {

    private val springConfig = Regex("""(application|bootstrap)([-.][^/]*)?\.(ya?ml|properties)""")
    /** `${key}` or `${key:default}`; another one can stand in either part, or Spring's `#{null}` in the default. */
    private val placeholder = Regex("""\$\{((?:[^{}:\s$]|\$\{[^{}]*})+)(?::((?:[^{}]|\{(?:[^{}]|\{[^{}]*})*})*))?}""")

    override fun reads(path: String) = path.endsWith(".java") || springConfig.matches(path.substringAfterLast('/'))

    override fun check(file: ChangedText): List<Hint> =
        if (springConfig.matches(file.fileName)) configFile(file) else valuePlaceholders(file)

    private fun configFile(file: ChangedText): List<Hint> {
        val read: (String) -> Map<String, Int> = if (file.fileName.endsWith(".properties")) ConfigKeys::properties else ConfigKeys::yaml
        val branch = file.input.branchText?.let(read)
        val base = file.input.baseText?.let(read).orEmpty()
        val hints = ArrayList<Hint>()

        val added = branch.orEmpty().entries.filter { it.key !in base }.sortedBy { it.value }
        if (added.isNotEmpty()) {
            val message = if (added.size == 1) "${file.fileName}: new key ${added[0].key}" else "${file.fileName}: ${added.size} new keys: ${Code.list(added.map { it.key })}"
            hints += file.fileHint(HintKind.CONFIG_KEY, message, added[0].value)
        }

        val removed = base.entries.filter { branch == null || it.key !in branch }.sortedBy { it.value }
        if (removed.isNotEmpty()) {
            val keys = removed.map { it.key }
            val which = if (keys.size == 1) "key ${keys[0]} removed" else "${keys.size} keys removed: ${Code.list(keys)}"
            val message = if (branch == null) "${file.fileName} deleted: $which" else "${file.fileName}: $which"
            hints += file.fileHint(HintKind.CONFIG_KEY_REMOVED, message, line = null, baseLine = removed[0].value)
        }
        return hints
    }

    private fun valuePlaceholders(file: ChangedText): List<Hint> {
        if (!file.isJava) return emptyList()
        val hints = ArrayList<Hint>()
        for (member in file.members) {
            if (member.type == MemberType.CLASS || member.kind == ChangeKind.DELETED) continue
            val new = file.branchOf(member) ?: continue
            for ((key, default) in placeholders(new).distinctBy { it.first }) {
                if (file.wasWritten("\${$key}", "\${$key:") || file.keysBefore.has(file.path, key)) continue
                val note = when {
                    default == null -> "no default: the app won't start where it isn't set"
                    default.isEmpty() -> "default empty"
                    else -> "default $default"
                }
                hints += file.hint(HintKind.CONFIG_KEY, "${Code.describe(member)} reads new key $key ($note)", member)
            }
        }
        return hints
    }

    /** Whether [file] asks for a value it didn't ask for before: only then it matters what the configuration had. */
    fun asksForMore(file: HintInput): Boolean =
        file.path.endsWith(".java") && placeholder.findAll(file.branchText.orEmpty()).any { "\${${it.groupValues[1]}" !in file.baseText.orEmpty() }

    /** (key, default or null) for each `${...}` in a `@Value` on or inside [element]. */
    private fun placeholders(element: PsiElement): List<Pair<String, String?>> =
        PsiTreeUtil.findChildrenOfType(element, PsiAnnotation::class.java)
            .filter { it.nameReferenceElement?.referenceName == "Value" }
            .flatMap { annotation ->
                placeholder.findAll(annotation.text).map { it.groupValues[1] to it.groups[2]?.value }.toList()
            }
}
