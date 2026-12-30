package io.github.ravivarmachaluvadi.reviewbuddy.diff

/** Which of the branch's changes to show (phase 7b): the "Compare with" list sets it, and every tab then shows only that. */
sealed interface CompareScope {

    /** Everything the branch changed since it left its base. */
    data object Branch : CompareScope

    /** What isn't committed yet: the files on disk against HEAD, staged or not, new files included. */
    data object Uncommitted : CompareScope

    /** One commit against its (first) parent. [sha] is its full hash. */
    data class Commit(val sha: String) : CompareScope
}
