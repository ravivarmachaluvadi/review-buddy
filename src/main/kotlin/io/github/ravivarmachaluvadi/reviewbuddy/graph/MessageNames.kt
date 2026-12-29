package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.impl.LoadTextUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.JavaTokenType
import com.intellij.psi.PsiAnnotationMemberValue
import com.intellij.psi.PsiAssignmentExpression
import com.intellij.psi.PsiCodeBlock
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiExpression
import com.intellij.psi.PsiField
import com.intellij.psi.PsiLocalVariable
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiModifierListOwner
import com.intellij.psi.PsiParameter
import com.intellij.psi.PsiPolyadicExpression
import com.intellij.psi.PsiReferenceExpression
import com.intellij.psi.PsiVariable
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScopesCore
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.util.PsiUtil
import io.github.ravivarmachaluvadi.reviewbuddy.hints.ConfigKeys

/** What a piece of code or configuration gives as a name (phase 7c). */
internal sealed interface Name {

    /**
     * @param id two of them name the same thing when these are equal. A key of the configuration without one certain value
     *   stands in it for itself, together with its application: `${topic}` is the same on both sides there, and nowhere else
     * @param text for the reviewer
     * @param written the same without values from configuration files: a key instead ([MessageName.written])
     * @param doubt which key has no certain value, in words
     */
    data class Known(val id: String, val text: String = id, val written: String = text, val doubt: String? = null) : Name {
        operator fun plus(other: Known) = Known(id + other.id, text + other.text, written + other.written, doubt ?: other.doubt)
    }

    data class Unknown(val why: String) : Name
}

/**
 * The names the project's code gives to topics and queues: a constant, a variable that never changes, or a value of the
 * application's configuration files (`@Value("${topics.orders}")`, a `@ConfigurationProperties` class, `${…}` in an annotation).
 *
 * An application is the folder with `src/main` in it. Its files `application*` and `bootstrap*` (YAML or properties) are
 * read, whatever their profile: a key counts as a name only when all of them agree. A module with no such file, as a
 * library has none, takes the project's.
 *
 * One of these reads the code of one moment: inside read actions, and only while nothing is edited.
 */
internal class MessageNames(private val project: Project) {

    private val configs = HashMap<String, Map<String, Set<String?>>>()

    /** Every configuration file of main code, by its application. */
    private val files: Map<String, List<VirtualFile>> by lazy {
        val scope = GlobalSearchScopesCore.projectProductionScope(project)
        listOf("yml", "yaml", "properties").flatMap { FilenameIndex.getAllFilesByExt(project, it, scope) }
            .filter { CONFIG_FILE.matches(it.name) && it.length <= LARGEST_FILE && !TEST_FOLDER.containsMatchIn(it.path) }.sortedBy { it.path }.groupBy(::application)
    }

    /** The folder of the application [element] belongs to. */
    fun application(element: PsiElement): String = element.containingFile?.originalFile?.virtualFile?.let(::application).orEmpty()

    fun application(file: VirtualFile): String {
        val main = file.path.lastIndexOf("/src/main/")
        return if (main >= 0) file.path.substring(0, main) else ProjectFileIndex.getInstance(project).getContentRootForFile(file)?.path.orEmpty()
    }

    /** The values [key] has in the configuration of [application], as written; one that isn't a single value is null. */
    fun values(application: String, key: String): Set<String?> = config(application)[plain(key)].orEmpty()

    private fun config(application: String): Map<String, Set<String?>> = configs.getOrPut(application) {
        val found = LinkedHashMap<String, LinkedHashSet<String?>>()
        for (file in files[application] ?: files.values.flatten()) {
            val text = (FileDocumentManager.getInstance().getCachedDocument(file)?.charsSequence ?: LoadTextUtil.loadText(file)).toString()
            val values = if (file.extension == "properties") ConfigKeys.propertyValues(text) else ConfigKeys.yamlValues(text)
            values.forEach { (key, all) -> found.getOrPut(plain(key)) { LinkedHashSet() } += all }
        }
        found
    }

    /** `orders-placed`, `ordersPlaced` and `ORDERS_PLACED` are one key to Spring. */
    private fun plain(key: String) = key.lowercase().filterNot { it == '-' || it == '_' }

    /** How many texts the name now being worked out has needed: values that name each other again and again would never end. */
    private var steps = 0

    /** [text] with its `${key}` and `${key:default}` replaced, as Spring does in an annotation and in a configuration file. */
    fun expand(text: String, application: String, depth: Int = 0): Name {
        if (depth == 0) steps = 0
        if ("#{" in text || depth > MAX_DEPTH || text.length > LONGEST_NAME || ++steps > MOST_STEPS) return AT_RUN_TIME
        var name = Name.Known("")
        var at = 0
        while (true) {
            val start = text.indexOf("\${", at)
            if (start < 0) return name + Name.Known(text.substring(at))
            val end = closing(text, start + 2) ?: return AT_RUN_TIME
            val inside = text.substring(start + 2, end)
            if ("\${" in inside.substringBefore(':')) return AT_RUN_TIME
            val default = if (':' in inside) expand(inside.substringAfter(':'), application, depth + 1) else null
            when (val value = value(inside.substringBefore(':'), default, application, depth)) {
                is Name.Known -> name += Name.Known(text.substring(at, start)) + value
                is Name.Unknown -> return value
            }
            if (name.text.length > LONGEST_NAME) return AT_RUN_TIME
            at = end + 1
        }
    }

    private fun closing(text: String, from: Int): Int? {
        var open = 0
        for (i in from until text.length) {
            if (text.startsWith("\${", i)) open++
            if (text[i] == '}' && open-- == 0) return i
        }
        return null
    }

    /** What [key] stands for in [application], or [default] when no file sets it. */
    fun value(key: String, default: Name?, application: String, depth: Int = 0): Name {
        if (depth == 0) steps = 0
        val written = "\${$key}"
        fun itself(doubt: String) = Name.Known("\u0001$application\u0001$written", written, written, doubt)
        val values = values(application, key)
        if (values.isEmpty()) return default ?: itself("$key has no value in the configuration files")
        val names = values.map { value -> value?.let { expand(it, application, depth + 1) } as? Name.Known }
        if (steps > MOST_STEPS) return AT_RUN_TIME
        val same = names.distinctBy { it?.id }.singleOrNull() ?: return itself("$key has no single value in the configuration files")
        return if (same.doubt != null) same else same.copy(written = written)
    }

    /** A value written in an annotation. */
    fun annotated(value: PsiAnnotationMemberValue): Name =
        (constant(value) as? String)?.let { expand(it, application(value)) } ?: AT_RUN_TIME

    /** The same for the code: how many expressions have been read for this name. */
    private var read = 0

    /** What [expression] is each time it runs. */
    fun of(expression: PsiExpression?, depth: Int = 0): Name {
        val bare = PsiUtil.skipParenthesizedExprDown(expression) ?: return AT_RUN_TIME
        if (depth == 0) read = 0
        if (depth > MAX_DEPTH || ++read > MOST_STEPS) return AT_RUN_TIME
        constant(bare)?.let { return Name.Known(it.toString()) }
        return when (bare) {
            is PsiPolyadicExpression -> {
                if (bare.operationTokenType != JavaTokenType.PLUS) return AT_RUN_TIME
                val parts = bare.operands.map { of(it, depth + 1) }
                parts.firstOrNull { it is Name.Unknown } ?: parts.map { it as Name.Known }.reduce(Name.Known::plus)
            }
            is PsiReferenceExpression -> when (val variable = bare.resolve()) {
                is PsiParameter -> parameter(variable)
                is PsiLocalVariable -> unchanged(variable)?.let { of(it, depth + 1) } ?: AT_RUN_TIME
                is PsiField -> field(variable, depth)
                else -> AT_RUN_TIME
            }
            is PsiMethodCallExpression -> getter(bare.resolveMethod())?.let { field(it, depth) } ?: AT_RUN_TIME
            else -> AT_RUN_TIME
        }
    }

    fun constant(value: PsiElement): Any? = (value as? PsiExpression)?.let { JavaPsiFacade.getInstance(project).constantEvaluationHelper.computeConstantExpression(it) }

    /** [expression], or what the local variable it names always holds. */
    fun followed(expression: PsiExpression): PsiExpression {
        val bare = PsiUtil.skipParenthesizedExprDown(expression) ?: expression
        val variable = (bare as? PsiReferenceExpression)?.resolve() as? PsiLocalVariable ?: return bare
        return unchanged(variable)?.let { PsiUtil.skipParenthesizedExprDown(it) } ?: bare
    }

    private fun parameter(parameter: PsiParameter): Name {
        injected(parameter)?.let { return it }
        val method = parameter.declarationScope as? PsiMethod ?: return AT_RUN_TIME
        val what = if (method.isConstructor) "creates ${method.name}" else "calls ${CallTargets.node(method).display}"
        return Name.Unknown("the name comes from whoever $what")
    }

    /** `@Value` on a field, on a parameter, or on the method or constructor whose parameter it is. */
    private fun injected(owner: PsiModifierListOwner): Name? {
        val annotation = EntryPointDetector.annotation(owner, VALUE)
            ?: ((owner as? PsiParameter)?.declarationScope as? PsiMethod)?.let { EntryPointDetector.annotation(it, VALUE) } ?: return null
        return annotation.findDeclaredAttributeValue("value")?.let(::annotated) ?: AT_RUN_TIME
    }

    private fun field(field: PsiField, depth: Int): Name {
        injected(field)?.let { return it }
        val cls = field.containingClass ?: return AT_RUN_TIME
        if (!ProjectCode.isSource(field)) return AT_RUN_TIME
        val properties = EntryPointDetector.annotation(cls, CONFIGURATION_PROPERTIES)
        if (properties != null) {
            val prefix = listOf("value", "prefix").firstNotNullOfOrNull { properties.findDeclaredAttributeValue(it) }?.let(::constant) as? String ?: return AT_RUN_TIME
            return value("$prefix.${field.name}", field.initializer?.let { of(it, depth + 1) }, application(field))
        }
        // Anyone else's code, or Lombok's, could set it
        if (!field.hasModifierProperty(PsiModifier.FINAL) && (!field.hasModifierProperty(PsiModifier.PRIVATE) || SETTERS.any { EntryPointDetector.annotation(cls, it) != null || EntryPointDetector.annotation(field, it) != null })) return AT_RUN_TIME
        val writes = writes(field, field.containingFile)
        val initializer = field.initializer
        if (initializer != null) return if (writes.isEmpty()) of(initializer, depth + 1) else AT_RUN_TIME
        val write = writes.singleOrNull()?.parent as? PsiAssignmentExpression ?: return AT_RUN_TIME
        val from = PsiTreeUtil.getParentOfType(write, PsiMethod::class.java)
        val name = write.rExpression?.takeIf { write.operationTokenType == JavaTokenType.EQ }?.let { of(it, depth + 1) } ?: return AT_RUN_TIME
        return if (from?.isConstructor == true || from != null && EntryPointDetector.annotation(from, VALUE) != null) name else AT_RUN_TIME
    }

    /** The field a getter returns, or a record's accessor. */
    private fun getter(method: PsiMethod?): PsiField? {
        val cls = method?.containingClass ?: return null
        if (method.hasParameters() || !ProjectCode.isSource(cls) || CallTargets.isAbstract(method) || !TrivialCalls.isTrivial(method)) return null
        return cls.findFieldByName(method.name, false) ?: cls.findFieldByName(method.name.removePrefix("get").replaceFirstChar(Char::lowercase), false)
    }

    companion object {
        /** What [variable] always holds. Null when something else is put into it, or when it starts without a value. */
        fun unchanged(variable: PsiLocalVariable): PsiExpression? {
            val within = PsiTreeUtil.getParentOfType(variable, PsiCodeBlock::class.java) ?: return null
            return variable.initializer?.takeIf { writes(variable, within).isEmpty() }
        }

        private fun writes(variable: PsiVariable, within: PsiElement): List<PsiReferenceExpression> =
            PsiTreeUtil.findChildrenOfType(within, PsiReferenceExpression::class.java).filter { it.referenceName == variable.name && PsiUtil.isAccessedForWriting(it) && it.isReferenceTo(variable) }

        val AT_RUN_TIME = Name.Unknown("the name is worked out while the code runs")

        private const val MAX_DEPTH = 8

        /** Kafka allows 249 characters, RabbitMQ 255. */
        private const val LONGEST_NAME = 1_000
        private const val MOST_STEPS = 1_000
        private const val LARGEST_FILE = 2_000_000L
        private const val VALUE = "org.springframework.beans.factory.annotation.Value"
        private const val CONFIGURATION_PROPERTIES = "org.springframework.boot.context.properties.ConfigurationProperties"
        private val SETTERS = listOf("lombok.Setter", "lombok.Data")
        private val CONFIG_FILE = Regex("(application|bootstrap)(-[^/]+)?\\.(yml|yaml|properties)")
        private val TEST_FOLDER = Regex("/src/[^/]*[tT]est[^/]*/")
    }
}
