package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.psi.PsiFile
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiModificationTracker

/**
 * The lines of a file, counted from 0. Where they begin is kept for each file: counting from the top for every step took a fifth of the time of
 * the flows in cloudstack, whose classes have up to ten thousand lines (phase 7o). Call inside a read action.
 */
internal object Lines {

    /** The line of [file] that [offset] is in. The first one for what stands nowhere (-1), like the `values()` Java writes for an enum. */
    fun at(file: PsiFile, offset: Int): Int = starts(file).binarySearch(offset.coerceAtLeast(0)).let { if (it < 0) -it - 2 else it }

    /** How far [offset] is from the start of its line. */
    fun column(file: PsiFile, offset: Int): Int = offset - starts(file)[at(file, offset)]

    private fun starts(file: PsiFile): IntArray = CachedValuesManager.getCachedValue(file) {
        val text = file.viewProvider.contents
        CachedValueProvider.Result.create(intArrayOf(0) + text.indices.filter { text[it] == '\n' }.map { it + 1 }, PsiModificationTracker.MODIFICATION_COUNT)
    }
}
