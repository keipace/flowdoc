package flowdoc.core.drift

import flowdoc.core.model.*
import kotlin.math.abs
import kotlin.math.max

/**
 * 漂移检测引擎：比较现有注解与 LLM 建议注解，计算漂移分数并生成详细报告。
 *
 * ### 什么是"漂移"？
 * 当开发者修改了方法代码，但没有更新对应的 @flow 注解时，注解与代码实现就会产生"漂移"。
 * DriftEngine 通过对比 LLM 基于最新代码生成的建议注解 vs 现有注解，量化这种差距。
 *
 * ### 权重分配（总和 = 1.0）：
 * | 字段    | 权重 | 说明                         |
 * |---------|------|------------------------------|
 * | summary | 0.4  | 核心描述变化影响最大          |
 * | steps   | 0.4  | 步骤变化是最频繁的漂移来源    |
 * | actors  | 0.1  | 参与者通常较稳定               |
 * | errors  | 0.1  | 错误处理变化相对少             |
 *
 * ### 漂移分数阈值参考：
 * - < 0.1：几乎一致，无需更新
 * - 0.1 ~ 0.3：轻微漂移，建议检查
 * - 0.3 ~ 0.6：中度漂移，建议更新
 * - > 0.6：严重漂移，需要立即更新注解
 *
 * ### 算法选择：词级别 Jaccard 距离
 * 相比字符级别编辑距离，词级别 Jaccard 对中英文混排更鲁棒，
 * 且能捕捉到"语义层面"的相似性（词序变化不影响 Jaccard 距离）。
 */
object DriftEngine {

    private const val WEIGHT_SUMMARY = 0.4
    private const val WEIGHT_STEPS = 0.4
    private const val WEIGHT_ACTORS = 0.1
    private const val WEIGHT_ERRORS = 0.1

    /**
     * 计算两个注解之间的综合漂移分数。
     *
     * @param existing 当前源码中的注解（"旧版本"）
     * @param suggested LLM 基于最新代码建议的注解（"新版本"）
     * @return 漂移分数 [0.0, 1.0]，0.0 = 完全一致，1.0 = 完全不同
     */
    fun computeDriftScore(existing: FlowAnnotation, suggested: FlowAnnotation): Double {
        val summaryDrift = computeTextDrift(existing.summary, suggested.summary)
        val stepsDrift = computeStepsDrift(existing.steps, suggested.steps)
        val actorsDrift = computeListDrift(existing.actors, suggested.actors)
        val errorsDrift = computeErrorsDrift(existing.errors, suggested.errors)

        return WEIGHT_SUMMARY * summaryDrift +
                WEIGHT_STEPS * stepsDrift +
                WEIGHT_ACTORS * actorsDrift +
                WEIGHT_ERRORS * errorsDrift
    }

    /**
     * 构建完整的漂移报告，记录每个字段的差异细节和严重程度。
     *
     * 报告仅记录漂移超过阈值（0.1）的字段，避免噪音过多。
     * 每个字段的严重程度由其自身漂移值决定：
     * - steps/summary > 0.7 → HIGH
     * - 0.3 ~ 0.7 → MEDIUM
     * - < 0.3 → LOW
     *
     * @param flowId 被检测流程的 ID
     * @param unit 对应的代码单元（用于记录位置）
     * @param existing 现有注解
     * @param assessment LLM 返回的评估结果（含建议注解和置信度）
     */
    fun buildReport(
        flowId: String,
        unit: CodeUnit,
        existing: FlowAnnotation,
        assessment: LlmDriftAssessment
    ): DriftReport {
        val suggested = assessment.suggested
        val driftScore = computeDriftScore(existing, suggested)
        val details = mutableListOf<DriftDetail>()

        // summary 比较：只要文本不同就生成 detail，严重程度由漂移值三档判断
        val summaryDrift = computeTextDrift(existing.summary, suggested.summary)
        if (summaryDrift > 0.0) {
            details.add(
                DriftDetail(
                    field = "summary",
                    existing = existing.summary,
                    suggested = suggested.summary,
                    severity = when {
                        summaryDrift > 0.7 -> DriftSeverity.HIGH
                        summaryDrift > 0.3 -> DriftSeverity.MEDIUM
                        else               -> DriftSeverity.LOW
                    }
                )
            )
        }

        // steps 比较：漂移值超过 0.1（噪音阈值）时才记录
        val stepsDrift = computeStepsDrift(existing.steps, suggested.steps)
        if (stepsDrift > 0.1) {
            details.add(
                DriftDetail(
                    field = "steps",
                    existing = existing.steps.joinToString("; ") { "${it.order}. ${it.description}" },
                    suggested = suggested.steps.joinToString("; ") { "${it.order}. ${it.description}" },
                    severity = when {
                        stepsDrift > 0.7 -> DriftSeverity.HIGH
                        stepsDrift > 0.3 -> DriftSeverity.MEDIUM
                        else -> DriftSeverity.LOW
                    }
                )
            )
        }

        // actors 比较：角色变化通常影响较小，固定为 LOW 严重程度
        val actorsDrift = computeListDrift(existing.actors, suggested.actors)
        if (actorsDrift > 0.1) {
            details.add(
                DriftDetail(
                    field = "actors",
                    existing = existing.actors.joinToString(", "),
                    suggested = suggested.actors.joinToString(", "),
                    severity = DriftSeverity.LOW
                )
            )
        }

        // errors 比较：错误处理变化是中等影响
        val errorsDrift = computeErrorsDrift(existing.errors, suggested.errors)
        if (errorsDrift > 0.1) {
            details.add(
                DriftDetail(
                    field = "errors",
                    existing = existing.errors.joinToString("; ") { "${it.exceptionType} -> ${it.handling}" },
                    suggested = suggested.errors.joinToString("; ") { "${it.exceptionType} -> ${it.handling}" },
                    severity = DriftSeverity.MEDIUM
                )
            )
        }

        return DriftReport(
            flowId = flowId,
            codeUnit = unit,
            llmSuggestedAnnotation = suggested,
            driftScore = driftScore,
            driftDetails = details
        )
    }

    /**
     * 计算两段文本之间的漂移度（词级别 Jaccard 距离）。
     *
     * Jaccard 距离 = 1 - |A ∩ B| / |A ∪ B|
     * 其中 A、B 分别是两段文本的词集合（已小写化）。
     *
     * 边界处理：
     * - 两者完全相同 → 0.0
     * - 两者都为空白 → 0.0（视为"都没有"= 一致）
     * - 一方为空另一方非空 → 1.0（完全不同）
     *
     * @return [0.0, 1.0]，0.0 = 完全一致，1.0 = 无任何共同词
     */
    private fun computeTextDrift(a: String, b: String): Double {
        if (a == b) return 0.0
        if (a.isBlank() && b.isBlank()) return 0.0
        if (a.isBlank() || b.isBlank()) return 1.0

        val wordsA = a.lowercase().split(Regex("\\s+")).toSet()
        val wordsB = b.lowercase().split(Regex("\\s+")).toSet()
        val intersection = wordsA.intersect(wordsB).size.toDouble()
        val union = wordsA.union(wordsB).size.toDouble()
        return if (union == 0.0) 0.0 else 1.0 - (intersection / union)
    }

    /**
     * 计算步骤列表之间的漂移度。
     *
     * 策略：按 [FlowStep.order] 值匹配步骤后逐一对比，避免序号不连续时的错误配对。
     * 一方缺少某序号的步骤时，该位置贡献漂移值 1.0。
     * 最终取所有参与比较位置的平均漂移值。
     *
     * 例：existing=[1:A, 3:C], suggested=[1:A, 2:B, 3:C]
     *   → order=1: A vs A → 0.0
     *   → order=2: 缺失 vs B → 1.0
     *   → order=3: C vs C → 0.0
     *   → 平均 = 1.0/3 ≈ 0.33
     *
     * @return [0.0, 1.0]
     */
    private fun computeStepsDrift(existing: List<FlowStep>, suggested: List<FlowStep>): Double {
        if (existing.isEmpty() && suggested.isEmpty()) return 0.0

        val existingByOrder = existing.associateBy { it.order }
        val suggestedByOrder = suggested.associateBy { it.order }
        val allOrders = (existingByOrder.keys + suggestedByOrder.keys).toSet()
        if (allOrders.isEmpty()) return 0.0

        var totalDrift = 0.0
        for (order in allOrders) {
            val a = existingByOrder[order]
            val b = suggestedByOrder[order]
            totalDrift += when {
                a == null || b == null -> 1.0  // 一方缺少该序号的步骤，视为完全不同
                else -> computeTextDrift(a.description, b.description)
            }
        }
        return totalDrift / allOrders.size
    }

    /**
     * 计算字符串列表之间的漂移度（集合 Jaccard 距离）。
     *
     * 将列表转为小写集合后计算 Jaccard 距离，顺序无关。
     * 适用于 actors 列表（角色顺序通常不重要）。
     *
     * @return [0.0, 1.0]
     */
    private fun computeListDrift(existing: List<String>, suggested: List<String>): Double {
        val setA = existing.map { it.lowercase() }.toSet()
        val setB = suggested.map { it.lowercase() }.toSet()
        if (setA.isEmpty() && setB.isEmpty()) return 0.0
        val intersection = setA.intersect(setB).size.toDouble()
        val union = setA.union(setB).size.toDouble()
        return if (union == 0.0) 0.0 else 1.0 - (intersection / union)
    }

    /**
     * 计算错误列表之间的漂移度。
     *
     * 只比较异常类型（exceptionType），不比较处理描述（handling），
     * 因为异常类型的变化比处理方式的文字变化更有语义意义。
     *
     * @return [0.0, 1.0]
     */
    private fun computeErrorsDrift(existing: List<FlowError>, suggested: List<FlowError>): Double {
        val typesA = existing.map { it.exceptionType.lowercase() }
        val typesB = suggested.map { it.exceptionType.lowercase() }
        return computeListDrift(typesA, typesB)
    }
}
