package io.github.ravivarmachaluvadi.reviewbuddy.sql

import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.changes.FileReview
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroups
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiff
import io.github.ravivarmachaluvadi.reviewbuddy.diff.ChangedFile
import io.github.ravivarmachaluvadi.reviewbuddy.diff.FileChangeStatus
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowBuilder
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowText
import io.github.ravivarmachaluvadi.reviewbuddy.review.ReviewFingerprint
import io.github.ravivarmachaluvadi.reviewbuddy.review.ReviewTicks
import io.github.ravivarmachaluvadi.reviewbuddy.review.Tickable
import io.github.ravivarmachaluvadi.reviewbuddy.tour.TourBuilder
import io.github.ravivarmachaluvadi.reviewbuddy.tour.TourNotes
import io.github.ravivarmachaluvadi.reviewbuddy.tour.TourText
import java.nio.file.Path

/**
 * Phase 4f-1: a mapper XML file's changed statements are members of the review like methods: each is in the reading order
 * (on no flow here: the project has no OrderMapper interface), a Tour step of its own with its own Reviewed tick, instead of one step for the whole
 * file. A statement's tick holds while its own text is unchanged.
 */
class StatementsInTheReviewTest : LightJavaCodeInsightFixtureTestCase() {

    private val mapperPath = "src/main/resources/mapper/OrderMapper.xml"
    private val ymlPath = "src/main/resources/application.yml"

    private val base = """
        |<mapper namespace="shop.OrderMapper">
        |    <select id="findOpen" resultType="shop.Order">select * from orders where status = 'NEW'</select>
        |    <update id="touch">update orders set updated = now()</update>
        |</mapper>
        |""".trimMargin()

    private val branch = """
        |<mapper namespace="shop.OrderMapper">
        |    <select id="findOpen" resultType="shop.Order">select * from orders where status in ('NEW', 'PAID')</select>
        |    <update id="touch">update orders set updated = now()</update>
        |    <update id="markPaid">update orders set status = 'PAID' where id = #{id}</update>
        |</mapper>
        |""".trimMargin()

    private fun map(): ChangeMap {
        val mapping = MapperStatements.map(base, branch)!!
        val files = listOf(
            FileReview(ChangedFile(mapperPath, null, FileChangeStatus.MODIFIED, 2, 1, false), mapping.members, mapping.mechanical,
                ImportanceGroups.classify(mapperPath, emptySet(), mapping.mechanical), mapping.edits, mapper = true),
            FileReview(ChangedFile(ymlPath, null, FileChangeStatus.MODIFIED, 1, 1, false), emptyList(), false, ImportanceGroups.classify(ymlPath, emptySet(), false)),
        )
        return ChangeMap(BranchDiff("feature/paid", "master", "1a2b3c4d", files.map { it.file }), files)
    }

    fun testStatementsWhoseMapperIsntInTheProjectAreOnNoFlowAndSaySo() {
        val flows = FlowBuilder(project).build(map())
        assertEquals(
            listOf(
                "Not on any flow · OrderMapper: select findOpen · its mapper method OrderMapper.findOpen isn't in the project",
                "Not on any flow · OrderMapper: update markPaid · its mapper method OrderMapper.markPaid isn't in the project",
            ),
            FlowText.readingOrder(flows),
        )
    }

    fun testEachStatementIsATourStepAndTheMapperFileIsNoLongerOneStep() {
        val map = map()
        val tour = TourBuilder.build(map, FlowBuilder(project).build(map), TourNotes())
        assertEquals(
            listOf(
                "1. OrderMapper: select findOpen · Modified · Not on any flow: its mapper method OrderMapper.findOpen isn't in the project",
                "2. OrderMapper: update markPaid · Added · Not on any flow: its mapper method OrderMapper.markPaid isn't in the project",
                "3. $ymlPath · Modified · Other files: Config & migrations",
            ),
            tour.steps.mapIndexed { i, step -> TourText.row(step, i + 1) },
        )
    }

    fun testEachStatementHasATickOfItsOwnFingerprintedFromItsFile() {
        val map = map()
        val root = Path.of("C:/repo")
        assertEquals(
            listOf(
                Tickable.Statement(root, mapperPath, map.files[0].members[0]),
                Tickable.Statement(root, mapperPath, map.files[0].members[1]),
                Tickable.WholeFile(root, ymlPath),
            ),
            ReviewTicks.items(root, map, FlowBuilder(project).build(map)),
        )
    }

    fun testAStatementsFingerprintChangesWithItsOwnTextOnly() {
        val findOpen = map().files[0].members.first { it.name == "findOpen" }
        val ticked = ReviewFingerprint.ofStatement(branch, findOpen)
        assertFalse(ticked == ReviewFingerprint.ABSENT)
        assertEquals("reformatted", ticked, ReviewFingerprint.ofStatement(branch.replace(" where status", "\n        where status"), findOpen))
        assertEquals("another statement edited", ticked, ReviewFingerprint.ofStatement(branch.replace("set updated = now()", "set updated = now(), version = version + 1"), findOpen))
        assertFalse("its own text edited", ticked == ReviewFingerprint.ofStatement(branch.replace("'PAID')", "'PAID', 'SHIPPED')"), findOpen))
        assertEquals("gone from the file", ReviewFingerprint.ABSENT, ReviewFingerprint.ofStatement(branch.replace(Regex("<select.*</select>"), ""), findOpen))
        assertEquals("no file", ReviewFingerprint.ABSENT, ReviewFingerprint.ofStatement(null as String?, findOpen))
    }
}
