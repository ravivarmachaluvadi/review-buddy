package io.github.ravivarmachaluvadi.reviewbuddy.sql

import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SpringStubs

/** Phase 8e: every place in the project's main code that uses a table ([TableUses]). */
class TableUsesTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private fun add(path: String, code: String) = myFixture.addFileToProject(path, code.trimIndent())

    /** "WRITES @Query OrderRepository.reset · line 4", lines from 1. */
    private fun uses(table: String): List<String> = TableUses(project).find(table).uses.map { "${it.kind} ${it.how} ${it.label} · line ${it.line + 1}" }

    private fun check(table: String, vararg expected: String) = assertEquals(expected.joinToString("\n"), uses(table).joinToString("\n"))

    private val entity = """
        package shop;
        import jakarta.persistence.*;
        @Entity
        @Table(name = "orders")
        public class Order { @Id Long id; }
    """

    /** JPA's queries name the class, native ones the table; `#{#entityName}` is the class the repository is for. */
    fun testAnEntityItsRepositoryAndItsQueries() {
        add("shop/Order.java", entity)
        add("shop/OrderRepository.java", """
            package shop;
            import org.springframework.data.jpa.repository.*;
            public interface OrderRepository extends JpaRepository<Order, Long> {
                @Query("select o from Order o where o.state = :state") java.util.List<Order> open(String state);
                @Query(value = "update orders set n = 1", nativeQuery = true) void reset();
                @Query("delete from #{#entityName} e where e.id = 1") void purge();
                @Query("select i from Item i where i.name = 'Order'") Object items();
                @Query(value = "select 1 from Order", nativeQuery = true) Object native1();
                Order findByName(String name);
            }
        """)
        add("shop/ItemRepository.java", "package shop; public interface ItemRepository extends org.springframework.data.jpa.repository.JpaRepository<Item, Order> { }")
        check(
            "orders",
            "WRITES @Query OrderRepository.purge · line 6",
            "WRITES @Query OrderRepository.reset · line 5",
            "READS @Query OrderRepository.open · line 4",
            "ENTITY @Entity Order · line 5",
            "REPOSITORY JpaRepository OrderRepository · line 3",
        )
        assertEquals("whatever the case, with quotes", uses("orders"), uses("`ORDERS`"))
        assertEquals(listOf("OrderRepository.reset"), TableUses(project).find("orders").uses.filter { it.line == 4 && it.method != null }.map { it.method!!.display })
    }

    /** syncope names 84 of its 85 tables this way. */
    fun testANameInAConstant() {
        add("shop/Realm.java", "package shop;\nimport jakarta.persistence.*;\n@Entity\n@Table(name = Realm.TABLE)\npublic class Realm {\n    public static final String TABLE = \"SyncopeRealm\";\n}")
        add("shop/RealmDao.java", """
            package shop;
            public class RealmDao {
                private static final String BY_NAME = "SELECT id FROM " + Realm.TABLE + " WHERE name = ?";
                void clear() { jdbc.update("DELETE FROM " + Realm.TABLE); }
                void find() { jdbc.query(BY_NAME); }
            }
        """)
        check(
            "syncoperealm",
            "WRITES SQL in a string RealmDao.clear · line 4",
            "READS SQL in a string RealmDao.BY_NAME · line 3",
            "ENTITY @Entity Realm · line 5",
        )
    }

    /** Without a name Spring Boot makes `telephone_number` of `TelephoneNumber`, and JPA alone `TelephoneNumber`. */
    fun testAnEntityWithoutAName() {
        add("shop/TelephoneNumber.java", "package shop; @jakarta.persistence.Entity public class TelephoneNumber { }")
        add("shop/Renamed.java", "package shop; @jakarta.persistence.Entity(name = \"CallList\") public class Renamed { }")
        check("telephone_number", "ENTITY @Entity TelephoneNumber · line 1")
        check("TelephoneNumber", "ENTITY @Entity TelephoneNumber · line 1")
        check("call_list", "ENTITY @Entity Renamed · line 1")
        check("renamed")
    }

    /** A class below another entity is in that one's table, unless each has its own. */
    fun testEntitiesBelowAnother() {
        add("shop/Pay.java", "package shop; import jakarta.persistence.*; @Entity @Table(name = \"pays\") public class Pay { }")
        add("shop/CardPay.java", "package shop; import jakarta.persistence.*; @Entity public class CardPay extends Pay { }")
        add("shop/Doc.java", "package shop; import jakarta.persistence.*; @Entity @Inheritance(strategy = InheritanceType.JOINED) @Table(name = \"docs\") public class Doc { }")
        add("shop/BillDoc.java", "package shop; import jakarta.persistence.*; @Entity public class BillDoc extends Doc { }")
        add("shop/Base.java", "package shop; import jakarta.persistence.*; @MappedSuperclass public class Base { }")
        add("shop/Own.java", "package shop; import jakarta.persistence.*; @Entity public class Own extends Base { }")
        check("pays", "ENTITY @Entity CardPay · line 1", "ENTITY @Entity Pay · line 1")
        check("docs", "ENTITY @Entity Doc · line 1")
        check("bill_doc", "ENTITY @Entity BillDoc · line 1")
        check("own", "ENTITY @Entity Own · line 1")
        check("base")
    }

    /** Tables without a class of their own. */
    fun testJoinTables() {
        add("shop/User.java", """
            package shop;
            import jakarta.persistence.*;
            @Entity @Table(name = "users") @SecondaryTables({@SecondaryTable(name = "user_details"), @SecondaryTable(schema = "x", name = "user_more")})
            public class User {
                @ManyToMany @JoinTable(name = "user_roles", joinColumns = @JoinColumn(name = "user_id")) java.util.Set<Role> roles;
                @ElementCollection
                @CollectionTable(name = "user_tags") java.util.Set<String> getTags() { return null; }
            }
        """)
        add("shop/UserRepository.java", "package shop; public interface UserRepository extends org.springframework.data.jpa.repository.JpaRepository<User, Long> { }")
        check("user_roles", "ENTITY @JoinTable User.roles · line 5")
        check("user_tags", "ENTITY @CollectionTable User.getTags · line 7")
        check("user_details", "ENTITY @SecondaryTable User · line 3")
        check("x.user_more", "ENTITY @SecondaryTable User · line 3")
        check("y.user_more")
    }

    fun testMybatisPlus() {
        add("shop/Alert.java", "package shop; import com.baomidou.mybatisplus.annotation.*; @TableName(\"t_alert\") public class Alert { }")
        add("shop/AlertMapper.java", "package shop; public interface AlertMapper extends com.baomidou.mybatisplus.core.mapper.BaseMapper<Alert> { }")
        add("shop/AlertService.java", "package shop; public class AlertService extends com.baomidou.mybatisplus.extension.service.impl.ServiceImpl<AlertMapper, Alert> { }")
        add("shop/PlainNote.java", "package shop; public class PlainNote { }")
        add("shop/PlainNoteMapper.java", "package shop; public interface PlainNoteMapper extends com.baomidou.mybatisplus.core.mapper.BaseMapper<PlainNote> { }")
        add("shop/AlertCopy.java", "package shop; public interface AlertCopy extends EntityMapper<AlertDto, Alert>, java.util.Comparator<Alert> { }")
        check("t_alert", "ENTITY @TableName Alert · line 1", "REPOSITORY BaseMapper AlertMapper · line 1", "REPOSITORY ServiceImpl AlertService · line 1")
        check("plain_note", "ENTITY BaseMapper PlainNote · line 1", "REPOSITORY BaseMapper PlainNoteMapper · line 1")
    }

    fun testMapperFilesAndMappersInJava() {
        add("mapper/OrderMapper.xml", """
            <mapper namespace="shop.OrderMapper">
                <sql id="t">orders</sql>
                <select id="find">select * from <include refid="t"/> where id = #{id}</select>
                <insert id="copy">insert into archive select * from ORDERS</insert>
                <delete id="drop" databaseId="oracle">delete from sales.orders</delete>
                <select id="other">select orders from items</select>
            </mapper>
        """)
        add("other/orders.xml", "<beans><bean id=\"orders\"/></beans>")
        add("shop/OrderMapper.java", """
            package shop;
            import org.apache.ibatis.annotations.*;
            public interface OrderMapper {
                Object find(long id);
                @Select({"<script>", "select * from orders o", "<if test='x != null'> join items i on i.id = o.id</if>", "</script>"}) Object all();
                @Update("update items set n = 1 where id < 5") int items();
            }
        """)
        check(
            "orders",
            "WRITES mapper XML OrderMapper: delete drop (oracle) · line 5",
            "READS @Select OrderMapper.all · line 5",
            "READS mapper XML OrderMapper: insert copy · line 4",
            "READS mapper XML OrderMapper: select find · line 3",
        )
        val found = TableUses(project).find("orders").uses
        assertEquals("OrderMapper.find", found.single { it.label.endsWith("select find") }.method!!.display)
        assertNull("no such method in the interface", found.single { it.label.endsWith("insert copy") }.method)
        assertEquals("sales.orders", found.first().table)
        check("items", "WRITES @Update OrderMapper.items · line 6", "READS @Select OrderMapper.all · line 5", "READS mapper XML OrderMapper: select other · line 6")
    }

    /** SQL in the code's texts: over lines, in pieces, with constants and formats. */
    fun testSqlInTexts() {
        add("shop/Tables.java", "package shop; public interface Tables { String ORDERS = \"orders\"; String BY_ID = \"select * from orders where id = ?\"; }")
        add("shop/Dao.java", """
            package shop;
            public class Dao {
                private final String table = "orders";
                void lines() { jdbc.query("select o.id, " +
                    "o.name " +
                    "from orders o"); }
                void pieces(StringBuilder sql) { sql.append("select * "); sql.append(" from orders o "); sql.append(" where 1 = 1"); }
                void constant() { jdbc.update("update " + Tables.ORDERS + " set n = 1"); }
                void format() { jdbc.update(String.format("insert into %s (id) select %d from %s", Tables.ORDERS, 5, "items")); }
                void formatted() { jdbc.query("select * from %s".formatted(table)); }
                void block() { jdbc.query(${"\"\"\""}
                    select *
                    from orders
                    ${"\"\"\""}); }
                void lambda() { run(() -> jdbc.query("select 1 from orders")); }
                void unknown(String t) { jdbc.query("select * from " + t); }
                void people() { log.info("Update orders failed"); log.info("5 rows removed from orders"); String orders = "orders"; }
            }
        """)
        check(
            "orders",
            "WRITES SQL in a string Dao.constant · line 8",
            "WRITES SQL in a string Dao.format · line 9",
            "READS SQL in a string Dao.block · line 11",
            "READS SQL in a string Dao.formatted · line 10",
            "READS SQL in a string Dao.lambda · line 15",
            "READS SQL in a string Dao.lines · line 4",
            "READS SQL in a string Dao.pieces · line 7",
            "READS SQL in a string Tables.BY_ID · line 1",
        )
        check("items", "READS SQL in a string Dao.format · line 9")
    }

    /** `join loan.client c` reads the clients' table: the query names only the field. In the last ones `l.client` is the loan's own key. */
    fun testAQueryThatGoesThroughFields() {
        add("shop/Client.java", "package shop; import jakarta.persistence.*;\n@Entity @Table(name = \"m_client\") public class Client { @Id Long id; String name; @ManyToOne Office office; @OneToMany java.util.List<Loan> loans; }")
        add("shop/Office.java", "package shop; import jakarta.persistence.*;\n@Entity @Table(name = \"m_office\") public class Office { @Id Long id; String city; }")
        add("shop/Party.java", "package shop; import jakarta.persistence.*;\n@MappedSuperclass public class Party { @ManyToOne protected Client client; }")
        add("shop/Loan.java", "package shop; import jakarta.persistence.*;\n@Entity @Table(name = \"m_loan\") public class Loan extends Party { @Id Long id; }")
        add("shop/LoanRepository.java", """
            package shop;
            import org.springframework.data.jpa.repository.Query;
            public interface LoanRepository extends org.springframework.data.jpa.repository.JpaRepository<Loan, Long> {
                @Query("select co.id from Loan loan left join loan.client c left join c.office co where loan.id = 1") Long joined();
                @Query("select l from Loan l where l.client.office.city = 'x'") Object implied();
                @Query("select l from Loan l where l.client = :who and l.client.id > 5") Object key();
                @Query(value = "select l.id from m_loan l where l.client.office.city = 'x'", nativeQuery = true) Object native1();
            }
        """)
        add("shop/Dao.java", "package shop; class Dao { void all() { em.createQuery(\"select c from shop.Office o, shop.Client c join c.loans l where o.city = c.name\"); } }")
        check("m_client", "READS SQL in a string Dao.all · line 1", "READS @Query LoanRepository.implied · line 5", "READS @Query LoanRepository.joined · line 4", "ENTITY @Entity Client · line 2")
        check("m_office", "READS SQL in a string Dao.all · line 1", "READS @Query LoanRepository.implied · line 5", "READS @Query LoanRepository.joined · line 4", "ENTITY @Entity Office · line 2")
    }

    /** The pieces that aren't known before the code runs: one with a choice in it, one that goes on after the name, one that is part of it. */
    fun testPiecesBetweenTexts() {
        add("shop/Dao.java", """
            package shop;
            public class Dao {
                void choice(boolean all) { jdbc.query("select * from a where n in (" + (all ? "select n from orders" : "select n from items") + ")"); }
                void goesOn(String where) { jdbc.query("select * from orders" + where + " order by n"); }
                void partOfIt(int year) { jdbc.query("select * from orders" + year); }
            }
        """)
        check("orders", "READS SQL in a string Dao.choice · line 3", "READS SQL in a string Dao.goesOn · line 4")
        check("items", "READS SQL in a string Dao.choice · line 3")
    }

    /** With a limit, those that can say something about the table are read before those that only have the word. */
    fun testTheLikelyFilesFirst() {
        for (i in 1..3) add("shop/A$i.java", "package shop; class A$i { int project; /** From a project. */ void run() { log.info(\"project\"); } }")
        add("shop/B.java", "package shop; class B { String sql = \"select * from project\"; }")
        add("shop/C.xml", "<mapper namespace=\"shop.C\"><select id=\"all\">select * from project</select></mapper>")
        val few = TableUses(project, 2).find("project")
        assertEquals(listOf("B.sql", "C: select all"), few.uses.map { it.label })
        assertEquals("2 of 5", "${few.read} of ${few.files}")
    }

    /** Those that name the table's own class come before others with SQL: here the last one by name. */
    fun testTheFilesOfTheTablesClassComeFirst() {
        for (i in 1..3) add("shop/A$i.java", "package shop; class A$i { String sql = \"select version from other\"; }")
        add("shop/Kept.java", "package shop; @Entity @Table(name = \"version\") class Kept { }")
        add("shop/ZDao.java", "package shop; interface ZDao extends GenericDao<Kept, Long> { }")
        val few = TableUses(project, 1).find("version")
        assertEquals(listOf("ENTITY Kept", "REPOSITORY ZDao"), few.uses.map { "${it.kind} ${it.label}" })
        assertEquals("1 of 5", "${few.read} of ${few.files}")
    }

    /** Tests and migrations have the name in them, but aren't code that uses the table. */
    fun testTestsAndMigrationsAreLeftOut() {
        add("src/test/java/shop/OrderTest.java", "package shop; class OrderTest { String sql = \"select * from orders\"; }")
        add("db/migration/V2__orders.java", "package db.migration; class V2__orders { String sql = \"update orders set n = 1\"; }")
        add("shop/Real.java", "package shop; class Real { String sql = \"select * from orders\"; }")
        check("orders", "READS SQL in a string Real.sql · line 1")
    }

    fun testAnotherSchemaIsAnotherTable() {
        add("shop/A.java", "package shop; class A { String a = \"select * from sales.orders\", b = \"select * from old.orders\", c = \"select * from orders\"; }")
        assertEquals(listOf("sales.orders", "orders"), TableUses(project).find("sales.orders").uses.map { it.table })
        assertEquals(3, TableUses(project).find("orders").uses.size)
    }

    /** A name in very many files: it is said how many were read. */
    fun testOnlySoManyFilesAreRead() {
        for (i in 1..5) add("shop/D$i.java", "package shop; class D$i { String sql = \"select * from orders\"; }")
        val few = TableUses(project, 3).find("orders")
        assertEquals("3 of 5: 3", "${few.read} of ${few.files}: ${few.uses.size}")
        val all = TableUses(project).find("orders")
        assertEquals("5 of 5: 5", "${all.read} of ${all.files}: ${all.uses.size}")
        val none = TableUses(project).find("nothing_here")
        assertEquals("0 of 0: 0", "${none.read} of ${none.files}: ${none.uses.size}")
    }
}
