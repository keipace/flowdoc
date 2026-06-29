package flowdoc.plugin.actions

import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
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
import flowdoc.app.FlowService
import flowdoc.app.FlowServiceFactory
import flowdoc.core.model.FlowAnnotation
import flowdoc.core.model.FlowProject
import flowdoc.core.parser.AnnotationParser
import flowdoc.core.parser.AnnotationSerializer
import flowdoc.llm.LlmConfig
import flowdoc.llm.LlmProvider
import flowdoc.llm.claude.ClaudeLlmProvider
import flowdoc.llm.openai.OpenAiLlmProvider
import flowdoc.plugin.services.FlowProjectService
import flowdoc.plugin.settings.FlowDocSettings
import flowdoc.plugin.settings.LlmCredentialService
import flowdoc.plugin.settings.LlmProviderType
import flowdoc.plugin.util.FlowDocLogger
import flowdoc.plugin.writeback.FlowWriteBackService
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Font
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel

private val log = FlowDocLogger.getLogger("idea/FlowDraftAction")

/**
 * 右键菜单动作：使用 LLM 为当前方法生成 @flow 注解初稿。
 * 仅对没有 @flow 注解的方法可见。
 */
class FlowDraftAction : AnAction("AI 起草注解") {

    override fun update(e: AnActionEvent) {
        val visible = resolveMethod(e) != null
        e.presentation.isEnabledAndVisible = visible
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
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

        val unitId     = buildUnitId(method)
        val methodName = method.name
        // 在 EDT 上提前读取文件路径（PSI 访问只能在 EDT 或读锁下）
        val filePath   = method.containingFile?.virtualFile?.path?.let { java.nio.file.Path.of(it) }
        log.info("actionPerformed: draft for unitId=$unitId")

        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "FlowDoc: AI 起草 — $methodName", true) {
            private var draft: FlowAnnotation? = null
            private var errorMsg: String?      = null

            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                runCatching {
                    // 若 unit 不在索引中（文件刚新增或尚未扫描），先同步重新解析该文件
                    indicator.text = "检查索引..."
                    val currentProject = if (filePath != null && flowProject.units[unitId] == null) {
                        indicator.text = "重新解析 ${filePath.fileName}..."
                        projectService.ensureUnitIndexed(unitId, filePath) ?: flowProject
                    } else {
                        flowProject
                    }

                    indicator.text = "正在调用 LLM 分析 $methodName ..."
                    val llmService = buildLlmService(settings)
                    draft = llmService.draftAnnotation(unitId, currentProject)
                }.onFailure { ex ->
                    log.error("draft failed for $unitId", ex)
                    errorMsg = ex.message ?: ex.javaClass.simpleName
                }
            }

            override fun onSuccess() {
                val err = errorMsg
                if (err != null) {
                    Messages.showErrorDialog(project, "AI 起草失败：$err", "FlowDoc"); return
                }
                val result = draft ?: return
                DraftPreviewDialog(project, methodName, result) { editedAnnotation ->
                    applyDraft(project, unitId, editedAnnotation, flowProject, projectService.service)
                }.show()
            }
        })
    }

    /** 仅在光标处是无 @flow 注解的 Java 方法时返回非 null */
    private fun resolveMethod(e: AnActionEvent): PsiMethod? {
        val project = e.project ?: return null
        val editor  = e.getData(CommonDataKeys.EDITOR) ?: return null
        val psiFile = e.getData(CommonDataKeys.PSI_FILE) ?: return null
        val element = psiFile.findElementAt(editor.caretModel.offset) ?: return null
        val method  = PsiTreeUtil.getParentOfType(element, PsiMethod::class.java) ?: return null

        val flowProject = FlowProjectService.getInstance(project).flowProject ?: return null
        val unitId = buildUnitId(method)
        val hasAnnotation = flowProject.units[unitId]?.annotations?.isNotEmpty() == true
        return if (hasAnnotation) null else method
    }

    private fun applyDraft(
        project: Project, unitId: String, draft: FlowAnnotation,
        flowProject: FlowProject, service: FlowService
    ) {
        runCatching {
            // 使用最新索引（起草结束后索引可能已被 ensureUnitIndexed 更新）
            val currentProject = FlowProjectService.getInstance(project).flowProject ?: flowProject
            val editOps = service.writeAnnotation(unitId, draft, currentProject)
            FlowWriteBackService.applyEditOps(project, editOps)
            log.info("applyDraft: wrote ${editOps.size} EditOp(s) for $unitId")
        }.onFailure { e ->
            log.error("applyDraft failed for $unitId", e)
            Messages.showErrorDialog(project, "写回失败：${e.message}", "FlowDoc")
        }
    }
}

// ── 辅助函数 ────────────────────────────────────────────────────────────────

/**
 * 根据 PSI 方法构建 FlowDoc 单元 ID（`qualifiedClassName.methodName`）。
 * 与 [flowdoc.lang.java.JavaAnnotationExtractor] 中的 ID 生成规则保持一致，
 * 确保 Action 查询的 unitId 能在 FlowProject 索引中命中。
 */
internal fun buildUnitId(method: PsiMethod): String {
    val cls = method.containingClass?.qualifiedName ?: ""
    return if (cls.isNotEmpty()) "$cls.${method.name}" else method.name
}

/**
 * 根据当前 [FlowDocSettings] 构建临时 [FlowService] 用于单次 LLM 调用（Draft / Drift）。
 *
 * 与 [flowdoc.plugin.services.FlowProjectService] 不同，本函数每次调用都新建实例，
 * 不缓存，用于 Action 中需要立即使用最新配置（Action 触发时重新读取 Settings）的场景。
 *
 * @throws IllegalStateException 若指定提供者的 API Key 未配置
 */
internal fun buildLlmService(settings: FlowDocSettings): FlowService {
    val apiKey = LlmCredentialService.getApiKey(settings.llmProviderType.providerId)
    if (apiKey.isNullOrBlank()) error("未配置 ${settings.llmProviderType.displayName} API Key，请在 Settings → Tools → FlowDoc 中配置")
    val providerType = settings.llmProviderType
    val config = LlmConfig(
        apiKey  = apiKey,
        baseUrl = settings.baseUrl.ifBlank { providerType.defaultBaseUrl },
        modelId = settings.modelId.ifBlank { providerType.defaultModelId }
    )
    val provider: LlmProvider = when (providerType) {
        LlmProviderType.OPENAI   -> OpenAiLlmProvider(config)
        LlmProviderType.CLAUDE   -> ClaudeLlmProvider(config)
        LlmProviderType.DEEPSEEK -> OpenAiLlmProvider(config)   // DeepSeek 兼容 OpenAI Chat Completions
        LlmProviderType.QWEN     -> OpenAiLlmProvider(config)   // 阿里云百炼 DashScope 兼容模式
    }
    return FlowServiceFactory.createDefault(provider)
}

// ── 预览对话框 ───────────────────────────────────────────────────────────────

/**
 * 显示 AI 起草的注解，允许用户在写回前手动调整内容。
 * 文本区域可编辑；点击"写回源文件"时将编辑后的文本解析回 FlowAnnotation，
 * 解析失败则提示错误并保持对话框打开。
 */
private class DraftPreviewDialog(
    project: Project,
    private val methodName: String,
    private val draft: FlowAnnotation,
    private val onApply: (FlowAnnotation) -> Unit
) : DialogWrapper(project) {

    private lateinit var textArea: JBTextArea

    init {
        title = "FlowDoc — AI 注解起草结果"
        setOKButtonText("写回源文件")
        setCancelButtonText("取消")
        init()
    }

    override fun createCenterPanel(): JComponent {
        // 用 AnnotationSerializer 生成完整预览文本（与实际写回格式一致，无缩进）
        textArea = JBTextArea(AnnotationSerializer.serialize(draft)).apply {
            isEditable = true
            font       = Font(Font.MONOSPACED, Font.PLAIN, 12)
            rows       = 22
            columns    = 70
        }
        val scroll = JBScrollPane(textArea).also { it.preferredSize = Dimension(650, 420) }

        return JPanel(BorderLayout(0, 8)).apply {
            add(JLabel("方法：$methodName（可在下方直接修改内容后写回）"), BorderLayout.NORTH)
            add(scroll, BorderLayout.CENTER)
            add(JLabel("⚠ AI 生成内容仅供参考，请审核后再写回"), BorderLayout.SOUTH)
        }
    }

    override fun doOKAction() {
        val edited = textArea.text.trim()
        val parsed = AnnotationParser.parse(edited)
        if (parsed == null) {
            Messages.showErrorDialog(
                contentPanel,
                "注解格式不正确，必须包含至少一个 @flow.* 标签",
                "FlowDoc"
            )
            return  // 不关闭对话框，让用户继续修改
        }
        super.doOKAction()
        onApply(parsed)
    }
}
