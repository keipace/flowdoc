package flowdoc.llm

/**
 * Prompt 构建结果，格式无关的中间表示。
 *
 * [PromptBuilder] 返回此类型，各 [LlmProvider] 实现根据自身 API 格式将其转换为请求体：
 * - OpenAI：`[{role:"system",content:systemPrompt}, {role:"user",content:userMessage}]`
 * - Claude：`system: systemPrompt`, `messages: [{role:"user",content:userMessage}]`
 */
data class LlmPrompt(
    val systemPrompt: String,
    val userMessage: String
)
