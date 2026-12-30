package io.github.ravivarmachaluvadi.reviewbuddy.psi

import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase

/**
 * A changed method's edit (phase 4d): the lines it lost and gained, as is and with its own names and literals replaced,
 * worked out by the mapper for every Modified method and constructor. Each test edits [BASE] one way.
 */
class MemberEditsTest : LightJavaCodeInsightFixtureTestCase() {

    private fun edits(branch: String): Map<String, MemberEdit> = ChangedSymbolMapper(project).map("UserController.java", BASE, branch).edits

    private fun String.edit(old: String, new: String): String {
        assertTrue("fixture text must contain: $old", contains(old))
        return replace(old, new)
    }

    fun testTheRemovedAndAddedLinesInOrder() {
        val branch = BASE
            .edit("        searchVal = ParameterUtils.handleEscapes(searchVal);\n", "")
            .edit("String label = \"page \" + page;", "String label = \"p. \" + page;")
        val edit = edits(branch).getValue(LIST)
        assertEquals(listOf("searchVal = ParameterUtils.handleEscapes(searchVal);", "String label = \"page \" + page;"), edit.exact.removed)
        assertEquals(listOf("String label = \"p. \" + page;"), edit.exact.added)
        assertEquals(setOf(LIST), edits(branch).keys)
    }

    /** Indentation, runs of spaces and blank lines are layout: a re-indented copy of an edit is the same edit. */
    fun testLayoutIsNotPartOfTheEdit() {
        val branch = BASE
            .edit("        searchVal = ParameterUtils.handleEscapes(searchVal);\n", "\n\n")
            .edit("        return  service.list(searchVal, page, label);", "\t\treturn service.list(searchVal,   page, label);")
        val edit = edits(branch).getValue(LIST)
        assertEquals(listOf("searchVal = ParameterUtils.handleEscapes(searchVal);"), edit.exact.removed)
        assertEquals(emptyList<String>(), edit.exact.added)
    }

    /**
     * The shape: the method's own parameters and locals become `$1`, `$2`… in order of first use (removed lines first),
     * literals become `?`; fields (after a dot), methods and classes keep their names.
     */
    fun testTheShapeReplacesOwnNamesAndLiterals() {
        val branch = BASE
            .edit("        searchVal = ParameterUtils.handleEscapes(searchVal);\n", "")
            .edit("String label = \"page \" + page;", "String label = \"p. \" + page + 'x' + 10;")
        val shape = edits(branch).getValue(LIST).shape
        assertEquals(listOf("$1 = ParameterUtils.handleEscapes($1);", "String $2 = ? + $3;"), shape.removed)
        assertEquals(listOf("String $2 = ? + $3 + ? + ?;"), shape.added)

        val ctor = BASE.edit("        this.name = name;", "        this.name = name.trim();")
        val ctorShape = edits(ctor).getValue(CONSTRUCTOR).shape
        assertEquals(listOf("this.name = $1;"), ctorShape.removed)
        assertEquals(listOf("this.name = $1.trim();"), ctorShape.added)
    }

    /** Phase 7o: names are letters of any script, as Java has them; before, `größe2` was three names and a literal. */
    fun testANameInAnotherScriptIsOneName() {
        val branch = BASE.edit("String label = \"page \" + page;", "int größe2 = 1; String label = \"页\" + page + größe2;")
        assertEquals(listOf("int $3 = ?; String $1 = ? + $2 + $3;"), edits(branch).getValue(LIST).shape.added)
    }

    /** The first letter too. */
    fun testANameThatBeginsInAnotherScriptIsOneName() {
        val branch = BASE.edit("String label = \"page \" + page;", "int übrig = 1; String label = \"页\" + page + übrig;")
        assertEquals(listOf("int $3 = ?; String $1 = ? + $2 + $3;"), edits(branch).getValue(LIST).shape.added)
    }

    /** A JSON text or a certificate written as one string, and quotes and backslashes inside strings (phase 7m). */
    fun testAStringOfManyThousandCharactersIsOneLiteral() {
        val long = "ab\\\"c".repeat(8_000)
        val branch = BASE.edit("String label = \"page \" + page;", "String label = \"$long\" + page + \"\\\\\" + '\\'' + page;")
        assertEquals(listOf("String $1 = ? + $2 + ? + ? + $2;"), edits(branch).getValue(LIST).shape.added)
    }

    /** Added, deleted, signature-changed and whitespace-only methods, fields and classes have no edit to compare. */
    fun testOnlyModifiedMethodsAndConstructorsHaveAnEdit() {
        val branch = BASE
            .edit("    }\n}\n", "    }\n\n    public void ping() {\n        service.ping();\n    }\n}\n")
            .edit("    public void reset() {\n        cache.clear();\n    }\n", "")
            .edit("    public int count(String searchVal) {", "    public int count(String searchVal, int max) {")
            .edit("        return  service.list(searchVal, page, label);", "        return service.list(searchVal, page, label);")
            .edit("    private String name;", "    private String name = \"\";")
        val mapping = ChangedSymbolMapper(project).map("UserController.java", BASE, branch)
        assertEquals(
            "the fixture must hold one of each kind",
            setOf(ChangeKind.ADDED, ChangeKind.DELETED, ChangeKind.SIGNATURE_CHANGED, ChangeKind.MECHANICAL, ChangeKind.MODIFIED),
            mapping.members.map { it.kind }.toSet(),
        )
        assertEquals(emptyMap<String, MemberEdit>(), mapping.edits)
    }

    /**
     * Phase 4f-1: a query annotation's string is SQL, so it gets the SQL shape ([io.github.ravivarmachaluvadi.reviewbuddy.sql.SqlShape]).
     * Before, every literal was `?`, so any two `@Select("…")` edits had the shape `@Select(?)` and grouped.
     */
    fun testAQueryAnnotationsStringIsShapedAsSql() {
        fun mapper(query: String) =
            "package shop;\n\nimport org.apache.ibatis.annotations.Select;\n\npublic interface OrderMapper {\n    @Select(\"$query\")\n    Order find(String name);\n}\n"
        val edit = ChangedSymbolMapper(project).map(
            "OrderMapper.java",
            mapper("select * from orders where name like concat('%', #{name}, '%')"),
            mapper("select * from orders where name like #{name} escape '!'"),
        ).edits.values.single()
        assertEquals(listOf("@Select(\"select * from $1 where $2 like concat ( ? , # { :1 } , ? )\")"), edit.shape.removed)
        assertEquals(listOf("@Select(\"select * from $1 where $2 like # { :1 } escape ?\")"), edit.shape.added)
    }

    /** Other strings are still one `?`: a log message's words aren't SQL. */
    fun testAStringOutsideAQueryAnnotationIsStillALiteral() {
        val branch = BASE.edit("String label = \"page \" + page;", "String label = \"select from \" + page;")
        assertEquals(listOf("String $1 = ? + $2;"), edits(branch).getValue(LIST).shape.added)
    }

    fun testAnEditOfBracesAndPunctuationOnlyIsNotMeaningful() {
        assertFalse(EditLines(listOf("{", "}"), emptyList()).meaningful)
        assertFalse(EditLines(emptyList(), listOf("});", ";")).meaningful)
        assertTrue(EditLines(listOf("{", "}"), listOf("a();")).meaningful)
        assertTrue(EditLines(listOf("x = 1;"), emptyList()).meaningful)
    }

    private companion object {
        const val LIST = "shop.api.UserController#list(String,int)"
        const val CONSTRUCTOR = "shop.api.UserController#UserController(String)"

        val BASE = """
            package shop.api;

            public class UserController {
                private String name;
                private UserService service;
                private Cache cache;

                public UserController(String name) {
                    this.name = name;
                }

                public Object list(String searchVal, int page) {
                    searchVal = ParameterUtils.handleEscapes(searchVal);
                    String label = "page " + page;
                    return  service.list(searchVal, page, label);
                }

                public int count(String searchVal) {
                    return service.count(searchVal);
                }

                public void reset() {
                    cache.clear();
                }
            }

        """.trimIndent()
    }
}
