package io.github.ravivarmachaluvadi.reviewbuddy.ui

import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.changes.EditGroup
import io.github.ravivarmachaluvadi.reviewbuddy.changes.EditMember
import io.github.ravivarmachaluvadi.reviewbuddy.changes.FileReview
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroups
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiff
import io.github.ravivarmachaluvadi.reviewbuddy.diff.ChangedFile
import io.github.ravivarmachaluvadi.reviewbuddy.diff.FileChangeStatus
import io.github.ravivarmachaluvadi.reviewbuddy.hints.CallerCount
import io.github.ravivarmachaluvadi.reviewbuddy.hints.HintGroups
import io.github.ravivarmachaluvadi.reviewbuddy.hints.Hint
import io.github.ravivarmachaluvadi.reviewbuddy.hints.HintKind
import io.github.ravivarmachaluvadi.reviewbuddy.hints.ReviewGuides
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.EditLines
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Path

/**
 * What the Hints tab shows, as text: the risk hints grouped by rule, each group with why it matters, then the team's
 * review guide as tick boxes. And where a double-click on each hint goes.
 */
class HintsTreeTest {

    private val servicePath = "src/main/java/shop/order/OrderService.java"
    private val controllerPath = "src/main/java/shop/order/OrderController.java"
    private val configPath = "src/main/resources/application.yml"
    private val v1Path = "src/main/resources/db/migration/V1__create_orders.sql"
    private val v2Path = "src/main/resources/db/migration/V2__add_discount.sql"

    private val placeOrder = member("shop.order.OrderService", "placeOrder(Order, String)", line = 20)
    private val create = member("shop.order.OrderController", "create(Order, String)", line = 21)

    private val placeOrderHint = Hint(
        HintKind.PUBLIC_SIGNATURE, "OrderService.placeOrder(Order, String): parameters changed, was placeOrder(Order)", servicePath, 20,
        member = placeOrder, callers = CallerCount(main = 1, tests = 1),
    )
    private val createHint = Hint(
        HintKind.PUBLIC_SIGNATURE, "OrderController.create(Order, String): parameters changed, was create(Order)", controllerPath, 21, member = create,
    )
    private val v2Hint = Hint(HintKind.MIGRATION, "V2__add_discount.sql added: runs once on every database at the next deploy", v2Path, null)
    private val v1Hint = Hint(HintKind.MIGRATION, "V1__create_orders.sql deleted: databases that ran it keep its changes", v1Path, null)
    private val configHint = Hint(HintKind.CONFIG_KEY, "application.yml: new key discount.max-percent", configPath, 5)

    private val guide = ReviewGuides.parse(
        "REVIEW_GUIDE.md",
        """
        - Read the diff
        ## Every change
        - The pull request says why
        - New behaviour has a test
          - including the error path
        """.trimIndent(),
    )

    /** Groups come in the rules' order whatever order the hints arrive in; inside a group the given order is kept. */
    @Test
    fun hintsAreGroupedByRuleWithWhyItMattersThenTheGuide() {
        val rows = HintsTree.build(listOf(configHint, placeOrderHint, v2Hint, createHint, v1Hint), null, guide)
        assertEquals(
            """
            Public signature changed · 2
              Why it matters: ${HintKind.PUBLIC_SIGNATURE.why}
              OrderService.placeOrder(Order, String): parameters changed, was placeOrder(Order) · 2 callers (1 in tests) · OrderService.java:21
              OrderController.create(Order, String): parameters changed, was create(Order) · callers not counted (not found in the open project) · OrderController.java:22
            Database migration changed · 2
              Why it matters: ${HintKind.MIGRATION.why}
              V2__add_discount.sql added: runs once on every database at the next deploy · V2__add_discount.sql
              V1__create_orders.sql deleted: databases that ran it keep its changes · V1__create_orders.sql
            New config key · 1
              Why it matters: ${HintKind.CONFIG_KEY.why}
              application.yml: new key discount.max-percent · application.yml:6
            Review guide · REVIEW_GUIDE.md · 4 to tick
              [ ] Read the diff
              Every change
                [x] The pull request says why
                [ ] New behaviour has a test
                  [ ] including the error path
            """.trimIndent(),
            HintsTree.lines(rows) { key -> key == "Every change › The pull request says why" }.joinToString("\n"),
        )
    }

    /**
     * Seen in runIde on apache/dolphinscheduler #18907: two modules' application.yaml got the same new keys, and both rows
     * read "application.yaml:…". Files that share a name now show their path up to the first folder that differs.
     */
    @Test
    fun filesThatShareANameSayWhichIsWhich() {
        fun details(vararg hints: Hint) = HintsTree.build(hints.toList(), null, null).flatMap { it.children }.filter { it.hint != null }.map { it.detail }
        val master = Hint(HintKind.CONFIG_KEY, "application.yaml: 2 new keys", "dolphinscheduler-master/src/main/resources/application.yaml", 102)
        val standalone = Hint(HintKind.CONFIG_KEY, "application.yaml: 2 new keys", "dolphinscheduler-standalone-server/src/main/resources/application.yaml", 195)
        val testConfig = Hint(HintKind.CONFIG_KEY, "application.yml: new key shop.test-mode", "src/test/resources/application.yml", 2)
        assertEquals(
            listOf(
                "V2__add_discount.sql", // a name only one hint has stays short
                "dolphinscheduler-master/…/application.yaml:103",
                "dolphinscheduler-standalone-server/…/application.yaml:196",
                "src/main/…/application.yml:6",
                "src/test/…/application.yml:3",
            ),
            details(master, standalone, configHint, testConfig, v2Hint),
        )
        // One file at the top, one in a folder: no "…" when nothing is left out
        val top = Hint(HintKind.CONFIG_KEY, "application.yml: new key a", "application.yml", 0)
        val inConfig = Hint(HintKind.CONFIG_KEY, "application.yml: new key b", "config/application.yml", 0)
        assertEquals(listOf("application.yml:1", "config/application.yml:1"), details(top, inConfig))
    }

    /** Code the branch removed has no line on the branch: it says which line it was on the base. */
    @Test
    fun aHintOnCodeOnlyTheBaseHasSaysWhereItWas() {
        val gone = Hint(HintKind.KAFKA, "OrderListener.onOrder(String) no longer listens: @KafkaListener(topics = \"orders\") removed", "src/main/java/shop/OrderListener.java", null, baseLine = 11)
        assertEquals(
            "  OrderListener.onOrder(String) no longer listens: @KafkaListener(topics = \"orders\") removed · OrderListener.java, line 12 on the base",
            HintsTree.lines(HintsTree.build(listOf(gone), null, null))[2],
        )
    }

    /** Git calls a file renamed when half of it is the same. reportportal #2486: an event's class is gone, and its line was named in the converter's file. */
    @Test
    fun aHintOnCodeOnlyTheBaseHasNamesTheFileItWasIn() {
        val converter = "src/main/java/shop/EventConverter.java"
        val gone = Hint(HintKind.PUBLIC_METHOD_DELETED, "class Event deleted", converter, null, baseLine = 11, basePath = "src/main/java/shop/Event.java")
        val there = Hint(HintKind.EMPTY_CATCH, "EventConverter.convert(Event): empty catch", converter, 20, basePath = "src/main/java/shop/Event.java")
        val lines = HintsTree.lines(HintsTree.build(listOf(gone, there), null, null)).map { it.trim() }
        assertTrue(lines.toString(), "class Event deleted · Event.java, line 12 on the base" in lines)
        assertTrue(lines.toString(), "EventConverter.convert(Event): empty catch · EventConverter.java:21" in lines)
    }

    @Test
    fun eachEmptyStateSaysWhatIsGoingOn() {
        fun text(hints: List<Hint>?, error: String?, guideText: String?) =
            HintsTree.lines(HintsTree.build(hints, error, guideText?.let { ReviewGuides.parse(".reviewbuddy/guide.md", it) })).joinToString("\n")

        assertEquals(
            """
            Finding the risk hints… · waits until IntelliJ has finished indexing, to count callers
            No review guide · add REVIEW_GUIDE.md or .reviewbuddy/guide.md to the repository to get a checklist here
            """.trimIndent(),
            text(null, null, null),
        )
        assertEquals(
            """
            Couldn't find the risk hints · IllegalStateException: boom
            Review guide · .reviewbuddy/guide.md · no list items to tick
            """.trimIndent(),
            text(null, "IllegalStateException: boom", "# Guide\n\nBe kind.\n"),
        )
        assertEquals(
            "No risk hints · none of the 13 rules found anything in the changed main code",
            text(emptyList(), null, null).lines().first(),
        )
    }

    @Test
    fun theHeaderCountsHintsAndTicks() {
        val three = listOf(placeOrderHint, createHint, configHint)
        assertEquals("3 risk hints · checklist 1 of 4 ticked", HintsTree.header(three, null, guide, ticked = 1))
        assertEquals("1 risk hint · no review guide", HintsTree.header(listOf(configHint), null, null, ticked = 0))
        assertEquals("Finding the risk hints… · checklist 0 of 4 ticked", HintsTree.header(null, null, guide, ticked = 0))
        assertEquals("Couldn't find the risk hints · no review guide", HintsTree.header(null, "boom", null, ticked = 0))
        assertEquals("No risk hints · nothing to tick in REVIEW_GUIDE.md", HintsTree.header(emptyList(), null, ReviewGuides.parse("REVIEW_GUIDE.md", "Be kind."), ticked = 0))
    }

    /**
     * A hint on a changed member opens the member (found again by its signature, as in the other tabs). A hint on a line
     * of another file opens that line; on a whole file, its top. A file or code the branch deleted has nowhere to open, so
     * its diff is shown.
     */
    @Test
    fun whereEachHintOpens() {
        val root = Path.of("repo").toAbsolutePath()
        val service = review(servicePath, FileChangeStatus.MODIFIED, placeOrder)
        val config = review(configPath, FileChangeStatus.MODIFIED)
        val v1 = review(v1Path, FileChangeStatus.DELETED)
        val v2 = review(v2Path, FileChangeStatus.ADDED)
        val map = ChangeMap(BranchDiff("feature/order-discount", "master", "1a2b3c4d", listOf(service, config, v1, v2).map { it.file }), listOf(service, config, v1, v2))
        val baseOnly = Hint(HintKind.TRANSACTIONAL, "OrderService: @Transactional removed", servicePath, null, baseLine = 3)

        assertEquals(HintTarget.Member(service, placeOrder), HintsTree.target(placeOrderHint, root, map))
        // Seen in runIde: an empty catch inside a method opened the method's name, not the catch. The member is still found
        // by its signature (the file may have changed since the commit), then the hint's own line is that many lines below.
        val emptyCatch = Hint(HintKind.EMPTY_CATCH, "OrderService.placeOrder(Order, String): empty catch (Exception e) swallows the error", servicePath, 23, member = placeOrder)
        assertEquals(HintTarget.Member(service, placeOrder, lineOffset = 3), HintsTree.target(emptyCatch, root, map))
        assertEquals(HintTarget.Line(root.resolve(configPath), 5), HintsTree.target(configHint, root, map))
        assertEquals(HintTarget.Line(root.resolve(v2Path), 0), HintsTree.target(v2Hint, root, map))
        assertEquals(HintTarget.Diff(v1), HintsTree.target(v1Hint, root, map))
        assertEquals(HintTarget.Diff(service), HintsTree.target(baseOnly, root, map))
    }

    private fun member(classFqn: String, signature: String, line: Int) = ChangedMember(
        MemberType.METHOD, classFqn, signature.substringBefore('('), signature, "$classFqn#$signature", ChangeKind.SIGNATURE_CHANGED, line, line - 2,
    )

    private fun review(path: String, status: FileChangeStatus, vararg members: ChangedMember) = FileReview(
        ChangedFile(path, null, status, 1, 1, false),
        members.toList(),
        mechanical = false,
        ImportanceGroups.classify(path, emptySet(), mechanical = false),
    )

    /** Phase 4f-1: the same for SQL statements (one query hint per statement), and the row says "statements". */
    @Test
    fun aRulesHintsOnStatementsWithTheSameEditCollapseIntoOneRowWordedForStatements() {
        fun path(mapper: String) = "src/main/resources/shop/dao/$mapper.xml"
        fun statement(mapper: String) =
            ChangedMember(MemberType.STATEMENT, "shop.dao.$mapper", "queryPaging", "select queryPaging", "shop.dao.$mapper#sql:queryPaging", ChangeKind.MODIFIED, 1, 1)
        val cluster = statement("ClusterMapper")
        val queue = statement("QueueMapper")
        val group = EditGroup(
            listOf(EditMember(cluster, path("ClusterMapper"), true), EditMember(queue, path("QueueMapper"), true)),
            EditLines(listOf("and name like concat('%', #{searchVal}, '%')"), listOf("and name like #{searchPattern} ESCAPE '!'")),
            test = false,
            statements = true,
        )
        fun hint(member: ChangedMember) = Hint(
            HintKind.REPOSITORY_QUERY, "${member.classFqn.substringAfterLast('.')}.xml: select queryPaging changed", path(member.classFqn.substringAfterLast('.')), 1, 1, member,
        )
        assertEquals(
            """
            Repository query changed · 2
              Why it matters: ${HintKind.REPOSITORY_QUERY.why}
              Same edit in 2 statements: `and name like concat('%', #{searchVal}, '%')` → `and name like #{searchPattern} ESCAPE '!'`
                ClusterMapper.xml: select queryPaging changed · ClusterMapper.xml:2
                QueueMapper.xml: select queryPaging changed · QueueMapper.xml:2
            No review guide · add REVIEW_GUIDE.md or .reviewbuddy/guide.md to the repository to get a checklist here
            """.trimIndent(),
            HintsTree.lines(HintsTree.build(listOf(hint(cluster), hint(queue)), null, null, listOf(group))).joinToString("\n"),
        )
    }

    /** Phase 4d: a rule's hints on methods that got the same edit are one finding, listed once with the methods under it. */
    @Test
    fun aRulesHintsOnOneSameEditCollapseIntoOneRow() {
        fun path(cls: String) = "src/main/java/shop/api/$cls.java"
        val a = member("shop.api.AController", "list(String, int)", line = 9)
        val b = member("shop.api.BController", "list(String, int)", line = 9)
        val c = member("shop.api.CController", "list(String, int)", line = 9)
        val d = member("shop.api.DController", "list(String, int)", line = 9)
        val group = EditGroup(
            listOf(EditMember(a, path("AController"), true), EditMember(b, path("BController"), true), EditMember(c, path("CController"), false)),
            EditLines(listOf("@Transactional"), emptyList()),
            test = false,
        )
        fun hint(kind: HintKind, member: ChangedMember, what: String) =
            Hint(kind, "${member.classFqn.substringAfterLast('.')}.list(String, int): $what", path(member.classFqn.substringAfterLast('.')), 9, member = member)
        val hints = listOf(
            hint(HintKind.TRANSACTIONAL, a, "@Transactional removed"),
            hint(HintKind.TRANSACTIONAL, d, "@Transactional removed"),
            hint(HintKind.OUTBOUND_CALL, b, "new call to RestTemplate.getForObject"),
            hint(HintKind.TRANSACTIONAL, c, "@Transactional removed"),
        )
        assertEquals(
            """
            @Transactional changed · 3
              Why it matters: ${HintKind.TRANSACTIONAL.why}
              Same edit in 2 methods (1 with other names or values): removed `@Transactional`
                AController.list(String, int): @Transactional removed · AController.java:10
                CController.list(String, int): @Transactional removed · CController.java:10
              DController.list(String, int): @Transactional removed · DController.java:10
            New outbound call · 1
              Why it matters: ${HintKind.OUTBOUND_CALL.why}
              BController.list(String, int): new call to RestTemplate.getForObject · BController.java:10
            No review guide · add REVIEW_GUIDE.md or .reviewbuddy/guide.md to the repository to get a checklist here
            """.trimIndent(),
            HintsTree.lines(HintsTree.build(hints, null, null, listOf(group))).joinToString("\n"),
        )
        // The effort score counts rows: the two collapsed hints are one
        assertEquals(listOf(2, 1, 1), HintGroups.collapse(hints, listOf(group)).map { it.hints.size })
        assertEquals(listOf(group, null, null), HintGroups.collapse(hints, listOf(group)).map { it.group })
    }
}
