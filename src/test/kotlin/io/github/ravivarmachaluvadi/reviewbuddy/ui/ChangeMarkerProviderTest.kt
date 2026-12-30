package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.icons.AllIcons
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.ex.EditorGutterComponentEx
import com.intellij.openapi.editor.impl.DocumentMarkupModel
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.util.Disposer
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiMethod
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.changes.FileReview
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroups
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiff
import io.github.ravivarmachaluvadi.reviewbuddy.diff.ChangedFile
import io.github.ravivarmachaluvadi.reviewbuddy.diff.FileChangeStatus
import io.github.ravivarmachaluvadi.reviewbuddy.graph.Effort
import io.github.ravivarmachaluvadi.reviewbuddy.graph.EntryPoint
import io.github.ravivarmachaluvadi.reviewbuddy.graph.EntryPointKind
import io.github.ravivarmachaluvadi.reviewbuddy.graph.Flow
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowMap
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowStep
import io.github.ravivarmachaluvadi.reviewbuddy.graph.MethodNode
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ReadingItem
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ReadingSection
import io.github.ravivarmachaluvadi.reviewbuddy.hints.CallerCount
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType
import java.nio.file.Path

/**
 * The gutter marker in a real editor: on the name line of each method the branch changed, found by its key (class, name,
 * parameter types), not its line, so local edits and overloads don't put it on the wrong method. Registered for Java in
 * plugin.xml, so IntelliJ lists it under Settings › Editor › General › Gutter Icons; a click opens the method's diff.
 */
class ChangeMarkerProviderTest : LightJavaCodeInsightFixtureTestCase() {

    private lateinit var model: BranchReviewModel

    /** Where the light test project keeps its sources; the change map's paths are relative to it, as to a repository. */
    private val root = Path.of("/src")
    private val path = "shop/OrderService.java"

    private val text = """
        package shop;
        public class OrderService {
            public long placeOrder(Order order, String code) { return total(order); }
            long total(Order order) { return 1; }
            long total(Order order, int count) { return 2; }
        }
    """.trimIndent()

    private val placeOrder = member("placeOrder(Order,String)", ChangeKind.MODIFIED, line = 2)
    private val totalTwo = member("total(Order,int)", ChangeKind.ADDED, line = 4)

    override fun setUp() {
        super.setUp()
        model = project.service<BranchReviewModel>()
        project.service<ChangeMarkers>() // listening before the first snapshot, as in the IDE
        model.showForTests(ReviewSnapshot.Message("reset", "")) // light tests share one project
        myFixture.addFileToProject("shop/Order.java", "package shop;\npublic class Order { }\n")
    }

    override fun tearDown() {
        try {
            model.showForTests(ReviewSnapshot.Message("reset", ""))
        } finally {
            super.tearDown()
        }
    }

    private fun ready(reviewPath: String = path, members: List<ChangedMember> = listOf(placeOrder, totalTwo), why: String = "may be called dynamically (no entry point found)"): ReviewSnapshot.Ready {
        val review = FileReview(ChangedFile(reviewPath, null, FileChangeStatus.MODIFIED, 2, 1, false), members, false, ImportanceGroups.classify(reviewPath, emptySet(), false))
        val flow = Flow(
            EntryPoint(EntryPointKind.HTTP, "POST /orders"),
            FlowStep(MethodNode("shop.OrderController#create(Order)", "OrderController.create", null, null), null, listOf(FlowStep(MethodNode(placeOrder.key, "OrderService.placeOrder", null, null), ChangeKind.MODIFIED, emptyList()))),
        )
        val flows = FlowMap(
            listOf(flow),
            listOf(
                ReadingItem(placeOrder, reviewPath, ReadingSection.FLOW, "POST /orders", null),
                ReadingItem(totalTwo, reviewPath, ReadingSection.NO_FLOW, null, why),
            ),
            Effort.score(2, 0, 0, 1),
        )
        return ReviewSnapshot.Ready(
            root, ChangeMap(BranchDiff("feature/x", "master", "1a2b3c4d", listOf(review.file)), listOf(review)), flows,
            hints = emptyList(), callers = mapOf(placeOrder.key to CallerCount(1, 0), totalTwo.key to CallerCount(0, 0)),
        )
    }

    /** "line: tooltip" of each Review Buddy marker in the open editor, top to bottom. Whether a line needs the box that wraps it depends on the font. */
    private fun ourMarkers(): List<String> = markersAsDrawn().map { it.replace(BOX, "").replace("</div>", "") }

    private fun markersAsDrawn(): List<String> = myFixture.findAllGutters()
        .filterIsInstance<LineMarkerInfo.LineMarkerGutterIconRenderer<*>>()
        .filter { it.icon == ChangeMarkerProvider.ICON }
        .map { "${myFixture.editor.document.getLineNumber(it.lineMarkerInfo.startOffset) + 1}: ${it.tooltipText}" }
        .sorted()

    private fun open(content: String = text): PsiFile {
        val file = myFixture.addFileToProject(path, content)
        myFixture.configureFromExistingVirtualFile(file.virtualFile)
        return file
    }

    fun testEachChangedMethodHasAMarkerWithItsSummaryAndNoOtherMethodDoes() {
        model.showForTests(ready())
        open()
        assertEquals(
            listOf(
                "3: <html>Modified · 1 caller · in POST /orders<br>Reached from: POST /orders<br>Reading order: 1 of 2<br><i>Click to open its diff</i></html>",
                "5: <html>Added · no callers in this project · on no flow: may be called dynamically (no entry point found)<br>Reading order: 2 of 2<br><i>Click to open its diff</i></html>",
            ),
            ourMarkers(),
        )
    }

    /** As wide as the window, a line was cut off at the right (phase 7r). */
    fun testALongLineOfAMarkersTooltipWraps() {
        model.showForTests(ready(why = "nothing in the code calls it ".repeat(10)))
        open()
        assertEquals(listOf(false, true), markersAsDrawn().map { BOX in it })
    }

    /** The branch's line numbers are old news once the reviewer edits the file; the key still finds the method. */
    fun testLocalEditsAboveTheMethodDontMoveTheMarkerOffIt() {
        model.showForTests(ready())
        open(text.replace("public class OrderService {", "// one\n// two\n// three\npublic class OrderService {"))
        assertEquals(listOf(6, 8), ourMarkers().map { it.substringBefore(':').toInt() })
    }

    /** The same class and method in another folder is another file: only the file's own path finds its markers. */
    fun testNoMarkersWhenTheComparisonIsAboutAnotherFile() {
        model.showForTests(ready(reviewPath = "other/OrderService.java"))
        open()
        assertEquals(emptyList<String>(), ourMarkers())
    }

    /**
     * A file already open when the comparison finishes gets its markers without being reopened or edited, and loses them
     * when there is nothing to compare: the real redraw asks IntelliJ to highlight it again.
     */
    fun testAnOpenFileGetsItsMarkersWhenTheComparisonArrives() {
        open()
        assertEquals("nothing compared yet", emptyList<String>(), ourMarkers())
        model.showForTests(ready())
        assertEquals(listOf(3, 5), ourMarkers().map { it.substringBefore(':').toInt() })
        model.showForTests(ReviewSnapshot.Message("This project is not a git repository", ""))
        assertEquals(emptyList<String>(), ourMarkers())
    }

    /**
     * Uninstalling or updating the plugin (phase 4j-4): IntelliJ redraws only the editors on screen, so the icons in a
     * background tab stayed, held the plugin's classes, and IntelliJ asked for a restart ("class loader cannot be
     * unloaded"). Review Buddy takes its icons away itself, and leaves everybody else's.
     */
    fun testUnloadingThePluginTakesItsIconsOutOfEveryOpenEditor() {
        model.showForTests(ready())
        open()
        assertEquals(2, ourMarkers().size)
        val document = myFixture.editor.document
        val markup = DocumentMarkupModel.forDocument(document, project, true)
        val other = object : GutterIconRenderer() {
            override fun getIcon() = AllIcons.General.Add
            override fun equals(other: Any?) = this === other
            override fun hashCode() = 1
        }
        markup.addRangeHighlighter(null, 0, 1, HighlighterLayer.LAST, HighlighterTargetArea.EXACT_RANGE).gutterIconRenderer = other
        val gutter = myFixture.editor.gutter as EditorGutterComponentEx
        gutter.revalidateMarkup() // sees the icon just added
        // Asked for once, the gutter keeps the icons of every line until it is told that they changed
        fun iconsPerLine() = (0 until document.lineCount).map { gutter.getGutterRenderers(it).size }
        assertEquals(listOf(1, 0, 1, 0, 1, 0), iconsPerLine())

        Disposer.dispose(ChangeMarkers(project)) // what IntelliJ does with the project's service when it unloads the plugin

        assertEquals(listOf<Any>(other), markup.allHighlighters.mapNotNull { it.gutterIconRenderer })
        assertEquals(listOf(1, 0, 0, 0, 0, 0), iconsPerLine())
    }

    /** Settings › Editor › General › Gutter Icons lists the provider by this name, so the markers can be switched off. */
    fun testItIsNamedForTheGutterIconsSettings() {
        assertEquals("Review Buddy: changed methods", ChangeMarkerProvider().name)
    }

    fun testAClickOpensTheDiffOfThatMethodOnly() {
        val shown = ready()
        model.showForTests(shown)
        val file = open() as PsiJavaFile
        val opened = ArrayList<String>()
        val provider = ChangeMarkerProvider { _, ready, mark -> opened += "${mark.member.key} in ${ready.map.diff.branch}" }
        val methods = file.classes.single().methods.associateBy { "${it.name}/${it.parameterList.parametersCount}" }

        val info = provider.getLineMarkerInfo(methods.getValue("placeOrder/2").nameIdentifier!!)
        assertNotNull("a marker on the changed method's name", info)
        @Suppress("UNCHECKED_CAST")
        (info as LineMarkerInfo<com.intellij.psi.PsiElement>).navigationHandler!!.navigate(null, info.element!!)
        assertEquals(listOf("${placeOrder.key} in feature/x"), opened)

        assertNull("an unchanged overload", provider.getLineMarkerInfo(methods.getValue("total/1").nameIdentifier!!))
        assertNull("only the name carries the marker", provider.getLineMarkerInfo(methods.getValue("placeOrder/2").body!!))
        assertNull("nor the method as a whole", provider.getLineMarkerInfo(methods.getValue("placeOrder/2") as PsiMethod))
    }

    private fun member(signature: String, kind: ChangeKind, line: Int) = ChangedMember(
        MemberType.METHOD, "shop.OrderService", signature.substringBefore('('), signature, "shop.OrderService#$signature", kind, line, if (kind == ChangeKind.ADDED) null else line,
    )

    private companion object {
        val BOX = Regex("<div style=[^>]*>")
    }
}
