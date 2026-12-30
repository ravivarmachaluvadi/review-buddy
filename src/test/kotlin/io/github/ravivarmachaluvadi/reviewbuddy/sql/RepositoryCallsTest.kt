package io.github.ravivarmachaluvadi.reviewbuddy.sql

import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SpringStubs

/** Phase 8e: who writes or reads a table where no query is written, but `orders.save(order)`. */
class RepositoryCallsTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private fun add(name: String, code: String) = myFixture.addFileToProject("shop/$name.java", "package shop;\n${code.trimIndent()}")

    /** "WRITES OrderService.place · OrderRepository.save · line 4", without the entity and the repository themselves. */
    private fun calls(table: String = "orders") = TableUses(project).find(table).uses.filter { it.kind == TableUseKind.WRITES || it.kind == TableUseKind.READS }.map { "${it.kind} ${it.label} · ${it.how} · line ${it.line + 1}" }

    private fun check(vararg expected: String) = assertEquals(expected.joinToString("\n"), calls().joinToString("\n"))

    private val spring = "org.springframework.data.jpa.repository.JpaRepository"

    override fun setUp() {
        super.setUp()
        add("Order", "@jakarta.persistence.Entity @jakarta.persistence.Table(name = \"orders\") public class Order { @jakarta.persistence.Id Long id; String name; }")
    }

    /** The service never says `Order`: only the repository's own file does. */
    fun testCallsOfWhatEveryRepositoryHas() {
        add("OrderRepository", "public interface OrderRepository extends $spring<Order, Long> { }")
        add("OrderService", """
            public class OrderService {
                OrderRepository orders;
                void clean(long id) { orders.deleteById(id); orders.deleteById(id + 1); orders.flush(); }
                void clean(java.util.List<Long> ids) { ids.forEach(orders::deleteById); }
                long many() { return orders.count(); }
                boolean same() { return orders.equals(null) || orders.toString() == null; }
            }
        """)
        add("Places", "public class Places { void place(OrderRepository to, Order order) { if (order != null) (to).save(order); to.findById(1L); } }")
        myFixture.addFileToProject("src/test/java/shop/OrderTest.java", "package shop; class OrderTest { void test(OrderRepository orders) { orders.count(); } }")
        check(
            "WRITES OrderService.clean · OrderRepository.deleteById · line 4",
            "WRITES OrderService.clean · OrderRepository.deleteById · line 5",
            "WRITES Places.place · OrderRepository.save · line 2",
            "READS OrderService.many · OrderRepository.count · line 6",
            "READS Places.place · OrderRepository.findById · line 2",
        )
    }

    /** Spring Data makes the query of the method's name. */
    fun testQueriesByTheirName() {
        add("OrderParts", "public interface OrderParts { java.util.List<Order> findSpecialBySize(int size); }")
        add("OrderPartsImpl", "public class OrderPartsImpl implements OrderParts { public java.util.List<Order> findSpecialBySize(int size) { return null; } }")
        add("OrderRepository", """
            import org.springframework.data.jpa.repository.Query;
            public interface OrderRepository extends $spring<Order, Long>, OrderParts {
                java.util.List<Order> findTop3ByNameOrderById(String name);
                boolean existsByName(String name);
                long deleteByName(String name);
                @Query("select o from Order o") java.util.List<Order> findAllByHand();
                @Override java.util.Optional<Order> findById(Long id);
                default Order getByNameOrFail(String name) { return findTop3ByNameOrderById(name).get(0); }
                byte[] getBytes();
            }
        """)
        add("OrderService", "public class OrderService { void run(OrderRepository orders) { orders.findTop3ByNameOrderById(null); orders.findAllByHand(); orders.findSpecialBySize(1); orders.getByNameOrFail(null); orders.findById(1L); } }")
        check(
            "WRITES OrderRepository.deleteByName · query by its name · line 6",
            "READS OrderRepository.existsByName · query by its name · line 5",
            "READS OrderRepository.findAllByHand · @Query · line 7",
            "READS OrderRepository.findTop3ByNameOrderById · query by its name · line 4",
            "READS OrderService.run · OrderRepository.findById · line 2",
        )
    }

    /** MyBatis-Plus: a service is one too, and has the mapper as `baseMapper`. */
    fun testMyBatisPlus() {
        add("OrderMapper", "public interface OrderMapper extends com.baomidou.mybatisplus.core.mapper.BaseMapper<Order> { }")
        add("IOrderService", "public interface IOrderService extends com.baomidou.mybatisplus.extension.service.IService<Order> { void saveMain(Order order); }")
        add("OrderServiceImpl", """
            public class OrderServiceImpl extends com.baomidou.mybatisplus.extension.service.impl.ServiceImpl<OrderMapper, Order> implements IOrderService {
                public void saveMain(Order order) { save(order); this.getById(1L); }
                public boolean save(Order order) { return super.save(order); }
            }
        """)
        add("OrderController", "public class OrderController { IOrderService orders; void add(Order order) { orders.save(order); orders.saveMain(order); } }")
        check(
            "WRITES OrderController.add · IOrderService.save · line 2",
            "WRITES OrderServiceImpl.save · OrderServiceImpl.save · line 4",
            "READS OrderServiceImpl.saveMain · OrderServiceImpl.getById · line 3",
        )
    }

    /** The project's own base class for every entity. Which one it is for, only its children say. */
    fun testABaseClassOfTheProject() {
        add("BaseDao", "public abstract class BaseDao<T> { EntityManager em; public void store(T one) { em.persist(one); } public T find(long id) { return null; } public Class<T> getType() { return null; } public java.util.List<T> getAll() { return null; } public Object getSession() { return null; } }")
        add("Item", "public class Item { }")
        add("ItemDao", "public class ItemDao extends BaseDao<Item> { }")
        add("OrderDao", "public class OrderDao extends BaseDao<Order> { public void updateOwn(Order order) { } }")
        add("SpecialDao", "public class SpecialDao extends OrderDao { }")
        add("Service", """
            public class Service {
                void one(OrderDao dao, Order order) { dao.store(order); dao.updateOwn(order); dao.getType(); dao.getSession(); }
                void two(ItemDao dao) { dao.store(null); dao.find(1); }
                void three(SpecialDao dao) { dao.getAll(); }
                <D extends OrderDao> void four(D dao) { dao.find(1); }
            }
        """)
        check("WRITES Service.one · OrderDao.store · line 3", "READS Service.four · OrderDao.find · line 6", "READS Service.three · SpecialDao.getAll · line 5")
    }

    /** `orders` comes from the class above, which alone names its type. */
    fun testAFieldFromAbove() {
        add("OrderRepository", "public interface OrderRepository extends $spring<Order, Long> { }")
        add("Base", "public class Base { protected OrderRepository orders; private OrderRepository own; protected OrderRepository all() { return orders; } }")
        add("Child", "public class Child extends Base { void run() { orders.findAll(); } }")
        add("Other", "public class Other extends Base { void run() { all().deleteById(1L); } Object kept = all().count(); }")
        check("WRITES Other.run · OrderRepository.deleteById · line 2", "READS Child.run · OrderRepository.findAll · line 2", "READS Other.kept · OrderRepository.count · line 2")
    }

    /** JPA and Hibernate by hand, and JPA's queries made of objects. */
    fun testTheEntityManager() {
        add("Kept", """
            import jakarta.persistence.*;
            import org.hibernate.Session;
            public class Kept {
                EntityManager em; Session session; java.util.Map<Class<?>, Object> session2;
                void add(Order order) { em.persist(order); em.detach(order); }
                Order get(long id) { return em.find(Order.class, id); }
                void all(java.util.List<Order> some) { session.saveAll(some); em.createQuery("x", Order.class); session2.get(Order.class); }
                void other(Item item) { em.persist(item); em.find(Item.class, 1); }
                void criteria(CriteriaQuery<Order> all, CriteriaDelete<Order> gone) { all.from(Order.class); gone.from(Order.class); }
            }
        """)
        check(
            "WRITES Kept.add · EntityManager.persist · line 6",
            "WRITES Kept.all · Session.saveAll · line 8",
            "WRITES Kept.criteria · CriteriaDelete.from · line 10",
            "READS Kept.criteria · CriteriaQuery.from · line 10",
            "READS Kept.get · EntityManager.find · line 7",
        )
    }

    /** Spring Data isn't loaded: the method's name is all there is. */
    fun testWithoutTheLibrary() {
        add("OrderRepository", "import org.nowhere.JpaRepository; public interface OrderRepository extends JpaRepository<Order, Long> { Order findByName(String name); }")
        add("Service", "public class Service { void run(OrderRepository orders, Order order) { orders.save(order); orders.findByName(null); orders.flush(); } }")
        check("WRITES Service.run · OrderRepository.save · line 2")
    }

    fun testTheLimitOfFiles() {
        add("OrderRepository", "public interface OrderRepository extends $spring<Order, Long> { }")
        (1..6).forEach { add("S$it", "public class S$it { void run(OrderRepository orders) { orders.count(); } }") }
        val all = TableUses(project).find("orders")
        assertEquals(8 to 8, all.files to all.read)
        val some = TableUses(project, mostFiles = 4).find("orders")
        assertEquals("the repository and three of six", 3, some.uses.count { it.kind == TableUseKind.READS })
        assertEquals(8 to 5, some.files to some.read)
    }
}
