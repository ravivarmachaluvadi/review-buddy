package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.testFramework.fixtures.JavaCodeInsightTestFixture
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.changes.FileReview
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroups
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiff
import io.github.ravivarmachaluvadi.reviewbuddy.diff.ChangedFile
import io.github.ravivarmachaluvadi.reviewbuddy.diff.FileChangeStatus
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedSymbolMapper

/**
 * A branch shaped like the demo repo's feature/order-discount, for the flow tests. The project holds the branch version
 * of each file; the change map is made by phase 1's own mapper from the base and branch texts, exactly as the Overview
 * makes it.
 */
object DemoShop {

    /** [path] is relative to the repository, e.g. `src/main/java/shop/order/OrderService.java`. */
    data class Changed(val path: String, val base: String?, val branch: String?)

    /** Adds the files to the fixture's project and returns the branch's change map. */
    fun changeMap(fixture: JavaCodeInsightTestFixture, changed: List<Changed>, unchanged: Map<String, String> = emptyMap()): ChangeMap {
        unchanged.forEach { (path, text) -> fixture.addFileToProject(sourcePath(path), text.trimIndent()) }
        val reviews = changed.map { file ->
            file.branch?.let { fixture.addFileToProject(sourcePath(file.path), it.trimIndent()) }
            val mapping = ChangedSymbolMapper(fixture.project).map(file.path.substringAfterLast('/'), file.base?.trimIndent(), file.branch?.trimIndent())
            val status = when {
                file.base == null -> FileChangeStatus.ADDED
                file.branch == null -> FileChangeStatus.DELETED
                else -> FileChangeStatus.MODIFIED
            }
            FileReview(
                ChangedFile(file.path, null, status, 1, 1, false),
                mapping.members,
                mapping.mechanical,
                ImportanceGroups.classify(file.path, mapping.classAnnotations, mapping.mechanical),
                calls = mapping.calls,
            )
        }
        return ChangeMap(BranchDiff("feature/order-discount", "master", "1a2b3c4d", reviews.map { it.file }), reviews)
    }

    /** The same, then its flows. */
    fun flowMap(fixture: JavaCodeInsightTestFixture, changed: List<Changed>, unchanged: Map<String, String> = emptyMap()): FlowMap =
        FlowBuilder(fixture.project).build(changeMap(fixture, changed, unchanged))

    /** Reads [changed]'s two versions as git would (null for a side a file isn't on); [asked] hears each request. */
    fun texts(changed: List<Changed>, asked: (Pair<String, String>) -> Unit = {}): (List<Pair<String, String>>) -> List<String?> = { requests ->
        requests.onEach(asked).map { (revision, path) ->
            val file = changed.first { it.path == path }
            (if (revision == "HEAD") file.branch else file.base)?.trimIndent()
        }
    }

    /** Main code sits at the source root so packages match folders; test code keeps its `src/test/java` path. */
    private fun sourcePath(path: String) = path.removePrefix("src/main/java/")

    val ORDER_SERVICE_BASE = """
        package shop.order;
        import java.util.Optional;
        import org.springframework.stereotype.Service;
        @Service
        public class OrderService {
            private final OrderRepository repository;
            public OrderService(OrderRepository repository) { this.repository = repository; }
            public Order placeOrder(Order order) {
                order.setTotal(calculateTotal(order));
                return repository.save(order);
            }
            long calculateTotal(Order order) {
                return order.getTotal();
            }
            public Optional<Order> findById(Long id) {
                return repository.findById(id);
            }
            public void cancel(Order order) {
                order.setTotal(0);
            }
        }
    """

    val ORDER_SERVICE_BRANCH = """
        package shop.order;
        import java.util.Optional;
        import org.springframework.stereotype.Service;
        import shop.discount.DiscountPolicy;
        @Service
        public class OrderService {
            private final OrderRepository repository;
            private final DiscountPolicy discountPolicy;
            public OrderService(OrderRepository repository, DiscountPolicy discountPolicy) { this.repository = repository; this.discountPolicy = discountPolicy; }
            public Order placeOrder(Order order, String discountCode) {
                order.setTotal(calculateTotal(order));
                if (discountCode != null) {
                    applyDiscount(order, discountCode);
                }
                return repository.save(order);
            }
            long calculateTotal(Order order) {
                return Math.max(order.getTotal(), 0);
            }
            void applyDiscount(Order order, String code) {
                order.setTotal(discountPolicy.apply(order.getTotal(), code));
            }
            public Optional<Order> findById(Long id) {
                return repository.findById(id);
            }
        }
    """

    val CONTROLLER_BASE = """
        package shop.order;
        import org.springframework.web.bind.annotation.*;
        @RestController
        public class OrderController {
            private final OrderService orderService;
            public OrderController(OrderService orderService) { this.orderService = orderService; }
            @PostMapping("/orders")
            public Order create(Order order) {
                return orderService.placeOrder(order);
            }
            @GetMapping("/orders/{id}")
            public Order get(@PathVariable Long id) {
                return orderService.findById(id).orElse(null);
            }
        }
    """

    val CONTROLLER_BRANCH = """
        package shop.order;
        import org.springframework.web.bind.annotation.*;
        @RestController
        public class OrderController {
            private final OrderService orderService;
            public OrderController(OrderService orderService) { this.orderService = orderService; }
            @PostMapping("/orders")
            public Order create(Order order, @RequestParam(required = false) String discountCode) {
                return orderService.placeOrder(order, discountCode);
            }
            @GetMapping("/orders/{id}")
            public Order get(@PathVariable Long id) {
                return orderService.findById(id).orElse(null);
            }
            @GetMapping("/orders/{id}/total")
            public Long total(@PathVariable Long id) {
                return orderService.findById(id).map(Order::getTotal).orElse(null);
            }
        }
    """

    val DISCOUNT_POLICY = """
        package shop.discount;
        import org.springframework.stereotype.Component;
        @Component
        public class DiscountPolicy {
            private final int maxPercent;
            public DiscountPolicy(int maxPercent) { this.maxPercent = maxPercent; }
            public long apply(long total, String code) {
                return total - total * Math.min(code.startsWith("VIP") ? 15 : 5, maxPercent) / 100;
            }
        }
    """

    val MAPPER_BASE = """
        package shop.order;
        public class OrderMapper {
            public long toDto(Order order) { return order.getTotal(); }
        }
    """

    val TEST_BASE = """
        package shop.order;
        class OrderServiceTest {
            void addsUp() { int expected = 10; }
        }
    """

    val TEST_BRANCH = """
        package shop.order;
        class OrderServiceTest {
            void addsUp() { int expected = 12; }
            void appliesVipDiscount() { int expected = 85; }
        }
    """

    val DEMO = listOf(
        Changed("src/main/java/shop/discount/DiscountPolicy.java", null, DISCOUNT_POLICY),
        Changed("src/main/java/shop/order/OrderController.java", CONTROLLER_BASE, CONTROLLER_BRANCH),
        Changed("src/main/java/shop/order/OrderMapper.java", MAPPER_BASE, MAPPER_BASE.replace("{ return order.getTotal(); }", "{\n        return order.getTotal();\n    }")),
        Changed("src/main/java/shop/order/OrderService.java", ORDER_SERVICE_BASE, ORDER_SERVICE_BRANCH),
        Changed("src/test/java/shop/order/OrderServiceTest.java", TEST_BASE, TEST_BRANCH),
    )

    val DEMO_UNCHANGED = mapOf(
        "src/main/java/shop/order/Order.java" to """
            package shop.order;
            public class Order {
                private long total;
                public long getTotal() { return total; }
                public void setTotal(long total) { this.total = total; }
            }
        """,
        "src/main/java/shop/order/OrderRepository.java" to """
            package shop.order;
            public interface OrderRepository extends org.springframework.data.jpa.repository.JpaRepository<Order, Long> {}
        """,
    )
}
