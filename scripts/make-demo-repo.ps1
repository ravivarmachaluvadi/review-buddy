<#
.SYNOPSIS
    Builds a throwaway Spring-shaped git repo for trying Review Buddy by hand.

.DESCRIPTION
    master: a small order service (controller, service, repository, mapper, coupon, migration, test).
    feature/order-discount: one of every kind of change Review Buddy labels: a modified method, a new method, a changed
    signature (method and constructor), a new field, a new class, a deleted class, a whitespace-only file, an
    import-only file, a config change, a new migration, a test change and a README change. It also sets off each of
    Review Buddy's 11 risk hints: a public signature change, a deleted public method (OrderService.cancel, and the
    LegacyCoupon class), @Transactional added, a repository query, a new RestTemplate call, a Kafka listener and send, a
    new migration, an empty catch, a new config key and a removed one (coupons.legacy-enabled), and a
    new version of a library (gson, in pom.xml).
    It also has one of each entry point phase 4h-1 added: an @ExceptionHandler (ShopErrors), a @Bean method (ShopConfig),
    a team's own mapping annotation (@ShopGet on OrderController.subtotal) and a Java 25 instance main (tools/Reprice),
    whose field initializer creates a DiscountPolicy: the flow "main Reprice" passes through that field.
    Phase 4h-3: PaymentClient.charge also calls a RestClient held in a local `var`, and the branch's application.yml
    has a YAML anchor merged into another map (`<<: *payment-defaults`).
    master holds REVIEW_GUIDE.md, the team checklist the Hints tab shows; it is not part of the branch's diff.
    The branch's last commit adds .reviewbuddy/tours/feature/order-discount.json, the author's notes the Tour tab shows.
    master then gets one more commit after the branch point; Review Buddy must NOT show it.
    The repo is left with feature/order-discount checked out.

    Check the counts with:  git -C <path> diff --stat master...feature/order-discount

.PARAMETER Path
    Where to create it. Default: %LOCALAPPDATA%\ReviewBuddy\demo-repo (outside OneDrive).

.PARAMETER Force
    Delete the folder first if it already exists.

.PARAMETER BehindOrigin
    Also make local master older than origin/master (phase 4g-2): the branch is started from master's "Audit log"
    commit, master is pushed to a bare origin next to the repo (<Path>-origin.git), and local master is moved back one
    commit. Comparing with local master then lists AuditLog.java as if the branch made it, and the Overview offers
    "Compare with origin/master".

.PARAMETER SecondRoot
    Also add a second git repository, billing\ inside the demo, mapped in .idea\vcs.xml (phase 4g-2), so the Overview
    shows its Repository picker. billing has master and feature/invoice-rounding (checked out) with one changed method.

.PARAMETER ManyChanges
    Also make the branch too big to show unfolded (phase 4j-2): 12 more commits before the tour notes, each adding a
    class of 27 public methods nothing calls (shop.catalog.CatalogPart01..12), each with an empty catch, and 26 keys to
    application-catalog.yml. The Overview header then lists 10 of the branch's 14 commits and "and 4 more"; Flows (324
    more methods) and Hints (324 more empty catches; the 312 keys are one hint, for their file) each have over 300 rows,
    so both start folded. Build it in a folder of its own, e.g. -Path "$env:LOCALAPPDATA\ReviewBuddy\demo-repo-big".

.PARAMETER Messages
    Also send messages (phase 7c): one more commit before the tour notes, in which POST /orders announces the order on the
    Kafka topic PaymentEvents listens to (its name comes from application.yml). PaymentEvents' own message reaches
    ReceiptEvents, which can send the order round again (a circle) and reserves stock through RabbitMQ. A RabbitMQ queue has
    the name of the Kafka topic, which must not be linked, and AuditEvents gets its topic's name from its caller. Build it in a
    folder of its own, e.g. -Path "$env:LOCALAPPDATA\ReviewBuddy\demo-messages".

.PARAMETER Events
    Also publish an event (phase 8a): one more commit before the tour notes, in which POST /orders announces the order inside
    the application, OrderPlaced. Three methods hear it: StockListener at once, inside the transaction, where it calls the
    warehouse over HTTP (the hint "Call to another service in a transaction"), ReceiptListener after the commit, and
    AuditListener in another thread. Not together with -Messages. Build it in a folder of its own, e.g.
    -Path "$env:LOCALAPPDATA\ReviewBuddy\demo-events".

.EXAMPLE
    ./scripts/make-demo-repo.ps1 -Force
    ./gradlew runIde -PopenProject="$env:LOCALAPPDATA\ReviewBuddy\demo-repo"
#>
param(
    [string]$Path = (Join-Path $env:LOCALAPPDATA 'ReviewBuddy\demo-repo'),
    [switch]$Force,
    [switch]$BehindOrigin,
    [switch]$SecondRoot,
    [switch]$ManyChanges,
    [switch]$Messages,
    [switch]$Events
)
if ($Messages -and $Events) { throw "-Messages and -Events change the same lines. Build two demos, each with a -Path of its own." }

# -ManyChanges: 12 commits, 12 × 27 = 324 new methods, 12 × 26 = 312 new config keys
$ManyParts = 12
$ManyMethods = 27
$ManyKeys = 26

$ErrorActionPreference = 'Stop'

$originPath = "$Path-origin.git"
foreach ($folder in @($Path, $originPath)) {
    if (Test-Path $folder) {
        if (-not $Force) { throw "$folder already exists. Run again with -Force to replace it." }
        Remove-Item -Recurse -Force $folder
    }
}
New-Item -ItemType Directory -Force $Path | Out-Null

function Invoke-Git {
    & git -C $Path @args
    if ($LASTEXITCODE -ne 0) { throw "git $args failed with exit code $LASTEXITCODE" }
}

# UTF-8 without BOM and LF line endings, so line counts are the same on every machine
function Write-RepoFile([string]$RelativePath, [string]$Text) {
    $full = Join-Path $Path $RelativePath
    New-Item -ItemType Directory -Force (Split-Path $full) | Out-Null
    [IO.File]::WriteAllText($full, ($Text -replace "`r`n", "`n").TrimStart("`n") + "`n", (New-Object Text.UTF8Encoding $false))
}

function Remove-RepoFile([string]$RelativePath) { Invoke-Git rm -q $RelativePath }

function Save-Commit([string]$Message) {
    Invoke-Git add -A
    Invoke-Git commit -q -m $Message
}

Invoke-Git init -q -b master
Invoke-Git config user.name 'Review Buddy Demo'
Invoke-Git config user.email 'demo@example.invalid'
Invoke-Git config core.autocrlf false
Invoke-Git config commit.gpgsign false

# ------------------------------------------------------------------ master

Write-RepoFile 'README.md' @'
# Shop

A small order service used to try Review Buddy.
'@

Write-RepoFile 'REVIEW_GUIDE.md' @'
# Review guide

Tick each point once you have checked it on the branch.

## Every change
- [ ] The pull request says why the change is needed
- [ ] New behaviour has a test, including the error path

## Database and config
- [ ] A migration only adds: it never edits one that already ran
- [ ] Every new config key has a value in each environment

## Calls to other systems
- [ ] Outbound calls have a timeout and handle failure
  - [ ] A failed call is logged, never swallowed
- [ ] Kafka topic and message changes are agreed with the team on the other side
'@

Write-RepoFile 'pom.xml' @'
<project xmlns="http://maven.apache.org/POM/4.0.0">
    <modelVersion>4.0.0</modelVersion>
    <groupId>shop</groupId>
    <artifactId>shop</artifactId>
    <version>1.0.0</version>
    <properties>
        <maven.compiler.release>25</maven.compiler.release>
        <gson.version>2.10.1</gson.version>
    </properties>
    <dependencies>
        <dependency>
            <groupId>com.google.code.gson</groupId>
            <artifactId>gson</artifactId>
            <version>${gson.version}</version>
        </dependency>
    </dependencies>
</project>
'@

Write-RepoFile 'src/main/resources/application.yml' @'
server:
  port: 8080
spring:
  datasource:
    url: jdbc:postgresql://localhost:5432/shop
coupons:
  legacy-enabled: true
'@

Write-RepoFile 'src/main/resources/db/migration/V1__create_orders.sql' @'
CREATE TABLE orders (
    id          BIGSERIAL PRIMARY KEY,
    customer_id BIGINT         NOT NULL,
    total       NUMERIC(12, 2) NOT NULL
);
'@

Write-RepoFile 'src/main/java/shop/ShopApplication.java' @'
package shop;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ShopApplication {
    public static void main(String[] args) {
        SpringApplication.run(ShopApplication.class, args);
    }
}
'@

Write-RepoFile 'src/main/java/shop/order/Order.java' @'
package shop.order;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

@Entity
@Table(name = "orders")
public class Order {
    @Id
    private Long id;
    private Long customerId;
    private BigDecimal total = BigDecimal.ZERO;
    private final List<BigDecimal> itemPrices = new ArrayList<>();

    public Long getId() { return id; }
    public Long getCustomerId() { return customerId; }
    public BigDecimal getTotal() { return total; }
    public void setTotal(BigDecimal total) { this.total = total; }
    public List<BigDecimal> getItemPrices() { return itemPrices; }
}
'@

Write-RepoFile 'src/main/java/shop/order/OrderStatus.java' @'
package shop.order;

import java.util.Locale;
import java.util.Objects;

public enum OrderStatus {
    NEW, PAID, SHIPPED, CANCELLED;

    public String label() {
        return name().toLowerCase(Locale.ROOT);
    }
}
'@

Write-RepoFile 'src/main/java/shop/order/OrderMapper.java' @'
package shop.order;

import java.util.Map;

public class OrderMapper {
    public Map<String, Object> toDto(Order order) {
        return Map.of("id", order.getId(), "customerId", order.getCustomerId(), "total", order.getTotal());
    }
}
'@

Write-RepoFile 'src/main/java/shop/order/OrderRepository.java' @'
package shop.order;

import org.springframework.data.jpa.repository.JpaRepository;

public interface OrderRepository extends JpaRepository<Order, Long> {
}
'@

Write-RepoFile 'src/main/java/shop/order/OrderService.java' @'
package shop.order;

import java.math.BigDecimal;
import java.util.Optional;
import org.springframework.stereotype.Service;

@Service
public class OrderService {
    private final OrderRepository repository;

    public OrderService(OrderRepository repository) {
        this.repository = repository;
    }

    public Order placeOrder(Order order) {
        order.setTotal(calculateTotal(order));
        return repository.save(order);
    }

    BigDecimal calculateTotal(Order order) {
        BigDecimal total = BigDecimal.ZERO;
        for (BigDecimal price : order.getItemPrices()) {
            total = total.add(price);
        }
        return total;
    }

    public Optional<Order> findById(Long id) {
        return repository.findById(id);
    }

    public void cancel(Order order) {
        repository.delete(order);
    }
}
'@

Write-RepoFile 'src/main/java/shop/order/OrderController.java' @'
package shop.order;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class OrderController {
    private final OrderService orderService;

    public OrderController(OrderService orderService) {
        this.orderService = orderService;
    }

    @PostMapping("/orders")
    public Order create(@RequestBody Order order) {
        return orderService.placeOrder(order);
    }

    @GetMapping("/orders/{id}")
    public ResponseEntity<Order> get(@PathVariable Long id) {
        return ResponseEntity.of(orderService.findById(id));
    }
}
'@

Write-RepoFile 'src/main/java/shop/coupon/LegacyCoupon.java' @'
package shop.coupon;

public class LegacyCoupon {
    private final String code;

    public LegacyCoupon(String code) {
        this.code = code;
    }

    public int percent() {
        return code.startsWith("VIP") ? 10 : 5;
    }
}
'@

Write-RepoFile 'src/test/java/shop/order/OrderServiceTest.java' @'
package shop.order;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

class OrderServiceTest {
    private final OrderRepository repository = mock(OrderRepository.class);
    private final OrderService service = new OrderService(repository);

    @Test
    void addsUpItemPrices() {
        Order order = new Order();
        order.getItemPrices().add(new BigDecimal("2.50"));
        order.getItemPrices().add(new BigDecimal("7.50"));
        assertEquals(new BigDecimal("10.00"), service.calculateTotal(order));
    }
}
'@

Save-Commit 'Order service'

# ------------------------------------------------------------------ feature/order-discount

Invoke-Git checkout -q -b feature/order-discount

Write-RepoFile 'README.md' @'
# Shop

A small order service used to try Review Buddy.

Orders can now take a discount code (see `DiscountPolicy`).
'@

$pom = Get-Content -Raw -Path (Join-Path $Path 'pom.xml')
Write-RepoFile 'pom.xml' $pom.Replace('<gson.version>2.10.1<', '<gson.version>2.13.2<').TrimEnd()

Write-RepoFile 'src/main/resources/application.yml' @'
server:
  port: 8080
spring:
  datasource:
    url: jdbc:postgresql://localhost:5432/shop
discount:
  max-percent: 20
payment:
  defaults: &payment-defaults
    timeout: 2s
    retries: 3
  refund:
    <<: *payment-defaults
    timeout: 5s
'@

Write-RepoFile 'src/main/resources/db/migration/V2__add_discount.sql' @'
ALTER TABLE orders ADD COLUMN discount_code VARCHAR(32);
ALTER TABLE orders ADD COLUMN discount NUMERIC(12, 2) NOT NULL DEFAULT 0;
'@

Write-RepoFile 'src/main/java/shop/discount/DiscountProperties.java' @'
package shop.discount;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "discount")
public record DiscountProperties(int maxPercent) {
}
'@

Write-RepoFile 'src/main/java/shop/discount/DiscountPolicy.java' @'
package shop.discount;

import java.math.BigDecimal;
import java.math.RoundingMode;
import org.springframework.stereotype.Component;

@Component
public class DiscountPolicy {
    private final int maxPercent;

    public DiscountPolicy(DiscountProperties properties) {
        this.maxPercent = properties.maxPercent();
    }

    public BigDecimal apply(BigDecimal total, String code) {
        int percent = Math.min(code.startsWith("VIP") ? 15 : 5, maxPercent);
        BigDecimal off = total.multiply(BigDecimal.valueOf(percent)).divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
        return total.subtract(off);
    }
}
'@

# Whitespace only: Mechanical
Write-RepoFile 'src/main/java/shop/order/OrderMapper.java' @'
package shop.order;

import java.util.Map;

public class OrderMapper {
    public Map<String, Object> toDto(Order order) {
        return Map.of(
                "id", order.getId(),
                "customerId", order.getCustomerId(),
                "total", order.getTotal());
    }
}
'@

# Unused import removed: Mechanical
Write-RepoFile 'src/main/java/shop/order/OrderStatus.java' @'
package shop.order;

import java.util.Locale;

public enum OrderStatus {
    NEW, PAID, SHIPPED, CANCELLED;

    public String label() {
        return name().toLowerCase(Locale.ROOT);
    }
}
'@

Write-RepoFile 'src/main/java/shop/order/OrderRepository.java' @'
package shop.order;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface OrderRepository extends JpaRepository<Order, Long> {
    List<Order> findByCustomerId(Long customerId);
}
'@

Write-RepoFile 'src/main/java/shop/order/OrderService.java' @'
package shop.order;

import java.math.BigDecimal;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import shop.discount.DiscountPolicy;

@Service
public class OrderService {
    private final OrderRepository repository;
    private final DiscountPolicy discountPolicy;

    public OrderService(OrderRepository repository, DiscountPolicy discountPolicy) {
        this.repository = repository;
        this.discountPolicy = discountPolicy;
    }

    @Transactional
    public Order placeOrder(Order order, String discountCode) {
        order.setTotal(calculateTotal(order));
        if (discountCode != null) {
            applyDiscount(order, discountCode);
        }
        return repository.save(order);
    }

    BigDecimal calculateTotal(Order order) {
        BigDecimal total = BigDecimal.ZERO;
        for (BigDecimal price : order.getItemPrices()) {
            total = total.add(price);
        }
        return total.max(BigDecimal.ZERO);
    }

    void applyDiscount(Order order, String code) {
        order.setTotal(discountPolicy.apply(order.getTotal(), code));
    }

    public Optional<Order> findById(Long id) {
        return repository.findById(id);
    }
}
'@

Write-RepoFile 'src/main/java/shop/order/OrderController.java' @'
package shop.order;

import java.math.BigDecimal;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import shop.web.ShopGet;

@RestController
public class OrderController {
    private final OrderService orderService;

    public OrderController(OrderService orderService) {
        this.orderService = orderService;
    }

    @PostMapping("/orders")
    public Order create(@RequestBody Order order, @RequestParam(required = false) String discountCode) {
        return orderService.placeOrder(order, discountCode);
    }

    @GetMapping("/orders/{id}")
    public ResponseEntity<Order> get(@PathVariable Long id) {
        return ResponseEntity.of(orderService.findById(id));
    }

    @GetMapping("/orders/{id}/total")
    public ResponseEntity<BigDecimal> total(@PathVariable Long id) {
        return ResponseEntity.of(orderService.findById(id).map(Order::getTotal));
    }

    @ShopGet("/orders/{id}/subtotal")
    public ResponseEntity<BigDecimal> subtotal(@PathVariable Long id) {
        return ResponseEntity.of(orderService.findById(id).map(orderService::calculateTotal));
    }
}
'@

# Phase 4h-1: the team's own GET mapping (Spring's @AliasFor hands its value to @GetMapping)
Write-RepoFile 'src/main/java/shop/web/ShopGet.java' @'
package shop.web;

import org.springframework.core.annotation.AliasFor;
import org.springframework.web.bind.annotation.GetMapping;

@GetMapping
public @interface ShopGet {
    @AliasFor(annotation = GetMapping.class)
    String[] value() default {};
}
'@

# Phase 4h-1: Spring calls this when a request fails with IllegalArgumentException
Write-RepoFile 'src/main/java/shop/order/ShopErrors.java' @'
package shop.order;

import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class ShopErrors {
    @ExceptionHandler(IllegalArgumentException.class)
    public String badRequest(IllegalArgumentException e) {
        return "Bad request: " + e.getMessage();
    }
}
'@

# Phase 4h-1: the RestTemplate PaymentClient needs, made by Spring at start
Write-RepoFile 'src/main/java/shop/config/ShopConfig.java' @'
package shop.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestTemplate;

@Configuration
public class ShopConfig {
    @Bean
    public RestTemplate restTemplate() {
        return new RestTemplate();
    }
}
'@

# Phase 4h-1: a Java 25 instance main; its field initializer runs when Java creates the class to run main
Write-RepoFile 'src/main/java/shop/tools/Reprice.java' @'
package shop.tools;

import java.math.BigDecimal;
import shop.discount.DiscountPolicy;
import shop.discount.DiscountProperties;

/** Prints what a VIP code takes off 100.00, to check a new discount.max-percent by hand. */
public class Reprice {
    private final DiscountPolicy policy = new DiscountPolicy(new DiscountProperties(20));

    void main() {
        System.out.println(policy.apply(new BigDecimal("100.00"), "VIP-1"));
    }
}
'@

Remove-RepoFile 'src/main/java/shop/coupon/LegacyCoupon.java'

Write-RepoFile 'src/test/java/shop/order/OrderServiceTest.java' @'
package shop.order;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import shop.discount.DiscountPolicy;
import shop.discount.DiscountProperties;

class OrderServiceTest {
    private final OrderRepository repository = mock(OrderRepository.class);
    private final OrderService service = new OrderService(repository, new DiscountPolicy(new DiscountProperties(20)));

    @Test
    void addsUpItemPrices() {
        Order order = new Order();
        order.getItemPrices().add(new BigDecimal("2.50"));
        order.getItemPrices().add(new BigDecimal("7.50"));
        assertEquals(new BigDecimal("10.00"), service.calculateTotal(order));
    }

    @Test
    void appliesVipDiscount() {
        Order order = new Order();
        order.setTotal(new BigDecimal("100.00"));
        service.applyDiscount(order, "VIP-1");
        assertEquals(new BigDecimal("85.00"), order.getTotal());
    }
}
'@

# A payment step: a Kafka listener that charges the order over HTTP and announces it (sets off the outbound-call,
# Kafka and empty-catch hints, and adds the flow "Kafka orders.placed")
Write-RepoFile 'src/main/java/shop/payment/PaymentClient.java' @'
package shop.payment;

import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestTemplate;

@Component
public class PaymentClient {
    private final RestTemplate restTemplate;

    public PaymentClient(RestTemplate restTemplate) {
        this.restTemplate = restTemplate;
    }

    public void charge(String orderId) {
        try {
            restTemplate.postForObject("http://payments/charges", orderId, String.class);
        } catch (RuntimeException e) {
        }
        var receipts = RestClient.create("http://receipts");
        receipts.post().uri("/receipts/{id}", orderId).retrieve().toBodilessEntity();
    }
}
'@

Write-RepoFile 'src/main/java/shop/payment/PaymentEvents.java' @'
package shop.payment;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

@Component
public class PaymentEvents {
    private final PaymentClient paymentClient;
    private final KafkaTemplate<String, String> kafkaTemplate;

    public PaymentEvents(PaymentClient paymentClient, KafkaTemplate<String, String> kafkaTemplate) {
        this.paymentClient = paymentClient;
        this.kafkaTemplate = kafkaTemplate;
    }

    @KafkaListener(topics = "orders.placed")
    public void onOrderPlaced(String orderId) {
        paymentClient.charge(orderId);
        kafkaTemplate.send("payments.charged", orderId);
    }
}
'@

Save-Commit 'Order discounts'

# ------------------------------------------------------------------ -ManyChanges: a branch too big to unfold

if ($ManyChanges) {
    # Each part is a commit of its own (so the header lists 10 subjects and "and N more"), adding a class of new public
    # methods nothing calls (a Flows row each, under "Not on any flow") and new config keys (a "New config key" hint
    # each). Added methods are never one same edit, so each keeps its own row.
    $yaml = New-Object Text.StringBuilder
    [void]$yaml.AppendLine('catalog:')
    for ($part = 1; $part -le $ManyParts; $part++) {
        $nn = '{0:D2}' -f $part
        $java = New-Object Text.StringBuilder
        [void]$java.AppendLine('package shop.catalog;')
        [void]$java.AppendLine('')
        [void]$java.AppendLine('import java.util.List;')
        [void]$java.AppendLine('')
        [void]$java.AppendLine("public class CatalogPart$nn {")
        for ($m = 1; $m -le $ManyMethods; $m++) {
            $mm = '{0:D2}' -f $m
            [void]$java.AppendLine("    public int shelf$mm(List<String> items) {")
            [void]$java.AppendLine('        try {')
            [void]$java.AppendLine("            return items.size() * $part + $m;")
            [void]$java.AppendLine('        } catch (RuntimeException e) {')
            [void]$java.AppendLine('        }')
            [void]$java.AppendLine('        return 0;')
            [void]$java.AppendLine('    }')
        }
        [void]$java.AppendLine('}')
        Write-RepoFile "src/main/java/shop/catalog/CatalogPart$nn.java" $java.ToString().TrimEnd()
        [void]$yaml.AppendLine("  part-${nn}:")
        for ($k = 1; $k -le $ManyKeys; $k++) { [void]$yaml.AppendLine(('    shelf-{0:D2}: {1}' -f $k, ($part * 100 + $k))) }
        Write-RepoFile 'src/main/resources/application-catalog.yml' $yaml.ToString().TrimEnd()
        Save-Commit "Catalog part $part of ${ManyParts}: $ManyMethods shelf methods and $ManyKeys keys"
    }
}

# ------------------------------------------------------------------ -Messages: from a sender to its listener

if ($Messages) {
    $yml = Get-Content -Raw -Path (Join-Path $Path 'src/main/resources/application.yml')
    Write-RepoFile 'src/main/resources/application.yml' ($yml.TrimEnd() + "`ntopics:`n  orders-placed: orders.placed")

    $service = Get-Content -Raw -Path (Join-Path $Path 'src/main/java/shop/order/OrderService.java')
    $service = $service.Replace('    private final DiscountPolicy discountPolicy;', "    private final DiscountPolicy discountPolicy;`n    private final OrderEvents events;")
    $service = $service.Replace('OrderRepository repository, DiscountPolicy discountPolicy)', 'OrderRepository repository, DiscountPolicy discountPolicy, OrderEvents events)')
    $service = $service.Replace('        this.discountPolicy = discountPolicy;', "        this.discountPolicy = discountPolicy;`n        this.events = events;")
    $service = $service.Replace('        return repository.save(order);', "        Order saved = repository.save(order);`n        events.placed(saved);`n        return saved;")
    Write-RepoFile 'src/main/java/shop/order/OrderService.java' $service.TrimEnd()
    $test = Get-Content -Raw -Path (Join-Path $Path 'src/test/java/shop/order/OrderServiceTest.java')
    Write-RepoFile 'src/test/java/shop/order/OrderServiceTest.java' $test.Replace('new DiscountProperties(20)))', 'new DiscountProperties(20)), mock(OrderEvents.class))').TrimEnd()

    Write-RepoFile 'src/main/java/shop/order/OrderEvents.java' @'
package shop.order;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

@Component
public class OrderEvents {
    private final KafkaTemplate<String, String> kafkaTemplate;

    @Value("${topics.orders-placed}")
    private String placedTopic;

    public OrderEvents(KafkaTemplate<String, String> kafkaTemplate) {
        this.kafkaTemplate = kafkaTemplate;
    }

    public void placed(Order order) {
        if (order.getTotal().signum() > 0) {
            kafkaTemplate.send(placedTopic, String.valueOf(order.getId()));
        }
    }
}
'@

    Write-RepoFile 'src/main/java/shop/receipt/ReceiptEvents.java' @'
package shop.receipt;

import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;
import shop.stock.StockQueue;

@Component
public class ReceiptEvents {
    private final KafkaTemplate<String, String> kafkaTemplate;
    private final RabbitTemplate rabbitTemplate;
    private final AuditEvents audit;

    public ReceiptEvents(KafkaTemplate<String, String> kafkaTemplate, RabbitTemplate rabbitTemplate, AuditEvents audit) {
        this.kafkaTemplate = kafkaTemplate;
        this.rabbitTemplate = rabbitTemplate;
        this.audit = audit;
    }

    @KafkaListener(topics = "payments.charged")
    public void onCharged(String orderId) {
        if (orderId.isEmpty()) {
            kafkaTemplate.send("orders.placed", orderId);
            return;
        }
        rabbitTemplate.convertAndSend(StockQueue.RESERVE, orderId);
        audit.log("audit.receipts", orderId);
    }
}
'@

    Write-RepoFile 'src/main/java/shop/receipt/AuditEvents.java' @'
package shop.receipt;

import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

@Component
public class AuditEvents {
    private final KafkaTemplate<String, String> kafkaTemplate;

    public AuditEvents(KafkaTemplate<String, String> kafkaTemplate) {
        this.kafkaTemplate = kafkaTemplate;
    }

    public void log(String topic, String text) {
        kafkaTemplate.send(topic, text);
    }
}
'@

    Write-RepoFile 'src/main/java/shop/stock/StockQueue.java' @'
package shop.stock;

import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

@Component
public class StockQueue {
    public static final String PREFIX = "stock.";
    public static final String RESERVE = PREFIX + "reserve";

    private int reserved;

    @RabbitListener(queues = RESERVE)
    public void reserve(String orderId) {
        reserved++;
    }

    @RabbitListener(queues = "orders.placed")
    public void sameNameOnRabbit(String orderId) {
        reserved--;
    }
}
'@
    Save-Commit 'Order messages'
}

# ------------------------------------------------------------------ -Events: from an event to who hears it

if ($Events) {
    $service = Get-Content -Raw -Path (Join-Path $Path 'src/main/java/shop/order/OrderService.java')
    $service = $service.Replace('import org.springframework.stereotype.Service;', "import org.springframework.context.ApplicationEventPublisher;`nimport org.springframework.stereotype.Service;")
    $service = $service.Replace('    private final DiscountPolicy discountPolicy;', "    private final DiscountPolicy discountPolicy;`n    private final ApplicationEventPublisher events;")
    $service = $service.Replace('OrderRepository repository, DiscountPolicy discountPolicy)', 'OrderRepository repository, DiscountPolicy discountPolicy, ApplicationEventPublisher events)')
    $service = $service.Replace('        this.discountPolicy = discountPolicy;', "        this.discountPolicy = discountPolicy;`n        this.events = events;")
    $service = $service.Replace('        return repository.save(order);', "        Order saved = repository.save(order);`n        events.publishEvent(new OrderPlaced(saved.getId()));`n        return saved;")
    Write-RepoFile 'src/main/java/shop/order/OrderService.java' $service.TrimEnd()
    $test = Get-Content -Raw -Path (Join-Path $Path 'src/test/java/shop/order/OrderServiceTest.java')
    $test = $test.Replace('new DiscountProperties(20)))', 'new DiscountProperties(20)), mock(ApplicationEventPublisher.class))')
    Write-RepoFile 'src/test/java/shop/order/OrderServiceTest.java' $test.Replace('import shop.discount.DiscountPolicy;', "import org.springframework.context.ApplicationEventPublisher;`nimport shop.discount.DiscountPolicy;").TrimEnd()

    Write-RepoFile 'src/main/java/shop/order/OrderPlaced.java' @'
package shop.order;

/** An order was saved. */
public record OrderPlaced(Long orderId) {
}
'@

    Write-RepoFile 'src/main/java/shop/stock/StockListener.java' @'
package shop.stock;

import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;
import shop.order.OrderPlaced;

@Component
public class StockListener {
    private final RestTemplate restTemplate;

    public StockListener(RestTemplate restTemplate) {
        this.restTemplate = restTemplate;
    }

    @EventListener
    public void reserve(OrderPlaced event) {
        restTemplate.postForObject("http://warehouse/reservations", event.orderId(), String.class);
    }
}
'@

    Write-RepoFile 'src/main/java/shop/receipt/ReceiptListener.java' @'
package shop.receipt;

import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;
import shop.order.OrderPlaced;
import shop.payment.PaymentClient;

@Component
public class ReceiptListener {
    private final PaymentClient paymentClient;

    public ReceiptListener(PaymentClient paymentClient) {
        this.paymentClient = paymentClient;
    }

    @TransactionalEventListener
    public void charge(OrderPlaced event) {
        paymentClient.charge(String.valueOf(event.orderId()));
    }
}
'@

    Write-RepoFile 'src/main/java/shop/audit/AuditListener.java' @'
package shop.audit;

import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import shop.order.OrderPlaced;

@Component
public class AuditListener {
    @Async
    @EventListener
    public void note(OrderPlaced event) {
        System.out.println("Order placed: " + event.orderId());
    }
}
'@
    Save-Commit 'Order events'
}

# The author's notes for the reviewer, as Review Buddy's Tour tab writes them (Edit Note…), committed with the branch
Write-RepoFile '.reviewbuddy/tours/feature/order-discount.json' @'
{
  "about": "Orders can take a discount code. Start at POST /orders: the discount is worked out in OrderService.placeOrder.",
  "notes": [
    {
      "file": "src/main/java/shop/order/OrderService.java",
      "member": "shop.order.OrderService#placeOrder(Order,String)",
      "label": "OrderService.placeOrder(Order, String)",
      "note": "The discount is applied before saving, so the stored total is already final. A null code means no discount."
    },
    {
      "file": "src/main/java/shop/discount/DiscountPolicy.java",
      "member": "shop.discount.DiscountPolicy#apply(BigDecimal,String)",
      "label": "DiscountPolicy.apply(BigDecimal, String)",
      "note": "Capped at discount.max-percent from application.yml, so a bad code can't make an order free."
    },
    {
      "file": "src/main/resources/application.yml",
      "label": "src/main/resources/application.yml",
      "note": "New key. 20 matches what marketing promised; 0 turns discounts off."
    }
  ]
}
'@
Save-Commit 'Tour notes for the reviewer'

# ------------------------------------------------------------------ master moves on (must NOT show up in Review Buddy)

Invoke-Git checkout -q master
Write-RepoFile 'src/main/java/shop/audit/AuditLog.java' @'
package shop.audit;

public class AuditLog {
    public void record(String event) {
        System.out.println(event);
    }
}
'@
Save-Commit 'Audit log (on master, after the feature branched)'

Invoke-Git checkout -q feature/order-discount

# ------------------------------------------------------------------ -BehindOrigin: local master older than origin/master

if ($BehindOrigin) {
    # The branch now starts from master's newest commit, as if it was made from a freshly fetched origin/master...
    Invoke-Git rebase -q master feature/order-discount
    & git init -q --bare -b master $originPath
    if ($LASTEXITCODE -ne 0) { throw "git init --bare failed" }
    Invoke-Git remote add origin $originPath
    Invoke-Git push -q -u origin master
    # ...while local master was never pulled: one commit behind origin/master, and that commit is in the branch
    Invoke-Git branch -f master master~1
}

# ------------------------------------------------------------------ IntelliJ module (not in git)

# Flows need IntelliJ to resolve calls, and the pom has no dependencies, so the repo gets its own IntelliJ module: the
# source, test and resource folders, plus the stand-ins from src/test/spring-stubs and demo-stand-ins compiled into a jar and used
# as a library, the way the real Spring jars are (so repository.save(...) resolves, to code outside the project).
# Git ignores both through .git/info/exclude: the diff, and the counts phase 1 checks, don't change.

$libDir = Join-Path $Path '.reviewbuddy-lib'
$classes = Join-Path $libDir 'classes'
New-Item -ItemType Directory -Force $classes | Out-Null
$stubFiles = Get-ChildItem -Recurse -Filter *.java (Join-Path $PSScriptRoot '..\src\test\spring-stubs'), (Join-Path $PSScriptRoot 'demo-stand-ins') | ForEach-Object FullName
& javac --release 21 -nowarn -d $classes @stubFiles
if ($LASTEXITCODE -ne 0) { throw "javac failed on the Spring stand-ins (needs a JDK 21+ on PATH)" }
& jar --create --file (Join-Path $libDir 'spring-stand-ins.jar') -C $classes .
if ($LASTEXITCODE -ne 0) { throw "jar failed on the Spring stand-ins" }
Remove-Item -Recurse -Force $classes

# The JDK on PATH names the project JDK ("25"); IntelliJ offers to set it up if it doesn't know one by that name
$jdkName = ((& javac -version 2>&1) -replace '^javac\s+', '').Split('.')[0]

Add-Content -Encoding ascii (Join-Path $Path '.git\info\exclude') "`n.idea/`nshop.iml`n.reviewbuddy-lib/"

Write-RepoFile '.idea/modules.xml' @'
<?xml version="1.0" encoding="UTF-8"?>
<project version="4">
  <component name="ProjectModuleManager">
    <modules>
      <module fileurl="file://$PROJECT_DIR$/shop.iml" filepath="$PROJECT_DIR$/shop.iml" />
    </modules>
  </component>
</project>
'@

# At the repo root: for a module file inside .idea, IntelliJ reads $MODULE_DIR$ as the project folder, not .idea
Write-RepoFile 'shop.iml' @'
<?xml version="1.0" encoding="UTF-8"?>
<module type="JAVA_MODULE" version="4">
  <component name="NewModuleRootManager" inherit-compiler-output="true">
    <exclude-output />
    <content url="file://$MODULE_DIR$">
      <sourceFolder url="file://$MODULE_DIR$/src/main/java" isTestSource="false" />
      <sourceFolder url="file://$MODULE_DIR$/src/main/resources" type="java-resource" />
      <sourceFolder url="file://$MODULE_DIR$/src/test/java" isTestSource="true" />
      <excludeFolder url="file://$MODULE_DIR$/.reviewbuddy-lib" />
    </content>
    <orderEntry type="inheritedJdk" />
    <orderEntry type="sourceFolder" forTests="false" />
    <orderEntry type="module-library">
      <library name="spring-stand-ins">
        <CLASSES>
          <root url="jar://$MODULE_DIR$/.reviewbuddy-lib/spring-stand-ins.jar!/" />
        </CLASSES>
        <JAVADOC />
        <SOURCES />
      </library>
    </orderEntry>
  </component>
</module>
'@

Write-RepoFile '.idea/misc.xml' (@'
<?xml version="1.0" encoding="UTF-8"?>
<project version="4">
  <component name="ProjectRootManager" version="2" languageLevel="JDK_25" project-jdk-name="JDK_NAME" project-jdk-type="JavaSDK">
    <output url="file://$PROJECT_DIR$/out" />
  </component>
</project>
'@).Replace('JDK_NAME', $jdkName)

# ------------------------------------------------------------------ -SecondRoot: a second git repository in the project

if ($SecondRoot) {
    $billing = Join-Path $Path 'billing'
    New-Item -ItemType Directory -Force $billing | Out-Null
    function Invoke-BillingGit {
        & git -C $billing @args
        if ($LASTEXITCODE -ne 0) { throw "git (billing) $args failed with exit code $LASTEXITCODE" }
    }
    function Write-BillingFile([string]$RelativePath, [string]$Text) {
        $full = Join-Path $billing $RelativePath
        New-Item -ItemType Directory -Force (Split-Path $full) | Out-Null
        [IO.File]::WriteAllText($full, ($Text -replace "`r`n", "`n").TrimStart("`n") + "`n", (New-Object Text.UTF8Encoding $false))
    }
    Invoke-BillingGit init -q -b master
    Invoke-BillingGit config user.name 'Review Buddy Demo'
    Invoke-BillingGit config user.email 'demo@example.invalid'
    Invoke-BillingGit config core.autocrlf false
    Invoke-BillingGit config commit.gpgsign false
    Write-BillingFile 'src/main/java/billing/Invoice.java' @'
package billing;

import java.math.BigDecimal;

public class Invoice {
    public BigDecimal total(BigDecimal net, BigDecimal taxRate) {
        return net.add(net.multiply(taxRate));
    }
}
'@
    Invoke-BillingGit add -A
    Invoke-BillingGit commit -q -m 'Invoices'
    Invoke-BillingGit checkout -q -b feature/invoice-rounding
    Write-BillingFile 'src/main/java/billing/Invoice.java' @'
package billing;

import java.math.BigDecimal;
import java.math.RoundingMode;

public class Invoice {
    public BigDecimal total(BigDecimal net, BigDecimal taxRate) {
        return net.add(net.multiply(taxRate)).setScale(2, RoundingMode.HALF_UP);
    }
}
'@
    Invoke-BillingGit add -A
    Invoke-BillingGit commit -q -m 'Round invoice totals to cents'
    # The shop repository must not see billing's files; IntelliJ learns of both repositories from vcs.xml
    Add-Content -Encoding ascii (Join-Path $Path '.git\info\exclude') "`nbilling/"
    Write-RepoFile '.idea/vcs.xml' @'
<?xml version="1.0" encoding="UTF-8"?>
<project version="4">
  <component name="VcsDirectoryMappings">
    <mapping directory="$PROJECT_DIR$" vcs="Git" />
    <mapping directory="$PROJECT_DIR$/billing" vcs="Git" />
  </component>
</project>
'@
}

$status = & git -C $Path status --porcelain
if ($status) { throw "The IntelliJ files show up in git status, they must be ignored:`n$status" }

# The branch's own commits, as the Overview header counts them: Order discounts, the parts, Tour notes
$ownCommits = [int](& git -C $Path rev-list --count --first-parent --no-merges 'master..feature/order-discount')
$expectedCommits = 2 + $(if ($ManyChanges) { $ManyParts } else { 0 }) + $(if ($Messages -or $Events) { 1 } else { 0 }) + $(if ($BehindOrigin) { 1 } else { 0 })
if ($ownCommits -ne $expectedCommits) { throw "The branch has $ownCommits commits of its own, expected $expectedCommits" }

Write-Host "Demo repo ready at $Path (feature/order-discount checked out)."
Write-Host "IntelliJ module written (.idea, shop.iml, Spring stand-ins jar); project JDK named '$jdkName'. Git ignores both."
Write-Host "Compare with:  git -C `"$Path`" diff --stat master...feature/order-discount"
if ($BehindOrigin) { Write-Host "Local master is 1 commit behind origin/master ($originPath); that commit is in the branch." }
if ($SecondRoot) { Write-Host "Second repository: $Path\billing (feature/invoice-rounding checked out), mapped in .idea\vcs.xml." }
if ($ManyChanges) {
    Write-Host ("Many changes: {0} commits of its own, {1} new catalog methods, {2} new config keys." -f $ownCommits, ($ManyParts * $ManyMethods), ($ManyParts * $ManyKeys))
}
