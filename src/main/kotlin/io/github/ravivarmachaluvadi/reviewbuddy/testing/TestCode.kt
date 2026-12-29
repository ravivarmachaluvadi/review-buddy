package io.github.ravivarmachaluvadi.reviewbuddy.testing

import com.intellij.psi.PsiAssignmentExpression
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassObjectAccessExpression
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiExpression
import com.intellij.psi.PsiMember
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiModifierListOwner
import com.intellij.psi.PsiParenthesizedExpression
import com.intellij.psi.PsiReferenceExpression
import com.intellij.psi.PsiSuperExpression
import com.intellij.psi.PsiThisExpression
import com.intellij.psi.PsiVariable
import com.intellij.psi.util.InheritanceUtil
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.util.PsiTypesUtil
import io.github.ravivarmachaluvadi.reviewbuddy.graph.CallGraphBuilder
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ProjectCode

/**
 * What a test framework runs, by the annotations' simple names as written: JUnit 3 to 5, TestNG, jqwik. Call inside a read
 * action.
 */
internal object TestCode {

    private val tests = setOf("Test", "ParameterizedTest", "RepeatedTest", "TestFactory", "TestTemplate", "Theory", "Property")
    private val around = setOf(
        "BeforeEach", "Before", "BeforeAll", "BeforeClass", "BeforeMethod",
        "AfterEach", "After", "AfterAll", "AfterClass", "AfterMethod",
    )
    private val off = setOf("Disabled", "Ignore")

    /**
     * Whether a test framework runs [code]: a test, a method it runs around the tests, or the fields and constructor of a
     * class with such methods. Not when the method or a class around it is switched off (`@Disabled`, `@Ignore`).
     */
    fun runs(code: CallGraphBuilder.Code): Boolean = when (code) {
        is CallGraphBuilder.MethodCode -> ProjectCode.isTest(code.method) && !isOff(code.method) &&
            if (code.method.isConstructor) hasTests(code.method.containingClass) else isRun(code.method)
        is CallGraphBuilder.InitCode -> ProjectCode.isTest(code.member) && !isOff(code.cls) && hasTests(code.cls)
        is CallGraphBuilder.DefaultConstructor -> false // what its fields run is found at the field
    }

    fun isTest(method: PsiMethod): Boolean = has(method, tests) || isJUnit3(method)

    private fun isRun(method: PsiMethod) = isTest(method) || has(method, around)

    private fun hasTests(cls: PsiClass?): Boolean = cls?.methods.orEmpty().any(::isRun)

    private fun isJUnit3(method: PsiMethod): Boolean =
        method.name.startsWith("test") && !method.hasParameters() && method.hasModifierProperty(PsiModifier.PUBLIC) && extendsTestCase(method.containingClass)

    /** By the name written, so that it works before the build's libraries are there. */
    private fun extendsTestCase(cls: PsiClass?): Boolean =
        generateSequence(cls) { it.superClass }.take(20).any { c -> c.extendsList?.referenceElements.orEmpty().any { it.referenceName == "TestCase" } }

    private fun isOff(member: PsiMember): Boolean = generateSequence(member) { it.containingClass }.any { has(it, off) }

    fun has(owner: PsiModifierListOwner, names: Set<String>): Boolean =
        owner.modifierList?.annotations.orEmpty().any { it.nameReferenceElement?.referenceName in names }
}

/**
 * Whether a call runs the project's code or a mock (Mockito, by the names written). It depends on the test only when other code
 * makes the call: worked out once per call, then asked for each test's [Mocks]. Call inside a read action.
 */
internal sealed interface Receiver {

    /** Runs the project's code whatever the test does: `new X()`, `this.call()`, a call on the test's own real object. */
    data object Real : Receiver

    /** A call the test itself makes on a mock, or that isn't one: `verify(x).call()`. */
    data object Mock : Receiver

    /** A static method of [cls]: real unless the test replaces those (`mockStatic`). */
    data class Static(val cls: PsiClass) : Receiver

    /** A call on some [type]: on the mock, when the test has one that fits there. */
    data class Object(val type: PsiClass) : Receiver

    companion object {
        /** `verify(x).call()`, `doReturn(1).when(x).call()`, BDDMockito's `then(x).should().call()` and `willReturn(1).given(x).call()`. */
        private val stubbing = setOf("verify", "when", "given")

        fun of(reference: PsiElement?): Receiver {
            val call = reference as? PsiReferenceExpression ?: return Real
            val target = call.resolve() as? PsiMethod
            if (target?.hasModifierProperty(PsiModifier.STATIC) == true) return target.containingClass?.let(::Static) ?: Real
            val qualifier = call.qualifierExpression ?: return Real
            if (qualifier is PsiThisExpression || qualifier is PsiSuperExpression) return Real
            if (ProjectCode.isTest(call)) {
                if ((qualifier as? PsiMethodCallExpression)?.let(::isStubbing) == true) return Mock
                ((qualifier as? PsiReferenceExpression)?.resolve() as? PsiVariable)?.let { return if (Mocks.isMock(it)) Mock else Real }
            }
            return PsiTypesUtil.getPsiClass(qualifier.type)?.let(::Object) ?: Real
        }

        /** All but `should()` name the mock: a project's own `when()` without one is an ordinary call. */
        private fun isStubbing(call: PsiMethodCallExpression): Boolean {
            val name = call.methodExpression.referenceName
            return name == "should" || (name in stubbing && !call.argumentList.isEmpty)
        }
    }
}

/**
 * What one test replaces by mocks: calls to those don't run the project's code. Call inside a read action.
 *
 * @param objects classes the test has a mock of
 * @param statics classes whose static methods it replaces (`mockStatic(X.class)`)
 */
internal data class Mocks(val objects: Set<PsiClass>, val statics: Set<PsiClass>) {

    private val replaced = HashMap<PsiClass, Boolean>()

    /** Whether none of [calls], those one piece of code makes to a method, runs the method in this test. */
    fun stop(calls: List<Receiver>): Boolean = calls.all { call ->
        when (call) {
            Receiver.Real -> false
            Receiver.Mock -> true
            is Receiver.Static -> call.cls in statics
            is Receiver.Object -> objects.isNotEmpty() && replaced.getOrPut(call.type) { objects.any { InheritanceUtil.isInheritorOrSelf(it, call.type, true) } }
        }
    }

    companion object {
        private val annotations = setOf("Mock", "MockBean", "MockitoBean")

        /** [test]'s mocks: its class's (also its parents' and the classes around it), and those the test itself makes. */
        fun of(test: CallGraphBuilder.Code): Mocks {
            val (own, start) = when (test) {
                is CallGraphBuilder.MethodCode -> test.method to test.method.containingClass
                is CallGraphBuilder.InitCode -> test.member to test.cls
                is CallGraphBuilder.DefaultConstructor -> null to test.cls
            }
            val classes = LinkedHashSet<PsiClass>()
            generateSequence(start) { it.containingClass }.forEach { around ->
                generateSequence(around) { it.superClass }.takeWhile { ProjectCode.isSource(it) && it !in classes }.forEach(classes::add)
            }
            val objects = LinkedHashSet<PsiClass>()
            val statics = LinkedHashSet<PsiClass>()
            for (cls in classes) {
                cls.fields.filter { TestCode.has(it, annotations) }.mapNotNullTo(objects) { PsiTypesUtil.getPsiClass(it.type) }
                // Another test's own mocks say nothing about this one
                val code: List<PsiElement> = cls.fields.toList() + cls.initializers + cls.methods.filter { it == own || !TestCode.isTest(it) }
                for (call in code.flatMap { PsiTreeUtil.findChildrenOfType(it, PsiMethodCallExpression::class.java) }) {
                    when (call.methodExpression.referenceName) {
                        "mock" -> mocked(call)?.let(objects::add)
                        "mockStatic" -> mocked(call)?.let(statics::add)
                    }
                }
            }
            return Mocks(objects, statics)
        }

        /** `mock(X.class)`, or `X x = mock()`. */
        private fun mocked(call: PsiMethodCallExpression): PsiClass? {
            val first = call.argumentList.expressions.firstOrNull()
            if (first is PsiClassObjectAccessExpression) return (first.operand.type as? PsiClassType)?.resolve()
            return (call.parent as? PsiVariable)?.let { PsiTypesUtil.getPsiClass(it.type) }
        }

        fun isMock(variable: PsiVariable): Boolean {
            if (TestCode.has(variable, annotations) || isMockCall(variable.initializer)) return true
            val around = generateSequence(PsiTreeUtil.getParentOfType(variable, PsiClass::class.java)) { it.containingClass }.lastOrNull() ?: return false
            return PsiTreeUtil.findChildrenOfType(around, PsiAssignmentExpression::class.java)
                .any { isMockCall(it.rExpression) && (it.lExpression as? PsiReferenceExpression)?.resolve() == variable }
        }

        private fun isMockCall(expression: PsiExpression?): Boolean = when (expression) {
            is PsiParenthesizedExpression -> isMockCall(expression.expression)
            is PsiMethodCallExpression -> expression.methodExpression.referenceName == "mock"
            else -> false
        }
    }
}
