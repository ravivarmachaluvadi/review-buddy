package io.github.ravivarmachaluvadi.reviewbuddy.sql

import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.impl.LoadTextUtil
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.JavaPsiFacade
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
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiModifierList
import com.intellij.psi.PsiParenthesizedExpression
import com.intellij.psi.PsiPolyadicExpression
import com.intellij.psi.PsiType
import com.intellij.psi.PsiTypeParameter
import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.impl.java.stubs.index.JavaAnnotationIndex
import com.intellij.psi.impl.java.stubs.index.JavaSuperClassNameOccurenceIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.PsiSearchHelper
import com.intellij.psi.search.PsiShortNamesCache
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
import io.github.ravivarmachaluvadi.reviewbuddy.graph.Searches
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
 * @param key the changed member it would be ([io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember.key]): a method, a statement, a constant, or a class
 */
data class TableUse(
    val kind: TableUseKind, val how: String, val label: String, val table: String,
    val filePath: String, val line: Int, val offset: Int, val method: MethodNode? = null, val key: String? = null,
)

/** @param files how many files have the table's name (or its entity's) in them; [read]: how many of them were read */
data class TableUseList(val table: String, val uses: List<TableUse>, val files: Int, val read: Int)

/**
 * Every place in the project's main code that uses a table, as far as the text of the code tells (phase 8e): JPA and MyBatis-Plus entities
 * and the repositories for them, queries in annotations, statements of mapper files, and SQL in the code's texts, put together from
 * pieces and constants. A query in JPA's own language also uses the entities it goes to through a field (`join o.items`, [JpaPaths]). A name that
 * is put together when the code runs isn't seen, nor what a trigger or a view does.
 *
 * IntelliJ's index of words gives the files; each is read in a read action of its own, so typing waits for one file at most.
 */
class TableUses(private val project: Project, private val mostFiles: Int = MOST_FILES) {

    /** All of the project: a folder with mapper files needn't be marked as one of sources. Tests are left out file by file. */
    private val everywhere = GlobalSearchScope.projectScope(project)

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
        val seen = HashSet<String>()
        val waiting = ArrayDeque<VirtualFile>()
        fun add(more: Collection<VirtualFile>) = more.filterTo(waiting) { files.add(it) }
        val withSql by lazy { readPsiInSmartMode(project, ::filesWithSql) }
        val ofEntities = readPsiInSmartMode(project) { entities.flatMap { filesWith(it.name, true) + filesWith(it.cls.substringAfterLast('.'), true) } }.toSet()
        val named = (readPsiInSmartMode(project) { filesWith(wanted.name, false) } + ofEntities).distinct()
        // The limit is to cut off those that only have the word: a table can be called `version`
        fun rank(file: VirtualFile) = when {
            named.size <= mostFiles -> 0
            file !in withSql && !DATA_ACCESS.containsMatchIn(file.nameWithoutExtension) -> 2
            else -> if (file in ofEntities) 0 else 1
        }
        add(named.map { it to rank(it) }.sortedWith(compareBy({ it.second }, { it.first.path })).map { it.first })
        val read = LinkedHashSet<VirtualFile>()
        while (waiting.isNotEmpty() && read.size < mostFiles) {
            val file = waiting.removeFirst()
            val (uses, more) = readPsiInSmartMode(project) { usesIn(file, wanted, entities) to filesUsingConstants(file, wanted, seen) }
            found += uses
            add(more)
            for (field in readPsiInSmartMode(project) { fieldsWith(entities, file) }) if (seen.add(field)) add(readPsiInSmartMode(project) { filesWith(field, true) }.filter(withSql::contains))
            read += file
            progress(read.size.toDouble() / minOf(files.size, mostFiles))
        }
        val callers = callers(entities, found.filter { it.kind == TableUseKind.REPOSITORY }.mapNotNull { it.key }.distinct(), wanted.shown, progress)
        return TableUseList(wanted.shown, (found + callers.uses).sortedWith(compareBy({ it.kind }, { it.label }, { it.filePath }, { it.line })), (files + callers.files).size, (read + callers.read).size)
    }

    private class Callers(val uses: Collection<TableUse> = emptyList(), val files: Set<VirtualFile> = emptySet(), val read: Set<VirtualFile> = emptySet())

    /** Who calls `save` or `findById` of [repositories]: their files needn't have the entity's name in them, `orders.deleteById(id)`. */
    private fun callers(entities: List<Entity>, repositories: List<String>, table: String, progress: (Double) -> Unit): Callers {
        if (repositories.isEmpty()) return Callers()
        val doors = readPsiInSmartMode(project) { doorsOf(repositories) }
        val calls = RepositoryCalls(entities.mapTo(HashSet()) { it.cls }, repositories, doors, ::hasQuery)
        val files = LinkedHashSet(readPsiInSmartMode(project) { (namesOf(repositories) + doors.keys.map { it.substringAfterLast('.') }).flatMap { filesWith(it, true) } }.filter { it.extension == "java" }.sortedBy { it.path })
        val waiting = ArrayDeque(files)
        val seen = HashSet<String>()
        val found = LinkedHashMap<List<String?>, TableUse>()
        val read = LinkedHashSet<VirtualFile>()
        while (waiting.isNotEmpty() && read.size < mostFiles) {
            val file = waiting.removeFirst()
            val (uses, more) = readPsiInSmartMode(project) {
                val code = file.takeIf { it.isValid }?.let { PsiManager.getInstance(project).findFile(it) as? PsiJavaFile }?.takeIf { !ProjectCode.isTest(it) }
                if (code == null) emptyList<TableUse>() to emptyList()
                else calls.throughRepositories(code).map { called(it, code, table) } to
                    calls.handedOn(code).filter { seen.add("${it.containingClass?.qualifiedName}#${it.name}") }.flatMap { ReferencesSearch.search(it, Searches.java(everywhere)).findAll() }
                        .mapNotNull { it.element.containingFile?.virtualFile }.distinct().filter { it.extension == "java" }.sortedBy { it.path }
            }
            // The same call twice in one method is one place
            for (use in uses) found.putIfAbsent(listOf(use.key, use.label, use.how), use)
            more.filterTo(waiting, files::add)
            read += file
            progress(read.size.toDouble() / minOf(files.size, mostFiles))
        }
        return Callers(found.values, files, read)
    }

    /** [RepositoryCalls.doorsOf] of all [repositories], by full names. One for any entity, `DAO<E>`, doesn't tell the table. */
    private fun doorsOf(repositories: List<String>): Map<String, List<String>> {
        val doors = LinkedHashMap<String, MutableList<String>>()
        for (name in repositories) {
            val repository = JavaPsiFacade.getInstance(project).findClass(name, everywhere) ?: continue
            for (door in RepositoryCalls.doorsOf(repository)) if (!door.hasTypeParameters()) door.qualifiedName?.let { doors.getOrPut(it) { ArrayList() } += name }
        }
        return doors
    }

    /** The names code can call [repositories] by: their own, and those of the classes below them. */
    private fun namesOf(repositories: List<String>): Set<String> = repositories.flatMapTo(LinkedHashSet()) { name ->
        val cls = JavaPsiFacade.getInstance(project).findClass(name, everywhere)
        listOf(name.substringAfterLast('.')) + cls?.let { Searches.children(it, everywhere) }.orEmpty().mapNotNull { it.name }
    }

    private fun called(call: RepositoryCalls.Call, code: PsiJavaFile, table: String): TableUse {
        val at = placed(code, call.place)
        return TableUse(call.kind, call.how, at.label, table, code.virtualFile.path, line(code, call.place), offset(call.place), at.method, at.key)
    }

    /** Whether a query is written above [method], or a stored procedure of the database is named there. */
    private fun hasQuery(method: PsiMethod): Boolean = method.annotations.any { it.shortName() in QUERIES || it.shortName() == "Procedure" }

    /** Where [place] stands: the method around it, else the field or the class. */
    private class Placed(val label: String, val method: MethodNode?, val key: String?)

    private fun placed(code: PsiJavaFile, place: PsiElement): Placed {
        val method = (PsiTreeUtil.getParentOfType(place, PsiModifierList::class.java)?.parent as? PsiMethod ?: CaretMethod.methodAt(code, place.textRange.startOffset))?.let(CallTargets::node)
        val field = PsiTreeUtil.getParentOfType(place, PsiField::class.java)
        val cls = PsiTreeUtil.getParentOfType(place, PsiClass::class.java)?.name.orEmpty()
        return Placed(method?.display ?: if (field == null) cls else "$cls.${field.name}", method, method?.key ?: field?.let { "${it.containingClass?.qualifiedName}#${it.name}" })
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

    // ---- the table at a place in an editor ----

    /**
     * The table meant at [offset] of [file]: the word there when it is a table of the statement around it, or that statement's only table; the
     * table of the entity whose name or annotation is there. Null where none is meant. Inside a read action, with indexes.
     */
    fun at(file: PsiFile, offset: Int): String? {
        if (file is PsiJavaFile) return inJava(file, offset)
        val path = file.viewProvider.virtualFile
        val text = file.viewProvider.contents
        return when (path.extension?.lowercase()) {
            "xml" -> inMapper(text.toString(), offset)
            "sql" -> {
                val from = text.lastIndexOf(';', (offset - 1).coerceAtLeast(0)).let { if (it < offset) it + 1 else 0 }.coerceAtLeast(offset - MOST_AROUND)
                val to = text.indexOf(';', offset).let { if (it < 0) text.length else it }.coerceAtMost(offset + MOST_AROUND)
                meant(TableNames.events(text.substring(from, to)).events.flatMap { listOfNotNull(it.table, it.to) }, text, offset)
            }
            else -> null
        }
    }

    private fun inMapper(text: String, offset: Int): String? {
        val mapper = MapperXml.parse(text) ?: return null
        val statement = mapper.statements.lastOrNull { it.offset <= offset } ?: return null
        val end = text.indexOf("</${statement.tag}", statement.offset).let { if (it < 0) text.length else it }
        if (offset > end) return null
        return meant(MapperSql.uses(mapper, statement).let { it.writes + it.reads }, text, offset)
    }

    private fun inJava(file: PsiJavaFile, offset: Int): String? {
        // At the end of a word the caret is before the next sign
        val place = file.findElementAt(offset)?.takeIf { it !is PsiWhiteSpace } ?: file.findElementAt((offset - 1).coerceAtLeast(0)) ?: return null
        val annotation = PsiTreeUtil.getParentOfType(place, PsiAnnotation::class.java)
        if (annotation != null && (annotation.shortName() in TABLE_ANNOTATIONS || "@${annotation.shortName()}" in PART_TABLES)) named(annotation)?.let { return it }
        val cls = PsiTreeUtil.getParentOfType(place, PsiClass::class.java)
        if (cls != null && (place == cls.nameIdentifier || annotation != null && annotation.parent == cls.modifierList)) return tablesOf(cls).firstOrNull()
        val literal = PsiTreeUtil.getParentOfType(place, PsiLiteralExpression::class.java, false) ?: return null
        // The whole text: `"select * from " + ORDERS + " where …"`
        val whole = generateSequence<PsiExpression>(literal) { it.parent as? PsiPolyadicExpression ?: it.parent as? PsiParenthesizedExpression }.last()
        val query = annotation?.takeIf { it.shortName() in QUERIES }
        val sql = (if (query == null) put(whole) else queryOf(query))?.replace(TAGS, " ") ?: return null
        if (query == null && !SqlText.isSql(sql)) return null
        val name = meant(TableNames.uses(sql).let { it.writes + it.reads }, file.viewProvider.contents, offset) ?: return null
        if (query != null && isNative(query)) return name
        // JPA's queries name the class
        return PsiShortNamesCache.getInstance(project).getClassesByName(name.substringAfterLast('.'), everywhere).sortedBy { it.qualifiedName }.firstNotNullOfOrNull { tablesOf(it).firstOrNull() } ?: name
    }

    private fun meant(tables: List<String>, text: CharSequence, offset: Int): String? {
        fun isPart(at: Int) = at in text.indices && (Character.isJavaIdentifierPart(text[at]))
        val from = generateSequence(offset) { it - 1 }.first { !isPart(it - 1) }
        val to = generateSequence(offset) { it + 1 }.first { !isPart(it) }
        val word = text.substring(from, to)
        return tables.firstOrNull { it.substringAfterLast('.').equals(word, ignoreCase = true) } ?: tables.distinctBy { it.lowercase() }.singleOrNull()
    }

    // ---- which files ----

    private fun filesWith(word: String, sameCase: Boolean, where: Short = UsageSearchContext.ANY): List<VirtualFile> {
        ProgressManager.checkCanceled()
        val found = LinkedHashSet<VirtualFile>()
        PsiSearchHelper.getInstance(project).processCandidateFilesForText(everywhere, where, sameCase, word, CommonProcessors.CollectProcessor(found))
        return found.filter(::isRead)
    }

    /** Code with one of SQL's words in a text, and mapper files. */
    private fun filesWithSql(): Set<VirtualFile> =
        SQL_WORDS.flatMapTo(HashSet()) { filesWith(it, false, IN_TEXTS) } + filesWith("mapper", false).filter { it.extension == "xml" }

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
        return constants.flatMap { ReferencesSearch.search(it, everywhere).findAll() }.mapNotNull { it.element.containingFile?.virtualFile }.distinct().filter(::isRead).sortedBy { it.path }
    }

    // ---- entities ----

    private fun filesWithEntities(): List<VirtualFile> {
        val index = JavaAnnotationIndex.getInstance()
        val annotated = (TABLE_ANNOTATIONS + PART_TABLES.map { it.drop(1) } + "Entity").flatMap { index.getAnnotations(it, project, everywhere) }.mapNotNull { it.containingFile?.virtualFile }
        // MyBatis-Plus needs no annotation on `Order` when there is a `BaseMapper<Order>`
        val mapped = JavaSuperClassNameOccurenceIndex.getInstance().getOccurrences("BaseMapper", project, everywhere).flatMap { list ->
            list.referenceElements.flatMap { typesIn(it) }.mapNotNull { it.containingFile?.virtualFile }.filter(everywhere::contains)
        }
        return (annotated + mapped).distinct().sortedBy { it.path }
    }

    private fun entitiesOf(file: VirtualFile): List<Entity> {
        val code = PsiManager.getInstance(project).findFile(file) as? PsiJavaFile ?: return emptyList()
        if (ProjectCode.isTest(code)) return emptyList()
        return JavaMembers.classes(code).mapNotNull { cls ->
            val how = cls.annotations.firstNotNullOfOrNull { annotation -> annotation.shortName().takeIf { it == "Entity" || it in TABLE_ANNOTATIONS } }
            val own = tablesOf(cls).map { TableUse(TableUseKind.ENTITY, if (how == null) "BaseMapper" else "@$how", cls.name.orEmpty(), it, file.path, line(code, cls.nameIdentifier), offset(cls.nameIdentifier), key = cls.qualifiedName) }
            val parts = (listOf(cls) + cls.fields + cls.methods).flatMap { member ->
                member.annotations.flatMap(::withInner).filter { "@${it.shortName()}" in PART_TABLES }.mapNotNull { annotation ->
                    val name = named(annotation) ?: return@mapNotNull null
                    TableUse(TableUseKind.ENTITY, "@${annotation.shortName()}", if (member == cls) cls.name.orEmpty() else "${cls.name}.${member.name}", name, file.path, line(code, annotation), offset(annotation), key = cls.qualifiedName)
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

    /** The fields of [file]'s entities that lead to one of [entities]: a query goes through them by their names alone. */
    private fun fieldsWith(entities: List<Entity>, file: VirtualFile): List<String> {
        if (entities.isEmpty()) return emptyList()
        val code = PsiManager.getInstance(project).findFile(file) as? PsiJavaFile ?: return emptyList()
        return JavaMembers.classes(code).filter { cls -> cls.annotations.any { it.shortName() in KEPT } }.flatMap { it.fields.toList() }
            .filter { field -> entities.any { it.cls == leadsTo(field)?.qualifiedName } }.map { it.name }
    }

    /** The class behind an entity's field: `Client client`, `List<Item> items`, `Map<Long, Item> byId`. */
    private fun leadsTo(field: PsiField): PsiClass? = (field.type as? PsiClassType)?.let { type -> (type.parameters.lastOrNull() as? PsiClassType ?: type).resolve() }

    /** The entity a query calls [name]; one with its package, or by the class's name alone. */
    private fun entityCalled(name: String): PsiClass? =
        PsiShortNamesCache.getInstance(project).getClassesByName(name.substringAfterLast('.'), everywhere).sortedBy { it.qualifiedName }
            .firstOrNull { cls -> ('.' !in name || cls.qualifiedName == name) && cls.annotations.any { it.shortName() == "Entity" } }

    private fun hasBaseMapper(cls: PsiClass): Boolean =
        JavaSuperClassNameOccurenceIndex.getInstance().getOccurrences("BaseMapper", project, everywhere).any { list -> list.referenceElements.any { cls in typesIn(it) } }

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
                TableUse(kind, "mapper XML", MapperLinks.label(mapper.namespace, statement.label), table, file.path, statement.line, statement.offset, method, MapperStatements.key(mapper.namespace, statement.name))
            }
        }
    }

    /** The tables that are meant, a written one first, each as written. */
    private fun TablesOf.meant(isMeant: (String) -> Boolean): List<Pair<TableUseKind, String>> =
        writes.filter(isMeant).take(1).map { TableUseKind.WRITES to it } + reads.filter(isMeant).take(1).map { TableUseKind.READS to it }

    private inner class JavaUses(private val code: PsiJavaFile, private val wanted: Wanted, private val entities: List<Entity>) {

        val found = ArrayList<TableUse>()
        private val byName = entities.flatMap { listOf(it.name, it.cls) }.toSet()
        private val called = HashMap<String, PsiClass?>()
        private val direct = RepositoryCalls(entities.mapTo(HashSet()) { it.cls }, hasQuery = ::hasQuery)

        init {
            code.accept(Texts())
            if (entities.isNotEmpty()) direct.direct(code).distinctBy { it.how to placed(code, it.place).key }.mapTo(found) { called(it, code, wanted.shown) }
        }

        private inner class Texts : JavaRecursiveElementWalkingVisitor() {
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
                // `"Deleted snapshot " + path + " from orders"`: the last piece alone would be one of SQL
                if (text(expression) || put(expression)?.let(SqlText::isSentence) == true) unread(expression).forEach { it.accept(Texts()) } else super.visitPolyadicExpression(expression)
            }

            /** `String.format("select * from %s", ORDERS)`: the table isn't in the text itself. */
            override fun visitMethodCallExpression(expression: PsiMethodCallExpression) {
                if (!text(expression)) super.visitMethodCallExpression(expression)
            }

            /**
             * The pieces of a text that only the running program knows: `"select … " + (all ? "from a" : "from b")`. Each needs a visitor of its
             * own: this one would go on from there to what stands beside it.
             */
            private fun unread(text: PsiExpression): List<PsiExpression> = when {
                put(text) == null -> listOf(text)
                text is PsiPolyadicExpression -> text.operands.flatMap(::unread)
                text is PsiParenthesizedExpression -> text.expression?.let(::unread).orEmpty()
                else -> emptyList()
            }

            private fun text(expression: PsiExpression): Boolean {
                val sql = put(expression)?.takeIf(SqlText::isSql) ?: return false
                add(TableNames.uses(sql).meant { wanted.isMeant(it) || it in byName }.withPaths(sql), "SQL in a string", expression)
                return true
            }
        }

        private fun query(annotation: PsiAnnotation) {
            val value = queryOf(annotation) ?: return
            val isNative = isNative(annotation)
            // `#{#entityName}` is the class the repository is for
            val sql = ENTITY_NAME.replace(value) { entityOf(annotation)?.name ?: "?" }.replace(TAGS, " ")
            val named = TableNames.uses(sql).meant { if (isNative) wanted.isMeant(it) else it in byName }
            add(if (isNative) named else named.withPaths(sql), "@${annotation.shortName()}", annotation)
        }

        /** And the table [query], in JPA's language, reads by going through a field to its entity. */
        private fun List<Pair<TableUseKind, String>>.withPaths(query: String): List<Pair<TableUseKind, String>> {
            if (entities.isEmpty() || '.' !in query || any { it.first == TableUseKind.READS }) return this
            return this + listOfNotNull(JpaPaths.of(query).firstNotNullOfOrNull(::entityOn)?.let { TableUseKind.READS to tableOf(it) })
        }

        private fun entityOn(path: JpaPath): Entity? {
            var cls = called.getOrPut(path.entity) { entityCalled(path.entity) } ?: return null
            path.fields.forEachIndexed { i, name ->
                val next = cls.findFieldByName(name, true)?.let(::leadsTo) ?: return null
                // The key of the other one is in the first one's table: `l.client.id`
                val isRead = if (i == path.fields.lastIndex) path.isRead else !isKey(next, path.fields[i + 1])
                if (isRead) entities.firstOrNull { it.cls == next.qualifiedName }?.let { return it }
                cls = next
            }
            return null
        }

        /** Its annotation can stand above the getter as well. */
        private fun isKey(cls: PsiClass, name: String): Boolean =
            cls.findFieldByName(name, true)?.annotations.orEmpty().any { it.shortName() in KEYS } ||
                cls.findMethodsByName("get" + StringUtil.capitalize(name), true).any { getter -> getter.annotations.any { it.shortName() in KEYS } }

        private fun tableOf(entity: Entity): String = entity.uses.first { wanted.isMeant(it.table) }.table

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
                val isSpringData = InheritanceUtil.isInheritor(above.resolve() as? PsiClass, "org.springframework.data.repository.Repository")
                if (!isSpringData && !isDataAccess(above)) continue
                // The second one of `JpaRepository<Item, OrderId>` is only the key
                if (isSpringData && above.typeParameters.firstOrNull()?.let(::typeIn) != type) continue
                val table = tableOf(entity)
                found += TableUse(TableUseKind.REPOSITORY, name, cls.name.orEmpty(), table, code.virtualFile.path, line(code, above), offset(above), key = cls.qualifiedName)
                if (isSpringData) for ((kind, method) in direct.derived(cls)) {
                    val node = CallTargets.node(method)
                    val file = method.containingFile as? PsiJavaFile ?: code // an interface that it extends has one of its own
                    found += TableUse(kind, "query by its name", node.display, table, file.virtualFile.path, line(file, method.nameIdentifier), offset(method.nameIdentifier), node, node.key)
                }
                return
            }
        }

        /** By its name, or by what a class for every entity extends itself: yudao's `BaseMapperX<T>` is a `BaseMapper<T>`. */
        private fun isDataAccess(above: PsiJavaCodeReferenceElement, depth: Int = 0): Boolean =
            DATA_ACCESS.containsMatchIn(above.referenceName.orEmpty()) || depth < MOST_ABOVE && (above.resolve() as? PsiClass)?.let { cls ->
                listOfNotNull(cls.extendsList, cls.implementsList).flatMap { it.referenceElements.toList() }
                    .any { next -> next.typeParameters.any { (it as? PsiClassType)?.resolve() is PsiTypeParameter } && isDataAccess(next, depth + 1) }
            } == true

        private fun add(tables: List<Pair<TableUseKind, String>>, how: String, place: PsiElement) {
            if (tables.isEmpty()) return
            val at = placed(code, place)
            tables.mapTo(found) { (kind, table) -> TableUse(kind, how, at.label, table, code.virtualFile.path, line(code, place), offset(place), at.method, at.key) }
        }
    }

    // ---- the text of an expression ----

    private val names = MessageNames(project)

    /** What an annotation such as `@Query` runs. */
    private fun queryOf(annotation: PsiAnnotation): String? =
        (annotation.findDeclaredAttributeValue("query") ?: annotation.findDeclaredAttributeValue("value"))?.let(::written)

    /** SQL, which names tables; JPA's own language names classes. */
    private fun isNative(annotation: PsiAnnotation): Boolean = annotation.shortName() in NATIVE ||
        (annotation.findDeclaredAttributeValue("nativeQuery") as? PsiExpression)?.let { names.constant(it) } == true ||
        fullName(annotation).let { ".jdbc." in it || ".r2dbc." in it }

    /** Without the library, what the import says. */
    private fun fullName(annotation: PsiAnnotation): String =
        annotation.qualifiedName?.takeIf { '.' in it } ?: (annotation.containingFile as? PsiJavaFile)?.let(JavaMembers::importedNames)?.get(annotation.shortName()).orEmpty()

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
            else expression.operands.map { it to put(it) }.takeIf { all -> all.any { it.second != null } }?.joinToString("") { (piece, text) ->
                // `"from orders" + where`: that goes on after the name, `"from orders_" + year` in it
                text ?: if (CLAUSE.containsMatchIn(piece.text)) " ${SqlTokens.VARIABLE} " else SqlTokens.VARIABLE.toString()
            }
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

    // ---- helpers ----

    private fun text(value: PsiAnnotationMemberValue): String? = (value as? PsiExpression)?.let { names.constant(it) as? String }

    /** The classes in the brackets behind [reference]: `Order` and `Long` in `JpaRepository<Order, Long>`, and for a `T extends Order` its Order. */
    private fun typesIn(reference: PsiJavaCodeReferenceElement): List<PsiClass> = reference.typeParameters.mapNotNull(::typeIn)

    private fun typeIn(brackets: PsiType): PsiClass? = (brackets as? PsiClassType)?.resolve()?.let(RepositoryCalls::bound)

    private fun offset(place: PsiElement?): Int = place?.textRange?.startOffset ?: 0

    private fun line(code: PsiFile, place: PsiElement?): Int = StringUtil.offsetToLineNumber(code.viewProvider.contents, offset(place)).coerceAtLeast(0)

    companion object {
        /** So many files are read for one table; a table called `user` or `host` has its name in thousands. */
        const val MOST_FILES = 1_000
        private const val MOST_ABOVE = 20

        /** A statement of an SQL file is read this far around the caret. */
        private const val MOST_AROUND = 20_000

        /** The words of a text block (`"""`) count as plain text to the index. */
        private val IN_TEXTS = (UsageSearchContext.IN_STRINGS.toInt() or UsageSearchContext.IN_PLAIN_TEXT.toInt()).toShort()

        private val SQL_WORDS = listOf("from", "join", "into", "update", "select", "delete")

        /** A piece of code whose name says that it gives a part of a statement: `where`, `orderBy()`, `sql.condition()`. */
        private val CLAUSE = Regex("where|clause|condition|criteria|filter|predicate|order|group|limit|join|sort|paging|query", RegexOption.IGNORE_CASE)

        /** The classes whose fields a query in JPA's language can go through. */
        private val KEPT = setOf("Entity", "MappedSuperclass", "Embeddable")
        private val KEYS = setOf("Id", "EmbeddedId")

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
