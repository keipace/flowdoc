package flowdoc.plugin.actions

import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.psi.PsiMethod
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import flowdoc.app.AnnotationPatch
import flowdoc.app.FlowService
import flowdoc.core.model.DriftReport
import flowdoc.core.model.DriftSeverity
import flowdoc.core.model.FlowAnnotation
import flowdoc.core.model.FlowProject
import flowdoc.plugin.services.FlowProjectService
import flowdoc.plugin.settings.FlowDocSettings
import flowdoc.plugin.util.FlowDocLogger
import flowdoc.plugin.writeback.FlowWriteBackService
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Font
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel

private val log = FlowDocLogger.getLogger("idea/FlowDriftAction")

/**
 * 右键菜单动作：调用 LLM 检测当前方法注解与代码是否存在漂移。
 * 仅对有 @flow 注解的方法可见。
 */
class FlowDriftAction : AnAction("检测注解漂移") {

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = resolveFlowId(e) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val flowId  = resolveFlowId(e) ?: return
        val method  = resolveMethod(e) ?: return

        val settings = FlowDocSettings.getInstance()
        if (!settings.isConfigured) {
            Messages.showWarningDialog(project,
                "请先在 Settings → Tools → FlowDoc 中配置 LLM API Key", "FlowDoc")
            return
        }

        val projectService = FlowProjectService.getInstance(project)
        val flowProject = projectService.flowProject ?: run {
            Messages.showWarningDialog(project, "索引尚未就绪，请稍后重试", "FlowDoc"); return
        }

        val methodName = method.name
        log.info("actionPerformed: drift check for flowId=$flowId")

        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "FlowDoc: 漂移检测 — $methodName", true) {
            private var report: DriftReport? = null
            private var errorMsg: String?    = null

            override fun run(indicator: ProgressIndicator) {
                indicator.text = "正在调用 LLM 分析 $methodName ..."
                indicator.isIndeterminate = true
                runCatching {
                    val llmService = buildLlmService(settings)
                    report = llmService.detectDrift(flowId, flowProject)
                }.onFailure { ex ->
                    log.error("drift failed for $flowId", ex)
                    errorMsg = ex.message ?: ex.javaClass.simpleName
                }
            }

            override fun onSuccess() {
                val err = errorMsg
                if (err != null) {
                    Messages.showErrorDialog(project, "漂移检测失败：$err", "FlowDoc"); return
                }
                val r = report ?: return
                DriftReportDialog(project, r) {
                    applyLlmSuggestion(project, flowId, r.llmSuggestedAnnotation, flowProject, projectService.service)
                }.show()
            }
        })
    }

    /** 仅当光标处是有 @flow 注解的 Java 方法时返回 flowId */
    private fun resolveFlowId(e: AnActionEvent): String? {
        val project = e.project ?: return null
        val psiFile = e.getData(CommonDataKeys.PSI_FILE) ?: return null
        val editor  = e.getData(CommonDataKeys.EDITOR) ?: return null
        val element = psiFile.findElementAt(editor.caretModel.offset) ?: return null
        val method  = PsiTreeUtil.getParentOfType(element, PsiMethod::class.java) ?: return null

        val vFile    = psiFile.virtualFile ?: return null
        val nioPath  = try { vFile.toNioPath() } catch (_: UnsupportedOperationException) { return null }
        val document = FileDocumentManager.getInstance().getDocument(vFile) ?: return null
        val nameId   = method.nameIdentifier ?: return null
        val line     = document.getLineNumber(nameId.textRange.startOffset) + 1

        val flowProject = FlowProjectService.getInstance(project).flowProject ?: return null
        return FlowProjectService.getInstance(project).service
            .searchByLocation(nioPath, line, flowProject)?.flowId
    }

    private fun resolveMethod(e: AnActionEvent): PsiMethod? {
        val psiFile = e.getData(CommonDataKeys.PSI_FILE) ?: return null
        val editor  = e.getData(CommonDataKeys.EDITOR) ?: return null
        val element = psiFile.findElementAt(editor.caretModel.offset) ?: return null
        return PsiTreeUtil.getParentOfType(element, PsiMethod::class.java)
    }

    private fun applyLlmSuggestion(
        project: Project, flowId: String, suggested: FlowAnnotation,
        flowProject: FlowProject, service: FlowService
    ) {
        runCatching {
            val patch = AnnotationPatch(
                summary = suggested.summary,
                actors  = suggested.actors,
                steps   = suggested.steps,
                // @flow.call 是开发者手动声明的调用依赖，LLM 可能无法感知，保持原值
                errors  = suggested.errors,
                notes   = suggested.notes
            )
            val result = service.updateAnnotation(flowId, patch, flowProject)
            FlowWriteBackService.applyEditOps(project, result.editOps)
            log.info("applyLlmSuggestion: applied ${result.editOps.size} EditOp(s) for flowId=$flowId")
        }.onFailure { e ->
            log.error("applyLlmSuggestion failed for $flowId", e)
            Messages.showErrorDialog(project, "应用建议失败：${e.message}", "FlowDoc")
        }
    }
}

// ── 漂移报告对话框 ────────────────────────────────────────────────────────────

private class DriftReportDialog(
    project: Project,
    private val report: DriftReport,
    private val onApply: () -> Unit
) : DialogWrapper(project) {

    init {
        title = "FlowDoc — 漂移检测报告"
        setOKButtonText("应用 LLM 建议")
        setCancelButtonText("关闭")
        init()
        // 无漂移时禁用"应用"按钮
        setOKActionEnabled(report.driftScore >= 0.2)
    }

    override fun createCenterPanel(): JComponent {
        val textArea = JBTextArea(formatReport(report)).apply {
            isEditable = false
            font       = Font(Font.MONOSPACED, Font.PLAIN, 12)
            rows       = 22
            columns    = 64
        }
        val scroll = JBScrollPane(textArea).also { it.preferredSize = Dimension(640, 440) }

        return JPanel(BorderLayout(0, 8)).apply {
            add(buildScoreLabel(), BorderLayout.NORTH)
            add(scroll,           BorderLayout.CENTER)
        }
    }

    override fun doOKAction() { super.doOKAction(); onApply() }

    private fun buildScoreLabel(): JLabel {
        val score = report.driftScore
        val (icon, desc) = when {
            score < 0.2 -> "✅" to "无漂移，注解与代码高度一致"
            score < 0.5 -> "⚠" to "轻微漂移，建议人工复核"
            else        -> "❌" to "严重漂移，注解与代码严重不一致"
        }
        return JLabel("  $icon  flowId: ${report.flowId}   漂移分数: ${"%.2f".format(score)}  —  $desc  ")
    }

    private fun formatReport(r: DriftReport): String = buildString {
        appendLine("=== 字段差异 ===")
        appendLine()
        if (r.driftDetails.isEmpty()) {
            appendLine("  未发现显著差异")
        } else {
            r.driftDetails.forEach { d ->
                val tag = when (d.severity) {
                    DriftSeverity.HIGH   -> "[严重]"
                    DriftSeverity.MEDIUM -> "[中等]"
                    DriftSeverity.LOW    -> "[轻微]"
                }
                appendLine("  ${d.field.padEnd(10)} $tag")
                appendLine("    现有：${d.existing.take(100)}")
                appendLine("    建议：${d.suggested.take(100)}")
                appendLine()
            }
        }
        appendLine()
        appendLine("=== LLM 建议的完整注解 ===")
        appendLine()
        val ann = r.llmSuggestedAnnotation
        appendLine("  @flow.id      ${ann.flowId}")
        appendLine("  @flow.summary ${ann.summary}")
        if (ann.actors.isNotEmpty())
            appendLine("  @flow.actor   ${ann.actors.joinToString(", ")}")
        ann.steps.sortedBy { it.order }.forEach { s ->
            appendLine("  @flow.step    ${s.order} ${s.description}")
        }
        ann.errors.forEach { err ->
            appendLine("  @flow.error   ${err.exceptionType} -> ${err.handling}")
        }
        ann.notes.forEach { note ->
            appendLine("  @flow.note    $note")
        }
    }
}
