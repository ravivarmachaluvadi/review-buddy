package io.github.ravivarmachaluvadi.reviewbuddy.sql

import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.JavaRecursiveElementWalkingVisitor
import com.intellij.psi.PsiArrayType
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassObjectAccessExpression
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiExpression
import com.intellij.psi.PsiField
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiMember
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiMethodReferenceExpression
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiQualifiedExpression
import com.intellij.psi.PsiReferenceExpression
import com.intellij.psi.PsiSubstitutor
import com.intellij.psi.PsiSuperExpression
import com.intellij.psi.PsiType
import com.intellij.psi.PsiTypeParameter
import com.intellij.psi.PsiWildcardType
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.InheritanceUtil
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.util.TypeConversionUtil
import io.github.ravivarmachaluvadi.reviewbuddy.graph.CallTargets
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ProjectCode
import io.github.ravivarmachaluvadi.reviewbuddy.graph.RepositoryParts

/**
 * What a call of Java does with an entity's table where no query is written (phase 8e): `orders.save(order)` on a repository for it,
 * `entityManager.find(Order.class, id)`, or a method such as `findByName` that Spring Data makes the query of. Whether it writes or reads is told by the
 * method's first word, as Spring Data and MyBatis-Plus do it themselves; a call whose name tells neither isn't listed.
 *
 * Inside a read action, with indexes.
 *
 * @param entities the classes kept in the table, by their full names
 * @param repositories the classes that read and write them, by their full names
 * @param doors what else the code may know them by ([doorsOf]), and the repositories behind each, all by their full names
 * @param hasQuery whether a method has its query written above it: that one is a place of its own
 */
internal class RepositoryCalls(
    private val entities: Set<String>, private val repositories: List<String> = emptyList(), private val doors: Map<String, List<String>> = emptyMap(), private val hasQuery: (PsiMethod) -> Boolean,
) {

    /** @param how "OrderRepository.save", "EntityManager.find" */
    class Call(val kind: TableUseKind, val how: String, val place: PsiExpression)

    /** The calls of [code] on one of the [repositories]. */
    fun throughRepositories(code: PsiJavaFile): List<Call> = calls(code, ::onRepository)

    /** The calls of [code] that hand one of the [entities], or its class, to JPA, Hibernate or a template of Spring. */
    fun direct(code: PsiJavaFile): List<Call> = calls(code, ::onManager)

    private fun calls(code: PsiJavaFile, read: (PsiReferenceExpression, PsiExpression, TableUseKind) -> Call?): List<Call> {
        val found = ArrayList<Call>()
        code.accept(object : JavaRecursiveElementWalkingVisitor() {
            override fun visitMethodCallExpression(expression: PsiMethodCallExpression) {
                super.visitMethodCallExpression(expression)
                add(expression.methodExpression, expression)
            }

            override fun visitMethodReferenceExpression(expression: PsiMethodReferenceExpression) {
                super.visitMethodReferenceExpression(expression)
                add(expression, expression)
            }

            private fun add(name: PsiReferenceExpression, place: PsiExpression) {
                val kind = name.referenceName?.let(::kindOf) ?: return
                read(name, place, kind)?.let(found::add)
            }
        })
        return found
    }

    // ---- a repository ----

    private fun onRepository(called: PsiReferenceExpression, place: PsiExpression, kind: TableUseKind): Call? {
        if (onlyMakes(called.referenceName.orEmpty(), place)) return null
        // Which method it is costs more to find out than the class, and most calls are of something else
        val classes = classesOf(called)
        val possible = classes.filter { cls -> repositories.any { InheritanceUtil.isInheritor(cls, it) } }.ifEmpty { return atDoor(classes, called, place, kind) }
        // Two interfaces above the repository can both declare it, and IntelliJ then names neither
        val method = (called.resolve() ?: called.multiResolve(false).firstOrNull { it.isValidResult }?.element) as? PsiMethod
        val on = possible.firstOrNull { method == null || InheritanceUtil.isInheritorOrSelf(it, method.containingClass, true) }?.takeIf { isInherited(method, it, place) } ?: return null
        return Call(kind, "${on.name}.${called.referenceName}", place)
    }

    /** `dao.createSearchBuilder()` and `dao.createForUpdate(id)` make something to work with. `dao.create(from)` and `dao.createIfNew(order)` write. */
    private fun onlyMakes(name: String, place: PsiExpression): Boolean =
        name.startsWith("create") && name != "create" && (place as? PsiMethodCallExpression)?.argumentList?.expressions?.none { holdsEntity(it.type) } == true

    /** `anyTypes.save(one)` on an `AnyTypeDAO` that the repository extends: the library's `save` answers it. */
    private fun atDoor(classes: List<PsiClass>, called: PsiReferenceExpression, place: PsiExpression, kind: TableUseKind): Call? {
        val door = classes.firstOrNull { it.qualifiedName in doors } ?: return null
        val method = called.resolve() as? PsiMethod ?: return null
        if (!InheritanceUtil.isInheritorOrSelf(door, method.containingClass, true) || !isAboutEntities(method, place)) return null
        val behind = doors.getValue(door.qualifiedName!!).mapNotNull { JavaPsiFacade.getInstance(door.project).findClass(it, GlobalSearchScope.projectScope(door.project)) }
        return if (behind.any { by(it, method) == By.LIBRARY || by(it, method) == By.BASE && asks(it, method) }) Call(kind, "${door.name}.${method.name}", place) else null
    }

    /** The class whose object [called] is asked of: the qualifier's; or, without one, any that is around it. */
    private fun classesOf(called: PsiReferenceExpression): List<PsiClass> {
        val qualifier = called.qualifierExpression
        if (qualifier != null && qualifier !is PsiSuperExpression) {
            // `OrderRepository::save` gets the repository as its first value
            return listOfNotNull((qualifier as? PsiReferenceExpression)?.resolve() as? PsiClass ?: (qualifier.type as? PsiClassType)?.resolve()?.let(::bound))
        }
        return generateSequence(PsiTreeUtil.getParentOfType(called, PsiClass::class.java)) { PsiTreeUtil.getParentOfType(it, PsiClass::class.java) }.toList()
    }

    /**
     * Whether [method] isn't the repository's own but one for any entity: a library's, or one of the project's `BaseDao<T>`. What a class for
     * this entity alone declares has a query or code of its own, which is found where it stands.
     */
    private fun isInherited(method: PsiMethod?, on: PsiClass, place: PsiExpression): Boolean {
        // The library isn't loaded: then any method the project's classes don't have is one of it
        if (method == null) return isCut(on)
        val owner = method.containingClass ?: return false
        if (owner.qualifiedName == "java.lang.Object") return false
        if (isSpringData(on)) when (by(on, method)) {
            By.LIBRARY -> return isAboutEntities(method, place)
            By.BASE -> return asks(on, method) && isAboutEntities(method, place)
            // One of the library's that the project's code or query replaces is a place of its own there
            else -> if (!ProjectCode.isSource(method) || !asks(on, method)) return false
        } else if (!ProjectCode.isSource(method) || CallTargets.isAbstract(method) && repeatsLibrary(method) && !hasQuery(method)) return isAboutEntities(method, place)
        // Not each method of a class for every entity gets to the table: lilishop's `updateEsGoodsIndex(T one)` only sends a message
        else if (!asks(on, method)) return false
        val given = TypeConversionUtil.getMaybeSuperClassSubstitutor(owner, on, PsiSubstitutor.EMPTY) ?: return false
        return owner.typeParameters.any { isEntity(given.substitute(it)) } && isAboutEntities(method, place)
    }

    /** `@EntityGraph("items") Optional<Order> findById(Long id)` is still Spring Data's own. */
    private fun repeatsLibrary(method: PsiMethod): Boolean = method.findDeepestSuperMethods().any { !ProjectCode.isSource(it) }

    /**
     * Who answers a call of a repository's method: code of the project, a query written above it, the library, the project's class behind every
     * repository, or a query made of its name.
     */
    private enum class By { CODE, QUERY, LIBRARY, BASE, NAME }

    /**
     * Who answers [method] on the [repository], by Spring Data's own order. Its class behind every repository has a `save`, also where only the
     * project's interfaces declare one: `interface OrderRepo extends Repository<Order, Long> { Order save(Order one); }`.
     */
    private fun by(repository: PsiClass, method: PsiMethod): By {
        val alike = repository.findMethodsByName(method.name, true).filter { isAlike(it, method) }
        return when {
            alike.any(hasQuery) -> By.QUERY
            alike.any { ProjectCode.isSource(it) && !CallTargets.isAbstract(it) } || partsOf(repository).any { codeOf(it, method) != null } -> By.CODE
            alike.any { !ProjectCode.isSource(it) } || isSpringData(repository) && BEHIND_EACH[method.name]?.contains(method.parameterList.parametersCount) == true -> By.LIBRARY
            baseCode(repository, method) != null -> By.BASE
            else -> By.NAME
        }
    }

    /** Its hand-written parts. One that stands behind every repository knows no entity, so who calls it does ([baseCode]). */
    private fun partsOf(repository: PsiClass): List<PsiClass> = RepositoryParts.of(repository).filterNot { it.hasTypeParameters() }

    /** What the project's class behind every repository does for [method]. */
    private fun baseCode(repository: PsiClass, method: PsiMethod): PsiMethod? = RepositoryParts.of(repository).filter { it.hasTypeParameters() }.firstNotNullOfOrNull { codeOf(it, method) }

    /** The project's code in [part] that answers [method]. Spring compares names and types: [method] can be of an interface that [part] knows nothing of. */
    private fun codeOf(part: PsiClass, method: PsiMethod): PsiMethod? = part.findMethodsByName(method.name, true).firstOrNull { ProjectCode.isSource(it) && !CallTargets.isAbstract(it) && isAlike(it, method) }

    /**
     * Whether a call of [method] on the [repository] gets to the database. What Spring Data answers does, and so does code of the project that
     * calls it or an `EntityManager`; ls1intum/Artemis's `getValueElseThrow(optional)`, which every repository has, only takes a value out.
     * Where the code can't be known it does: a method that only the interface has, or the project's `Store<T>` that is handed the entity.
     */
    private fun asks(repository: PsiClass, method: PsiMethod, seen: MutableSet<PsiMethod> = HashSet()): Boolean {
        val code = method.takeIf { it.body != null } ?: baseCode(repository, method) ?: codeOf(repository, method) ?: return true
        if (!seen.add(code)) return false
        val own = code.containingClass ?: return false
        return (PsiTreeUtil.findChildrenOfType(code.body, PsiMethodCallExpression::class.java).map { it.methodExpression } + PsiTreeUtil.findChildrenOfType(code.body, PsiMethodReferenceExpression::class.java)).any { called ->
            val on = called.qualifierExpression?.takeIf { it !is PsiQualifiedExpression }
            // `selectOne(query)` of a library that isn't loaded finds the project's `selectOne(field, value)`
            val count = (called.parent as? PsiMethodCallExpression)?.argumentList?.expressionCount
            val target = (called.resolve() as? PsiMethod)?.takeIf { count == null || it.isVarArgs || it.parameterList.parametersCount == count }
            val isOwn = on == null && target?.containingClass.let { it == null || it.qualifiedName != "java.lang.Object" && InheritanceUtil.isInheritorOrSelf(own, it, true) }
            when {
                on != null && (isAsked(on) || isForAnyEntity(on.type)) -> !tellsAName(called, target)
                target != null && ProjectCode.isSource(target) -> (isOwn || target.body != null) && asks(repository, target, seen) // a helper's code too
                else -> isOwn // the library's; without a target it isn't loaded
            }
        }
    }

    /** By its class's name: `mapper.insert(one)`, `entityManager.find(…)`, and MyBatis-Plus's `Db.saveBatch(all)`. */
    private fun isAsked(on: PsiExpression): Boolean =
        (on.type as? PsiClassType)?.className?.let(ASKED::containsMatchIn) == true || (on as? PsiReferenceExpression)?.takeIf { it.type == null }?.referenceName in ASKED_BY_CLASS

    /** A type of the project's for the same entity as the class around it: `Store<T> store`. */
    private fun isForAnyEntity(type: PsiType?): Boolean =
        type is PsiClassType && type.parameters.any { (it as? PsiClassType)?.resolve() is PsiTypeParameter } && type.resolve()?.let(ProjectCode::isSource) == true

    /** `dao.getTableName()` and `dao.getEntityClass()` ask the database nothing. */
    private fun tellsAName(called: PsiReferenceExpression, target: PsiMethod?): Boolean =
        target != null && target.name.startsWith("get") && target.parameterList.isEmpty && (called.parent is PsiMethodCallExpression) &&
            (target.returnType as? PsiClassType)?.className.let { it == "String" || it == "Class" }

    /** Whether one can stand for the other: `save(S one)` for `save(Order one)`, and `findBy(String name)` not for `findBy(Order like)`. */
    private fun isAlike(one: PsiMethod, other: PsiMethod): Boolean {
        val pairs = one.parameterList.parameters.zip(other.parameterList.parameters)
        return one.parameterList.parametersCount == other.parameterList.parametersCount && pairs.all { (a, b) ->
            val (first, second) = TypeConversionUtil.erasure(a.type) to TypeConversionUtil.erasure(b.type)
            TypeConversionUtil.isAssignable(first, second) || TypeConversionUtil.isAssignable(second, first)
        }
    }

    /** `getBaseMapper()`, `getEntityClass()` and `getRights()`, a `Rights<Order>`, read nothing; `getPage(1)`, a `Page<Order>`, does. */
    private fun isAboutEntities(method: PsiMethod, place: PsiExpression): Boolean {
        if (!method.name.startsWith("get")) return true
        val call = place as? PsiMethodCallExpression ?: return true
        return holdsEntity(call.type, inProjects = !call.argumentList.isEmpty)
    }

    private fun isCut(cls: PsiClass): Boolean = (listOf(cls) + InheritanceUtil.getSuperClasses(cls)).any { one -> (one.extendsListTypes + one.implementsListTypes).any { it.resolve() == null } }

    // ---- JPA and Hibernate themselves ----

    private fun onManager(called: PsiReferenceExpression, place: PsiExpression, kind: TableUseKind): Call? {
        val name = called.referenceName.orEmpty()
        if (name.startsWith("create")) return null
        val type = called.qualifierExpression?.type as? PsiClassType ?: return null
        val on = type.className.takeIf { it in if (name == "from") CRITERIA else MANAGERS } ?: return null
        val arguments = (place as? PsiMethodCallExpression)?.argumentList?.expressions ?: return null
        if (arguments.none { (it as? PsiClassObjectAccessExpression)?.operand?.type?.let(::isEntity) ?: holdsEntity(it.type) }) return null
        return Call(if (on in CHANGING) TableUseKind.WRITES else kind, "$on.$name", place)
    }

    // ---- types ----

    private fun isEntity(type: PsiType?): Boolean = when (type) {
        is PsiWildcardType -> isEntity(type.bound)
        is PsiClassType -> type.resolve()?.let(::bound)?.let { cls -> entities.any { InheritanceUtil.isInheritor(cls, it) } } == true
        else -> false
    }

    /** An Order, a `List<Order>`, an `Optional<Order>`, an `Order[]`. Not a `Class<Order>`. [inProjects]: also in the brackets of the project's own types. */
    private fun holdsEntity(type: PsiType?, inProjects: Boolean = true): Boolean = when (type) {
        is PsiArrayType -> holdsEntity(type.componentType, inProjects)
        is PsiWildcardType -> holdsEntity(type.bound, inProjects)
        is PsiClassType -> isEntity(type) || type.className != "Class" && (inProjects || type.resolve()?.let(ProjectCode::isSource) != true) && type.parameters.any { holdsEntity(it, inProjects) }
        else -> false
    }

    /**
     * The methods of [repository], one of Spring Data's, that it makes the query of: `findByName`, `deleteByState`. Not one with a query, with code
     * of the project behind it, or that only repeats one of Spring Data's own. Those of its [doorsOf] too, unless it says the method again.
     */
    fun derived(repository: PsiClass): List<Pair<TableUseKind, PsiMethod>> = (repository.methods.toList() + doorsOf(repository).flatMap { it.methods.toList() }).mapNotNull { method ->
        val kind = kindOf(method.name)?.takeIf { DERIVED.containsMatchIn(method.name) } ?: return@mapNotNull null
        val isSaidAgain = method.containingClass != repository && repository.findMethodsByName(method.name, false).any { isAlike(it, method) }
        if (isSaidAgain || by(repository, method) != By.NAME) null else kind to method
    }

    /** What makes the repository known to code that doesn't name its class: a field or method for its children, `protected OrderRepository orders`. */
    fun handedOn(code: PsiJavaFile): List<PsiMember> = PsiTreeUtil.findChildrenOfAnyType(code, PsiField::class.java, PsiMethod::class.java).filter { member ->
        val type = (member as? PsiField)?.type ?: (member as? PsiMethod)?.returnType
        val cls = (type as? PsiClassType)?.resolve()
        cls != null && !member.hasModifierProperty(PsiModifier.PRIVATE) && (cls.qualifiedName in doors || repositories.any { InheritanceUtil.isInheritor(cls, it) })
    }

    companion object {
        /** What a `T extends Order` is for sure; any other class is itself. */
        fun bound(cls: PsiClass): PsiClass? = if (cls is PsiTypeParameter) cls.extendsListTypes.firstNotNullOfOrNull { it.resolve() } else cls

        /**
         * The interfaces of the project that [repository] extends beside the library's: code can know it by one of them alone, as apache/syncope's
         * `AnyTypeDAO` for `interface AnyTypeRepo extends ListCrudRepository<JPAAnyType, String>, AnyTypeDAO`.
         */
        fun doorsOf(repository: PsiClass): List<PsiClass> = InheritanceUtil.getSuperClasses(repository).filter { door ->
            door.isInterface && ProjectCode.isSource(door)
        }

        private fun isSpringData(cls: PsiClass): Boolean = InheritanceUtil.isInheritor(cls, "org.springframework.data.repository.Repository")

        /** What Spring Data's own class behind every repository has, with how many parameters: `SimpleJpaRepository` and its like. */
        private val BEHIND_EACH: Map<String, IntRange> = listOf(
            "save", "saveAll", "saveAndFlush", "saveAllAndFlush", "findById", "findAllById", "findOne", "existsById", "exists", "getOne", "getById", "getReferenceById",
            "delete", "deleteById", "deleteAllById", "deleteInBatch", "deleteAllByIdInBatch",
        ).associateWith { 1..1 } + mapOf("findAll" to 0..3, "count" to 0..1, "deleteAll" to 0..1, "deleteAllInBatch" to 0..1, "findBy" to 2..2)

        private val WRITING = setOf("save", "persist", "insert", "update", "delete", "remove", "merge", "upsert", "replace", "replicate", "add", "create", "store")
        private val READING = setOf("find", "read", "get", "query", "search", "stream", "count", "exists", "exist", "select", "list", "page", "load", "fetch", "one", "scroll", "refresh", "from")
        private val OTHERS = mapOf("lambdaUpdate" to TableUseKind.WRITES, "lambdaQuery" to TableUseKind.READS)
        private val DERIVED = Regex("^(find|read|get|query|search|stream|count|exists|delete|remove)[A-Za-z0-9]*By([A-Z_]|$)")

        /** What `EntityManager`'s and Hibernate's classes are called; as the code writes them, so also without the library. */
        private val MANAGERS = setOf(
            "EntityManager", "Session", "StatelessSession", "HibernateTemplate", "HibernateOperations", "R2dbcEntityTemplate", "R2dbcEntityOperations",
            "JdbcAggregateTemplate", "JdbcAggregateOperations",
        )

        /** What code asks a database through, by the class's name: `EntityManager`, `JdbcTemplate`, `JPAQueryFactory`, `OrderMapper`. */
        private val ASKED = Regex("(EntityManager|Session|Template|Operations|(?<!Criteria)Query|QueryFactory|Querydsl|DSLContext|(Database|Jdbc|Sql|SqlMap)Client|SimpleJdbc(Insert|Call)|(Query|Sql)Runner|Jdbi|Repository|Mapper|D[Aa][Oo]|DataSource|Connection|Statement)$")

        /** Classes of MyBatis-Plus whose static methods read and write any entity. */
        private val ASKED_BY_CLASS = setOf("Db", "SqlHelper")
        private val CHANGING = setOf("CriteriaUpdate", "CriteriaDelete")
        private val CRITERIA = CHANGING + setOf("CriteriaQuery", "AbstractQuery", "Subquery")

        /** By the first word: `saveAndFlush`, `deleteAllById`, `findOrThrow`. Null: it tells neither, as `flush` or `detach`. */
        fun kindOf(method: String): TableUseKind? = OTHERS[method] ?: method.takeWhile { it.isLowerCase() }.let { word -> if (word in WRITING) TableUseKind.WRITES else if (word in READING) TableUseKind.READS else null }
    }
}
