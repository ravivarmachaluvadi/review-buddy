package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiExpression
import com.intellij.psi.PsiLambdaExpression
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiModifierListOwner
import com.intellij.psi.PsiParenthesizedExpression
import com.intellij.psi.PsiReferenceExpression
import com.intellij.psi.PsiReturnStatement
import com.intellij.psi.PsiThisExpression
import com.intellij.psi.PsiTypeParameter
import com.intellij.psi.util.PsiTreeUtil

/**
 * Client chains, for "Flow from here" (phase 4i-1). On apache/dolphinscheduler,
 * `Clients.withService(IApiMetadataService.class).withHost(address).getServerMetadata()` drew three arrows where the
 * code makes one call, and nothing said the call goes to another server.
 *
 * - **Setup step** ([isSetupStep]): a call in the middle of a chain that only prepares what the chain's last call runs
 *   on. It returns `this` (`query.where(…).limit(…)`), or a class nested in its own class (it enters a builder:
 *   `Clients.withService` returns `Clients.JdkDynamicRpcClientProxyBuilder`), or it is a step on that builder (`withHost`)
 *   while the chain is still on it: a step that returns something else (a `build()`) leaves it. A static factory or a
 *   method returning a new value of its own class (`Money.of(1).plus(a)`) does real work and is not one, nor is a
 *   generic method (`JsonUtil.parse(json, X.class)`) or a generic class's method reached without a builder
 *   (`box.open()`).
 * - **Remote call** ([isRemote]): the called method, or the class or interface declaring it, carries an annotation
 *   whose name has `Rpc` or `Remote` in it (`@RpcService`, `@RpcMethod`, `@Remote`), or `@FeignClient`, or Spring's
 *   `@HttpExchange` and its siblings. Only the method the call names counts, not methods it overrides: calling an
 *   implementation directly is a local call.
 *
 * Call inside a read action.
 */
object ClientChains {

    private val REMOTE_NAMES = setOf("FeignClient", "HttpExchange", "GetExchange", "PostExchange", "PutExchange", "DeleteExchange", "PatchExchange")

    fun isSetupStep(call: PsiMethodCallExpression): Boolean = inTheMiddle(call) && configures(call)

    fun isRemote(method: PsiMethod): Boolean = marked(method) || method.containingClass?.let(::isRemote) == true

    /** Whether [cls] is a client of another service: all its methods are sent there. */
    fun isRemote(cls: PsiClass): Boolean = marked(cls)

    private fun marked(owner: PsiModifierListOwner): Boolean = owner.modifierList?.annotations.orEmpty().any { annotation ->
        val name = annotation.nameReferenceElement?.referenceName ?: return@any false
        "Rpc" in name || "Remote" in name || name in REMOTE_NAMES
    }

    /** The call's result is what another call is made on: `a()` in `a().b()` (or `(a()).b()`). */
    private fun inTheMiddle(call: PsiMethodCallExpression): Boolean {
        var element: PsiElement = call
        while (element.parent is PsiParenthesizedExpression) element = element.parent
        val reference = element.parent as? PsiReferenceExpression ?: return false
        return reference.qualifierExpression === element && reference.parent is PsiMethodCallExpression
    }

    /** Returns `this`, enters a builder, or is a step on the builder an earlier step of the chain entered. */
    private fun configures(call: PsiMethodCallExpression): Boolean {
        val method = call.resolveMethod() ?: return false
        return returnsThis(method) || onBuilder(call, method)
    }

    /**
     * Enters a builder (returns a class nested in its own class), or is a step on the builder the chain is on. Returning
     * `this` alone doesn't make a builder: in `new Query().where("a").run().size()` the `run()` is the call the chain is
     * for, not a step on a builder.
     */
    private fun onBuilder(call: PsiMethodCallExpression, method: PsiMethod): Boolean =
        entered(method) != null || qualifierCall(call)?.let(::builderAfter) != null

    /**
     * The builder a chain is on after [call]: the nested class a step entered, for as long as each step since returns it.
     * In `Mail.create().to("a").build().send()` the chain is on `Mail.Builder` after `create()` and `to(…)`; `build()`
     * returns the finished `Mail`, so after it the chain is on no builder, and `send()` is ordinary work.
     */
    private fun builderAfter(call: PsiMethodCallExpression): PsiClass? {
        val method = call.resolveMethod() ?: return null
        entered(method)?.let { return it }
        val builder = qualifierCall(call)?.let(::builderAfter) ?: return null
        val returned = returnedClass(method) ?: return null
        return builder.takeIf { returned == it || returned.isInheritor(it, true) }
    }

    /** The builder [method] enters: the class it returns, when that is nested in its own class. */
    private fun entered(method: PsiMethod): PsiClass? {
        val cls = method.containingClass ?: return null
        return returnedClass(method)?.takeIf { isNestedIn(it, cls) }
    }

    /** The call a call is made on: `a()` for `a().b()`. */
    private fun qualifierCall(call: PsiMethodCallExpression): PsiMethodCallExpression? =
        unwrap(call.methodExpression.qualifierExpression) as? PsiMethodCallExpression

    /** The class a method returns; null for a type parameter (`T`) or anything that isn't a class. */
    private fun returnedClass(method: PsiMethod): PsiClass? = (method.returnType as? PsiClassType)?.resolve()?.takeUnless { it is PsiTypeParameter }

    private fun isNestedIn(inner: PsiClass, outer: PsiClass): Boolean {
        var current = inner.containingClass
        while (current != null) {
            if (current == outer) return true
            current = current.containingClass
        }
        return false
    }

    /** Every `return` of the method's own body (not of a lambda or class inside it) returns plain `this`. */
    private fun returnsThis(method: PsiMethod): Boolean {
        val body = method.body ?: return false
        val returns = PsiTreeUtil.findChildrenOfType(body, PsiReturnStatement::class.java)
            .filter { PsiTreeUtil.getParentOfType(it, PsiMethod::class.java, PsiLambdaExpression::class.java) == method }
        return returns.isNotEmpty() && returns.all { statement ->
            val value = unwrap(statement.returnValue)
            value is PsiThisExpression && value.qualifier == null
        }
    }

    private fun unwrap(expression: PsiExpression?): PsiExpression? {
        var current = expression
        while (current is PsiParenthesizedExpression) current = current.expression
        return current
    }
}
