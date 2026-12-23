package io.github.ravivarmachaluvadi.reviewbuddy.dependencies

import io.github.ravivarmachaluvadi.reviewbuddy.dependencies.Poms.dep
import io.github.ravivarmachaluvadi.reviewbuddy.dependencies.Poms.managed
import io.github.ravivarmachaluvadi.reviewbuddy.dependencies.Poms.pom
import io.github.ravivarmachaluvadi.reviewbuddy.hints.HintKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What a reviewer reads for a changed version in a Gradle project. Each test gives the build files as they are on the branch,
 * and the edit that turns them back into the base, and checks every hint word for word.
 */
class GradleHintsTest {

    private val downloaded = HashMap<String, PomFile>()

    private fun hints(base: Map<String, String>, branch: Map<String, String>, renamed: Map<String, String> = emptyMap()): List<String> {
        val changed = branch.keys.associateWith { renamed[it] ?: it }.filter { (path, before) -> before in base && base[before] != branch[path] }
        return GradleHints.find(base, branch, changed) { group, artifact, version -> downloaded["$group:$artifact:$version"] }.map {
            assertEquals(HintKind.DEPENDENCY_VERSION, it.kind)
            assertTrue("line ${it.line} of ${it.path}", it.line!! in branch.getValue(it.path).lines().indices)
            "${it.path}:${it.line + 1} ${it.text}"
        }
    }

    /** The branch's files, and the same with [old] in place of [new] (in every file) as the base. */
    private fun edit(old: String, new: String, vararg branch: Pair<String, String>): List<String> {
        val files = branch.associate { (path, text) -> path to text.trimIndent() }
        assertTrue("the files must contain $new", files.values.any { new in it })
        return hints(files.mapValues { it.value.replace(new, old) }, files)
    }

    private fun check(vararg expected: String, found: () -> List<String>) = assertEquals(expected.joinToString("\n"), found().joinToString("\n"))

    private val settings = "settings.gradle" to "include 'core', 'web', 'tool'"

    // Where a version can be written

    @Test
    fun aVersionWrittenOnTheDependency() = check("build.gradle:4 com.google.code.gson:gson 2.10.1 → 2.13.2 (minor) · used by the root project") {
        edit(
            "2.10.1", "2.13.2",
            "build.gradle" to """
                def pattern = ~/a pattern with a ( in it/
                dependencies {
                    // implementation 'com.google.code.gson:old:2.13.2'
                    implementation 'com.google.code.gson:gson:2.13.2'
                }""",
        )
    }

    @Test
    fun theKotlinWayOfWritingIt() = check(
        "web/build.gradle.kts:2 a.b:one 1.0 → 1.1 (minor) · used by web",
        "web/build.gradle.kts:3 a.b:two 1.0 → 1.1 (minor) · used by web",
        "web/build.gradle.kts:4 a.b:three 1.0 → 1.1 (minor) · used by web",
        "web/build.gradle.kts:7 a.b:four 1.0 → 1.1 (minor) · only used in tests, by web",
    ) {
        edit(
            "1.0", "1.1",
            "settings.gradle.kts" to """include("web")""",
            "web/build.gradle.kts" to """
                dependencies {
                    implementation("a.b:one:1.1") { isTransitive = false }
                    "runtimeOnly"(group = "a.b", name = "two", version = "1.1")
                    add("api", "a.b:three:1.1")
                    testImplementation(
                        // the test library
                        "a.b:four:1.1",
                    )
                }""",
        )
    }

    @Test
    fun theGroovyMapAndSeveralInOneCall() = check(
        "build.gradle:2 a.b:one 1.0 → 1.1 (minor) · used by the root project",
        "build.gradle:3 a.b:three 1.0 → 1.1 (minor) · used by the root project",
        "build.gradle:3 a.b:two 1.0 → 1.1 (minor) · used by the root project",
    ) {
        edit(
            "1.0", "1.1",
            "build.gradle" to """
                dependencies {
                    api group: 'a.b', name: 'one', version: '1.1'
                    implementation 'a.b:two:1.1', "a.b:three:1.1"
                }""",
        )
    }

    /** apache/iceberg #19617, made small: one key of the catalog for a BOM and two libraries, and a version forced by hand. */
    @Test
    fun aCatalogKeyForABomAndItsLibraries() = check(
        "gradle/libs.versions.toml:2 BOM com.fasterxml.jackson:jackson-bom 2.23.0 → 2.23.1 (patch) · sets versions in 1 module: core · " +
            "2 more modules get them through that one · 1 more only imports it, for what other libraries bring in: bundle · 1 module forces a version of its own · " +
            "also the library com.fasterxml.jackson.core:jackson-core, the library com.fasterxml.jackson.core:jackson-databind",
        "kafka/build.gradle:6 com.fasterxml.jackson.core:jackson-databind 2.23.0 → 2.23.1 (patch) · forced in runtime",
    ) {
        edit(
            "2.23.0", "2.23.1",
            "settings.gradle" to """
                include 'core'
                include 'bundle'
                include 'kafka'
                include 'spark'
                project(':core').name = 'core'
                include ':kafka:kafka-runtime'
                project(':kafka:kafka-runtime').projectDir = file('kafka/runtime')
                project(':kafka:kafka-runtime').name = 'runtime'
                include ':kafka:events'
            """,
            "gradle/libs.versions.toml" to """
                [versions]
                jackson-bom = "2.23.1" # both
                jackson221 = { strictly = "2.21.7"}

                [libraries]
                jackson-bom = { module = "com.fasterxml.jackson:jackson-bom", version.ref = "jackson-bom" }
                jackson-core = { module = "com.fasterxml.jackson.core:jackson-core", version.ref = "jackson-bom" }
                jackson-databind = { module = "com.fasterxml.jackson.core:jackson-databind", version.ref = "jackson-bom" }
            """,
            "build.gradle" to """
                project(':core') {
                  dependencies {
                    implementation platform(libs.jackson.bom)
                    implementation libs.jackson.core
                    implementation libs.jackson.databind
                  }
                }
                project(":bundle") {
                  dependencies {
                    implementation platform(libs.jackson.bom)
                    implementation "com.azure:azure-identity:1.0"
                  }
                }
            """,
            "kafka/build.gradle" to """
                project(':kafka:runtime') {
                  configurations {
                    all {
                      exclude group: 'org.apache.logging.log4j'
                      resolutionStrategy {
                        force 'com.fasterxml.jackson.core:jackson-databind:2.23.1'
                      }
                    }
                  }
                  dependencies { implementation project(':core') }
                }
                project(':kafka:events') { dependencies { api project(':core') } }
            """,
            "spark/build.gradle" to """
                def major = '4.1'
                if (major != null) { apply from: file("${'$'}projectDir/v${'$'}{major}/build.gradle") }
            """,
            "spark/v4.1/build.gradle" to """
                def sparkProjects = [
                    project(":spark"),
                ]
                configure(sparkProjects) {
                  configurations.all { resolutionStrategy {
                    force "com.fasterxml.jackson.core:jackson-databind:${'$'}{libs.versions.jackson221.get()}"
                    force "com.fasterxml.jackson.core:jackson-core:${'$'}{libs.versions.jackson221.get()}"
                  } }
                }
                project(":spark") { dependencies { implementation project(':core') } }
            """,
        )
    }

    @Test
    fun everyWayACatalogWritesAVersion() = check(
        "gradle/libs.versions.toml:3 a.b:three 1.0 → 1.1 (minor) · used by the root project",
        "gradle/libs.versions.toml:5 a.b:one 1.0 → 1.1 (minor) · used by the root project",
        "gradle/libs.versions.toml:6 a.b:two 1.0 → 1.1 (minor) · used by the root project",
        "gradle/libs.versions.toml:9 Build plugin a.plugin 1.0 → 1.1 (minor) · runs in the build, not in the application",
    ) {
        edit(
            "1.0", "1.1",
            "gradle/libs.versions.toml" to """
                [versions]
                # a comment = "1.1"
                three = { strictly = "[1.0, 2.0[", prefer = "1.1" }
                [libraries]
                one = "a.b:one:1.1"
                two = { group = "a.b", name = "two", version = "1.1" }
                three_x = { module = 'a.b:three', version = { ref = "three" } }
                [plugins]
                plug = "a.plugin:1.1"
                [bundles]
                all = [
                    "two", # the last
                ]
            """,
            "build.gradle.kts" to """
                plugins { alias(libs.plugins.plug) apply false }
                dependencies {
                    implementation(rootProject.libs.one)
                    implementation(libs.bundles.all)
                    runtimeOnly(libs.three.x)
                }""",
        )
    }

    /** Another catalog, named in the settings, and the way convention plugins read one. */
    @Test
    fun aCatalogOfAnotherName() = check("gradle/tools.versions.toml:2 a.b:lib 1.0 → 1.1 (minor) · used by core, web") {
        edit(
            "1.0", "1.1",
            "settings.gradle.kts" to """
                dependencyResolutionManagement { versionCatalogs { create("deps") { from(files("gradle/tools.versions.toml")) } } }
                include("core")
                include("web")""",
            "gradle/tools.versions.toml" to "[versions]\nlib = \"1.1\"\n[libraries]\nmy-lib = { module = \"a.b:lib\", version.ref = \"lib\" }",
            "core/build.gradle.kts" to "dependencies { implementation(deps.my.lib) }",
            "web/build.gradle.kts" to "val c = 1\ndependencies { implementation(deps.findLibrary(\"my-lib\").get()) }",
        )
    }

    @Test
    fun aPropertyOfGradleProperties() = check("gradle.properties:2 a.b:lib 1.0 → 1.1 (minor) · used by core, tool, web") {
        edit(
            "1.0", "1.1",
            settings,
            "gradle.properties" to "version=5\nlibVersion = 1.1\nother=2",
            "core/build.gradle" to "dependencies { implementation \"a.b:lib:\$libVersion\" }",
            "web/build.gradle" to "dependencies { implementation \"a.b:lib:\${libVersion}\" }",
            "tool/build.gradle" to "dependencies { implementation 'a.b:lib:' + project.property('libVersion') }",
        )
    }

    @Test
    fun aModulesOwnValueComesFirst() = check("gradle.properties:1 a.b:lib 1.0.1 → 1.0.2 (patch) · used by web") {
        edit(
            "1.0.1", "1.0.2",
            settings,
            "gradle.properties" to "libVersion=1.0.2",
            "core/gradle.properties" to "libVersion=0.9",
            "core/build.gradle" to "dependencies { implementation \"a.b:lib:\$libVersion\" }",
            "web/build.gradle" to "dependencies { implementation \"a.b:lib:\$libVersion\" }",
        )
    }

    /** `ext`, a map of versions, and a map of libraries built from it, in a file of its own (as Apache Kafka does it). */
    @Test
    fun versionsInAScriptOfTheirOwn() = check(
        "gradle/dependencies.gradle:4 versions.jackson 2.1 → 2.2 (minor), for a.b:core, a.b:databind · used by core, web",
    ) {
        edit(
            "2.1", "2.2",
            settings,
            "build.gradle" to "apply from: \"\$rootDir/gradle/dependencies.gradle\"",
            "gradle/dependencies.gradle" to """
                ext { versions = [:]; libs = [:] }
                versions += [
                    gson: '1.0',
                    jackson: "2.2",
                ]
                libs += [
                    databind: "a.b:databind:${'$'}versions.jackson",
                ]
            """,
            "core/build.gradle" to "dependencies { implementation libs.databind }",
            "web/build.gradle" to "dependencies { implementation \"a.b:core:\${versions.jackson}\" }",
        )
    }

    @Test
    fun theWaysToSetAValue() = check(
        "build.gradle.kts:1 a.b:one 1.0 → 1.1 (minor) · used by the root project",
        "build.gradle.kts:2 a.b:two 1.0 → 1.1 (minor) · used by the root project",
        "build.gradle.kts:3 a.b:three 1.0 → 1.1 (minor) · used by the root project",
        "build.gradle.kts:4 a.b:four 1.0 → 1.1 (minor) · used by the root project",
    ) {
        edit(
            "1.0", "1.1",
            "build.gradle.kts" to """
                val one: String = "1.1"
                val two by extra("1.1")
                extra["three"] = "1.1"
                extra.set("four", "1.1")
                dependencies {
                    implementation("a.b:one:${'$'}one")
                    implementation("a.b:two:${'$'}two")
                    implementation("a.b:three:${'$'}{property("three")}")
                    implementation("a.b:four:${'$'}{extra["four"]}")
                }""",
        )
    }

    /** `$x.Final` is a value and a suffix, unless `x` is a map. */
    @Test
    fun aSuffixAfterAValue() = check("build.gradle:1 a.b:lib 4.1.0.Final → 4.2.0.Final (minor) · used by the root project") {
        edit("4.1.0", "4.2.0", "build.gradle" to "def netty = '4.2.0'\ndependencies { api \"a.b:lib:\$netty.Final\" }")
    }

    @Test
    fun moreWaysToWriteAVersion() = check(
        "build.gradle.kts:1 a.b:one 1.0 → 1.1 (minor) · used by the root project",
        "build.gradle.kts:2 a.b:two 1.0 → 1.1 (minor) · used by the root project",
        "build.gradle.kts:3 a.b:three 1.0 → 1.1 (minor) · used by the root project",
        "build.gradle.kts:8 a.b:four 1.0 → 1.1 (minor) · used by the root project",
        "build.gradle.kts:9 org.jetbrains.kotlin:kotlin-reflect 1.0 → 1.1 (minor) · used by the root project",
        "gradle/libs.versions.toml:2 a.b:five 1.0 → 1.1 (minor) · used by the root project",
    ) {
        edit(
            "1.0", "1.1",
            "gradle/libs.versions.toml" to "[versions]\nfive-v = \"1.1\"",
            "build.gradle.kts" to """
                val one = findProperty("nobodySetsIt") ?: "1.1"
                val two = providers.gradleProperty("nobodySetsIt").orElse("1.1").get()
                val versions = mapOf("three" to "1.1", "other" to "7")
                dependencies {
                    implementation("a.b:one:${'$'}one")
                    implementation("a.b:two:${'$'}two")
                    implementation("a.b:three:${'$'}{versions["three"]}")
                    implementation("a.b:four") { version { strictly("1.1") } }
                    implementation(kotlin("reflect", "1.1"))
                    implementation("a.b:five:${'$'}{libs.findVersion("five-v").get()}")
                }""",
        )
    }

    // What isn't a changed version

    @Test
    fun aNumberMovedIntoTheCatalogIsNoChange() = check {
        val settings = "settings.gradle" to ""
        hints(
            mapOf(settings, "build.gradle" to "dependencies { api 'a.b:lib:1.0' }", "gradle/libs.versions.toml" to "[versions]\nx = \"1\""),
            mapOf(settings, "build.gradle" to "dependencies { api libs.lib }", "gradle/libs.versions.toml" to "[versions]\nx = \"1\"\nlib = \"1.0\"\n[libraries]\nlib = { module = \"a.b:lib\", version.ref = \"lib\" }"),
        )
    }

    @Test
    fun aNumberThatMovedAndChangedIsOne() = check("gradle/libs.versions.toml:3 a.b:lib 1.0 → 2.0 (major) · used by the root project") {
        hints(
            mapOf("build.gradle" to "dependencies { api 'a.b:lib:1.0' }", "gradle/libs.versions.toml" to "[versions]\nx = \"1\""),
            mapOf("build.gradle" to "dependencies { api libs.lib }", "gradle/libs.versions.toml" to "[versions]\nx = \"1\"\nlib = \"2.0\"\n[libraries]\nlib = { module = \"a.b:lib\", version.ref = \"lib\" }"),
        )
    }

    @Test
    fun theProjectsOwnVersionJavaAndAnAddedOneGiveNone() = check {
        hints(
            mapOf("settings.gradle" to "include 'core'", "gradle.properties" to "group=shop\nversion=1.0", "build.gradle" to "ext.java = '17'\ndependencies { api \"shop:core:\$version\" }", "gradle/libs.versions.toml" to "[versions]\njava = \"17\""),
            mapOf("settings.gradle" to "include 'core'", "gradle.properties" to "group=shop\nversion=1.1", "build.gradle" to "ext.java = '21'\ndependencies { api \"shop:core:\$version\"\n api 'a.b:new:1.0' }", "gradle/libs.versions.toml" to "[versions]\njava = \"21\""),
        )
    }

    @Test
    fun aVersionThatIsntKnownGivesNone() = check { edit("1.0", "1.1", "build.gradle" to "dependencies { api \"a.b:lib:\${given}-1.1\" }") }

    /** Text that only looks like a dependency. */
    @Test
    fun commentsTextsAndBrokenFiles() = check {
        edit(
            "1.0", "1.1",
            "build.gradle" to """
                /* dependencies { api 'a.b:lib:1.1' } */
                subprojects { dependencies { api 'a.b:lib:1.1' } }
                task x { doLast { println 'a.b:lib:1.1' + "}" } }
                def pattern = ~/a.b:"lib:1.1/
                dependencies { runtimeOnly files('a.b:lib:1.1') }
            """,
            "gradle/libs.versions.toml" to "[versions\nlib = 1.1 = \"",
        )
    }

    /** A file in the middle of an edit gives what can be read. */
    @Test
    fun aFileThatIsntFinished() = check("build.gradle:2 a.b:lib 1.0 → 1.1 (minor) · used by the root project") {
        edit("1.0", "1.1", "build.gradle" to "dependencies { api 'c.d:\n api 'a.b:lib:1.1'\n api(\"c.d:e:\${x\n } ) ]\n api 'a.b:")
    }

    @Test
    fun aMovedFileIsCompared() = check("app/build.gradle:1 a.b:lib 1.0 → 1.1 (minor) · used by app") {
        hints(
            mapOf("old/build.gradle" to "dependencies { api 'a.b:lib:1.0' }", "settings.gradle" to "include 'old'"),
            mapOf("app/build.gradle" to "dependencies { api 'a.b:lib:1.1' }", "settings.gradle" to "include 'app'"),
            renamed = mapOf("app/build.gradle" to "old/build.gradle"),
        )
    }

    // Who gets it

    @Test
    fun blocksForSeveralModules() = check(
        "build.gradle:2 a.b:every 1.0 → 1.1 (minor) · used by core, tool, web",
        "build.gradle:5 a.b:some 1.0 → 1.1 (minor) · used by core, web",
        "build.gradle:7 a.b:most 1.0 → 1.1 (minor) · used by core, tool",
    ) {
        edit(
            "1.0", "1.1",
            settings,
            "build.gradle" to """
                subprojects {
                    afterEvaluate { dependencies { implementation 'a.b:every:1.1' } }
                }
                configure([project(':core'), project(':web')]) {
                    dependencies { implementation 'a.b:some:1.1' }
                }
                configure(subprojects - project(':web')) { dependencies { api 'a.b:most:1.1' } }""",
            "core/build.gradle" to "",
        )
    }

    /** Which modules `libraryProjects` holds can't be read. */
    @Test
    fun modulesThatCantBeTold() = check("build.gradle:1 a.b:lib 1.0 → 1.1 (minor) · used by at least core") {
        edit(
            "1.0", "1.1",
            settings,
            "build.gradle" to """
                ext.lib = '1.1'
                configure(subprojects.findAll { it.name != 'tool' }) { dependencies { api "a.b:lib:${'$'}lib" } }
            """,
            "core/build.gradle" to "dependencies { api \"a.b:lib:\$lib\" }",
        )
    }

    /** spring-projects/spring-framework, made small: a platform for every module but itself. Holding the BOM isn't using it. */
    @Test
    fun allModulesButOne() = check(
        "platform/platform.gradle:2 BOM x.y:bom 1.0 → 1.1 (minor) · sets versions in 1 module: core",
        "platform/platform.gradle:3 a.b:lib 1.0 → 1.1 (minor) · used by web",
    ) {
        edit(
            "1.0", "1.1",
            "settings.gradle" to "include 'platform', 'core', 'web', 'tool'",
            "build.gradle" to """
                configure(allprojects - project(":platform")) {
                    dependencies { management(enforcedPlatform(dependencies.project(path: ":platform"))) }
                }""",
            "platform/platform.gradle" to """
                dependencies {
                    api(platform("x.y:bom:1.1"))
                    constraints { api("a.b:lib:1.1") }
                }""",
            "core/core.gradle" to "dependencies { optional(\"x.y:one\") }",
            "web/web.gradle" to "dependencies { api(\"a.b:lib\") }",
            "tool/tool.gradle" to "",
        )
    }

    /** What isn't handed on: a test or compile-only dependency, another module's test code, a named configuration, one that leaves it out. */
    @Test
    fun modulesThatDontGetItThroughAnother() = check("core/build.gradle:1 a.b:lib 1.0 → 1.1 (minor) · used by core · 2 more modules get it through that one") {
        edit(
            "1.0", "1.1",
            "settings.gradle" to "include 'core', 'app', 'top', 't', 'c', 'f', 'n', 'x'",
            "core/build.gradle" to "dependencies { implementation 'a.b:lib:1.1' }",
            "app/build.gradle" to "dependencies { implementation(project(path: ':core')) { exclude group: 'c.d' } }",
            "top/build.gradle.kts" to "dependencies { runtimeOnly(projects.app) }",
            "t/build.gradle" to "dependencies { testImplementation project(':core') }",
            "c/build.gradle" to "dependencies { compileOnly project(':core') }",
            "f/build.gradle" to "dependencies { implementation(testFixtures(project(':core'))) }",
            "n/build.gradle" to "dependencies { implementation project(path: ':core', configuration: 'shadow') }",
            "x/build.gradle" to "dependencies { implementation(project(':core')) { exclude group: 'a.b', module: 'lib' } }",
        )
    }

    @Test
    fun aLibraryUsedOnlyToCompileStaysInItsModule() = check("core/build.gradle:1 a.b:lib 1.0 → 1.1 (minor) · used by core") {
        edit(
            "1.0", "1.1", settings,
            "core/build.gradle" to "dependencies { compileOnly 'a.b:lib:1.1' }",
            "web/build.gradle" to "dependencies { implementation project(':core') }",
        )
    }

    @Test
    fun aConventionPluginOfTheBuild() = check("buildSrc/src/main/kotlin/shop.java-conventions.gradle.kts:2 a.b:lib 1.0 → 1.1 (minor) · used by core, web") {
        edit(
            "1.0", "1.1", settings,
            "buildSrc/build.gradle.kts" to "plugins { `kotlin-dsl` }",
            "buildSrc/src/main/kotlin/shop.java-conventions.gradle.kts" to "plugins { `java-library` }\ndependencies { implementation(\"a.b:lib:1.1\") }",
            "core/build.gradle.kts" to "plugins { id(\"shop.java-conventions\") }",
            "web/build.gradle.kts" to "plugins { `shop.java-conventions` }",
            "tool/build.gradle.kts" to "plugins { `java-library` }",
        )
    }

    /** Folders with a build file count also when the settings list the modules in a way that can't be read. */
    @Test
    fun modulesTheSettingsDontName() = check("build.gradle:1 a.b:lib 1.0 → 1.1 (minor) · used by nested:api, web:api") {
        edit(
            "1.0", "1.1",
            "settings.gradle" to "rootDir.eachDir { include it.name }",
            "build.gradle" to "ext.lib = '1.1'",
            "web/api/build.gradle" to "dependencies { api \"a.b:lib:\$lib\" }",
            "nested/api/api.gradle" to "dependencies { api \"a.b:lib:\$lib\" }",
        )
    }

    @Test
    fun modulesWithAnotherNameOrFolder() = check("gradle.properties:1 a.b:lib 1.0 → 1.1 (minor) · used by shop-core, web") {
        edit(
            "1.0", "1.1",
            "settings.gradle" to """
                include 'core', 'web'
                project(':core').name = 'shop-core'
                project(':web').projectDir = new File(settingsDir, 'modules/the-web')
            """,
            "gradle.properties" to "lib=1.1",
            "core/build.gradle" to "dependencies { api \"a.b:lib:\$lib\" }",
            "modules/the-web/build.gradle" to "dependencies { api \"a.b:lib:\$lib\" }",
        )
    }

    /** What a parent says for all below it isn't for a folder that only holds them. */
    @Test
    fun foldersThatOnlyHoldModules() = check("build.gradle:1 a.b:lib 1.0 → 1.1 (minor) · used by core, web") {
        edit("1.0", "1.1", "settings.gradle" to "include 'group:core', 'group:web'", "build.gradle" to "allprojects { dependencies { api 'a.b:lib:1.1' } }")
    }

    /** A value set in the block of one module isn't another's. */
    @Test
    fun aValueInTheBlockOfOneModule() = check("build.gradle:2 a.b:lib 1.0 → 1.1 (minor) · used by group:core") {
        edit(
            "1.0", "1.1",
            "settings.gradle" to "include 'group:core', 'group:web', 'core'",
            "build.gradle" to """
                allprojects { dependencies { api "a.b:lib:${'$'}lib" } }
                project(':group:core') { ext.lib = '1.1' }
                project(':group:web') { ext.lib = '3' }
                project(':core') { ext.lib = '4' }
            """,
        )
    }

    @Test
    fun testCodeInOtherSourceSets() = check("gradle.properties:1 a.b:lib 1.0 → 1.1 (minor) · only used in tests, by core, tool, web") {
        edit(
            "1.0", "1.1", settings,
            "gradle.properties" to "lib=1.1",
            "core/build.gradle" to "testing { suites { integration { dependencies { implementation \"a.b:lib:\$lib\" } } } }",
            "web/build.gradle" to "sourceSets { commonTest { dependencies { implementation \"a.b:lib:\$lib\" } } }",
            "tool/build.gradle" to "dependencies { testFixturesApi \"a.b:lib:\$lib\" }",
        )
    }

    /** Two builds in one repository, each with settings of its own. */
    @Test
    fun aBuildInAFolder() = check("backend/gradle.properties:1 a.b:lib 1.0 → 1.1 (minor) · used by api") {
        edit(
            "1.0", "1.1",
            "backend/settings.gradle" to "include 'api'",
            "backend/gradle.properties" to "lib=1.1",
            "backend/api/build.gradle" to "dependencies { api \"a.b:lib:\$lib\" }",
            "app/settings.gradle" to "include 'api'",
            "app/gradle.properties" to "lib=7",
            "app/api/build.gradle" to "dependencies { api \"a.b:lib:\$lib\" }",
        )
    }

    // BOMs

    /** oxia-db/oxia-client-java #418, made small: a BOM for every module, and one that uses what it sets. */
    @Test
    fun aBomForEveryModule() = check(
        "gradle/libs.versions.toml:2 BOM io.grpc:grpc-bom 1.75.0 → 1.84.0 (minor) · sets versions in 1 module: client · 1 more module gets them through that one · " +
            "1 more only imports it, for what other libraries bring in: api",
    ) {
        edit(
            "1.75.0", "1.84.0",
            "settings.gradle.kts" to "include(\"api\")\ninclude(\"client\")\ninclude(\"perf\")",
            "gradle/libs.versions.toml" to """
                [versions]
                grpc = "1.84.0"
                [libraries]
                grpc-bom = { module = "io.grpc:grpc-bom", version.ref = "grpc" }
                netty-bom = { module = "io.netty:netty-bom", version = "4.2" }
                grpc-core = { module = "io.grpc:grpc-core" }
                netty = { module = "io.netty:netty-buffer" }
            """,
            "build.gradle.kts" to """
                subprojects {
                    dependencies {
                        "implementation"(platform(rootProject.libs.grpc.bom))
                        "implementation"(platform(rootProject.libs.netty.bom))
                    }
                }""",
            "api/build.gradle.kts" to "dependencies { api(libs.netty) }",
            "client/build.gradle.kts" to "dependencies {\n    api(project(\":api\"))\n    implementation(libs.grpc.core)\n}",
            "perf/build.gradle.kts" to "dependencies { implementation(project(\":client\")) }",
        )
    }

    /** With the BOM's file here, exactly the libraries it lists, whatever their group is. */
    @Test
    fun aBomWhoseFileIsHere() {
        val files = arrayOf(
            settings,
            "core/build.gradle" to "dependencies { api enforcedPlatform('x.y:bom:1.1')\n api platform('c.d:bom:3')\n api 'other:lib'\n api 'c.d:e' }",
            "web/build.gradle" to "dependencies { api platform('x.y:bom:1.1')\n api platform('c.d:bom:3')\n api 'odd:one' }",
        )
        check(
            "core/build.gradle:1 BOM x.y:bom 1.0 → 1.1 (minor) · no module found that uses a version it sets · 1 only imports it, for what other libraries bring in: core",
            "web/build.gradle:1 BOM x.y:bom 1.0 → 1.1 (minor) · no module found that uses a version it sets · 1 only imports it, for what other libraries bring in: web",
        ) { edit("1.0", "1.1", *files) }
        downloaded["x.y:bom:1.0"] = PomReader.parse("bom", pom("bom", managed(dep("other:lib:7")), group = "x.y"), inProject = false)!!
        check(
            "core/build.gradle:1 BOM x.y:bom 1.0 → 1.1 (minor) · sets versions in 1 module: core",
            "web/build.gradle:1 BOM x.y:bom 1.0 → 1.1 (minor) · no module found that uses a version it sets · 1 only imports it, for what other libraries bring in: web",
        ) { edit("1.0", "1.1", *files) }
    }

    /** The project's own platform: a module that lists versions for the others. */
    @Test
    fun theProjectsOwnPlatform() = check(
        "platform/build.gradle:4 a.b:lib 1.0 → 1.1 (minor) · used by core",
        "platform/build.gradle:5 a.b:deep 1.0 → 1.1 (minor) · no module names it: it counts where another library brings it in",
    ) {
        edit(
            "1.0", "1.1",
            "settings.gradle" to "include 'platform', 'core'",
            "platform/build.gradle" to """
                plugins { id 'java-platform' }
                dependencies {
                    constraints {
                        api 'a.b:lib:1.1'
                        api('a.b:deep:1.1') { because 'a fix' }
                    }
                }""",
            "core/build.gradle" to "dependencies {\n implementation platform(project(':platform'))\n implementation 'a.b:lib'\n}",
        )
    }

    /** Spring Boot's plugin with the one for dependency versions: its number is the BOM's. */
    @Test
    fun springBootsPluginIsABom() = check(
        "build.gradle:2 BOM org.springframework.boot:spring-boot-dependencies 4.1.2 → 4.2.0 (minor) · sets versions in 1 module: the root project · also the build plugin org.springframework.boot",
        "build.gradle:7 BOM org.springframework.cloud:spring-cloud-dependencies 2025.1.0 → 2026.0.0 (major) · sets versions in 1 module: the root project",
    ) {
        val branch = """
            plugins {
                id 'org.springframework.boot' version '4.2.0'
                id 'io.spring.dependency-management' version '1.1.7'
                id 'java'
            }
            ext {
                set('springCloudVersion', "2026.0.0")
            }
            dependencies {
                implementation 'org.springframework.boot:spring-boot-starter-web'
                implementation 'org.springframework.cloud:spring-cloud-starter-config'
            }
            dependencyManagement {
                imports { mavenBom "org.springframework.cloud:spring-cloud-dependencies:${'$'}{springCloudVersion}" }
            }
        """.trimIndent()
        hints(mapOf("build.gradle" to branch.replace("4.2.0", "4.1.2").replace("2026.0.0", "2025.1.0")), mapOf("build.gradle" to branch))
    }

    /** Without the plugin for dependency versions it is a plugin, unless a module takes the BOM from it by name. */
    @Test
    fun springBootsPluginWithoutTheOther() = check(
        "build.gradle.kts:1 BOM org.springframework.boot:spring-boot-dependencies 4.1.2 → 4.2.0 (minor) · sets versions in 1 module: web · also the build plugin org.springframework.boot",
    ) {
        edit(
            "4.1.2", "4.2.0", settings,
            "build.gradle.kts" to "plugins { id(\"org.springframework.boot\") version \"4.2.0\" apply false }",
            "core/build.gradle.kts" to "dependencies { api(\"a.b:lib:1\") }",
            "web/build.gradle.kts" to "dependencies { api(platform(org.springframework.boot.gradle.plugin.SpringBootPlugin.BOM_COORDINATES))\n api(\"org.springframework.boot:spring-boot-starter\") }",
        )
    }

    /** `apply false` only fetches the plugin: the BOM isn't brought in. */
    @Test
    fun springBootsPluginThatIsntApplied() = check("build.gradle:2 Build plugin org.springframework.boot 4.1.2 → 4.2.0 (minor) · runs in the build, not in the application") {
        edit(
            "4.1.2", "4.2.0",
            "build.gradle" to """
                plugins {
                    id 'org.springframework.boot' version '4.2.0' apply false
                    id 'io.spring.dependency-management' version '1.1.7'
                }
                dependencies { api 'org.springframework.boot:spring-boot-starter' }""",
        )
    }

    @Test
    fun aVersionLeftToABom() = check("build.gradle:3 x.y:lib 1.0 → 2.0 (major) · used by the root project") {
        downloaded["x.y:bom:5"] = PomReader.parse("bom", pom("bom", managed(dep("x.y:lib:2.0")), group = "x.y"), inProject = false)!!
        hints(
            mapOf("build.gradle" to "dependencies {\n api platform('x.y:bom:5')\n api 'x.y:lib:1.0'\n}"),
            mapOf("build.gradle" to "dependencies {\n api platform('x.y:bom:5')\n api 'x.y:lib'\n}"),
        )
    }

    /** The rules of Spring's plugin for dependency versions. */
    @Test
    fun springsRules() = check(
        "build.gradle:3 a.b:one 1.0 → 1.1 (minor) · used by the root project",
        "build.gradle:4 a.b:two 1.0 → 1.1 (minor) · used by the root project",
    ) {
        edit(
            "1.0", "1.1",
            "build.gradle" to """
                dependencyManagement {
                    dependencies {
                        dependency 'a.b:one:1.1'
                        dependencySet(group: 'a.b', version: '1.1') {
                            entry 'two'
                        }
                    }
                }
                dependencies { implementation 'a.b:one'; implementation 'a.b:two' }""",
        )
    }

    // The build itself

    /** A build of its own for the plugins: nothing in it gets into the application. */
    @Test
    fun aBuildForThePlugins() = check(
        "gradle/libs.versions.toml:2 Build library a.b:helper 1.0 → 1.1 (minor) · runs in the build, not in the application",
        "web/build.gradle.kts:1 Build plugin org.jetbrains.kotlin.jvm 1.0 → 1.1 (minor) · runs in the build, not in the application",
    ) {
        edit(
            "1.0", "1.1",
            "settings.gradle.kts" to "pluginManagement { includeBuild(\"build-logic\") }\ninclude(\"web\")",
            "gradle/libs.versions.toml" to "[libraries]\nhelper = \"a.b:helper:1.1\"",
            "build-logic/settings.gradle.kts" to "dependencyResolutionManagement { versionCatalogs { create(\"libs\") { from(files(\"../gradle/libs.versions.toml\")) } } }",
            "build-logic/build.gradle.kts" to "dependencies { implementation(libs.helper) }",
            "web/build.gradle.kts" to "plugins { kotlin(\"jvm\") version \"1.1\" }",
        )
    }

    @Test
    fun pluginsAndTools() = check(
        "build.gradle:2 Build plugin a.b:gradle-plugin 1.0 → 1.1 (minor) · runs in the build, not in the application",
        "build.gradle:5 Build plugin some.plugin 1.0 → 1.1 (minor) · runs in the build, not in the application",
        "build.gradle:9 Build library com.puppycrawl:checkstyle 1.0 → 1.1 (minor) · runs in the build, not in the application",
        "buildSrc/build.gradle:1 Build library c.d:helper 1.0 → 1.1 (minor) · runs in the build, not in the application",
        "settings.gradle:1 Build plugin set.up 1.0 → 1.1 (minor) · runs in the build, not in the application",
    ) {
        edit(
            "1.0", "1.1",
            "settings.gradle" to "plugins { id 'set.up' version '1.1' }",
            "build.gradle" to """
                buildscript { dependencies {
                    classpath 'a.b:gradle-plugin:1.1'
                } }
                plugins {
                    id 'some.plugin' version '1.1'
                    id 'java'
                }
                dependencies {
                    checkstyle 'com.puppycrawl:checkstyle:1.1'
                }""",
            "buildSrc/build.gradle" to "dependencies { implementation 'c.d:helper:1.1' }",
        )
    }

    /** In the catalog, but in no module's dependencies. */
    @Test
    fun catalogEntriesNoModuleUses() = check(
        "gradle/libs.versions.toml:2 a.b:swap 1.0 → 1.1 (minor) · in no module's dependencies, but named in build.gradle",
        "gradle/libs.versions.toml:3 a.b:unused 1.0 → 1.1 (minor) · no module found that uses it",
        "gradle/libs.versions.toml:4 version key checkstyle 1.0 → 1.1 (minor) · named in build.gradle",
    ) {
        edit(
            "1.0", "1.1",
            "gradle/libs.versions.toml" to """
                [versions]
                swap = "1.1"
                unused = "1.1"
                checkstyle = "1.1"
                nobody = "1.1"
                java = "1.1"
                [libraries]
                swap-it = { module = "a.b:swap", version.ref = "swap" }
                unused = { module = "a.b:unused", version.ref = "unused" }
            """,
            "build.gradle" to """
                configurations.all { resolutionStrategy.dependencySubstitution { substitute module("x:y") using module(libs.swap.it.get().toString()) } }
                checkstyle { toolVersion = libs.versions.checkstyle.get() }
                java { toolchain { languageVersion = libs.versions.java.get() } }
            """,
        )
    }

    /** spring-projects/spring-boot, made small: a block of the build's own reads the property, and what it does with it can't be told. */
    @Test
    fun aPropertyABlockOfTheBuildsOwnReads() = check(
        "gradle.properties:2 Build plugin a.b:codec 1.0 → 1.1 (minor) · runs in the build, not in the application · but codecVersion is also named in platform/build.gradle",
        "gradle.properties:3 tomcatVersion 1.0 → 1.1 (minor) · named in platform/build.gradle",
    ) {
        edit(
            "1.0", "1.1",
            "settings.gradle" to "include 'platform'",
            "gradle.properties" to "version=1.1\ncodecVersion=1.1\ntomcatVersion=1.1\nnobodysVersion=1.1\nshopVersion=1.1\njavaVersion=1.1\ntomcat=1.1",
            "build.gradle" to "buildscript { dependencies { classpath \"a.b:codec:\${codecVersion}\" } }\nallprojects { version = \"\$shopVersion\" }\next.java = javaVersion",
            "platform/build.gradle" to "bom {\n library(\"Codec\", \"\${codecVersion}\") { }\n library(\"Tomcat\", \"\${tomcatVersion}\") { }\n}",
        )
    }

    /** Files made to keep the reader busy: brackets a thousand deep, values that double each other. */
    @Test(timeout = 20_000)
    fun filesThatNeverEnd() = check("build.gradle:1 a.b:ok 1.0 → 1.1 (minor) · used by the root project") {
        val doubling = (1..60).joinToString("\n") { "ext.v$it = \"\${v${it + 1}}\${v${it + 1}}\${v${it % 9 + 1}}\"" }
        edit(
            "1.0", "1.1",
            "build.gradle" to "dependencies { api 'a.b:ok:1.1' }\n$doubling\ndependencies { api \"a.b:lib:\$v1\"; api libs.x }\next.libs = [x: [libs.x, libs.x, libs.x, libs.x]]\n" +
                "x".repeat(50_000) + "(".repeat(5_000) + "{".repeat(5_000) + "\"\${" + "y".repeat(50_000),
            "gradle/libs.versions.toml" to "[versions]\na = " + "[".repeat(100_000),
        )
    }

    /** A circle in the values, or scripts that apply each other, ends. */
    @Test
    fun circles() = check("build.gradle:3 c.d:ok 1.0 → 1.1 (minor) · used by the root project") {
        edit(
            "1.0", "1.1",
            "build.gradle" to """
                apply from: 'other.gradle'
                ext { a = "${'$'}b"; b = "${'$'}a" }
                dependencies { api "a.b:lib:${'$'}a"; api 'c.d:ok:1.1'; implementation project(':') }
            """,
            "other.gradle" to "apply from: 'build.gradle'",
        )
    }
}
