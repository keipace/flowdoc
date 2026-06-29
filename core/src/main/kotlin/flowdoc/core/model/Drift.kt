package flowdoc.core.model

/**
 * 漂移严重程度枚举。
 *
 * 由 [flowdoc.core.drift.DriftEngine] 根据各字段的漂移分数赋值：
 * - [LOW]：差异较小（driftScore < 0.3），可忽略
 * - [MEDIUM]：差异明显（0.3 ≤ driftScore < 0.7），建议人工复核
 * - [HIGH]：差异巨大（driftScore ≥ 0.7），注解与代码严重不一致
 */
enum class DriftSeverity { LOW, MEDIUM, HIGH }

/**
 * 单个字段的漂移详情，描述现有注解与 LLM 建议注解在某个字段上的差异。
 *
 * [flowdoc.core.drift.DriftEngine.buildReport] 为 summary、steps、actors、errors
 * 等字段分别生成 DriftDetail，帮助用户快速定位"哪里不对"。
 */
data class DriftDetail(
    /**
     * 发生漂移的字段名，如 "summary"、"steps"、"actors"、"errors"。
     * UI 层可据此高亮展示差异。
     */
    val field: String,
    /** 现有注解中该字段的值（字符串化） */
    val existing: String,
    /** LLM 建议的该字段新值（字符串化） */
    val suggested: String,
    /** 该字段漂移的严重程度 */
    val severity: DriftSeverity
)

/**
 * 完整漂移报告，由 [flowdoc.core.drift.DriftEngine.buildReport] 生成。
 *
 * ### driftScore 含义：
 * 范围 [0.0, 1.0]，越高表示现有注解与代码越不一致。
 * 以下阈值用于整体报告的 UI 展示和 CI 判断，与 [DriftDetail.severity]
 * 使用的字段级阈值是两套独立标准，含义不同请勿混用：
 * - < 0.2：无漂移，不提示
 * - 0.2 ～ 0.5：轻微漂移，软提示（UI 展示 badge）
 * - ≥ 0.5：严重漂移，CI 可据此阻断合并
 *
 * 综合评分 = summary×0.4 + steps×0.4 + actors×0.1 + errors×0.1
 */
data class DriftReport(
    /** 检测的目标 flowId */
    val flowId: String,
    /** 对应的代码单元（通过 codeUnit.annotations.first { it.flowId == flowId } 可取得现有注解） */
    val codeUnit: CodeUnit,
    /** LLM 根据当前代码内容生成的建议注解 */
    val llmSuggestedAnnotation: FlowAnnotation,
    /** 综合漂移分数，范围 [0.0, 1.0] */
    val driftScore: Double,
    /** 各字段的漂移详情列表（只包含有差异的字段） */
    val driftDetails: List<DriftDetail>
)
