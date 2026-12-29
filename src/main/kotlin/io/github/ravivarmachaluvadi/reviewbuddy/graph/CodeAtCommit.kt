package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiCall
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassInitializer
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiEnumConstant
import com.intellij.psi.PsiField
import com.intellij.psi.PsiMember
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiMethodReferenceExpression
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiNewExpression
import com.intellij.psi.util.PsiTreeUtil
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiff
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiffService
import io.github.ravivarmachaluvadi.reviewbuddy.diff.CompareScope
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedSymbolMapper
import io.github.ravivarmachaluvadi.reviewbuddy.psi.JavaMembers
import java.nio.file.Path

/**
 * Whether a call IntelliJ finds in today's code was there in the commit shown too (phase 7b). IntelliJ's indexes know only
 * the files on disk, so for an older commit a walk must not pass through a method, or a call, written later.
 *
 * Only files that are different today are looked at ([BranchDiff.since]). In those a method must have been in the commit,
 * and its code there either be the same or call something of the same name. What the name meant then isn't resolved: that
 * would need the commit's own indexes. So a call can be left out too many, one by a method that only moved to another
 * class for example, and the tabs say how many were.
 *
 * Call inside a read action.
 */
internal class CodeAtCommit(private val project: Project, private val root: Path, private val since: Map<String, String?>, private val textThen: Map<String, String?>) {

    /** The classes of a file as it was in the commit, by their full names. */
    private val files = HashMap<String, Map<String, PsiClass>>()

    /** Whether [caller]'s code in the commit called [callee], a method, field, initializer or (its constructor) a class. */
    fun called(caller: PsiElement, callee: PsiElement): Boolean {
        val callerThen = there(caller) ?: return false
        if (there(callee) == null) return false
        if (callerThen === caller || caller is PsiClass || sameCode(caller, callerThen)) return true
        return when {
            callee is PsiMethod && !callee.isConstructor -> callsName(callerThen, callee.name)
            callee is PsiMethod || callee is PsiClass -> {
                // A constructor may run another without naming it (`super(..)`, `this(..)`, or nothing), and an enum's constant its enum's
                val name = (callee as? PsiMethod)?.name ?: (callee as PsiClass).name
                (caller as? PsiMethod)?.isConstructor == true || caller is PsiEnumConstant ||
                    PsiTreeUtil.findChildrenOfAnyType(callerThen, PsiMethodReferenceExpression::class.java, PsiNewExpression::class.java).any { creates(it, name) }
            }
            else -> true // a constructor runs its class's initializers
        }
    }

    /**
     * Whether [caller] sent the message in the commit that it sends today, and [listener] listened to the same. Only the same
     * code says so: a name as it was then can't be looked up. The configuration files are always today's.
     */
    fun sent(caller: PsiElement, listener: PsiMethod?): Boolean {
        val then = there(caller) ?: return false
        return (then === caller || sameCode(caller, then)) && (listener == null || sameEntry(listener))
    }

    /** Whether [call] makes a [name]: `new X(..)`, `new X(..) { }` or `X::new`, not an array of them (phase 7p). */
    private fun creates(call: PsiElement, name: String?): Boolean = when (call) {
        is PsiMethodReferenceExpression -> call.isConstructor && call.qualifier?.text?.substringBefore('<')?.substringAfterLast('.') == name
        is PsiNewExpression -> !call.isArrayCreation && (call.classReference ?: call.anonymousClass?.baseClassReference)?.referenceName == name
        else -> false
    }

    /** The same for a library's method [name], which has no code here to compare. */
    fun called(caller: PsiElement, name: String): Boolean {
        val then = there(caller) ?: return false
        return then === caller || sameCode(caller, then) || callsName(then, name)
    }

    /**
     * The calls of [name] in [caller]'s code as it was in the commit, for the conditions they ran under (phase 7d); null when
     * that code is the same today, so that today's calls can be read. Of several methods of that name, those called with as
     * many arguments as [callee] takes, if there are any.
     */
    fun callsThen(caller: PsiElement, callee: PsiElement?, name: String): List<PsiElement>? {
        val then = there(caller) ?: return emptyList()
        if (then === caller || caller is PsiClass || sameCode(caller, then)) return null
        val creates = callee is PsiClass || (callee as? PsiMethod)?.isConstructor == true
        val calls = PsiTreeUtil.findChildrenOfAnyType(then, PsiMethodCallExpression::class.java, PsiMethodReferenceExpression::class.java, PsiNewExpression::class.java).filter {
            when {
                creates -> creates(it, name)
                it is PsiMethodCallExpression -> it.methodExpression.referenceName == name
                else -> it is PsiMethodReferenceExpression && it.referenceName == name
            }
        }
        val parameters = (callee as? PsiMethod)?.takeUnless { it.isVarArgs }?.parameterList?.parametersCount ?: return calls
        return calls.filter { it !is PsiCall || it.argumentList?.expressionCount == parameters }.ifEmpty { calls }
    }

    /**
     * Whether what makes [method] an entry point was the same: its annotations, and its class's with what that extends; the
     * same of the project's methods it overrides, which can carry the mapping. Today's address would be a wrong name else.
     */
    fun sameEntry(method: PsiMethod): Boolean = (listOf(method) + CallTargets.projectSuperMethods(method)).all { today ->
        val then = there(today)
        then === today || then is PsiMethod && declaration(today) == declaration(then)
    }

    private fun declaration(method: PsiMethod): List<List<String>> = listOf(method.modifierList.annotations.flatMap { JavaMembers.tokens(it) }) +
        generateSequence(method.containingClass) { it.containingClass }.flatMap { cls ->
            listOf(cls.modifierList?.annotations.orEmpty().flatMap { JavaMembers.tokens(it) }) + listOfNotNull(cls.extendsList, cls.implementsList).map { JavaMembers.tokens(it) }
        }

    /** [today]'s code in the commit: itself when its file is the same, null when it wasn't there. */
    private fun there(today: PsiElement): PsiElement? {
        val path = FlowCode.inRepository(root, today.containingFile?.virtualFile?.path) ?: return today
        if (path !in since) return today
        val classes = files.getOrPut(path) { read(path) }
        val cls = today as? PsiClass ?: (today as? PsiMember)?.containingClass ?: return null
        val fqn = cls.qualifiedName ?: return null
        val clsThen = classes[fqn] ?: return null
        return when (today) {
            is PsiMethod -> JavaMembers.sameIn(clsThen, today) ?: clsThen.takeIf { today.isConstructor && !today.hasParameters() && it.constructors.isEmpty() }
            is PsiField -> JavaMembers.fields(clsThen).firstOrNull { it.name == today.name }
            is PsiClassInitializer -> clsThen.initializers.filter { isStatic(it) == isStatic(today) }.let { all -> all.firstOrNull { sameCode(today, it) } ?: all.firstOrNull() }
            // Standing for the constructor Java writes: the commit may have had one written out, without parameters
            is PsiClass -> clsThen.takeIf { it.constructors.isEmpty() || it.constructors.any { constructor -> !constructor.hasParameters() } }
            else -> null
        }
    }

    private fun read(path: String): Map<String, PsiClass> {
        val text = textThen[path] ?: return emptyMap()
        return JavaMembers.classes(ChangedSymbolMapper.parse(project, path.substringAfterLast('/'), text)).associateBy { it.qualifiedName!! }
    }

    private fun isStatic(initializer: PsiClassInitializer) = initializer.hasModifierProperty(PsiModifier.STATIC)

    private fun sameCode(today: PsiElement, then: PsiElement): Boolean = JavaMembers.tokens(today) == JavaMembers.tokens(then)

    /** `name(..)`, `x.name(..)` or `X::name` anywhere in [code]; a variable of that name, or a comment, isn't a call. */
    private fun callsName(code: PsiElement, name: String): Boolean {
        if (code is PsiMethod && code.body == null) return false
        val within = (code as? PsiMethod)?.body ?: code
        return PsiTreeUtil.findChildrenOfAnyType(within, PsiMethodCallExpression::class.java, PsiMethodReferenceExpression::class.java).any {
            when (it) {
                is PsiMethodCallExpression -> it.methodExpression.referenceName == name
                is PsiMethodReferenceExpression -> it.referenceName == name
                else -> false
            }
        }
    }

    companion object {

        /** Null when today's code is what is compared, or no Java file is different today: every call then counts. Runs git. */
        fun of(project: Project, root: Path?, diff: BranchDiff): CodeAtCommit? {
            if (root == null || diff.scope !is CompareScope.Commit) return null
            val java = diff.since.filterKeys { it.endsWith(".java") }
            if (java.isEmpty()) return null
            val before = java.mapNotNull { (now, then) -> then?.let { now to it } }
            val texts = project.service<BranchDiffService>().fileTexts(root, before.map { (_, then) -> diff.head to then })
            return CodeAtCommit(project, root, java, before.map { it.first }.zip(texts).toMap())
        }
    }
}
