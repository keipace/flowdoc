package flowdoc.core.render

import flowdoc.core.model.*

/**
 * 流程图渲染器，将 [CodeUnit.MethodUnit] 的步骤/错误/子调用渲染为 Mermaid flowchart TD 格式。
 *
 * ### 渲染规则：
 * 1. @flow.step 为主体节点，按 order 顺序连接成链；节点形状由步骤类型决定：
 *    - [FlowStepType.NORMAL]：矩形 `["desc"]`
 *    - [FlowStepType.BRANCH]：菱形 `{"desc"}:::branchNode`（决策/分支）
 *    - [FlowStepType.LOOP]：平行四边形 `[/"desc"/]:::loopNode`（循环）
 *    - [FlowStepType.CATCH]：矩形 `["desc"]:::catchNode`（异常捕获）
 * 2. BRANCH 步骤若含 [FlowStep.cases]（由 AST 解析填充），渲染为真正分叉图：
 *    菱形 → 各路径链 → 汇合到下一步骤（或提前退出节点）
 * 3. @flow.error 生成从最后步骤出发的虚线异常路径
 * 4. @flow.layer / [forcedLayerLabel] 非空时，节点包裹在 Mermaid subgraph 中
 * 5. @flow.call 引用的子流程，根据 [depth] 和 [expandedCallIds] 决定展开方式
 * 6. 步骤内联子调用：步骤行范围内有 @flow 注解的被调用方显示 [+]/[-] 指示符
 */
class FlowchartRenderer : DiagramRenderer {

    override val supportedTypes: Set<DiagramType> = setOf(DiagramType.FLOWCHART)

    override fun render(
        unit: CodeUnit.MethodUnit,
        project: FlowProject,
        depth: Int,
        expandedCallIds: Set<String>,
        implOverrides: Map<String, String>
    ): DiagramOutput {
        val nodeLinks            = mutableMapOf<String, SourceLocation>()
        val callNodeExpansionMap = mutableMapOf<String, String>()
        val multiImplExpMap      = mutableMapOf<String, List<ImplOption>>()
        val sb = StringBuilder()
        sb.appendLine("flowchart TD")

        val annotation = unit.annotations.firstOrNull()
            ?: return emptyDiagram(DiagramType.FLOWCHART)

        var hasErrors   = false
        var hasBranch   = false
        var hasLoop     = false
        var hasCatch    = false
        var hasCallNode = false
        var hasMultiImpl = false

        renderMethod(
            unit, annotation, project, depth, expandedCallIds, implOverrides,
            sb, nodeLinks, callNodeExpansionMap, multiImplExpMap,
            mutableSetOf(), mutableMapOf(),
            onError     = { hasErrors    = true },
            onBranch    = { hasBranch    = true },
            onLoop      = { hasLoop      = true },
            onCatch     = { hasCatch     = true },
            onCallNode  = { hasCallNode  = true },
            onMultiImpl = { hasMultiImpl = true }
        )

        if (hasErrors)    sb.appendLine("    classDef errorNode fill:#ffcccc,stroke:#cc0000")
        if (hasBranch)    sb.appendLine("    classDef branchNode fill:#fff8e1,stroke:#f9a825")
        if (hasLoop)      sb.appendLine("    classDef loopNode fill:#e8f5e9,stroke:#388e3c")
        if (hasCatch)     sb.appendLine("    classDef catchNode fill:#fff3cd,stroke:#e6ac00")
        if (hasCallNode)  sb.appendLine("    classDef callNode fill:#e3f2fd,stroke:#1565c0")
        if (hasMultiImpl) sb.appendLine("    classDef multiImplNode fill:#ede7f6,stroke:#6a1b9a")

        return DiagramOutput(
            type                 = DiagramType.FLOWCHART,
            format               = DiagramFormat.MERMAID,
            content              = sb.toString().trimEnd(),
            nodeLinks            = nodeLinks,
            callNodeExpansionMap = callNodeExpansionMap,
            multiImplExpansionMap = multiImplExpMap
        )
    }

    private data class PendingCallee(
        val stepId: String,
        val unit: CodeUnit.MethodUnit,
        val ann: FlowAnnotation
    )

    /**
     * 一个分支/路径的汇合末端节点，连接到后续步骤时使用。
     *
     * [label] 为可选的汇合边标签：当某条路径为空（如无 `else` 的 `if` 补出的"否"路径、空 case）时，
     * 该路径本身没有任何中间节点，渲染器直接从决策菱形连一条带条件标签（如"否"）的边到后续步骤，
     * 使分支节点呈现完整的两个出口；普通步骤末端的 [label] 为 null，汇合边不带标签。
     */
    private data class MergePoint(val id: String, val label: String? = null)

    /** 连接一个汇合末端到目标节点：[MergePoint.label] 非空时画带标签的边，否则画普通实线。 */
    private fun StringBuilder.appendMerge(indent: String, from: MergePoint, toId: String) {
        if (from.label.isNullOrBlank()) appendLine("$indent${from.id} --> $toId")
        else                            appendLine("$indent${from.id} -->|${edgeLabel(from.label)}| $toId")
    }

    private fun renderMethod(
        unit: CodeUnit.MethodUnit,
        annotation: FlowAnnotation,
        project: FlowProject,
        depth: Int,
        expandedCallIds: Set<String>,
        implOverrides: Map<String, String>,
        sb: StringBuilder,
        nodeLinks: MutableMap<String, SourceLocation>,
        callNodeExpansionMap: MutableMap<String, String>,
        multiImplExpMap: MutableMap<String, List<ImplOption>>,
        visited: MutableSet<String>,
        usedPrefixes: MutableMap<String, String>,
        onError: () -> Unit,
        onBranch: () -> Unit,
        onLoop: () -> Unit,
        onCatch: () -> Unit,
        onCallNode: () -> Unit,
        onMultiImpl: () -> Unit,
        forcedLayerLabel: String? = null
    ) {
        if (annotation.flowId in visited) return
        visited.add(annotation.flowId)

        // 前缀碰撞消解
        val basePrefix = sanitizeMermaidId(annotation.flowId)
        val takenByOther = { p: String -> usedPrefixes.values.any { it == p } && usedPrefixes[annotation.flowId] != p }
        val prefix = if (!takenByOther(basePrefix)) basePrefix else {
            var i = 2
            var c = "${basePrefix}_$i"
            while (takenByOther(c)) { i++; c = "${basePrefix}_$i" }
            c
        }
        usedPrefixes[annotation.flowId] = prefix

        val effectiveLayer = forcedLayerLabel ?: annotation.layer.ifBlank { null }
        if (effectiveLayer != null) {
            sb.appendLine("    subgraph ${prefix}_layer[\"${escapeLabel(effectiveLayer)}\"]")
        }
        val indent = if (effectiveLayer != null) "        " else "    "

        val flowTitle = annotation.summary.ifBlank { unit.name }
        val startId   = "${prefix}_start"
        sb.appendLine("$indent$startId([\"${escapeLabel(flowTitle)}\"])")
        nodeLinks[startId] = unit.location

        val steps          = annotation.steps.sortedBy { it.order }
        var prevId         = startId
        val pendingCallees = mutableListOf<PendingCallee>()
        // 上一个步骤是有 cases 的 BRANCH/CATCH 时，收集所有汇合的最后节点（含可选汇合标签）
        var pendingMergeIds: List<MergePoint>? = null

        for (i in steps.indices) {
            val step         = steps[i]
            val nextStepLine = steps.getOrNull(i + 1)?.location?.startLine
            val stepId       = "${prefix}_step${step.order}"

            // ── 连接入边 ──────────────────────────────────────────────────────
            if (pendingMergeIds != null) {
                pendingMergeIds!!.forEach { sb.appendMerge(indent, it, stepId) }
                pendingMergeIds = null
            } else {
                sb.appendLine("$indent$prevId --> $stepId")
            }
            nodeLinks[stepId] = step.location ?: unit.location

            // ── 渲染节点 ──────────────────────────────────────────────────────
            if (step.type == FlowStepType.BRANCH && step.cases.isNotEmpty()) {
                // AST 分支：菱形 + 各路径链（参见 FlowStepType.BRANCH 语义）
                val label = "\"${step.order}. ${escapeLabel(step.description)}\""
                sb.appendLine("$indent$stepId{$label}:::branchNode")
                onBranch()

                val convergingIds = mutableListOf<MergePoint>()
                // arm 间共享的步骤计数器：try/各分支下的节点连续编号为 父序号.1、父序号.2 ……
                val armCounter = intArrayOf(0)

                for ((caseIdx, case) in step.cases.withIndex()) {
                    val casePfx = "${stepId}_c${caseIdx}"
                    val lastIds = renderArmStepList(
                        case.steps, stepId, case.condition, "-->|", casePfx, indent, case.endLine, startId,
                        unit, project, expandedCallIds, implOverrides,
                        sb, nodeLinks, callNodeExpansionMap, multiImplExpMap, pendingCallees,
                        onBranch, onLoop, onCatch, onCallNode, onMultiImpl,
                        "${step.order}", armCounter
                    )
                    if (case.converges) {
                        convergingIds.addAll(lastIds)
                    } else if (lastIds.isNotEmpty()) {
                        val exitId = "${casePfx}_exit"
                        sb.appendLine("$indent$exitId([\"提前退出\"])")
                        lastIds.forEach { sb.appendMerge(indent, it, exitId) }
                    }
                }

                pendingMergeIds = convergingIds.ifEmpty { null }
                prevId = stepId

            } else if (step.type == FlowStepType.LOOP && step.cases.isNotEmpty()) {
                // AST 循环：平行四边形 + 循环体子链 + 回环虚线箭头
                // 循环头 → 循环体步骤链 → 循环头（继续迭代）；循环头同时连向后续步骤（退出）
                val label = "\"${step.order}. ${escapeLabel(step.description)}\""
                sb.appendLine("$indent$stepId[/$label/]:::loopNode")
                onLoop()

                val body = step.cases.first()  // 循环体只有一条路径
                var prevBodyId = stepId
                for ((bIdx, bs) in body.steps.withIndex()) {
                    val bsId    = "${stepId}_b${bIdx + 1}"
                    // 循环体节点多级序号：循环头序号.体内序号（如 3.1、3.2）
                    val bsLabel = "\"${step.order}.${bIdx + 1}. ${escapeLabel(bs.description)}\""
                    when (bs.type) {
                        FlowStepType.NORMAL -> sb.appendLine("$indent$bsId[$bsLabel]")
                        FlowStepType.BRANCH -> { sb.appendLine("$indent$bsId{$bsLabel}:::branchNode"); onBranch() }
                        FlowStepType.LOOP   -> { sb.appendLine("$indent$bsId[/$bsLabel/]:::loopNode");  onLoop()   }
                        FlowStepType.CATCH  -> { sb.appendLine("$indent$bsId[$bsLabel]:::catchNode");   onCatch()  }
                    }
                    nodeLinks[bsId] = bs.location ?: unit.location
                    // 循环体步骤同样解析子调用/递归（循环内常见递归调用，如复合源递归展开）
                    val bsNextLine = body.steps.getOrNull(bIdx + 1)?.location?.startLine
                        ?: body.endLine?.let { it + 1 }
                    decorateStepCallee(
                        bs, bsId, bsNextLine, startId, indent, unit, project,
                        expandedCallIds, implOverrides, sb,
                        callNodeExpansionMap, multiImplExpMap, pendingCallees, onMultiImpl
                    )
                    if (bIdx == 0) {
                        sb.appendLine("$indent$stepId -->|${edgeLabel(body.condition)}| $bsId")
                    } else {
                        sb.appendLine("$indent$prevBodyId --> $bsId")
                    }
                    prevBodyId = bsId
                }
                // 循环体末尾回指循环头（虚线表示"继续迭代"语义）
                if (body.steps.isNotEmpty()) {
                    sb.appendLine("$indent$prevBodyId -.->|\"继续\"| $stepId")
                }
                // prevId = stepId：循环头到下一步骤的连线代表"退出循环"
                prevId = stepId

            } else if (step.type == FlowStepType.CATCH && step.cases.isNotEmpty()) {
                // AST 捕获：捕获节点 → try 路径（实线）+ catch 路径（虚线）+ finally 路径（实线）
                // 语义：catch 节点代表整个 try-catch 结构，各 arm 展示不同执行路径
                val label = "\"${step.order}. ${escapeLabel(step.description)}\""
                sb.appendLine("$indent$stepId[$label]:::catchNode")
                onCatch()

                val convergingIds = mutableListOf<MergePoint>()
                // arm 间共享的步骤计数器：try/catch/finally 各分支下的节点连续编号
                val armCounter = intArrayOf(0)

                for ((caseIdx, case) in step.cases.withIndex()) {
                    val casePfx = "${stepId}_h${caseIdx}"
                    // isExceptionPath=true（catch 子句）用虚线，try/finally 用实线
                    val arrow = if (case.isExceptionPath) "-.->|" else "-->|"
                    val lastIds = renderArmStepList(
                        case.steps, stepId, case.condition, arrow, casePfx, indent, case.endLine, startId,
                        unit, project, expandedCallIds, implOverrides,
                        sb, nodeLinks, callNodeExpansionMap, multiImplExpMap, pendingCallees,
                        onBranch, onLoop, onCatch, onCallNode, onMultiImpl,
                        "${step.order}", armCounter
                    )
                    if (case.converges) {
                        convergingIds.addAll(lastIds)
                    } else if (lastIds.isNotEmpty()) {
                        val exitId = "${casePfx}_exit"
                        sb.appendLine("$indent$exitId([\"提前退出\"])")
                        lastIds.forEach { sb.appendMerge(indent, it, exitId) }
                    }
                }

                pendingMergeIds = convergingIds.ifEmpty { null }
                prevId = stepId

            } else {
                // 普通步骤（含无 cases 的 BRANCH/LOOP/CATCH）
                val label = "\"${step.order}. ${escapeLabel(step.description)}\""
                when (step.type) {
                    FlowStepType.NORMAL -> sb.appendLine("$indent$stepId[$label]")
                    FlowStepType.BRANCH -> { sb.appendLine("$indent$stepId{$label}:::branchNode"); onBranch() }
                    FlowStepType.LOOP   -> { sb.appendLine("$indent$stepId[/$label/]:::loopNode");  onLoop()   }
                    FlowStepType.CATCH  -> { sb.appendLine("$indent$stepId[$label]:::catchNode");   onCatch()  }
                }
                prevId = stepId
            }

            // 注册可展开节点（普通单实现）/ 多实现待选 / 递归边
            decorateStepCallee(
                step, stepId, nextStepLine, startId, indent, unit, project,
                expandedCallIds, implOverrides, sb,
                callNodeExpansionMap, multiImplExpMap, pendingCallees, onMultiImpl
            )
        }

        // 错误路径
        for (error in annotation.errors) {
            onError()
            val errorId     = "${prefix}_err_${sanitizeMermaidId(error.exceptionType)}"
            val handlingId  = "${errorId}_handle"
            sb.appendLine("$indent$errorId{\"${escapeLabel(error.exceptionType)}\"}:::errorNode")
            sb.appendLine("$indent$prevId -.-> $errorId")
            sb.appendLine("$indent$handlingId[\"${escapeLabel(error.handling)}\"]")
            sb.appendLine("$indent$errorId --> $handlingId")
        }

        // 结束节点
        val endId = "${prefix}_end"
        sb.appendLine("$indent$endId([\"结束\"])")
        if (pendingMergeIds != null && pendingMergeIds!!.isNotEmpty()) {
            pendingMergeIds!!.forEach { sb.appendMerge(indent, it, endId) }
        } else {
            sb.appendLine("$indent$prevId --> $endId")
        }

        if (effectiveLayer != null) sb.appendLine("    end")

        // 步骤内联子调用展开（在 subgraph 外渲染）
        for (pending in pendingCallees) {
            val calleeLayerLabel = pending.ann.summary.ifBlank { pending.unit.name }
            renderMethod(
                pending.unit, pending.ann, project, 0, expandedCallIds, implOverrides,
                sb, nodeLinks, callNodeExpansionMap, multiImplExpMap,
                visited, usedPrefixes,
                onError, onBranch, onLoop, onCatch, onCallNode, onMultiImpl,
                forcedLayerLabel = calleeLayerLabel
            )
            val childPrefix = usedPrefixes[pending.ann.flowId] ?: sanitizeMermaidId(pending.ann.flowId)
            sb.appendLine("    ${pending.stepId} -.->|内部| ${childPrefix}_start")
        }

        // @flow.call 显式子流程
        for (callId in annotation.calls) {
            val callUnit       = findMethodByFlowId(callId, project)
            val callAnnotation = callUnit?.annotations?.firstOrNull { it.flowId == callId }
            val shouldExpand   = depth > 0 || callId in expandedCallIds

            if (shouldExpand && callUnit != null && callAnnotation != null) {
                renderMethod(
                    callUnit, callAnnotation, project, maxOf(0, depth - 1), expandedCallIds, implOverrides,
                    sb, nodeLinks, callNodeExpansionMap, multiImplExpMap,
                    visited, usedPrefixes,
                    onError, onBranch, onLoop, onCatch, onCallNode, onMultiImpl
                )
                val childPrefix = usedPrefixes[callId] ?: sanitizeMermaidId(callId)
                sb.appendLine("    $endId -.->|调用| ${childPrefix}_start")
            } else {
                onCallNode()
                val collapsedId = "${prefix}_call_${sanitizeMermaidId(callId)}"
                val callTitle = when {
                    callAnnotation != null -> callAnnotation.summary.ifBlank { callUnit!!.name }
                    callUnit != null       -> callUnit.name
                    else                   -> callId
                }
                sb.appendLine("    $collapsedId[\"↳ ${escapeLabel(callTitle)}\"]:::callNode")
                sb.appendLine("    $endId -.->|调用| $collapsedId")
                callNodeExpansionMap[collapsedId] = callId
                if (callUnit != null) nodeLinks[collapsedId] = callUnit.location
            }
        }
    }

    /**
     * 渲染 case arm 内部的步骤链，支持嵌套 BRANCH/LOOP/CATCH 递归展开。
     *
     * @param steps      arm 内步骤列表（可为空）
     * @param entryId    arm 入口节点 ID（第一步由此连出）
     * @param entryLabel 第一条入边的标签文本（条件名称）
     * @param entryArrow 第一条入边箭头前缀："-->|" 或 "-.->|"（异常路径）
     * @param pfx        本 arm 的节点 ID 生成前缀
     * @param startId    本流程起点节点 ID，透传给 [decorateStepCallee] 作为递归边目标
     * @param numberPrefix 父节点序号前缀（如 "3"），arm 内步骤据此生成多级序号 `前缀.序号`
     * @param stepCounter  同一结构（branch/catch）下各 arm 间共享的步骤计数器（单元素可变数组），
     *                     使 try/各分支下的节点连续编号（3.1、3.2、3.3 ……）而非各 arm 各自从 1 重新计数
     * @return           末端节点 ID 列表（调用方按 [FlowCase.converges] 决定汇合或生成提前退出节点）
     */
    private fun renderArmStepList(
        steps: List<FlowStep>,
        entryId: String,
        entryLabel: String,
        entryArrow: String,
        pfx: String,
        indent: String,
        armEndLine: Int?,
        startId: String,
        unit: CodeUnit.MethodUnit,
        project: FlowProject,
        expandedCallIds: Set<String>,
        implOverrides: Map<String, String>,
        sb: StringBuilder,
        nodeLinks: MutableMap<String, SourceLocation>,
        callNodeExpansionMap: MutableMap<String, String>,
        multiImplExpMap: MutableMap<String, List<ImplOption>>,
        pendingCallees: MutableList<PendingCallee>,
        onBranch: () -> Unit,
        onLoop: () -> Unit,
        onCatch: () -> Unit,
        onCallNode: () -> Unit,
        onMultiImpl: () -> Unit,
        numberPrefix: String,
        stepCounter: IntArray
    ): List<MergePoint> {
        // 空 arm（如无 else 的 if 补出的"否"路径、空 case）：入口菱形本身即末端，
        // 并把路径条件作为汇合标签，使决策节点连出一条带标签（如"否"）的边到后续步骤。
        if (steps.isEmpty()) return listOf(MergePoint(entryId, entryLabel))

        var prevIds: List<MergePoint> = emptyList()

        for ((csIdx, cs) in steps.withIndex()) {
            val csId    = "${pfx}_s${csIdx + 1}"
            // 多级序号：父序号前缀 + arm 间共享计数器（如 3.1、3.2）
            stepCounter[0] += 1
            val csNum   = "$numberPrefix.${stepCounter[0]}"
            val csLabel = "\"$csNum. ${escapeLabel(cs.description)}\""

            // 渲染节点形状
            when (cs.type) {
                FlowStepType.NORMAL -> sb.appendLine("$indent$csId[$csLabel]")
                FlowStepType.BRANCH -> { sb.appendLine("$indent$csId{$csLabel}:::branchNode"); onBranch() }
                FlowStepType.LOOP   -> { sb.appendLine("$indent$csId[/$csLabel/]:::loopNode");  onLoop()   }
                FlowStepType.CATCH  -> { sb.appendLine("$indent$csId[$csLabel]:::catchNode");   onCatch()  }
            }
            nodeLinks[csId] = cs.location ?: unit.location

            // 叶子步骤的子调用/递归解析（结构化步骤由 decorateStepCallee 内部跳过）。
            // 末尾步骤（无后继）用 armEndLine+1 作为上界，防止 endLine=MAX_VALUE 越界到 arm 之外
            val csNextLine = steps.getOrNull(csIdx + 1)?.location?.startLine
                ?: armEndLine?.let { it + 1 }
            decorateStepCallee(
                cs, csId, csNextLine, startId, indent, unit, project,
                expandedCallIds, implOverrides, sb,
                callNodeExpansionMap, multiImplExpMap, pendingCallees, onMultiImpl
            )

            // 连接入边
            if (csIdx == 0) {
                sb.appendLine("$indent$entryId ${entryArrow}${edgeLabel(entryLabel)}| $csId")
            } else {
                prevIds.forEach { sb.appendMerge(indent, it, csId) }
            }

            // 嵌套展开 → 更新 prevIds
            prevIds = when {
                cs.type == FlowStepType.BRANCH && cs.cases.isNotEmpty() -> {
                    val converging = mutableListOf<MergePoint>()
                    val nestedCounter = intArrayOf(0)
                    for ((ncIdx, nc) in cs.cases.withIndex()) {
                        val ncPfx  = "${csId}_c${ncIdx}"
                        val ncLast = renderArmStepList(
                            nc.steps, csId, nc.condition, "-->|", ncPfx, indent, nc.endLine, startId,
                            unit, project, expandedCallIds, implOverrides,
                            sb, nodeLinks, callNodeExpansionMap, multiImplExpMap, pendingCallees,
                            onBranch, onLoop, onCatch, onCallNode, onMultiImpl,
                            csNum, nestedCounter
                        )
                        if (nc.converges) {
                            converging.addAll(ncLast)
                        } else if (ncLast.isNotEmpty()) {
                            val exitId = "${ncPfx}_exit"
                            sb.appendLine("$indent$exitId([\"提前退出\"])")
                            ncLast.forEach { sb.appendMerge(indent, it, exitId) }
                        }
                    }
                    converging.ifEmpty { listOf(MergePoint(csId)) }
                }
                cs.type == FlowStepType.LOOP && cs.cases.isNotEmpty() -> {
                    val body = cs.cases.first()
                    var prevBodyId = csId
                    for ((bIdx, bs) in body.steps.withIndex()) {
                        val bsId    = "${csId}_b${bIdx + 1}"
                        // 循环体节点多级序号：循环头序号.体内序号（如 3.2.1）
                        val bsLabel = "\"$csNum.${bIdx + 1}. ${escapeLabel(bs.description)}\""
                        when (bs.type) {
                            FlowStepType.NORMAL -> sb.appendLine("$indent$bsId[$bsLabel]")
                            FlowStepType.BRANCH -> { sb.appendLine("$indent$bsId{$bsLabel}:::branchNode"); onBranch() }
                            FlowStepType.LOOP   -> { sb.appendLine("$indent$bsId[/$bsLabel/]:::loopNode");  onLoop()   }
                            FlowStepType.CATCH  -> { sb.appendLine("$indent$bsId[$bsLabel]:::catchNode");   onCatch()  }
                        }
                        nodeLinks[bsId] = bs.location ?: unit.location
                        val bsNextLine = body.steps.getOrNull(bIdx + 1)?.location?.startLine
                            ?: body.endLine?.let { it + 1 }
                        decorateStepCallee(
                            bs, bsId, bsNextLine, startId, indent, unit, project,
                            expandedCallIds, implOverrides, sb,
                            callNodeExpansionMap, multiImplExpMap, pendingCallees, onMultiImpl
                        )
                        if (bIdx == 0) sb.appendLine("$indent$csId -->|${edgeLabel(body.condition)}| $bsId")
                        else           sb.appendLine("$indent$prevBodyId --> $bsId")
                        prevBodyId = bsId
                    }
                    if (body.steps.isNotEmpty()) sb.appendLine("$indent$prevBodyId -.->|\"继续\"| $csId")
                    listOf(MergePoint(csId))
                }
                cs.type == FlowStepType.CATCH && cs.cases.isNotEmpty() -> {
                    val converging = mutableListOf<MergePoint>()
                    val nestedCounter = intArrayOf(0)
                    for ((ncIdx, nc) in cs.cases.withIndex()) {
                        val ncPfx   = "${csId}_h${ncIdx}"
                        val ncArrow = if (nc.isExceptionPath) "-.->|" else "-->|"
                        val ncLast  = renderArmStepList(
                            nc.steps, csId, nc.condition, ncArrow, ncPfx, indent, nc.endLine, startId,
                            unit, project, expandedCallIds, implOverrides,
                            sb, nodeLinks, callNodeExpansionMap, multiImplExpMap, pendingCallees,
                            onBranch, onLoop, onCatch, onCallNode, onMultiImpl,
                            csNum, nestedCounter
                        )
                        if (nc.converges) {
                            converging.addAll(ncLast)
                        } else if (ncLast.isNotEmpty()) {
                            val exitId = "${ncPfx}_exit"
                            sb.appendLine("$indent$exitId([\"提前退出\"])")
                            ncLast.forEach { sb.appendMerge(indent, it, exitId) }
                        }
                    }
                    converging.ifEmpty { listOf(MergePoint(csId)) }
                }
                else -> listOf(MergePoint(csId))
            }
        }

        return prevIds
    }

    /**
     * 解析步骤行范围内的被调用方，并装饰已渲染的步骤节点 [nodeId]：
     * - [CalleeResolution.Single]：注册为可展开节点（若已在 [expandedCallIds] 中则加入 [pendingCallees] 待渲染子图）
     * - [CalleeResolution.Multi]：标记为多实现待选节点，写入 [multiImplExpMap]
     * - [CalleeResolution.Recursive]：绘制一条回到本流程起点 [startId] 的虚线边，直观表达递归调用
     *
     * 结构化步骤（含 cases 的 BRANCH/LOOP）的行范围覆盖整个代码块，若按整块解析会误把
     * 块体内部的调用关联到决策/循环节点本身。因此对结构化 BRANCH/LOOP 仅解析**决策条件区**
     * （[FlowStep] 行到块内第一个标注步骤行之间，即 `if (...)` / `while (...)` 的条件表达式）中的调用，
     * 使「条件依据的方法」（如 `if (authRuleService.isWhitelisted(path))` 中的 isWhitelisted）
     * 可在决策节点上展开；块体内部调用仍由各 arm 的步骤各自处理。
     * CATCH（try 无条件表达式）不在决策节点上解析调用。
     *
     * 该方法统一了主步骤链、分支/捕获 arm、循环体三处的子调用/递归装饰逻辑，避免重复实现。
     *
     * @param nextLine 下一步骤起始行（界定本步骤调用搜索上界）；末尾步骤由调用方传入 armEndLine+1
     * @param startId  本流程起点节点 ID，作为递归边的目标
     * @param indent   当前缩进（subgraph 内多两级）
     */
    private fun decorateStepCallee(
        step: FlowStep,
        nodeId: String,
        nextLine: Int?,
        startId: String,
        indent: String,
        unit: CodeUnit.MethodUnit,
        project: FlowProject,
        expandedCallIds: Set<String>,
        implOverrides: Map<String, String>,
        sb: StringBuilder,
        callNodeExpansionMap: MutableMap<String, String>,
        multiImplExpMap: MutableMap<String, List<ImplOption>>,
        pendingCallees: MutableList<PendingCallee>,
        onMultiImpl: () -> Unit
    ) {
        val calleeRes = if (step.cases.isNotEmpty()) {
            // 结构化步骤：仅解析"决策条件区"的调用并关联到决策节点；CATCH 无条件表达式，跳过。
            if (step.type == FlowStepType.CATCH) return
            val stepLine = step.location?.startLine ?: return
            // 条件区上界：块内第一个标注步骤行（其之前即条件表达式区）；无标注步骤时退回紧邻 2 行
            val firstArmStepLine = step.cases
                .flatMap { it.steps }
                .mapNotNull { it.location?.startLine }
                .filter { it > stepLine }
                .minOrNull()
            resolveCalleeForStep(step, firstArmStepLine ?: (stepLine + 2), unit, project, nodeId, implOverrides)
        } else {
            resolveCalleeForStep(step, nextLine, unit, project, nodeId, implOverrides)
        }
        when (calleeRes) {
            is CalleeResolution.Single -> {
                callNodeExpansionMap[nodeId] = nodeId
                if (nodeId in expandedCallIds) {
                    pendingCallees.add(PendingCallee(nodeId, calleeRes.unit, calleeRes.ann))
                }
            }
            is CalleeResolution.Multi -> {
                sb.appendLine("$indent$nodeId:::multiImplNode")
                multiImplExpMap[nodeId] = calleeRes.options
                onMultiImpl()
            }
            is CalleeResolution.MultiSelected -> {
                // 既登记为可展开（展开选定实现），又保留候选到 multiImplExpMap（供右键重新选择）。
                // 不加 multiImplNode 紫色样式——节点已是选定状态，按可展开节点（蓝色）呈现。
                callNodeExpansionMap[nodeId] = nodeId
                multiImplExpMap[nodeId] = calleeRes.options
                if (nodeId in expandedCallIds) {
                    pendingCallees.add(PendingCallee(nodeId, calleeRes.unit, calleeRes.ann))
                }
            }
            CalleeResolution.Recursive ->
                sb.appendLine("$indent$nodeId -.->|递归| $startId")
            null -> Unit
        }
    }

    /** 被调用方解析结果：单实现、多实现待选、多实现已选或自递归调用。 */
    private sealed interface CalleeResolution {
        data class Single(val unit: CodeUnit.MethodUnit, val ann: FlowAnnotation) : CalleeResolution
        data class Multi(val options: List<ImplOption>) : CalleeResolution
        /**
         * 多实现且用户已选定其一：以选定实现（[unit]/[ann]）展开，同时保留全部候选 [options]，
         * 使节点仍可重新选择其他实现（应对误选、配置变更等）。
         */
        data class MultiSelected(
            val unit: CodeUnit.MethodUnit,
            val ann: FlowAnnotation,
            val options: List<ImplOption>
        ) : CalleeResolution
        /** 方法调用自身（递归），渲染为回到本流程起点的虚线边，避免无限展开 */
        data object Recursive : CalleeResolution
    }

    /**
     * 解析指定步骤行范围内的被调用方，返回单一实现或多实现候选列表。
     *
     * [implOverrides] 的处理后置到候选解析之后：仅当解析结果为多实现（[CalleeResolution.Multi]）
     * 且用户已选定其一时，返回 [CalleeResolution.MultiSelected]——以选定实现展开但保留全部候选，
     * 使节点可重新选择其他实现（应对误选/配置变更）。这样选定实现不会让节点退化为不可重选的单实现。
     *
     * project.units 已直接包含 MethodUnit（由 FlowServiceImpl 在 parseProject 时分别存入），
     * 直接 filterIsInstance 即可，无需 flatten（flatten 会导致 ClassUnit 内嵌方法被重复计数）。
     */
    private fun resolveCalleeForStep(
        step: FlowStep,
        nextStepLine: Int?,
        unit: CodeUnit.MethodUnit,
        project: FlowProject,
        stepId: String,
        implOverrides: Map<String, String>
    ): CalleeResolution? {
        val stepLine = step.location?.startLine ?: return null
        val endLine  = if (nextStepLine != null) nextStepLine - 1 else Int.MAX_VALUE

        val callsInRange = unit.callEdges.filter { it.location.startLine in stepLine..endLine }
        if (callsInRange.isEmpty()) return null

        val allMethods = project.units.values.filterIsInstance<CodeUnit.MethodUnit>()
        for (edge in callsInRange) {
            val methodName   = edge.callee.substringAfterLast('.')
            // edge.callee 格式为 "receiver.methodName"（跨类调用）或裸 "methodName"（无接收者本地调用）
            val receiverName = edge.callee.substringBeforeLast('.').let {
                if (it == edge.callee) null else it   // 无 "." 说明无接收者，视为 null
            }

            // 自递归：无接收者（或 this. 接收者）且方法名与当前方法相同 → 调用自身。
            // 必须先于下面的"排除自身"判断，否则递归调用会被一并过滤掉。
            if ((receiverName == null || receiverName == "this") && methodName == unit.name) {
                return CalleeResolution.Recursive
            }

            // 排除自身（如 Controller 与 Service 都叫 sendSmsCode 会导致自引用）
            var candidates = allMethods.filter { m ->
                m.name == methodName && m.annotations.isNotEmpty() && m.id != unit.id
            }
            if (candidates.isEmpty()) continue

            // 有接收者时用接收者名称推断目标类，过滤掉类名不匹配的候选，避免同名误判。
            // 规则：receiver 首字母大写 → 期望类名（tokenService → TokenService）；
            // 匹配策略（兼容常见命名惯例）：
            //   相等              TokenService     == TokenService
            //   startsWith 前缀  TokenService     -> TokenServiceImpl（实现类加 Impl 后缀）
            //   endsWith   后缀  PermissionService <- InternalPermissionService（实现类加 Internal 前缀）
            //   期望名是类名前缀   SomeService      <- SomeServiceV2（类名有版本后缀）
            if (receiverName != null) {
                val expectedClass = receiverName.replaceFirstChar { it.uppercaseChar() }
                val filtered = candidates.filter { m ->
                    val className = m.id.substringBeforeLast('.').substringAfterLast('.')
                    // 候选类是否实现/继承了期望类型（接收者为接口类型变量时，实现类名常与接口名
                    // 无字符串包含关系，如 payService(PayService) → AlipayServiceImpl，
                    // 须经 interfaces/superClass 识别，否则实现类会被误过滤、退化为单实现）。
                    val implementsExpected = (project.units[m.id.substringBeforeLast('.')] as? CodeUnit.ClassUnit)
                        ?.let { expectedClass in it.interfaces || it.superClass == expectedClass } ?: false
                    className == expectedClass
                        || className.startsWith(expectedClass)
                        || className.endsWith(expectedClass)
                        || expectedClass.startsWith(className)
                        || implementsExpected
                }
                // 无类名匹配的候选 → 接收者与所有候选均不对应，跳过此调用
                if (filtered.isEmpty()) continue
                candidates = filtered
            } else {
                // 无接收者本地调用（裸方法名）：优先匹配同一声明类内的同名方法。
                // 不同类常有同名方法（如 ApiRuleService 与 AuthRuleService 各自的 loadFromRedis），
                // 若不限定声明类，resolveCalleeOrMulti 会取首个候选而误展开另一个类的子图。
                // 同类无匹配时（如静态导入、继承自父类的方法）保留全部候选，维持原跨类查找行为。
                val ownerClass = unit.id.substringBeforeLast('.')
                val sameClass  = candidates.filter { it.id.substringBeforeLast('.') == ownerClass }
                if (sameClass.isNotEmpty()) candidates = sameClass
            }

            val result = resolveCalleeOrMulti(candidates, project)
            // 多实现且用户已选定其一：以选定实现展开，同时保留候选供重新选择。
            // 选定的 flowId 失效（如配置/代码变更后候选已不含它）时回退为 Multi，让用户重新选。
            val overrideFlowId = implOverrides[stepId]
            if (result is CalleeResolution.Multi && overrideFlowId != null) {
                val selUnit = findMethodByFlowId(overrideFlowId, project)
                    ?: allMethods.firstOrNull { m -> m.annotations.any { it.flowId == overrideFlowId } }
                val selAnn  = selUnit?.annotations?.firstOrNull { it.flowId == overrideFlowId }
                if (selUnit != null && selAnn != null) {
                    return CalleeResolution.MultiSelected(selUnit, selAnn, result.options)
                }
            }
            return result
        }
        return null
    }

    /**
     * 在同名候选中判断接口/实现关系，返回单一解析结果或多实现候选列表。
     *
     * - 仅 1 个候选 → [CalleeResolution.Single]
     * - 1 个实现类候选 → [CalleeResolution.Single]（该实现类）
     * - 多个实现类候选 → [CalleeResolution.Multi]（让用户在 UI 选择）
     * - 候选间无接口/实现关系，但共享同一接口（接口方法无注解时常见）→ [CalleeResolution.Multi]
     * - 候选间既无接口/实现关系也无共同接口（真正无关的同名方法）→ 取首个，保持既有行为
     */
    private fun resolveCalleeOrMulti(
        candidates: List<CodeUnit.MethodUnit>,
        project: FlowProject
    ): CalleeResolution {
        if (candidates.size == 1) {
            val m = candidates.first()
            return CalleeResolution.Single(m, m.annotations.first())
        }

        fun classOf(m: CodeUnit.MethodUnit): CodeUnit.ClassUnit? =
            project.units[m.id.substringBeforeLast('.')] as? CodeUnit.ClassUnit

        fun overrides(impl: CodeUnit.MethodUnit, iface: CodeUnit.MethodUnit): Boolean {
            val ifaceClass = classOf(iface) ?: return false
            val implClass  = classOf(impl)  ?: return false
            val ifaceName  = ifaceClass.name
            return ifaceName in implClass.interfaces || implClass.superClass == ifaceName
        }

        fun toImplOptions(methods: List<CodeUnit.MethodUnit>): List<ImplOption> =
            methods.map { m ->
                val simpleClass = m.id.substringBeforeLast('.').substringAfterLast('.')
                ImplOption(displayName = "$simpleClass#${m.name}", flowId = m.annotations.first().flowId)
            }

        val implCandidates = candidates.filter { impl ->
            candidates.any { iface -> iface !== impl && overrides(impl, iface) }
        }

        return when (implCandidates.size) {
            0 -> {
                // 候选间无显式接口/实现关系——常见于接口方法本身无 @flow 注解（未进入候选），
                // 仅剩多个平行实现类。此时若这些候选类共享同一接口（interfaces 交集非空），
                // 说明它们是同一接口的多个实现（如 SmsProvider 的 Aliyun/Mock 实现），
                // 应让用户在 UI 选择具体实现；否则视为无关同名方法，取首个保持既有行为。
                val classes = candidates.mapNotNull { classOf(it) }
                val commonInterfaces =
                    if (classes.size == candidates.size && classes.isNotEmpty())
                        classes.map { it.interfaces.toSet() }.reduce { a, b -> a intersect b }
                    else emptySet()
                if (commonInterfaces.isNotEmpty()) CalleeResolution.Multi(toImplOptions(candidates))
                else CalleeResolution.Single(candidates.first(), candidates.first().annotations.first())
            }
            1 -> CalleeResolution.Single(implCandidates.first(), implCandidates.first().annotations.first())
            else -> CalleeResolution.Multi(toImplOptions(implCandidates))
        }
    }

    /**
     * 按 flowId 在项目中定位 MethodUnit。
     * 优先经由 index.byFlowIdToUnitId O(1) 查找，避免全量 flatten。
     */
    private fun findMethodByFlowId(flowId: String, project: FlowProject): CodeUnit.MethodUnit? {
        val unitId = project.index.byFlowIdToUnitId[flowId]
            ?: return null
        return project.units[unitId] as? CodeUnit.MethodUnit
    }

    private fun escapeLabel(text: String): String =
        // | 是 Mermaid 边标签定界符（-->|label|），出现在标签文本中会提前截断标签导致解析报错；
        // 替换为 " or "（语义：逻辑或，适用于 multi-catch / switch 多标签等场景）。
        text.replace("\"", "#quot;").replace("|", " or ").replace("\n", " ").trim()

    /**
     * 生成 Mermaid 边标签内容（含外层引号），用于 `-->|...|` 语法。
     *
     * 边标签文本常来自源码条件表达式（如 `fresh.isEmpty()`、`cached != null && !cached.isEmpty()`），
     * 其中的 `(` `)` `{` `}` `[` 等字符在**无引号**边标签中会被 Mermaid 词法器当作节点形状定界符，
     * 触发 `Expecting ... got 'PS'`（PS = Paren Start）解析错误。
     * 用引号包裹整段标签即可让这些字符被当作普通文本，与节点标签 `["..."]` 的处理方式保持一致。
     */
    private fun edgeLabel(text: String): String = "\"${escapeLabel(text)}\""

    private fun emptyDiagram(type: DiagramType) = DiagramOutput(
        type      = type,
        format    = DiagramFormat.MERMAID,
        content   = "flowchart TD\n    empty[无流程步骤]",
        nodeLinks = emptyMap()
    )
}
