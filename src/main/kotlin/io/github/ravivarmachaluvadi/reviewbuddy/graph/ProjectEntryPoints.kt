package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ModuleRootManager
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiCompiledElement
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiModifierList
import com.intellij.psi.impl.java.stubs.index.JavaAnnotationIndex
import com.intellij.psi.impl.java.stubs.index.JavaMethodNameIndex
import com.intellij.psi.impl.java.stubs.index.JavaSuperClassNameOccurenceIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.GlobalSearchScopesCore
import io.github.ravivarmachaluvadi.reviewbuddy.psi.JavaMembers
import io.github.ravivarmachaluvadi.reviewbuddy.psi.readPsiInSmartMode

/**
 * One place where work comes into the project, as plain data. [module] is the IntelliJ module its file is in; [senders] are the
 * project's own methods that send what a listener listens to, by name (phase 7c).
 */
data class FoundEntryPoint(val entryPoint: EntryPoint, val method: MethodNode, val module: String = "", val senders: List<String> = emptyList())

/** @param modules how many modules of the project have main code: with more than one, each row says which it is in */
data class EntryPointList(val found: List<FoundEntryPoint>, val modules: Int = 1)

/**
 * Every entry point of the project's main code (phase 7h), by [EntryPointDetector]'s rules, so the list and the flows agree.
 *
 * The index names the files that can have one: those that use an annotation the detector knows (or a team's own that carries a
 * mapping), those with a class below a type it knows, and those with a `main`. Only these files are read. Each has a read action
 * of its own, so typing waits for one file at most, and starts only that file again.
 */
class ProjectEntryPoints(private val project: Project) {

    /** Waits for indexing, so call it off the UI thread, or in a test. [progress] hears how much is done, 0 to 1. */
    fun find(progress: (Double) -> Unit = {}): EntryPointList {
        val files = readPsiInSmartMode(project, ::candidates)
        val found = LinkedHashMap<String, FoundEntryPoint>()
        files.forEachIndexed { index, file ->
            // By file and method: the same class can be in two modules, and a mapping's interface and its class in two files
            for (entry in readPsiInSmartMode(project) { entriesOf(file) }) found.putIfAbsent("${entry.method.filePath} ${entry.method.key}", entry)
            progress((index + 1.0) / files.size)
        }
        return EntryPointList(withSenders(found.values.toList()), readPsiInSmartMode(project, ::modulesWithMainCode))
    }

    /** Phase 7c: each listener with who sends to it, or publishes what it hears (phase 8a). Read file by file, as above; without a listener nothing is searched. */
    private fun withSenders(found: List<FoundEntryPoint>): List<FoundEntryPoint> {
        if (found.none { it.entryPoint.kind in LISTENERS }) return found
        val links = MessageLinks(project)
        val graph = CallGraphBuilder(project)
        val senders = HashMap<Pair<String?, String>, java.util.TreeSet<String>>()
        for (file in readPsiInSmartMode(project, links::files)) {
            val here = readPsiInSmartMode(project) {
                links.sendsIn(file).flatMap { sent ->
                    val sender = graph.enclosingCode(sent.call)?.node?.display
                    if (sender == null) emptyList() else sent.listeners.map { CallTargets.node(it).let { node -> node.filePath to node.key } to sender }
                }
            }
            here.forEach { (listener, sender) -> senders.getOrPut(listener) { java.util.TreeSet() } += sender }
        }
        return found.map { entry -> entry.copy(senders = senders[entry.method.filePath to entry.method.key]?.toList().orEmpty()) }
    }

    /** [method] in today's code, by its signature: its lines may have moved since. Null when it's gone. In a read action, in smart mode. */
    fun locate(method: MethodNode): PsiMethod? =
        JavaPsiFacade.getInstance(project).findClasses(method.key.substringBefore('#'), GlobalSearchScope.projectScope(project))
            .flatMap(JavaMembers::methods)
            .filter { CallTargets.node(it).key == method.key }
            .let { same -> same.firstOrNull { it.containingFile?.virtualFile?.path == method.filePath } ?: same.firstOrNull() }

    private fun entriesOf(file: VirtualFile): List<FoundEntryPoint> {
        if (!file.isValid) return emptyList()
        return methods(file).flatMap { method ->
            // A method with no code of its own: a client's, or an interface's, whose classes serve the requests
            if (CallTargets.isAbstract(method)) EntryPointDetector.servedBy(method)
            else listOfNotNull(EntryPointDetector.detect(method)?.let { it to method })
        }.map { (entryPoint, method) -> FoundEntryPoint(entryPoint, CallTargets.node(method), ProjectCode.moduleOf(method)) }
    }

    private fun methods(file: VirtualFile): List<PsiMethod> =
        (PsiManager.getInstance(project).findFile(file) as? PsiJavaFile)?.let(JavaMembers::classes).orEmpty().flatMap(JavaMembers::methods)

    private fun modulesWithMainCode(): Int =
        ModuleManager.getInstance(project).modules.count { ModuleRootManager.getInstance(it).getSourceRoots(false).isNotEmpty() }

    private fun candidates(): List<VirtualFile> {
        val main = GlobalSearchScopesCore.projectProductionScope(project)
        val everywhere = GlobalSearchScope.allScope(project)
        val files = LinkedHashSet<VirtualFile>()
        fun add(file: VirtualFile?) {
            if (file != null && main.contains(file)) files += file
        }

        val annotations = JavaAnnotationIndex.getInstance()
        closure(EntryPointDetector.annotations) { name, first ->
            ProgressManager.checkCanceled()
            // A team's own annotation can come from a library: only for one that carries a mapping are the libraries searched
            val carries = !first || name in EntryPointDetector.carriedAnnotations
            annotations.getAnnotations(name, project, if (carries) everywhere else main).mapNotNull { annotation ->
                add(annotation.containingFile?.virtualFile)
                if (!carries) null else ((annotation.owner as? PsiModifierList)?.parent as? PsiClass)?.takeIf { it.isAnnotationType }?.name
            }
        }

        val types = JavaSuperClassNameOccurenceIndex.getInstance()
        val grpc = types.getAllKeys(project).filter(EntryPointDetector::isGrpcBase)
        // By full name. A name without a package is a project's class or gRPC's. No library's class is below a project's, and in
        // the libraries a short name such as Builder would lead from one class to all others of that name
        closure(EntryPointDetector.types + grpc) { type, first ->
            ProgressManager.checkCanceled()
            // The libraries too: a company's own base class for its jobs is often in one
            types.getOccurrences(type.substringAfterLast('.'), project, if (first || '.' in type) everywhere else main).mapNotNull { list ->
                val cls = list.parent as? PsiClass
                if (list is PsiCompiledElement) cls?.qualifiedName?.takeIf { '.' !in type || list.referenceElements.any { it.qualifiedName == type } }
                else {
                    add(list.containingFile?.virtualFile)
                    cls?.name
                }
            }
        }

        // Not PsiShortNamesCache: of classes with the same full name, as each module's shop.App, it gives only one
        JavaMethodNameIndex.getInstance().getMethods("main", project, main).forEach { add(it.containingFile?.virtualFile) }
        return files.sortedBy { it.path }
    }

    private companion object {
        val LISTENERS = setOf(EntryPointKind.KAFKA, EntryPointKind.RABBITMQ, EntryPointKind.JMS, EntryPointKind.EVENT)
    }
}

/** Calls [next] once for each name of [start] (true) and for each new name that gives (false), until there is none left. */
internal fun closure(start: Collection<String>, next: (String, Boolean) -> Collection<String>) {
    val seen = LinkedHashSet(start)
    val queue = ArrayDeque(start.map { it to true })
    while (queue.isNotEmpty()) {
        val (name, first) = queue.removeFirst()
        for (found in next(name, first)) if (seen.add(found)) queue += found to false
    }
}
