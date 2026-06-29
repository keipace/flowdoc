package flowdoc.core.rules

import flowdoc.core.index.IndexEngine
import flowdoc.core.model.*
import flowdoc.core.model.Visibility
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.nio.file.Paths

/**
 * RuleEngine 单元测试（对应测试 ID: UT-RU01 ~ UT-RU06，与设计文档对齐）。
 *
 * ### 测试覆盖范围（与设计文档规则表一致）：
 * - UT-RU01：RULE-01，public 方法无 summary → 1 个 ERROR 违规
 * - UT-RU02：RULE-01，private 方法无 summary → 0 个违规（默认配置不检查私有方法）
 * - UT-RU03：RULE-02，11 个 step（默认最大 10）→ 1 个 WARNING
 * - UT-RU04：RULE-04，flowId 格式为 "abc.def" → 0 违规（语义 ID 格式允许）
 * - UT-RU05：RULE-05，两个方法共用同一 flowId → 1 个 ERROR
 * - UT-RU06：RULE-06，@flow.call 引用不存在的 flowId → 1 个 WARNING
 *
 * ### 测试策略：
 * - 每个测试案例只引入一种违规，避免多重违规互相干扰
 * - 使用 makeProject 辅助方法通过 IndexEngine 构建真实的 FlowIndex（而非 mock）
 * - RULE-05 的测试需要手动构建 FlowIndex（因为 IndexEngine 去重逻辑会消除重复 flowId）
 */
class RuleEngineTest {

    private val testPath = Paths.get("Test.java")

    private fun makeLocation(line: Int = 1) =
        SourceLocation(testPath, line, 1, line + 5, 1)

    private fun makeAnnotation(
        flowId: String,
        summary: String = "测试摘要",
        steps: List<FlowStep> = listOf(FlowStep(1, "执行")),
        calls: List<String> = emptyList(),
        actors: List<String> = listOf("User")
    ) = FlowAnnotation(
        flowId = flowId,
        summary = summary,
        actors = actors,
        steps = steps,
        calls = calls,
        inputs = emptyList(),
        outputs = emptyList(),
        errors = emptyList(),
        notes = emptyList()
    )

    private fun makeMethod(
        id: String,
        name: String = "testMethod",
        annotations: List<FlowAnnotation> = emptyList(),
        signature: String = "public void testMethod()"
    ) = CodeUnit.MethodUnit(
        id = id,
        name = name,
        location = makeLocation(),
        annotations = annotations,
        signature = signature,
        returnType = "void",
        parameters = emptyList(),
        callEdges = emptyList(),
        blocks = emptyList()
    )

    /** 通过 IndexEngine 构建真实 FlowIndex（验证规则引擎与索引引擎的集成） */
    private fun makeProject(units: List<CodeUnit>): FlowProject {
        val unitsMap = units.associateBy { it.id }
        val index = IndexEngine.buildIndex(units)
        return FlowProject(
            root = Paths.get("."),
            index = index,
            units = unitsMap
        )
    }

    /**
     * UT-RU01：RULE-01 - public 方法有注解但 summary 为空时应报 ERROR。
     *
     * 区别于"无注解"（报 WARNING）：有注解说明开发者有意识地加了 @flow，
     * 但遗漏了 summary，这是更严重的问题（ERROR 级别）。
     */
    @Test
    fun `UT-RU01 RULE-01 公共方法缺少 summary 时应报 ERROR`() {
        val method = makeMethod(
            id = "test.m1",
            annotations = listOf(makeAnnotation("test.m1", summary = ""))
        )
        val project = makeProject(listOf(method))
        val config = RuleConfig.default()

        val violations = RuleEngine.checkAll(project, config)
        val rule01 = violations.filter { it.rule == "RULE-01" }
        assertFalse(rule01.isEmpty(), "应存在 RULE-01 违规")
        assertTrue(rule01.any { it.severity == ViolationSeverity.ERROR })
    }

    /**
     * UT-RU02：RULE-01 - private 方法无 summary 时，默认配置下不产生违规。
     *
     * 默认配置只要求 PUBLIC_METHOD 有 summary，private 方法不检查。
     * 这确保规则引擎不会对私有内部方法产生噪音。
     */
    @Test
    fun `UT-RU02 RULE-01 私有方法缺少 summary 时默认不报违规`() {
        val method = makeMethod(
            id = "test.private",
            annotations = emptyList(),
            signature = "private void helperMethod()"
        ).copy(visibility = Visibility.PRIVATE)
        val project = makeProject(listOf(method))
        val config = RuleConfig.default()  // requiredSummaryFor = setOf(PUBLIC_METHOD)

        val violations = RuleEngine.checkAll(project, config)
        val rule01 = violations.filter { it.rule == "RULE-01" }
        assertTrue(rule01.isEmpty(), "私有方法不应产生 RULE-01 违规，实际: $rule01")
    }

    /**
     * UT-RU03：RULE-02 - 步骤数超过 maxSteps（默认 10）时应报 WARNING。
     *
     * 步骤过多是代码复杂度过高的信号，建议将部分步骤抽取为子流程（@flow.call）。
     */
    @Test
    fun `UT-RU03 RULE-02 步骤数超过 maxSteps 时应报 WARNING`() {
        val tooManySteps = (1..11).map { FlowStep(it, "步骤 $it") }
        val method = makeMethod(
            id = "test.steps",
            annotations = listOf(makeAnnotation("test.steps", steps = tooManySteps))
        )
        val project = makeProject(listOf(method))
        val config = RuleConfig.default()  // maxSteps 默认为 10

        val violations = RuleEngine.checkAll(project, config)
        val rule02 = violations.filter { it.rule == "RULE-02" }
        assertFalse(rule02.isEmpty(), "应存在 RULE-02 违规")
        assertEquals(ViolationSeverity.WARNING, rule02.first().severity)
    }

    /**
     * UT-RU04：RULE-04 - flowId 格式为语义 ID（如 "abc.def"）时不应产生违规。
     *
     * RULE-04 允许两种合法格式：UUID 和语义 ID（字母/数字/点/连字符/下划线）。
     * 本测试验证语义 ID "abc.def" 不触发 RULE-04，只有真正不合法的格式才报错。
     */
    @Test
    fun `UT-RU04 RULE-04 语义格式 flowId abc-dot-def 不应产生违规`() {
        val method = makeMethod(
            id = "test.semantic",
            annotations = listOf(makeAnnotation("abc.def", summary = "语义 ID 测试"))
        )
        val project = makeProject(listOf(method))

        val violations = RuleEngine.checkAll(project, RuleConfig.default())
        val rule04 = violations.filter { it.rule == "RULE-04" }
        assertTrue(rule04.isEmpty(), "语义格式 flowId 不应产生 RULE-04 违规，实际: $rule04")
    }

    /**
     * UT-RU05：RULE-05 - 同一 flowId 在多个文件出现时应报 ERROR。
     *
     * 注意：IndexEngine.buildIndex 有去重逻辑（byFlowId 只保存最后一个），
     * 所以这里手动构建 FlowIndex 来模拟"两个文件中出现同一 flowId"的场景，
     * 绕过 IndexEngine 的去重，直接测试 RuleEngine 的检测逻辑。
     */
    @Test
    fun `UT-RU05 RULE-05 应检测到重复的 flowId`() {
        val ann1 = makeAnnotation("dup.id")
        val ann2 = makeAnnotation("dup.id")
        val path1 = Paths.get("File1.java")
        val path2 = Paths.get("File2.java")
        val m1 = makeMethod("dup.id").copy(
            location = SourceLocation(path1, 1, 1, 5, 1),
            annotations = listOf(ann1)
        )
        val m2 = makeMethod("other.method").copy(
            id = "other.method",
            location = SourceLocation(path2, 1, 1, 5, 1),
            annotations = listOf(ann2.copy(flowId = "dup.id"))
        )

        val unitsMap = mapOf(m1.id to m1, m2.id to m2)
        // 手动构建含重复 flowId 的 index（byFlowId 列表包含两个位置）
        val byFlowId = mapOf(
            "dup.id" to listOf(
                SourceLocation(path1, 1, 1, 5, 1),
                SourceLocation(path2, 1, 1, 5, 1)
            )
        )
        val byFile = mapOf(
            path1 to listOf("dup.id"),
            path2 to listOf("dup.id")
        )
        val index = FlowIndex(byFlowId, emptyMap(), byFile, emptyMap(), emptyMap(), emptyMap(), emptyMap())
        val project = FlowProject(Paths.get("."), index, unitsMap)

        val violations = RuleEngine.checkAll(project, RuleConfig.default())
        val rule05 = violations.filter { it.rule == "RULE-05" }
        assertFalse(rule05.isEmpty(), "应检测到重复 flowId")
        assertTrue(rule05.any { it.severity == ViolationSeverity.ERROR })
    }

    /**
     * UT-RU06：RULE-06 - @flow.call 引用不存在的 flowId 时应报 WARNING（悬空引用）。
     *
     * 当被引用的子流程被删除或重命名后，原调用者中的 @flow.call 就成为悬空引用。
     * 验证违规消息中包含不存在的 flowId 名称（便于开发者定位问题）。
     */
    @Test
    fun `UT-RU06 RULE-06 引用不存在的 flowId 时应报 WARNING`() {
        val method = makeMethod(
            id = "test.orphan",
            annotations = listOf(makeAnnotation("test.orphan", calls = listOf("nonexistent.flow")))
        )
        val project = makeProject(listOf(method))

        val violations = RuleEngine.checkAll(project, RuleConfig.default())
        val rule06 = violations.filter { it.rule == "RULE-06" }
        assertFalse(rule06.isEmpty(), "应存在 RULE-06 违规")
        assertTrue(rule06.first().message.contains("nonexistent.flow"))
    }

    /**
     * 额外：summary 超过 maxSummaryLength 时应报 RULE-03 WARNING。
     *
     * summary 应是一句话摘要，过长说明内容应移到 @flow.note 中。
     */
    @Test
    fun `summary 超过 maxSummaryLength 时应报 RULE-03 WARNING`() {
        val longSummary = "A".repeat(250)
        val method = makeMethod(
            id = "test.long",
            annotations = listOf(makeAnnotation("test.long", summary = longSummary))
        )
        val project = makeProject(listOf(method))
        val config = RuleConfig.default()  // maxSummaryLength 默认为 200

        val violations = RuleEngine.checkAll(project, config)
        val rule03 = violations.filter { it.rule == "RULE-03" }
        assertFalse(rule03.isEmpty(), "应存在 RULE-03 违规")
        assertEquals(ViolationSeverity.WARNING, rule03.first().severity)
    }

    /**
     * 额外：不合法 flowId 格式（含空格）应触发 RULE-04 ERROR。
     */
    @Test
    fun `flowId 含空格时应触发 RULE-04 ERROR`() {
        val method = makeMethod(
            id = "test.badid",
            annotations = listOf(makeAnnotation("bad flow id", summary = "非法格式测试"))
        )
        val project = makeProject(listOf(method))

        val violations = RuleEngine.checkAll(project, RuleConfig.default())
        val rule04 = violations.filter { it.rule == "RULE-04" }
        assertFalse(rule04.isEmpty(), "非法 flowId 格式应产生 RULE-04 违规")
        assertEquals(ViolationSeverity.ERROR, rule04.first().severity)
    }

    /**
     * 额外：正向验证 - 合规的注解不应产生非 RULE-01 的违规。
     */
    @Test
    fun `合规的注解不应产生非 RULE-01 的违规`() {
        val method = makeMethod(
            id = "test.clean",
            annotations = listOf(
                makeAnnotation(
                    "test.clean",
                    summary = "合规的摘要",
                    steps = listOf(FlowStep(1, "步骤1"), FlowStep(2, "步骤2")),
                    calls = emptyList()
                )
            )
        )
        val project = makeProject(listOf(method))
        val violations = RuleEngine.checkAll(project, RuleConfig.default())

        val realViolations = violations.filter { it.rule != "RULE-01" }
        assertTrue(realViolations.isEmpty(), "不应有非 RULE-01 的违规: $realViolations")
    }
}
