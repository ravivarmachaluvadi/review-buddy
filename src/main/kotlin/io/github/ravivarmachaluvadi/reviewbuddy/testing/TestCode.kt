package io.github.ravivarmachaluvadi.reviewbuddy.testing

import com.intellij.psi.PsiAssignmentExpression
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassObjectAccessExpression
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiExpression
import com.intellij.psi.PsiExpressionList
import com.intellij.psi.PsiJavaCodeReferenceElement
import com.intellij.psi.PsiLiteralExpression
import com.intellij.psi.PsiMember
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiModifierListOwner
import com.intellij.psi.PsiNewExpression
import com.intellij.psi.PsiReferenceExpression
import com.intellij.psi.PsiResourceExpression
import com.intellij.psi.PsiResourceListElement
import com.intellij.psi.PsiSuperExpression
import com.intellij.psi.PsiThisExpression
import com.intellij.psi.PsiTypes
import com.intellij.psi.PsiVariable
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.InheritanceUtil
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.util.PsiTypesUtil
import com.intellij.psi.util.PsiUtil
import io.github.ravivarmachaluvadi.reviewbuddy.graph.CallGraphBuilder
import io.github.ravivarmachaluvadi.reviewbuddy.graph.CallTargets
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ProjectCode

/**
 * What a test framework runs, by the annotations' simple names as written: JUnit 3 to 5, TestNG, jqwik. An annotation of its own that a
 * project puts one of these on (kafka's `@ClusterTest` carries `@TestTemplate`) stands for it (phase 7p). Call inside a read action.
 */
internal object TestCode {

    private val tests = setOf("Test", "ParameterizedTest", "RepeatedTest", "TestFactory", "TestTemplate", "Theory", "Property")
    private val aroundEach = setOf("BeforeEach", "Before", "BeforeMethod", "AfterEach", "After", "AfterMethod")
    private val around = aroundEach +
        setOf("BeforeAll", "BeforeClass", "BeforeTest", "BeforeGroups", "BeforeSuite", "AfterAll", "AfterClass", "AfterTest", "AfterGroups", "AfterSuite")
    private val off = setOf("Disabled", "Ignore")
    private val quiet = setOf("SuppressWarnings", "SafeVarargs", "SneakyThrows")

    /**
     * Whether a test framework runs [code]: a test, a method it runs around the tests, or the fields and constructor of a
     * class with such methods. Not when the method or a class around it is switched off (`@Disabled`, `@Ignore`), nor what
     * runs around each test when all of those are (phase 7p).
     */
    fun runs(code: CallGraphBuilder.Code): Boolean = when (code) {
        is CallGraphBuilder.MethodCode -> ProjectCode.isTest(code.method) && !isOff(code.method) &&
            if (code.method.isConstructor) hasTests(code.method.containingClass) else isRun(code.method) && !(runsAroundEach(code.method) && isAllOff(code.method.containingClass))
        is CallGraphBuilder.InitCode -> ProjectCode.isTest(code.member) && !isOff(code.cls) && hasTests(code.cls)
        is CallGraphBuilder.DefaultConstructor -> false // what its fields run is found at the field
    }

    fun isTest(method: PsiMethod): Boolean = means(method, tests) || isJUnit3(method) || isTestNg(method)

    /** Whether [method] runs only when code of its class calls it: no framework's annotation above it, and no parent that knows it. */
    fun isHelper(method: PsiMethod): Boolean = !method.isConstructor && !isRun(method) && method.findSuperMethods().isEmpty() &&
        method.modifierList.annotations.all { it.nameReferenceElement?.referenceName in quiet }

    private fun isRun(method: PsiMethod) = isTest(method) || means(method, around) || runsAroundEach(method)

    /** JUnit 3 goes by the name (phase 7p). */
    private fun runsAroundEach(method: PsiMethod): Boolean = means(method, aroundEach) ||
        (method.name == "setUp" || method.name == "tearDown") && !method.hasParameters() && extendsTestCase(method.containingClass)

    /** Whether a framework makes a [cls]: for tests of its own or inherited, for those of a class inside it, or as part of a child that has some (phase 7p). */
    private fun hasTests(cls: PsiClass?): Boolean = cls != null && (hasOwnTests(cls) || CallTargets.inheritorsOf(cls).any { !isOff(it) && hasOwnTests(it) })

    private fun hasOwnTests(cls: PsiClass): Boolean =
        cls.allMethods.any(::isRun) || cls.innerClasses.any { !it.hasModifierProperty(PsiModifier.STATIC) && !isOff(it) && hasOwnTests(it) }

    /** Whether [cls] has tests, inherited or in a class inside it or in a child too, and every one is switched off. */
    private fun isAllOff(cls: PsiClass?): Boolean {
        val tests = sequenceOf(cls ?: return false).plus(CallTargets.inheritorsOf(cls)).flatMap(::testsIn)
        return tests.any() && tests.all(::isOff)
    }

    private fun testsIn(cls: PsiClass): Sequence<PsiMethod> =
        cls.allMethods.asSequence().filter(::isTest) + cls.innerClasses.asSequence().filterNot { it.hasModifierProperty(PsiModifier.STATIC) }.flatMap(::testsIn)

    private fun isJUnit3(method: PsiMethod): Boolean =
        method.name.startsWith("test") && !method.hasParameters() && method.hasModifierProperty(PsiModifier.PUBLIC) && extendsTestCase(method.containingClass)

    /** TestNG runs all public methods of a class with `@Test` above it or a parent of it, but those that give a value; JUnit allows it on methods only. */
    private fun isTestNg(method: PsiMethod): Boolean = method.returnType == PsiTypes.voidType() && method.hasModifierProperty(PsiModifier.PUBLIC) &&
        !method.hasModifierProperty(PsiModifier.STATIC) && !means(method, around) && withParents(method.containingClass).any { has(it, setOf("Test")) }

    /** [cls], its parent, and so on. Code that isn't finished can have a class that is its own parent. */
    private fun withParents(cls: PsiClass?): Sequence<PsiClass> = HashSet<PsiClass>().let { seen -> generateSequence(cls) { it.superClass }.takeWhile(seen::add) }

    /** By the name written, so that it works before the build's libraries are there. */
    private fun extendsTestCase(cls: PsiClass?): Boolean =
        withParents(cls).any { c -> c.extendsList?.referenceElements.orEmpty().any { it.referenceName == "TestCase" } }

    private fun isOff(member: PsiMember): Boolean = generateSequence(member) { it.containingClass }.any { means(it, off) } || isNotEnabled(member)

    /** TestNG's `@Test(enabled = false)`, above the method or, when it has no `@Test` of its own, above its class or the nearest parent with one. */
    private fun isNotEnabled(member: PsiMember): Boolean =
        (if (member is PsiClass) withParents(member) else sequenceOf(member) + withParents(member.containingClass))
            .firstNotNullOfOrNull { one -> one.modifierList?.annotations?.find { it.nameReferenceElement?.referenceName == "Test" } }
            ?.findDeclaredAttributeValue("enabled")?.text == "false"

    /** Whether [owner] has an annotation of these [names], or one that stands for such a one. */
    private fun means(owner: PsiModifierListOwner, names: Set<String>): Boolean = has(owner, names) ||
        owner.modifierList?.annotations.orEmpty().any { one -> (one.nameReferenceElement?.resolve() as? PsiClass)?.let(::standsFor).orEmpty().any(names::contains) }

    /** The names of the annotations above [annotation], and of those above them. */
    private fun standsFor(annotation: PsiClass): Set<String> = CachedValuesManager.getCachedValue(annotation) {
        val found = LinkedHashSet<String>()
        fun above(one: PsiClass) {
            for (next in one.modifierList?.annotations.orEmpty()) if (found.add(next.nameReferenceElement?.referenceName ?: continue)) (next.nameReferenceElement?.resolve() as? PsiClass)?.let(::above)
        }
        above(annotation)
        CachedValueProvider.Result.create(found, PsiModificationTracker.MODIFICATION_COUNT)
    }

    fun has(owner: PsiModifierListOwner, names: Set<String>): Boolean =
        owner.modifierList?.annotations.orEmpty().any { it.nameReferenceElement?.referenceName in names }
}

/**
 * Whether a call runs the project's code or a mock (Mockito, by the names written). It depends on the test only when other code
 * makes the call: worked out once per call, then asked for each test's [Mocks]. Call inside a read action.
 */
internal sealed interface Receiver {

    /** Runs the project's code whatever the test does: `this.call()`, a call on the test's own real object. */
    data object Real : Receiver

    /** A call the test itself makes on a mock, or that isn't one: `verify(x).call()`, `when(x.call()).thenReturn(1)`. */
    data object Mock : Receiver

    /** A static method of [cls]: real unless the test replaces those (`mockStatic`). */
    data class Static(val cls: PsiClass) : Receiver

    /** `new X()` of [cls]: runs its constructor unless the test makes each a mock (`mockConstruction`). */
    data class New(val cls: PsiClass) : Receiver

    /** A call on some [type]: on the mock, when the test has one that fits there. What a mock with deep stubs gives, [from] its type, is one too. */
    data class Object(val type: PsiClass, val from: List<PsiClass> = emptyList()) : Receiver

    companion object {
        /** `verify(x).call()`, `doReturn(1).when(x).call()`, BDDMockito's `then(x).should().call()` and `willReturn(1).given(x).call()`. */
        private val stubbing = setOf("verify", "when", "given")

        fun of(reference: PsiElement?): Receiver {
            if (reference is PsiResourceListElement) return closed(reference)
            ((reference as? PsiJavaCodeReferenceElement)?.parent as? PsiNewExpression)?.takeIf { it.classReference == reference }?.let(::made)?.let { return it }
            val call = reference as? PsiReferenceExpression ?: return Real
            val target = call.resolve() as? PsiMethod
            if (target?.hasModifierProperty(PsiModifier.STATIC) == true) return target.containingClass?.let(::Static) ?: Real
            val qualifier = call.qualifierExpression ?: return Real
            if (qualifier is PsiThisExpression || qualifier is PsiSuperExpression) return Real
            // `Shop::open` runs on each Shop it is handed, `Shop::new` makes one
            ((qualifier as? PsiReferenceExpression)?.resolve() as? PsiClass)?.let { return if (target?.isConstructor != false) New(it) else Object(it) }
            if (ProjectCode.isTest(call)) {
                if ((qualifier as? PsiMethodCallExpression)?.let(::isStubbing) == true) return Mock
                val variable = (qualifier as? PsiReferenceExpression)?.resolve() as? PsiVariable
                if (variable != null) return if (Mocks.isMock(variable) || isAnswered(call) && !Mocks.isReal(variable)) Mock else Real
                if (isAnswered(call)) return Mock
            }
            return PsiTypesUtil.getPsiClass(qualifier.type)?.let { Object(it, giving(qualifier)) } ?: Real
        }

        /** What `try (X x = …)` closes at its end: no call is written there. */
        private fun closed(resource: PsiResourceListElement): Receiver {
            val value = (resource as? PsiResourceExpression)?.expression
            val variable = resource as? PsiVariable ?: (value as? PsiReferenceExpression)?.resolve() as? PsiVariable
            if (variable != null && ProjectCode.isTest(resource)) return if (Mocks.isMock(variable)) Mock else Real
            ((variable?.initializer ?: value) as? PsiNewExpression)?.let(::made)?.let { return it }
            return PsiTypesUtil.getPsiClass(resource.type)?.let { Object(it) } ?: Real
        }

        /** The types in the chain that gives [value]: `shop.orders()` comes from a Shop. */
        private fun giving(value: PsiExpression): List<PsiClass> =
            generateSequence(value) { (it as? PsiMethodCallExpression)?.methodExpression?.qualifierExpression }.drop(1).mapNotNull { PsiTypesUtil.getPsiClass(it.type) }.toList()

        /** `when(x.call()).thenReturn(1)`, `given(x.call()).willReturn(1)`: only a mock's answer can be set, or a spy's (another library's `given(x)` sets none). */
        private fun isAnswered(call: PsiReferenceExpression): Boolean {
            val setting = ((call.parent as? PsiMethodCallExpression)?.parent as? PsiExpressionList)?.parent as? PsiMethodCallExpression ?: return false
            val answer = (setting.parent as? PsiReferenceExpression)?.referenceName ?: return false
            return when (setting.methodExpression.referenceName) {
                "when" -> answer.startsWith("then")
                "given" -> answer.startsWith("will")
                else -> false
            }
        }

        private fun made(creation: PsiNewExpression): Receiver? = PsiTypesUtil.getPsiClass(creation.type)?.let(::New)

        /** All but `should()` name the mock: a project's own `when()` without one is an ordinary call. */
        private fun isStubbing(call: PsiMethodCallExpression): Boolean {
            val name = call.methodExpression.referenceName
            return name == "should" || (name in stubbing && !call.argumentList.isEmpty)
        }
    }
}

/**
 * What one test replaces by mocks: calls to those don't run the project's code. One with `CALLS_REAL_METHODS` runs it, as a spy does, so
 * it isn't among them. Call inside a read action.
 *
 * @param objects classes the test has a mock of
 * @param statics classes whose static methods it replaces (`mockStatic(X.class)`)
 * @param deep those of [objects] that give a mock for whatever they are asked (`RETURNS_DEEP_STUBS`)
 * @param made classes of which each new object is a mock (`mockConstruction(X.class)`): those are in [objects] too
 */
internal data class Mocks(val objects: Set<PsiClass>, val statics: Set<PsiClass>, val made: Set<PsiClass>, val deep: Set<PsiClass>) {

    private val replaced = HashMap<PsiClass, Boolean>()

    /** Whether none of [calls], those one piece of code makes to a method, runs the method in this test. */
    fun stop(calls: List<Receiver>): Boolean = calls.all { call ->
        when (call) {
            Receiver.Real -> false
            Receiver.Mock -> true
            is Receiver.Static -> call.cls in statics
            is Receiver.New -> call.cls in made
            is Receiver.Object -> objects.isNotEmpty() && replaced.getOrPut(call.type) { fits(objects, call.type) } || call.from.any { fits(deep, it) }
        }
    }

    private fun fits(mocks: Set<PsiClass>, type: PsiClass): Boolean = mocks.any { InheritanceUtil.isInheritorOrSelf(it, type, true) }

    companion object {
        private val annotations = setOf("Mock", "MockBean", "MockitoBean")
        private val real = setOf("Spy", "SpyBean", "MockitoSpyBean", "InjectMocks")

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
            val made = LinkedHashSet<PsiClass>()
            val deep = LinkedHashSet<PsiClass>()
            for (cls in classes) {
                val fields = cls.fields.filter(::isMockField)
                fields.mapNotNullTo(objects) { PsiTypesUtil.getPsiClass(it.type) }
                fields.filter { DEEP in it.modifierList?.text.orEmpty() }.mapNotNullTo(deep) { PsiTypesUtil.getPsiClass(it.type) }
            }
            for (call in code(own, classes).flatMap { PsiTreeUtil.findChildrenOfType(it, PsiMethodCallExpression::class.java) }) {
                val runs = REAL in call.argumentList.text
                when (call.methodExpression.referenceName.takeUnless { runs && it != "mockConstruction" }) {
                    "mock" -> mocked(call)?.let { objects += it; if (DEEP in call.argumentList.text) deep += it }
                    "mockStatic" -> mocked(call)?.let(statics::add)
                    "mockConstruction", "mockConstructionWithAnswer" -> mocked(call)?.let { made += it; if (!runs) objects += it }
                }
            }
            return Mocks(objects, statics, made, deep)
        }

        /**
         * What may run when the test [own] of these [classes] does: all but the other tests and the helpers that only those call. Their mocks
         * say nothing about this one.
         */
        private fun code(own: PsiMember?, classes: Set<PsiClass>): List<PsiElement> {
            val all = classes.flatMap { cls -> cls.fields.toList<PsiMember>() + cls.initializers + cls.methods.filter { it == own || !TestCode.isTest(it) } }
            val (helpers, code) = all.partition { it is PsiMethod && it.name != own?.name && TestCode.isHelper(it) }
            val waiting = helpers.groupByTo(HashMap()) { it.name }
            return generateSequence(code) { now -> now.flatMap(::namesIn).mapNotNull { waiting.remove(it) }.flatten().ifEmpty { null } }.flatten().toList()
        }

        /** The names [code] uses, also in a string: `@MethodSource("shops")`. */
        private fun namesIn(code: PsiElement): List<String> =
            PsiTreeUtil.findChildrenOfAnyType(code, PsiReferenceExpression::class.java, PsiLiteralExpression::class.java)
                .mapNotNull { if (it is PsiReferenceExpression) it.referenceName else ((it as PsiLiteralExpression).value as? String)?.substringAfterLast('#') }

        /** `mock(X.class)`, or `X x = mock()`. */
        private fun mocked(call: PsiMethodCallExpression): PsiClass? {
            val first = call.argumentList.expressions.firstOrNull()
            if (first is PsiClassObjectAccessExpression) return (first.operand.type as? PsiClassType)?.resolve()
            return (call.parent as? PsiVariable)?.let { PsiTypesUtil.getPsiClass(it.type) }
        }

        fun isMock(variable: PsiVariable): Boolean = isMockField(variable) || isGiven(variable) { called(it) == "mock" && REAL !in it!!.text }

        private fun isMockField(variable: PsiVariable): Boolean = TestCode.has(variable, annotations) && REAL !in variable.modifierList?.text.orEmpty()

        /** Whether the test itself makes the object: a real one or a spy. */
        fun isReal(variable: PsiVariable): Boolean = TestCode.has(variable, real) || isGiven(variable) { it is PsiNewExpression || called(it) == "spy" || called(it) == "mock" && REAL in it!!.text }

        /** Whether [variable] is given a value that is [such]. */
        private fun isGiven(variable: PsiVariable, such: (PsiExpression?) -> Boolean): Boolean {
            if (such(PsiUtil.skipParenthesizedExprDown(variable.initializer))) return true
            val around = generateSequence(PsiTreeUtil.getParentOfType(variable, PsiClass::class.java)) { it.containingClass }.lastOrNull() ?: return false
            return PsiTreeUtil.findChildrenOfType(around, PsiAssignmentExpression::class.java)
                .any { such(PsiUtil.skipParenthesizedExprDown(it.rExpression)) && (it.lExpression as? PsiReferenceExpression)?.resolve() == variable }
        }

        private fun called(expression: PsiExpression?): String? = (expression as? PsiMethodCallExpression)?.methodExpression?.referenceName

        private const val DEEP = "RETURNS_DEEP_STUBS"
        private const val REAL = "CALLS_REAL_METHODS"
    }
}
