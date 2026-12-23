package io.github.ravivarmachaluvadi.reviewbuddy.changes

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Rows show a file by its name and a short place: the module (the folder before `src`) and the folder the file is in.
 * The paths are real ones from apache/dolphinscheduler #18919, which pushed the tool window wide.
 */
class ShortPathTest {

    @Test
    fun aMultiModuleFileShowsItsModuleAndLastFolder() {
        val short = ShortPath.of("dolphinscheduler-dao/src/main/resources/org/apache/dolphinscheduler/dao/mapper/ClusterMapper.xml")
        assertEquals("ClusterMapper.xml", short.name)
        assertEquals("dolphinscheduler-dao › mapper", short.place)
        assertEquals(
            "dolphinscheduler-api › controller",
            ShortPath.of("dolphinscheduler-api/src/main/java/org/apache/dolphinscheduler/api/controller/ClusterController.java").place,
        )
    }

    @Test
    fun aNestedModuleShowsOnlyTheInnermostModule() {
        assertEquals(
            "dolphinscheduler-task-api › utils",
            ShortPath.of("dolphinscheduler-task-plugin/dolphinscheduler-task-api/src/main/java/org/apache/x/utils/SwitchTaskUtils.java").place,
        )
    }

    @Test
    fun aSingleModuleProjectShowsTheFolderOnly() {
        assertEquals("order", ShortPath.of("src/main/java/shop/order/OrderService.java").place)
        assertEquals("resources", ShortPath.of("src/main/resources/application.yml").place)
    }

    @Test
    fun withoutSrcTheFirstAndLastFolder() {
        assertEquals("sql › mysql", ShortPath.of("sql/upgrade/3.3.0_schema/mysql/dolphinscheduler_ddl.sql").place)
        assertEquals("dolphinscheduler-dist › release-docs", ShortPath.of("dolphinscheduler-dist/release-docs/LICENSE").place)
        assertEquals("docs", ShortPath.of("docs/read me.txt").place)
    }

    @Test
    fun aFileAtTheRootHasNoPlace() {
        val short = ShortPath.of("pom.xml")
        assertEquals("pom.xml", short.name)
        assertEquals("", short.place)
        assertEquals("pom.xml", short.text)
        assertEquals("OrderService.java  order", ShortPath.of("src/main/java/shop/order/OrderService.java").text)
    }

    private fun places(vararg paths: String): List<String> {
        val all = ShortPath.all(paths.toList())
        assertEquals("one entry per path", paths.toSet(), all.keys)
        return paths.map { all.getValue(it).text }
    }

    /**
     * Phase 4g-3: two changed files with the same name and place (#18919's English and Chinese upgrade notes, both
     * `incompatible.md  docs › upgrade`) get the first folder where their paths differ added, in path order.
     */
    @Test
    fun sameNameFilesAreToldApartByTheFirstFolderThatDiffers() {
        assertEquals(
            listOf(
                "incompatible.md  docs › en › upgrade",
                "incompatible.md  docs › zh › upgrade",
                "monitor.md  docs › en › guide",
                "monitor.md  docs › zh › guide",
                "ClusterMapper.xml  dolphinscheduler-dao › mapper",
            ),
            places(
                "docs/docs/en/guide/upgrade/incompatible.md",
                "docs/docs/zh/guide/upgrade/incompatible.md",
                "docs/docs/en/guide/monitor.md",
                "docs/docs/zh/guide/monitor.md",
                "dolphinscheduler-dao/src/main/resources/org/apache/dolphinscheduler/dao/mapper/ClusterMapper.xml",
            ),
        )
    }

    /** Folders are added until every one differs: two of three still alike after the first get the next that differs. */
    @Test
    fun threeAlikeKeepGettingFoldersUntilAllDiffer() {
        assertEquals(
            listOf("f.md  docs › en › guide › up", "f.md  docs › zh › up", "f.md  docs › en › old › up"),
            places("docs/en/guide/up/f.md", "docs/zh/guide/up/f.md", "docs/en/old/guide/up/f.md"),
        )
    }

    @Test
    fun pathsOfDifferentDepthsAndModulesAreToldApart() {
        assertEquals(listOf("f.md  a › x › b", "f.md  a › b"), places("a/x/b/f.md", "a/b/f.md"))
        assertEquals(
            listOf("application.yml  shop › main › resources", "application.yml  shop › test › resources"),
            places("shop/src/main/resources/application.yml", "shop/src/test/resources/application.yml"),
        )
        // The same module name in two places: the folder before it tells them apart
        assertEquals(
            listOf("Util.java  a › core › x", "Util.java  b › core › x"),
            places("a/core/src/main/java/x/Util.java", "b/core/src/main/java/x/Util.java"),
        )
    }

    /** When adding single folders can't tell them apart (a repeated folder name), each shows every folder it is in. */
    @Test
    fun whenNoSingleFolderTellsThemApartEveryFolderIsShown() {
        // Every folder that differs holds the same name as another (guide, guide): adding single folders changes neither text
        assertEquals(listOf("f.md  docs › guide › guide", "f.md  docs › guide"), places("docs/guide/guide/f.md", "docs/guide/f.md"))
    }

    /** Names that differ, or the same name in another place, keep the short place [ShortPath.of] gives. */
    @Test
    fun filesThatAlreadyDifferKeepTheirShortPlace() {
        val paths = listOf(
            "dolphinscheduler-api/src/main/java/org/apache/dolphinscheduler/api/utils/Utils.java",
            "dolphinscheduler-dao/src/main/java/org/apache/dolphinscheduler/dao/utils/Utils.java",
            "src/main/java/shop/order/OrderService.java",
            "pom.xml",
        )
        val all = ShortPath.all(paths)
        paths.forEach { assertEquals(it, ShortPath.of(it), all.getValue(it)) }
        assertEquals(emptyMap<String, ShortPath>(), ShortPath.all(emptyList()))
    }

    /** The module a hint names (phase 4e-1): only a real folder before `src`, never a guess. */
    @Test
    fun theModuleIsTheFolderBeforeSrcOrNothing() {
        assertEquals(
            "dolphinscheduler-task-api",
            ShortPath.module("dolphinscheduler-task-plugin/dolphinscheduler-task-api/src/main/java/org/apache/dolphinscheduler/plugin/task/api/utils/ParameterUtils.java"),
        )
        assertEquals(null, ShortPath.module("src/main/java/shop/order/OrderService.java"))
        assertEquals(null, ShortPath.module("tools/Generate.java"))
        assertEquals(null, ShortPath.module("Generate.java"))
    }
}
