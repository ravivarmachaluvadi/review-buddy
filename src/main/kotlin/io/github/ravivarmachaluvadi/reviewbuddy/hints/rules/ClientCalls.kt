package io.github.ravivarmachaluvadi.reviewbuddy.hints.rules

import com.intellij.psi.JavaRecursiveElementWalkingVisitor
import com.intellij.psi.PsiAnonymousClass
import com.intellij.psi.PsiCatchSection
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiCodeBlock
import com.intellij.psi.PsiDeclarationStatement
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiExpression
import com.intellij.psi.PsiExpressionList
import com.intellij.psi.PsiField
import com.intellij.psi.PsiForStatement
import com.intellij.psi.PsiForeachStatement
import com.intellij.psi.PsiLambdaExpression
import com.intellij.psi.PsiLocalVariable
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiNewExpression
import com.intellij.psi.PsiParameter
import com.intellij.psi.PsiParenthesizedExpression
import com.intellij.psi.PsiReferenceExpression
import com.intellij.psi.PsiResourceList
import com.intellij.psi.PsiResourceVariable
import com.intellij.psi.PsiSuperExpression
import com.intellij.psi.PsiThisExpression
import com.intellij.psi.PsiTryStatement
import com.intellij.psi.PsiTypeCastExpression
import com.intellij.psi.PsiVariable
import com.intellij.psi.util.PsiTreeUtil

/**
 * Calls made on an object of a client type (`restTemplate.getForObject(..)`, `kafkaTemplate.send(..)`), found by the type
 * the variable is declared with: a field, parameter or local variable of the same file. A chain
 * (`client.get().uri(..).retrieve()`) is one call, under the variable it starts from. Making a client
 * (`WebClient.create(..)`, a static call on the class) is not a call to anything, and neither is setting one up
 * (`restTemplate.setInterceptors(..)`, phase 4j-1: [isSetup]).
 *
 * Since phase 4h-3 the variable may also be:
 * - a local `var`: its type is what it is given, `new X(..)`, a static call on the client class (`WebClient.create(..)`,
 *   `HttpClient.newHttpClient()`, but not `WebClient.builder()`: a builder isn't the client yet), `X.builder()...build()`,
 *   another variable or a cast; what a call on a client returns (a response) is not a client;
 * - a lambda parameter, a for-each variable or a pattern variable: its written type, or with none, the client type in the
 *   generics of what the lambda or loop goes over (`List<RestTemplate> mirrors; mirrors.forEach(m -> ..)`; a Map's
 *   `forEach((key, value) -> ..)` by position). Not a lambda given to another call's result (`Optional.of(x).ifPresent`):
 *   that needs IntelliJ's type inference, which needs the indexes;
 * - a field the class inherits, from a parent class in the project's source folders ([ParentClasses]).
 *
 * A name means the nearest declaration around the call: two blocks may each declare their own `c`.
 */
internal object ClientCalls {

    /** @param same what makes two calls the same one: [text] without the blocks of code given to it ([withoutBlocks]) */
    data class Call(val type: String, val text: String, val line: Int, val same: String)

    /**
     * Calls in [new] on one of [types] that [old] (the same method on the base, if any) didn't make. A call that differs
     * only inside a block of code given to it was made before (phase 6a). [parents]: one per run of the rules
     * ([ChangedText.parents]), so a parent class is looked up once, not once per method.
     */
    fun added(old: PsiMethod?, new: PsiMethod, types: Set<String>, parents: ParentClasses = ParentClasses(new.project)): List<Call> {
        val before = old?.let { find(it, types, parents) }.orEmpty().groupingBy { it.same }.eachCount().toMutableMap()
        return find(new, types, parents).filter { call ->
            val left = before[call.same] ?: 0
            if (left > 0) before[call.same] = left - 1
            left == 0
        }
    }

    fun find(method: PsiMethod, types: Set<String>, parents: ParentClasses = ParentClasses(method.project)): List<Call> {
        val body = method.body ?: return emptyList()
        val lookup = Lookup(types, parents)
        val calls = ArrayList<Call>()
        body.accept(object : JavaRecursiveElementWalkingVisitor() {
            override fun visitMethodCallExpression(expression: PsiMethodCallExpression) {
                super.visitMethodCallExpression(expression)
                val parent = expression.parent
                if (parent is PsiReferenceExpression && parent.qualifierExpression == expression) return // inside a longer chain
                val type = lookup.ofChainStart(expression) ?: return
                if (type in types && !isSetup(expression)) calls += Call(type, Code.oneLine(expression.text), Code.line(expression), withoutBlocks(expression))
            }
        })
        return calls
    }

    /**
     * [chain]'s code on one line, with nothing between the braces of a lambda's block or an anonymous class: what is done
     * with the headers or the answer (`.headers(headers -> { .. })`) doesn't say what is called. A block given to `uri(..)`
     * or `url(..)` does, so it stays.
     */
    private fun withoutBlocks(chain: PsiMethodCallExpression): String {
        val text = StringBuilder(chain.text)
        val start = chain.textRange.startOffset
        val blocks = ArrayList<Pair<Int, Int>>()
        chain.accept(object : JavaRecursiveElementWalkingVisitor() {
            override fun visitElement(element: PsiElement) {
                val braces = when {
                    element is PsiExpressionList && (element.parent as? PsiMethodCallExpression)?.methodExpression?.referenceName in addresses -> return
                    element is PsiCodeBlock && element.parent is PsiLambdaExpression -> element.lBrace to element.rBrace
                    element is PsiAnonymousClass -> element.lBrace to element.rBrace
                    else -> null
                }
                val (open, close) = braces ?: return super.visitElement(element)
                if (open != null && close != null) blocks += open.textRange.endOffset - start to close.textRange.startOffset - start
            }
        })
        blocks.sortedByDescending { it.first }.forEach { (from, to) -> text.delete(from, to) }
        return Code.oneLine(text.toString(), Int.MAX_VALUE)
    }

    private val addresses = setOf("uri", "url")

    /**
     * A chain that sets the client up or asks about its settings, and so sends nothing: it starts with a setter, a getter
     * (`getMessageConverters().add(..)`, but RestTemplate's `getForObject` and `getForEntity` do send), `is..` or `close`,
     * or it only copies the client with other settings (`mutate()..build()`, `newBuilder()..build()`).
     */
    private fun isSetup(chainEnd: PsiMethodCallExpression): Boolean {
        val names = generateSequence(chainEnd) { it.methodExpression.qualifierExpression as? PsiMethodCallExpression }
            .map { it.methodExpression.referenceName.orEmpty() }.toList().asReversed()
        val first = names.first()
        return when {
            first in copies -> "build" !in names.dropLast(1)
            first.startsWith("getFor") -> false
            else -> first == "close" || accessor.containsMatchIn(first)
        }
    }

    private val copies = setOf("mutate", "newBuilder")
    private val accessor = Regex("^(set|get|is)[A-Z]")

    /** The types of the variables calls are made on, by the names written in the code: no resolving through the project. */
    private class Lookup(private val types: Set<String>, private val parents: ParentClasses) {

        fun ofChainStart(call: PsiMethodCallExpression): String? {
            var start: PsiExpression? = call.methodExpression.qualifierExpression
            while (start is PsiMethodCallExpression) start = start.methodExpression.qualifierExpression
            return when (start) {
                is PsiNewExpression -> start.classOrAnonymousClassReference?.referenceName
                is PsiReferenceExpression -> variableOf(start)?.let { typeOf(it, 0) }
                else -> null
            }
        }

        /** The variable [reference] names: `x`, `this.x` or `super.x`. */
        private fun variableOf(reference: PsiReferenceExpression): PsiVariable? {
            val name = reference.referenceName ?: return null
            return when (val qualifier = reference.qualifierExpression) {
                null -> local(reference, name) ?: field(reference, name, innermostOnly = false, own = true)
                is PsiThisExpression -> if (qualifier.qualifier == null) field(reference, name, innermostOnly = true, own = true) else null
                is PsiSuperExpression -> if (qualifier.qualifier == null) field(reference, name, innermostOnly = true, own = false) else null
                else -> null
            }
        }

        /** The nearest declaration of [name] around [at], inside its method (or lambda, loop, block, `try`, `catch`). */
        private fun local(at: PsiElement, name: String): PsiVariable? {
            var child: PsiElement = at
            while (true) {
                val scope = child.parent ?: return null
                val found: PsiVariable? = when (scope) {
                    is PsiCodeBlock -> scope.statements.takeWhile { it != child }
                        .filterIsInstance<PsiDeclarationStatement>()
                        .flatMap { it.declaredElements.filterIsInstance<PsiLocalVariable>() }
                        .lastOrNull { it.name == name }
                    is PsiForStatement -> (scope.initialization as? PsiDeclarationStatement)?.declaredElements
                        ?.filterIsInstance<PsiLocalVariable>()?.firstOrNull { it.name == name }
                    is PsiForeachStatement -> PsiTreeUtil.getChildOfType(scope, PsiParameter::class.java)?.takeIf { it.name == name }
                    is PsiTryStatement -> PsiTreeUtil.getChildOfType(scope, PsiResourceList::class.java)
                        ?.let { PsiTreeUtil.getChildrenOfTypeAsList(it, PsiResourceVariable::class.java) }?.firstOrNull { it.name == name }
                    is PsiCatchSection -> scope.parameter?.takeIf { it.name == name }
                    is PsiLambdaExpression -> scope.parameterList.parameters.firstOrNull { it.name == name }
                    is PsiMethod -> return scope.parameterList.parameters.firstOrNull { it.name == name }
                        // anything else declared in the method, a pattern variable (`x instanceof RestTemplate rt`) for one
                        ?: PsiTreeUtil.findChildrenOfType(scope.body, PsiVariable::class.java).firstOrNull { it !is PsiField && it.name == name }
                    is PsiClass -> return null
                    else -> null
                }
                if (found != null) return found
                child = scope
            }
        }

        /** A field of the classes around [at], innermost first, each before what it inherits. */
        private fun field(at: PsiElement, name: String, innermostOnly: Boolean, own: Boolean): PsiField? {
            val classes = Code.enclosingClasses(at).let { if (innermostOnly) it.take(1) else it }
            for (cls in classes) {
                if (own) cls.fields.firstOrNull { it.name == name }?.let { return it }
                parents.inheritedField(cls, name)?.let { return it }
            }
            return null
        }

        /** The simple type of [variable]: as written, or for `var` and an untyped lambda parameter, worked out. */
        private fun typeOf(variable: PsiVariable, depth: Int): String? {
            val element = variable.typeElement
            if (element != null && !element.isInferredType && element.text != "var") return Code.simpleType(variable)
            if (depth > MAX_DEPTH) return null
            return when {
                variable is PsiLocalVariable -> variable.initializer?.let { valueType(it, depth + 1) }
                variable is PsiParameter -> when (val scope = variable.declarationScope) {
                    is PsiForeachStatement -> scope.iteratedValue?.let { elementType(it, 0, 1) }
                    is PsiLambdaExpression -> lambdaParameterType(variable, scope)
                    else -> null
                }
                else -> null
            }
        }

        /** The type of what a `var` is given. */
        private fun valueType(value: PsiExpression, depth: Int): String? = when (value) {
            is PsiParenthesizedExpression -> value.expression?.let { valueType(it, depth) }
            is PsiTypeCastExpression -> value.castType?.text?.let(Code::simpleTypeName)
            is PsiNewExpression -> value.classOrAnonymousClassReference?.referenceName
            is PsiReferenceExpression -> variableOf(value)?.let { typeOf(it, depth) }
            is PsiMethodCallExpression -> madeBy(value)
            else -> null
        }

        /**
         * A client made by a static call on its class: one call that isn't a builder (`WebClient.create(..)`), or a chain
         * that ends with `build()` (`WebClient.builder().baseUrl(..).build()`). A call on a variable returns something else.
         */
        private fun madeBy(call: PsiMethodCallExpression): String? {
            val chain = ArrayList<PsiMethodCallExpression>()
            var start: PsiExpression? = call
            while (start is PsiMethodCallExpression) {
                chain += start
                start = start.methodExpression.qualifierExpression
            }
            val cls = (start as? PsiReferenceExpression)?.takeIf { variableOf(it) == null } ?: return null
            val name = cls.referenceName?.takeIf { it.firstOrNull()?.isUpperCase() == true } ?: return null
            val first = chain.last().methodExpression.referenceName.orEmpty()
            val last = chain.first().methodExpression.referenceName.orEmpty()
            return when {
                chain.size == 1 -> name.takeUnless { first.endsWith("uilder") }
                last == "build" -> name
                else -> null
            }
        }

        /** An untyped lambda parameter: from what the call taking the lambda is made on (`mirrors.forEach(m -> ..)`). */
        private fun lambdaParameterType(parameter: PsiParameter, lambda: PsiLambdaExpression): String? {
            val call = (lambda.parent as? PsiExpressionList)?.parent as? PsiMethodCallExpression ?: return null
            val over = call.methodExpression.qualifierExpression ?: return null
            val parameters = lambda.parameterList.parameters
            return elementType(over, parameters.indexOf(parameter), parameters.size)
        }

        /**
         * The client type among the generics written on the variable [over] starts from: the one at [index] when there are
         * as many generics as lambda parameters (`Map<String, RestTemplate>` and `(key, value)`), else the only client
         * type for a one-parameter lambda (`List<RestTemplate>`, `Map<String, RestTemplate>.values()`); an array's element.
         */
        private fun elementType(over: PsiExpression, index: Int, count: Int): String? {
            var start: PsiExpression? = over
            while (start is PsiMethodCallExpression) start = start.methodExpression.qualifierExpression
            val variable = (start as? PsiReferenceExpression)?.let(::variableOf) ?: return null
            val written = variable.typeElement?.text?.filterNot(Char::isWhitespace) ?: return null
            if (written.endsWith("[]")) return Code.simpleTypeName(written.removeSuffix("[]")).takeIf { count == 1 && it in types }
            val arguments = typeArguments(written).map { Code.simpleTypeName(it.removePrefix("?extends").removePrefix("?super")) }
            arguments.getOrNull(index)?.takeIf { arguments.size == count && it in types }?.let { return it }
            return if (count == 1) arguments.filter { it in types }.singleOrNull() else null
        }

        /** The top-level generics of a written type: `Map<String,List<X>>` → `String`, `List<X>`. */
        private fun typeArguments(written: String): List<String> {
            val open = written.indexOf('<').takeIf { it >= 0 } ?: return emptyList()
            val arguments = ArrayList<String>()
            var depth = 0
            var from = open + 1
            for (i in open + 1 until written.length) {
                when (written[i]) {
                    '<' -> depth++
                    '>' -> if (depth-- == 0) {
                        arguments += written.substring(from, i)
                        return arguments
                    }
                    ',' -> if (depth == 0) {
                        arguments += written.substring(from, i)
                        from = i + 1
                    }
                }
            }
            return arguments
        }
    }

    private const val MAX_DEPTH = 5
}
