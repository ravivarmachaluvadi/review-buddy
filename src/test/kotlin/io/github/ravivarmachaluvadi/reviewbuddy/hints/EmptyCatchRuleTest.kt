package io.github.ravivarmachaluvadi.reviewbuddy.hints

/** Catch blocks the branch made empty: the error disappears without a trace. */
class EmptyCatchRuleTest : HintTestCase() {

    private val path = "src/main/java/shop/Loader.java"

    private val base = """
        package shop;
        import java.io.IOException;
        public class Loader {
            public String load(String path) {
                try {
                    return read(path);
                } catch (IOException e) {
                    log(e);
                    return "";
                }
            }
            String read(String path) throws IOException {
                return path;
            }
            void log(Exception e) {
            }
            public void close() {
                try {
                    read("x");
                } catch (IOException e) {
                }
            }
        }
    """

    private fun run(branch: String, base: String? = this.base, path: String = this.path) = hintsWithLines(HintKind.EMPTY_CATCH, changed(path, base, branch))

    fun testCatchMadeEmpty() {
        val branch = base.edit("                    log(e);\n                    return \"\";\n", "")
        assertEquals(listOf("7: Loader.load(String): empty catch (IOException e) swallows the error"), run(branch))
    }

    fun testNewMethodWithAnEmptyCatch() {
        val branch = base.edit(
            "            void log(Exception e) {",
            "            public void open(String path) {\n                try { read(path); } catch (RuntimeException | IOException ex) {}\n            }\n            void log(Exception e) {",
        )
        assertEquals(listOf("16: Loader.open(String): empty catch (RuntimeException | IOException ex) swallows the error"), run(branch))
    }

    fun testCatchThatLogsIsQuiet() {
        val branch = base.edit("                    return \"\";\n", "                    return null;\n")
        assertEquals(emptyList<String>(), run(branch))
    }

    /** A comment says the author meant it. */
    fun testCatchWithACommentIsQuiet() {
        val branch = base.edit("                    log(e);\n                    return \"\";\n", "                    // the file is optional\n")
        assertEquals(emptyList<String>(), run(branch))
    }

    /** IntelliJ's own convention: a catch variable named `ignored` marks an empty catch as deliberate. */
    fun testIgnoredVariableIsQuiet() {
        val branch = base.edit(
            "} catch (IOException e) {\n                    log(e);\n                    return \"\";\n                }\n",
            "} catch (IOException ignored) {\n                }\n                return \"\";\n",
        )
        assertEquals(emptyList<String>(), run(branch))
    }

    /** close() already had its empty catch; the branch changed something else in it. */
    fun testOldEmptyCatchIsQuiet() {
        val branch = base.edit("                    read(\"x\");\n", "                    read(\"y\");\n")
        assertEquals(emptyList<String>(), run(branch))
    }

    fun testTestCodeIsQuiet() {
        assertEquals(emptyList<String>(), run(base, null, "src/test/java/shop/LoaderTest.java"))
    }
}
