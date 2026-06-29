package flowdoc.core.model

/**
 * LLM 漂移评估结果，由 [flowdoc.llm.LlmProvider.assessDrift] 返回，
 * 传入 [flowdoc.core.drift.DriftEngine] 进行量化比较。
 *
 * @property suggested LLM 根据最新代码建议的注解内容
 * @property confidence LLM 的置信度 [0.0, 1.0]，越高表示建议越可靠
 * @property reasoning LLM 的推理过程说明（供人工审核参考）
 */
data class LlmDriftAssessment(
    val suggested: FlowAnnotation,
    val confidence: Double,
    val reasoning: String
)
