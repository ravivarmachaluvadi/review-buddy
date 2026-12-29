package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.psi.PsiMethod

/** What an aspect runs around, short enough for a title (phase 8b): "@AutoLog" for `@annotation(org.shop.log.AutoLog)`. */
internal object Pointcuts {

    private const val LONGEST = 70
    private const val MAX_DEPTH = 3

    /** `orderMethods()`, a method with `@Pointcut` that has the real text. */
    private val NAMED = Regex("([\\w.]+)\\s*\\([\\w\\s,]*\\)")

    /** AspectJ's own words that look like one: `bean(orderService)`. */
    private val WORDS = setOf("args", "bean", "cflow", "cflowbelow", "execution", "target", "this", "within")
    private val ANNOTATED = Regex("@(annotation|within|target|args)\\(\\s*([\\w.]+)\\s*\\)")
    private val PACKAGE = Regex("(?<![\\w.])(?:[a-z_]\\w*\\.)+(?=[A-Z*])")
    private val SPACE = Regex("\\s+")

    /** [text] as [advice]'s annotation has it. */
    fun short(text: String, advice: PsiMethod): String {
        var here = advice
        var whole = text.trim()
        repeat(MAX_DEPTH) {
            val name = NAMED.matchEntire(whole)?.groupValues?.get(1)?.takeIf { it !in WORDS } ?: return@repeat
            // One of another class (`Pointcuts.orders()`) stays a name
            val declared = here.containingClass?.takeIf { '.' !in name }?.findMethodsByName(name, true)?.firstOrNull { EntryPointDetector.pointcut(it) != null } ?: return@repeat
            here = declared
            whole = EntryPointDetector.pointcut(declared).orEmpty().trim()
        }
        val said = ANNOTATED.replace(whole) { found ->
            // `@annotation(autoLog)` names a parameter, whose type is the annotation
            val (word, name) = found.destructured
            val type = (advice.parameterList.parameters + here.parameterList.parameters).firstOrNull { it.name == name }?.type?.presentableText
            (type ?: name).substringAfterLast('.').let { if (word == "annotation") "@$it" else "@$word($it)" }
        }.replace(PACKAGE, "").replace(SPACE, " ")
        return if (said.length > LONGEST) said.take(LONGEST).trimEnd() + "…" else said
    }
}
