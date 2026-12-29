package io.github.ravivarmachaluvadi.reviewbuddy.psi

import com.intellij.psi.PsiLocalVariable
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiParameter
import com.intellij.psi.PsiVariable
import com.intellij.psi.util.PsiTreeUtil
import io.github.ravivarmachaluvadi.reviewbuddy.sql.SqlShape

/**
 * The lines one changed method lost and gained, in order: each line trimmed, runs of spaces made one, blank lines left
 * out, so a re-indented copy of the same edit reads the same.
 */
data class EditLines(val removed: List<String>, val added: List<String>) {

    /** Has a line with a letter or a digit: an edit of braces and punctuation only is too common to mean anything. */
    val meaningful: Boolean get() = (removed + added).any { line -> line.any(Char::isLetterOrDigit) }
}

/**
 * One changed method's edit, as is ([exact]) and with its own parameter and local-variable names replaced by `$1`, `$2`…
 * and its literals by `?` ([shape]), so `searchVal = escape(searchVal);` and `userName = escape(userName);` have the same
 * shape.
 */
data class MemberEdit(val exact: EditLines, val shape: EditLines)

/**
 * Works out a changed method's edit from its two versions. Text only: the two versions are parsed on their own, outside
 * the project, so nothing here resolves a name. A method's "own names" are the parameters and local variables declared
 * inside it (lambda and catch parameters, loop and pattern variables too), on either side.
 */
object MemberEdits {

    /** Past this many cells the line comparison would be slow: the differing middle is then taken as removed and added whole. */
    private const val MAX_CELLS = 1_000_000

    /** A string or char literal (written as in [MapperStatements][io.github.ravivarmachaluvadi.reviewbuddy.sql.MapperStatements], for the same reason), a number, or a name; anything else is left as it is. */
    private val TOKEN = Regex("""(['"]).*?(?<!\\)(?:\\\\)*+\1|[\p{L}_$][\p{L}\p{M}\p{Nd}_$]*|\d[\w.]*""")

    /** Annotations whose strings are SQL (Spring Data's and MyBatis's), by simple name as written. */
    private val queryAnnotations = setOf("Query", "NativeQuery", "Select", "Insert", "Update", "Delete")

    /**
     * Call inside a read action. A string in a query annotation is SQL: it gets the SQL shape (phase 4f-1), so two
     * unrelated query edits don't both become `@Select(?)`, while the same edit on another table still matches.
     */
    fun of(before: PsiMethod, after: PsiMethod): MemberEdit {
        val exact = compare(lines(before.text), lines(after.text))
        val names = ownNames(before) + ownNames(after)
        val sqlLines = queryLines(before) + queryLines(after)
        val numbers = LinkedHashMap<String, String>()
        val sqlNumbers = HashMap<String, String>()
        fun shaped(line: String) = shape(line, names, numbers, sqlNumbers.takeIf { line in sqlLines })
        return MemberEdit(exact, EditLines(exact.removed.map(::shaped), exact.added.map(::shaped)))
    }

    /** The lines of the method's query annotations, as the edit compares lines. */
    private fun queryLines(method: PsiMethod): Set<String> =
        method.modifierList.annotations
            .filter { it.nameReferenceElement?.referenceName in queryAnnotations }
            .flatMap { lines(it.text) }
            .toSet()

    /** The text's lines as the edit compares them: trimmed, inner runs of spaces made one, blank ones left out. */
    fun lines(text: String): List<String> =
        text.lineSequence().map { it.trim().replace(Regex("\\s+"), " ") }.filter(String::isNotEmpty).toList()

    /** The lines only [before] has and the lines only [after] has, each in order (a longest-common-subsequence diff). */
    fun compare(before: List<String>, after: List<String>): EditLines {
        var start = 0
        while (start < before.size && start < after.size && before[start] == after[start]) start++
        var endBefore = before.size
        var endAfter = after.size
        while (endBefore > start && endAfter > start && before[endBefore - 1] == after[endAfter - 1]) {
            endBefore--
            endAfter--
        }
        val a = before.subList(start, endBefore)
        val b = after.subList(start, endAfter)
        if (a.isEmpty() || b.isEmpty() || a.size.toLong() * b.size > MAX_CELLS) return EditLines(a.toList(), b.toList())

        // common[i][j]: the longest common subsequence of a[i..] and b[j..]
        val common = Array(a.size + 1) { IntArray(b.size + 1) }
        for (i in a.indices.reversed()) {
            for (j in b.indices.reversed()) {
                common[i][j] = if (a[i] == b[j]) common[i + 1][j + 1] + 1 else maxOf(common[i + 1][j], common[i][j + 1])
            }
        }
        val removed = ArrayList<String>()
        val added = ArrayList<String>()
        var i = 0
        var j = 0
        while (i < a.size && j < b.size) {
            when {
                a[i] == b[j] -> { i++; j++ }
                common[i + 1][j] >= common[i][j + 1] -> removed += a[i++]
                else -> added += b[j++]
            }
        }
        while (i < a.size) removed += a[i++]
        while (j < b.size) added += b[j++]
        return EditLines(removed, added)
    }

    /**
     * [line] with each of [names] (unless it follows a dot, so a field `this.name` keeps its name, or is called) as its
     * number in [numbers], given in order of first use, and each literal as `?`. With [sql] (a line of a query
     * annotation), a string literal is SQL instead: its own shape, numbered in [sql].
     */
    private fun shape(line: String, names: Set<String>, numbers: MutableMap<String, String>, sql: MutableMap<String, String>?): String =
        TOKEN.replace(line) { match ->
            val token = match.value
            when {
                sql != null && token[0] == '"' -> "\"" + SqlShape.line(unquote(token), sql) + "\""
                token[0] == '"' || token[0] == '\'' || token[0].isDigit() -> "?"
                token in names && !after(line, match.range.first, '.') && !before(line, match.range.last + 1, '(') ->
                    numbers.getOrPut(token) { "\$" + (numbers.size + 1) }
                else -> token
            }
        }

    /** A Java string literal's content: without its quotes, `\"` and `\\` read as the characters they stand for. */
    private fun unquote(literal: String): String = literal.substring(1, literal.length - 1).replace("\\\"", "\"").replace("\\\\", "\\")

    /** The nearest character before [index] that isn't a space is [c]. */
    private fun after(line: String, index: Int, c: Char): Boolean = line.substring(0, index).trimEnd().lastOrNull() == c

    /** The nearest character from [index] on that isn't a space is [c]. */
    private fun before(line: String, index: Int, c: Char): Boolean = line.substring(index).trimStart().firstOrNull() == c

    private fun ownNames(method: PsiMethod): Set<String> =
        PsiTreeUtil.findChildrenOfType(method, PsiVariable::class.java)
            .filter { it is PsiParameter || it is PsiLocalVariable }
            .mapNotNull { it.name }
            .toSet()
}
