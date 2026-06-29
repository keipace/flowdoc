package flowdoc.core.model

/**
 * 规则检查的目标代码单元类型。
 *
 * 通过 [RuleConfig.requiredSummaryFor] 配置哪些粒度的单元必须有 summary，
 * 从而让规则引擎只对关心的单元报错，避免过多噪音。
 *
 * 示例：只要求 [PUBLIC_METHOD] 必须有 summary，则私有方法、字段等不检查。
 */
enum class CodeUnitType {
    /** 类级别 */
    CLASS,
    /** public 修饰的方法 */
    PUBLIC_METHOD,
    /** protected 修饰的方法 */
    PROTECTED_METHOD,
    /** 所有方法（无论可见性） */
    ALL_METHOD,
    /** 方法内的代码块 */
    BLOCK
}

/**
 * 违规严重程度。
 *
 * - [WARNING]：建议修复，不阻断 CI，输出时以 ⚠ 标识
 * - [ERROR]：必须修复，CI 设置 --fail-on error 时会以非零退出码退出
 */
enum class ViolationSeverity { WARNING, ERROR }

/**
 * 规则检查配置，控制规则引擎的行为边界。
 *
 * 通过 [default] 工厂方法获取合理的开箱即用配置，也可根据项目需求定制。
 * 未来支持从 .flowdoc.yml 文件读取并覆盖默认值。
 */
data class RuleConfig(
    /**
     * 必须包含 @flow.summary 的代码单元类型集合。
     * 默认只要求 public 方法，私有方法不强制。
     */
    val requiredSummaryFor: Set<CodeUnitType>,

    /**
     * 单个流程允许的最大步骤数（对应 RULE-02）。
     * 步骤过多通常意味着方法承担了过多职责，应拆分。
     */
    val maxSteps: Int,

    /**
     * @flow.summary 最大字符数（对应 RULE-03）。
     * summary 应该是一句话，过长说明描述过于复杂。
     */
    val maxSummaryLength: Int,

    /**
     * @flow 注解覆盖率最低要求（百分比，0 表示不检查）（对应 RULE-07）。
     * 例如设置 80 表示至少 80% 的方法要有注解。
     */
    val minCoveragePercent: Int
) {
    companion object {
        /**
         * 返回开箱即用的默认配置：
         * - 只要求 public 方法有 summary
         * - 最多 10 个步骤
         * - summary 最多 200 字符
         * - 不检查覆盖率
         */
        fun default() = RuleConfig(
            requiredSummaryFor = setOf(CodeUnitType.PUBLIC_METHOD),
            maxSteps = 10,
            maxSummaryLength = 200,
            minCoveragePercent = 0
        )
    }
}

/**
 * 单条规则违规记录，由规则引擎产生，供 CLI 输出和 CI 判断。
 *
 * ### 规则 ID 对应关系：
 * - RULE-01：public 方法缺少 @flow.summary（ERROR）
 * - RULE-02：步骤数超过 maxSteps（WARNING）
 * - RULE-03：summary 超过 maxSummaryLength（WARNING）
 * - RULE-04：flowId 格式不合法（ERROR）
 * - RULE-05：flowId 在项目中重复（ERROR）
 * - RULE-06：@flow.call 引用了不存在的 flowId（WARNING）
 * - RULE-07：注解覆盖率低于 minCoveragePercent（WARNING）
 */
data class RuleViolation(
    /** 规则 ID，如 "RULE-01" */
    val rule: String,
    /** 违规的 flowId（若能确定则填写，否则为 null） */
    val flowId: String?,
    /** 违规发生的源码位置 */
    val location: SourceLocation,
    /** 人类可读的违规说明 */
    val message: String,
    /** 严重程度，决定 CI 是否阻断 */
    val severity: ViolationSeverity
)
