package flowdoc.core.model

/**
 * 代码结构图的核心模型，基于源码结构（类继承、方法调用等）构建，与 @flow 注解无关。
 * @flow 注解通过 [CodeGraphNode.flowAnnotation] 字段作为可选语义层叠加到节点上。
 *
 * 节点 ID 约定：
 *   - 包：   pkg:com.example.service
 *   - 类：   cls:com.example.service.OrderService
 *   - 方法： mth:com.example.service.OrderService.createOrder
 *   - 字段： fld:com.example.service.OrderService.status
 */

enum class CodeNodeType {
    PACKAGE,      // Java 包
    CLASS,        // 普通类（含内部类）
    INTERFACE,    // 接口
    ENUM,         // 枚举
    METHOD,       // 方法
    CONSTRUCTOR,  // 构造函数
    FIELD         // 字段
}

enum class CodeVisibility { PUBLIC, PROTECTED, PACKAGE_PRIVATE, PRIVATE }

/** 代码图节点，代表一个具体的代码元素 */
data class CodeGraphNode(
    val id: String,
    val type: CodeNodeType,
    /** 简称：方法名、类名、包最后一段 */
    val simpleName: String,
    /** 全限定名 */
    val qualifiedName: String,
    val location: SourceLocation?,
    val visibility: CodeVisibility = CodeVisibility.PUBLIC,
    val isAbstract: Boolean = false,
    val isStatic: Boolean = false,
    val isInterface: Boolean = false,
    /** Javadoc 第一句（常规注释，非 @flow 标签） */
    val docSummary: String? = null,
    /** 附加的 @flow 注解（若有），用于在图中显示语义信息 */
    val flowAnnotation: FlowAnnotation? = null
)

/** 代码元素间的关系 */
data class CodeEdge(
    val fromId: String,
    val toId: String,
    val type: CodeEdgeType,
    val label: String? = null
)

enum class CodeEdgeType {
    CONTAINS,    // 包 ⊃ 类，类 ⊃ 方法/字段
    EXTENDS,     // 继承
    IMPLEMENTS,  // 实现接口
    CALLS,       // 方法调用方法
    CREATES,     // 方法 new 了某个类
    OVERRIDES    // 方法重写父类方法
}

/** 代码结构图快照（不可变） */
data class CodeGraph(
    /** id → node */
    val nodes: Map<String, CodeGraphNode>,
    val edges: List<CodeEdge>,
    /**
     * 本次直接分析的节点 ID 集合（非通过引用扩展进来的 stub）。
     * 用于 CLASS_HIERARCHY 视图过滤：只展示主节点 + 其继承链，不展示仅被调用的外部类。
     */
    val primaryNodeIds: Set<String> = emptySet()
) {
    /** 返回 [nodeId] 的直接子节点列表（CONTAINS 关系：包→类，类→方法/字段） */
    fun children(nodeId: String): List<CodeGraphNode> =
        edges.filter { it.type == CodeEdgeType.CONTAINS && it.fromId == nodeId }
             .mapNotNull { nodes[it.toId] }

    /** 返回 [nodeId] 的直接父节点列表（CONTAINS 反向：方法→类，类→包） */
    fun parents(nodeId: String): List<CodeGraphNode> =
        edges.filter { it.type == CodeEdgeType.CONTAINS && it.toId == nodeId }
             .mapNotNull { nodes[it.fromId] }

    /** 返回 [nodeId] 直接调用的所有节点（CALLS 关系：caller→callee） */
    fun callsOf(nodeId: String): List<CodeGraphNode> =
        edges.filter { it.type == CodeEdgeType.CALLS && it.fromId == nodeId }
             .mapNotNull { nodes[it.toId] }

    /** 返回所有直接调用 [nodeId] 的节点（CALLS 反向：callee→callers） */
    fun callers(nodeId: String): List<CodeGraphNode> =
        edges.filter { it.type == CodeEdgeType.CALLS && it.toId == nodeId }
             .mapNotNull { nodes[it.fromId] }

    /** 是否叶节点（CONTAINS 出边为空，即该节点无任何子节点，如方法/字段） */
    fun isLeaf(nodeId: String): Boolean =
        edges.none { it.type == CodeEdgeType.CONTAINS && it.fromId == nodeId }

    /** 按 ID 查找节点，不存在时返回 null */
    fun node(id: String): CodeGraphNode? = nodes[id]
}

/**
 * 代码结构图渲染输出（类继承图、调用图、包结构图共用）。
 *
 * - [format]：图表序列化格式，决定 [diagramCode] 的语法；默认 [DiagramFormat.MERMAID]
 * - [diagramCode]：可直接交给对应渲染库的图表定义代码
 * - [nodeLinks]：节点 ID → 源码位置（叶节点，点击跳转到源码）
 * - [drillableNodeIds]：节点 ID 集合（可钻取展开，点击后重新渲染该节点的子图）
 * - [diagramToGraphId]：图节点 ID → CodeGraph 原始节点 ID（插件侧反查图节点用）
 */
data class CodeDiagramOutput(
    val diagramCode: String,
    val nodeLinks: Map<String, SourceLocation>,
    val drillableNodeIds: Set<String>,
    val diagramToGraphId: Map<String, String> = emptyMap(),
    val format: DiagramFormat = DiagramFormat.MERMAID,
    /** Mermaid node IDs currently rendered in expanded state (class shown with members). */
    val expandedMermaidNodeIds: Set<String> = emptySet()
) {
    fun toRenderedDiagram() = RenderedDiagram(format, diagramCode)
}
