package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.codeInsight.daemon.GutterIconNavigationHandler
import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.codeInsight.daemon.LineMarkerProviderDescriptor
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.IconLoader
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiIdentifier
import com.intellij.psi.PsiMethod
import io.github.ravivarmachaluvadi.reviewbuddy.psi.JavaMembers
import javax.swing.Icon

/**
 * A gutter icon on the name of each method and constructor the branch changed; on hover, e.g. "Modified · 7 callers ·
 * in POST /orders" with every entry point and its place in the reading order ([ChangeMarks]); a click opens its diff.
 *
 * The method is found by its key (class, name, parameter types), as everywhere in Review Buddy, not by the line the branch
 * had it on, so local edits and overloads don't put the icon on the wrong method. It needs no index, so it also works
 * while IntelliJ indexes. Only files inside the compared repository get icons; the base side of a diff isn't such a file.
 * Listed in Settings › Editor › General › Gutter Icons under [getName], where it can be switched off.
 */
class ChangeMarkerProvider internal constructor(
    private val open: (Project, ReviewSnapshot.Ready, ChangeMark) -> Unit,
) : LineMarkerProviderDescriptor(), DumbAware {

    constructor() : this({ project, ready, mark -> CodeNavigator(project).showDiff(ready, mark.review, mark.member) })

    override fun getName(): String = "Review Buddy: changed methods"

    override fun getIcon(): Icon = ICON

    override fun getLineMarkerInfo(element: PsiElement): LineMarkerInfo<*>? {
        // Cheap checks first: this runs for every leaf of every Java file IntelliJ highlights
        if (element !is PsiIdentifier) return null
        val method = element.parent as? PsiMethod ?: return null
        if (method.nameIdentifier != element) return null

        val project = element.project
        val markers = project.service<ChangeMarkers>()
        markers.ensureStarted()
        val (ready, marks) = markers.current ?: return null
        val path = element.containingFile?.virtualFile?.path?.let(marks::relativePath) ?: return null
        val classFqn = method.containingClass?.qualifiedName ?: return null
        val mark = marks.find(path, JavaMembers.methodKey(classFqn, method)) ?: return null

        val tooltip = tooltip(mark)
        return LineMarkerInfo(
            element,
            element.textRange,
            ICON,
            { tooltip },
            GutterIconNavigationHandler<PsiElement> { _, _ -> open(project, ready, mark) },
            GutterIconRenderer.Alignment.RIGHT,
        ) { "Review Buddy: ${mark.text}" }
    }

    private fun tooltip(mark: ChangeMark): String = buildString {
        append("<html>").append(StringUtil.escapeXmlEntities(mark.text))
        mark.details.forEach { append("<br>").append(StringUtil.escapeXmlEntities(it)) }
        append("<br><i>Click to open its diff</i></html>")
    }

    companion object {
        val ICON: Icon = IconLoader.getIcon("/icons/reviewBuddyGutter.svg", ChangeMarkerProvider::class.java)
    }
}
