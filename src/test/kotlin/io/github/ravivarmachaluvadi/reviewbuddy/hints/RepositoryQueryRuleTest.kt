package io.github.ravivarmachaluvadi.reviewbuddy.hints

/** Queries added, changed or removed: Spring Data repositories, `@Query`, MyBatis, `@Repository` classes. */
class RepositoryQueryRuleTest : HintTestCase() {

    private val path = "src/main/java/shop/OrderRepository.java"

    private val base = """
        package shop;
        import java.util.List;
        import org.springframework.data.jpa.repository.JpaRepository;
        import org.springframework.data.jpa.repository.Query;
        public interface OrderRepository extends JpaRepository<Order, Long> {
            @Query("select o from Order o where o.status = 'NEW'")
            List<Order> findOpen();
        }
    """

    private fun run(branch: String?, base: String? = this.base, path: String = this.path) =
        hints(HintKind.REPOSITORY_QUERY, changed(path, base, branch))

    fun testDerivedQueryAdded() {
        val branch = base.edit("    List<Order> findOpen();", "    List<Order> findOpen();\n            List<Order> findByCustomerId(Long customerId);")
        assertEquals(listOf("OrderRepository.findByCustomerId(Long) added: query made from the method name"), run(branch))
    }

    fun testQueryTextChanged() {
        val branch = base.edit("o.status = 'NEW'", "o.status in ('NEW', 'PAID')")
        assertEquals(listOf("OrderRepository.findOpen() changed: query written in @Query"), run(branch))
    }

    fun testQueryRemoved() {
        val branch = base.edit("    @Query(\"select o from Order o where o.status = 'NEW'\")\n            List<Order> findOpen();\n", "")
        assertEquals(listOf("OrderRepository.findOpen() removed: query written in @Query"), run(branch))
    }

    fun testMyBatisAnnotationOutsideARepository() {
        val base = """
            package shop;
            import org.apache.ibatis.annotations.Select;
            public interface OrderMapper {
                @Select("select * from orders where id = #{id}")
                Order find(long id);
            }
        """
        val branch = base.edit("where id = #{id}", "where id = #{id} and deleted = false")
        assertEquals(listOf("OrderMapper.find(long) changed: query written in @Select"), run(branch, base, "src/main/java/shop/OrderMapper.java"))
    }

    fun testRepositoryClassMethodChanged() {
        val base = """
            package shop;
            import org.springframework.stereotype.Repository;
            @Repository
            public class JdbcOrders {
                public int count() {
                    return 0;
                }
            }
        """
        val branch = base.edit("return 0;", "return 1;")
        assertEquals(listOf("JdbcOrders.count() changed: data access in a @Repository class"), run(branch, base, "src/main/java/shop/JdbcOrders.java"))
    }

    private val mapperBase = """
        <mapper namespace="shop.OrderMapper">
          <select id="findOpen" resultType="shop.Order">
            select * from orders where status = 'NEW'
          </select>
          <delete id="purge">delete from orders where status = 'CANCELLED'</delete>
          <update id="touch">update orders set updated = now()</update>
        </mapper>
    """
    private val mapperBranch = """
        <mapper namespace="shop.OrderMapper">
          <select id="findOpen" resultType="shop.Order">
            select * from orders where status in ('NEW', 'PAID')
          </select>
          <update id="touch">update orders set updated = now()</update>
          <update id="markPaid">update orders set status = 'PAID' where id = #{id}</update>
        </mapper>
    """

    /**
     * Phase 4f-1: a hint per changed statement, about that statement (its member), so the Hints tab opens it and a rule's
     * hints on one same edit collapse. Before, one hint listed the file's statements.
     */
    fun testAMapperXmlGetsAHintPerChangedStatement() {
        val found = all(changed("src/main/resources/mapper/OrderMapper.xml", mapperBase, mapperBranch)).filter { it.kind == HintKind.REPOSITORY_QUERY }
        assertEquals(
            listOf(
                "line 2: OrderMapper.xml: select findOpen changed · shop.OrderMapper#sql:findOpen",
                "base line 5: OrderMapper.xml: delete purge removed · shop.OrderMapper#sql:purge",
                "line 6: OrderMapper.xml: update markPaid added · shop.OrderMapper#sql:markPaid",
            ),
            found.map { (if (it.line != null) "line ${it.line!! + 1}" else "base line ${it.baseLine!! + 1}") + ": ${it.text} · ${it.member?.key}" },
        )
    }

    /** A mapper is known by its `<mapper namespace>`, wherever it is: here not in a `mapper/` folder, nor named `…Mapper.xml`. */
    fun testAMapperXmlAnywhereIsRead() {
        assertEquals(
            listOf("orders.xml: select findOpen changed", "orders.xml: delete purge removed", "orders.xml: update markPaid added"),
            run(mapperBranch, mapperBase, "src/main/resources/mybatis/orders.xml"),
        )
    }

    /** A result map or the namespace changed, no statement did: still worth a look, as one hint on the file. */
    fun testAChangeOutsideTheStatementsIsOneHintOnTheFile() {
        val branch = mapperBase.edit("</mapper>", "  <resultMap id=\"order\" type=\"shop.Order\"/>\n        </mapper>")
        assertEquals(
            listOf("OrderMapper.xml changed outside its statements (result maps, namespace)"),
            run(branch, mapperBase, "src/main/resources/mapper/OrderMapper.xml"),
        )
    }

    /** Phase 7p: what a new method of [name] is said to be, when it [extends] something and has [annotations] above it. */
    private fun added(name: String, extends: String, annotations: String = "", imports: String = ""): List<String> {
        val base = "package shop;\n$imports\n$annotations\npublic interface $name $extends {\n    int count();\n}\n"
        return run(base.edit("    int count();", "    int count();\n    int countByState(String state);"), base, "src/main/java/shop/$name.java")
    }

    /** Only Spring Data makes a query of a method's name. gravitee's `UserRepository extends CrudRepository` means gravitee's own interface. */
    fun testAProjectsOwnRepositoryIsNoSpringData() {
        unchanged("src/main/java/shop/CrudRepository.java", "package shop; public interface CrudRepository<T, I> { }")
        assertEquals(emptyList<String>(), added("UserRepository", "extends CrudRepository<User, String>"))
        assertEquals(
            listOf("PlanRepository.countByState(String) added: query made from the method name"),
            added("PlanRepository", "extends CrudRepository<Plan, String>", imports = "import org.springframework.data.repository.CrudRepository;"),
        )
    }

    fun testARepositoryBelowTheProjectsOwnBase() {
        unchanged("src/main/java/shop/base/Named.java", "package shop.base; public interface Named { }")
        unchanged("src/main/java/shop/base/BaseRepository.java", "package shop.base; import org.springframework.data.jpa.repository.*; public interface BaseRepository<T> extends Named, JpaRepository<T, Long> { }")
        assertEquals(
            listOf("PlanRepository.countByState(String) added: query made from the method name"),
            added("PlanRepository", "extends BaseRepository<Plan>", imports = "import shop.base.BaseRepository;"),
        )
    }

    /** A parent in a library isn't read: the hint says what it depends on. */
    fun testARepositoryBelowALibrarysBase() {
        assertEquals(
            listOf("PlanRepository.countByState(String) added: query made from the method name, if AcmeRepository is one of Spring Data's"),
            added("PlanRepository", "extends AcmeRepository<Plan>", imports = "import com.acme.data.AcmeRepository;"),
        )
        assertEquals(emptyList<String>(), added("SessionRepository", "extends ReactiveSessionRepository", imports = "import org.springframework.session.ReactiveSessionRepository;"))
        assertEquals(
            listOf("BookRepository.countByState(String) added: query made from the method name"),
            added("BookRepository", "extends CrudRepository<Book, Long>", imports = "import io.micronaut.data.repository.CrudRepository;"),
        )
    }

    /** `@Repository` alone says nothing about a query: such an interface is the part of a repository that is written by hand. */
    fun testAnInterfaceThatIsOnlyMarkedAsARepository() {
        assertEquals(
            listOf("UserRepositoryCustom.countByState(String) added: data access in a @Repository interface"),
            added("UserRepositoryCustom", "", "@Repository", "import org.springframework.stereotype.Repository;"),
        )
        assertEquals(
            listOf("Plans.countByState(String) added: query made from the method name"),
            added("Plans", "", "@RepositoryDefinition(domainClass = Plan.class, idClass = Long.class)", "import org.springframework.data.repository.RepositoryDefinition;"),
        )
    }

    /** Micronaut's `@Delete` is a web address, and a GraphQL `@Query` an entry point. */
    fun testAnnotationsOfTheSameNameThatAreNoQuery() {
        fun changedBody(imports: String, annotation: String): List<String> {
            val base = "package shop;\n$imports\npublic class OrderController {\n    $annotation\n    public int drop(long id) {\n        return 0;\n    }\n}\n"
            return run(base.edit("return 0;", "return 1;"), base, "src/main/java/shop/OrderController.java")
        }
        assertEquals(emptyList<String>(), changedBody("import io.micronaut.http.annotation.Delete;", "@Delete(\"/{id}\")"))
        assertEquals(emptyList<String>(), changedBody("import io.micronaut.http.annotation.*;", "@Delete(\"/{id}\")"))
        assertEquals(emptyList<String>(), changedBody("import org.eclipse.microprofile.graphql.Query;", "@Query"))
        assertEquals(listOf("OrderController.drop(long) changed: query written in @Delete"), changedBody("import org.apache.ibatis.annotations.Delete;", "@Delete(\"delete from orders\")"))
    }

    /** A method named like a query in an interface that isn't a repository is ordinary code. */
    fun testOrdinaryInterfaceIsQuiet() {
        val base = """
            package shop;
            import java.util.List;
            public interface OrderLookup {
                List<Order> findOpen();
            }
        """
        val branch = base.edit("    List<Order> findOpen();", "    List<Order> findOpen();\n                List<Order> findByCustomerId(Long customerId);")
        assertEquals(emptyList<String>(), run(branch, base, "src/main/java/shop/OrderLookup.java"))
    }

    fun testOtherXmlIsQuiet() {
        assertEquals(
            emptyList<String>(),
            run("<configuration><root level=\"DEBUG\"/></configuration>", "<configuration><root level=\"INFO\"/></configuration>", "src/main/resources/logback.xml"),
        )
    }
}
