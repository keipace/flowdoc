package flowdoc.llm

import flowdoc.core.model.CodeUnit
import flowdoc.core.model.FlowAnnotation
import flowdoc.core.model.LlmDriftAssessment

/**
 * LLM 服务配置，传递给具体的 [LlmProvider] 实现。
 *
 * @property providerId 提供者 ID，与 [LlmProvider.providerId] 对应（如 "openai"、"anthropic"）
 * @property apiKey API 密钥（云端服务必填，本地模型如 Ollama 可为 null）
 * @property baseUrl API 端点 URL（可选，用于覆盖默认值，支持代理/私有部署）
 * @property modelId 使用的模型 ID（如 "gpt-4o"、"claude-opus-4-7"、"llama3"）
 * @property maxTokens 单次响应最大 token 数（影响注解详细程度上限）
 * @property timeoutMs HTTP 请求超时时间（毫秒），LLM 推理通常需要 30-120s，默认 120s
 */
data class LlmConfig(
    val apiKey: String?,
    val baseUrl: String?,
    val modelId: String,
    val maxTokens: Int = 2048,
    val timeoutMs: Long = 120_000,
    /** 采样温度 [0.0, 2.0]，偏低的值使输出更确定，结构化注解生成建议使用 0.2 */
    val temperature: Double = 0.2
)

/**
 * LLM 提供者 SPI（Service Provider Interface），定义 AI 辅助功能的统一接口。
 *
 * ### 职责：
 * - **起草注解**（`draftAnnotation`）：对没有注解的方法，由 LLM 自动生成初稿
 * - **评估漂移**（`assessDrift`）：对已有注解的方法，由 LLM 判断注解是否与代码一致
 * - **健康检查**（`healthCheck`）：验证 LLM 服务是否可达
 *
 * ### 协程设计：
 * 所有方法均为 `suspend`，不阻塞调用线程。
 * 实现方负责在内部切换到 IO 调度器（`withContext(Dispatchers.IO)`）。
 *
 * ### 扩展新 LLM 提供者：
 * 实现此接口并在 FlowServiceFactory 中注册即可支持新的 LLM 服务：
 * ```kotlin
 * class AnthropicLlmProvider(config: LlmConfig) : LlmProvider {
 *     override val providerId = "anthropic"
 *     ...
 * }
 * ```
 *
 * ### 错误处理原则：
 * - 方法不应抛出网络/超时异常，而是返回降级结果（如 fallback 注解）
 * - 使用日志记录错误，让调用方感知到 LLM 不可用但程序仍能运行
 */
interface LlmProvider {

    /** 提供者唯一标识，如 "openai"、"anthropic"、"ollama" */
    val providerId: String

    /**
     * 为代码单元起草 @flow 注解初稿。
     *
     * 适用场景：方法刚创建，还没有任何 @flow 注解，由 LLM 分析代码生成初稿，
     * 开发者审核后写回源文件。
     *
     * @param unit 要注解的代码单元（提供名称、位置等基本信息）
     * @param source 代码单元的源码文本（LLM 据此理解代码逻辑）
     * @param context 相关上下文注解列表（如调用者/被调用者的注解，帮助 LLM 理解业务语义）
     * @return 生成的 FlowAnnotation（不保证字段完整，建议人工审核）
     */
    suspend fun draftAnnotation(
        unit: CodeUnit,
        source: String,
        context: List<String> = emptyList()
    ): Result<FlowAnnotation>

    /**
     * 评估现有注解与代码之间的漂移程度，返回建议的更新注解。
     *
     * 适用场景：代码被修改后，LLM 重新理解代码逻辑，判断现有注解是否仍然准确，
     * 并提供建议的新版本注解供 DriftEngine 量化比较。
     *
     * @param unit 代码单元（提供基本信息）
     * @param source 代码单元的最新源码文本
     * @param existing 当前源文件中的注解
     * @return 漂移评估结果（含建议注解、置信度和推理说明），调用失败时 Result.failure
     */
    suspend fun assessDrift(
        unit: CodeUnit,
        source: String,
        existing: FlowAnnotation
    ): Result<LlmDriftAssessment>

    /**
     * 验证 LLM 服务的连通性（如请求 `/v1/models` 端点）。
     *
     * 阻塞调用，由调用方保证在后台线程执行。
     * 实现方须设置短超时（≤10s）避免 UI 卡死。
     *
     * @return Result.success(true) 表示服务可达，Result.failure 表示不可达或异常
     */
    fun healthCheck(): Result<Boolean>
}
