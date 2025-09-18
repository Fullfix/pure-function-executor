package org.pure.function.purefunctions

import com.jetbrains.python.ast.PyAstElement
import com.jetbrains.python.psi.PyFunction
import com.jetbrains.python.psi.impl.PyBuiltinCache



fun buildRuntimeSourceBundle(purityResult: PurityResult, rootFn: PyFunction): String {
    val resultBuilder = StringBuilder()
    val bodyBuilder = StringBuilder()

    // --- 0) Prepare combined code body (classes + functions + root fn if missing) ---
    val seenKeys = mutableSetOf<String>()

    fun keyFor(eName: String?, filePath: String?): String {
        return "${eName ?: "<anon>"}@${filePath ?: "<nofile>"}"
    }

    fun appendElementToBody(entity: PyAstElement) {
        val key = keyFor(entity.name, entity.containingFile?.virtualFile?.path)
        if (seenKeys.add(key)) {
            entity.text?.let {
                bodyBuilder.append(it).append("\n\n")
            }
        }
    }

    for (cls in purityResult.projectClasses) {
        val builtinCache = PyBuiltinCache.getInstance(cls)
        val isBuiltin = builtinCache.isBuiltin(cls)
        if (!isBuiltin) {
            appendElementToBody(cls)
        }
    }
    for (fn in purityResult.projectFunctions) {
        appendElementToBody(fn)
    }
    appendElementToBody(rootFn)

    val combinedBody = bodyBuilder.toString()

    // --- 1) Normalise externalFilePaths into safe sys.path directories ---
    val sysPathDirs = linkedSetOf<String>()

    fun addSitePackagesRootIfPresent(path: String) {
        val norm = path.replace('\\', '/')
        val lower = norm.lowercase()
        val siteIdx = when {
            "site-packages" in lower -> lower.indexOf("site-packages")
            "dist-packages" in lower -> lower.indexOf("dist-packages")
            else -> -1
        }
        if (siteIdx >= 0) {
            val root = norm.substring(0, siteIdx + if (lower.contains("site-packages")) "site-packages".length else "dist-packages".length)
            sysPathDirs.add(java.io.File(root).canonicalPath)
        } else {
            val f = java.io.File(path)
            val parent = when {
                f.exists() && f.isDirectory -> f.canonicalPath
                f.exists() && f.isFile -> f.parentFile?.canonicalPath
                path.endsWith(".py", ignoreCase = true) || path.endsWith(".pyi", ignoreCase = true) -> java.io.File(path).parent
                else -> java.io.File(path).canonicalPath
            }
            if (parent != null && parent.isNotBlank()) {
                sysPathDirs.add(java.io.File(parent).canonicalPath)
            }
        }
    }

    for (p in purityResult.externalFilePaths) {
        if (!p.isBlank()) {
            val lower = p.replace('\\', '/').lowercase()
            if (!("typeshed" in lower || "/stubs/" in lower)) {
                addSitePackagesRootIfPresent(p)
            }
        }
    }

    val rootDir = rootFn.containingFile?.virtualFile?.parent?.path
    if (!rootDir.isNullOrBlank()) {
        sysPathDirs.add(java.io.File(rootDir).canonicalPath)
    }

    if (sysPathDirs.isNotEmpty()) {
        resultBuilder.append("import sys, os\n")
        for (dir in sysPathDirs) {
            val safe = dir.replace("\\", "\\\\").replace("'", "\\'")
            resultBuilder.append("if os.path.isdir('").append(safe).append("') and '").append(safe).append("' not in sys.path:\n")
            resultBuilder.append("    sys.path.insert(0, '").append(safe).append("')\n")
        }
        resultBuilder.append("\n")
    } else {
        resultBuilder.append("import sys, os\n\n")
    }

    // --- 2) Emit import aliases safely (no raising) ---
    val importAliases = purityResult.importAliases

    fun aliasIsUsed(alias: String, code: String): Boolean {
        val pattern = Regex("\\b" + Regex.escape(alias) + "(\\b|\\.)")
        return pattern.containsMatchIn(code)
    }

    val importedTop = mutableSetOf<String>()

    for ((alias, dotted) in importAliases) {
        if (aliasIsUsed(alias, combinedBody)) {
            if (dotted.contains('.')) {
                // IMPORTANT FIX: parent = everything before last dot, name = last component
                val parent = dotted.substringBeforeLast('.')
                val name = dotted.substringAfterLast('.')

                // try from parent import name as alias, fallback to import parent and getattr
                val tmpMod = "__mod_${alias.replace(Regex("[^A-Za-z0-9_]"), "_")}"
                resultBuilder.append("try:\n")
                resultBuilder.append("    from ").append(parent).append(" import ").append(name)
                if (alias !== name) {
                    resultBuilder.append(" as ").append(alias)
                }
                resultBuilder.append("\n")
                resultBuilder.append("except Exception:\n")
                resultBuilder.append("    try:\n")
                resultBuilder.append("        import ").append(parent).append(" as ").append(tmpMod).append("\n")
                resultBuilder.append("        try:\n")
                resultBuilder.append("            ").append(alias).append(" = getattr(").append(tmpMod).append(", '").append(name).append("')\n")
                resultBuilder.append("        except Exception:\n")
                resultBuilder.append("            pass\n")
                resultBuilder.append("    except Exception:\n")
                resultBuilder.append("        pass\n\n")

                // record top-level parent (e.g. 'numpy' for 'numpy.random')
                val topParent = parent.substringBefore('.')
                importedTop.add(topParent)
            } else {
                val pkg = dotted
                if (alias !== pkg) {
                    resultBuilder.append("try:\n")
                    resultBuilder.append("    import ").append(pkg).append(" as ").append(alias).append("\n")
                    resultBuilder.append("except Exception:\n")
                    resultBuilder.append("    try:\n")
                    resultBuilder.append("        import ").append(pkg).append("\n")
                    resultBuilder.append("        ").append(alias).append(" = ").append(pkg).append("\n")
                    resultBuilder.append("    except Exception:\n")
                    resultBuilder.append("        pass\n\n")
                } else {
                    resultBuilder.append("try:\n")
                    resultBuilder.append("    import ").append(pkg).append("\n")
                    resultBuilder.append("except Exception:\n")
                    resultBuilder.append("    pass\n\n")
                }
                importedTop.add(pkg)
            }
        }
    }

    // --- 3) External guessed modules (only if used in code) ---
    fun moduleIsUsed(module: String, code: String): Boolean {
        val pattern = Regex("\\b" + Regex.escape(module) + "(\\b|\\.)")
        return pattern.containsMatchIn(code)
    }

    for (pkg in purityResult.externalModuleNames.sorted()) {
        if (
            !pkg.isBlank() &&
            !importedTop.any { it === pkg} &&
            moduleIsUsed(pkg, combinedBody)
        ) {
            resultBuilder.append("try:\n")
            resultBuilder.append("    import ").append(pkg).append("\n")
            resultBuilder.append("except Exception:\n")
            resultBuilder.append("    pass\n\n")
            importedTop.add(pkg)
        }
    }

    for (assignment in purityResult.dependencyData.allowedGlobalAssignments) {
        resultBuilder.append(assignment.text)
        resultBuilder.append("\n\n")
    }

    // --- 4) Append combined code body ---
    resultBuilder.append(combinedBody)
    return resultBuilder.toString()
}
