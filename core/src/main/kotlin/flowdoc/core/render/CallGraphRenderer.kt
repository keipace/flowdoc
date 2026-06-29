package flowdoc.core.render

import flowdoc.core.model.*

/**
 * 调用图渲染器，将方法间的 [CallEdge] 关系渲染为 Mermaid flowchart LR 格式。
 *
 * ### 与 FlowchartRenderer 的区别：
 * - FlowchartRenderer：展示单个方法的执行步骤（纵向，Top→Down）
 * - CallGraphRenderer：展示方法间的调用关系（横向，Left→Right）
 *
 * ### 适合场景：
 * 查看"谁调用了谁"，理解系统的调用链路，排查循环依赖。
 *
 * ### 循环调用处理：
 * 使用 visited 集合记录已渲染的方法 ID，防止 A→B→A 的循环调用
 * 导致无限递归堆栈溢出。
 */
class CallGraphRenderer : DiagramRenderer {

    override val supportedTypes: Set<DiagramType> = setOf(DiagramType.CALL_GRAPH)

    /**
     * 渲染调用图。
     *
     * @param unit 起始方法（作为调用图的根节点）
     * @param project 当前项目（用于按 ID 查找 callee 的 MethodUnit）
     * @param depth 向下展开的最大层数，0 表示只显示根节点本身
     * @param expandedCallIds 手动展开集合（调用图渲染忽略此参数，由 depth 统一控制）
     */
    @Suppress("UNUSED_PARAMETER")
    override fun render(
        unit: CodeUnit.MethodUnit,
        project: FlowProject,
        depth: Int,
        expandedCallIds: Set<String>,
        implOverrides: Map<String, String>
    ): DiagramOutput {
        val nodeLinks = mutableMapOf<String, SourceLocation>()
        val sb = StringBuilder()
        // LR (Left to Right) 方向，适合展示调用链
        sb.appendLine("flowchart LR")

        val visited = mutableSetOf<String>()
        renderCallGraph(unit, project, depth, sb, nodeLinks, visited)

        return DiagramOutput(
            type = DiagramType.CALL_GRAPH,
            format = DiagramFormat.MERMAID,
            content = sb.toString().trimEnd(),
            nodeLinks = nodeLinks
        )
    }

    /**
     * 递归渲染方法节点及其调用边。
     *
     * 每个节点显示方法名，节点间用实线箭头表示调用关系。
     * 当 depth ≤ 0 时停止向下展开，避免图过大。
     *
     * 节点声明与边声明分离：先声明节点（含正确标签），再绘制边，
     * 避免同一节点被多条边重复声明时标签不一致。
     */
    private fun renderCallGraph(
        unit: CodeUnit.MethodUnit,
        project: FlowProject,
        depth: Int,
        sb: StringBuilder,
        nodeLinks: MutableMap<String, SourceLocation>,
        visited: MutableSet<String>
    ) {
        // 已渲染过的节点直接跳过（防止循环调用无限递归）
        if (unit.id in visited) return
        visited.add(unit.id)

        val nodeId = sanitizeMermaidId(unit.id)
        // 当前节点可能已被其父节点的边处理逻辑提前声明，跳过重复声明
        if (nodeId !in nodeLinks) {
            sb.appendLine("    $nodeId[\"${unit.name}\"]")
            nodeLinks[nodeId] = unit.location
        }

        // 达到展开深度上限时停止递归
        if (depth <= 0) return

        // 遍历该方法体内识别出的所有调用边
        for (edge in unit.callEdges) {
            val calleeUnit = findMethodById(edge.callee, project)
            // 优先使用 callee 的短方法名；若 callee 不在项目内（外部依赖），则用限定名兜底
            val calleeLabel = calleeUnit?.name ?: edge.callee
            val calleeNodeId = sanitizeMermaidId(edge.callee)

            // 先声明 callee 节点（若尚未声明），再绘制边，保证标签只写一次且正确
            if (calleeNodeId !in nodeLinks) {
                sb.appendLine("    $calleeNodeId[\"$calleeLabel\"]")
                // 若 callee 在项目中存在，跳转到其定义处；否则跳转到调用点
                nodeLinks[calleeNodeId] = calleeUnit?.location ?: edge.location
            }
            sb.appendLine("    $nodeId --> $calleeNodeId")

            // 若能在项目中找到 callee 对应的 MethodUnit，递归展开其调用
            if (calleeUnit != null) {
                renderCallGraph(calleeUnit, project, depth - 1, sb, nodeLinks, visited)
            }
        }
    }

    /**
     * 按 CodeUnit.id 在项目中查找 MethodUnit。
     *
     * project.units 已同时存储 ClassUnit 和独立的 MethodUnit（由 FlowServiceImpl 分别插入），
     * 直接 O(1) 查表，无需 flatten（flatten 会将嵌套 MethodUnit 重复展开）。
     */
    private fun findMethodById(id: String, project: FlowProject): CodeUnit.MethodUnit? =
        project.units[id] as? CodeUnit.MethodUnit
}
