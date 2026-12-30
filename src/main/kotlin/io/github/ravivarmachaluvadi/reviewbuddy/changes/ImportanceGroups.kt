package io.github.ravivarmachaluvadi.reviewbuddy.changes

/** Where a changed file sits in the Overview. Declared in the order the Overview shows them: most important first. */
enum class ImportanceGroup(val title: String) {
    CORE_LOGIC("Core logic"),
    API_CONTRACT("API contract"),
    CONFIG_AND_MIGRATIONS("Config & migrations"),
    TESTS("Tests"),
    DOCS_AND_OTHER("Docs & other"),
    MECHANICAL("Mechanical"),
}

/**
 * Puts each changed file in one group, without AI: from its path, the annotations on its classes and the Mechanical
 * label. The first rule that matches wins, in this order: Mechanical, Review Buddy's own `.reviewbuddy/` files (Docs &
 * other), Tests, API schema files, Config, API classes, source code (Core logic), everything else (Docs & other).
 */
object ImportanceGroups {

    /**
     * The folder below `src` that a build keeps test code in: `test`, `it`, and a team's own such as `integrationTest`, `testFixtures`, `test-integration`,
     * `ext-test`, `dockerTest`. `integration` is one only beside `main`, as `src/integration/java`: a frontend can keep its code under that name.
     */
    private val testFolder = Regex("/src/(it|integration(?=/(java|kotlin|groovy|scala|resources)/)|([a-z0-9]+[-_])*tests?([-_A-Z][^/]*)?|[a-z0-9]+Tests?([-_A-Z][^/]*)?)/")

    /** A frontend's (or a script project's) test folder, at any depth: `tests/`, Jest's `__tests__/`. */
    private val testFolderNames = setOf("tests", "__tests__")

    /** Below these a folder is a package's name: `src/main/java/shop/tests/` ships with the app. */
    private val mainCode = Regex("/src/main/(java|kotlin|groovy|scala)/")

    /** A JVM test class's name. Under `src/main/` it isn't enough: the folder wins over the name. */
    private val jvmTestName = Regex(""".*(Test|Tests|IT|TestCase)\.(java|kt|groovy|scala)""")

    /** The part of a file name that says test in Jest, Vitest or Jasmine: `cart.test.ts`, `order.component.spec.ts`. */
    private val testNameParts = setOf("test", "spec")

    private val apiSchemaExtensions = setOf("proto", "avsc", "avdl", "graphql", "graphqls", "wsdl", "raml")
    private val apiSchemaNames = Regex("""(openapi|swagger)[^/]*\.(ya?ml|json)""", RegexOption.IGNORE_CASE)
    private val apiAnnotations = setOf("RestController", "Controller", "FeignClient", "HttpExchange", "Path", "WebService")

    private val configExtensions = setOf("yml", "yaml", "properties", "xml", "gradle", "toml", "sql", "conf", "cfg", "ini", "env", "json", "tf", "hcl")
    private val configFileNames = setOf("Dockerfile", "Jenkinsfile", "Makefile", "docker-compose.yml", "docker-compose.yaml", "mvnw", "gradlew")
    private val migrationFolders = listOf("db/migration/", "db/changelog/")

    /** Not for JVM code, where `k8s`, `helm` or `deploy` is a package's name (phase 6a: `org.apache.shenyu.k8s`). */
    private val deploymentFolders = listOf(".github/", ".gitlab/", "helm/", "k8s/", "deploy/")
    private val jvmExtensions = setOf("java", "kt", "groovy", "scala")
    private val configAnnotations = setOf("Configuration", "ConfigurationProperties", "AutoConfiguration", "EnableConfigurationProperties")

    private val sourceExtensions = setOf(
        "java", "kt", "kts", "groovy", "scala", "js", "jsx", "ts", "tsx", "mjs", "py", "go", "rs", "cs", "rb", "php",
        "swift", "c", "cc", "cpp", "h", "hpp", "vue", "svelte", "html", "css", "scss",
    )

    fun classify(path: String, classAnnotations: Set<String>, mechanical: Boolean): ImportanceGroup {
        val normalized = "/" + path.replace('\\', '/')
        val fileName = normalized.substringAfterLast('/')
        val extension = fileName.substringAfterLast('.', "").lowercase()
        return when {
            mechanical -> ImportanceGroup.MECHANICAL
            // Review Buddy's own files (tour notes, the review guide): notes for the reviewer, not the project's config
            normalized.startsWith("/.reviewbuddy/") -> ImportanceGroup.DOCS_AND_OTHER
            isTestPath(path) -> ImportanceGroup.TESTS
            extension in apiSchemaExtensions || apiSchemaNames.matches(fileName) -> ImportanceGroup.API_CONTRACT
            isMyBatisMapper(normalized, fileName, extension) -> ImportanceGroup.CORE_LOGIC
            isConfig(normalized, fileName, extension) || classAnnotations.any(configAnnotations::contains) -> ImportanceGroup.CONFIG_AND_MIGRATIONS
            classAnnotations.any(apiAnnotations::contains) -> ImportanceGroup.API_CONTRACT
            extension in sourceExtensions -> ImportanceGroup.CORE_LOGIC
            else -> ImportanceGroup.DOCS_AND_OTHER
        }
    }

    /**
     * Test code by its path. The Tests group and the flow engine ("tests are never entry points") use this same rule:
     * - under a test folder ([testFolder]): `src/test/`, `src/it/`, `src/integrationTest/`, `src/test-fixtures/`, or a `tests/` or
     *   `__tests__/` folder at any depth, but no package of that name under `src/main/java/` (phase 7m);
     * - named like a frontend test, anywhere: `*.test.*`, `*.spec.*` (JHipster keeps Angular specs under `src/main`);
     * - named like a JVM test (`*Test.java`, `*IT.java`, ...), except under `src/main/`: a class there named like a test
     *   (a load generator shipped with the app) is main code, because the folder wins over the name (phase 4g-3).
     */
    fun isTestPath(path: String): Boolean {
        val normalized = "/" + path.replace('\\', '/')
        val fileName = normalized.substringAfterLast('/')
        val folders = mainCode.find(normalized)?.let { normalized.substring(0, it.range.first) } ?: normalized.substringBeforeLast('/')
        return when {
            testFolder.containsMatchIn(normalized) -> true
            folders.split('/').any { it in testFolderNames } -> true
            isFrontendTestName(fileName) -> true
            normalized.contains("/src/main/") -> false
            else -> jvmTestName.matches(fileName)
        }
    }

    /** `cart.test.ts`, `cluster-data.test.cjs`, `order.component.spec.ts`: a dot part before the extension says so. */
    private fun isFrontendTestName(fileName: String): Boolean {
        val parts = fileName.split('.')
        return parts.size >= 3 && parts.subList(1, parts.size - 1).any { it in testNameParts }
    }

    /** A MyBatis mapper (`*Mapper.xml`, or XML in a `mapper/` or `mappers/` folder): it holds SQL queries, so it is code. */
    private fun isMyBatisMapper(normalized: String, fileName: String, extension: String): Boolean =
        extension == "xml" && (fileName.endsWith("Mapper.xml") || normalized.contains("/mapper/") || normalized.contains("/mappers/"))

    private fun isConfig(normalized: String, fileName: String, extension: String): Boolean =
        extension in configExtensions ||
            fileName in configFileNames ||
            fileName.endsWith(".gradle.kts") ||
            migrationFolders.any { normalized.contains("/$it") } ||
            extension !in jvmExtensions && deploymentFolders.any { normalized.contains("/$it") }
}
