package io.github.ravivarmachaluvadi.reviewbuddy.changes

import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.EditLines
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberEdit

/**
 * One method of a same-edit group.
 *
 * @param path its file, relative to the repository
 * @param identical its edit is the group's [EditGroup.edit] exactly; false: the same shape with other names or literals
 */
data class EditMember(val member: ChangedMember, val path: String, val identical: Boolean)

/**
 * Changed methods that got the same edit: one idea applied in many places, read once.
 *
 * @param members in file and line order
 * @param edit the edit most members have, as shown
 * @param test the members are test methods (main code and tests are never in one group)
 * @param statements the members are SQL statements of mapper XML files (phase 4f), never grouped with methods
 */
data class EditGroup(val members: List<EditMember>, val edit: EditLines, val test: Boolean, val statements: Boolean = false) {

    val otherNames: Int get() = members.count { !it.identical }

    /** What the members are: "methods" or "statements". */
    val noun: String get() = noun(statements)

    /** "Same edit in 21 methods (3 with other names or values)", "Same edit in 15 statements". */
    val title: String get() = title(members.size, otherNames, noun)

    /** What the edit is: "removed `x`", "added `y`", "`x` → `y`", "removed `x` and 2 more lines, added `y`". */
    val summary: String
        get() {
            val removed = edit.removed
            val added = edit.added
            if (removed.size == 1 && added.size == 1) return "`${removed[0]}` → `${added[0]}`"
            return listOfNotNull(side("removed", removed), side("added", added)).joinToString(", ")
        }

    operator fun contains(key: String): Boolean = members.any { it.member.key == key }

    companion object {
        /**
         * "Same edit in [methods] methods", and how many of them have other names or literal values, if any. "Values" was
         * added after real pull requests: most such members differ only in a literal (`get(5432)`, `get(3306)`).
         */
        fun title(methods: Int, otherNames: Int, noun: String = noun(false)): String =
            "Same edit in $methods $noun" + if (otherNames > 0) " ($otherNames with other names or values)" else ""

        fun noun(statements: Boolean): String = if (statements) "statements" else "methods"

        private fun side(verb: String, lines: List<String>): String? {
            if (lines.isEmpty()) return null
            val more = lines.size - 1
            return "$verb `${lines[0]}`" + if (more > 0) " and $more more ${if (more == 1) "line" else "lines"}" else ""
        }
    }
}

/**
 * Finds the changed methods of a branch that got the same edit (phase 4d), from each Modified method's edit in the change
 * map ([io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberEdits]), and the SQL statements of mapper XML files that did
 * (phase 4f, shaped by [io.github.ravivarmachaluvadi.reviewbuddy.sql.SqlShape]).
 *
 * Methods whose edits have the same shape form a group, two or more, main code and tests apart, statements apart from
 * methods; an edit of braces and punctuation only joins none. Inside a group the edit most members share is the group's,
 * and a member with another (same shape, other names or literals) is marked so. Bigger groups first.
 */
object SameEdits {

    private class Candidate(val member: ChangedMember, val path: String, val edit: MemberEdit, val test: Boolean)

    fun find(map: ChangeMap): List<EditGroup> {
        val candidates = map.files.flatMap { review ->
            val test = ImportanceGroups.isTestPath(review.file.path)
            review.members
                .filter { (it.isMethod || it.isStatement) && it.kind == ChangeKind.MODIFIED }
                .mapNotNull { member ->
                    review.edits[member.key]?.takeIf { it.exact.meaningful }?.let { Candidate(member, review.file.path, it, test) }
                }
        }
        return candidates
            .groupBy { Triple(it.test, it.member.isStatement, it.edit.shape) }
            .values
            .filter { it.size >= 2 }
            .map { alike ->
                // The most common exact edit; on a tie, the one met first
                val edit = alike.groupingBy { it.edit.exact }.eachCount().maxByOrNull { it.value }!!.key
                val members = alike
                    .sortedWith(compareBy({ it.path }, { it.member.line ?: 0 }))
                    .map { EditMember(it.member, it.path, it.edit.exact == edit) }
                EditGroup(members, edit, alike.first().test, statements = alike.first().member.isStatement)
            }
            .sortedWith(compareBy({ it.test }, { -it.members.size }, { it.members.first().path }))
    }
}
