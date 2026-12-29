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

    /** The member key of statement [id] in the mapper of [namespace]. */
    fun key(namespace: String, id: String): String = "$namespace#sql:$id"

    /** Whether [key] names a mapper XML statement (made by `key(namespace, id)`), not a Java member. */
    fun isKey(key: String): Boolean = "#sql:" in key

    /** Null when neither version is a mapper. [baseText] is null for a new file, [branchText] for a deleted one. */
    fun map(baseText: String?, branchText: String?): FileMapping? {
        val base = MapperXml.parse(baseText)
        val branch = MapperXml.parse(branchText)
        if (base == null && branch == null) return null

        val members = ArrayList<ChangedMember>()
        val edits = LinkedHashMap<String, MemberEdit>()
        val before = base?.statements.orEmpty().associateBy { it.id }
        val after = branch?.statements.orEmpty().associateBy { it.id }
        for (id in (after.keys + before.keys).distinct()) {
            val old = before[id]
            val new = after[id]
            val namespace = (if (new != null) branch else base)!!.namespace
            val kind = when {
                old == null -> ChangeKind.ADDED
                new == null -> ChangeKind.DELETED
                old.text == new.text -> continue
                tokens(old.text) == tokens(new.text) -> ChangeKind.MECHANICAL
                else -> ChangeKind.MODIFIED
            }
            val member = ChangedMember(MemberType.STATEMENT, namespace, id, (new ?: old)!!.label, key(namespace, id), kind, new?.line, old?.line)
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
