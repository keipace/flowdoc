package flowdoc.plugin.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage

/**
 * LLM 提供者类型，每种提供者包含默认模型列表及标识信息。
 *
 * 敏感字段（API Key）不在此枚举中存储，统一由 [LlmCredentialService]（PasswordSafe）管理。
 */
enum class LlmProviderType(
    val displayName: String,
    /** 对应 [LlmCredentialService] 中的凭据标识，也是 [flowdoc.llm.LlmProvider.providerId] */
    val providerId: String,
    val defaultModelId: String,
    val defaultModels: List<String>,
    /** 该提供者的默认 Base URL；null 表示使用实现层内置地址 */
    val defaultBaseUrl: String? = null
) {
    OPENAI(
        displayName    = "OpenAI",
        providerId     = "openai",
        defaultModelId = "gpt-4o-mini",
        defaultModels  = listOf("gpt-4o", "gpt-4o-mini", "gpt-4-turbo", "gpt-3.5-turbo"),
        defaultBaseUrl = null   // OpenAiLlmProvider 内置 https://api.openai.com
    ),
    CLAUDE(
        displayName    = "Claude (Anthropic)",
        providerId     = "claude",
        defaultModelId = "claude-sonnet-4-6",
        defaultModels  = listOf("claude-opus-4-7", "claude-sonnet-4-6", "claude-haiku-4-5-20251001"),
        defaultBaseUrl = null   // ClaudeLlmProvider 内置 https://api.anthropic.com
    ),
    DEEPSEEK(
        displayName    = "DeepSeek",
        providerId     = "deepseek",
        defaultModelId = "deepseek-chat",
        defaultModels  = listOf("deepseek-chat", "deepseek-reasoner"),
        defaultBaseUrl = "https://api.deepseek.com"
    ),
    QWEN(
        displayName    = "通义千问 (阿里云百炼)",
        providerId     = "qwen",
        defaultModelId = "qwen-plus",
        defaultModels  = listOf("qwen-max", "qwen-plus", "qwen-turbo", "qwen-long"),
        defaultBaseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1"
    )
}

/**
 * 插件全局配置，持久化到 IDEA 配置目录的 flowdoc.xml。
 * Application 级别，跨项目共享。
 *
 * **安全说明**：API Key 不存储在此处，由 [LlmCredentialService] 统一管理。
 * flowdoc.xml 只保存非敏感配置（提供者类型、模型 ID、Base URL、规则阈值）。
 */
@Service(Service.Level.APP)
@State(name = "FlowDocSettings", storages = [Storage("flowdoc.xml")])
class FlowDocSettings : PersistentStateComponent<FlowDocSettings.State> {

    data class State(
        // LLM 配置（非敏感）
        var llmProviderType: String = LlmProviderType.OPENAI.name,
        var baseUrl: String = "",
        var modelId: String = "gpt-4o-mini",
        // 规则配置（对应 RuleConfig）
        var maxSteps: Int                        = 10,
        var maxSummaryLength: Int                = 200,
        var minCoveragePercent: Int              = 0,
        var requireSummaryForPublicOnly: Boolean = true
    )

    private var state = State()

    override fun getState(): State = state

    override fun loadState(state: State) { this.state = state }

    var llmProviderType: LlmProviderType
        get() = runCatching { LlmProviderType.valueOf(state.llmProviderType) }
                    .getOrDefault(LlmProviderType.OPENAI)
        set(v) { state.llmProviderType = v.name }

    var baseUrl: String  get() = state.baseUrl; set(v) { state.baseUrl = v }
    var modelId: String  get() = state.modelId; set(v) { state.modelId = v }

    var maxSteps: Int
        get() = state.maxSteps;  set(v) { state.maxSteps = v }
    var maxSummaryLength: Int
        get() = state.maxSummaryLength; set(v) { state.maxSummaryLength = v }
    var minCoveragePercent: Int
        get() = state.minCoveragePercent; set(v) { state.minCoveragePercent = v }
    var requireSummaryForPublicOnly: Boolean
        get() = state.requireSummaryForPublicOnly; set(v) { state.requireSummaryForPublicOnly = v }

    /** API Key 是否已通过 PasswordSafe 配置 */
    val isConfigured: Boolean
        get() = !LlmCredentialService.getApiKey(llmProviderType.providerId).isNullOrBlank()

    companion object {
        fun getInstance(): FlowDocSettings =
            ApplicationManager.getApplication().getService(FlowDocSettings::class.java)
    }
}
