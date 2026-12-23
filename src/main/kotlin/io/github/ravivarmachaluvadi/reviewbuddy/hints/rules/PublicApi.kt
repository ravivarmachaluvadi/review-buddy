package io.github.ravivarmachaluvadi.reviewbuddy.hints.rules

import com.intellij.psi.PsiClass
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiMember
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiModifierListOwner

/**
 * What code outside this project can use, shared by the rules about public signatures and deleted public members.
 *
 * A method is callable from another package when it is public or protected (interface members are public unless
 * private, which IntelliJ's modifiers already say) and so is every class around it. Two kinds are left out on purpose: a Spring bean's constructor (only Spring
 * calls it, to inject the bean's dependencies) and code in a package named `internal`, `internals` or `impl` (Kafka's
 * convention; a Spring service's implementation, called through its interface): the project doesn't offer that to
 * others, and the compiler finds every caller inside it.
 */
internal object PublicApi {

    private val internalPackages = setOf("internal", "internals", "impl")

    private val springBeans = setOf(
        "Service", "Component", "Repository", "Controller", "RestController", "Configuration", "ConfigurationProperties",
    )

    /** Callable from another package: [method] and every class around it are visible there. */
    fun isApi(method: PsiMethod): Boolean = visible(method) && Code.enclosingClasses(method).all(::visible)

    /** Usable from another package: [cls] and every class around it are visible there. */
    fun isApi(cls: PsiClass): Boolean = visible(cls) && Code.enclosingClasses(cls).all(::visible)

    /** In a package with a whole name part `internal`, `internals` or `impl` (not `internalapi` or `implementation`). */
    fun isInternal(member: PsiMember): Boolean =
        (member.containingFile as? PsiJavaFile)?.packageName.orEmpty().split('.').any { it in internalPackages }

    /** A constructor that only Spring calls: its class is a bean. */
    fun isSpringBeanConstructor(method: PsiMethod): Boolean =
        method.isConstructor && method.containingClass?.modifierList?.annotations.orEmpty().any { it.nameReferenceElement?.referenceName in springBeans }

    /**
     * Public or protected. IntelliJ counts the modifiers Java implies, so an interface's methods and nested types are
     * public without saying so (a deliberate-bug run in 4e-1 showed a separate interface check never changed a result).
     */
    private fun visible(owner: PsiModifierListOwner): Boolean =
        owner.hasModifierProperty(PsiModifier.PUBLIC) || owner.hasModifierProperty(PsiModifier.PROTECTED)
}
