package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.ui.SimpleColoredComponent
import java.awt.Component
import javax.swing.Icon
import javax.swing.JTree
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreeNode

/** One row as its tab's own renderer draws it: the text and the icon. Tests read the tabs through it (phase 4f-2b). */
internal data class DrawnRow(val text: String, val icon: Icon?)

internal object DrawnRows {

    /** What [drawn] holds now: the text of all its pieces, and its icon. */
    fun of(drawn: SimpleColoredComponent): DrawnRow = DrawnRow(drawn.getCharSequence(false).toString(), drawn.icon)

    /**
     * Every node under [root], folded or not, depth first, drawn by [tree]'s renderer. [part] picks the piece of the
     * drawn component that holds the text and the icon (a tick-box tree draws them in a part of its own).
     */
    fun of(tree: JTree, root: DefaultMutableTreeNode, part: (Component) -> SimpleColoredComponent): List<DrawnRow> =
        root.preorderEnumeration().toList().drop(1).map { node ->
            of(part(tree.cellRenderer.getTreeCellRendererComponent(tree, node, false, false, (node as TreeNode).isLeaf, 0, false)))
        }
}
