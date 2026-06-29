package flowdoc.core.model

/**
 * 多实现类候选时的单条选项，供宿主层展示选择器 UI 使用。
 *
 * @param displayName 用于展示的简短名称（格式：`SimpleClassName#methodName`）
 * @param flowId      该实现类方法的 flowId，选中后作为 [DiagramOutput.callNodeExpansionMap] 的 value
 */
data class ImplOption(
    val displayName: String,
    val flowId: String
)

/**
 * 图表类型枚举，决定渲染算法。
 *
 * - [FLOWCHART]：将 @flow.step 渲染为有序流程节点，适合单方法的执行逻辑
 * - [SEQUENCE]：将 @flow.actor 渲染为泳道参与者，适合展示多角色协作
 * - [CALL_GRAPH]：将 CallEdge 渲染为有向图，适合查看方法间调用关系
 * - [CLASS_DIAGRAM]：类结构图（当前版本尚未实现）
 */
enum class DiagramType { FLOWCHART, SEQUENCE, CALL_GRAPH, CLASS_DIAGRAM }

/**
 * 图表序列化格式枚举，决定 [RenderedDiagram.code] 的语法。
 *
 * - [MERMAID]：纯文本 DSL，当前全部渲染器均输出此格式。
 * - [PLANTUML]、[GRAPHVIZ]：预留，用于接入对应渲染器后扩展。
 * - [GRAPH_JSON]：通用图结构 JSON（节点/边 数据），供 Cytoscape.js、D3.js 等库使用。
 */
enum class DiagramFormat { MERMAID, PLANTUML, GRAPHVIZ, GRAPH_JSON }

/**
 * 渲染器→可视化层的中间表示，格式无关。
 *
 * 由 [DiagramOutput.toRenderedDiagram] 或 [CodeDiagramOutput.toRenderedDiagram] 转换而来，
 * 交给 [flowdoc.plugin.viewer.DiagramViewerProvider] 生成最终 HTML。
 *
 * 设计约束：viewer 在 [flowdoc.plugin.viewer.DiagramViewerProvider.supportedFormats] 中声明
 * 所支持的格式，调用方在选择 viewer 时应确保 format 兼容。
 */
data class RenderedDiagram(
    /** 序列化格式，决定 [code] 的语法，viewer 据此选择解析/渲染策略 */
    val format: DiagramFormat,
    /** 图表定义代码（Mermaid DSL、PlantUML 文本、JSON 字符串等） */
    val code: String
)

/**
 * 渲染器的输出结果（Flow 注解图专用）。
 *
 * [content] 是可直接交给 Mermaid.js/PlantUML 渲染的文本字符串。
 * [nodeLinks] 记录图中每个节点 ID 到源码位置的映射，
 * 供 IDE 插件实现"点击节点跳转到对应代码"功能。
 */
data class DiagramOutput(
    /** 图表类型（用于 UI 层显示对应图标） */
    val type: DiagramType,
    /** 输出格式（决定 content 的语法） */
    val format: DiagramFormat,
    /**
     * 渲染文本内容。
     * 例如 Mermaid 格式的 flowchart TD：
     * ```
     * flowchart TD
     *     start_id([开始: createOrder])
     *     step1[1. 校验参数]
     *     start_id --> step1
     * ```
     */
    val content: String,
    /**
     * 节点 ID → 源码位置。
     * 用于 IDE 插件注册点击事件：用户点击图节点 → 查此 Map → 跳转到对应行。
     *
     * key 的格式由各渲染器自行决定，调用方应以迭代方式使用（注册全部映射），
     * 而非尝试主动构造 key。
     */
    val nodeLinks: Map<String, SourceLocation>,
    /**
     * 当前图中处于折叠状态的调用节点映射：节点 ID → flowId。
     *
     * key 是 Mermaid 图中折叠占位节点的 ID；value 是该调用对应的 flowId。
     * IDE 插件点击折叠节点时，通过此 Map 获取 flowId，将其加入 expandedCallIds 后重新渲染，
     * 实现按节点逐层展开调用链的功能。
     */
    val callNodeExpansionMap: Map<String, String> = emptyMap(),
    /**
     * 当前图中存在多个实现类候选的调用节点映射：步骤节点 ID → 候选列表。
     *
     * key 是 Mermaid 图中该步骤节点的 ID；value 是所有实现类选项（含 displayName 和 flowId）。
     * 宿主层收到此映射后，在对应节点显示"选择实现类"交互入口（如弹出选择器 UI）。
     * 用户选择某个实现类后，将 `节点ID → flowId` 作为 `implOverrides` 传回渲染器，
     * 渲染器据此将该节点解析为单一实现类并展开。
     *
     * 与 [callNodeExpansionMap] 互斥：同一节点不会同时出现在两个 Map 中。
     */
    val multiImplExpansionMap: Map<String, List<ImplOption>> = emptyMap()
) {
    fun toRenderedDiagram() = RenderedDiagram(format, content)
}
