package flowdoc.llm

import flowdoc.core.model.FlowAnnotation
import flowdoc.core.model.LlmDriftAssessment
import flowdoc.core.parser.AnnotationParser

/**
 * LLM 响应解析器：将 LLM 返回的裸 @flow.* 文本转换为结构化对象。
 *
 * 从 llm/openai 上移至此，供所有 LLM 提供者复用——
 * 解析逻辑与 HTTP 传输协议无关，只依赖 @flow.* 标签格式约定。
 *
 * 解析策略：将裸标签文本包裹为 Javadoc 格式后委托给 [AnnotationParser]，
 * 避免重复实现 @flow.* 语法解析。
 */
object ResponseParser {

    /**
     * 将 LLM 返回的裸 @flow.* 文本解析为 [FlowAnnotation]。
     *
     * 策略：先将裸标签包裹为 Javadoc 格式（`/** ... */`），
     * 再委托给 [AnnotationParser.parse] 解析，复用已有的标签解析逻辑，
     * 避免重复实现 @flow.* 语法。
     *
     * @param responseText LLM 返回的原始文本（包含 @flow.id、@flow.summary 等标签行）
     * @return 解析出的 FlowAnnotation，若无有效 @flow 标签则返回 null
     */
    fun parseAnnotation(responseText: String): FlowAnnotation? {
        val wrapped = "/**\n${responseText.lines().joinToString("\n") { " * $it" }}\n */"
        return AnnotationParser.parse(wrapped)
    }

    /**
     * 将 LLM 返回的漂移评估文本解析为 [LlmDriftAssessment]。
     *
     * 期望格式（与 [flowdoc.llm.PromptBuilder.DRIFT_SYSTEM_PROMPT] 约定的输出格式对应）：
     * ```
     * [置信度]: 0.85
     * [推理]: 新增了 checkStock 调用，注解中的步骤未体现
     * [建议注解]:
     * @flow.id order.create.v1
     * @flow.summary 用户下单主流程（含库存检查）
     * ...
     * ```
     *
     * 解析步骤：
     * 1. 用正则提取置信度和推理文本
     * 2. 找到 `[建议注解]:` 之后的文本，交给 [parseAnnotation] 解析
     *
     * @return [LlmDriftAssessment]，若建议注解部分无法解析则返回 null
     */
    fun parseDriftAssessment(responseText: String): LlmDriftAssessment? {
        val confidenceRegex    = Regex("""\[置信度]:\s*([\d.]+)""")
        val reasoningRegex     = Regex("""\[推理]:\s*(.+)""")
        val annotationStartRgx = Regex("""\[建议注解]:""")

        val confidence = confidenceRegex.find(responseText)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
        val reasoning  = reasoningRegex.find(responseText)?.groupValues?.get(1)?.trim() ?: ""

        val annotationStart = annotationStartRgx.find(responseText)?.range?.last ?: -1
        val annotationText  = if (annotationStart >= 0) responseText.substring(annotationStart + 1).trim()
                              else responseText

        val suggested = parseAnnotation(annotationText) ?: return null
        return LlmDriftAssessment(
            suggested  = suggested,
            confidence = confidence.coerceIn(0.0, 1.0),
            reasoning  = reasoning
        )
    }
}
