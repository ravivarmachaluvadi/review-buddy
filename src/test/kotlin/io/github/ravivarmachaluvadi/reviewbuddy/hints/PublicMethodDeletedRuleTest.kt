package io.github.ravivarmachaluvadi.reviewbuddy.hints

/**
 * A public method, constructor or class the branch deleted (phase 4e-1). Seen twice before there was a rule for it:
 * apache/dolphinscheduler #18919 deleted `ParameterUtils.handleEscapes` from `dolphinscheduler-task-api`, and #18907
 * `SwitchTaskUtils.evaluate` from `dolphinscheduler-master`; task plugins built against those modules break.
 */
class PublicMethodDeletedRuleTest : HintTestCase() {

    private val utils = "dolphinscheduler-task-plugin/dolphinscheduler-task-api/src/main/java/shop/util/ParameterUtils.java"

    private val utilsBase = """
        package shop.util;
        public class ParameterUtils {
            public static String handleEscapes(String input) {
                return input.replace("%", "/%");
            }
            public static String trim(String input) {
                return input.trim();
            }
            private static String hidden(String input) {
                return input;
            }
        }
    """

    /** Each hint of the rule as "<1-based base line>: <text>": a deleted member only has a line on the base. */
    private fun run(vararg files: HintInput): List<String> =
        all(*files).filter { it.kind == HintKind.PUBLIC_METHOD_DELETED }.map { "${it.baseLine?.plus(1)}: ${it.text}" }

    fun testADeletedPublicMethodIsReportedWithItsModule() {
        val branch = utilsBase.edit("public static String handleEscapes(String input) {\n                return input.replace(\"%\", \"/%\");\n            }", "")
        assertEquals(
            listOf("3: ParameterUtils.handleEscapes(String) deleted · module dolphinscheduler-task-api"),
            run(changed(utils, utilsBase, branch)),
        )
    }

    /** A single-module repository has no module folder to name. */
    fun testNoModuleWhenThePathStartsAtSrc() {
        val branch = utilsBase.edit("public static String trim(String input) {\n                return input.trim();\n            }", "")
        assertEquals(
            listOf("6: ParameterUtils.trim(String) deleted"),
            run(changed("src/main/java/shop/util/ParameterUtils.java", utilsBase, branch)),
        )
    }

    /** hawkbit #2833 took a module apart. Its IpUtil went to hawkbit-core, and the hint said that it was deleted there, where it is now. */
    fun testAClassThatWentToAnotherModuleIsGoneFromTheOneItWasIn() {
        val base = "package shop.security;\npublic class IpUtil { public static String ip() { return null; } public static String host() { return null; } }"
        val from = "shop-security/src/main/java/shop/security/IpUtil.java"
        val to = "shop-core/src/main/java/shop/core/IpUtil.java"
        val moved = changed(to, base, base.edit("package shop.security;", "package shop.core;"), basePath = from)
        assertEquals(listOf("2: class IpUtil deleted, with 2 public methods · module shop-security"), run(moved))
        assertEquals("the line is one of this file", from, all(moved).single { it.kind == HintKind.PUBLIC_METHOD_DELETED }.basePath)
        // The package stays, so the class does, too: only a method is gone
        val without = changed(to, base, base.edit(" public static String host() { return null; }", ""), basePath = from)
        assertEquals(listOf("2: IpUtil.host() deleted · module shop-security"), run(without))
    }

    /** Protected members are part of what a subclass in another project can call; interface methods are public. */
    fun testProtectedAndInterfaceMethodsCount() {
        val base = """
            package shop;
            public abstract class Task {
                protected void prepare(String id) { }
                public abstract void run();
            }
        """
        val lookupBase = """
            package shop;
            public interface PriceLookup {
                long find(String sku);
                long findAll();
            }
        """
        // The engine's order: by rule, then file, then line
        assertEquals(
            listOf(
                "4: PriceLookup.findAll() deleted",
                "3: Task.prepare(String) deleted",
            ),
            run(
                changed("src/main/java/shop/Task.java", base, base.edit("protected void prepare(String id) { }", "")),
                changed("src/main/java/shop/PriceLookup.java", lookupBase, lookupBase.edit("long findAll();", "")),
            ),
        )
    }

    fun testADeletedPublicConstructorIsReported() {
        val base = """
            package shop;
            public class Price {
                private final String currency;
                public Price() { this("EUR"); }
                public Price(String currency) { this.currency = currency; }
            }
        """
        val branch = base
            .edit("public Price() { this(\"EUR\"); }", "public Price() { this.currency = \"EUR\"; }")
            .edit("public Price(String currency) { this.currency = currency; }", "")
        assertEquals(listOf("5: new Price(String) deleted"), run(changed("src/main/java/shop/Price.java", base, branch)))
    }

    /** One hint for a deleted class, not one per member; its public inner class is part of it. */
    fun testADeletedPublicClassIsOneHint() {
        val base = """
            package shop.coupon;
            public class LegacyCoupon {
                private final String code;
                public LegacyCoupon(String code) { this.code = code; }
                public int percent() { return 10; }
                public String code() { return code; }
                private int unused() { return 0; }
                public static class Builder {
                    public Builder code(String code) { return this; }
                }
            }
        """
        assertEquals(
            listOf("2: class LegacyCoupon deleted, with 2 public methods · module shop-core"),
            run(changed("shop-core/src/main/java/shop/coupon/LegacyCoupon.java", base, null)),
        )
    }

    fun testADeletedPublicClassWithOnePublicMethod() {
        val base = """
            package shop;
            public class Rounding {
                public long round(long value) { return value; }
            }
        """
        assertEquals(listOf("2: class Rounding deleted, with 1 public method"), run(changed("src/main/java/shop/Rounding.java", base, null)))
    }

    fun testWhatOutsideCodeCannotCallIsQuiet() {
        val packagePrivate = """
            package shop;
            class Rounding {
                public long round(long value) { return value; }
                public long floor(long value) { return value; }
            }
        """
        val overriding = """
            package shop;
            public class Money {
                public long cents() { return 0; }
                @Override
                public String toString() { return "money"; }
            }
        """
        val bean = """
            package shop;
            import org.springframework.stereotype.Service;
            @Service
            public class OrderService {
                public OrderService() { }
                public OrderService(String name) { }
            }
        """
        val internal = """
            package shop.internal;
            public class Tasks {
                public void run(String id) { }
                public void stop(String id) { }
            }
        """
        assertEquals(
            emptyList<String>(),
            run(
                // private method of a public class
                changed(utils, utilsBase, utilsBase.edit("private static String hidden(String input) {\n                return input;\n            }", "")),
                // public method of a package-private class, and the class itself
                changed("src/main/java/shop/Rounding.java", packagePrivate, packagePrivate.edit("public long floor(long value) { return value; }", "")),
                changed("src/main/java/shop/Rounding2.java", packagePrivate.replace("Rounding", "Rounding2"), null),
                // callers through the parent type (Object.toString) still compile
                changed("src/main/java/shop/Money.java", overriding, overriding.edit("@Override\n                public String toString() { return \"money\"; }", "")),
                // only Spring calls a bean's constructor
                changed("src/main/java/shop/OrderService.java", bean, bean.edit("public OrderService(String name) { }", "")),
                // the project doesn't offer an internal package to others
                changed("src/main/java/shop/internal/Tasks.java", internal, internal.edit("public void stop(String id) { }", "")),
                // tests are never checked
                changed("src/test/java/shop/util/ParameterUtils.java", utilsBase, utilsBase.edit("public static String trim(String input) {\n                return input.trim();\n            }", "")),
            ),
        )
    }

    /** A new signature is the signature rule's finding, not a deletion. */
    fun testASignatureChangeIsNotADeletion() {
        val branch = utilsBase.edit("public static String trim(String input) {", "public static String trim(String input, boolean all) {")
        assertEquals(emptyList<String>(), run(changed(utils, utilsBase, branch)))
    }
}
