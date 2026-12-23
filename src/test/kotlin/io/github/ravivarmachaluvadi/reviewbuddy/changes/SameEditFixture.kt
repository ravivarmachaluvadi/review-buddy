package io.github.ravivarmachaluvadi.reviewbuddy.changes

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
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.EditLines
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberEdit
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType

/**
 * Phase 4d-2's branch: apache/dolphinscheduler #18919 in small, with the edits written by hand (no PSI), so the rows of
 * every tab can be read as text.
 *
 * Six main-code methods stop escaping their search value (one of them, `activateUser`, with another name: one group of 6,
 * 1 with other names). Four controllers are each their own endpoint's only change; `AlertService.list` is reached from
 * `GET /search`, whose `SearchController.search` changed in another way; `TenantService.list` is on no flow.
 * `UsersController` also has `registerUser`, changed in another way. Two test methods get the same edit (a test group),
 * a third another. `ParameterUtils.handleEscapes` is deleted; a mapper XML changed.
 */
object SameEditFixture {

    const val BRANCH = "feature/like"

    const val ACCESS = "src/main/java/shop/api/AccessTokenController.java"
    const val CLUSTER = "src/main/java/shop/api/ClusterController.java"
    const val SEARCH = "src/main/java/shop/api/SearchController.java"
    const val USERS = "src/main/java/shop/api/UsersController.java"
    const val ALERT = "src/main/java/shop/service/AlertService.java"
    const val TENANT = "src/main/java/shop/service/TenantService.java"
    const val UTILS = "src/main/java/shop/util/ParameterUtils.java"
    const val MAPPER = "src/main/resources/mapper/ClusterMapper.xml"
    const val ACCESS_TEST = "src/test/java/shop/api/AccessTokenControllerTest.java"
    const val CLUSTER_TEST = "src/test/java/shop/api/ClusterControllerTest.java"

    const val ESCAPE = "searchVal = ParameterUtils.handleEscapes(searchVal);"
    const val TENANT_NOTE = "may be called dynamically (nothing in the code calls TenantService.list)"

    val accessList = member("shop.api.AccessTokenController", "list(String)")
    val clusterList = member("shop.api.ClusterController", "list(String)")
    val search = member("shop.api.SearchController", "search(String)")
    val queryUserList = member("shop.api.UsersController", "queryUserList(String)", line = 10)
    val activateUser = member("shop.api.UsersController", "activateUser(String)", line = 20)
    val registerUser = member("shop.api.UsersController", "registerUser(String)", line = 30)
    val alertList = member("shop.service.AlertService", "list(String)")
    val tenantList = member("shop.service.TenantService", "list(String)")
    val handleEscapes = member("shop.util.ParameterUtils", "handleEscapes(String)", ChangeKind.DELETED)
    val listsTokens = member("shop.api.AccessTokenControllerTest", "listsTokens()", line = 10)
    val listsTokensPaged = member("shop.api.AccessTokenControllerTest", "listsTokensPaged()", line = 20)
    val listsClusters = member("shop.api.ClusterControllerTest", "listsClusters()")

    /** The main group's members, in the group's order (file, then line). */
    val mainGroup = listOf(accessList, clusterList, queryUserList, activateUser, alertList, tenantList)

    private fun escapes(name: String) = MemberEdit(
        EditLines(listOf("$name = ParameterUtils.handleEscapes($name);"), emptyList()),
        EditLines(listOf("\$1 = ParameterUtils.handleEscapes(\$1);"), emptyList()),
    )

    private val wildcard = MemberEdit(
        EditLines(listOf("String searchVal = \"test\";"), listOf("String searchVal = \"test%_|\";")),
        EditLines(listOf("String \$1 = ?;"), listOf("String \$1 = ?;")),
    )

    /** An edit no other member has. */
    private fun own(line: String) = MemberEdit(EditLines(listOf(line), emptyList()), EditLines(listOf(line), emptyList()))

    private val api = setOf("RestController")

    val files: List<FileReview> = listOf(
        review(ACCESS, api, accessList to escapes("searchVal")),
        review(CLUSTER, api, clusterList to escapes("searchVal")),
        review(SEARCH, api, search to own("query = query.trim();")),
        review(
            USERS, api,
            queryUserList to escapes("searchVal"),
            activateUser to escapes("userName"),
            registerUser to own("userPassword = check(userPassword);"),
        ),
        review(ALERT, emptySet(), alertList to escapes("searchVal")),
        review(TENANT, emptySet(), tenantList to escapes("searchVal")),
        review(UTILS, emptySet(), handleEscapes to null),
        review(MAPPER, emptySet()),
        review(ACCESS_TEST, emptySet(), listsTokens to wildcard, listsTokensPaged to wildcard),
        review(CLUSTER_TEST, emptySet(), listsClusters to own("assertEquals(2, page.size());")),
    )

    val map = ChangeMap(BranchDiff(BRANCH, "master", "1a2b3c4d", files.map { it.file }), files)

    private fun node(member: ChangedMember, path: String) = MethodNode(member.key, "${member.classFqn.substringAfterLast('.')}.${member.name}", path, member.line)

    private fun only(label: String, member: ChangedMember, path: String) =
        Flow(EntryPoint(EntryPointKind.HTTP, label), FlowStep(node(member, path), member.kind, emptyList()))

    /** The flows as FlowBuilder sorts them: most changes first, then by label. */
    val flows = FlowMap(
        flows = listOf(
            Flow(
                EntryPoint(EntryPointKind.HTTP, "GET /search"),
                FlowStep(node(search, SEARCH), ChangeKind.MODIFIED, listOf(FlowStep(node(alertList, ALERT), ChangeKind.MODIFIED, emptyList()))),
            ),
            only("GET /access-tokens", accessList, ACCESS),
            only("GET /clusters", clusterList, CLUSTER),
            only("GET /users", queryUserList, USERS),
            only("POST /users/activate", activateUser, USERS),
            only("POST /users/register", registerUser, USERS),
        ),
        readingOrder = listOf(
            ReadingItem(search, SEARCH, ReadingSection.FLOW, "GET /search", null),
            ReadingItem(alertList, ALERT, ReadingSection.FLOW, "GET /search", null),
            ReadingItem(accessList, ACCESS, ReadingSection.FLOW, "GET /access-tokens", null),
            ReadingItem(clusterList, CLUSTER, ReadingSection.FLOW, "GET /clusters", null),
            ReadingItem(queryUserList, USERS, ReadingSection.FLOW, "GET /users", null),
            ReadingItem(activateUser, USERS, ReadingSection.FLOW, "POST /users/activate", null),
            ReadingItem(registerUser, USERS, ReadingSection.FLOW, "POST /users/register", null),
            ReadingItem(tenantList, TENANT, ReadingSection.NO_FLOW, null, TENANT_NOTE),
            ReadingItem(handleEscapes, UTILS, ReadingSection.NO_FLOW, null, null),
            ReadingItem(listsTokens, ACCESS_TEST, ReadingSection.TESTS, null, null),
            ReadingItem(listsTokensPaged, ACCESS_TEST, ReadingSection.TESTS, null, null),
            ReadingItem(listsClusters, CLUSTER_TEST, ReadingSection.TESTS, null, null),
        ),
        effort = Effort.of(map, flows = 1),
    )

    fun member(classFqn: String, signature: String, kind: ChangeKind = ChangeKind.MODIFIED, line: Int = 10) = ChangedMember(
        MemberType.METHOD, classFqn, signature.substringBefore('('), signature, "$classFqn#$signature", kind, line, line,
    )

    private fun review(path: String, annotations: Set<String>, vararg members: Pair<ChangedMember, MemberEdit?>) = FileReview(
        ChangedFile(path, null, FileChangeStatus.MODIFIED, 1, 1, false),
        members.map { it.first },
        false,
        ImportanceGroups.classify(path, annotations, mechanical = false),
        members.mapNotNull { (member, edit) -> edit?.let { member.key to it } }.toMap(),
    )
}
