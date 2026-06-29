package flowdoc.lang.java

import com.github.javaparser.JavaParser as JpParser
import com.github.javaparser.ParserConfiguration
import com.github.javaparser.ast.stmt.*
import flowdoc.core.log.FlowDocLog

private val log = FlowDocLog.getLogger("lang-java/AstBranchAnalyzer")

/**
 * 基于 JavaParser AST 分析 Java 方法体中的分支/循环/异常捕获结构。
 *
 * 返回各类结构块（[StructureBlock] 子类）的各路径（[BranchArm]）在源文件中的行范围，
 * 供 [InlineFlowScanner] 将 `// @flow` 注释按所属路径分组，生成真正的分叉/循环/捕获子图。
 *
 * ### 支持的结构类型
 * - [StructureBlock.BranchBlock]：`if`/`switch`，对应 `// @flow.branch`
 * - [StructureBlock.LoopBlock]：`for`/`for-each`/`while`/`do-while`，对应 `// @flow.loop`
 * - [StructureBlock.CatchBlock]：`try-catch`，对应 `// @flow.catch`
 *
 * ### 实现原理
 * 将方法体行包裹在虚拟类中（2 行头），用 JavaParser 解析后遍历 AST，
 * 将行号从虚拟文件坐标换算回原文件坐标（offset = startIdx - 2）。
 */
internal object AstBranchAnalyzer {

    /**
     * 一条结构路径（if/switch 的一个 case、循环体、catch 子句）的描述。
     *
     * @param condition 路径条件标签（如 "x > 0"、"catch IOException"、"循环体"）
     * @param startLine 路径起始行，1-based，原文件坐标
     * @param endLine   路径结束行，1-based，原文件坐标，inclusive
     * @param converges true = 路径末尾汇回主流程；false = 路径以 return/throw 提前退出
     * @param isExceptionPath true = 异常路径（catch 子句），渲染时用虚线箭头
     */
    data class BranchArm(
        val condition: String,
        val startLine: Int,
        val endLine: Int,
        val converges: Boolean,
        val isExceptionPath: Boolean = false
    )

    /**
     * 代码结构块，表示 if/switch/loop/try-catch 的完整结构。
     *
     * [headerLine] 为关键字所在行（1-based，原文件坐标），
     * 供 [InlineFlowScanner] 查找当前注解行附近的对应结构。
     */
    sealed class StructureBlock {
        abstract val headerLine: Int
        abstract val arms: List<BranchArm>

        /** if / switch 分支结构（对应 `// @flow.branch`） */
        data class BranchBlock(
            override val headerLine: Int,
            override val arms: List<BranchArm>
        ) : StructureBlock()

        /** for / while / do-while 循环结构（对应 `// @flow.loop`），arms 通常只有一个"循环体"路径 */
        data class LoopBlock(
            override val headerLine: Int,
            override val arms: List<BranchArm>
        ) : StructureBlock()

        /**
         * try-catch 结构（对应 `// @flow.catch`）。
         * arms 包含：
         * - "try" arm（isExceptionPath=false）：try 块内的正常执行步骤
         * - 每个 "catch XxxException" arm（isExceptionPath=true）：对应异常处理步骤
         * - 可选 "finally" arm（isExceptionPath=false）：finally 块步骤
         */
        data class CatchBlock(
            override val headerLine: Int,
            override val arms: List<BranchArm>
        ) : StructureBlock()
    }

    /**
     * 分析方法体，返回其中所有结构块（分支/循环/捕获），按 [StructureBlock.headerLine] 升序排列。
     *
     * @param lines    完整文件行列表（0-based 索引）
     * @param startIdx 方法体起始行索引（0-based，inclusive）
     * @param endIdx   方法体结束行索引（0-based，exclusive）
     * @return 结构块列表；解析失败时返回空列表（不抛异常）
     */
    fun analyze(lines: List<String>, startIdx: Int, endIdx: Int): List<StructureBlock> {
        val bodyLines = lines.subList(startIdx, minOf(endIdx, lines.size))
        if (bodyLines.isEmpty()) return emptyList()

        // 虚拟文件行号 → 原文件行号：虚拟行 3 = 原文件 startIdx+1（1-based）
        // 虚拟文件结构：行1=class __D__ {，行2=void __m__() {，行3+=方法体
        val lineOffset = startIdx - 2

        val dummySource = buildString {
            appendLine("class __D__ {")
            appendLine("void __m__() {")
            bodyLines.forEach { appendLine(it) }
            appendLine("}")
            appendLine("}")
        }

        return try {
            val config = ParserConfiguration().apply {
                setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_17)
            }
            val result = JpParser(config).parse(dummySource)
            if (!result.isSuccessful) {
                log.debug("analyze: parse unsuccessful (startIdx=$startIdx)")
                return emptyList()
            }
            val cu = result.result.get()
            val blocks = mutableListOf<StructureBlock>()

            // ── 分支结构 ──
            cu.findAll(SwitchStmt::class.java).forEach { sw ->
                processSwitchStmt(sw, lineOffset)?.let { blocks.add(it) }
            }
            // 只取顶层 IfStmt（父节点不是 IfStmt，避免 else-if 链被重复处理）
            cu.findAll(IfStmt::class.java)
                .filter { it.parentNode.map { p -> p !is IfStmt }.orElse(true) }
                .forEach { ifStmt -> processIfStmt(ifStmt, lineOffset)?.let { blocks.add(it) } }

            // ── 循环结构 ──
            cu.findAll(ForStmt::class.java)
                .forEach { s -> processLoopStmt(s.body, s.begin.map { it.line }.orElse(-1), "for", lineOffset)?.let { blocks.add(it) } }
            cu.findAll(ForEachStmt::class.java)
                .forEach { s -> processLoopStmt(s.body, s.begin.map { it.line }.orElse(-1),
                    "${s.variable} : ${s.iterable}", lineOffset)?.let { blocks.add(it) } }
            cu.findAll(WhileStmt::class.java)
                .forEach { s -> processLoopStmt(s.body, s.begin.map { it.line }.orElse(-1),
                    s.condition.toString().take(40), lineOffset)?.let { blocks.add(it) } }
            cu.findAll(DoStmt::class.java)
                .forEach { s -> processLoopStmt(s.body, s.begin.map { it.line }.orElse(-1),
                    s.condition.toString().take(40), lineOffset)?.let { blocks.add(it) } }

            // ── 异常捕获结构 ──
            cu.findAll(TryStmt::class.java)
                .forEach { s -> processTryStmt(s, lineOffset)?.let { blocks.add(it) } }

            blocks.sortedBy { it.headerLine }
                .also { log.debug("analyze: found ${it.size} structure block(s) at startIdx=$startIdx") }
        } catch (e: Exception) {
            log.debug("analyze: exception at startIdx=$startIdx — ${e.message}")
            emptyList()
        }
    }

    // ── 分支（if/switch） ──────────────────────────────────────────────────────

    private fun processSwitchStmt(sw: SwitchStmt, lineOffset: Int): StructureBlock.BranchBlock? {
        val headerLine = sw.begin.map { it.line + lineOffset }.orElse(-1)
        if (headerLine < 1) return null

        val arms = sw.entries.mapNotNull { entry ->
            val start = entry.begin.map { it.line + lineOffset }.orElse(-1)
            val end   = entry.end.map   { it.line + lineOffset }.orElse(-1)
            if (start < 1 || end < 1) return@mapNotNull null

            val condition = if (entry.labels.isEmpty()) "default"
                            else entry.labels.joinToString(", ") { it.toString() }
            val converges = entry.statements.none { it.endsWithEarlyExit() }
            BranchArm(condition = condition, startLine = start, endLine = end, converges = converges)
        }

        return if (arms.isEmpty()) null else StructureBlock.BranchBlock(headerLine, arms)
    }

    private fun processIfStmt(ifStmt: IfStmt, lineOffset: Int): StructureBlock.BranchBlock? {
        val headerLine = ifStmt.begin.map { it.line + lineOffset }.orElse(-1)
        if (headerLine < 1) return null

        val arms = mutableListOf<BranchArm>()

        // then 分支
        ifStmt.thenStmt.let { then ->
            val s = then.begin.map { it.line + lineOffset }.orElse(-1)
            val e = then.end.map   { it.line + lineOffset }.orElse(-1)
            if (s >= 1 && e >= 1) {
                arms.add(BranchArm(ifStmt.condition.toString(), s, e, !then.endsWithEarlyExit()))
            }
        }

        // else / else-if 链
        var elseOpt = ifStmt.elseStmt
        var hasElse   = false   // 是否存在最终的纯 else（非 else-if）
        var hasElseIf = false   // 是否存在 else-if（即多路分支，而非简单二元判断）
        while (elseOpt.isPresent) {
            when (val elseNode = elseOpt.get()) {
                is IfStmt -> {
                    hasElseIf = true
                    val s = elseNode.thenStmt.begin.map { it.line + lineOffset }.orElse(-1)
                    val e = elseNode.thenStmt.end.map   { it.line + lineOffset }.orElse(-1)
                    if (s >= 1 && e >= 1) {
                        arms.add(BranchArm("else if (${elseNode.condition})", s, e, !elseNode.thenStmt.endsWithEarlyExit()))
                    }
                    elseOpt = elseNode.elseStmt
                }
                else -> {
                    val s = elseNode.begin.map { it.line + lineOffset }.orElse(-1)
                    val e = elseNode.end.map   { it.line + lineOffset }.orElse(-1)
                    if (s >= 1 && e >= 1) {
                        arms.add(BranchArm("else", s, e, !elseNode.endsWithEarlyExit()))
                    }
                    hasElse = true
                    break
                }
            }
        }

        // 二元判断（仅 then + 可选纯 else，无 else-if）：统一用"是/否"边标签。
        // 决策菱形已显示 @flow.branch 的中文描述，条件表达式作为边标签是冗余的，
        // 一律以"是/否"呈现更简洁、符合流程图惯例（else-if 多路链除外，需保留各分支条件以区分）。
        val isBinary = !hasElseIf
        if (isBinary && arms.isNotEmpty()) {
            arms[0] = arms[0].copy(condition = "是")
            // 显式 else 改"否"以与"是"对称（隐式 else 在下方补充时本就是"否"）
            val elseIdx = arms.indexOfFirst { it.condition == "else" }
            if (elseIdx >= 0) arms[elseIdx] = arms[elseIdx].copy(condition = "否")
        }

        // 无最终 else 的 if / else-if 链：补一条隐式"否"路径，使分支节点呈现完整的两个（或多个）出口——
        // 所有条件都不满足时直接汇合到后续步骤。空路径（startLine/endLine = -1），
        // InlineFlowScanner 据此扫描不到任何步骤，渲染器在汇合边上标注"否"。
        if (!hasElse && arms.isNotEmpty()) {
            arms.add(BranchArm(condition = "否", startLine = -1, endLine = -1, converges = true))
        }

        return if (arms.isEmpty()) null else StructureBlock.BranchBlock(headerLine, arms)
    }

    // ── 循环（for / while / do-while） ────────────────────────────────────────

    /**
     * 将任意循环结构转为 [StructureBlock.LoopBlock]（单一"循环体"路径）。
     *
     * @param body        循环体 Statement（通常是 BlockStmt）
     * @param rawLine     循环关键字在虚拟文件中的行号（JavaParser 返回值，未加 offset）
     * @param condition   循环条件的简短描述，显示为 arm 的 condition 标签
     * @param lineOffset  虚拟文件行号 → 原文件行号的偏移量
     */
    private fun processLoopStmt(
        body: Statement,
        rawLine: Int,
        condition: String,
        lineOffset: Int
    ): StructureBlock.LoopBlock? {
        val headerLine = rawLine + lineOffset
        if (headerLine < 1) return null

        val bodyStart = body.begin.map { it.line + lineOffset }.orElse(-1)
        val bodyEnd   = body.end.map   { it.line + lineOffset }.orElse(-1)
        if (bodyStart < 1 || bodyEnd < 1) return null

        // 循环体视为"可汇合"（converges=true）：循环体总会执行完再回到循环头
        val arm = BranchArm(
            condition = "循环体${if (condition.isNotBlank()) "（$condition）" else ""}",
            startLine = bodyStart,
            endLine   = bodyEnd,
            converges = true
        )
        return StructureBlock.LoopBlock(headerLine, listOf(arm))
    }

    // ── 异常捕获（try-catch） ─────────────────────────────────────────────────

    /**
     * 将 `TryStmt` 转为 [StructureBlock.CatchBlock]。
     *
     * arms 组成：
     * 1. "try" arm（try 块体，isExceptionPath=false，正常路径）
     * 2. 每个 "catch XxxException" arm（isExceptionPath=true，异常路径）
     * 3. 可选 "finally" arm（isExceptionPath=false，总会执行）
     */
    private fun processTryStmt(tryStmt: TryStmt, lineOffset: Int): StructureBlock.CatchBlock? {
        val headerLine = tryStmt.begin.map { it.line + lineOffset }.orElse(-1)
        if (headerLine < 1) return null

        val arms = mutableListOf<BranchArm>()

        // try 块体（正常执行路径）
        val tryBlock = tryStmt.tryBlock
        val tryStart = tryBlock.begin.map { it.line + lineOffset }.orElse(-1)
        val tryEnd   = tryBlock.end.map   { it.line + lineOffset }.orElse(-1)
        if (tryStart >= 1 && tryEnd >= 1) {
            arms.add(BranchArm(
                condition = "try",
                startLine = tryStart,
                endLine   = tryEnd,
                converges = !tryBlock.endsWithEarlyExit(),
                isExceptionPath = false
            ))
        }

        // 各 catch 子句（异常处理路径）
        for (clause in tryStmt.catchClauses) {
            val clauseStart = clause.body.begin.map { it.line + lineOffset }.orElse(-1)
            val clauseEnd   = clause.body.end.map   { it.line + lineOffset }.orElse(-1)
            if (clauseStart < 1 || clauseEnd < 1) continue

            // multi-catch 的类型用 " | " 分隔（如 "AuthException | VerifyCodeException"）。
            // Mermaid 边标签 -.->|label| 以 | 作为定界符，标签内的 | 会提前结束标签导致解析报错。
            // 将 " | " 替换为 " or " — 语义等价（multi-catch 表示"任意一个"的逻辑或），避免 Mermaid 解析错误。
            val exType = clause.parameter.typeAsString.replace(" | ", " or ")
            arms.add(BranchArm(
                condition = "catch $exType",
                startLine = clauseStart,
                endLine   = clauseEnd,
                converges = !clause.body.endsWithEarlyExit(),
                isExceptionPath = true
            ))
        }

        // finally 块（若存在）
        tryStmt.finallyBlock.ifPresent { fin ->
            val finStart = fin.begin.map { it.line + lineOffset }.orElse(-1)
            val finEnd   = fin.end.map   { it.line + lineOffset }.orElse(-1)
            if (finStart >= 1 && finEnd >= 1) {
                arms.add(BranchArm(
                    condition = "finally",
                    startLine = finStart,
                    endLine   = finEnd,
                    converges = !fin.endsWithEarlyExit(),
                    isExceptionPath = false
                ))
            }
        }

        return if (arms.isEmpty()) null else StructureBlock.CatchBlock(headerLine, arms)
    }

    // ── 工具 ──────────────────────────────────────────────────────────────────

    /** 判断语句（或语句块）是否以 return/throw 结束（提前退出，不汇回后续流程）。 */
    private fun Statement.endsWithEarlyExit(): Boolean {
        val last = when (this) {
            is BlockStmt -> this.statements.lastOrNull() ?: return false
            else         -> this
        }
        return last is ReturnStmt || last is ThrowStmt
    }
}
