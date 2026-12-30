package io.github.ravivarmachaluvadi.reviewbuddy.dependencies

import com.intellij.openapi.util.io.FileUtil
import io.github.ravivarmachaluvadi.reviewbuddy.dependencies.Poms.bom
import io.github.ravivarmachaluvadi.reviewbuddy.dependencies.Poms.dep
import io.github.ravivarmachaluvadi.reviewbuddy.dependencies.Poms.deps
import io.github.ravivarmachaluvadi.reviewbuddy.dependencies.Poms.managed
import io.github.ravivarmachaluvadi.reviewbuddy.dependencies.Poms.pom
import io.github.ravivarmachaluvadi.reviewbuddy.dependencies.Poms.profile
import io.github.ravivarmachaluvadi.reviewbuddy.dependencies.Poms.props
import io.github.ravivarmachaluvadi.reviewbuddy.hints.HintKind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * What a reviewer reads for a changed version in a Maven project. Each test gives the poms as they are on the branch, and
 * the edits that turn them back into the base, and checks every hint word for word.
 */
class DependencyHintsTest {

    private val repository: File = FileUtil.createTempDirectory("review-buddy-m2", null, false)

    @After
    fun deleteRepository() {
        FileUtil.delete(repository)
    }

    /** Puts a library's pom where Maven keeps downloaded ones. */
    private fun downloaded(group: String, artifact: String, version: String, text: String) {
        val file = File(repository, "${group.replace('.', '/')}/$artifact/$version/$artifact-$version.pom")
        file.parentFile.mkdirs()
        file.writeText(text)
    }

    private fun hints(base: Map<String, String>, branch: Map<String, String>, renamed: Map<String, String> = emptyMap()): List<String> {
        val changed = branch.keys.associateWith { renamed[it] ?: it }.filter { (path, before) -> before in base && base[before] != branch[path] }
        return DependencyHints.find(base, branch, changed, LocalMavenRepository(repository.toPath())).map {
            assertEquals(HintKind.DEPENDENCY_VERSION, it.kind)
            val line = branch.getValue(it.path).lines()[it.line!!]
            assertTrue("the hint's line holds a version, or the dependency that left it out: $line", "ersion>" in line || "<artifactId>" in line)
            "${it.path}: ${it.text}"
        }
    }

    /** The branch's poms, and the same with [old] in place of [new] (in every file) as the base. */
    private fun edit(old: String, new: String, vararg branch: Pair<String, String>): List<String> {
        val poms = branch.toMap()
        assertTrue("the poms must contain $new", poms.values.any { new in it })
        return hints(poms.mapValues { it.value.replace(new, old) }, poms)
    }

    // A version and who uses it

    @Test
    fun aVersionWrittenOnTheDependency() = assertEquals(
        listOf("pom.xml: com.google.code.gson:gson 2.10.1 → 2.13.2 (minor) · used by shop"),
        edit("2.10.1", "2.13.2", "pom.xml" to pom("shop", deps(dep("com.google.code.gson:gson:2.13.2")))),
    )

    /** apache/dolphinscheduler #17980, made small: a property in a BOM's default profile. */
    @Test
    fun aPropertyInTheProfileOfTheProjectsOwnBom() = assertEquals(
        listOf("bom/pom.xml: org.apache.zookeeper:zookeeper 3.8.0 → 3.8.3 (patch), profile zk-3.8 · used by registry-zookeeper · 3 more modules get it through that one"),
        edit(
            "3.8.0", "3.8.3",
            "pom.xml" to pom("root", "<packaging>pom</packaging><modules><module>api</module></modules>"),
            "bom/pom.xml" to pom(
                "bom",
                managed(dep("org.apache.zookeeper:zookeeper:\${zookeeper.version}"), dep("shop:registry-zookeeper:\${project.version}")) +
                    "<profiles>" + profile("zk-3.4", props("zookeeper.version" to "3.4.14")) +
                    profile("zk-3.8", props("zookeeper.version" to "3.8.3"), default = true) + "</profiles>",
                parent = "shop:root:1.0",
            ),
            "registry/pom.xml" to pom("registry-zookeeper", managed(bom("shop:bom:1.0")) + deps(dep("org.apache.zookeeper:zookeeper")), parent = "shop:root:1.0"),
            "all/pom.xml" to pom("registry-all", managed(bom("shop:bom:1.0")) + deps(dep("shop:registry-zookeeper")), parent = "shop:root:1.0"),
            "api/pom.xml" to pom("api", deps(dep("shop:registry-all:1.0")), parent = "shop:root:1.0"),
            "worker/pom.xml" to pom("worker", deps(dep("shop:registry-all:1.0")), parent = "shop:root:1.0"),
            "other/pom.xml" to pom("other", deps(dep("shop:api:1.0", "scope=test")), parent = "shop:root:1.0"),
        ),
    )

    /** A profile that isn't on by default: its own version, not the default one. */
    @Test
    fun aPropertyInAProfileThatIsOffByDefault() = assertEquals(
        listOf("pom.xml: org.apache.zookeeper:zookeeper 3.4.13 → 3.4.14 (patch), profile zk-3.4 · used by shop"),
        edit(
            "3.4.13", "3.4.14",
            "pom.xml" to pom(
                "shop",
                props("zookeeper.version" to "3.8.3") + deps(dep("org.apache.zookeeper:zookeeper:\${zookeeper.version}")) +
                    "<profiles>${profile("zk-3.4", props("zookeeper.version" to "3.4.14"))}</profiles>",
            ),
        ),
    )

    /** The profile that is on by default sets the property, so the value above it doesn't count. */
    @Test
    fun aValueTheDefaultProfileReplacesIsNoChange() {
        val poms = arrayOf(
            "pom.xml" to pom(
                "shop",
                props("zookeeper.version" to "3.7.1") + deps(dep("org.apache.zookeeper:zookeeper:\${zookeeper.version}")) +
                    "<profiles>${profile("zk-3.8", props("zookeeper.version" to "3.8.3"), default = true)}</profiles>",
            ),
        )
        assertEquals(emptyList<String>(), edit("3.7.0", "3.7.1", *poms))
        assertEquals(listOf("pom.xml: org.apache.zookeeper:zookeeper 3.8.0 → 3.8.3 (patch), profile zk-3.8 · used by shop"), edit("3.8.0", "3.8.3", *poms))
    }

    @Test
    fun onePropertyForSeveralLibrariesIsOneHint() = assertEquals(
        listOf("pom.xml: grpc.version 1.56.1 → 1.60.0 (minor), for io.grpc:grpc-netty, io.grpc:grpc-protobuf, io.grpc:grpc-stub and 1 more · used by shop"),
        edit(
            "1.56.1", "1.60.0",
            "pom.xml" to pom("shop", props("grpc.version" to "1.60.0") + deps(*listOf("netty", "protobuf", "stub", "core").map { dep("io.grpc:grpc-$it:\${grpc.version}") }.toTypedArray())),
        ),
    )

    /** `${a}` that is itself `${b}`: the hint is where the text changed. */
    @Test
    fun aPropertyBehindAProperty() = assertEquals(
        listOf("pom.xml: io.netty:netty-all 4.1.1 → 4.2.0 (minor) · used by shop"),
        edit(
            "4.1.1", "4.2.0",
            "pom.xml" to pom("shop", props("netty.version" to "\${netty4.version}", "netty4.version" to "4.2.0") + deps(dep("io.netty:netty-all:\${netty.version}"))),
        ),
    )

    @Test
    fun aVersionSetInTheParentReachesTheModulesThatUseTheLibrary() = assertEquals(
        listOf("pom.xml: org.apache.kafka:kafka-clients 3.9.1 → 4.1.0 (major) · used by orders, payments · 1 only in tests"),
        edit(
            "3.9.1", "4.1.0",
            "pom.xml" to pom("root", "<packaging>pom</packaging>" + managed(dep("org.apache.kafka:kafka-clients:4.1.0"))),
            "orders/pom.xml" to pom("orders", deps(dep("org.apache.kafka:kafka-clients")), parent = "shop:root:1.0"),
            "payments/pom.xml" to pom("payments", deps(dep("org.apache.kafka:kafka-clients")), parent = "shop:root:1.0"),
            "mail/pom.xml" to pom("mail", deps(dep("org.apache.kafka:kafka-clients", "scope=test")), parent = "shop:root:1.0"),
            "web/pom.xml" to pom("web", parent = "shop:root:1.0"),
        ),
    )

    /** A module that sets the property itself keeps its own version. */
    @Test
    fun aModuleWithItsOwnVersionIsNotListed() = assertEquals(
        listOf("pom.xml: com.google.guava:guava 32.1.2-jre → 33.0.0-jre (major) · used by orders"),
        edit(
            "32.1.2-jre", "33.0.0-jre",
            "pom.xml" to pom("root", props("guava.version" to "33.0.0-jre") + managed(dep("com.google.guava:guava:\${guava.version}"))),
            "orders/pom.xml" to pom("orders", deps(dep("com.google.guava:guava")), parent = "shop:root:1.0"),
            "old/pom.xml" to pom("old", props("guava.version" to "20.0") + deps(dep("com.google.guava:guava")), parent = "shop:root:1.0"),
            "fixed/pom.xml" to pom("fixed", deps(dep("com.google.guava:guava:19.0")), parent = "shop:root:1.0"),
        ),
    )

    /** The property is changed in a module, the version that uses it is written in the parent. */
    @Test
    fun aModulesOwnValueOfTheParentsProperty() = assertEquals(
        listOf("old/pom.xml: com.google.guava:guava 20.0 → 21.0 (major) · used by old"),
        edit(
            "<guava.version>20.0", "<guava.version>21.0",
            "pom.xml" to pom("root", props("guava.version" to "33.0.0-jre") + managed(dep("com.google.guava:guava:\${guava.version}"))),
            "orders/pom.xml" to pom("orders", deps(dep("com.google.guava:guava")), parent = "shop:root:1.0"),
            "old/pom.xml" to pom("old", props("guava.version" to "21.0") + deps(dep("com.google.guava:guava")), parent = "shop:root:1.0"),
        ),
    )

    /** A version pinned for what other libraries bring in: nobody names it. */
    @Test
    fun aLibraryNoModuleNames() = assertEquals(
        listOf("pom.xml: org.yaml:snakeyaml 2.0 → 2.2 (minor) · no module names it: it counts where another library brings it in"),
        edit("2.0", "2.2", "pom.xml" to pom("root", managed(dep("org.yaml:snakeyaml:2.2"))), "a/pom.xml" to pom("a", parent = "shop:root:1.0")),
    )

    /** YunaiV/yudao-cloud: a module that names its way to the library as optional has it, and the modules that depend on that one don't. */
    @Test
    fun anOptionalDependencyEndsTheWay() = assertEquals(
        listOf("core/pom.xml: a.b:lib 1.0 → 1.1 (minor) · used by core · 1 more module gets it through that one"),
        edit(
            "1.0", "1.1",
            "pom.xml" to pom("root"),
            "core/pom.xml" to pom("core", deps(dep("a.b:lib:1.1")), parent = "shop:root:1.0"),
            "excel/pom.xml" to pom("excel", deps(dep("shop:core:1.0", "optional=true")), parent = "shop:root:1.0"),
            "app/pom.xml" to pom("app", deps(dep("shop:excel:1.0")), parent = "shop:root:1.0"),
            "without/pom.xml" to pom("without", deps(dep("shop:core:1.0", "optional=true", "not=a.b:lib")), parent = "shop:root:1.0"),
            "test/pom.xml" to pom("test", deps(dep("shop:core:1.0", "optional=true", "scope=test")), parent = "shop:root:1.0"),
        ),
    )

    /** What isn't handed on: a test, provided or optional dependency, a test-jar, and one that excludes the library. */
    @Test
    fun modulesThatDontGetItThroughAnother() = assertEquals(
        listOf("pom.xml: a.b:lib 1.0.1 → 1.0.2 (patch) · used by core · 1 more module gets it through that one"),
        edit(
            "1.0.1", "1.0.2",
            "pom.xml" to pom("root", managed(dep("a.b:lib:1.0.2"))),
            "core/pom.xml" to pom("core", deps(dep("a.b:lib")), parent = "shop:root:1.0"),
            "app/pom.xml" to pom("app", deps(dep("shop:core:1.0")), parent = "shop:root:1.0"),
            "t/pom.xml" to pom("t", deps(dep("shop:core:1.0", "scope=test")), parent = "shop:root:1.0"),
            "p/pom.xml" to pom("p", deps(dep("shop:core:1.0", "scope=provided")), parent = "shop:root:1.0"),
            "j/pom.xml" to pom("j", deps(dep("shop:core:1.0", "type=test-jar")), parent = "shop:root:1.0"),
            "x/pom.xml" to pom("x", deps(dep("shop:core:1.0", "not=a.b:lib")), parent = "shop:root:1.0"),
            "y/pom.xml" to pom("y", deps(dep("shop:core:1.0", "not=*:*")), parent = "shop:root:1.0"),
            "o/pom.xml" to pom("o", deps(dep("a.b:lib:1.0", "optional=true")), parent = "shop:root:1.0"),
        ),
    )

    /** The scope can be left to the managed version as well. */
    @Test
    fun theScopeOfTheRule() = assertEquals(
        listOf("pom.xml: org.junit.jupiter:junit-jupiter 5.10.0 → 5.11.0 (minor) · only used in tests, by a"),
        edit(
            "5.10.0", "5.11.0",
            "pom.xml" to pom("root", "<packaging>pom</packaging>" + managed(dep("org.junit.jupiter:junit-jupiter:5.11.0", "scope=test"))),
            "a/pom.xml" to pom("a", deps(dep("org.junit.jupiter:junit-jupiter")), parent = "shop:root:1.0"),
        ),
    )

    /** A version of the module's or its parent's own comes before a BOM's, wherever it stands. */
    @Test
    fun aVersionWrittenInTheProjectComesBeforeABoms() = assertEquals(
        listOf("bom/pom.xml: a.b:lib 1.0.5 → 1.1 (minor) · used by two"),
        edit(
            "1.0.5", "1.1",
            "bom/pom.xml" to pom("bom", managed(dep("a.b:lib:1.1"))),
            "one/pom.xml" to pom("one", managed(bom("shop:bom:1.0"), dep("a.b:lib:0.9")) + deps(dep("a.b:lib"))),
            "two/pom.xml" to pom("two", managed(bom("shop:bom:1.0")) + deps(dep("a.b:lib"))),
        ),
    )

    @Test
    fun anOptionalOrProvidedLibraryStaysInItsModule() = assertEquals(
        listOf("pom.xml: a.b:lib 1.0.1 → 1.0.2 (patch) · used by one, two"),
        edit(
            "1.0.1", "1.0.2",
            "pom.xml" to pom("root", managed(dep("a.b:lib:1.0.2"))),
            "one/pom.xml" to pom("one", deps(dep("a.b:lib", "optional=true")), parent = "shop:root:1.0"),
            "two/pom.xml" to pom("two", deps(dep("a.b:lib", "scope=provided")), parent = "shop:root:1.0"),
            "app/pom.xml" to pom("app", deps(dep("shop:one:1.0"), dep("shop:two:1.0")), parent = "shop:root:1.0"),
        ),
    )

    /** The parent's own dependencies reach every module below it. */
    @Test
    fun aDependencyOfTheParentIsEveryModules() = assertEquals(
        listOf("pom.xml: org.slf4j:slf4j-api 1.7.36 → 2.0.9 (major) · used by a, b, c and 2 more"),
        edit(
            "1.7.36", "2.0.9",
            "pom.xml" to pom("root", "<packaging>pom</packaging>" + deps(dep("org.slf4j:slf4j-api:2.0.9"))),
            *listOf("a", "b", "c", "d", "e").map { "$it/pom.xml" to pom(it, parent = "shop:root:1.0") }.toTypedArray(),
        ),
    )

    // BOMs and parents from outside the project

    private val springApp = arrayOf(
        "pom.xml" to pom(
            "root",
            props("boot.version" to "4.0.9") +
                managed(bom("org.mockito:mockito-bom:5.0"), bom("org.springframework.boot:spring-boot-dependencies:\${boot.version}"), dep("shop:core:1.0")) +
                "<build><pluginManagement><plugins><plugin>" +
                "<groupId>org.springframework.boot</groupId><artifactId>spring-boot-maven-plugin</artifactId><version>\${boot.version}</version>" +
                "</plugin></plugins></pluginManagement></build>",
        ),
        "core/pom.xml" to pom("core", deps(dep("org.springframework.boot:spring-boot-starter")), parent = "shop:root:1.0"),
        "web/pom.xml" to pom("web", deps(dep("shop:core"), dep("org.springframework:spring-test", "scope=test")), parent = "shop:root:1.0"),
        "json/pom.xml" to pom("json", deps(dep("com.fasterxml.jackson.core:jackson-databind")), parent = "shop:root:1.0"),
        "api/pom.xml" to pom("api", deps(dep("org.springframework:spring-test", "scope=test")), parent = "shop:root:1.0"),
        "own/pom.xml" to pom("own", deps(dep("org.springframework:spring-core:6.0.0"), dep("org.mockito:mockito-core", "scope=test")), parent = "shop:root:1.0"),
        "app/pom.xml" to pom("app", deps(dep("shop:core")), parent = "shop:root:1.0"),
    )

    /** alibaba/nacos #16065, made small. Without the BOM's file only libraries of its own group are sure to be its. */
    @Test
    fun anOutsideBomWhoseFileIsNotHere() = assertEquals(
        listOf(
            "pom.xml: BOM org.springframework.boot:spring-boot-dependencies 4.0.6 → 4.0.9 (patch) · sets versions in at least 1 module: core" +
                " · 2 more modules get them through that one · 1 only in tests · also the build plugin org.springframework.boot:spring-boot-maven-plugin",
        ),
        edit("4.0.6", "4.0.9", *springApp),
    )

    /** With it, also the libraries of other groups, through its parent and the BOMs it imports itself. */
    @Test
    fun anOutsideBomWhoseFileIsHere() {
        downloaded(
            "org.springframework.boot", "spring-boot-dependencies", "4.0.9",
            pom(
                "spring-boot-dependencies", props("jackson.version" to "2.20.2") + managed(dep("org.springframework.boot:spring-boot-starter:4.0.9"), bom("com.fasterxml.jackson:jackson-bom:\${jackson.version}")),
                parent = "org.springframework.boot:boot-parent:4.0.9",
            ),
        )
        downloaded("org.springframework.boot", "boot-parent", "4.0.9", pom("boot-parent", managed(dep("org.springframework:spring-test:7.0.1")), group = "org.springframework.boot", version = "4.0.9"))
        downloaded("com.fasterxml.jackson", "jackson-bom", "2.20.2", pom("jackson-bom", managed(dep("com.fasterxml.jackson.core:jackson-databind:2.20.2")), group = "com.fasterxml.jackson", version = "2.20.2"))
        assertEquals(
            listOf(
                "pom.xml: BOM org.springframework.boot:spring-boot-dependencies 4.0.6 → 4.0.9 (patch) · sets versions in 2 modules: core, json" +
                    " · 2 more modules get them through those · 1 only in tests · also the build plugin org.springframework.boot:spring-boot-maven-plugin",
            ),
            edit("4.0.6", "4.0.9", *springApp),
        )
    }

    /** The new version isn't downloaded, the old one is: it says what the BOM is for just as well. */
    @Test
    fun anOutsideBomWhoseOldFileIsHere() {
        downloaded("com.acme", "platform", "1.0", pom("platform", managed(dep("io.netty:netty-all:4.1")), group = "com.acme"))
        assertEquals(
            listOf("pom.xml: BOM com.acme:platform 1.0 → 2.0 (major) · sets versions in 1 module: shop"),
            edit(
                "<version>1.0</version><type>", "<version>2.0</version><type>",
                "pom.xml" to pom("shop", managed(bom("com.acme:platform:2.0"), dep("x:y:1.0"), bom("com.other:platform:7")) + deps(dep("io.netty:netty-all"))),
            ),
        )
    }

    /** Two BOMs that both set a library: the first one wins. The module's pom comes before the parent's by name. */
    private val twoBoms = arrayOf(
        "api/pom.xml" to pom("api", deps(dep("io.micrometer:micrometer-core")), parent = "shop:root:1.0"),
        "pom.xml" to pom("root", props("boot.version" to "4.0.9") + managed(bom("org.springframework.boot:spring-boot-dependencies:\${boot.version}"), bom("io.micrometer:micrometer-bom:1.15.11"))),
    )

    private fun micrometerBom(group: String, artifact: String, version: String, sets: String) =
        downloaded(group, artifact, version, pom(artifact, managed(dep("io.micrometer:micrometer-core:$sets")), group = group, version = version))

    /**
     * alibaba/nacos #16065 after its import in the IDE: only the branch's BOM is downloaded. The old side must not take the
     * second BOM's version for the first one's.
     */
    @Test
    fun onlyTheNewFileOfAnOutsideBomIsHere() {
        micrometerBom("io.micrometer", "micrometer-bom", "1.15.11", "1.15.11")
        micrometerBom("org.springframework.boot", "spring-boot-dependencies", "4.0.9", "1.16.8")
        assertEquals(
            listOf("pom.xml: BOM org.springframework.boot:spring-boot-dependencies 4.0.6 → 4.0.9 (patch) · sets versions in 1 module: api"),
            edit("4.0.6", "4.0.9", *twoBoms),
        )
    }

    /** The new BOM sets a library the old one didn't: the hint still shows the BOM's versions, not the library's. */
    @Test
    fun anOutsideBomThatNowSetsOneMoreLibrary() {
        micrometerBom("io.micrometer", "micrometer-bom", "1.15.11", "1.15.11")
        downloaded("org.springframework.boot", "spring-boot-dependencies", "4.0.6", pom("spring-boot-dependencies", managed(dep("a.b:c:1")), group = "org.springframework.boot", version = "4.0.6"))
        micrometerBom("org.springframework.boot", "spring-boot-dependencies", "4.0.9", "1.16.8")
        assertEquals(
            listOf("pom.xml: BOM org.springframework.boot:spring-boot-dependencies 4.0.6 → 4.0.9 (patch) · sets versions in 1 module: api"),
            edit("4.0.6", "4.0.9", *twoBoms),
        )
    }

    /** The only BOM there is must be where a version comes from that nothing else sets. */
    @Test
    fun theOnlyOutsideBomSetsWhatNothingElseDoes() = assertEquals(
        listOf("pom.xml: BOM com.acme:platform 1.0 → 2.0 (major) · sets versions in 1 module: shop"),
        edit("<version>1.0</version><type>", "<version>2.0</version><type>", "pom.xml" to pom("shop", managed(bom("com.acme:platform:2.0")) + deps(dep("io.netty:netty-all")))),
    )

    @Test
    fun aParentFromOutsideTheProject() = assertEquals(
        listOf("pom.xml: Parent org.springframework.boot:spring-boot-starter-parent 3.5.7 → 4.0.9 (major) · sets versions in 1 module: shop"),
        edit("3.5.7", "4.0.9", "pom.xml" to pom("shop", deps(dep("org.springframework.boot:spring-boot-starter-web")), parent = "org.springframework.boot:spring-boot-starter-parent:4.0.9")),
    )

    /** Spring Boot's documented way to change one library: its property, set again in the project. */
    @Test
    fun aPropertyOfAnOutsideParentSetInTheProject() {
        downloaded(
            "org.springframework.boot", "spring-boot-starter-parent", "3.5.7",
            pom("spring-boot-starter-parent", props("jackson.version" to "2.19.0") + managed(dep("com.fasterxml.jackson.core:jackson-databind:\${jackson.version}")), group = "org.springframework.boot", version = "3.5.7"),
        )
        assertEquals(
            listOf("pom.xml: com.fasterxml.jackson.core:jackson-databind 2.19.1 → 2.20.2 (minor) · used by shop"),
            edit("2.19.1", "2.20.2", *parentWithProperty),
        )
    }

    /** The usual security fix: the library comes with a starter, so no module names it. */
    @Test
    fun aPropertyOfAnOutsideParentForLibrariesNobodyNames() {
        downloaded(
            "org.springframework.boot", "spring-boot-starter-parent", "3.5.7",
            pom(
                "spring-boot-starter-parent",
                props("jackson.version" to "2.19.0") + managed(dep("org.apache.tomcat.embed:tomcat-embed-core:\${jackson.version}"), dep("org.apache.tomcat.embed:tomcat-embed-el:\${jackson.version}"), dep("a.b:c:1")),
                group = "org.springframework.boot", version = "3.5.7",
            ),
        )
        assertEquals(
            listOf(
                "pom.xml: jackson.version 2.19.1 → 2.20.2 (minor), for org.apache.tomcat.embed:tomcat-embed-core, org.apache.tomcat.embed:tomcat-embed-el" +
                    " · no module names it: it counts where another library brings it in",
            ),
            edit("2.19.1", "2.20.2", *parentWithProperty),
        )
    }

    /** The parent itself imports a BOM with the property, as Spring Boot does for Jackson. */
    @Test
    fun aPropertyThatChoosesABomOfAnOutsideParent() {
        downloaded(
            "org.springframework.boot", "spring-boot-starter-parent", "3.5.7",
            pom("spring-boot-starter-parent", props("jackson.version" to "2.19.0") + managed(bom("com.fasterxml.jackson:jackson-bom:\${jackson.version}")), group = "org.springframework.boot", version = "3.5.7"),
        )
        downloaded("com.fasterxml.jackson", "jackson-bom", "2.20.2", pom("jackson-bom", managed(dep("com.fasterxml.jackson.core:jackson-databind:2.20.2")), group = "com.fasterxml.jackson", version = "2.20.2"))
        assertEquals(
            listOf("pom.xml: BOM com.fasterxml.jackson:jackson-bom 2.19.1 → 2.20.2 (minor) · sets versions in 1 module: shop"),
            edit("2.19.1", "2.20.2", *parentWithProperty),
        )
    }

    /** Without the parent's file nobody can say what the property is for, but the change is still worth a look. */
    @Test
    fun aPropertyForAnOutsideParentWhoseFileIsNotHere() = assertEquals(
        listOf("pom.xml: jackson.version 2.19.1 → 2.20.2 (minor) · no pom of this project uses it by name: it may be for the parent org.springframework.boot:spring-boot-starter-parent"),
        edit("2.19.1", "2.20.2", *parentWithProperty),
    )

    private val parentWithProperty = arrayOf(
        "pom.xml" to pom("shop", props("jackson.version" to "2.20.2") + deps(dep("com.fasterxml.jackson.core:jackson-databind")), parent = "org.springframework.boot:spring-boot-starter-parent:3.5.7"),
    )

    @Test
    fun aBuildPlugin() = assertEquals(
        listOf("pom.xml: Build plugin org.apache.maven.plugins:maven-surefire-plugin 3.1.0 → 3.5.0 (minor) · runs in the build, not in the application"),
        edit("3.1.0", "3.5.0", "pom.xml" to pom("shop", "<build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId><version>3.5.0</version></plugin></plugins></build>")),
    )

    /** Not a guess when a pom uses it for something else, here a download in the build. */
    @Test
    fun aPropertyUsedElsewhereIsNotForTheParent() = assertEquals(
        emptyList<String>(),
        edit(
            "20.1.0", "22.2.0",
            "pom.xml" to pom("shop", props("node.version" to "22.2.0") + "<build><url>https://nodejs.org/v\${node.version}</url></build>", parent = "org.springframework.boot:spring-boot-starter-parent:3.5.7"),
        ),
    )

    // A version that changes without its number being edited

    /** The number is dropped, so the managed version counts: the library still changes. */
    @Test
    fun aVersionLeftToTheParent() {
        val root = pom("root", managed(dep("a.b:lib:2.0")))
        val before = pom("core", deps(dep("a.b:lib:1.0")), parent = "shop:root:1.0")
        assertEquals(
            listOf("core/pom.xml: a.b:lib 1.0 → 2.0 (major) · used by core"),
            hints(mapOf("pom.xml" to root, "core/pom.xml" to before), mapOf("pom.xml" to root, "core/pom.xml" to before.replace("<version>1.0</version></dependency>", "</dependency>"))),
        )
    }

    /** A module drops its own value of a property: its version changes, and the text that did it is only on the base. */
    @Test
    fun aPropertyNoLongerSetInAModule() {
        val root = pom("root", props("guava.version" to "33.0") + managed(dep("com.google.guava:guava:\${guava.version}")))
        val after = pom("old", props("x" to "y") + deps(dep("com.google.guava:guava")), parent = "shop:root:1.0")
        val before = after.replace("<x>y</x>", "<x>y</x>\n<guava.version>20.0</guava.version>")
        val hint = DependencyHints.find(
            mapOf("pom.xml" to root, "old/pom.xml" to before), mapOf("pom.xml" to root, "old/pom.xml" to after), mapOf("old/pom.xml" to "old/pom.xml"), LocalMavenRepository(null),
        ).single()
        assertEquals("com.google.guava:guava 20.0 → 33.0 (major) · used by old", hint.text)
        assertEquals(null, hint.line)
        assertTrue("guava.version" in before.lines()[hint.baseLine!!])
    }

    /** The same with a managed version of the module's own. */
    @Test
    fun aManagedVersionNoLongerSetInAModule() {
        val root = pom("root", managed(dep("a.b:lib:2.0")))
        val after = pom("old", deps(dep("a.b:lib")), parent = "shop:root:1.0")
        val before = after.replace("</project>", managed(dep("a.b:lib:1.0")) + "</project>")
        val hint = DependencyHints.find(
            mapOf("pom.xml" to root, "old/pom.xml" to before), mapOf("pom.xml" to root, "old/pom.xml" to after), mapOf("old/pom.xml" to "old/pom.xml"), LocalMavenRepository(null),
        ).single()
        assertEquals("a.b:lib 1.0 → 2.0 (major) · used by old", hint.text)
        assertEquals(null, hint.line)
    }

    @Test
    fun aNumberMovedIntoAPropertyIsNoChange() {
        val before = pom("shop", props("x" to "y") + deps(dep("a.b:lib:1.0")))
        val after = pom("shop", props("lib.version" to "1.0") + deps(dep("a.b:lib:\${lib.version}")))
        assertEquals(emptyList<String>(), hints(mapOf("pom.xml" to before), mapOf("pom.xml" to after)))
        assertEquals(
            listOf("pom.xml: a.b:lib 1.0 → 1.1 (minor) · used by shop"),
            hints(mapOf("pom.xml" to before), mapOf("pom.xml" to after.replace("<lib.version>1.0", "<lib.version>1.1"))),
        )
    }

    @Test
    fun aMovedPomIsComparedWithWhereItWas() {
        val after = pom("shop", deps(dep("a.b:lib:1.1")))
        assertEquals(
            listOf("new/pom.xml: a.b:lib 1.0 → 1.1 (minor) · used by shop"),
            hints(mapOf("old/pom.xml" to after.replace("1.1", "1.0.0").replace("1.0.0", "1.0")), mapOf("new/pom.xml" to after), renamed = mapOf("new/pom.xml" to "old/pom.xml")),
        )
    }

    // No hint

    /** ctripcorp/apollo #287: every pom changes, but only the project's own version. */
    @Test
    fun theProjectsOwnVersionIsNoDependency() = assertEquals(
        emptyList<String>(),
        edit(
            "0.0.2", "0.0.3-SNAPSHOT",
            "pom.xml" to pom("root", props("own.version" to "0.0.3-SNAPSHOT") + managed(dep("shop:core:0.0.3-SNAPSHOT"), dep("shop:web:\${own.version}")), version = "0.0.3-SNAPSHOT"),
            "core/pom.xml" to pom("core", parent = "shop:root:0.0.3-SNAPSHOT"),
            "web/pom.xml" to pom("web", deps(dep("shop:core:\${project.version}")), parent = "shop:root:0.0.3-SNAPSHOT"),
        ),
    )

    @Test
    fun aDependencyAddedOrRemovedIsNoVersionChange() {
        val one = pom("shop", deps(dep("a.b:lib:1.0")))
        val two = pom("shop", props("c.version" to "3") + deps(dep("a.b:lib:1.0"), dep("a.b:other:\${c.version}")))
        assertEquals(emptyList<String>(), hints(mapOf("pom.xml" to one), mapOf("pom.xml" to two)))
        assertEquals(emptyList<String>(), hints(mapOf("pom.xml" to two), mapOf("pom.xml" to one)))
        assertEquals(emptyList<String>(), hints(emptyMap(), mapOf("pom.xml" to two)))
    }

    /** apache/dolphinscheduler's BOM lists a library twice, with two versions: that is no change from one to the other. */
    @Test
    fun aLibraryListedTwiceIsNoChange() = assertEquals(
        listOf("pom.xml: a.b:lib 1.0.5 → 1.1 (minor) · used by shop"),
        edit(
            "1.0.5", "1.1",
            "pom.xml" to pom("shop", managed(dep("x.y:twice:2.11.0"), dep("a.b:lib:1.1"), dep("x.y:twice:2.5.1")) + deps(dep("a.b:lib"), dep("x.y:twice"))),
        ),
    )

    /** The last one counts, so a change to the first one changes nothing. */
    @Test
    fun ofALibraryListedTwiceTheLastCounts() {
        val twice = arrayOf("pom.xml" to pom("shop", managed(dep("x.y:twice:2.11.0"), dep("x.y:twice:2.5.1")) + deps(dep("x.y:twice"))))
        assertEquals(emptyList<String>(), edit("2.10.0", "2.11.0", *twice))
        assertEquals(listOf("pom.xml: x.y:twice 2.5.0 → 2.5.1 (patch) · used by shop"), edit("2.5.0", "2.5.1", *twice))
    }

    @Test
    fun aPropertyNoVersionUsesGivesNoHint() = assertEquals(
        emptyList<String>(),
        edit("17", "21", "pom.xml" to pom("shop", props("java.version" to "21") + deps(dep("a.b:lib:1.0")), parent = "org.springframework.boot:spring-boot-starter-parent:3.5.7")),
    )

    @Test
    fun aPomThatCantBeReadIsLeftOut() {
        val good = pom("shop", deps(dep("a.b:lib:1.1")))
        assertEquals(
            listOf("pom.xml: a.b:lib 1.0.5 → 1.1 (minor) · used by shop"),
            hints(mapOf("pom.xml" to good.replace("1.1", "1.0.5"), "x/pom.xml" to "<project>"), mapOf("pom.xml" to good, "x/pom.xml" to "<project><dependencies>")),
        )
    }

    /** A parent or a property that leads back to itself must not hang the review. */
    @Test
    fun circlesEnd() = assertEquals(
        listOf("a/pom.xml: a.b:lib 1.0.5 → 1.1 (minor) · used by a, b"),
        edit(
            "1.0.5", "1.1",
            "a/pom.xml" to pom("a", props("p" to "\${q}", "q" to "\${p}") + managed(bom("shop:b:1.0")) + deps(dep("a.b:lib:1.1"), dep("a.b:odd:\${p}")), parent = "shop:b:1.0"),
            "b/pom.xml" to pom("b", managed(bom("shop:a:1.0")), parent = "shop:a:1.0"),
        ),
    )
}
