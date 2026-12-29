package io.github.ravivarmachaluvadi.reviewbuddy.psi

import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase

/**
 * Phase 4e-2, text only: the calls a changed method's base version made that the branch's no longer makes, and its new
 * ones, worked out by the mapper for every Modified and Signature-changed method and constructor. A call is its class
 * (what the code says it is made on) and the method's name, so a changed argument or another overload is not a change.
 */
class MemberCallsTest : LightJavaCodeInsightFixtureTestCase() {

    private fun calls(branch: String): Map<String, CallChange> = ChangedSymbolMapper(project).map("UserController.java", BASE, branch).calls

    private fun removed(branch: String, key: String): List<String> = calls(branch)[key]?.removed.orEmpty().map(CallRef::display)

    private fun added(branch: String, key: String): List<String> = calls(branch)[key]?.added.orEmpty().map(CallRef::display)

    private fun String.edit(old: String, new: String): String {
        assertTrue("fixture text must contain: $old", contains(old))
        return replace(old, new)
    }

    /** #18919's change: a static call, and a method reference to the same method, are gone. */
    fun testARemovedStaticCallAndAMethodReference() {
        val branch = BASE
            .edit("        searchVal = ParameterUtils.handleEscapes(searchVal);\n", "")
            .edit("return names.stream().map(ParameterUtils::handleEscapes).collect(Collectors.toList());", "return names;")
        assertEquals(listOf("ParameterUtils.handleEscapes"), removed(branch, LIST))
        assertEquals(listOf(CallRef("ParameterUtils", "handleEscapes", "shop.util.ParameterUtils")), calls(branch).getValue(LIST).removed)
        // The text can't tell a JDK class from the project's: the flows drop List.stream and Collectors.toList later
        assertEquals(listOf("List.stream", "ParameterUtils.handleEscapes", "Collectors.toList"), removed(branch, NAMES))
        assertEquals(emptyList<String>(), added(branch, LIST))
    }

    /** Rule 4: still calling that class's method of that name, with other arguments or another overload, is no change. */
    fun testAChangedArgumentOrAnotherOverloadIsNotACallChange() {
        val branch = BASE
            .edit("return service.find(searchVal, page);", "return service.find(searchVal);")
            .edit("audit.record(\"list\");", "audit.record(\"list\", page);")
        assertTrue("list is still Modified", ChangedSymbolMapper(project).map("UserController.java", BASE, branch).members.any { it.key == LIST })
        assertNull(calls(branch)[LIST])
    }

    /** The class a call is made on: a local, a field through `this`, a `var` set to a new object, a parameter, the method's own class. */
    fun testNewCallsAreNamedByTheClassTheCodeMakesThemOn() {
        val branch = BASE.edit(
            "        local.activate(userName);\n",
            """
            |        local.activate(userName);
            |        local.reset();
            |        this.audit.record(userName);
            |        var copy = new Audit();
            |        copy.flush();
            |        if (userName.isBlank()) return;
            |
            """.trimMargin(),
        ).edit("        helper(userName);\n", "        helper(userName);\n        check(userName);\n")
        assertEquals(
            listOf("UserService.reset", "Audit.record", "new Audit", "Audit.flush", "String.isBlank", "UserController.check"),
            added(branch, ACTIVATE),
        )
        val byDisplay = calls(branch).getValue(ACTIVATE).added.associateBy(CallRef::display)
        assertEquals("from the import", "shop.service.UserService", byDisplay.getValue("UserService.reset").ownerFqn)
        assertEquals("the method's own class", "shop.api.UserController", byDisplay.getValue("UserController.check").ownerFqn)
        assertNull("java.lang isn't imported", byDisplay.getValue("String.isBlank").ownerFqn)
        assertEquals(emptyList<String>(), removed(branch, ACTIVATE))
    }

    /**
     * `lookup().find(..)`: the text doesn't say what `lookup()` returns, so that `find` is never reported, and it also
     * keeps `service.find` from being reported as removed: it may be the same call. `lookup()` itself is new.
     */
    fun testACallWhoseClassTheTextDoesNotGiveIsNeverReported() {
        val branch = BASE.edit("return service.find(searchVal, page);", "return lookup().find(searchVal, page);")
        assertEquals(emptyList<String>(), removed(branch, LIST))
        assertEquals(listOf("UserController.lookup"), added(branch, LIST))
    }

    /** Signature-changed methods and constructors get their calls compared too; added and deleted methods don't. */
    fun testSignatureChangedMethodsAndConstructorsOnly() {
        val branch = BASE
            .edit("private void helper(String name) {\n        service.touch(name);", "private void helper(String name, int times) {\n        service.touch(name);\n        audit.record(name);")
            .edit("        this.audit = audit;\n", "        this.audit = audit;\n        audit.record(\"init\");\n")
            .edit("    public void reset() {\n        service.reset();\n    }\n", "")
            .edit("    }\n}\n", "    }\n\n    public void ping() {\n        service.ping();\n    }\n}\n")
        val changes = calls(branch)
        assertEquals(setOf(HELPER_NOW, CONSTRUCTOR), changes.keys)
        assertEquals(listOf("Audit.record"), changes.getValue(HELPER_NOW).added.map(CallRef::display))
        assertEquals(listOf("Audit.record"), changes.getValue(CONSTRUCTOR).added.map(CallRef::display))
    }

    /** A class called many times is listed once; `super.x()` is the parent class's, `this.x()` the method's own. */
    fun testEachCallOnceAndSuperAndThis() {
        val branch = BASE.edit(
            "        helper(userName);\n",
            "        helper(userName);\n        this.helper(userName);\n        super.toString();\n        audit.record(userName);\n        audit.record(userName);\n",
        )
        assertEquals(listOf("BaseController.toString", "Audit.record"), added(branch, ACTIVATE))
    }

    /** An array makes none of its objects, so neither `new Audit[2]` nor `Audit[]::new` is a call that is gone or new (phase 7p). */
    fun testAnArrayIsNoCall() {
        val rows = "        Object rows = new Audit[2];\n        java.util.function.IntFunction<Object> later = Audit[]::new;\n"
        val with = BASE.edit("        local.activate(userName);\n", rows)
        assertEquals(emptyList<String>(), added(with, ACTIVATE))
        val made = BASE.edit("        local.activate(userName);\n", "        Object made = new Audit();\n")
        assertEquals(listOf("new Audit"), added(made, ACTIVATE))
    }

    companion object {
        const val LIST = "shop.api.UserController#list(String,int)"
        const val NAMES = "shop.api.UserController#names(List)"
        const val ACTIVATE = "shop.api.UserController#activate(String)"
        const val HELPER_NOW = "shop.api.UserController#helper(String,int)"
        const val CONSTRUCTOR = "shop.api.UserController#UserController(UserService,Audit)"

        val BASE = """
            package shop.api;

            import java.util.List;
            import java.util.stream.Collectors;
            import shop.audit.Audit;
            import shop.service.UserService;
            import shop.util.ParameterUtils;

            public class UserController extends BaseController {
                private final UserService service;
                private final Audit audit;

                public UserController(UserService service, Audit audit) {
                    this.service = service;
                    this.audit = audit;
                }

                public List<String> list(String searchVal, int page) {
                    searchVal = ParameterUtils.handleEscapes(searchVal);
                    audit.record("list");
                    return service.find(searchVal, page);
                }

                public List<String> names(List<String> names) {
                    return names.stream().map(ParameterUtils::handleEscapes).collect(Collectors.toList());
                }

                public void activate(String userName) {
                    UserService local = service;
                    local.activate(userName);
                    helper(userName);
                }

                public void reset() {
                    service.reset();
                }

                private void helper(String name) {
                    service.touch(name);
                }
            }

        """.trimIndent()
    }
}
