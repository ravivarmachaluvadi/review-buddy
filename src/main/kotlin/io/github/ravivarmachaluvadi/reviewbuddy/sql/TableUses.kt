package io.github.ravivarmachaluvadi.reviewbuddy.sql

import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.impl.LoadTextUtil
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.JavaRecursiveElementWalkingVisitor
import com.intellij.psi.JavaTokenType
import com.intellij.psi.PsiAnnotation
import com.intellij.psi.PsiAnnotationMemberValue
import com.intellij.psi.PsiArrayInitializerMemberValue
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiExpression
import com.intellij.psi.PsiField
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiJavaCodeReferenceElement
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiLiteralExpression
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiModifierList
import com.intellij.psi.PsiParenthesizedExpression
import com.intellij.psi.PsiPolyadicExpression
import com.intellij.psi.PsiVariable
import com.intellij.psi.impl.java.stubs.index.JavaAnnotationIndex
import com.intellij.psi.impl.java.stubs.index.JavaSuperClassNameOccurenceIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.GlobalSearchScopesCore
import com.intellij.psi.search.PsiSearchHelper
import com.intellij.psi.search.UsageSearchContext
import com.intellij.psi.search.searches.ReferencesSearch
import com.intellij.psi.util.InheritanceUtil
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.util.CommonProcessors
import io.github.ravivarmachaluvadi.reviewbuddy.graph.CallTargets
import io.github.ravivarmachaluvadi.reviewbuddy.graph.MessageNames
import io.github.ravivarmachaluvadi.reviewbuddy.graph.MethodNode
import io.github.ravivarmachaluvadi.reviewbuddy.graph.Name
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ProjectCode
import io.github.ravivarmachaluvadi.reviewbuddy.hints.rules.MigrationRule
import io.github.ravivarmachaluvadi.reviewbuddy.psi.CaretMethod
import io.github.ravivarmachaluvadi.reviewbuddy.psi.JavaMembers
import io.github.ravivarmachaluvadi.reviewbuddy.psi.readPsiInSmartMode

/** What a place in the code has to do with a table. */
enum class TableUseKind { WRITES, READS, ENTITY, REPOSITORY }

/**
 * One place in main code that uses a table.
 *
 * @param how the way it is written: "@Query", "mapper XML", "SQL in a string", "@Entity", "extends JpaRepository"
 * @param label what the reviewer reads: "OrderRepository.deleteOld", "OrderMapper: select findOpen", "Order"
 * @param table its name there, with a schema when one is written
 * @param line 0-based, as is [offset] in the file's text
 * @param method the method it is in, or whose call runs it; null for an entity, and where none is known
 */
data class TableUse(
    val kind: TableUseKind, val how: String, val label: String, val table: String,
    val filePath: String, val line: Int, val offset: Int, val method: MethodNode? = null,
)

/** @param files how many files have the table's name (or its entity's) in them; [read]: how many of them were read */
data class TableUseList(val table: String, val uses: List<TableUse>, val files: Int, val read: Int)

/**
 * Every place in the project's main code that uses a table, as far as the text of the code tells (phase 8e): JPA and MyBatis-Plus entities
 * and the repositories for them, queries in annotations, statements of mapper files, and SQL in the code's texts, put together from
 * pieces and constants. A name that is put together when the code runs isn't seen, nor what a trigger or a view does.
 *
 * IntelliJ's index of words gives the files; each is read in a read action of its own, so typing waits for one file at most.
 */
class TableUses(private val project: Project, private val mostFiles: Int = MOST_FILES) {

    private val main = GlobalSearchScopesCore.projectProductionScope(project)

    /** A class kept in tables. [name] is what JPA's queries call it. */
    private class Entity(val cls: String, val name: String, val uses: List<TableUse>)

    /** Waits for indexing, so call it off the UI thread, or in a test. [progress] hears how much is done, 0 to 1. */
    fun find(table: String, progress: (Double) -> Unit = {}): TableUseList {
        val wanted = Wanted(table)
        val found = LinkedHashSet<TableUse>()
        val entities = ArrayList<Entity>()
        for (file in readPsiInSmartMode(project, ::filesWithEntities)) {
            for (entity in readPsiInSmartMode(project) { entitiesOf(file) }) {
                val uses = entity.uses.filter { wanted.isMeant(it.table) }
                found += uses
                if (uses.any { it.how !in PART_TABLES }) entities += entity
            }
        }
        val files = LinkedHashSet<VirtualFile>()
        val constants = HashSet<String>()
        val waiting = ArrayDeque<VirtualFile>()
        fun add(more: Collection<VirtualFile>) = more.filterTo(waiting) { files.add(it) }
        add(readPsiInSmartMode(project) { filesWith(wanted.name, false) + entities.flatMap { filesWith(it.name, true) + filesWith(it.cls.substringAfterLast('.'), true) } }.sortedBy { it.path })
        var read = 0
        while (waiting.isNotEmpty() && read < mostFiles) {
            val file = waiting.removeFirst()
            val (uses, more) = readPsiInSmartMode(project) { usesIn(file, wanted, entities) to filesUsingConstants(file, wanted, constants) }
            found += uses
            add(more)
            read++
            progress(read.toDouble() / minOf(files.size, mostFiles))
        }
        return TableUseList(wanted.shown, found.sortedWith(compareBy({ it.kind }, { it.label }, { it.filePath }, { it.line })), files.size, read)
    }

    /** The table asked for: a name in any case, with or without a schema and quotes. One written with another schema isn't meant. */
    private class Wanted(table: String) {
        private val parts = parts(table)
        val name = parts.last().lowercase()
        val shown = parts.joinToString(".")

        fun isMeant(other: String): Boolean {
            val its = parts(other)
            return its.last().equals(name, ignoreCase = true) && (its.size == 1 || parts.size == 1 || its[its.size - 2].equals(parts[parts.size - 2], ignoreCase = true))
        }

        private fun parts(table: String) = table.trim().split('.').map { it.trim('`', '"', '[', ']', ' ') }
    }

    // ---- which files ----

    private fun filesWith(word: String, sameCase: Boolean): List<VirtualFile> {
        ProgressManager.checkCanceled()
        val found = LinkedHashSet<VirtualFile>()
        PsiSearchHelper.getInstance(project).processCandidateFilesForText(main, UsageSearchContext.ANY, sameCase, word, CommonProcessors.CollectProcessor(found))
        return found.filter(::isRead)
    }

    /** A migration changes the table, and says so in its own hint; it isn't code that uses it. */
    private fun isRead(file: VirtualFile): Boolean = (file.extension == "java" || file.extension == "xml") && !MigrationRule.reads(file.path)

    /** The files that use a constant of [file] with the table's name in it: `"select * from " + Tables.ORDERS`. [seen]: those already looked for. */
    private fun filesUsingConstants(file: VirtualFile, wanted: Wanted, seen: MutableSet<String>): List<VirtualFile> {
        if (file.extension != "java") return emptyList()
        val code = PsiManager.getInstance(project).findFile(file) as? PsiJavaFile ?: return emptyList()
        val constants = JavaMembers.classes(code).flatMap { it.fields.toList() }.filter { field ->
            field.hasModifierProperty(PsiModifier.FINAL) && (field.computeConstantValue() as? String)?.let { StringUtil.containsIgnoreCase(it, wanted.name) } == true &&
                seen.add("${field.containingClass?.qualifiedName}.${field.name}")
        }
        return constants.filterNot { it.hasModifierProperty(PsiModifier.PRIVATE) }
            .flatMap { ReferencesSearch.search(it, main).findAll() }.mapNotNull { it.element.containingFile?.virtualFile }.distinct().filter(::isRead).sortedBy { it.path }
    }

    // ---- entities ----

    private fun filesWithEntities(): List<VirtualFile> {
        val index = JavaAnnotationIndex.getInstance()
        val annotated = (TABLE_ANNOTATIONS + PART_TABLES.map { it.drop(1) } + "Entity").flatMap { index.getAnnotations(it, project, main) }.mapNotNull { it.containingFile?.virtualFile }
        // MyBatis-Plus needs no annotation on `Order` when there is a `BaseMapper<Order>`
        val mapped = JavaSuperClassNameOccurenceIndex.getInstance().getOccurrences("BaseMapper", project, main).flatMap { list ->
            list.referenceElements.flatMap { typesIn(it) }.mapNotNull { it.containingFile?.virtualFile }.filter(main::contains)
        }
        return (annotated + mapped).distinct().sortedBy { it.path }
    }

    private fun entitiesOf(file: VirtualFile): List<Entity> {
        val code = PsiManager.getInstance(project).findFile(file) as? PsiJavaFile ?: return emptyList()
        if (ProjectCode.isTest(code)) return emptyList()
        return JavaMembers.classes(code).mapNotNull { cls ->
            val how = cls.annotations.firstNotNullOfOrNull { annotation -> annotation.shortName().takeIf { it == "Entity" || it in TABLE_ANNOTATIONS } }
            val own = tablesOf(cls).map { TableUse(TableUseKind.ENTITY, if (how == null) "BaseMapper" else "@$how", cls.name.orEmpty(), it, file.path, line(code, cls.nameIdentifier), offset(cls.nameIdentifier)) }
            val parts = (listOf(cls) + cls.fields + cls.methods).flatMap { member ->
                member.annotations.flatMap(::withInner).filter { "@${it.shortName()}" in PART_TABLES }.mapNotNull { annotation ->
                    val name = named(annotation) ?: return@mapNotNull null
                    TableUse(TableUseKind.ENTITY, "@${annotation.shortName()}", if (member == cls) cls.name.orEmpty() else "${cls.name}.${member.name}", name, file.path, line(code, annotation), offset(annotation))
                }
            }
            if (own.isEmpty() && parts.isEmpty()) null else Entity(cls.qualifiedName!!, entityName(cls), own + parts)
        }
    }

    /** `@SecondaryTables({@SecondaryTable(…), …})` too. */
    private fun withInner(annotation: PsiAnnotation): List<PsiAnnotation> = listOf(annotation) + PsiTreeUtil.findChildrenOfType(annotation, PsiAnnotation::class.java)

    /** The table a class is kept in: the one written, or what the frameworks make of its name. Empty for a class that is in none. */
    private fun tablesOf(cls: PsiClass, depth: Int = 0): Set<String> {
        cls.annotations.firstOrNull { it.shortName() in TABLE_ANNOTATIONS }?.let(::named)?.let { return setOf(it) }
        val isEntity = cls.annotations.any { it.shortName() == "Entity" }
        if (!isEntity && cls.annotations.none { it.shortName() in TABLE_ANNOTATIONS } && !hasBaseMapper(cls)) return emptySet()
        // A class below another entity is in that one's table, unless the topmost says otherwise
        val above = generateSequence(cls.superClass) { it.superClass }.take(MOST_ABOVE).filter { above -> above.annotations.any { it.shortName() == "Entity" } }.toList()
        val strategy = above.lastOrNull()?.annotations?.firstOrNull { it.shortName() == "Inheritance" }?.findDeclaredAttributeValue("strategy")?.text.orEmpty()
        if (isEntity && above.isNotEmpty() && "JOINED" !in strategy && "TABLE_PER_CLASS" !in strategy && depth < MOST_ABOVE) return tablesOf(above.first(), depth + 1)
        // `OrderItem` is `order_item` to Spring Boot and MyBatis-Plus, and `OrderItem` to JPA alone
        val name = entityName(cls)
        return linkedSetOf(name.replace(WORD_START, "_").lowercase(), name.lowercase())
    }

    private fun hasBaseMapper(cls: PsiClass): Boolean =
        JavaSuperClassNameOccurenceIndex.getInstance().getOccurrences("BaseMapper", project, main).any { list -> list.referenceElements.any { cls in typesIn(it) } }

    private fun entityName(cls: PsiClass): String =
        cls.annotations.firstOrNull { it.shortName() == "Entity" }?.findDeclaredAttributeValue("name")?.let(::text)?.takeIf(String::isNotBlank) ?: cls.name.orEmpty()

    /** `schema.name` as an annotation gives it; null without a name. */
    private fun named(annotation: PsiAnnotation): String? {
        fun value(name: String) = annotation.findDeclaredAttributeValue(name)?.let(::text)?.trim()?.takeIf(String::isNotEmpty)
        val name = value("name") ?: value("value") ?: return null
        return listOfNotNull(value("schema"), name).joinToString(".")
    }

    private fun PsiAnnotation.shortName(): String = nameReferenceElement?.referenceName.orEmpty()

    // ---- uses in one file ----

    private fun usesIn(file: VirtualFile, wanted: Wanted, entities: List<Entity>): List<TableUse> {
        val code = file.takeIf { it.isValid }?.let { PsiManager.getInstance(project).findFile(it) } ?: return emptyList()
        if (ProjectCode.isTest(code)) return emptyList()
        return if (code is PsiJavaFile) JavaUses(code, wanted, entities).found else mapperUses(file, wanted)
    }

    private fun mapperUses(file: VirtualFile, wanted: Wanted): List<TableUse> {
        val text = (FileDocumentManager.getInstance().getCachedDocument(file)?.charsSequence ?: LoadTextUtil.loadText(file)).toString()
        val mapper = MapperXml.parse(text) ?: return emptyList()
        return mapper.statements.filter { it.tag != "sql" }.flatMap { statement ->
            ProgressManager.checkCanceled()
            val method by lazy { MapperLinks.methods(project, mapper.namespace, statement.id).firstOrNull()?.let(CallTargets::node) }
            MapperSql.uses(mapper, statement).meant(wanted::isMeant).map { (kind, table) ->
                TableUse(kind, "mapper XML", MapperLinks.label(mapper.namespace, statement.label), table, file.path, statement.line, statement.offset, method)
            }
        }
    }

    /** The tables that are meant, a written one first, each as written. */
    private fun TablesOf.meant(isMeant: (String) -> Boolean): List<Pair<TableUseKind, String>> =
        writes.filter(isMeant).take(1).map { TableUseKind.WRITES to it } + reads.filter(isMeant).take(1).map { TableUseKind.READS to it }

    private inner class JavaUses(private val code: PsiJavaFile, private val wanted: Wanted, private val entities: List<Entity>) {

        val found = ArrayList<TableUse>()
        private val names = MessageNames(project)
        private val byName = entities.map { it.name }.toSet()

        init {
            code.accept(object : JavaRecursiveElementWalkingVisitor() {
                override fun visitAnnotation(annotation: PsiAnnotation) {
                    if (annotation.shortName() in QUERIES) query(annotation) else super.visitAnnotation(annotation)
                }

                override fun visitClass(cls: PsiClass) {
                    super.visitClass(cls)
                    repository(cls)
                }

                override fun visitLiteralExpression(expression: PsiLiteralExpression) {
                    text(expression)
                }

                override fun visitPolyadicExpression(expression: PsiPolyadicExpression) {
                    if (!text(expression)) super.visitPolyadicExpression(expression)
                }

                private fun text(expression: PsiExpression): Boolean {
                    val sql = put(expression)?.takeIf(SqlText::isSql) ?: return false
                    add(TableNames.uses(sql).meant { wanted.isMeant(it) || it in byName }, "SQL in a string", expression)
                    return true
                }
            })
        }

        private fun query(annotation: PsiAnnotation) {
            val how = annotation.shortName()
            val value = (annotation.findDeclaredAttributeValue("query") ?: annotation.findDeclaredAttributeValue("value"))?.let(::written) ?: return
            val isNative = how in NATIVE || (annotation.findDeclaredAttributeValue("nativeQuery") as? PsiExpression)?.let { names.constant(it) } == true ||
                annotation.qualifiedName.orEmpty().let { ".jdbc." in it || ".r2dbc." in it }
            // `#{#entityName}` is the class the repository is for
            val sql = ENTITY_NAME.replace(value) { entityOf(annotation)?.name ?: "?" }.replace(TAGS, " ")
            add(TableNames.uses(sql).meant { if (isNative) wanted.isMeant(it) else it in byName }, "@$how", annotation)
        }

        private fun entityOf(place: PsiElement): Entity? {
            val types = PsiTreeUtil.getParentOfType(place, PsiClass::class.java)?.let(::typesAbove).orEmpty().map { it.second.qualifiedName }
            return entities.firstOrNull { it.cls in types }
        }

        /** Each class in the brackets of what [cls] extends, with the name before the brackets. */
        private fun typesAbove(cls: PsiClass): List<Pair<PsiJavaCodeReferenceElement, PsiClass>> =
            listOfNotNull(cls.extendsList, cls.implementsList).flatMap { it.referenceElements.toList() }.flatMap { above -> typesIn(above).map { above to it } }

        private fun repository(cls: PsiClass) {
            for ((above, type) in typesAbove(cls)) {
                val entity = entities.firstOrNull { it.cls == type.qualifiedName } ?: continue
                val name = above.referenceName ?: continue
                if (!DATA_ACCESS.containsMatchIn(name) && !InheritanceUtil.isInheritor(above.resolve() as? PsiClass, "org.springframework.data.repository.Repository")) continue
                val table = entity.uses.first { wanted.isMeant(it.table) }.table
                found += TableUse(TableUseKind.REPOSITORY, name, cls.name.orEmpty(), table, code.virtualFile.path, line(code, above), offset(above))
                return
            }
        }

        private fun add(tables: List<Pair<TableUseKind, String>>, how: String, place: PsiElement) {
            if (tables.isEmpty()) return
            val method = (PsiTreeUtil.getParentOfType(place, PsiModifierList::class.java)?.parent as? com.intellij.psi.PsiMethod ?: CaretMethod.methodAt(code, place.textRange.startOffset))?.let(CallTargets::node)
            val field = PsiTreeUtil.getParentOfType(place, PsiField::class.java)
            val cls = PsiTreeUtil.getParentOfType(place, PsiClass::class.java)?.name.orEmpty()
            val label = method?.display ?: if (field == null) cls else "$cls.${field.name}"
            tables.mapTo(found) { (kind, table) -> TableUse(kind, how, label, table, code.virtualFile.path, line(code, place), offset(place), method) }
        }

        /** The text an annotation's value gives; several pieces (`{"select …", "from …"}`) with a space between them. */
        private fun written(value: PsiAnnotationMemberValue): String? = when (value) {
            is PsiArrayInitializerMemberValue -> value.initializers.mapNotNull(::written).joinToString(" ")
            is PsiExpression -> put(value)
            else -> null
        }

        /** The text [expression] makes, with a mark for each piece only known when it runs; null when no text is in it. */
        private fun put(expression: PsiExpression): String? = when (expression) {
            is PsiLiteralExpression -> expression.value as? String
            is PsiParenthesizedExpression -> expression.expression?.let(::put)
            is PsiPolyadicExpression ->
                if (expression.operationTokenType != JavaTokenType.PLUS) null
                else expression.operands.map { it to put(it) }.takeIf { all -> all.any { it.second != null } }?.joinToString("") { (_, text) -> text ?: SqlTokens.VARIABLE.toString() }
            is PsiMethodCallExpression -> formatted(expression)
            else -> (names.of(expression) as? Name.Known)?.takeIf { it.doubt == null }?.text
        }

        /** `String.format("select * from %s", ORDERS)` and `"…".formatted(ORDERS)`. */
        private fun formatted(call: PsiMethodCallExpression): String? {
            val name = call.methodExpression.referenceName
            if (name != "format" && name != "formatted") return null
            val arguments = call.argumentList.expressions.toList()
            val pattern = (if (name == "format") arguments.firstOrNull() else call.methodExpression.qualifierExpression)?.let(::put) ?: return null
            val values = (if (name == "format") arguments.drop(1) else arguments).iterator()
            return PIECE.replace(pattern) { if (it.value == "%%") "%" else (if (values.hasNext()) put(values.next()) else null) ?: SqlTokens.VARIABLE.toString() }
        }
    }

    // ---- helpers ----

    private fun text(value: PsiAnnotationMemberValue): String? = (value as? PsiExpression)?.let { MessageNames(project).constant(it) as? String }

    /** The classes in the brackets behind [reference]: `Order` and `Long` in `JpaRepository<Order, Long>`. */
    private fun typesIn(reference: PsiJavaCodeReferenceElement): List<PsiClass> = reference.typeParameters.mapNotNull { (it as? PsiClassType)?.resolve() }

    private fun offset(place: PsiElement?): Int = place?.textRange?.startOffset ?: 0

    private fun line(code: PsiFile, place: PsiElement?): Int = StringUtil.offsetToLineNumber(code.viewProvider.contents, offset(place)).coerceAtLeast(0)

    companion object {
        /** So many files are read for one table; a table called `user` or `host` has its name in thousands. */
        const val MOST_FILES = 500
        private const val MOST_ABOVE = 20

        /** `@Table` of JPA and of Spring Data's JDBC and R2DBC parts, and MyBatis-Plus's. */
        private val TABLE_ANNOTATIONS = setOf("Table", "TableName")

        /** Tables of an entity that have no class of their own. */
        private val PART_TABLES = setOf("@JoinTable", "@CollectionTable", "@SecondaryTable")

        private val QUERIES = setOf("Query", "NativeQuery", "NamedQuery", "NamedNativeQuery", "Select", "Insert", "Update", "Delete")
        private val NATIVE = QUERIES - setOf("Query", "NamedQuery")

        /** What a class extends to read and write an entity. MapStruct's `EntityMapper<OrderDto, Order>` only copies one. */
        private val DATA_ACCESS = Regex("(Repository|Dao|DAO|DaoBase|DaoImpl|IService|ServiceImpl)$|^(Base)?Mapper$")
        private val WORD_START = Regex("(?<=[a-z0-9])(?=[A-Z])")
        private val ENTITY_NAME = Regex("""#\{\s*#entityName\s*}""")
        private val PIECE = Regex("""%(?:%|(?:\d+\$)?[-#+ 0,(]*\d*(?:\.\d+)?[a-zA-Z])""")

        /** MyBatis's tags in an annotation: `<script>`, `<if test="…">`. Not `a < b`. */
        private val TAGS = Regex("""</?[a-zA-Z]+(?:\s+\w+\s*=\s*(?:"[^"]*"|'[^']*'))*\s*/?>""")
    }
}
