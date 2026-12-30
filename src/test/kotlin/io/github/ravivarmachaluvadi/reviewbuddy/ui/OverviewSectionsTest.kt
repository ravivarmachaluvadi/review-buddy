package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.SimpleColoredComponent
import com.intellij.ui.tree.ui.DefaultTreeUI
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.changes.FileReview
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroups
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchCommit
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiff
import io.github.ravivarmachaluvadi.reviewbuddy.diff.ChangedFile
import io.github.ravivarmachaluvadi.reviewbuddy.diff.FileChangeStatus
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.EditLines
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberEdit
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType
import io.github.ravivarmachaluvadi.reviewbuddy.sql.MapperStatements
import java.awt.Component
import java.awt.Container
import java.awt.Font
import java.awt.Point
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import java.nio.file.Path
import javax.accessibility.AccessibleContext
import javax.accessibility.AccessibleRole
import javax.accessibility.AccessibleState
import javax.swing.JComponent
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.tree.DefaultMutableTreeNode
import kotlin.math.min

/**
 * Phase 7f: the Overview's two sections, "Summary" and "Changed files", on the real panel in a headless IDE: opening and closing
 * them, opening code from the tree, and (phase 4g-3's rule, then for the table) nothing cut off in a narrow tool window. In
 * runIde on #18919 the window was about 570 px wide at 40% of the screen; the rows here are #18919's own, drawn by the tree's
 * real renderer at its real width.
 */
class OverviewSectionsTest : BasePlatformTestCase() {

    private lateinit var model: BranchReviewModel
    private lateinit var panel: OverviewPanel
    private val opened = ArrayList<String>()

    override fun setUp() {
        super.setUp()
        model = BranchReviewModel(project)
        Disposer.register(testRootDisposable, model)
        panel = newPanel()
    }

    override fun tearDown() {
        try {
            OverviewSections.forget(project)
        } finally {
            super.tearDown()
        }
    }

    private fun newPanel() = OverviewPanel(project, model) { how, review, member -> opened += "$how ${review.file.path.substringAfterLast('/')} ${member?.signature}" }
        .also { Disposer.register(testRootDisposable, it) }
        .also { panel -> UIUtil.findComponentOfType(panel, Tree::class.java)!!.let { it.setUI(DefaultTreeUI()) } } // tests have Swing's plain look otherwise

    private val mapperFolder = "dolphinscheduler-dao/src/main/resources/org/apache/dolphinscheduler/dao/mapper"

    /** A mapper whose paging query this branch escapes, as #18919 did in 16 of them: one statement changed, a same edit. */
    private fun mapper(name: String, table: String): FileReview {
        val base = """
            |<mapper namespace="org.apache.dolphinscheduler.dao.mapper.$name">
            |    <select id="queryPaging" resultType="map">
            |        select * from $table where name like concat('%', #{searchName}, '%')
            |    </select>
            |</mapper>
            |""".trimMargin()
        val branch = base.replace("like concat('%', #{searchName}, '%')", "like #{searchPattern} ESCAPE '!'")
        val mapping = MapperStatements.map(base, branch)!!
        val path = "$mapperFolder/$name.xml"
        return FileReview(
            ChangedFile(path, null, FileChangeStatus.MODIFIED, 4, 2, false), mapping.members, mapping.mechanical,
            ImportanceGroups.classify(path, emptySet(), mapping.mechanical), mapping.edits, mapper = true,
        )
    }

    private fun java(path: String, classFqn: String, signature: String, kind: ChangeKind = ChangeKind.MODIFIED): FileReview {
        val member = ChangedMember(MemberType.METHOD, classFqn, signature.substringBefore('('), signature, "$classFqn#$signature", kind, 10, 9)
        return FileReview(
            ChangedFile(path, null, FileChangeStatus.MODIFIED, 12, 3, false), listOf(member), false,
            ImportanceGroups.classify(path, emptySet(), mechanical = false),
        )
    }

    private fun doc(path: String) = FileReview(
        ChangedFile(path, null, FileChangeStatus.MODIFIED, 2, 0, false), emptyList(), false,
        ImportanceGroups.classify(path, emptySet(), mechanical = false),
    )

    private val files = listOf(
        java(
            "dolphinscheduler-api/src/main/java/org/apache/dolphinscheduler/api/exceptions/ApiExceptionHandler.java",
            "org.apache.dolphinscheduler.api.exceptions.ApiExceptionHandler", "exceptionHandler(ServiceException, HandlerMethod)",
        ),
        java(
            "dolphinscheduler-api/src/test/java/org/apache/dolphinscheduler/api/controller/WorkflowTaskLineageControllerTest.java",
            "org.apache.dolphinscheduler.api.controller.WorkflowTaskLineageControllerTest", "testQueryWorkFlowLineageByName()",
        ),
        java(
            "dolphinscheduler-task-plugin/dolphinscheduler-task-api/src/main/java/org/apache/dolphinscheduler/plugin/task/api/utils/ParameterUtils.java",
            "org.apache.dolphinscheduler.plugin.task.api.utils.ParameterUtils", "handleEscapes(String)", ChangeKind.DELETED,
        ),
        mapper("AlertPluginInstanceMapper", "t_ds_alert_plugin_instance"),
        mapper("ClusterMapper", "t_ds_cluster"),
        doc("docs/docs/en/guide/upgrade/incompatible.md"),
        doc("docs/docs/zh/guide/upgrade/incompatible.md"),
    )

    private val commits = listOf(
        BranchCommit("aaa1111", "[Improvement-18916][ApiServer] Preserve request values and escape LIKE keywords in the mapper, for every paging query of the API server"),
        BranchCommit("bbb2222", "[Improvement-18916][Task] Remove the unused ParameterUtils.handleEscapes method"),
    )

    private fun ready(commits: List<BranchCommit> = this.commits): ReviewSnapshot.Ready {
        val map = ChangeMap(BranchDiff("pr-18919", "master", "b995cec4", files.map { it.file }, commits = commits), files)
        assertEquals("the fixture needs the mappers' same edit", 1, map.sameEdits.size)
        return ReviewSnapshot.Ready(Path.of("C:/review-buddy-test/dolphinscheduler"), map, flows = null)
    }

    /** Shows #18919 in a tool window tab [width] by [height]. */
    private fun show(width: Int, height: Int = 900, snapshot: ReviewSnapshot = ready()): Tree {
        model.showForTests(snapshot)
        layOut(width, height)
        return tree
    }

    private fun layOut(width: Int, height: Int = 900) {
        panel.setSize(width, height)
        repeat(3) { layOut(panel) } // a row that wraps makes the tree taller, which can bring the scroll bar
    }

    private fun layOut(c: Container) {
        c.doLayout()
        c.components.filterIsInstance<Container>().forEach(::layOut)
    }

    private val tree get() = UIUtil.findComponentOfType(panel, Tree::class.java)!!
    private val summary get() = UIUtil.findComponentOfType(panel, SummaryRows::class.java)!!

    /** Shown, with a size, and so is every part around it. */
    private fun seen(c: Component): Boolean = c === panel || c.isVisible && c.width > 0 && c.height > 0 && seen(c.parent)

    private fun row(start: String): Int =
        (0 until tree.rowCount).first { OverviewTree.text((tree.getPathForRow(it).lastPathComponent as DefaultMutableTreeNode).userObject as OverviewNode).startsWith(start) }

    /** One line of a drawn row: its text, where it is in the tree, and the width it needs. */
    private data class DrawnLine(val text: String, val x: Int, val y: Int, val needs: Int, val height: Int)

    private fun lines(row: Int): List<DrawnLine> {
        val bounds = tree.getRowBounds(row)
        val drawn = tree.cellRenderer.getTreeCellRendererComponent(tree, tree.getPathForRow(row).lastPathComponent, false, true, false, row, false) as JComponent
        drawn.setBounds(0, 0, bounds.width, bounds.height)
        layOut(drawn)
        return UIUtil.findComponentsOfType(drawn, SimpleColoredComponent::class.java).filter { it.isVisible }
            .map { DrawnLine(it.getCharSequence(false).toString().trim(), bounds.x + it.x, bounds.y + it.y, it.preferredSize.width, it.height) }
    }

    private fun assertNothingCut(width: Int) {
        val visible = tree.visibleRect.width
        assertTrue("the tree has its room: $visible of $width", visible in width - JBUI.scale(30)..width)
        for (row in 0 until tree.rowCount) {
            val bounds = tree.getRowBounds(row)
            for (line in lines(row)) {
                assertTrue("row $row is cut off at $visible px: $line", line.x + line.needs <= visible)
                assertTrue("row $row, ${bounds.height} px tall, cuts $line", line.y + line.height <= bounds.y + bounds.height)
            }
        }
        fun letters(text: String) = text.filterNot(Char::isWhitespace)
        val texts = UIUtil.findComponentsOfType(summary, WrappedText::class.java)
        assertTrue(texts.size >= 8)
        for (text in texts) {
            val lines = text.drawnLines()
            assertEquals("every word is there", letters(text.text), letters(lines.joinToString("") { it.first }))
            lines.forEach { (line, needs) -> assertTrue("cut off at ${text.width} px: $line needs $needs", needs <= text.width) }
            assertTrue("$lines need ${text.preferredHeight(text.width)} px of ${text.height}", text.preferredHeight(text.width) <= text.height)
            assertTrue("inside the summary", text.x + text.width <= summary.visibleRect.width && text.y + text.height <= summary.height)
        }
    }

    // ---- nothing cut off ----

    /** About 570 px: the tool window's width at 40% of a 2880 px screen in the phase 4c screenshot, less the scroll bar. */
    fun testAt40PercentEveryRowShowsItsWholeText() {
        show(NARROW)
        assertNothingCut(NARROW)
        val rows = (0 until tree.rowCount).map { row -> lines(row).map { it.text } }
        assertTrue("$rows", rows.any { it.size > 1 && it.joinToString("  ") == "AlertPluginInstanceMapper.xml  dolphinscheduler-dao › mapper  Modified  +4 −2  1 statement changed, 1 same edit" })
        assertEquals(
            "the two same-name upgrade notes are told apart",
            listOf("incompatible.md  docs › en › upgrade  Modified  +2 −0", "incompatible.md  docs › zh › upgrade  Modified  +2 −0"),
            rows.map { it.joinToString("  ") }.filter { it.startsWith("incompatible.md") },
        )
    }

    /** Narrower than anybody uses it, with names longer than a line. */
    fun testVeryNarrowStillNothingIsCut() {
        show(300)
        assertNothingCut(300)
    }

    /**
     * Whatever font the tree has: measured with the font alone, rows were cut off on a Mac and on Linux. In a size that isn't
     * whole a piece can need more room after a bold one than by itself, so a line has to be measured as a whole.
     */
    fun testNothingIsCutInAnyFont() {
        val endless = "select " + "x".repeat(50_000)
        val long = files.map { file -> if (!file.mapper) file else file.copy(edits = file.edits.mapValues { EditLines(listOf("a"), listOf(endless)).let { line -> MemberEdit(line, line) } }) }
        val ready = ready()
        val wrong = ArrayList<String>()
        var wrapped = 0
        for (snapshot in listOf(ready, ready.copy(map = ChangeMap(ready.map.diff, long)))) {
            show(WIDE, snapshot = snapshot)
            for (name in listOf(Font.DIALOG, Font.SANS_SERIF, Font.SERIF, Font.MONOSPACED)) for (size in listOf(9.5f, 12f, 13f, 17.3f)) {
                tree.font = Font(name, Font.PLAIN, 12).deriveFont(size)
                for (width in listOf(1200, 777, NARROW, 401, 300, NARROW)) {
                    layOut(width)
                    val case = "$name $size at $width px"
                    // IntelliJ measures a row when it draws it, and takes one line for it until then
                    tree.printAll(BufferedImage(tree.width, tree.height, BufferedImage.TYPE_INT_RGB).graphics)
                    val last = tree.getRowBounds(tree.rowCount - 1).y // asked first, as below
                    val above = (0 until tree.rowCount - 1).sumOf { tree.getRowBounds(it).height } + tree.getRowBounds(0).y
                    if (last != above) wrong += "$case: the last row is at $last, the rows above it end at $above"
                    val visible = tree.visibleRect.width
                    for (row in 0 until tree.rowCount) {
                        val lines = lines(row)
                        if (lines.size > 1) wrapped++
                        lines.filter { it.x + it.needs > visible }.mapTo(wrong) { "$case: row $row is cut off at $visible px: $it" }
                    }
                }
            }
        }
        assertTrue("$wrapped rows wrap", wrapped > 500) // else this shows nothing
        assertTrue("${wrong.size} wrong, such as\n${wrong.take(5).joinToString("\n") { it.take(300) }}", wrong.isEmpty())
    }

    /** With room to spare every row is one line. */
    fun testWideEveryRowIsOneLineAndAfterNarrowingAgainToo() {
        show(WIDE)
        fun heights() = (0 until tree.rowCount).map { tree.getRowBounds(it).height }
        assertNothingCut(WIDE)
        for (row in 0 until tree.rowCount) assertEquals("${lines(row)}", 1, lines(row).size)
        val before = heights()
        assertEquals("all rows are equally tall", 1, before.distinct().size)
        layOut(NARROW)
        draw() // IntelliJ measures a row when it draws it, and may take one line for it until then
        val last = tree.getRowBounds(tree.rowCount - 1) // asked first: a tree measures a row it is asked for, but not the ones above it
        assertTrue("some rows wrap", heights().max() > before.max())
        assertNothingCut(NARROW)
        for (row in 1 until tree.rowCount) assertEquals("row $row starts where the one above ends", tree.getRowBounds(row - 1).let { it.y + it.height }, tree.getRowBounds(row).y)
        assertEquals("the rows above it were measured again too", heights().dropLast(1).sum() + tree.getRowBounds(0).y, last.y)
        layOut(WIDE)
        assertEquals(before, heights())
    }

    /**
     * Made narrower, the tree is right the first time it is drawn, not only the next time: also when the rows that now wrap bring a scroll bar,
     * which takes more of the width while the rows are being measured.
     */
    fun testRightTheFirstTimeItIsDrawnAfterNarrowing() {
        var bars = 0
        for (height in 500..1100 step 50) {
            show(WIDE, height)
            draw()
            val barBefore = tree.height > tree.parent.height
            layOut(NARROW, height)
            if (!barBefore && tree.height > tree.parent.height) bars++
            val first = draw()
            layOut(NARROW, height)
            assertTrue("$height px high", first.contentEquals(draw()))
        }
        assertTrue("at $bars heights the scroll bar comes with the wrapping", bars > 0) // else this shows less than it says
    }

    /** All rows of the tree as they are on the screen, by their pixels. Below the last one is some empty space, on Windows not always the same. */
    private fun draw(): IntArray {
        val picture = BufferedImage(tree.width, tree.height, BufferedImage.TYPE_INT_RGB).also { tree.paint(it.graphics) }
        val end = tree.getRowBounds(tree.rowCount - 1).let { it.y + it.height }
        assertTrue("$end px of rows in ${tree.height}", tree.height == tree.parent.height || tree.height - end in 0..JBUI.scale(30)) // a short tree fills the view
        return picture.getRGB(0, 0, picture.width, end, null, 0, picture.width)
    }

    /** Every line of a row is really painted: something is drawn where it stands. */
    fun testEveryLineIsPainted() {
        show(NARROW)
        val picture = BufferedImage(tree.width, tree.height, BufferedImage.TYPE_INT_RGB)
        // On a Mac the tree isn't opaque: the viewport behind it paints the background, and black text on a black picture isn't seen
        picture.graphics.let { it.color = tree.background; it.fillRect(0, 0, picture.width, picture.height) }
        tree.printAll(picture.graphics)
        for (row in 0 until tree.rowCount) for (line in lines(row)) {
            val colours = (line.x until min(line.x + line.needs, picture.width)).flatMap { x -> (line.y until line.y + line.height).map { y -> picture.getRGB(x, y) } }
            val drawn = colours.distinct().size > 1 // else it is all background
            assertTrue("nothing is drawn for $line", drawn)
        }
    }

    /** The lines of one row sit together: the next one right under the last, below the name and not below the icon. */
    fun testTheLinesOfARowSitTogether() {
        show(NARROW)
        val lines = lines(row("WorkflowTaskLineageControllerTest.java"))
        assertTrue("$lines", lines.size > 1)
        val (first, second) = lines
        assertEquals(first.y + first.height, second.y)
        assertTrue("one line of text apart, not a whole row: $second", second.height <= tree.getFontMetrics(tree.font).height + JBUI.scale(2))
        assertTrue("$first $second", second.x > tree.getRowBounds(row("WorkflowTaskLineageControllerTest.java")).x + JBUI.scale(8))
    }

    /** One endless line of code or commit message can't fill the window: its start shows, the tooltip has more of it. */
    fun testAnEndlessLineIsShortened() {
        val endless = "select " + "x".repeat(50_000)
        val long = files.map { file -> if (!file.mapper) file else file.copy(edits = file.edits.mapValues { EditLines(listOf("a"), listOf(endless)).let { line -> MemberEdit(line, line) } }) }
        val ready = ready(listOf(BranchCommit("aaa1111", endless)))
        show(NARROW, snapshot = ready.copy(map = ChangeMap(ready.map.diff, long)))
        val row = row("Same edit in 2 statements")
        val lines = lines(row)
        assertTrue("${lines.size} lines", lines.size in 5..12 && lines.last().text.endsWith("…"))
        val drawn = tree.cellRenderer.getTreeCellRendererComponent(tree, tree.getPathForRow(row).lastPathComponent, false, true, false, row, false) as JComponent
        assertTrue("the tooltip has more, and says how much is missing", "x".repeat(2_000) in drawn.toolTipText && " more characters" in drawn.toolTipText)
        assertTrue("${summary.height} px", summary.height < 600 && "xxx…" in panel.headerText)
        assertTrue("the tooltip has more, and says how much is missing", "x".repeat(2_000) in summary.toolTipText && " more characters" in summary.toolTipText)
        assertNothingCut(NARROW)
    }

    /** Many commits must not push the files out of the window; the rest of the summary is a scroll away. */
    fun testALongSummaryLeavesRoomForTheFiles() {
        show(NARROW, 500, ready((1..12).map { BranchCommit("c$it", "Commit number $it, with a subject that is long enough to need two lines in a window of this width") }))
        assertTrue("${tree.visibleRect}", tree.visibleRect.height >= JBUI.scale(150))
        val before = summary.visibleRect.height
        assertTrue("it scrolls: ${summary.height} px in $before", summary.height > before && summary.height >= summary.preferredSize.height)
        click(panel.filesTitle)
        assertTrue("with the files closed it gets their room", summary.visibleRect.height > before + JBUI.scale(50))
    }

    // ---- sections ----

    private fun click(c: JComponent) {
        val at = Point(c.width / 3, c.height / 2)
        val deepest = SwingUtilities.getDeepestComponentAt(c, at.x, at.y)
        val target = generateSequence(deepest) { it.parent }.first { it.mouseListeners.isNotEmpty() } // as Swing finds it
        val p = SwingUtilities.convertPoint(c, at, target)
        for (id in CLICK) target.dispatchEvent(MouseEvent(target, id, System.currentTimeMillis(), 0, p.x, p.y, 1, false, MouseEvent.BUTTON1))
        layOut(panel.width, panel.height)
    }

    private fun press(c: JComponent, key: String) {
        val action = c.getInputMap(JComponent.WHEN_FOCUSED).get(KeyStroke.getKeyStroke(key))?.let(c.actionMap::get)
        assertNotNull("$key does something", action)
        action!!.actionPerformed(ActionEvent(c, ActionEvent.ACTION_PERFORMED, key))
        layOut(panel.width, panel.height)
    }

    fun testAClickOnATitleClosesAndOpensItsSection() {
        show(NARROW)
        assertEquals(listOf("Summary", "Changed files"), listOf(panel.summaryTitle.title, panel.filesTitle.title))
        assertTrue("both start open", seen(summary) && seen(tree))
        assertEquals("open, the title says nothing twice", "", panel.summaryTitle.detailShown)
        val treeHeight = tree.visibleRect.height

        click(panel.summaryTitle)
        assertFalse(seen(summary))
        assertTrue("the title stays", seen(panel.summaryTitle))
        assertEquals(CLOSED, panel.summaryTitle.detailShown)
        assertTrue("the files get the room", tree.visibleRect.height > treeHeight)

        click(panel.filesTitle)
        assertFalse(seen(tree))
        assertTrue(seen(panel.filesTitle))
        assertEquals("7 files", panel.filesTitle.detailShown)

        click(panel.summaryTitle)
        click(panel.filesTitle)
        assertTrue(seen(summary) && seen(tree))
        assertEquals("", panel.filesTitle.detailShown)
    }

    /** The numbers of the closed summary wrap too, instead of ending in "...". */
    fun testTheClosedSummaryIsNotCutOff() {
        show(300)
        click(panel.summaryTitle)
        val text = UIUtil.findComponentsOfType(panel.summaryTitle, WrappedText::class.java).single { it.text == CLOSED }
        assertTrue("${text.drawnLines()}", text.drawnLines().size > 1 && text.drawnLines().all { it.second <= text.width })
        assertTrue(text.height >= text.preferredHeight(text.width) && text.y + text.height <= panel.summaryTitle.height)
    }

    fun testTheKeyboardOpensAndClosesASection() {
        show(NARROW)
        assertTrue(panel.summaryTitle.isFocusable && panel.filesTitle.isFocusable)
        for (key in listOf("SPACE", "ENTER")) {
            press(panel.filesTitle, key)
            assertFalse(key, seen(tree))
            press(panel.filesTitle, key)
            assertTrue(key, seen(tree))
        }
        repeat(2) { press(panel.summaryTitle, "LEFT") }
        assertFalse("Left closes, and a closed one stays closed", seen(summary))
        repeat(2) { press(panel.summaryTitle, "RIGHT") }
        assertTrue("Right opens, and an open one stays open", seen(summary))
    }

    fun testAScreenReaderSaysWhatIsOpenAndCanChangeIt() {
        show(NARROW)
        val title = panel.summaryTitle.accessibleContext
        fun has(state: AccessibleState) = title.accessibleStateSet.contains(state)
        assertEquals("Summary", title.accessibleName)
        assertEquals(AccessibleRole.PUSH_BUTTON, title.accessibleRole)
        assertTrue("${title.accessibleStateSet}", has(AccessibleState.EXPANDABLE) && has(AccessibleState.EXPANDED) && has(AccessibleState.FOCUSABLE))
        val told = ArrayList<Any?>()
        title.addPropertyChangeListener { if (it.propertyName == AccessibleContext.ACCESSIBLE_STATE_PROPERTY) told += it.newValue }

        assertEquals(1, title.accessibleAction.accessibleActionCount)
        assertTrue(title.accessibleAction.doAccessibleAction(0))
        assertFalse(seen(summary))
        assertTrue("${title.accessibleStateSet}", has(AccessibleState.COLLAPSED) && !has(AccessibleState.EXPANDED))
        assertEquals("it is told at once", listOf<Any?>(AccessibleState.COLLAPSED), told)
        assertEquals("Summary: $CLOSED", title.accessibleName)
    }

    /** What the summary and a file's row say reaches a screen reader whole, also when it is drawn on two lines. */
    fun testAScreenReaderReadsTheSummaryAndTheRows() {
        show(NARROW)
        assertTrue(summary.isFocusable)
        val read = summary.accessibleContext.accessibleDescription
        assertTrue(read, "Size: 7 files changed, 48 insertions(+), 13 deletions(-)" in read && "Methods: 3 changed in 3 classes: 2 in main code, 1 in tests" in read)
        val row = row("ClusterMapper.xml")
        val drawn = tree.cellRenderer.getTreeCellRendererComponent(tree, tree.getPathForRow(row).lastPathComponent, false, true, false, row, false)
        assertEquals("ClusterMapper.xml  dolphinscheduler-dao › mapper  Modified  +4 −2  1 statement changed, 1 same edit", drawn.accessibleContext.accessibleName)
    }

    fun testOpenAndClosedIsRemembered() {
        show(NARROW)
        click(panel.summaryTitle)
        newPanel().let { assertEquals(listOf(false, true), listOf(it.summaryTitle.isOpen, it.filesTitle.isOpen)) }
        click(panel.filesTitle)
        click(panel.summaryTitle)
        newPanel().let { assertEquals(listOf(true, false), listOf(it.summaryTitle.isOpen, it.filesTitle.isOpen)) }
    }

    /** A message, such as "no base branch", shows in a closed Summary as well. */
    fun testAMessageIsSeenWithTheSummaryClosed() {
        show(NARROW)
        click(panel.summaryTitle)
        show(NARROW, snapshot = ReviewSnapshot.Message("No master or main branch found", "Create or fetch master"))
        assertEquals("No master or main branch found", panel.summaryTitle.detailShown)
        click(panel.summaryTitle)
        assertEquals("No master or main branch found\nCreate or fetch master", panel.headerText)
        assertEquals("no files are left from before", 0, tree.rowCount)
        assertEquals("No master or main branch found", tree.emptyText.text)
        click(panel.filesTitle)
        assertEquals("no count of files that aren't there", "", panel.filesTitle.detailShown)
    }

    /** "Check out a feature branch" stood below "Comparing…" on every branch, until its files were there (phase 7q). */
    fun testWhileItComparesNoBranchIsAskedFor() {
        show(NARROW, snapshot = ReviewSnapshot.Message("No master or main branch found", "Create or fetch master"))
        show(NARROW, snapshot = ReviewSnapshot.Comparing)
        assertEquals("Comparing with the base branch…", panel.headerText)
        assertEquals("", tree.emptyText.text)
        assertEquals("before the first word of the model", "", UIUtil.findComponentOfType(newPanel(), Tree::class.java)!!.emptyText.text)
    }

    // ---- opening from the tree ----

    private fun doubleClick(row: Int) {
        val at = tree.getRowBounds(row).let { Point(it.x + JBUI.scale(30), it.y + it.height - 4) } // on its last line
        tree.setSelectionRow(row)
        for (count in 1..2) for (id in CLICK) tree.dispatchEvent(MouseEvent(tree, id, System.currentTimeMillis(), 0, at.x, at.y, count, false, MouseEvent.BUTTON1))
    }

    private fun act(name: String) {
        val action = ActionUtil.getActions(panel).single { it.templatePresentation.text == name }
        assertTrue("$name has its keys", action.shortcutSet.shortcuts.isNotEmpty())
        val event = TestActionEvent.createTestEvent(action)
        action.update(event)
        assertTrue("$name is enabled", event.presentation.isEnabled)
        action.actionPerformed(event)
    }

    /** What the table did is done from the tree: a file's row, a file under its same edit, and a method. */
    fun testDoubleClickEnterDiffAndEditWorkFromTheTree() {
        show(NARROW)
        val expected = listOf(
            "ApiExceptionHandler.java" to "ApiExceptionHandler.java null",
            "ClusterMapper.xml" to "ClusterMapper.xml null",
            "exceptionHandler(" to "ApiExceptionHandler.java exceptionHandler(ServiceException, HandlerMethod)",
        )
        for ((start, target) in expected) {
            opened.clear()
            doubleClick(row(start))
            tree.keyListeners.forEach { it.keyPressed(KeyEvent(tree, KeyEvent.KEY_PRESSED, 0, 0, KeyEvent.VK_ENTER, '\n')) }
            act("Show Diff Against Base")
            act("Open in Editor")
            assertEquals(start, listOf("OPEN $target", "OPEN $target", "DIFF $target", "OPEN $target"), opened)
        }
    }

    /** A copied row is what the row says, not the plugin's own data. */
    fun testACopiedRowIsItsText() {
        show(WIDE)
        val row = row("ParameterUtils.java")
        assertEquals(
            "ParameterUtils.java · dolphinscheduler-task-api › utils · Modified · +12 −3 · 1 method changed",
            tree.convertValueToText(tree.getPathForRow(row).lastPathComponent, false, true, false, row, false),
        )
    }

    private companion object {
        const val NARROW = 560
        const val WIDE = 1900
        const val CLOSED = "7 files, +48 −13 · 3 methods in 3 classes · 2 SQL statements · finding entry points…"
        val CLICK = listOf(MouseEvent.MOUSE_PRESSED, MouseEvent.MOUSE_RELEASED, MouseEvent.MOUSE_CLICKED)
    }
}
