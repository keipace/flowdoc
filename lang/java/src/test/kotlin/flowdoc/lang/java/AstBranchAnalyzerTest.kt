package flowdoc.lang.java

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * [AstBranchAnalyzer] 单元测试，聚焦"无 else 的 if 应补隐式否分支"这一渲染正确性修复。
 *
 * 对应场景：`syncWhitelist` 中的 `if (fresh.isEmpty()) { ... }` 没有 else，
 * 决策菱形原先只有一个出口，应补一条"否"路径形成两个出口。
 */
class AstBranchAnalyzerTest {

    /** 无 else 的 if：除 then arm 外，应补一条空的"否"路径（startLine/endLine = -1）。 */
    @Test
    fun `无 else 的 if 应补隐式否分支`() {
        val lines = listOf(
            "if (x.isEmpty()) {",
            "  doSomething();",
            "}"
        )
        val blocks = AstBranchAnalyzer.analyze(lines, 0, lines.size)

        val branch = blocks.filterIsInstance<AstBranchAnalyzer.StructureBlock.BranchBlock>().firstOrNull()
        assertTrue(branch != null, "应解析出一个分支结构块")
        val arms = branch!!.arms
        assertEquals(2, arms.size, "无 else 的 if 应有 then + 隐式否 共两条路径")

        val elseArm = arms.last()
        assertEquals("否", elseArm.condition, "补出的路径条件应为「否」")
        assertEquals(-1, elseArm.startLine, "隐式否路径应为空路径（startLine = -1）")
        assertTrue(elseArm.converges, "隐式否路径应汇回主流程")
    }

    /** 有显式 else 的 if：不应再补隐式否分支（仍为 then + else 两条）。 */
    @Test
    fun `有 else 的 if 不应补隐式否分支`() {
        val lines = listOf(
            "if (x.isEmpty()) {",
            "  a();",
            "} else {",
            "  b();",
            "}"
        )
        val blocks = AstBranchAnalyzer.analyze(lines, 0, lines.size)
        val branch = blocks.filterIsInstance<AstBranchAnalyzer.StructureBlock.BranchBlock>().first()

        assertEquals(2, branch.arms.size, "if-else 应为 then + else 两条路径")
        assertTrue(branch.arms.none { it.startLine == -1 }, "不应补出空的隐式否路径")
    }

    /** 二元 if：无论条件长短，then 分支统一简化为"是"，并补隐式"否"。 */
    @Test
    fun `二元 if 短条件也应简化为是否`() {
        val lines = listOf(
            "if (fresh.isEmpty()) {",
            "  a();",
            "}"
        )
        val branch = AstBranchAnalyzer.analyze(lines, 0, lines.size)
            .filterIsInstance<AstBranchAnalyzer.StructureBlock.BranchBlock>().first()

        assertEquals("是", branch.arms[0].condition, "二元 if 的 then 分支应为「是」（不论条件长短）")
        assertEquals("否", branch.arms.last().condition, "应补隐式「否」分支")
        assertEquals(2, branch.arms.size, "应为 是 + 否 两条")
    }

    /** 二元 if 的长条件同样简化为"是/否"。 */
    @Test
    fun `二元 if 的长条件应简化为是否`() {
        val lines = listOf(
            "if (path.startsWith(ADMIN_PATH_PREFIX) && !IpWhitelistMatcher.isAllowed(props.getIpWhitelist(), resolveClientIp(exchange))) {",
            "  return forbidden();",
            "}"
        )
        val branch = AstBranchAnalyzer.analyze(lines, 0, lines.size)
            .filterIsInstance<AstBranchAnalyzer.StructureBlock.BranchBlock>().first()

        assertEquals("是", branch.arms[0].condition, "长条件的 then 分支应简化为「是」")
        assertEquals("否", branch.arms.last().condition, "应补隐式「否」分支")
        assertEquals(2, branch.arms.size, "应为 是 + 否 两条")
    }

    /** if-else：then→是、else→否（对称）。 */
    @Test
    fun `if-else 应对称简化为是否`() {
        val lines = listOf(
            "if (x.isEmpty()) {",
            "  a();",
            "} else {",
            "  b();",
            "}"
        )
        val branch = AstBranchAnalyzer.analyze(lines, 0, lines.size)
            .filterIsInstance<AstBranchAnalyzer.StructureBlock.BranchBlock>().first()

        assertEquals(2, branch.arms.size, "if-else 仍为两条路径")
        assertEquals("是", branch.arms[0].condition, "then 分支应为「是」")
        assertEquals("否", branch.arms[1].condition, "显式 else 分支应改为「否」")
    }

    /** else-if 多路链：不简化为"是/否"（多路需要区分各分支条件）。 */
    @Test
    fun `else-if 多路链的条件不应简化为是否`() {
        val lines = listOf(
            "if (path.startsWith(ADMIN_PATH_PREFIX) && !IpWhitelistMatcher.isAllowed(props.getIpWhitelist(), resolveClientIp(exchange))) {",
            "  a();",
            "} else if (other) {",
            "  b();",
            "}"
        )
        val branch = AstBranchAnalyzer.analyze(lines, 0, lines.size)
            .filterIsInstance<AstBranchAnalyzer.StructureBlock.BranchBlock>().first()

        assertTrue(branch.arms[0].condition != "是", "else-if 链中 then 条件不应被简化为「是」")
        assertTrue(branch.arms[0].condition.contains("startsWith"), "应保留原条件表达式")
    }
}
