package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.openapi.project.Project
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassObjectAccessExpression
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiReferenceExpression
import com.intellij.psi.PsiSubstitutor
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.PsiSearchHelper
import com.intellij.psi.search.UsageSearchContext
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.InheritanceUtil
import com.intellij.psi.util.PsiModificationTracker
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * The hand-written part of a Spring Data repository (phase 7o). For `interface OrderRepository extends JpaRepository<Order, Long>,
 * OrderQueries` Spring Data makes the object while the application runs, and hands the calls of `OrderQueries` over to the class it finds
 * by its name: `OrderQueriesImpl`, or `OrderRepositoryImpl` in the older way. No class is both, so Java's rules alone say that the
 * call can't run it. The name has to fit: `OrderClient extends OrderApi`, a client a library makes, has nothing to do with `OrderApiImpl`.
 * What the code itself gives to Spring Data (`factory.getRepository(OrderRepository.class, part)`) needs no such name: the type of `part`
 * says which classes it can be. Another ending than `Impl`, set in the configuration, isn't found. Call inside a read action, in smart mode.
 */
internal object RepositoryParts {

    private const val REPOSITORY = "org.springframework.data.repository.Repository"
    private const val BY_HAND = "getRepository"

    /** The classes the object behind [cls] hands calls over to; none unless [cls] is a repository's interface. */
    fun of(cls: PsiClass): Set<PsiClass> = if (!cls.isInterface) emptySet() else CachedValuesManager.getCachedValue(cls) {
        val found = LinkedHashSet<PsiClass>()
        if (isRepository(cls)) {
            // Spring Data looks at what the repository itself extends, not further up
            val names = (cls.interfaces.toList() + cls).mapTo(HashSet()) { "${it.name}Impl" }
            projectInterfaces(cls).flatMap(CallTargets::inheritorsOf).filterTo(found) { part ->
                part.name in names && canBePart(part) && !part.isInheritor(cls, true)
            }
            found += given(cls.project)[cls].orEmpty()
            found += all(cls.project).filter(::isBase)
        }
        CachedValueProvider.Result.create(found, PsiModificationTracker.MODIFICATION_COUNT)
    }

    private fun canBePart(cls: PsiClass): Boolean = !cls.isInterface && !cls.hasModifierProperty(PsiModifier.ABSTRACT) && ProjectCode.isSource(cls) && !ProjectCode.isTest(cls)

    /** [classes], and the parts of those that are repositories. */
    fun with(classes: Set<PsiClass>): Set<PsiClass> = classes.flatMap(::of).let { parts -> if (parts.isEmpty()) classes else classes + parts }

    fun isRepository(cls: PsiClass): Boolean = cls.isInterface && ProjectCode.isSource(cls) && InheritanceUtil.isInheritor(cls, REPOSITORY)

    /**
     * Whether [cls] stands behind every repository in the place of Spring Data's own class (`@EnableJpaRepositories(repositoryBaseClass = …)`, or a
     * factory that names it): it extends that one, and has type parameters, for it knows no entity.
     */
    private fun isBase(cls: PsiClass): Boolean = canBePart(cls) && cls.hasTypeParameters() &&
        InheritanceUtil.getSuperClasses(cls).let { above -> above.any { it.qualifiedName == REPOSITORY } && above.any { !it.isInterface && it.qualifiedName?.startsWith("org.springframework.data.") == true } }

    /** Every repository and every class that is one in the project. */
    private fun all(project: Project): Collection<PsiClass> = CachedValuesManager.getManager(project).getCachedValue(project) {
        val found = JavaPsiFacade.getInstance(project).findClass(REPOSITORY, GlobalSearchScope.allScope(project))?.let(CallTargets::inheritorsOf).orEmpty()
        CachedValueProvider.Result.create(found, PsiModificationTracker.MODIFICATION_COUNT)
    }

    /** The repositories whose objects hand calls over to a [part]. */
    fun repositories(part: PsiClass): List<PsiClass> {
        if (part.isInterface || part.name?.endsWith("Impl") != true && !isBase(part) && given(part.project).values.none { part in it }) return emptyList()
        return CachedValuesManager.getCachedValue(part) {
            val found = (if (isBase(part)) all(part.project) else projectInterfaces(part).flatMap(CallTargets::inheritorsOf).distinct()).filter { part in of(it) }
            CachedValueProvider.Result.create(found, PsiModificationTracker.MODIFICATION_COUNT)
        }
    }

    /**
     * The repository that hands calls of [called] over to its [part], which doesn't know the interface [called] is from. Spring Data does so
     * with what the interface has that the part is named after (`OrderQueries`), and with all the part has when it is named after the
     * repository itself, or when the code gives it to Spring Data: `factory.getRepository(OrderRepository.class, part)`.
     */
    fun repository(part: PsiClass, called: PsiMethod): PsiClass? = repositories(part).firstOrNull { repository ->
        InheritanceUtil.isInheritorOrSelf(repository, called.containingClass, true) && (part.name == "${repository.name}Impl" ||
            repository.interfaces.any { "${it.name}Impl" == part.name && Receivers.same(it, called, repository).isNotEmpty() } || isBase(part) || repository in given(repository.project))
    }

    /** Whether a part of [cls], a repository, runs instead of what [cls] has as [called]. */
    fun replaces(cls: PsiClass, called: PsiMethod): Boolean = of(cls).any { Receivers.version(it, called) != null }

    /** What main code gives to Spring Data itself, by repository: the classes the `part` of a `getRepository(OrderRepository.class, part)` can be. */
    private fun given(project: Project): Map<PsiClass, Set<PsiClass>> = CachedValuesManager.getManager(project).getCachedValue(project) {
        val calls = ConcurrentLinkedQueue<PsiMethodCallExpression>()
        PsiSearchHelper.getInstance(project).processElementsWithWord({ element, _ ->
            ((element as? PsiReferenceExpression)?.parent as? PsiMethodCallExpression)?.takeIf { element.referenceName == BY_HAND && !ProjectCode.isTest(element) }?.let(calls::add)
            true
        }, Searches.java(GlobalSearchScope.projectScope(project)), BY_HAND, UsageSearchContext.IN_CODE, true)
        val found = HashMap<PsiClass, MutableSet<PsiClass>>()
        for (call in calls) {
            val arguments = call.argumentList.expressions
            val repository = ((arguments.firstOrNull() as? PsiClassObjectAccessExpression)?.operand?.type as? PsiClassType)?.resolve() ?: continue
            val parts = arguments.drop(1).mapNotNull { (it.type as? PsiClassType)?.resolve() }.filter(ProjectCode::isSource)
            if (arguments.size > 1) found.getOrPut(repository) { HashSet() } += parts.flatMap { CallTargets.inheritorsOf(it) + it }.filter(::canBePart)
        }
        CachedValueProvider.Result.create(found, PsiModificationTracker.MODIFICATION_COUNT)
    }

    /** What the parts of repositories run for a call of [method], one of an interface. */
    fun versions(method: PsiMethod): List<PsiMethod> =
        behind(method.containingClass).flatMap(::of).mapNotNull { Receivers.version(it, method) }.filter { ProjectCode.isSource(it) && !CallTargets.isAbstract(it) }.distinct()

    /** The methods of interfaces whose calls a repository hands over to [method]. */
    fun declared(method: PsiMethod): List<PsiMethod> {
        val cls = method.containingClass ?: return emptyList()
        if (cls.isInterface || method.isConstructor || !method.hasModifierProperty(PsiModifier.PUBLIC)) return emptyList()
        return (CallTargets.inheritorsOf(cls) + cls).flatMap { part ->
            repositories(part).flatMap { projectInterfaces(it) + it }.distinct()
                .flatMap { it.findMethodsByName(method.name, false).toList() }.filter { Receivers.version(part, it) == method }
        }.distinct()
    }

    /** Whether something held as a [held] with these types is a repository that hands a call of [called] over to [version]. */
    fun handsOver(held: PsiClass, types: PsiSubstitutor?, called: PsiMethod, version: PsiMethod): Boolean =
        behind(held).any { repository -> of(repository).any { Receivers.version(it, called) == version } && (types == null || CallTargets.typesFit(held, types, repository)) }

    /** The interfaces of repositories something held as a [cls] can be. */
    private fun behind(cls: PsiClass?): List<PsiClass> = if (cls?.isInterface != true) emptyList() else (CallTargets.inheritorsOf(cls) + cls).filter { of(it).isNotEmpty() }

    private fun projectInterfaces(cls: PsiClass): List<PsiClass> = InheritanceUtil.getSuperClasses(cls).filter { it.isInterface && ProjectCode.isSource(it) }
}
