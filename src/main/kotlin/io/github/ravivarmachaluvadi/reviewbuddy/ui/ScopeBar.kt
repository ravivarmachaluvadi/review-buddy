package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.EditorNotificationPanel
import com.intellij.ui.InlineBanner
import com.intellij.util.ui.JBUI
import io.github.ravivarmachaluvadi.reviewbuddy.changes.OverviewText
import io.github.ravivarmachaluvadi.reviewbuddy.diff.CompareScope
import java.awt.BorderLayout
import java.nio.file.Path
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * A tab with a line above it while Review Buddy shows only a part of the branch (phase 7b): what is shown, what can't be
 * shown for an older commit, and a link back to the whole branch. The same in every tab, so none looks like the whole.
 */
class ScopeBar(tab: JComponent, private val model: BranchReviewModel, parent: Disposable) : JPanel(BorderLayout()) {

    /** The lines shown now; none for the whole branch. */
    var lines: List<String> = emptyList()
        private set

    /** [lines] as the banner draws them: HTML, so what a commit's subject says is escaped. */
    internal var shownHtml: String = ""
        private set

    private var root: Path? = null

    private val holder = JPanel(BorderLayout()).apply {
        isOpaque = false
        border = JBUI.Borders.empty(6, 8, 0, 8)
        isVisible = false
    }

    init {
        add(holder, BorderLayout.NORTH)
        add(tab, BorderLayout.CENTER)
        model.addListener(parent, ::show)
    }

    private fun show(snapshot: ReviewSnapshot) {
        when (snapshot) {
            ReviewSnapshot.Comparing -> Unit // the old changes still show
            is ReviewSnapshot.Message -> setLines(emptyList())
            is ReviewSnapshot.Ready -> {
                root = snapshot.root
                setLines(OverviewText.scope(snapshot.map.diff, snapshot.flows?.leftOut ?: 0, snapshot.editedSince))
            }
        }
    }

    private fun setLines(next: List<String>) {
        if (next == lines) return
        lines = next
        shownHtml = next.joinToString("<br>") { StringUtil.escapeXmlEntities(it) }
        holder.removeAll()
        if (next.isNotEmpty()) {
            val banner = InlineBanner(shownHtml, EditorNotificationPanel.Status.Info).showCloseButton(false)
            banner.addAction("Show the whole branch", null) { wholeBranch() }
            holder.add(banner, BorderLayout.CENTER)
        }
        holder.isVisible = next.isNotEmpty()
        revalidate()
        repaint()
    }

    internal fun wholeBranch() {
        root?.let { model.show(it, CompareScope.Branch) }
    }
}
