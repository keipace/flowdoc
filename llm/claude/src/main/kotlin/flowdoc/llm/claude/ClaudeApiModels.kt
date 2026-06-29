package flowdoc.llm.claude

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Anthropic Messages API 请求/响应数据模型。
 *
 * API 参考：https://docs.anthropic.com/en/api/messages
 *
 * 与 OpenAI Chat Completions 的主要区别：
 * - system prompt 作为独立的顶层字段，不放入 messages 列表
 * - messages 只包含 user / assistant 轮次（无 system 条目）
 * - 响应 content 是 ContentBlock 数组（type + text）
 * - 认证使用 `x-api-key` 头，并需附加 `anthropic-version` 头
 */

@Serializable
data class ClaudeMessageRequest(
    val model: String,
    @SerialName("max_tokens") val maxTokens: Int,
    /** 系统提示词（可选），作为顶层字段传递，不进入 messages */
    val system: String? = null,
    val messages: List<ClaudeMessage>,
    val temperature: Double = 0.2
)

/**
 * 对话消息，Anthropic 格式中只有 "user" 和 "assistant" 两种角色
 * （system prompt 作为顶层字段，不放入 messages 列表）。
 */
@Serializable
data class ClaudeMessage(
    /** 消息角色："user"（用户输入）或 "assistant"（模型回复） */
    val role: String,
    /** 消息文本内容 */
    val content: String
)

/**
 * Anthropic Messages API 响应体（仅保留所需字段）。
 * 完整响应还包含 id、model、usage 等，本项目只需要 content 和 stop_reason。
 */
@Serializable
data class ClaudeMessageResponse(
    /** 模型生成的内容块列表（通常只有一个 type="text" 的块） */
    val content: List<ClaudeContentBlock> = emptyList(),
    /**
     * 生成结束原因：
     * - "end_turn"：正常结束（模型主动停止）
     * - "max_tokens"：达到 max_tokens 上限（响应可能被截断）
     * - "stop_sequence"：遇到停止序列
     */
    @SerialName("stop_reason") val stopReason: String? = null,
    /** 响应类型，固定为 "message" */
    val type: String? = null
)

/** 单个内容块，Anthropic 支持 text、tool_use 等多种类型，本项目只使用 text 类型。 */
@Serializable
data class ClaudeContentBlock(
    /** 块类型："text"（普通文本）、"tool_use"（工具调用，本项目不使用）等 */
    val type: String,
    /** type="text" 时的文本内容；其他类型时为空字符串（由 Serializable 默认值保证） */
    val text: String = ""
)
