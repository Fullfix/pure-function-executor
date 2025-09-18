package org.pure.function.purefunctions

import com.intellij.openapi.editor.Document
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiTreeUtil
import com.jetbrains.python.psi.PyAssignmentStatement
import com.jetbrains.python.psi.PyClass
import com.jetbrains.python.psi.PyFunction
import com.jetbrains.python.psi.PyTargetExpression
import com.jetbrains.python.psi.types.TypeEvalContext
import java.io.File


private fun guessModuleName(e: PsiElement?): String? {
    val file = e?.containingFile ?: return null
    val vFile = file.virtualFile ?: return null
    return vFile.nameWithoutExtension.takeIf { it.isNotBlank() }
}

private fun addExternalFileDir(externalFilePaths: MutableSet<String>, path: String?) {
    if (path == null || path.isBlank()) return
    File(path).parent?.let { parent -> if (parent.isNotBlank()) externalFilePaths.add(parent) }
}

private fun isElementInProject(project: Project, e: PsiElement?): Boolean {
    if (e == null) return false
    val f = e.containingFile ?: return false
    val v = f.virtualFile ?: return false
    val idx = ProjectFileIndex.getInstance(project)
    return idx.isInContent(v)
}

fun hasGlobalMarker(assign: PyAssignmentStatement): Boolean {
    var prev = assign.prevSibling

    while (prev != null && prev.text.trim().isEmpty()) {
        prev = prev.prevSibling
    }

    if (prev is PsiComment) {
        val text = prev.text.trim()
        return text.contains("@constant")
    }

    return false
}


fun isPure(fn: PyFunction): PurityResult {
    val project = fn.project
    val fileIndex = ProjectFileIndex.getInstance(project)

    val cache = mutableMapOf<PyFunction, Boolean>()
    val checking = mutableSetOf<PyFunction>()
    val impurityReasons = mutableListOf<String>()

    val includeFunctions = mutableSetOf<PyFunction>()
    val includeClasses = mutableListOf<PyClass>()
    val externalModuleNames = mutableSetOf<String>()
    val externalFilePaths = mutableSetOf<String>()
    val collectedImportAliases = mutableMapOf<String, String>()
    val collectedImportAliasResolved = mutableMapOf<String, PsiElement?>()

    val allVariables = mutableSetOf<PyTargetExpression>()
    val allFunctions = mutableSetOf<PyFunction>()
    val allConstructors = mutableSetOf<PyClass>()

    // for superclass resolution
    val typeEvalCtx = TypeEvalContext.codeAnalysis(project, fn.containingFile)

    // forward-declare checker so includeClassHierarchy can call it
    lateinit var checkFnRec: (PyFunction) -> Boolean

    // collect allowed #@constant assignments from a given PyFile (module-level only)
    fun collectAllowedAssignsFromFile(pyFile: PsiFile?): Set<PyAssignmentStatement> {
        if (pyFile == null) return emptySet()
        val assigns = PsiTreeUtil.collectElementsOfType(pyFile, PyAssignmentStatement::class.java)
        val allowed = mutableSetOf<PyAssignmentStatement>()
        for (a in assigns) {
            // skip if inside function/class
            if (PsiTreeUtil.getParentOfType(a, PyFunction::class.java, PyClass::class.java) != null) continue
            if (hasGlobalMarker(a)) {
                allowed.add(a)
            }
        }
        return allowed
    }

    // include class hierarchy and ensure __init__ is pure; collect class as included
    fun includeClassHierarchy(start: PyClass): Boolean {
        val queue = ArrayDeque<PyClass>()
        queue.add(start)

        while (queue.isNotEmpty()) {
            val cls = queue.removeFirst()

            if (includeClasses.contains(cls)) {
                continue
            }
            includeClasses.add(cls)

            val clsVf = cls.containingFile?.virtualFile
            if (clsVf == null || !fileIndex.isInContent(clsVf)) {
                addExternalFileDir(externalFilePaths, clsVf?.path)
                guessModuleName(cls)?.let { externalModuleNames.add(it) }
                continue
            }

            // check __init__ if present
            val initMethod = cls.methods.firstOrNull { it.name == "__init__" }
            if (initMethod != null) {
                if (initMethod in checking) {
                    // recursion edge — optimistic accept
                } else {
                    val ok = checkFnRec(initMethod)
                    if (!ok) {
                        impurityReasons.add("Class '${cls.name}' has impure __init__")
                        return false
                    }
                    includeFunctions.add(initMethod)
                }
            }

            // enqueue superclasses
            try {
                val supers = cls.getSuperClasses(typeEvalCtx)
                for (s in supers) if (s != null) queue.addLast(s)
            } catch (_: Throwable) {
                // ignore weird PSI resolution errors
            }
        }
        return true
    }

    // checker implementation (assigned after includeClassHierarchy definition)
    checkFnRec = fun(cur: PyFunction): Boolean {
        cache[cur]?.let { return it }
        if (cur in checking) return true

        // if method — ensure containing class hierarchy is included and OK
        cur.containingClass?.let { containingCls ->
            val ok = includeClassHierarchy(containingCls)
            if (!ok) {
                cache[cur] = false
                return false
            }
        }

        val deps = findDependencies(cur)

        // accumulate transitive data
        allVariables.addAll(deps.variables)
        allFunctions.addAll(deps.functions)
        allConstructors.addAll(deps.constructors)
        collectedImportAliases.putAll(deps.importAliases)
        collectedImportAliasResolved.putAll(deps.importAliasResolved)

        // module-level variables => impure
        if (deps.variables.isNotEmpty()) {
            impurityReasons.add("Function '${cur.name}' references module-level variables: ${deps.variables.mapNotNull { it.name }}")
            cache[cur] = false
            return false
        }

        checking.add(cur)

        // handle import aliases: if resolved and external -> record external module/file; if unresolved -> guess top pkg
        for ((alias, dotted) in deps.importAliases) {
            val resolved = deps.importAliasResolved[alias]
            if (resolved != null) {
                if (!isElementInProject(project, resolved)) {
                    val pkg = dotted.substringBefore('.')
                    if (pkg.isNotBlank()) externalModuleNames.add(pkg)
                    val vfile = resolved.containingFile?.virtualFile
                    if (vfile != null) addExternalFileDir(externalFilePaths, vfile.path)
                } else {
                    // resolved and in project -> will be handled by recursion through functions/classes
                }
            } else {
                val pkg = dotted.substringBefore('.')
                if (pkg.isNotBlank()) externalModuleNames.add(pkg)
            }
        }

        // recurse into referenced functions
        for (depFn in deps.functions) {
            // if depFn is method -> include its class hierarchy
            depFn.containingClass?.let { c ->
                val okCls = includeClassHierarchy(c)
                if (!okCls) {
                    impurityReasons.add("Function '${cur.name}' depends on class '${c.name}' with impure constructor")
                    cache[cur] = false
                    checking.remove(cur)
                    return false
                }
            }

            val vfile = depFn.containingFile?.virtualFile
            if (vfile == null) {
                // unknown -> treat as external/skip
                continue
            }
            if (!fileIndex.isInContent(vfile)) {
                addExternalFileDir(externalFilePaths, vfile.path)
                guessModuleName(depFn)?.let { externalModuleNames.add(it) }
                continue
            }

            val ok = if (depFn in checking) true else checkFnRec(depFn)
            if (!ok) {
                impurityReasons.add("Function '${cur.name}' depends on impure function '${depFn.name}'")
                cache[cur] = false
                checking.remove(cur)
                return false
            }
            includeFunctions.add(depFn)
        }

        // constructors/classes referenced explicitly: include hierarchy & check __init__
        for (cls in deps.constructors) {
            val okCls = includeClassHierarchy(cls)
            if (!okCls) {
                impurityReasons.add("Function '${cur.name}' depends on class '${cls.name}' with impure constructor")
                cache[cur] = false
                checking.remove(cur)
                return false
            }
        }

        checking.remove(cur)
        cache[cur] = true
        includeFunctions.add(cur)
        return true
    }

    val overall = checkFnRec(fn)

    // collect allowed global assignments from root + included files (so bundler can inject them)
    val allowedAssigns = mutableSetOf<PyAssignmentStatement>()

    // root file
    allowedAssigns.addAll(collectAllowedAssignsFromFile(fn.containingFile))

    // from included functions' files
    for (f in includeFunctions) {
        allowedAssigns.addAll(collectAllowedAssignsFromFile(f.containingFile))
    }
    // from included classes' files
    for (c in includeClasses) {
        allowedAssigns.addAll(collectAllowedAssignsFromFile(c.containingFile))
    }

    val depData = DependencyData(
        variables = allVariables,
        functions = allFunctions,
        constructors = allConstructors,
        importAliases = collectedImportAliases.toMap(),
        importAliasResolved = collectedImportAliasResolved.toMap(),
        allowedGlobalAssignments = allowedAssigns.toSet()
    )

    return PurityResult(
        isPure = overall,
        impurityReasons = impurityReasons,
        dependencyData = depData,
        projectFunctions = includeFunctions,
        projectClasses = includeClasses.reversed(),
        externalModuleNames = externalModuleNames,
        externalFilePaths = externalFilePaths,
        importAliases = collectedImportAliases.toMap()
    )
}





data class PurityResult(
    val isPure: Boolean,
    val impurityReasons: List<String>,
    val dependencyData: DependencyData,
    val projectFunctions: Set<PyFunction>,
    val projectClasses: List<PyClass>,
    val externalModuleNames: Set<String>,         // top-level package names to import (e.g. "numpy")
    val externalFilePaths: Set<String>,           // parent dirs to add to sys.path
    val importAliases: Map<String, String>
)