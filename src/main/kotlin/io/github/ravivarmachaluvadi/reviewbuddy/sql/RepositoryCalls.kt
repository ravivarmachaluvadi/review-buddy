package io.github.ravivarmachaluvadi.reviewbuddy.sql

import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.JavaRecursiveElementWalkingVisitor
import com.intellij.psi.PsiArrayType
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassObjectAccessExpression
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiExpression
import com.intellij.psi.PsiField
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiMember
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiMethodReferenceExpression
import com.intellij.psi.PsiModifier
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
        // Which method it is costs more to find out than the class, and most calls are of something else
        val classes = classesOf(called)
        val possible = classes.filter { cls -> repositories.any { InheritanceUtil.isInheritor(cls, it) } }.ifEmpty { return atDoor(classes, called, place, kind) }
        val method = called.resolve() as? PsiMethod
        val on = possible.firstOrNull { method == null || InheritanceUtil.isInheritorOrSelf(it, method.containingClass, true) }?.takeIf { isInherited(method, it, place) } ?: return null
        return Call(kind, "${on.name}.${called.referenceName}", place)
    }

    /** `anyTypes.save(one)` on an `AnyTypeDAO` that the repository extends: the library's `save` answers it. */
    private fun atDoor(classes: List<PsiClass>, called: PsiReferenceExpression, place: PsiExpression, kind: TableUseKind): Call? {
        val door = classes.firstOrNull { it.qualifiedName in doors } ?: return null
        val method = called.resolve() as? PsiMethod ?: return null
        if (!InheritanceUtil.isInheritorOrSelf(door, method.containingClass, true) || !CallTargets.isAbstract(method) || !isAboutEntities(method, place)) return null
        val behind = doors.getValue(door.qualifiedName!!).mapNotNull { JavaPsiFacade.getInstance(door.project).findClass(it, GlobalSearchScope.projectScope(door.project)) }
        return if (behind.any { alike(it, method).any { one -> !ProjectCode.isSource(one) } }) Call(kind, "${door.name}.${method.name}", place) else null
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

    /** `<M extends OrderMapper>` is an OrderMapper. */
    /**
     * Whether [method] isn't the repository's own but one for any entity: a library's, or one of the project's `BaseDao<T>`. What a class for
     * this entity alone declares has a query or code of its own, which is found where it stands.
     */
    private fun isInherited(method: PsiMethod?, on: PsiClass, place: PsiExpression): Boolean {
        // The library isn't loaded: then any method the project's classes don't have is one of it
        if (method == null) return isCut(on)
        val owner = method.containingClass ?: return false
        if (owner.qualifiedName == "java.lang.Object") return false
        if (!ProjectCode.isSource(method) || CallTargets.isAbstract(method) && repeatsLibrary(method) && !hasQuery(method)) return isAboutEntities(method, place)
        val given = TypeConversionUtil.getMaybeSuperClassSubstitutor(owner, on, PsiSubstitutor.EMPTY) ?: return false
        return owner.typeParameters.any { isEntity(given.substitute(it)) } && isAboutEntities(method, place)
    }

    /** `@EntityGraph("items") Optional<Order> findById(Long id)` is still Spring Data's own. */
    private fun repeatsLibrary(method: PsiMethod): Boolean = method.findDeepestSuperMethods().any { !ProjectCode.isSource(it) }

    /** `getBaseMapper()` and `getEntityClass()` read nothing. */
    private fun isAboutEntities(method: PsiMethod, place: PsiExpression): Boolean =
        !method.name.startsWith("get") || holdsEntity((place as? PsiMethodCallExpression)?.type ?: return true)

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

    /** An Order, a `List<Order>`, an `Optional<Order>`, an `Order[]`. Not a `Class<Order>`. */
    private fun holdsEntity(type: PsiType?): Boolean = when (type) {
        is PsiArrayType -> holdsEntity(type.componentType)
        is PsiWildcardType -> holdsEntity(type.bound)
        is PsiClassType -> isEntity(type) || type.className != "Class" && type.parameters.any(::holdsEntity)
        else -> false
    }

    /**
     * The methods of [repository], one of Spring Data's, that it makes the query of: `findByName`, `deleteByState`. Not one with a query, with code
     * of the project behind it, or that only repeats one of Spring Data's own. Those of its [doorsOf] too, unless it says the method again.
     */
    fun derived(repository: PsiClass): List<Pair<TableUseKind, PsiMethod>> = (repository.methods.toList() + doorsOf(repository).flatMap { it.methods.toList() }).mapNotNull { method ->
        val kind = kindOf(method.name)?.takeIf { DERIVED.containsMatchIn(method.name) } ?: return@mapNotNull null
        val own = method.containingClass == repository
        val answers = if (own) listOf(method) else alike(repository, method)
        if (!own && answers.any { it.containingClass == repository }) return@mapNotNull null
        val answered = answers.any { !ProjectCode.isSource(it) || !CallTargets.isAbstract(it) || hasQuery(it) || repeatsLibrary(it) || CallTargets.implementationsOf(it).any { one -> !CallTargets.isAbstract(one) } }
        if (answered) null else kind to method
    }

    /** All that [repository] has by the name of [method] and with as many parameters: one object answers them all. */
    private fun alike(repository: PsiClass, method: PsiMethod): List<PsiMethod> =
        repository.findMethodsByName(method.name, true).filter { it.parameterList.parametersCount == method.parameterList.parametersCount }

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
            door.isInterface && ProjectCode.isSource(door) && InheritanceUtil.getSuperClasses(door).all { ProjectCode.isSource(it) || it.qualifiedName == "java.lang.Object" }
        }

        private val WRITING = setOf("save", "persist", "insert", "update", "delete", "remove", "merge", "upsert", "replace", "replicate", "add", "create", "store")
        private val READING = setOf("find", "read", "get", "query", "search", "stream", "count", "exists", "exist", "select", "list", "page", "load", "fetch", "one", "scroll", "refresh", "from")
        private val OTHERS = mapOf("lambdaUpdate" to TableUseKind.WRITES, "lambdaQuery" to TableUseKind.READS)
        private val DERIVED = Regex("^(find|read|get|query|search|stream|count|exists|delete|remove)[A-Za-z0-9]*By([A-Z_]|$)")

        /** What `EntityManager`'s and Hibernate's classes are called; as the code writes them, so also without the library. */
        private val MANAGERS = setOf(
            "EntityManager", "Session", "StatelessSession", "HibernateTemplate", "HibernateOperations", "R2dbcEntityTemplate", "R2dbcEntityOperations",
            "JdbcAggregateTemplate", "JdbcAggregateOperations",
        )
        private val CHANGING = setOf("CriteriaUpdate", "CriteriaDelete")
        private val CRITERIA = CHANGING + setOf("CriteriaQuery", "AbstractQuery", "Subquery")

        /** By the first word: `saveAndFlush`, `deleteAllById`, `findOrThrow`. Null: it tells neither, as `flush` or `detach`. */
        fun kindOf(method: String): TableUseKind? = OTHERS[method] ?: method.takeWhile { it.isLowerCase() }.let { word -> if (word in WRITING) TableUseKind.WRITES else if (word in READING) TableUseKind.READS else null }
    }
}
