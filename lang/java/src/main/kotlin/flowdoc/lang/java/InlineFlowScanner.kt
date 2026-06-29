package flowdoc.lang.java

import flowdoc.core.log.FlowDocLog
import flowdoc.core.model.FlowCase
import flowdoc.core.model.FlowStep
import flowdoc.core.model.FlowStepType
import flowdoc.core.model.SourceLocation
import java.nio.file.Path

private val log = FlowDocLog.getLogger("lang-java/InlineFlowScanner")

/**
 * 扫描 Java 方法体中的内联 `// @flow` 系列注释，生成有序的 [FlowStep] 列表。
 *
 * ### 语法规则：
 * - `// @flow <描述>` — 普通步骤（NORMAL），按出现顺序自动编号
 * - `// @flow.branch <描述>` — 分支/决策步骤（BRANCH），渲染为菱形节点；
 *   若 AST 解析成功，自动关联后续 if/switch 各路径的步骤（见 [AstBranchAnalyzer]）
 * - `// @flow.loop <描述>` — 循环步骤（LOOP），渲染为平行四边形节点；
 *   若 AST 解析成功，自动关联后续 for/while/do 循环体的步骤
 * - `// @flow.catch <描述>` — 异常捕获步骤（CATCH），渲染为捕获样式节点；
 *   若 AST 解析成功，自动关联后续 try-catch 的各路径步骤（try 体/catch 子句/finally）
 * - 上述任意形式均可附加 `[from:Actor]`、`[to:Actor]` 方向标记（用于时序图）
 *
 * ### 结构展开：
 * 遇到 `// @flow.branch/loop/catch` 时，扫描器调用 [AstBranchAnalyzer] 找到紧随其后的
 * 对应语句（5 行容差），将各路径内的 `// @flow` 注释作为 [FlowCase.steps] 填充，
 * 并将路径行范围标记为已处理（跳过主流扫描）。
 * AST 解析失败时降级为普通节点（保持原有行为）。
 */
object InlineFlowScanner {

    /** 匹配 `// @flow <desc>`（无点号限定符，排除 `// @flow.xxx`） */
    private val INLINE_PATTERN = Regex("""^\s*//\s*@flow\s+([^.].*)$""")

    /** 匹配 `// @flow.branch|loop|catch <desc>`，捕获组 1=类型，捕获组 2=描述 */
    private val INLINE_TYPED_PATTERN = Regex(
        """^\s*//\s*@flow\.(branch|loop|catch)\s+(.+)$""", RegexOption.IGNORE_CASE
    )

    /** 匹配 [from:X] / [to:Y] 方向标记 */
    private val DIRECTION_PATTERN = Regex("""\[(from|to):([^\]]+)]""")

    /**
     * 扫描方法体行范围，提取内联 `// @flow` 步骤。
     *
     * 内部先调用 [AstBranchAnalyzer.analyze] 获取结构块上下文；解析失败时降级为纯正则扫描。
     *
     * @param lines    完整文件行列表（0-based 索引）
     * @param startIdx 扫描起始行（0-based，inclusive，通常为方法声明行的下一行）
     * @param endIdx   扫描结束行（0-based，exclusive，通常为方法体右大括号行）
     * @param file     文件路径，用于 [SourceLocation]
     */
    fun scan(lines: List<String>, startIdx: Int, endIdx: Int, file: Path): List<FlowStep> {
        val structureBlocks = try {
            AstBranchAnalyzer.analyze(lines, startIdx, endIdx)
        } catch (e: Exception) {
            log.debug("scan: AstBranchAnalyzer threw ${e.javaClass.simpleName}, falling back to regex-only")
            emptyList()
        }
        return doScan(lines, startIdx, endIdx, file, structureBlocks, topLevel = true)
    }

    /**
     * 核心扫描逻辑，供顶层扫描和路径内递归扫描共用。
     *
     * @param structureBlocks AST 分析结果（分支/循环/捕获块列表）；路径内递归时为空
     * @param topLevel        true = 顶层扫描（使用 skipLineSet 跳过已属于结构路径的行）；
     *                        false = 路径内扫描（行范围已限定，无需 skipLineSet）
     */
    private fun doScan(
        lines: List<String>,
        startIdx: Int,
        endIdx: Int,
        file: Path,
        structureBlocks: List<AstBranchAnalyzer.StructureBlock>,
        topLevel: Boolean
    ): List<FlowStep> {
        val steps       = mutableListOf<FlowStep>()
        var order       = 1
        val limit       = minOf(endIdx, lines.size)
        val skipLineSet = if (topLevel) mutableSetOf<Int>() else null  // 0-based

        // 防御：AstBranchAnalyzer 可能返回越界行范围
        if (startIdx < 0 || startIdx >= limit) return emptyList()

        var idx = startIdx
        while (idx < limit) {
            if (skipLineSet != null && idx in skipLineSet) { idx++; continue }

            val line    = lines[idx]
            val lineNum = idx + 1  // 1-based

            // ── 带类型标记的 @flow.branch / loop / catch ──────────────────────
            val typedMatch = INLINE_TYPED_PATTERN.find(line)
            if (typedMatch != null) {
                val keyword  = typedMatch.groupValues[1].lowercase()
                val stepType = when (keyword) {
                    "branch" -> FlowStepType.BRANCH
                    "loop"   -> FlowStepType.LOOP
                    "catch"  -> FlowStepType.CATCH
                    else     -> FlowStepType.NORMAL
                }
                val rawDesc             = typedMatch.groupValues[2].trim()
                val (cleanDesc, fr, to) = extractDirection(rawDesc)

                if (topLevel) {
                    // 在当前行后 5 行内查找对应的结构块
                    val block = structureBlocks.firstOrNull { b ->
                        b.javaClass == when (stepType) {
                            FlowStepType.BRANCH -> AstBranchAnalyzer.StructureBlock.BranchBlock::class.java
                            FlowStepType.LOOP   -> AstBranchAnalyzer.StructureBlock.LoopBlock::class.java
                            FlowStepType.CATCH  -> AstBranchAnalyzer.StructureBlock.CatchBlock::class.java
                            else                -> null
                        } && b.headerLine in lineNum..(lineNum + 5)
                    }

                    if (block != null) {
                        val cases = block.arms.map { arm ->
                            // 过滤出属于本 arm 范围内的嵌套结构块，传入递归扫描，
                            // 使 arm 内部的 // @flow.branch/catch/loop 也能正确展开。
                            // 例如：try-arm 内有 // @flow.branch → switch，
                            // 若不传入对应的 BranchBlock，switch 的 CODE/PASSWORD 路径
                            // 会退化为顺序步骤而非分支。
                            val armBlocks = structureBlocks.filter {
                                it.headerLine in arm.startLine..arm.endLine
                            }
                            val armSteps = doScan(
                                lines,
                                startIdx = arm.startLine - 1,   // 0-based inclusive
                                endIdx   = arm.endLine,          // 0-based exclusive
                                file     = file,
                                structureBlocks = armBlocks,     // 嵌套结构块（已按 arm 范围过滤）
                                topLevel = true                  // 允许继续展开嵌套分支/捕获/循环
                            )
                            // 将路径行范围标记为已处理（主流扫描跳过）
                            skipLineSet?.addAll((arm.startLine - 1) until arm.endLine)
                            FlowCase(
                                condition = arm.condition,
                                steps = armSteps,
                                converges = arm.converges,
                                isExceptionPath = arm.isExceptionPath,
                                endLine = arm.endLine
                            )
                        }
                        steps.add(FlowStep(
                            order       = order++,
                            description = cleanDesc.ifEmpty { rawDesc },
                            type        = stepType,
                            from        = fr,
                            to          = to,
                            location    = SourceLocation(file, lineNum, 1, lineNum, line.length),
                            cases       = cases
                        ))
                        idx++; continue
                    }
                }

                // 无对应结构块或非顶层 → 普通带类型步骤（降级行为）
                steps.add(FlowStep(
                    order       = order++,
                    description = cleanDesc.ifEmpty { rawDesc },
                    type        = stepType,
                    from        = fr,
                    to          = to,
                    location    = SourceLocation(file, lineNum, 1, lineNum, line.length)
                ))
                idx++; continue
            }

            // ── 普通 @flow <desc> ─────────────────────────────────────────────
            val match = INLINE_PATTERN.find(line)
            if (match != null) {
                val rawDesc             = match.groupValues[1].trim()
                val (cleanDesc, fr, to) = extractDirection(rawDesc)
                steps.add(FlowStep(
                    order       = order++,
                    description = cleanDesc.ifEmpty { rawDesc },
                    type        = FlowStepType.NORMAL,
                    from        = fr,
                    to          = to,
                    location    = SourceLocation(file, lineNum, 1, lineNum, line.length)
                ))
            }

            idx++
        }

        log.debug("doScan: ${steps.size} step(s) in $file lines $startIdx..$endIdx (topLevel=$topLevel)")
        return steps
    }

    /** 从描述文本中提取并移除 [from:X] / [to:Y] 方向标记，返回 (清理后描述, from, to)。 */
    private fun extractDirection(raw: String): Triple<String, String?, String?> {
        var from: String? = null
        var to:   String? = null
        val cleaned = DIRECTION_PATTERN.replace(raw) { mr ->
            when (mr.groupValues[1]) {
                "from" -> from = mr.groupValues[2].trim()
                "to"   -> to   = mr.groupValues[2].trim()
            }
            ""
        }.trim()
        return Triple(cleaned, from, to)
    }
}
