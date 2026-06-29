package flowdoc.plugin.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.project.ProjectManager
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBPasswordField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.Row
import com.intellij.ui.dsl.builder.panel
import flowdoc.llm.LlmConfig
import flowdoc.llm.LlmProvider
import flowdoc.llm.claude.ClaudeLlmProvider
import flowdoc.llm.openai.OpenAiLlmProvider
import flowdoc.plugin.services.FlowProjectService
import java.awt.Color
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JSpinner
import javax.swing.SpinnerNumberModel
import javax.swing.SwingUtilities

/**
 * Settings → Tools → FlowDoc 配置页。
 *
 * 两组配置：
 * 1. **LLM 配置**：提供者选择（OpenAI / Claude）、API Key（存入 PasswordSafe）、模型、Base URL（仅 OpenAI）
 * 2. **规约检查**：RULE-01 ～ RULE-07 阈值
 *
 * 安全设计：API Key 通过 [LlmCredentialService] 存入操作系统密钥管理器，
 * **不写入** flowdoc.xml，不随 IDE 设置同步到云端。
 */
class FlowDocSettingsConfigurable : Configurable {

    // LLM 组件
    private var providerCombo: JComboBox<LlmProviderType>? = null
    private var apiKeyField:   JBPasswordField?            = null
    private var testBtn:       JButton?                    = null
    private var baseUrlCombo:  JComboBox<String>?          = null   // 仅 OpenAI 可见
    private var modelCombo:    JComboBox<String>?          = null

    // 规约检查组件
    private var maxStepsSpinner:       JSpinner?   = null
    private var maxSummaryLenSpinner:  JSpinner?   = null
    private var minCoverageSpinner:    JSpinner?   = null
    private var publicOnlyCheckBox:    JBCheckBox? = null

    // 测试连接结果内联标签
    private var testStatusLabel: JLabel? = null

    // Base URL 行引用（用于按提供者切换可见性）
    private var baseUrlRow: Row? = null

    // 编辑会话中待保存的 API Key（切换提供者时暂存）
    private val pendingApiKeys = mutableMapOf<LlmProviderType, String>()
    private var lastProvider: LlmProviderType = LlmProviderType.OPENAI

    override fun getDisplayName(): String = "FlowDoc"

    override fun createComponent(): JComponent {
        val s = FlowDocSettings.getInstance()

        providerCombo = JComboBox(LlmProviderType.entries.toTypedArray()).apply {
            selectedItem  = s.llmProviderType
            renderer = javax.swing.DefaultListCellRenderer().also { r ->
                setRenderer { list, value, index, isSelected, cellHasFocus ->
                    r.getListCellRendererComponent(list, value?.displayName, index, isSelected, cellHasFocus)
                }
            }
        }
        lastProvider = s.llmProviderType

        apiKeyField = JBPasswordField().apply {
            text = LlmCredentialService.getApiKey(s.llmProviderType.providerId) ?: ""
        }
        testBtn = JButton("测试连接")
        testStatusLabel = JLabel("").apply { isVisible = false }

        baseUrlCombo = JComboBox<String>().apply {
            isEditable = true
            addItem("")
            addItem("https://api.openai.com")
            addItem("https://api.deepseek.com")
            addItem("https://dashscope.aliyuncs.com/compatible-mode/v1")
            selectedItem = s.baseUrl
        }

        modelCombo = JComboBox<String>().apply {
            isEditable = true
            s.llmProviderType.defaultModels.forEach { addItem(it) }
            selectedItem = s.modelId.ifBlank { s.llmProviderType.defaultModelId }
        }

        maxStepsSpinner      = JSpinner(SpinnerNumberModel(s.maxSteps, 1, 100, 1))
        maxSummaryLenSpinner = JSpinner(SpinnerNumberModel(s.maxSummaryLength, 10, 2000, 10))
        minCoverageSpinner   = JSpinner(SpinnerNumberModel(s.minCoveragePercent, 0, 100, 5))
        publicOnlyCheckBox   = JBCheckBox("仅检查 public 方法（RULE-01）", s.requireSummaryForPublicOnly)

        val root = panel {
            group("LLM 配置") {
                row("提供者:") {
                    cell(providerCombo!!).resizableColumn()
                }
                row("API Key:") {
                    cell(apiKeyField!!).align(AlignX.FILL).resizableColumn()
                }
                row {
                    cell(testBtn!!)
                    cell(testStatusLabel!!)
                }
                row {
                    comment(
                        "API Key 存入操作系统密钥管理器（PasswordSafe），不写入 flowdoc.xml，" +
                        "不随 IDE 设置同步到云端"
                    )
                }
                baseUrlRow = row("Base URL:") {
                    cell(baseUrlCombo!!).align(AlignX.FILL).resizableColumn()
                    comment("可选：代理或私有部署地址；留空时使用所选提供者的官方默认地址")
                }
                row("模型:") {
                    cell(modelCombo!!).align(AlignX.FILL).resizableColumn()
                }
            }

            group("规约检查配置") {
                row {
                    cell(publicOnlyCheckBox!!)
                    comment("仅要求 public 方法必须有 @flow.summary；关闭后所有方法均检查")
                }
                row("最大步骤数 (RULE-02):") {
                    cell(maxStepsSpinner!!)
                    comment("单个流程允许的最大 @flow.step 数，超出触发 WARNING，默认 10")
                }
                row("Summary 最大长度 (RULE-03):") {
                    cell(maxSummaryLenSpinner!!)
                    comment("@flow.summary 最大字符数，超出触发 WARNING，默认 200")
                }
                row("注解覆盖率要求 % (RULE-07):") {
                    cell(minCoverageSpinner!!)
                    comment("最低 @flow 注解覆盖率（0 = 不检查），低于阈值触发 WARNING")
                }
            }
        }

        // 提供者切换：暂存旧 Key，加载新 Key，刷新模型列表
        providerCombo!!.addActionListener { onProviderChanged() }

        // 测试连接
        testBtn!!.addActionListener { onTestConnection() }

        // 初始化 Base URL 行可见性（Claude 没有可配置地址，隐藏；其余提供者显示）
        baseUrlRow?.visible(s.llmProviderType != LlmProviderType.CLAUDE)

        return root
    }

    // ── 提供者切换 ─────────────────────────────────────────────────────────────

    private fun onProviderChanged() {
        val newProvider = providerCombo?.selectedItem as? LlmProviderType ?: return
        if (newProvider == lastProvider) return

        // 暂存旧提供者的 API Key
        pendingApiKeys[lastProvider] = String(apiKeyField!!.password)

        // 加载新提供者的 API Key（优先取本次会话已输入的值）
        apiKeyField!!.text = pendingApiKeys[newProvider]
            ?: LlmCredentialService.getApiKey(newProvider.providerId)
            ?: ""

        // 刷新模型列表
        refreshModelCombo(newProvider)

        // Base URL：Claude 隐藏；切换到有默认地址的提供者时，自动预填（若当前为空）
        baseUrlRow?.visible(newProvider != LlmProviderType.CLAUDE)
        val currentUrl = (baseUrlCombo?.selectedItem as? String) ?: ""
        if (currentUrl.isBlank()) {
            newProvider.defaultBaseUrl?.let { baseUrlCombo?.selectedItem = it }
        }

        lastProvider = newProvider
    }

    private fun refreshModelCombo(provider: LlmProviderType) {
        val current = modelCombo?.selectedItem as? String
        modelCombo?.removeAllItems()
        provider.defaultModels.forEach { modelCombo?.addItem(it) }
        val keep = current?.takeIf { provider.defaultModels.contains(it) }
            ?: provider.defaultModelId
        modelCombo?.selectedItem = keep
    }

    // ── 测试连接 ───────────────────────────────────────────────────────────────

    private fun onTestConnection() {
        val provider    = providerCombo?.selectedItem as? LlmProviderType ?: return
        val apiKey      = String(apiKeyField?.password ?: return)
        val btn         = testBtn ?: return
        val statusLabel = testStatusLabel ?: return

        if (apiKey.isBlank()) {
            showTestStatus(statusLabel, "请先填写 API Key", success = null)
            return
        }

        val baseUrl = (baseUrlCombo?.selectedItem as? String)?.trim()?.ifBlank { null }
        val modelId = (modelCombo?.selectedItem as? String) ?: provider.defaultModelId

        btn.isEnabled = false
        btn.text = "测试中..."
        showTestStatus(statusLabel, "正在连接...", success = null)

        // 在后台线程执行网络调用（healthCheck 是阻塞调用）
        ApplicationManager.getApplication().executeOnPooledThread {
            val result = runCatching {
                val config = LlmConfig(
                    apiKey  = apiKey,
                    baseUrl = baseUrl ?: provider.defaultBaseUrl,
                    modelId = modelId
                )
                val llm: LlmProvider = when (provider) {
                    LlmProviderType.OPENAI   -> OpenAiLlmProvider(config)
                    LlmProviderType.CLAUDE   -> ClaudeLlmProvider(config)
                    LlmProviderType.DEEPSEEK -> OpenAiLlmProvider(config)
                    LlmProviderType.QWEN     -> OpenAiLlmProvider(config)
                }
                llm.healthCheck()
            }

            // 用 SwingUtilities.invokeLater 直接在 EDT 上更新 UI，
            // 不受 IntelliJ 模态状态影响，可在 Settings 弹窗打开时立即执行
            SwingUtilities.invokeLater {
                btn.isEnabled = true
                btn.text = "测试连接"
                val inner = result.getOrNull()
                if (inner != null && inner.isSuccess) {
                    showTestStatus(statusLabel, "✓ 连接成功，${provider.displayName} 服务可正常访问", success = true)
                } else {
                    val errMsg = result.exceptionOrNull()?.message
                        ?: inner?.exceptionOrNull()?.message
                        ?: "未知错误"
                    showTestStatus(statusLabel, "✗ 连接失败：$errMsg", success = false)
                }
            }
        }
    }

    private fun showTestStatus(label: JLabel, text: String, success: Boolean?) {
        label.text = text
        label.foreground = when (success) {
            true  -> Color(0, 150, 0)   // 绿色
            false -> Color(200, 0, 0)   // 红色
            null  -> Color(120, 120, 120) // 灰色（进行中或提示）
        }
        label.isVisible = true
    }

    // ── Configurable 接口 ──────────────────────────────────────────────────────

    override fun isModified(): Boolean {
        val s = FlowDocSettings.getInstance()
        val selectedProvider = providerCombo?.selectedItem as? LlmProviderType ?: return false

        if (selectedProvider != s.llmProviderType) return true
        if ((baseUrlCombo?.selectedItem as? String ?: "") != s.baseUrl) return true
        val selectedModel = modelCombo?.selectedItem as? String ?: ""
        if (selectedModel != s.modelId) return true

        // API Key 是否与 PasswordSafe 中保存的不同
        val currentKey = String(apiKeyField!!.password)
        val savedKey   = LlmCredentialService.getApiKey(selectedProvider.providerId) ?: ""
        if (currentKey != savedKey) return true

        if ((maxStepsSpinner!!.value as Int)      != s.maxSteps)              return true
        if ((maxSummaryLenSpinner!!.value as Int) != s.maxSummaryLength)      return true
        if ((minCoverageSpinner!!.value as Int)   != s.minCoveragePercent)    return true
        if (publicOnlyCheckBox!!.isSelected       != s.requireSummaryForPublicOnly) return true

        return false
    }

    override fun apply() {
        val s = FlowDocSettings.getInstance()
        val selectedProvider = providerCombo!!.selectedItem as LlmProviderType

        // 将当前 UI 的 Key 存入 pending（含切换后未保存的提供者）
        pendingApiKeys[selectedProvider] = String(apiKeyField!!.password)

        // 持久化所有 pending API Key 到 PasswordSafe
        pendingApiKeys.forEach { (provider, key) ->
            LlmCredentialService.setApiKey(provider.providerId, key)
        }
        pendingApiKeys.clear()

        // 持久化非敏感配置到 flowdoc.xml
        s.llmProviderType          = selectedProvider
        s.baseUrl                  = (baseUrlCombo!!.selectedItem as? String ?: "").trim()
        s.modelId                  = (modelCombo!!.selectedItem as? String
                                         ?: selectedProvider.defaultModelId).trim()
        s.maxSteps                 = maxStepsSpinner!!.value as Int
        s.maxSummaryLength         = maxSummaryLenSpinner!!.value as Int
        s.minCoveragePercent       = minCoverageSpinner!!.value as Int
        s.requireSummaryForPublicOnly = publicOnlyCheckBox!!.isSelected

        // 通知所有已打开项目重建 LLM 服务
        ProjectManager.getInstance().openProjects.forEach { project ->
            FlowProjectService.getInstance(project).rebuildService()
        }
    }

    override fun reset() {
        val s = FlowDocSettings.getInstance()
        pendingApiKeys.clear()

        providerCombo!!.selectedItem = s.llmProviderType
        lastProvider                 = s.llmProviderType

        apiKeyField!!.text = LlmCredentialService.getApiKey(s.llmProviderType.providerId) ?: ""
        baseUrlCombo!!.selectedItem = s.baseUrl
        refreshModelCombo(s.llmProviderType)
        modelCombo!!.selectedItem = s.modelId.ifBlank { s.llmProviderType.defaultModelId }

        maxStepsSpinner!!.value         = s.maxSteps
        maxSummaryLenSpinner!!.value    = s.maxSummaryLength
        minCoverageSpinner!!.value      = s.minCoveragePercent
        publicOnlyCheckBox!!.isSelected = s.requireSummaryForPublicOnly
    }

    override fun disposeUIResources() {
        providerCombo        = null
        apiKeyField          = null
        testBtn              = null
        testStatusLabel      = null
        baseUrlCombo         = null
        baseUrlRow           = null
        modelCombo           = null
        maxStepsSpinner      = null
        maxSummaryLenSpinner = null
        minCoverageSpinner   = null
        publicOnlyCheckBox   = null
        pendingApiKeys.clear()
    }
}
