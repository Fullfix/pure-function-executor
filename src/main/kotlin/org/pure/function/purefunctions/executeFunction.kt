package org.pure.function.purefunctions

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.OSProcessHandler
import com.intellij.execution.process.ProcessAdapter
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.openapi.util.Key
import kotlinx.io.IOException
import java.nio.file.Files


data class FunctionExecutionRequest(
    val pythonHomePath: String,
    val name: String,
    val programText: String,
    val parameters: List<String>,
    val className: String?,
    val parameterInitializationCodeText: String,
)

data class FunctionExecutionResult(
    val resultText: String? = null,
    val exitCode: Int? = null,
    val errorMessage: String? = null
)


fun executeFunction(request: FunctionExecutionRequest): FunctionExecutionResult {
    val tmpFilePath = Files.createTempFile("pure_function_execution", ".py")
    try {
        val functionCallTextParameters = request.parameters.joinToString(
            separator = ",\n",
            transform = { "$it = param_$it" }
        )

        val tmpFileContent = buildString {
            append(request.programText)
            append("\n")
            append(request.parameterInitializationCodeText)
            append("\n")
            append("if __name__ == '__main__':")
            append("\n    ")
            if (request.className === null) {
                append("result = ${request.name}(${functionCallTextParameters})")
            } else {
                append("result = ${request.className}.${request.name}(${functionCallTextParameters})")
            }
            append("\n    ")
            append("print(repr(result))")
        }
        Files.write(tmpFilePath, tmpFileContent.toByteArray())

        val command = GeneralCommandLine(request.pythonHomePath, tmpFilePath.toAbsolutePath().toString())
            .withWorkDirectory(tmpFilePath.parent.toString())

        val handler = OSProcessHandler(command)
        val outputBuilder = StringBuilder()
        val errorBuilder = StringBuilder()
        handler.addProcessListener(object : ProcessAdapter() {
            override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
                when (outputType) {
                    ProcessOutputTypes.STDOUT -> outputBuilder.append(event.text)
                    ProcessOutputTypes.STDERR -> errorBuilder.append(event.text)
                }
            }
        })

        handler.startNotify()
        handler.waitFor()

        val exitCode = handler.exitCode

        if (exitCode != 0) {
            return FunctionExecutionResult(
                resultText = null,
                exitCode = exitCode,
                errorMessage = errorBuilder.toString()
            )
        }

        val resultText = outputBuilder.toString()
        return FunctionExecutionResult(
            resultText = resultText,
            exitCode = 0,
            errorMessage = errorBuilder.toString()
        )
    } finally {
        try {
            Files.deleteIfExists(tmpFilePath)
        } catch (e: IOException) {

        }
    }
}