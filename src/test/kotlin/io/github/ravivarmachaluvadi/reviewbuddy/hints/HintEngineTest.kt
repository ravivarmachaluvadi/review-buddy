package io.github.ravivarmachaluvadi.reviewbuddy.hints

import com.intellij.openapi.components.service
import com.intellij.openapi.util.io.FileUtil
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMapBuilder
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiff
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiffService
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The engine on a real git repository built with the `git` command: it must read what the rules need from git in one
 * process, and report every rule's findings in one list, in a fixed order. Runs off the UI thread, as the tool window
 * does (git4idea refuses to run git on it).
 */
class HintEngineTest : HintTestCase() {

    override fun runInDispatchThread() = false

    private val repos = mutableListOf<File>()

    override fun tearDown() {
        try {
            repos.forEach { FileUtil.delete(it) }
        } finally {
            super.tearDown()
        }
    }

    fun testFindsEveryKindOfHintOnABranchWithOneGitRead() {
        val repo = newRepo()
        write(repo, "src/main/java/shop/OrderService.java", ORDER_SERVICE)
        write(repo, "src/main/java/shop/OrderRepository.java", REPOSITORY)
        write(repo, "src/main/resources/application.yml", "server:\n  port: 8080\nlegacy:\n  coupons: true\n")
        write(repo, "src/main/resources/db/migration/V1__create_orders.sql", "CREATE TABLE orders (id BIGINT);\n")
        write(repo, "src/test/java/shop/OrderServiceTest.java", TEST)
        write(repo, "README.md", "# Shop\n")
        commitAll(repo, "base")

        git(repo, "checkout", "-q", "-b", "feature/discount")
        write(
            repo, "src/main/java/shop/OrderService.java",
            ORDER_SERVICE
                .replace("public Order placeOrder(Order order) {", "public Order placeOrder(Order order, String code) {")
                .replace("        return repository.save(order);\n", "        try {\n            order.apply(code);\n        } catch (IllegalArgumentException e) {\n        }\n        return repository.save(order);\n")
                .replace("    public void cancel(Order order) {\n    }\n", ""),
        )
        write(repo, "src/main/java/shop/OrderRepository.java", REPOSITORY.replace("}\n", "    List<Order> findByCode(String code);\n}\n"))
        write(repo, "src/main/resources/application.yml", "server:\n  port: 8080\ndiscount:\n  max-percent: 20\n")
        write(repo, "src/main/resources/db/migration/V2__add_discount.sql", "ALTER TABLE orders ADD discount INT;\n")
        write(repo, "src/test/java/shop/OrderServiceTest.java", TEST.replace("assert true;", "try { assert true; } catch (AssertionError e) { }"))
        write(repo, "README.md", "# Shop\n\nNow with discounts.\n")
        commitAll(repo, "discount")

        val diffService = project.service<BranchDiffService>()
        val diff = diffService.compare(repo.toPath()) as BranchDiff
        val map = ChangeMapBuilder.build(project, repo.toPath(), diff)

        val before = diffService.gitProcessCount
        val hints = HintEngine(project).build(repo.toPath(), map)
        assertEquals("git processes started to read the texts", 1, diffService.gitProcessCount - before)

        // Ordered by rule, then file, then line. The test file's empty catch is not reported: tests are never checked.
        assertEquals(
            listOf(
                "PUBLIC_SIGNATURE src/main/java/shop/OrderService.java:7 OrderService.placeOrder(Order, String): parameters changed, was placeOrder(Order) · callers not counted (not found in the open project)",
                "PUBLIC_METHOD_DELETED src/main/java/shop/OrderService.java: OrderService.cancel(Order) deleted",
                "REPOSITORY_QUERY src/main/java/shop/OrderRepository.java:6 OrderRepository.findByCode(String) added: query made from the method name",
                "MIGRATION src/main/resources/db/migration/V2__add_discount.sql: V2__add_discount.sql added: runs once on every database at the next deploy. It changes orders",
                "EMPTY_CATCH src/main/java/shop/OrderService.java:10 OrderService.placeOrder(Order, String): empty catch (IllegalArgumentException e) swallows the error",
                "CONFIG_KEY src/main/resources/application.yml:4 application.yml: new key discount.max-percent",
                "CONFIG_KEY_REMOVED src/main/resources/application.yml: application.yml: key legacy.coupons removed",
            ),
            hints.map { listOfNotNull("${it.kind} ${it.path}" + (it.line?.let { line -> ":${line + 1}" } ?: ":"), it.text).joinToString(" ") },
        )
    }

    /**
     * A changed version (phase 6c-1): who uses it is read from the poms the branch didn't change, as they were committed
     * (not as they are on disk). That costs two git processes on top of the rules' one, and only when a pom changed.
     */
    fun testAChangedVersionNamesTheModulesThatGetIt() {
        val repo = newRepo()
        val root = "<project><groupId>shop</groupId><artifactId>root</artifactId><version>1</version><dependencyManagement><dependencies>\n" +
            "<dependency><groupId>a.b</groupId><artifactId>lib</artifactId><version>1.0</version></dependency>\n</dependencies></dependencyManagement></project>\n"
        fun module(name: String) = "<project><parent><groupId>shop</groupId><artifactId>root</artifactId><version>1</version></parent>" +
            "<artifactId>$name</artifactId><dependencies><dependency><groupId>a.b</groupId><artifactId>lib</artifactId></dependency></dependencies></project>\n"
        write(repo, "pom.xml", root)
        write(repo, "orders/pom.xml", module("orders"))
        write(repo, "src/test/resources/sample/pom.xml", module("sample"))
        commitAll(repo, "base")
        git(repo, "checkout", "-q", "-b", "feature/upgrade")
        write(repo, "pom.xml", root.replace("1.0", "1.1"))
        write(repo, "src/test/resources/sample/pom.xml", module("sample").replace("</artifactId></dependency>", "</artifactId><version>9</version></dependency>"))
        commitAll(repo, "upgrade")
        write(repo, "orders/pom.xml", "not committed")

        val diffService = project.service<BranchDiffService>()
        val map = ChangeMapBuilder.build(project, repo.toPath(), diffService.compare(repo.toPath()) as BranchDiff)
        val before = diffService.gitProcessCount
        val hints = HintEngine(project).build(repo.toPath(), map)
        assertEquals(listOf("pom.xml:2 a.b:lib 1.0 → 1.1 (minor) · used by orders"), hints.map { "${it.path}:${it.line?.plus(1)} ${it.text}" })
        assertEquals("git processes started: the rules' texts, the list of poms, the poms", 3, diffService.gitProcessCount - before)
    }

    /** Phase 6c-2: Gradle's files come from git as well, the unchanged ones for who uses the version. */
    fun testAChangedGradleVersionNamesTheModulesThatUseIt() {
        val repo = newRepo()
        write(repo, "settings.gradle", "include 'orders', 'tests:it'\n")
        write(repo, "gradle/libs.versions.toml", "[versions]\nlib = \"1.0\"\n[libraries]\nlib = { module = \"a.b:lib\", version.ref = \"lib\" }\n")
        write(repo, "orders/build.gradle", "dependencies { implementation libs.lib }\n")
        write(repo, "tests/it/build.gradle", "dependencies { implementation libs.lib }\n")
        write(repo, "pom.xml", "<project><groupId>shop</groupId><artifactId>root</artifactId><version>1</version></project>\n")
        commitAll(repo, "base")
        git(repo, "checkout", "-q", "-b", "feature/gradle")
        write(repo, "gradle/libs.versions.toml", File(repo, "gradle/libs.versions.toml").readText().replace("1.0", "1.1"))
        commitAll(repo, "version")
        val diffService = project.service<BranchDiffService>()
        val map = ChangeMapBuilder.build(project, repo.toPath(), diffService.compare(repo.toPath()) as BranchDiff)
        val before = diffService.gitProcessCount
        assertEquals(listOf("gradle/libs.versions.toml:2 a.b:lib 1.0 → 1.1 (minor) · used by orders"), HintEngine(project).build(repo.toPath(), map).map { "${it.path}:${it.line?.plus(1)} ${it.text}" })
        assertEquals("git processes started: the list of build files, the files (no rule reads a catalog)", 2, diffService.gitProcessCount - before)
    }

    /** A module the branch adds had no versions before, so they are no change. The poms that were there still count. */
    fun testANewModuleHasNoChangedVersion() {
        val repo = newRepo()
        fun pom(name: String, version: String) = "<project><groupId>shop</groupId><artifactId>$name</artifactId><version>1</version><dependencies>" +
            "<dependency><groupId>a.b</groupId><artifactId>$name-lib</artifactId><version>$version</version></dependency></dependencies></project>\n"
        write(repo, "pom.xml", pom("root", "1.0"))
        write(repo, "gone/pom.xml", pom("gone", "1.0"))
        commitAll(repo, "base")
        git(repo, "checkout", "-q", "-b", "feature/module")
        write(repo, "pom.xml", pom("root", "2.0"))
        write(repo, "fresh/pom.xml", pom("fresh", "1.0") + "<!-- something of its own, so that it isn't taken for a renamed file: ${"x".repeat(900)} -->\n")
        File(repo, "gone/pom.xml").delete()
        commitAll(repo, "module")
        val diffService = project.service<BranchDiffService>()
        val map = ChangeMapBuilder.build(project, repo.toPath(), diffService.compare(repo.toPath()) as BranchDiff)
        assertEquals(listOf("pom.xml a.b:root-lib 1.0 → 2.0 (major) · used by root"), HintEngine(project).build(repo.toPath(), map).map { "${it.path} ${it.text}" })
    }

    /** An empty branch reads nothing and finds nothing (never a false "no risks" built from files it didn't read). */
    /**
     * Phase 8h: a class begins to read keys that files the branch didn't touch set already. A file for one profile and another module's file don't
     * count, and a module without a file of its own takes the others'.
     */
    fun testAKeyTheConfigurationHadIsNotNew() {
        fun reads(name: String, vararg keys: String) = "package shop;\nimport org.springframework.beans.factory.annotation.Value;\npublic class $name {\n" +
            keys.withIndex().joinToString("") { (i, key) -> "    @Value(\"\${$key}\") String v$i;\n" } + "}\n"
        val repo = newRepo()
        write(repo, "web/src/main/resources/application.yml", "order:\n  maxPercent: 20\n  max-items: 9\nhosts:\n  - a\nshop:\n  name: x\n")
        write(repo, "web/src/main/resources/bootstrap.properties", "vault.url=http://vault\n")
        write(repo, "web/src/main/resources/application-dev.yml", "order:\n  secret: x\n")
        write(repo, "web/src/test/resources/application.yml", "only:\n  tests: 1\n")
        write(repo, "stock/src/main/resources/application.yml", "stock:\n  url: http://stock\n")
        write(repo, "web/src/main/java/shop/Web.java", reads("Web"))
        write(repo, "common/src/main/java/shop/Common.java", reads("Common"))
        commitAll(repo, "base")
        git(repo, "checkout", "-q", "-b", "feature/values")
        write(repo, "web/src/main/java/shop/Web.java", reads("Web", "order.max-percent", "order.maxPercent", "order.maxItems", "hosts[0]", "vault.url", "shop", "order.secret", "only.tests", "stock.url", "late"))
        write(repo, "common/src/main/java/shop/Common.java", reads("Common", "stock.url", "vault.url", "order.secret", "only.tests"))
        write(repo, "web/src/main/resources/application.yml", "order:\n  maxPercent: 20\n  max-items: 9\nhosts:\n  - a\nshop:\n  name: x\nlate: 1\n")
        commitAll(repo, "values")

        val diffService = project.service<BranchDiffService>()
        val map = ChangeMapBuilder.build(project, repo.toPath(), diffService.compare(repo.toPath()) as BranchDiff)
        val before = diffService.gitProcessCount
        val hints = HintEngine(project).build(repo.toPath(), map)
        assertEquals("git processes started: the rules' texts, the list of files, the base's configuration", 3, diffService.gitProcessCount - before)
        assertEquals(
            listOf(
                "Common.v2 reads new key order.secret", "Common.v3 reads new key only.tests", "Web.v2 reads new key order.maxItems", "Web.v5 reads new key shop", "Web.v6 reads new key order.secret",
                "Web.v7 reads new key only.tests", "Web.v8 reads new key stock.url", "Web.v9 reads new key late", "application.yml: new key late",
            ),
            hints.filter { it.kind == HintKind.CONFIG_KEY }.map { it.text.substringBefore(" (") },
        )
    }

    fun testNoChangesReadsNothing() {
        val repo = newRepo()
        write(repo, "README.md", "# Shop\n")
        commitAll(repo, "base")
        git(repo, "checkout", "-q", "-b", "feature/nothing")

        val diffService = project.service<BranchDiffService>()
        val map = ChangeMapBuilder.build(project, repo.toPath(), diffService.compare(repo.toPath()) as BranchDiff)
        val before = diffService.gitProcessCount
        assertEquals(emptyList<Hint>(), HintEngine(project).build(repo.toPath(), map))
        assertEquals(0, diffService.gitProcessCount - before)
    }

    private fun newRepo(): File {
        val dir = FileUtil.createTempDirectory("review-buddy-hints", null, false)
        repos += dir
        git(dir, "init", "-q", "-b", "master")
        git(dir, "config", "user.name", "Review Buddy Test")
        git(dir, "config", "user.email", "test@example.invalid")
        git(dir, "config", "core.autocrlf", "false")
        git(dir, "config", "commit.gpgsign", "false")
        return dir
    }

    private fun write(repo: File, path: String, text: String) {
        val file = File(repo, path)
        file.parentFile.mkdirs()
        file.writeText(text)
    }

    private fun commitAll(repo: File, message: String) {
        git(repo, "add", "-A")
        git(repo, "commit", "-q", "-m", message)
    }

    private fun git(repo: File, vararg args: String): String {
        val process = ProcessBuilder(listOf("git") + args).directory(repo).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        assertTrue("git ${args.joinToString(" ")} timed out", process.waitFor(30, TimeUnit.SECONDS))
        assertEquals("git ${args.joinToString(" ")} failed: $output", 0, process.exitValue())
        return output
    }

    private companion object {
        val ORDER_SERVICE = """
            |package shop;
            |
            |public class OrderService {
            |    private final OrderRepository repository;
            |    public OrderService(OrderRepository repository) { this.repository = repository; }
            |
            |    public Order placeOrder(Order order) {
            |        return repository.save(order);
            |    }
            |    public void cancel(Order order) {
            |    }
            |}
            |""".trimMargin()

        val REPOSITORY = """
            |package shop;
            |
            |import java.util.List;
            |import org.springframework.data.jpa.repository.JpaRepository;
            |public interface OrderRepository extends JpaRepository<Order, Long> {
            |}
            |""".trimMargin()

        val TEST = """
            |package shop;
            |
            |class OrderServiceTest {
            |    void places() {
            |        assert true;
            |    }
            |}
            |""".trimMargin()
    }
}
