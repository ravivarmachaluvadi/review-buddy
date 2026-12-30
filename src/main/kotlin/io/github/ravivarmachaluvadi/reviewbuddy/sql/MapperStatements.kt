package io.github.ravivarmachaluvadi.reviewbuddy.sql

import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.FileMapping
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberEdit
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberEdits
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType

/**
 * Compares the base and branch versions of one mapper XML file statement by statement, by id: Added, Modified, Deleted,
 * or Mechanical when only its layout changed. Each statement is a changed member of type `STATEMENT`, of the class its
 * namespace names, keyed `<namespace>#sql:<id>`; a Modified one also has its edit, for same-edit groups.
 */
object MapperStatements {

    /** The member key of the statement called [name] in the mapper of [namespace]. */
    fun key(namespace: String, name: String): String = "$namespace#sql:$name"

    /** Whether [key] names a mapper XML statement (made by `key(namespace, name)`), not a Java member. */
    fun isKey(key: String): Boolean = "#sql:" in key

    /** Null when neither version is a mapper. [baseText] is null for a new file, [branchText] for a deleted one. */
    fun map(baseText: String?, branchText: String?): FileMapping? {
        val base = MapperXml.parse(baseText)
        val branch = MapperXml.parse(branchText)
        if (base == null && branch == null) return null

        val members = ArrayList<ChangedMember>()
        val edits = LinkedHashMap<String, MemberEdit>()
        val before = base?.statements.orEmpty().associateBy { it.name }
        val after = branch?.statements.orEmpty().associateBy { it.name }
        val renamed = withOtherDatabase(before, after)
        for (name in (after.keys + (before.keys - renamed.values.toSet())).distinct()) {
            val old = before[renamed[name] ?: name]
            val new = after[name]
            val namespace = (if (new != null) branch else base)!!.namespace
            val kind = when {
                old == null -> ChangeKind.ADDED
                new == null -> ChangeKind.DELETED
                old.text == new.text -> continue
                tokens(old.text) == tokens(new.text) -> ChangeKind.MECHANICAL
                else -> ChangeKind.MODIFIED
            }
            val member = ChangedMember(MemberType.STATEMENT, namespace, name, (new ?: old)!!.label, key(namespace, name), kind, new?.line, old?.line)
            members += member
            if (kind == ChangeKind.MODIFIED) {
                val exact = MemberEdits.compare(MemberEdits.lines(old!!.text), MemberEdits.lines(new!!.text))
                edits[member.key] = MemberEdit(exact, SqlShape.of(exact))
            }
        }
        members.sortWith(compareBy({ it.line ?: it.baseLine ?: 0 }, { it.key }))

        val mechanical = baseText != null && branchText != null && baseText != branchText && tokens(baseText) == tokens(branchText)
        return FileMapping(members, mechanical, classAnnotations = emptySet(), edits = edits)
    }

    /**
     * The statements that are written for another database than before, by their new name: the old one of the same id that is
     * gone, the one with the same text first.
     */
    private fun withOtherDatabase(before: Map<String, MapperStatement>, after: Map<String, MapperStatement>): Map<String, String> {
        val found = HashMap<String, String>()
        val gone = before.values.filter { it.name !in after }
        val added = after.values.filter { it.name !in before }
        for (sameText in listOf(true, false)) for (old in gone) {
            if (old.name in found.values) continue
            added.firstOrNull { it.id == old.id && it.name !in found && (!sameText || inside(it) == inside(old)) }?.let { found[it.name] = old.name }
        }
        return found
    }

    private fun inside(statement: MapperStatement): List<String> = tokens(statement.text.substringAfter('>'))

    /**
     * A word, a quoted literal (its spaces kept; it ends at a quote with an even number of backslashes before it) or one other character.
     * Never `(a|b)*`: Java's matcher goes one call deeper per character there, and an odd apostrophe makes a literal of thousands (phase 7m).
     */
    private val token = Regex("""[\w$#@.]+|(['"])[\s\S]*?(?<!\\)(?:\\\\)*+\1|\S""")

    /**
     * The text's tokens, whitespace between them left out: two texts with equal tokens differ only in layout (the
     * Mechanical rule Java members follow). Spaces inside a literal count, so `'a b'` and `'ab'` differ.
     */
    fun tokens(text: String): List<String> = token.findAll(text).map { it.value }.toList()
}
