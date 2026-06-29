package flowdoc.core.render

import flowdoc.core.model.*

/**
 * 图表渲染器 SPI，定义所有渲染器必须实现的契约。
 *
 * ### 开闭原则：
 * 新增图表类型只需实现此接口并注册到 [flowdoc.app.FlowServiceFactory]，
 * 无需修改 [flowdoc.app.FlowServiceImpl] 的 `getDiagram` 逻辑。
 *
 * ### 已内置渲染器：
 * - [FlowchartRenderer]：Mermaid flowchart TD，展示步骤顺序
 * - [SequenceRenderer]：Mermaid sequenceDiagram，展示角色交互
 * - [CallGraphRenderer]：Mermaid flowchart LR，展示方法调用图
 */
interface DiagramRenderer {

    /** 此渲染器支持的图表类型集合（通常只有一个，但允许一个渲染器处理多种类型）。 */
    val supportedTypes: Set<DiagramType>

    /**
     * 渲染指定方法的图表。
     *
     * @param unit 要渲染的方法单元
     * @param project 当前项目（用于子调用展开、actor 查询等）
     * @param depth 子调用展开深度（0 = 只显示当前方法；> 0 时自动展开该层数内的所有调用）
     * @param expandedCallIds 用户手动展开的 flowId 集合（depth=0 时生效，实现按需展开单个调用节点）
     * @return 图表输出（含 Mermaid 文本、节点位置映射、折叠节点映射）
     */
    fun render(
        unit: CodeUnit.MethodUnit,
        project: FlowProject,
        depth: Int = 1,
        expandedCallIds: Set<String> = emptySet(),
        /**
         * 用户针对特定步骤节点选择的实现类覆盖：步骤节点 ID → 选中实现类的 flowId。
         *
         * 当某个步骤节点对应多个实现类候选（[DiagramOutput.multiImplExpansionMap] 非空条目）时，
         * 用户从宿主层 UI 选择一个实现类后，将选择记录在此 Map 中并重新调用 [render]。
         * 渲染器优先使用 [implOverrides] 中的 flowId 来解析被调用方，绕过多候选检测，
         * 使节点转变为普通的单实现 [DiagramOutput.callNodeExpansionMap] 条目。
         */
        implOverrides: Map<String, String> = emptyMap()
    ): DiagramOutput
}
