package flowdoc.core.rules

import flowdoc.core.log.FlowDocLog
import flowdoc.core.model.*

private val log = FlowDocLog.getLogger("core/RuleEngine")

/**
 * 规则引擎：执行 RULE-01 到 RULE-07 共 7 条规约检查，发现注解规范违规。
 *
 * ### 规则一览（与设计文档对齐）：
 * | 规则     | 检查内容                          | 默认严重程度 |
 * |----------|-----------------------------------|-------------|
 * | RULE-01  | 代码单元缺少 @flow 注解或 summary | WARNING/ERROR|
 * | RULE-02  | 单个流程步骤数超过 maxSteps        | WARNING      |
 * | RULE-03  | summary 长度超过 maxSummaryLength  | WARNING      |
 * | RULE-04  | @flow.id 格式不合法               | ERROR        |
 * | RULE-05  | flowId 在项目中重复               | ERROR        |
 * | RULE-06  | @flow.call 引用了不存在的 flowId   | WARNING      |
 * | RULE-07  | 整个项目注解覆盖率低于最低要求     | WARNING      |
 *
 * ### 设计原则：
 * - 每条规则独立实现，互不干扰，便于单独禁用（通过 RuleConfig 扩展）
 * - 所有规则都在内存中运行，不读写文件，快速且无副作用
 * - 返回违规列表而非抛出异常，调用方可自行决定如何展示/处理
 *
 * ### 扩展规则：
 * 如需新增规则，只需：
 * 1. 在此类中添加 `checkRuleXX()` 私有方法
 * 2. 在 `checkAll()` 中追加调用即可
 */
object RuleEngine {

    /** 合法 flowId 格式：语义 ID（字母/数字/点/连字符/下划线）或 UUID（含连字符） */
    private val VALID_FLOW_ID = Regex("""^[a-zA-Z0-9][a-zA-Z0-9._-]*$""")

    /**
     * 执行所有规则检查，返回全部违规列表。
     *
     * @param project 当前 FlowProject（含 units、index、config 等）
     * @param config 规则配置（maxSteps、maxSummaryLength、minCoveragePercent 等）
     * @return 违规列表，若无违规则返回空列表
     */
    fun checkAll(project: FlowProject, config: RuleConfig): List<RuleViolation> {
        val start    = System.currentTimeMillis()
        val allUnits = CodeUnit.flatten(project.units.values.toList())
        log.info("checkAll started: ${allUnits.size} unit(s), ${project.index.byFlowId.size} flowId(s)")

        val violations = mutableListOf<RuleViolation>()

        fun runRule(name: String, block: () -> List<RuleViolation>) {
            val result = block()
            if (result.isNotEmpty()) log.warn("$name: ${result.size} violation(s)")
            else                     log.debug("$name: passed")
            violations.addAll(result)
        }

        runRule("RULE-01") { checkRule01MissingSummary(allUnits, config) }
        runRule("RULE-02") { checkRule02MaxSteps(allUnits, config) }
        runRule("RULE-03") { checkRule03SummaryTooLong(allUnits, config) }
        runRule("RULE-04") { checkRule04FlowIdFormat(allUnits) }
        runRule("RULE-05") { checkRule05DuplicateFlowId(project.index) }
        runRule("RULE-06") { checkRule06OrphanCall(allUnits, project) }
        runRule("RULE-07") { checkRule07MissingCoverage(project, config) }

        log.info("checkAll completed: ${violations.size} violation(s) total, ${System.currentTimeMillis() - start}ms")
        return violations
    }

    /**
     * RULE-01：必须有注解/summary 的代码单元缺少了它们。
     *
     * 两种违规情况：
     * - 整个代码单元没有任何 @flow 注解 → WARNING（可能是故意不注解）
     * - 有注解但 summary 为空 → ERROR（有注解就必须有 summary）
     *
     * 哪些单元"必须有"由 [RuleConfig.requiredSummaryFor] 控制。
     */
    private fun checkRule01MissingSummary(
        units: List<CodeUnit>,
        config: RuleConfig
    ): List<RuleViolation> {
        val violations = mutableListOf<RuleViolation>()
        for (unit in units) {
            if (!shouldRequireSummary(unit, config)) continue
            val annotations = unit.annotations
            if (annotations.isEmpty()) {
                violations.add(
                    RuleViolation(
                        rule = "RULE-01",
                        flowId = null,
                        location = unit.location,
                        message = "代码单元 '${unit.name}' 缺少 @flow 注解",
                        severity = ViolationSeverity.WARNING
                    )
                )
            } else {
                for (ann in annotations) {
                    if (ann.summary.isBlank()) {
                        violations.add(
                            RuleViolation(
                                rule = "RULE-01",
                                flowId = ann.flowId,
                                location = unit.location,
                                message = "流程 '${ann.flowId}' 缺少 @flow.summary",
                                severity = ViolationSeverity.ERROR
                            )
                        )
                    }
                }
            }
        }
        return violations
    }

    /**
     * RULE-02：单个流程的步骤数不能超过 [RuleConfig.maxSteps]。
     *
     * 步骤过多通常意味着该方法承担了过多职责，
     * 建议将其拆分为多个子流程（用 @flow.call 引用）。
     */
    private fun checkRule02MaxSteps(
        units: List<CodeUnit>,
        config: RuleConfig
    ): List<RuleViolation> {
        val violations = mutableListOf<RuleViolation>()
        for (unit in units) {
            for (ann in unit.annotations) {
                if (ann.steps.size > config.maxSteps) {
                    violations.add(
                        RuleViolation(
                            rule = "RULE-02",
                            flowId = ann.flowId,
                            location = unit.location,
                            message = "流程 '${ann.flowId}' 包含 ${ann.steps.size} 个步骤，超过最大限制 ${config.maxSteps}",
                            severity = ViolationSeverity.WARNING
                        )
                    )
                }
            }
        }
        return violations
    }

    /**
     * RULE-03：@flow.summary 的长度不能超过 [RuleConfig.maxSummaryLength]。
     *
     * summary 是单行摘要，过长会影响 IDE 工具提示的可读性，
     * 建议将详细说明放入 @flow.note。
     */
    private fun checkRule03SummaryTooLong(
        units: List<CodeUnit>,
        config: RuleConfig
    ): List<RuleViolation> {
        val violations = mutableListOf<RuleViolation>()
        for (unit in units) {
            for (ann in unit.annotations) {
                if (ann.summary.length > config.maxSummaryLength) {
                    violations.add(
                        RuleViolation(
                            rule = "RULE-03",
                            flowId = ann.flowId,
                            location = unit.location,
                            message = "流程 '${ann.flowId}' 的 summary 长度 ${ann.summary.length} 超过限制 ${config.maxSummaryLength}",
                            severity = ViolationSeverity.WARNING
                        )
                    )
                }
            }
        }
        return violations
    }

    /**
     * RULE-04：@flow.id 格式必须合法。
     *
     * 合法格式：
     * - UUID 格式（AnnotationParser 自动生成时产生）：如 "550e8400-e29b-41d4-a716-446655440000"
     * - 语义 ID 格式（以字母或数字开头，后跟字母/数字/点/连字符/下划线）：如 "order.create.v1"、"abc.def"
     *
     * 非法格式：包含空格、特殊字符（!、@、#等）或空白字符的 flowId。
     * AnnotationParser 在 @flow.id 为空时会自动生成合法 UUID，故此规则仅检测
     * 开发者手动填写了非法值的情况（如 "my flow!!" 或 "abc def"）。
     */
    private fun checkRule04FlowIdFormat(units: List<CodeUnit>): List<RuleViolation> {
        val violations = mutableListOf<RuleViolation>()
        for (unit in units) {
            for (ann in unit.annotations) {
                if (!VALID_FLOW_ID.matches(ann.flowId)) {
                    violations.add(
                        RuleViolation(
                            rule = "RULE-04",
                            flowId = ann.flowId,
                            location = unit.location,
                            message = "流程 '${ann.flowId}' 的 flowId 格式不合法（应为语义 ID 或 UUID 格式）",
                            severity = ViolationSeverity.ERROR
                        )
                    )
                }
            }
        }
        return violations
    }

    /**
     * RULE-05：flowId 在整个项目中必须唯一。
     *
     * 直接利用 FlowIndex.byFlowId（Map<String, List<SourceLocation>>）检测重复：
     * 列表 size > 1 表示该 flowId 在多处出现，为每处生成独立违规记录，
     * 便于开发者快速定位所有重复位置。
     */
    private fun checkRule05DuplicateFlowId(index: FlowIndex): List<RuleViolation> {
        return index.byFlowId
            .filter { (_, locs) -> locs.size > 1 }
            .flatMap { (fid, locs) ->
                locs.map { loc ->
                    RuleViolation(
                        rule = "RULE-05",
                        flowId = fid,
                        location = loc,
                        message = "flowId '$fid' 在项目中重复出现 ${locs.size} 次",
                        severity = ViolationSeverity.ERROR
                    )
                }
            }
    }

    /**
     * RULE-06：@flow.call 引用的 flowId 必须在项目中存在（非悬空引用）。
     *
     * 当被引用的子流程被删除或重命名后，原调用者中的 @flow.call 就会变成悬空引用。
     * 这条规则能及时发现此类问题，提示开发者同步更新引用。
     *
     * 注意：IndexEngine.mergeIndex 在清理旧 flowId 时刻意不清理"作为 callee 的引用"，
     * 正是依赖此规则来检测悬空引用（避免大量扫描的性能开销）。
     */
    private fun checkRule06OrphanCall(
        units: List<CodeUnit>,
        project: FlowProject
    ): List<RuleViolation> {
        val violations = mutableListOf<RuleViolation>()
        for (unit in units) {
            for (ann in unit.annotations) {
                for (call in ann.calls) {
                    if (!project.index.byFlowId.containsKey(call)) {
                        violations.add(
                            RuleViolation(
                                rule = "RULE-06",
                                flowId = ann.flowId,
                                location = unit.location,
                                message = "流程 '${ann.flowId}' 引用了不存在的 flowId '$call'",
                                severity = ViolationSeverity.WARNING
                            )
                        )
                    }
                }
            }
        }
        return violations
    }

    /**
     * RULE-07：整个项目的 @flow 注解覆盖率不能低于 [RuleConfig.minCoveragePercent]。
     *
     * 覆盖率 = 有注解的方法数 / 所有方法数 × 100%。
     * 若 [RuleConfig.minCoveragePercent] ≤ 0，则跳过此规则（默认不启用）。
     *
     * 违规时使用项目根目录作为 location（覆盖率是项目级别的检查，没有精确的行号）。
     */
    private fun checkRule07MissingCoverage(
        project: FlowProject,
        config: RuleConfig
    ): List<RuleViolation> {
        if (config.minCoveragePercent <= 0) return emptyList()

        val allMethods = project.units.values
            .filterIsInstance<CodeUnit.MethodUnit>()
        if (allMethods.isEmpty()) return emptyList()

        val annotatedCount = allMethods.count { it.annotations.isNotEmpty() }
        val coveragePercent = annotatedCount * 100 / allMethods.size

        if (coveragePercent < config.minCoveragePercent) {
            // RULE-07 是项目级检查，无对应具体文件，使用根目录路径作为定位占位符。
            // CLI 输出时显示项目目录名，IDEA Inspection 不展示此规则（见 FlowAnnotationInspection）。
            val projectLocation = SourceLocation(
                file = project.root,
                startLine = 1, startCol = 1,
                endLine = 1, endCol = 1
            )
            return listOf(
                RuleViolation(
                    rule = "RULE-07",
                    flowId = null,
                    location = projectLocation,
                    message = "项目 @flow 注解覆盖率 $coveragePercent%（$annotatedCount/${ allMethods.size} 个方法）" +
                              "低于最低要求 ${config.minCoveragePercent}%",
                    severity = ViolationSeverity.WARNING
                )
            )
        }
        return emptyList()
    }

    /**
     * 判断某代码单元是否需要强制检查 summary（由 [RuleConfig.requiredSummaryFor] 控制）。
     *
     * requiredSummaryFor 是一组 CodeUnitType 枚举值：
     * - CLASS：所有类都需要注解
     * - PUBLIC_METHOD：public 方法需要注解
     * - PROTECTED_METHOD：protected 方法需要注解
     * - ALL_METHOD：所有方法（含私有）都需要注解
     * - BLOCK：代码块也需要注解（通常不启用）
     */
    private fun shouldRequireSummary(unit: CodeUnit, config: RuleConfig): Boolean {
        return when (unit) {
            is CodeUnit.ClassUnit -> CodeUnitType.CLASS in config.requiredSummaryFor
            is CodeUnit.MethodUnit -> {
                when {
                    CodeUnitType.ALL_METHOD in config.requiredSummaryFor -> true
                    CodeUnitType.PUBLIC_METHOD in config.requiredSummaryFor && unit.visibility == Visibility.PUBLIC -> true
                    CodeUnitType.PROTECTED_METHOD in config.requiredSummaryFor && unit.visibility == Visibility.PROTECTED -> true
                    else -> false
                }
            }
            is CodeUnit.BlockUnit -> CodeUnitType.BLOCK in config.requiredSummaryFor
        }
    }

}
