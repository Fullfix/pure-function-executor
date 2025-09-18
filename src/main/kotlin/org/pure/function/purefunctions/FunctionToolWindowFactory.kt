package org.pure.function.purefunctions

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.content.ContentFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.awt.Component
import java.awt.Font
import javax.swing.*
import java.awt.Color

import java.awt.Dimension


data class FunctionToolWindowData(
    val name: String,
    val text: String,
    val parameters: List<ParameterData>,
    val className: String?,
    val pythonHomePath: String
)

class FunctionToolWindowFactory(
    private val data: FunctionToolWindowData
): ToolWindowFactory {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val northPanel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            alignmentX = Component.LEFT_ALIGNMENT
        }

        val methodSignatureHtml = buildString {
            append("<html>")
            append("<span style='color: #FF8800;'>def</span> ")
            append("<span style='color: #00BFFF;'>${data.name}</span>")
            append("(")
            append(data.parameters.joinToString(", ") { param ->
                param.name
            })
            append("):")
            append("</html>")
        }

        val signatureLabel = JLabel(methodSignatureHtml).apply {
            font = Font("Monospaced", Font.PLAIN, 25)
            alignmentX = Component.LEFT_ALIGNMENT
            border = BorderFactory.createEmptyBorder(0, 15, 0, 0) // left padding
        }

        northPanel.add(signatureLabel)
        northPanel.add(Box.createVerticalStrut(10))

        val terminalArea = JTextArea().apply {
            font = Font("Monospaced", Font.PLAIN, 20)
            lineWrap = true
            wrapStyleWord = true
            background = Color.BLACK
            foreground = Color.GREEN
            caretColor = Color.WHITE
            border = BorderFactory.createEmptyBorder(10, 10, 10, 10)
        }

        terminalArea.text = buildString {
            for (param in data.parameters) {
                append("param_")
                append(param.name)
                append(" = ")
                if (param.defaultValue !== null) {
                    append(param.defaultValue.text)
                }
                append("\n\n")
            }
        }

        val terminalScrollPane = JScrollPane(terminalArea).apply {
//            preferredSize = Dimension(600, 300)  // adjust to your needs
            border = BorderFactory.createTitledBorder("Parameters Input (Terminal Mode)")
        }

        northPanel.add(terminalScrollPane)

        val resultArea = JTextArea().apply {
            font = Font("Monospaced", Font.PLAIN, 16)      // terminal font
            background = Color(30, 30, 30)                // dark terminal background
            foreground = Color(200, 200, 200)             // light text color
            isEditable = false                             // read-only
            lineWrap = true
            wrapStyleWord = true
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(Color.GRAY, 5), // visible border
                BorderFactory.createEmptyBorder(10, 15, 10, 15) // inner padding (top, left, bottom, right)
            )
        }

        val resultScrollPane = JScrollPane(resultArea).apply {
            verticalScrollBarPolicy = JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED
            horizontalScrollBarPolicy = JScrollPane.HORIZONTAL_SCROLLBAR_AS_NEEDED
            alignmentX = Component.LEFT_ALIGNMENT
//            preferredSize = Dimension(500, 200) // adjust as needed
        }

        val executeButton = JButton("▶ Execute").apply {
            toolTipText = "Click to run the function"
            font = Font("Monospaced", Font.BOLD, 20)
            maximumSize = preferredSize
            alignmentX = Component.LEFT_ALIGNMENT
        }

        val timerLabel = JLabel("0.000").apply {
            font = Font("Monospaced", Font.PLAIN, 18)
            foreground = Color.GRAY
        }

        val buttonRow = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.X_AXIS)
            alignmentX = Component.LEFT_ALIGNMENT

            add(executeButton)
            add(Box.createRigidArea(Dimension(10, 0))) // spacing between button and timer
            add(timerLabel)

            // Fix row height
            val fixedHeight = 50
            maximumSize = Dimension(Int.MAX_VALUE, fixedHeight)
            preferredSize = Dimension(Int.MAX_VALUE, fixedHeight)
            minimumSize = Dimension(0, fixedHeight)
        }

        northPanel.add(Box.createVerticalStrut(10))
        northPanel.add(buttonRow)

        executeButton.addActionListener {
            println("Execute function before")
            ApplicationManager.getApplication().executeOnPooledThread {
                val startTimeNanoSeconds = System.nanoTime()
                val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

                val timerJob = scope.launch {
                    while (isActive) {
                        val elapsedMillis = (System.nanoTime() - startTimeNanoSeconds) / 1_000_000
                        val elapsedSeconds = elapsedMillis / 1000.0

                        ApplicationManager.getApplication().invokeLater {
                            timerLabel.text = String.format("%.3f", elapsedSeconds)
                        }

                        delay(100)
                    }
                }

                println("Execute function after")
                val executionResult = executeFunction(
                    request = FunctionExecutionRequest(
                        pythonHomePath = data.pythonHomePath,
                        name = data.name,
                        programText = data.text,
                        parameters = data.parameters.map { entry -> entry.name },
                        className = data.className,
                        parameterInitializationCodeText = terminalArea.text
                    )
                )

                ApplicationManager.getApplication().invokeLater {
                    timerJob.cancel()

                    val totalMillis = (System.nanoTime() - startTimeNanoSeconds) / 1_000_000
                    val totalSeconds = totalMillis / 1000.0
                    timerLabel.text = String.format("%.3f", totalSeconds)

                    var outputText = executionResult.resultText
                    var textColor = Color.WHITE
                    if (executionResult.resultText === null) {
                        outputText = executionResult.errorMessage ?: "Unknown execution error"
                        textColor = Color.RED
                    }
                    outputText = outputText.trim().removePrefix("\"").removeSuffix("\"")
                    resultArea.text = outputText
                    resultArea.foreground = textColor
                    resultArea.caretPosition = resultArea.document.length // scroll to bottom
                }
            }
        }

        northPanel.add(Box.createVerticalStrut(20)) // spacing before result
        northPanel.add(resultScrollPane)

        val content = ContentFactory.getInstance().createContent(northPanel, "", false)
        toolWindow.contentManager.addContent(content)
    }
}