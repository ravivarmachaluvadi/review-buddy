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
                void broken() { orders.saveSoon(null); }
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
                @org.springframework.data.jpa.repository.query.Procedure("drop_old") long deleteByAge(int days);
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
        add("BaseDao", "public abstract class BaseDao<T> { EntityManager em; public void store(T one) { em.persist(one); } public T find(long id) { return em.find(getType(), id); } public Class<T> getType() { return null; } public java.util.List<T> getAll() { return em.createNamedQuery(\"all\").getResultList(); } public Object getSession() { return null; } }")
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

    /**
     * yudao's 43 mappers extend its own `BaseMapperX<T>`, which is a `BaseMapper<T>`, and lilishop's promotions its own service for every one of them:
     * the library's class stands one step further up.
     */
    fun testAMapperOfTheProjectsOwnForEveryEntity() {
        add("BaseMapperX", "public interface BaseMapperX<T> extends com.baomidou.mybatisplus.core.mapper.BaseMapper<T> { default T selectOne(String field, Object value) { return selectOne(null); } }")
        add("OrderMapper", "public interface OrderMapper extends BaseMapperX<Order> { }")
        add("Promotions", "public interface Promotions<T> extends com.baomidou.mybatisplus.extension.service.IService<T> { boolean saveAllOf(T one); }")
        add("OrderService", "public interface OrderService extends Promotions<Order> { }")
        // It reads items, whatever stands in its own brackets
        add("Item", "public class Item { }")
        add("Report", "public class Report<X> implements BaseMapperX<Item> { }")
        add("OrderReport", "public class OrderReport extends Report<Order> { }")
        add("Service", """
            public class Service {
                void mapper(OrderMapper orders) { orders.insert(null); orders.selectOne("name", "x"); }
                void service(OrderService orders) { orders.saveAllOf(null); orders.getById(1L); }
                void report(OrderReport orders) { orders.selectById(1L); }
            }
        """)
        check(
            "WRITES Service.mapper · OrderMapper.insert · line 3",
            "WRITES Service.service · OrderService.saveAllOf · line 4",
            "READS Service.mapper · OrderMapper.selectOne · line 3",
            "READS Service.service · OrderService.getById · line 4",
        )
        assertEquals("OrderMapper, OrderService", TableUses(project).find("orders").uses.filter { it.kind == TableUseKind.REPOSITORY }.joinToString { it.label })
    }

    /**
     * lilishop's `updateEsGoodsIndex(one)`, which each of its promotions has, only sends a message, and OpenELIS's `saveHistoryAgainst(one)` writes to
     * another table. Both stood among what writes the entity's.
     */
    fun testAMethodForEveryEntityThatDoesNothingToItsTable() {
        add("Log", "public interface Log { void saveHistory(Object one, String about); }")
        add("Store", "public interface Store<T> { void put(T one); }")
        add("BaseDao", "public interface BaseDao<T> { void insert(T one); String getTableName(); }")
        add("BaseServiceImpl", """
            import com.baomidou.mybatisplus.extension.toolkit.Db;
            public abstract class BaseServiceImpl<T> {
                Log log; Store<T> store;
                protected abstract BaseDao<T> getDao();
                protected abstract String getKind();
                public void updateIndex(T one) { log.saveHistory(one, getKind()); }
                public void saveHistory(T one) { log.saveHistory(one, getDao().getTableName()); }
                public void save(T one) { saveHistory(one); getDao().insert(one); }
                public void saveTwice(T one) { save(one); }
                public void addTo(T one) { store.put(one); }
                public void saveBoth(java.util.List<T> all) { Db.saveBatch(all); }
            }
        """)
        add("OrderServiceImpl", "public class OrderServiceImpl extends BaseServiceImpl<Order> { BaseDao<Order> dao; protected BaseDao<Order> getDao() { return dao; } protected String getKind() { return \"order\"; } }")
        add("Service", """
            public class Service {
                void nothing(OrderServiceImpl orders, Order one) { orders.updateIndex(one); orders.saveHistory(one); }
                void all(OrderServiceImpl orders, Order one) { orders.save(one); orders.saveTwice(one); orders.addTo(one); orders.saveBoth(null); }
            }
        """)
        check(
            "WRITES Service.all · OrderServiceImpl.save · line 4",
            "WRITES Service.all · OrderServiceImpl.saveTwice · line 4",
            "WRITES Service.all · OrderServiceImpl.addTo · line 4",
            "WRITES Service.all · OrderServiceImpl.saveBoth · line 4",
        )
    }

    /** The service only knows an interface of the project's own, which Spring's repository extends as well (apache/syncope's `AnyTypeDAO`). */
    fun testAnInterfaceInFrontOfTheRepository() {
        add("Ordered", "public interface Ordered { }") // not the entity: that one is the repository's business
        add("Dao", "public interface Dao<E> { java.util.Optional<? extends E> findById(Long id); E save(E one); E findByCode(String code); void refreshAll(); long countAll(int size); }")
        add("OrderDao", """
            public interface OrderDao extends Dao<Ordered> {
                java.util.List<Order> findByName(String name);
                java.util.List<Order> findSpecial();
                java.util.List<Order> findBigByName(String name);
                boolean existsBySize(int size);
                default void drop() { deleteById(1L); }
                void deleteById(Long id);
                default long count() { return 0; }
            }
        """)
        add("OrderParts", "public interface OrderParts { java.util.List<Order> findBigByName(String name); }")
        add("OrderPartsImpl", "public class OrderPartsImpl implements OrderParts { public java.util.List<Order> findBigByName(String name) { return null; } }")
        add("OrderRepo", """
            import org.springframework.data.jpa.repository.Query;
            public interface OrderRepo extends $spring<Order, Long>, OrderParts, OrderDao {
                @Override @Query("select o from Order o") java.util.List<Order> findSpecial();
                @Override boolean existsBySize(int size);
                @Override default long count() { return 0; }
            }
        """)
        add("Item", "public class Item { }")
        add("ItemDao", "public interface ItemDao extends Dao<Item> { }")
        add("Service", """
            public class Service {
                OrderDao orders;
                void add(Ordered order) { orders.save(order); orders.findSpecial(); orders.findByName(null); orders.findBigByName(null); orders.refreshAll(); orders.countAll(1); orders.count(); }
                Object get() { return orders.findById(1L); }
                void others(ItemDao items, Dao<Ordered> any) { items.save(null); any.save(null); }
            }
        """)
        add("Below", "public class Below { protected OrderDao orders; }")
        add("Lower", "public class Lower extends Below { long run() { orders.save(null); return 1; } }")
        check(
            "WRITES Lower.run · OrderDao.save · line 2",
            "WRITES OrderDao.drop · OrderDao.deleteById · line 7",
            "WRITES Service.add · OrderDao.save · line 4",
            "READS Dao.findByCode · query by its name · line 2",
            "READS OrderDao.findByName · query by its name · line 3",
            "READS OrderRepo.existsBySize · query by its name · line 5",
            "READS OrderRepo.findSpecial · @Query · line 4",
            "READS Service.get · OrderDao.findById · line 5",
        )
    }

    /** `save(one)` in that interface can be the one a static import brings, though the repository has a `save` too. */
    fun testAnImportedMethodInAnInterfaceInFront() {
        add("Saver", "public class Saver { public static void save(Object one) { } }")
        add("OrderDao", "import static shop.Saver.save;\npublic interface OrderDao { void deleteById(Long id); default void keep(Order one) { save(one); deleteById(1L); } }")
        add("OrderRepo", "public interface OrderRepo extends $spring<Order, Long>, OrderDao { }")
        check("WRITES OrderDao.keep · OrderDao.deleteById · line 3")
    }

    /** Spring Data's class behind the repository has a `save`, so it answers one that only the project declares; a query or code of the project's comes first. */
    fun testMethodsOfTheLibraryDeclaredByTheProject() {
        val repository = "org.springframework.data.repository.Repository"
        add("OrderDao", "public interface OrderDao { Order save(Order one); Order findById(Long id); long count(); void deleteAll(); }")
        add("OrderParts", "public interface OrderParts { Order findById(Long id); }")
        add("OrderPartsImpl", "public class OrderPartsImpl implements OrderParts { public Order findById(Long id) { return null; } }")
        add("OrderRepo", "import org.springframework.data.jpa.repository.Query; public interface OrderRepo extends $repository<Order, Long>, OrderParts, OrderDao { @Override @Query(\"select count(o) from Order o\") long count(); }")
        add("Few", "public interface Few extends $repository<Order, Long> { java.util.Optional<Order> findById(Long id); void delete(Order one); Order findByName(String name); Order findOne(Long id, String name); default Order findByName(Order like) { return like; } }")
        add("Service", """
            public class Service {
                void door(OrderDao dao) { dao.save(null); dao.findById(1L); dao.count(); dao.deleteAll(); }
                void itself(OrderRepo repo) { repo.save(null); repo.findById(1L); repo.count(); repo.deleteAll(); }
                void few(Few few) { few.findById(1L); few.delete(null); few.findByName("x"); few.findOne(1L, "x"); }
            }
        """)
        check(
            "WRITES Service.door · OrderDao.save · line 3",
            "WRITES Service.door · OrderDao.deleteAll · line 3",
            "WRITES Service.few · Few.delete · line 5",
            "WRITES Service.itself · OrderRepo.save · line 4",
            "WRITES Service.itself · OrderRepo.deleteAll · line 4",
            "READS Few.findByName · query by its name · line 2",
            "READS OrderRepo.count · @Query · line 2",
            "READS Service.few · Few.findById · line 5",
        )
    }

    /** The project's class behind every repository knows no entity: who calls it does. */
    fun testAClassOfTheProjectBehindEveryRepository() {
        add("BaseRepo", "public class BaseRepo<T, ID> extends org.springframework.data.jpa.repository.support.SimpleJpaRepository<T, ID> { @Override public <S extends T> S save(S one) { return super.save(one); } }")
        add("OrderDao", "public interface OrderDao { Order save(Order one); }")
        add("OrderRepo", "public interface OrderRepo extends $spring<Order, Long>, OrderDao { }")
        add("PlainRepo", "public interface PlainRepo extends $spring<Order, Long> { }")
        add("Service", "public class Service {\n  void run(PlainRepo orders) { orders.save(null); }\n  void door(OrderDao dao) { dao.save(null); }\n}")
        check("WRITES Service.door · OrderDao.save · line 4", "WRITES Service.run · PlainRepo.save · line 3")
    }

    /** Spring compares names and types: the service may know the part by an interface that the part knows nothing of. */
    fun testAPartKnownByAnotherInterface() {
        add("OrderParts", "public interface OrderParts { java.util.List<Order> findSpecialBySize(int size); }")
        add("OrderPartsImpl", "public class OrderPartsImpl implements OrderParts { public java.util.List<Order> findSpecialBySize(int size) { return null; } }")
        add("Orders", "public interface Orders { java.util.List<Order> findSpecialBySize(int size); java.util.List<Order> findSpecialBySize(String size); }")
        add("OrderRepository", "public interface OrderRepository extends $spring<Order, Long>, OrderParts, Orders { }")
        assertEquals("READS Orders.findSpecialBySize · query by its name · line 2", calls().joinToString("\n"))
    }

    /**
     * ls1intum/Artemis: its own class behind every repository has `findByIdElseThrow(id)`, so Spring Data makes no query of that name, and
     * `getValueElseThrow(optional)`, which only takes the value out. Each stood at every table.
     */
    fun testWhatTheClassBehindEveryRepositoryAdds() {
        add("Finder", "public class Finder { jakarta.persistence.EntityManager em; <T> T one(Class<T> type, String key) { return em.find(type, key); } static String upper(String key) { return key.toUpperCase(); } }")
        add("Own", "public interface Own<T, ID> { T findByIdOrThrow(ID id); T findByKeyOrThrow(String key); String getKey(T one); T findByCodeOrThrow(String code); T getOrThrow(java.util.Optional<T> one); T getSame(T one); }")
        add("BaseRepo", """
            public class BaseRepo<T, ID> extends org.springframework.data.jpa.repository.support.SimpleJpaRepository<T, ID> implements Own<T, ID> {
                jakarta.persistence.EntityManager em; Class<T> type;
                public T findByIdOrThrow(ID id) { return getOrThrow(findById(id)); }
                public T findByCodeOrThrow(String code) { return em.find(type, code); }
                public T findByKeyOrThrow(String key) { return new Finder().one(type, key); }
                public String getKey(T one) { return Finder.upper(one.toString()); }
                public T getOrThrow(java.util.Optional<T> one) { return one.orElseThrow(() -> new IllegalStateException(getClass().getName())); }
                public T getSame(T one) { return one == null ? getSame(one) : one; }
            }
        """)
        add("AnyRepo", """
            public interface AnyRepo<T, ID> extends $spring<T, ID>, Own<T, ID> {
                default T findByIdTwice(ID id) { findByIdOrThrow(id); return findByIdOrThrow(id); }
                default java.util.List<T> getAsList(T one) { return java.util.List.of(getSame(one)); }
            }
        """)
        add("Orders", "public interface Orders { Order findByIdOrThrow(Long id); }")
        add("OrderRepo", "public interface OrderRepo extends AnyRepo<Order, Long>, Orders { Order findByName(String name); default Order findByNameOrThrow(String name) { return getOrThrow(java.util.Optional.of(findByName(name))); } }")
        add("Service", """
            public class Service {
                Order one(OrderRepo orders, java.util.Optional<Order> found) { orders.getOrThrow(found); orders.getAsList(null); return orders.getSame(null); }
                Order two(OrderRepo orders) { return orders.findByIdOrThrow(1L); }
                Order three(OrderRepo orders) { return orders.findByCodeOrThrow("a"); }
                Order four(OrderRepo orders) { return orders.findByIdTwice(1L); }
                Order five(OrderRepo orders) { orders.getKey(null); return orders.findByKeyOrThrow("a"); }
                Order six(Orders orders) { return orders.findByIdOrThrow(1L); }
            }
        """)
        check(
            "READS OrderRepo.findByName · query by its name · line 2",
            "READS Service.five · OrderRepo.findByKeyOrThrow · line 7",
            "READS Service.four · OrderRepo.findByIdTwice · line 6",
            "READS Service.six · Orders.findByIdOrThrow · line 8",
            "READS Service.three · OrderRepo.findByCodeOrThrow · line 5",
            "READS Service.two · OrderRepo.findByIdOrThrow · line 4",
        )
    }

    /**
     * What a hand-written part of the repository answers is a place of its own: its `merge` writes, not the call that leads there. A part that has
     * the repository's own name answers with every method it has, also with one no interface of the project's says.
     */
    fun testAPartThatReplacesOneOfTheLibrarys() {
        add("OrderParts", "public interface OrderParts { <S extends Order> S save(S one); }")
        add("OrderPartsImpl", "public class OrderPartsImpl implements OrderParts { jakarta.persistence.EntityManager em; public <S extends Order> S save(S one) { return em.merge(one); } }")
        add("OrderRepo", "public interface OrderRepo extends $spring<Order, Long>, OrderParts { }")
        add("Late", "public interface Late { void late(); }")
        add("LateRepoImpl", "public class LateRepoImpl implements Late { jakarta.persistence.EntityManager em; public void late() { } public <S extends Order> S save(S one) { return em.merge(one); } }")
        add("LateRepo", "public interface LateRepo extends $spring<Order, Long>, Late { }")
        add("Service", "public class Service { void run(OrderRepo orders, LateRepo late, Order one) { orders.save(one); late.save(one); } }")
        check("WRITES LateRepoImpl.save · EntityManager.merge · line 2", "WRITES OrderPartsImpl.save · EntityManager.merge · line 2")
    }

    /** MyBatis-Plus answers what repeats one of its own; for `delete` there has to be a statement in the mapper's XML, which is a place of its own. */
    fun testMethodsOfMyBatisPlusDeclaredByTheProject() {
        val library = "com.baomidou.mybatisplus.extension.service.IService"
        add("Orders", "public interface Orders { boolean save(Order one); void delete(Order one); Class<Order> getEntityClass(); }")
        add("OrderService", "public interface OrderService extends $library<Order>, Orders { }")
        add("OwnService", "public interface OwnService extends $library<Order> { boolean save(Order one); }")
        add("SqlService", "import org.apache.ibatis.annotations.Insert;\npublic interface SqlService extends $library<Order> {\n  @Insert(\"insert into orders values (1)\") boolean save(Order one); }")
        add("Api", "public class Api {\n  void door(Orders orders) { orders.save(null); orders.delete(null); orders.getEntityClass(); }\n  void itself(OwnService own) { own.save(null); }\n  void sql(SqlService own) { own.save(null); }\n}")
        check(
            "WRITES Api.door · Orders.save · line 3",
            "WRITES Api.itself · OwnService.save · line 4",
            "WRITES SqlService.save · @Insert · line 4",
        )
    }

    /** cloudstack's `createSearchBuilder()` stood 854 times among what writes: it only prepares a query. */
    fun testWhatIsOnlyMadeIsntWritten() {
        add("Search", "public class Search<T> { }")
        add("Dao", "public class Dao<T> { EntityManager em; public Search<T> createSearch() { em.getCriteriaBuilder(); return null; } public T createForUpdate(Long id) { em.clear(); return null; } public T create(Object from) { return em.merge(from); } public T createIfNew(T one) { return em.merge(one); } }")
        add("OrderDao", "public class OrderDao extends Dao<Order> { }")
        add("Service", "public class Service {\n  void a(OrderDao dao) { dao.createSearch(); dao.createForUpdate(1L); }\n  void b(OrderDao dao, Order one) { dao.create(1L); dao.createIfNew(one); java.util.stream.Stream.of(one).map(dao::createIfNew); }\n}")
        check(
            "WRITES Service.b · OrderDao.create · line 4",
            "WRITES Service.b · OrderDao.createIfNew · line 4",
        )
    }

    /** hawkbit's `getAccessController()` gives an `Optional<AccessController<Target>>`, which holds no row. */
    fun testWhatIsOnlyForTheEntityIsntRead() {
        add("Rights", "public class Rights<T> { }")
        add("Pages", "public class Pages<T> { }")
        add("Dao", "public class Dao<T> { EntityManager em; public java.util.Optional<Rights<T>> getRights() { em.clear(); return null; } public Pages<T> getPage(int at) { return em.find(Pages.class, at); } public java.util.List<T> getAll() { return em.createNamedQuery(\"all\").getResultList(); } public Dao<T> getDao() { return this; } }")
        add("OrderDao", "public class OrderDao extends Dao<Order> { }")
        add("Service", "public class Service {\n  void a(OrderDao dao) { dao.getRights(); dao.getDao(); dao.getPage(1); dao.getAll(); }\n}")
        check(
            "READS Service.a · OrderDao.getPage · line 3",
            "READS Service.a · OrderDao.getAll · line 3",
        )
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
                void add(Order order) { em.persist(order); em.detach(order); em.persist(order); }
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

    /** The service knows only the interface below it, whose name says nothing of the one the entity stands in. */
    fun testARepositoryBelowAnother() {
        add("Orders", "public interface Orders extends $spring<Order, Long> { Order findByName(String name); }")
        add("BigOnes", "public interface BigOnes extends Orders { }")
        add("Service", "public class Service { void run(BigOnes some) { some.count(); } }")
        check("READS Orders.findByName · query by its name · line 2", "READS Service.run · BigOnes.count · line 2")
    }

    /** The project's own above all repositories: which table a method of it reads, only the repositories below say. */
    fun testWhatARepositoryHasFromTheProjectsBase() {
        add("Based", "public interface Based<T> extends $spring<T, Long>, java.io.Serializable { T findByCode(String code); }")
        add("Orders", "public interface Orders extends Based<Order> { }")
        add("Item", "public class Item { }")
        add("Items", "public interface Items extends Based<Item> { }")
        add("Service", "public class Service { void run(Orders some, Items others) { some.findByCode(null); others.findByCode(null); others.count(); } }")
        check("READS Based.findByCode · query by its name · line 2", "READS Service.run · Orders.findByCode · line 2")
    }

    /** All of these are rows of one table: JPA keeps an entity's children there unless it is told otherwise. */
    fun testAnEntityBelowAnother() {
        add("BigOrder", "@jakarta.persistence.Entity public class BigOrder extends Order { }")
        add("Orders", "public interface Orders<T extends Order> extends $spring<T, Long> { }")
        add("BigOrders", "public interface BigOrders extends Orders<BigOrder> { }")
        add("Bigs", "public interface Bigs extends $spring<BigOrder, Long> { }")
        add("Service", "public class Service { void run(BigOrders some) { some.count(); } void go(Bigs some) { some.findAll(); } void all(Orders<?> some) { some.deleteById(1L); } }")
        check("WRITES Service.all · Orders.deleteById · line 2", "READS Service.go · Bigs.findAll · line 2", "READS Service.run · BigOrders.count · line 2")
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
