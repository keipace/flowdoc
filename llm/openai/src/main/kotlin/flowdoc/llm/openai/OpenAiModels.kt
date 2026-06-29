package flowdoc.llm.openai

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * OpenAI Chat Completions API 的请求/响应数据模型。
 *
 * 使用 kotlinx.serialization 处理 JSON 序列化，所有字段与 OpenAI API 文档对应。
 * 只保留本项目所需的最小字段集，忽略未使用的响应字段（`ignoreUnknownKeys = true`）。
 *
 * API 参考：https://platform.openai.com/docs/api-reference/chat
 */

/**
 * Chat Completions 请求体（POST /v1/chat/completions）。
 *
 * @property model 使用的模型 ID（如 "gpt-4o"、"gpt-4o-mini"）
 * @property messages 对话消息列表（system + user 组合）
 * @property maxTokens 响应最大 token 数，控制输出长度上限
 * @property temperature 采样温度 [0.0, 2.0]，越低越确定（0.2 适合结构化输出场景）
 */
@Serializable
data class ChatRequest(
    val model: String,
    val messages: List<ChatMessage>,
    @SerialName("max_tokens") val maxTokens: Int = 2048,
    val temperature: Double = 0.2
)

/**
 * 单条对话消息。
 *
 * @property role 消息角色："system"（系统提示）、"user"（用户输入）、"assistant"（模型回复）
 * @property content 消息文本内容
 */
@Serializable
data class ChatMessage(
    val role: String,
    val content: String
)

/**
 * Chat Completions 响应体（仅保留所需字段）。
 *
 * 完整响应还包含 id、object、created、usage 等字段，但本项目只需要 choices 中的文本。
 *
 * @property choices 模型生成的候选回复列表（通常只有 1 个，即 choices[0]）
 */
@Serializable
data class ChatResponse(
    val choices: List<ChatChoice> = emptyList()
)

/**
 * 单条候选回复。
 *
 * @property message 模型生成的消息（role = "assistant"，content 即注解文本）
 * @property finishReason 生成结束原因："stop"（正常结束）、"length"（触发 maxTokens）等
 */
@Serializable
data class ChatChoice(
    val message: ChatMessage,
    @SerialName("finish_reason") val finishReason: String? = null
)

