package org.pure.function.purefunctions

import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.LangDataKeys
import com.intellij.openapi.wm.ToolWindowAnchor
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.jetbrains.python.PyNames
import com.jetbrains.python.psi.PyFunction
import com.jetbrains.python.sdk.PythonSdkUtil


class OpenExecutionWindowAction : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val function = e.getData(LangDataKeys.PSI_ELEMENT) as? PyFunction
        e.presentation.isEnabledAndVisible = function !== null
    }

    private fun makeNotification(message: String, type: NotificationType = NotificationType.WARNING) {
        NotificationGroupManager.getInstance()
            .getNotificationGroup("PureFunctions.Notifications")
            .createNotification(message, type)
            .notify(null)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val function = e.getData(LangDataKeys.PSI_ELEMENT) as? PyFunction ?: return
        val parameters = try {
            findParameters(function)
        } catch (exception: InvalidPythonParameterException) {
            makeNotification("Failed to find function parameters: $exception", NotificationType.ERROR)
            null
        } ?: return
        val purityResult = isPure(function)
        if (purityResult.isPure.not()) {
            val message = buildString {
                append("Function is not pure.")
                if (purityResult.impurityReasons.isNotEmpty()) {
                    append("\nReasons:")
                    purityResult.impurityReasons.forEach { reason ->
                        append("\n - ").append(reason)
                    }
                }
            }
            makeNotification(message, NotificationType.WARNING)
        }
        val pythonHomePath = PythonSdkUtil.findPythonSdk(function.containingFile)?.homePath
        if (pythonHomePath === null) {
            makeNotification("Failed to find python home path", NotificationType.ERROR)
            return
        }

        val name = function.name ?: return
        val text = buildRuntimeSourceBundle(purityResult, function)

        val data = FunctionToolWindowData(
            name = name,
            text = text,
            parameters = parameters,
            className = function.containingClass?.name,
            pythonHomePath = pythonHomePath
        )
        val toolWindowManager = ToolWindowManager.getInstance(project)
        val toolWindow = toolWindowManager.getToolWindow("Function Execution Window")?.apply {
            contentManager.removeAllContents(true)
            FunctionToolWindowFactory(data).createToolWindowContent(project, this)
        } ?: toolWindowManager.registerToolWindow("Function Execution Window") {
            anchor = ToolWindowAnchor.RIGHT
            canCloseContent = true
            hideOnEmptyContent = false
            contentFactory = FunctionToolWindowFactory(data)
        }
        toolWindow.show()
    }
}