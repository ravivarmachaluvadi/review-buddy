package io.github.ravivarmachaluvadi.reviewbuddy.dependencies

/** Short ways to write the poms the tests use. */
internal object Poms {

    fun pom(artifact: String, body: String = "", parent: String? = null, group: String? = "shop", version: String? = "1.0"): String = listOfNotNull(
        """<project xmlns="http://maven.apache.org/POM/4.0.0">""",
        parent?.let { "<parent>${gav(it)}</parent>" },
        group?.let { "<groupId>$it</groupId>" }.takeIf { parent == null },
        "<artifactId>$artifact</artifactId>",
        version?.let { "<version>$it</version>" }.takeIf { parent == null },
        body.trimIndent(),
        "</project>",
    ).joinToString("\n")

    /** `group:artifact[:version]`, then e.g. `scope=test`, `type=pom`, `optional=true`, `not=group:artifact`. */
    fun dep(gav: String, vararg extras: String): String = "<dependency>" + gav(gav) + extras.joinToString("") { extra ->
        val (name, value) = extra.split("=")
        if (name == "not") "<exclusions><exclusion>${gav(value)}</exclusion></exclusions>" else "<$name>$value</$name>"
    } + "</dependency>"

    fun deps(vararg deps: String): String = "<dependencies>\n${deps.joinToString("\n")}\n</dependencies>"

    fun managed(vararg deps: String): String = "<dependencyManagement>${deps(*deps)}</dependencyManagement>"

    fun bom(gav: String): String = dep(gav, "type=pom", "scope=import")

    fun props(vararg pairs: Pair<String, String>): String = "<properties>\n${pairs.joinToString("\n") { (k, v) -> "<$k>$v</$k>" }}\n</properties>"

    fun profile(id: String, body: String, default: Boolean = false): String =
        "<profile><id>$id</id>${if (default) "<activation><activeByDefault>true</activeByDefault></activation>" else ""}\n$body</profile>"

    private fun gav(text: String): String {
        val parts = text.split(":")
        return "<groupId>${parts[0]}</groupId><artifactId>${parts[1]}</artifactId>" + (parts.getOrNull(2)?.let { "<version>$it</version>" } ?: "")
    }
}
