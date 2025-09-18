package org.pure.function.purefunctions

import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiPolyVariantReference
import com.intellij.psi.PsiReference
import com.intellij.psi.ResolveResult
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.PsiTreeUtil
import com.jetbrains.python.psi.PyAssignmentStatement
import com.jetbrains.python.psi.PyClass
import com.jetbrains.python.psi.PyElement
import com.jetbrains.python.psi.PyFile
import com.jetbrains.python.psi.PyFromImportStatement
import com.jetbrains.python.psi.PyFunction
import com.jetbrains.python.psi.PyImportStatement
import com.jetbrains.python.psi.PyParameter
import com.jetbrains.python.psi.PyQualifiedExpression
import com.jetbrains.python.psi.PyReferenceExpression
import com.jetbrains.python.psi.PyTargetExpression
import com.jetbrains.python.psi.resolve.PyResolveContext
import com.jetbrains.python.psi.types.TypeEvalContext
import java.io.File


// add importAliasResolved to DependencyData so we know where alias points (psi element or null)
data class DependencyData(
    val variables: Set<PyTargetExpression>,
    val functions: Set<PyFunction>,
    val constructors: Set<PyClass>,
    val importAliases: Map<String, String>,               // alias -> dotted module
    val importAliasResolved: Map<String, PsiElement?>,    // alias -> resolved PSI element (if any)
    val allowedGlobalAssignments: Set<PyAssignmentStatement> // assignments marked with #@global
)

private fun multiResolveSafe(ref: PsiReference?): Array<ResolveResult> =
    (ref as? PsiPolyVariantReference)?.multiResolve(false) ?: emptyArray()
fun findDependencies(fn: PyFunction): DependencyData {
    val project = fn.project
    val body = fn.statementList ?: return DependencyData(emptySet(), emptySet(), emptySet(), emptyMap(), emptyMap(), emptySet())

    val ctx = PyResolveContext.defaultContext(
        TypeEvalContext.codeInsightFallback(project)
    ).withTypeEvalContext(
        TypeEvalContext.codeAnalysis(project, fn.containingFile)
    )

    val aliasToModule = mutableMapOf<String, String>()
    val aliasToResolved = mutableMapOf<String, PsiElement?>()

    val containingFile = fn.containingFile

    // collect "import ..." style
    val importStatements = PsiTreeUtil.collectElementsOfType(containingFile, PyImportStatement::class.java)
    for (imp in importStatements) {
        for (el in imp.importElements) {
            val dotted = el.importedQName?.toString() ?: el.reference?.canonicalText ?: el.text ?: continue
            val alias = el.asName ?: dotted.substringAfterLast('.')
            aliasToModule[alias] = dotted
            val resolved = multiResolveSafe(el.reference).mapNotNull { it.element }.firstOrNull()
            aliasToResolved[alias] = resolved
        }
    }

    // collect "from ... import ..." style
    val fromImports = PsiTreeUtil.collectElementsOfType(containingFile, PyFromImportStatement::class.java)
    for (from in fromImports) {
        val rawSourceText = from.importSource?.text?.trim()?.takeIf { it.isNotBlank() }
        val refCanonical = from.importSource?.reference?.canonicalText
        val moduleName = rawSourceText ?: refCanonical ?: continue

        for (el in from.importElements) {
            val importedShort = el.importedQName?.lastComponent?.toString()
                ?: el.reference?.canonicalText?.substringAfterLast('.')
                ?: el.text ?: continue
            val alias = el.asName ?: importedShort
            val dotted = "$moduleName.$importedShort"
            aliasToModule[alias] = dotted
            val resolved = multiResolveSafe(el.reference).mapNotNull { it.element }.firstOrNull()
            aliasToResolved[alias] = resolved
        }
    }

    // collect allowed module-level #@global assignments located in this file
    val allowedAssigns = mutableSetOf<PyAssignmentStatement>()
    val topAssigns = PsiTreeUtil.findChildrenOfType(containingFile, PyAssignmentStatement::class.java)
    for (a in topAssigns) {
        if (PsiTreeUtil.getParentOfType(a, PyFunction::class.java, PyClass::class.java) != null) continue
        if (hasGlobalMarker(a)) allowedAssigns.add(a)
    }

    // walk references in function body
    val refs = PsiTreeUtil.collectElementsOfType(body, PyReferenceExpression::class.java)

    val variables = mutableSetOf<PyTargetExpression>()
    val functions = mutableSetOf<PyFunction>()
    val constructors = mutableSetOf<PyClass>()

    for (ref in refs) {
        // compute leftmost token of dotted name: "np.array" -> "np", "self.a" -> "self"
        val topName = run {
            val t = ref.text
            val idx = t.indexOf('.')
            if (idx == -1) t else t.substring(0, idx)
        }

        // attempt normal resolve first
        val reference = ref.reference
        val results = multiResolveSafe(reference)

        if (results.isNotEmpty()) {
            val rawElements = results.mapNotNull { it.element }
            // filter out params and locals defined inside this function body
            val filtered = rawElements.filter { el ->
                if (el is PyParameter) return@filter false
                if (el is PyTargetExpression && PsiTreeUtil.isAncestor(body, el, false)) return@filter false
                true
            }
            if (filtered.isEmpty()) continue

            // if there are functions/classes among resolves — prefer them
            val resolvedFunctions = filtered.filterIsInstance<PyFunction>().toSet()
            val resolvedClasses = filtered.filterIsInstance<PyClass>().toSet()
            if (resolvedFunctions.isNotEmpty() || resolvedClasses.isNotEmpty()) {
                functions.addAll(resolvedFunctions)
                constructors.addAll(resolvedClasses)
                continue
            }

            // otherwise candidates are PyTargetExpression (or other). We must decide whether to treat as module-level variable
            val targetCandidates = filtered.filterIsInstance<PyTargetExpression>().toMutableSet()
            if (targetCandidates.isEmpty()) continue

            // Heuristic: if a target is defined inside a class, don't treat it as module-level global
            val nonClassTargets = targetCandidates.filter { t ->
                PsiTreeUtil.getParentOfType(t, PyClass::class.java) == null
            }.toMutableSet()

            // Additional heuristic: if the reference is qualified (qualifier.attr) and qualifier resolves to:
            //  - a parameter of the function OR
            //  - a local variable assigned inside the function
            // then treat attribute usage as local (skip).
            val parentQual = (ref.parent as? PyQualifiedExpression)?.qualifier
            if (parentQual != null) {
                val qRef = parentQual.reference
                val qResolved = multiResolveSafe(qRef).mapNotNull { it.element }.firstOrNull()
                if (qResolved is PyParameter) {
                    // attribute on parameter -> not module variable
                    continue
                }
                if (qResolved is PyTargetExpression && PsiTreeUtil.isAncestor(body, qResolved, false)) {
                    // qualifier is local variable assigned in this function -> attribute is local
                    continue
                }
                // if qualifier is an import alias (aliasToModule contains its name) — it's module usage, not global var
                if (parentQual is PyReferenceExpression) {
                    val qName = parentQual.name
                    if (qName != null && aliasToModule.containsKey(qName)) {
                        continue
                    }
                }
            }

            // If topName is an import alias in this file (aliasToModule) — skip treating as module-level var
            if (aliasToModule.containsKey(topName)) continue

            // Exclude targets that are actually import-binding targets (alias defined in this file and resolved)
            val realNonAliasTargets = nonClassTargets.filter { t ->
                val n = t.name ?: return@filter true
                val mapped = aliasToModule[n]
                val resolvedAlias = aliasToResolved[n]
                !(mapped != null && resolvedAlias != null)
            }

            if (realNonAliasTargets.isNotEmpty()) {
                variables.addAll(realNonAliasTargets)
            }
            continue
        }

        // nothing resolved -> attempt to use alias maps / fallback search
        val mapped = aliasToModule[topName]
        val aliasResolved = aliasToResolved[topName]

        if (aliasResolved != null) {
            val vfile = aliasResolved.containingFile?.virtualFile
            val inProject = (vfile != null) && ProjectFileIndex.getInstance(project).isInContent(vfile)

            if (inProject) {
                when (aliasResolved) {
                    is PyFunction -> {
                        functions.add(aliasResolved)
                    }
                    is PyClass -> {
                        constructors.add(aliasResolved)
                    }
                    else -> {
                        // aliasResolved likely a module/file: try to find symbol inside it
                        val nameToFind = mapped?.substringAfterLast('.') ?: ref.name ?: continue
                        val file = aliasResolved.containingFile
                        if (file != null) {
                            val funcs = PsiTreeUtil.findChildrenOfType(file, PyFunction::class.java)
                            val foundFn = funcs.firstOrNull { it.name == nameToFind }
                            if (foundFn != null) { functions.add(foundFn); continue }
                            val classes = PsiTreeUtil.findChildrenOfType(file, PyClass::class.java)
                            val foundCls = classes.firstOrNull { it.name == nameToFind }
                            if (foundCls != null) { constructors.add(foundCls); continue }
                            val targets = PsiTreeUtil.findChildrenOfType(file, PyTargetExpression::class.java)
                            val foundTarget = targets.firstOrNull { it.name == nameToFind }
                            if (foundTarget != null) { variables.add(foundTarget); continue }
                        }
                    }
                }
                continue
            } else {
                // resolved but outside project -> external import usage, ignore as variable
                continue
            }
        }

        // fallback: mapped dotted -> search project files (best-effort)
        if (mapped != null) {
            val dottedParts = mapped.split('.').filter { it.isNotBlank() }
            if (dottedParts.isNotEmpty()) {
                val candidateName = dottedParts.last() + ".py"
                val scope = GlobalSearchScope.projectScope(project)
                val psiFiles = FilenameIndex.getFilesByName(project, candidateName, scope)
                if (psiFiles.isNotEmpty()) {
                    val expectedSuffix = dottedParts.joinToString(File.separator) + ".py"
                    var matched = false
                    // try exact suffix match first
                    for (pf in psiFiles) {
                        val vf = pf.virtualFile ?: continue
                        val path = vf.path.replace('\\', '/')
                        if (path.endsWith(expectedSuffix) || path.endsWith("/$candidateName")) {
                            val pyfile = pf as? PyFile ?: PsiManager.getInstance(project).findFile(vf) as? PyFile
                            if (pyfile != null) {
                                val symbolName = ref.name ?: mapped.substringAfterLast('.')
                                val funcs = PsiTreeUtil.findChildrenOfType(pyfile, PyFunction::class.java)
                                val foundFn = funcs.firstOrNull { it.name == symbolName }
                                if (foundFn != null) { functions.add(foundFn); matched = true; break }
                                val classes = PsiTreeUtil.findChildrenOfType(pyfile, PyClass::class.java)
                                val foundCls = classes.firstOrNull { it.name == symbolName }
                                if (foundCls != null) { constructors.add(foundCls); matched = true; break }
                                val targets = PsiTreeUtil.findChildrenOfType(pyfile, PyTargetExpression::class.java)
                                val foundT = targets.firstOrNull { it.name == symbolName }
                                if (foundT != null) { variables.add(foundT); matched = true; break }
                            }
                        }
                    }
                    if (matched) continue

                    // loose scan
                    for (pf in psiFiles) {
                        val pyfile = pf as? PyFile ?: PsiManager.getInstance(project).findFile(pf.virtualFile) as? PyFile
                        if (pyfile == null) continue
                        val symbolName = ref.name ?: mapped.substringAfterLast('.')
                        val funcs = PsiTreeUtil.findChildrenOfType(pyfile, PyFunction::class.java)
                        val foundFn = funcs.firstOrNull { it.name == symbolName }
                        if (foundFn != null) { functions.add(foundFn); matched = true; break }
                        val classes = PsiTreeUtil.findChildrenOfType(pyfile, PyClass::class.java)
                        val foundCls = classes.firstOrNull { it.name == symbolName }
                        if (foundCls != null) { constructors.add(foundCls); matched = true; break }
                        val targets = PsiTreeUtil.findChildrenOfType(pyfile, PyTargetExpression::class.java)
                        val foundT = targets.firstOrNull { it.name == symbolName }
                        if (foundT != null) { variables.add(foundT); matched = true; break }
                    }
                    if (matched) continue
                }
            }
        }

        // otherwise unresolved -> ignore
    }

    return DependencyData(
        variables = variables,
        functions = functions,
        constructors = constructors,
        importAliases = aliasToModule.toMap(),
        importAliasResolved = aliasToResolved.toMap(),
        allowedGlobalAssignments = allowedAssigns.toSet()
    )
}