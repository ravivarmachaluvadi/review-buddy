package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.ColorUtil
import com.intellij.ui.DoubleClickListener
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.tree.TreeUtil
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import javax.swing.JTree
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath

/** What the tabs with a list or a tree have in common. */
internal object TreeTabs {

    /** A bigger tree starts with only its first level showing. */
    private const val EXPAND_ALL_UP_TO = 300

    /** The lines above it: a bold one, a grey one, and a plain one. An empty one is left out. */
    fun header(title: String, detail: String, note: String = ""): String {
        val grey = ColorUtil.toHex(UIUtil.getContextHelpForeground())
        val second = if (detail.isEmpty()) "" else "<br><span style='color:#$grey'>${StringUtil.escapeXmlEntities(detail)}</span>"
        val third = if (note.isEmpty()) "" else "<br>${StringUtil.escapeXmlEntities(note)}"
        return "<html><b>${StringUtil.escapeXmlEntities(title)}</b>$second$third</html>"
    }

    /** Unfolds [tree], just filled, as far as its size allows. */
    fun unfold(tree: JTree) {
        val rows = TreeUtil.treeNodeTraverser(tree.model.root as DefaultMutableTreeNode).traverse().skip(1)
        if (rows.take(EXPAND_ALL_UP_TO + 1).size() <= EXPAND_ALL_UP_TO) TreeUtil.expandAll(tree) else TreeUtil.expand(tree, 1)
    }

    /** Folds those of [nodes] that show their children. A tree opens the parents of what it is told to fold, so one that doesn't show is left alone (phase 7r). */
    fun fold(tree: JTree, nodes: Iterable<DefaultMutableTreeNode>) {
        for (node in nodes) TreePath(node.path).let { if (tree.isExpanded(it)) tree.collapsePath(it) }
    }

    /**
     * What a double-click and Enter do. [tree] must not fold by itself on a double-click (`toggleClickCount = 0`).
     *
     * @param doubleClick opens the node's code; false when it has none: then the row folds or unfolds
     * @param enter the same for Enter; false leaves the key to the tree
     */
    fun openWith(tree: JTree, doubleClick: (DefaultMutableTreeNode) -> Boolean, enter: (DefaultMutableTreeNode) -> Boolean) {
        object : DoubleClickListener() {
            override fun onDoubleClick(event: MouseEvent): Boolean {
                val path = tree.getPathForLocation(event.x, event.y) ?: return false
                val node = path.lastPathComponent as? DefaultMutableTreeNode ?: return false
                if (!doubleClick(node)) if (tree.isExpanded(path)) tree.collapsePath(path) else tree.expandPath(path)
                return true
            }
        }.installOn(tree)
        tree.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                val node = tree.lastSelectedPathComponent as? DefaultMutableTreeNode ?: return
                if (e.keyCode == KeyEvent.VK_ENTER && enter(node)) e.consume()
            }
        })
    }
}
