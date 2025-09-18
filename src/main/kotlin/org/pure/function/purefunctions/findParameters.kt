package org.pure.function.purefunctions

import com.intellij.psi.util.PsiTreeUtil
import com.jetbrains.python.psi.PyAnnotation
import com.jetbrains.python.psi.PyExpression
import com.jetbrains.python.psi.PyFunction
import com.jetbrains.python.psi.types.PyType
import com.jetbrains.python.psi.types.TypeEvalContext

data class ParameterData(
    val name: String,
    val type: PyType? = null,
    val defaultValue: PyExpression? = null
)

class InvalidPythonParameterException(message: String) : Exception(message)

fun findParameters(fn: PyFunction): List<ParameterData> {
    val project = fn.project
    val file = fn.containingFile
    val context = TypeEvalContext.codeAnalysis(project, file)

    return fn.parameterList.parameters.mapIndexed { index, parameter ->
        val name = parameter.name
        if (name === null) {
            throw InvalidPythonParameterException("Parameter at position $index does not have a name")
        }
        val type = PsiTreeUtil.getChildOfType(parameter, PyAnnotation::class.java)?.let { annotation ->
            annotation.value?.let { value ->
                context.getType(value)
            }
        }
        val defaultValue = parameter.defaultValue

        ParameterData(
            name = name,
            type = type,
            defaultValue = defaultValue
        )
    }
}