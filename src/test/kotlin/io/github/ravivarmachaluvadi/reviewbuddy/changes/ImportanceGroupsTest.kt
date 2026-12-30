package io.github.ravivarmachaluvadi.reviewbuddy.changes

import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroup.API_CONTRACT
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroup.CONFIG_AND_MIGRATIONS
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroup.CORE_LOGIC
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroup.DOCS_AND_OTHER
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroup.MECHANICAL
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroup.TESTS
import org.junit.Assert.assertEquals
import org.junit.Test

/** Each changed file lands in exactly one group, worked out from its path, its class annotations and the Mechanical label. */
class ImportanceGroupsTest {

    private fun group(path: String, annotations: Set<String> = emptySet(), mechanical: Boolean = false) =
        ImportanceGroups.classify(path, annotations, mechanical)

    @Test
    fun plainServiceCodeIsCoreLogic() {
        assertEquals(CORE_LOGIC, group("src/main/java/shop/OrderService.java", setOf("Service")))
        assertEquals(CORE_LOGIC, group("web/src/app/cart.ts"))
    }

    @Test
    fun mechanicalWinsOverEverythingElse() {
        assertEquals(MECHANICAL, group("src/main/java/shop/OrderService.java", mechanical = true))
        assertEquals(MECHANICAL, group("src/test/java/shop/OrderServiceTest.java", mechanical = true))
        assertEquals(MECHANICAL, group("src/main/java/shop/web/OrderController.java", setOf("RestController"), mechanical = true))
    }

    /** Review Buddy's own files (tour notes, the review guide) are notes for the reviewer, not the project's config. */
    @Test
    fun reviewBuddysOwnFilesAreDocs() {
        assertEquals(DOCS_AND_OTHER, group(".reviewbuddy/tours/feature/order-discount.json"))
        assertEquals(DOCS_AND_OTHER, group(".reviewbuddy/guide.md"))
        assertEquals("only at the repository's top", CONFIG_AND_MIGRATIONS, group("src/main/resources/.reviewbuddy/x.json"))
    }

    @Test
    fun testsAreFoundByFolderOrName() {
        assertEquals(TESTS, group("src/test/java/shop/OrderServiceTest.java"))
        assertEquals(TESTS, group("src/test/resources/application-test.yml"))
        assertEquals(TESTS, group("module-a/src/it/java/shop/OrderFlowIT.java"))
        assertEquals("a test name outside src/main still decides", TESTS, group("tools/GenerateTest.java"))
        assertEquals(TESTS, group("module-a/OrderServiceTests.kt"))
    }

    /** OpenTripPlanner, GoCD, Spring Boot and Iceberg keep helpers of tests in these (phase 8h): they were read as main code. */
    @Test
    fun aTeamsOwnTestFoldersAreTests() {
        for (folder in listOf("test-integration", "ext-test", "test-fixtures", "testFixtures", "integrationTest", "dockerTest", "intTest", "systemTests", "test_helpers", "test-providers", "integration", "tests")) {
            assertEquals(folder, TESTS, group("app/src/$folder/java/shop/Orders.java"))
        }
        for (folder in listOf("ext", "latest", "contest", "testimonials", "main/java/shop/test", "integrations")) {
            assertEquals(folder, CORE_LOGIC, group("app/src/$folder/java/shop/Orders.java"))
        }
        assertEquals("a frontend's own code", CORE_LOGIC, group("web/src/integration/stripe.ts"))
    }

    /**
     * Phase 4g-3: a frontend's test folders and file names (Jest, Vitest, Jasmine) are tests too. Seen on apache/
     * dolphinscheduler #18830: `dolphinscheduler-ui/tests/cluster-data.test.cjs` was grouped "Docs & other".
     */
    @Test
    fun frontendTestFoldersAndNamesAreTests() {
        assertEquals(TESTS, group("dolphinscheduler-ui/tests/cluster-data.test.cjs"))
        assertEquals(TESTS, group("dolphinscheduler-ui/tests/helpers.cjs"))
        assertEquals(TESTS, group("web/src/__tests__/cart.ts"))
        assertEquals(TESTS, group("web/src/app/cart.spec.ts"))
        assertEquals(TESTS, group("web/src/app/cart.test.tsx"))
        assertEquals(TESTS, group("tests/kafkatest/services/connect.py"))
        // JHipster keeps each Angular spec beside its component, under src/main: the name says test, so it is one
        assertEquals(TESTS, group("src/main/webapp/app/order/order.component.spec.ts"))
    }

    /** Phase 7m, gravitee-api-management #25185: under `src/main/java` a folder is a package, and one called `tests` ships with the app. */
    @Test
    fun aPackageCalledTestsIsMainCode() {
        assertEquals(CORE_LOGIC, group("sdk/src/main/java/io/gravitee/gateway/tests/sdk/Runner.java"))
        assertEquals(CORE_LOGIC, group("src/main/kotlin/lab/tests/BloodTests.kt"))
        assertEquals("the folder is above the sources", TESTS, group("tests/load/src/main/java/shop/Load.java"))
        assertEquals("no package", TESTS, group("src/main/webapp/tests/cart.js"))
        assertEquals(TESTS, group("src/test/java/shop/tests/OrderChecks.java"))
    }

    /** Only the exact folder names and the `.test.` / `.spec.` part count, not any word with "test" in it. */
    @Test
    fun wordsThatOnlyContainTestAreNotTests() {
        assertEquals(CORE_LOGIC, group("web/src/contest/entry.ts"))
        assertEquals(CORE_LOGIC, group("web/src/test-utils.ts"))
        assertEquals(CORE_LOGIC, group("web/src/latest.spectrum.ts"))
        assertEquals(CORE_LOGIC, group("web/src/testing/attest.ts"))
        assertEquals(DOCS_AND_OTHER, group("docs/testing.md"))
        assertEquals(DOCS_AND_OTHER, group("docs/tests.md"))
    }

    /**
     * Phase 4g-3: a class in `src/main` named like a test (`LoadTest.java`, a load generator shipped with the app) is main
     * code: the folder wins over the name. The flow engine uses the same rule when the build marks no test folders.
     */
    @Test
    fun aMainCodeClassNamedLikeATestStaysMainCode() {
        assertEquals(CORE_LOGIC, group("src/main/java/shop/LoadTest.java"))
        assertEquals(CORE_LOGIC, group("module-a/src/main/java/shop/OrderFlowIT.java"))
        assertEquals(CORE_LOGIC, group("src/main/java/shop/OrderServiceTests.java"))
        assertEquals(CORE_LOGIC, group("src/main/kotlin/shop/PriceTestCase.kt"))
        assertEquals(false, ImportanceGroups.isTestPath("billing/src/main/java/shop/LoadTest.java"))
        assertEquals(true, ImportanceGroups.isTestPath("billing/src/test/java/shop/LoadTest.java"))
    }

    @Test
    fun controllersClientsAndSchemasAreTheApiContract() {
        assertEquals(API_CONTRACT, group("src/main/java/shop/web/OrderController.java", setOf("RestController")))
        assertEquals(API_CONTRACT, group("src/main/java/shop/web/PageController.java", setOf("Controller")))
        assertEquals(API_CONTRACT, group("src/main/java/shop/client/PaymentClient.java", setOf("FeignClient")))
        assertEquals(API_CONTRACT, group("src/main/proto/order.proto"))
        assertEquals(API_CONTRACT, group("src/main/avro/OrderPlaced.avsc"))
        assertEquals(API_CONTRACT, group("src/main/resources/openapi.yaml"))
        assertEquals(API_CONTRACT, group("api/swagger.json"))
    }

    /** Seen on apache/dolphinscheduler #18919: the PR's SQL changes sat in 15 MyBatis mappers shown as config. */
    @Test
    fun myBatisMapperXmlHoldsQueriesSoItIsCoreLogic() {
        assertEquals(CORE_LOGIC, group("dolphinscheduler-dao/src/main/resources/org/apache/dolphinscheduler/dao/mapper/AccessTokenMapper.xml"))
        assertEquals(CORE_LOGIC, group("src/main/resources/mapper/orders.xml"))
        assertEquals(CORE_LOGIC, group("src/main/resources/mappers/orders.xml"))
        assertEquals(CONFIG_AND_MIGRATIONS, group("src/main/resources/logback-spring.xml"))
        assertEquals(TESTS, group("src/test/resources/mapper/OrderMapper.xml"))
    }

    @Test
    fun configBuildFilesAndMigrationsAreConfig() {
        assertEquals(CONFIG_AND_MIGRATIONS, group("src/main/resources/application.yml"))
        assertEquals(CONFIG_AND_MIGRATIONS, group("src/main/resources/application-prod.properties"))
        assertEquals(CONFIG_AND_MIGRATIONS, group("src/main/resources/db/migration/V2__add_discount.sql"))
        assertEquals(CONFIG_AND_MIGRATIONS, group("src/main/resources/db/changelog/changes.xml"))
        assertEquals(CONFIG_AND_MIGRATIONS, group("pom.xml"))
        assertEquals(CONFIG_AND_MIGRATIONS, group("build.gradle.kts"))
        assertEquals(CONFIG_AND_MIGRATIONS, group("Dockerfile"))
        assertEquals(CONFIG_AND_MIGRATIONS, group(".github/workflows/ci.yml"))
        assertEquals(CONFIG_AND_MIGRATIONS, group("src/main/java/shop/config/AppConfig.java", setOf("Configuration")))
        assertEquals(CONFIG_AND_MIGRATIONS, group("src/main/java/shop/config/DiscountProps.java", setOf("ConfigurationProperties")))
    }

    /**
     * Phase 6a: a Java package may be called `k8s`, `helm` or `deploy`. Seen on apache/shenyu #9237, whose core logic sits in
     * `org.apache.shenyu.k8s` and was shown as config. In JVM code those are package names; other files there are deployment.
     */
    @Test
    fun aPackageNamedLikeADeploymentFolderIsCode() {
        assertEquals(CORE_LOGIC, group("shenyu-kubernetes-controller/src/main/java/org/apache/shenyu/k8s/parser/HttpRouteParser.java"))
        assertEquals(CORE_LOGIC, group("src/main/kotlin/shop/deploy/Rollout.kt"))
        assertEquals(CORE_LOGIC, group("src/main/scala/shop/helm/Chart.scala"))
        assertEquals(CORE_LOGIC, group("deploy/src/main/java/shop/Installer.java"))
        assertEquals(API_CONTRACT, group("src/main/java/shop/k8s/PodController.java", setOf("RestController")))
        assertEquals(CONFIG_AND_MIGRATIONS, group("src/main/java/shop/k8s/K8sConfig.java", setOf("Configuration")))
        assertEquals(TESTS, group("src/test/java/shop/k8s/HttpRouteParserTest.java"))
    }

    /** What must not move with it: deployment files, scripts beside them, and Flyway's migrations written in Java. */
    @Test
    fun deploymentFilesAndJavaMigrationsStayConfig() {
        assertEquals(CONFIG_AND_MIGRATIONS, group("k8s/deployment.yaml"))
        assertEquals(CONFIG_AND_MIGRATIONS, group("helm/shop/templates/_helpers.tpl"))
        assertEquals(CONFIG_AND_MIGRATIONS, group("deploy/rollout.sh"))
        assertEquals(CONFIG_AND_MIGRATIONS, group("deploy/release.py"))
        assertEquals(CONFIG_AND_MIGRATIONS, group(".github/scripts/label.js"))
        assertEquals(CONFIG_AND_MIGRATIONS, group("src/main/java/db/migration/V3__Fill_discounts.java"))
        assertEquals(CONFIG_AND_MIGRATIONS, group("src/main/kotlin/db/migration/V4__Fill_codes.kt"))
    }

    @Test
    fun docsAndEverythingElseAreDocsAndOther() {
        assertEquals(DOCS_AND_OTHER, group("README.md"))
        assertEquals(DOCS_AND_OTHER, group("docs/read me.txt"))
        assertEquals(DOCS_AND_OTHER, group("docs/diagram.png"))
        assertEquals(DOCS_AND_OTHER, group("LICENSE"))
    }

    @Test
    fun groupsAreShownMostImportantFirst() {
        assertEquals(
            listOf("Core logic", "API contract", "Config & migrations", "Tests", "Docs & other", "Mechanical"),
            ImportanceGroup.entries.map { it.title },
        )
    }
}
