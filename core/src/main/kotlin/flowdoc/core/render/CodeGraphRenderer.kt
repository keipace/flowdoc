package flowdoc.core.render

import flowdoc.core.model.*

/** 代码图的图表类型 */
enum class CodeDiagramType {
    CLASS_HIERARCHY,  // 类继承 / 接口实现关系（classDiagram 风格，用 graph TD 实现）
    CALL_GRAPH,       // 方法调用图
    PACKAGE_MAP       // 包结构 / 跨包依赖图
}

/**
 * 代码图渲染配置。
 *
 * @param diagramType 图表类型
 * @param focusNodeId 焦点节点 ID（从此节点出发渲染，null = 全量）
 * @param expandedNodeIds 已展开的节点集合（展开后显示子节点）
 * @param showPrivate 是否显示 private 成员
 * @param showFields 是否显示字段节点
 * @param callDepth 调用图向外扩展的深度
 * @param maxNodes 最大节点数（超出截断）
 */
data class CodeRenderConfig(
    val diagramType: CodeDiagramType,
    val focusNodeId: String? = null,
    val expandedNodeIds: Set<String> = emptySet(),
    val showPrivate: Boolean = false,
    val showFields: Boolean = false,
    val callDepth: Int = 3,
    val maxNodes: Int = 80
)

/**
 * 代码结构图渲染器，将 [CodeGraph] 渲染为 Mermaid graph TD 格式。
 *
 * 支持三种图表类型（由 [CodeRenderConfig.diagramType] 指定）：
 * - [CodeDiagramType.CLASS_HIERARCHY]：类继承/接口实现关系图（支持钻取展开成员）
 * - [CodeDiagramType.CALL_GRAPH]：方法调用图（支持焦点视图和深度限制）
 * - [CodeDiagramType.PACKAGE_MAP]：包结构和跨包依赖图
 *
 * ### 节点 ID 约定（sanitize 结果）：
 * 所有非字母数字字符替换为 `_`，保证 Mermaid 节点 ID 合法。
 * 节点 ID → 原 CodeGraph 节点 ID 的反查通过 [CodeDiagramOutput.diagramToGraphId] 完成。
 *
 * ### 样式约定（classDef）：
 * 每种图表均通过 [appendStyleDefs] 追加统一的 CSS 类定义，
 * 供 JCEF 侧的 Mermaid 渲染器直接应用颜色主题（深色风格）。
 */
object CodeGraphRenderer {

    /**
     * 根据 [config.diagramType] 分发到对应的渲染实现。
     *
     * @param graph 由 [flowdoc.plugin.codeview.PsiCodeGraphBuilder] 构建的代码图
     * @param config 渲染配置（图表类型、焦点节点、展开节点集合等）
     * @return 包含 Mermaid 代码、节点跳转映射、可钻取节点集合的输出对象
     */
    fun render(graph: CodeGraph, config: CodeRenderConfig): CodeDiagramOutput =
        when (config.diagramType) {
            CodeDiagramType.CLASS_HIERARCHY -> renderClassHierarchy(graph, config)
            CodeDiagramType.CALL_GRAPH      -> renderCallGraph(graph, config)
            CodeDiagramType.PACKAGE_MAP     -> renderPackageMap(graph, config)
        }

    // ── CLASS HIERARCHY ───────────────────────────────────────────────────────

    /**
     * 渲染类继承/接口实现关系图。
     *
     * 节点：所有类/接口/枚举（由 [collectClassNodes] 依据 config 筛选）
     * 边：EXTENDS、IMPLEMENTS、OVERRIDES（在可见节点间的关系）
     *
     * 展开逻辑：若某类在 [CodeRenderConfig.expandedNodeIds] 中，
     * 则将其成员（方法/字段）渲染为与该类相连的子节点。
     */
    private fun renderClassHierarchy(graph: CodeGraph, config: CodeRenderConfig): CodeDiagramOutput {
        val sb = StringBuilder("graph TD\n")
        val nodeLinks = mutableMapOf<String, SourceLocation>()
        val drillable = mutableSetOf<String>()
        val expandedMermaidIds = mutableSetOf<String>()
        val mermaidToGraph = mutableMapOf<String, String>()

        // Collect class-level nodes in scope
        val classNodes = collectClassNodes(graph, config).take(config.maxNodes)
        val visibleClassIds = classNodes.map { it.id }.toSet()

        for (cls in classNodes) {
            val mid = sanitize(cls.id)
            mermaidToGraph[mid] = cls.id
            val isExpanded = cls.id in config.expandedNodeIds
            val hasMembers = graph.children(cls.id).any {
                it.type == CodeNodeType.METHOD || it.type == CodeNodeType.CONSTRUCTOR ||
                (it.type == CodeNodeType.FIELD && config.showFields)
            }

            // Class node is always a regular node (no Mermaid subgraph) so that
            // click events work reliably via the standard g.node SVG selector.
            val style = when {
                cls.flowAnnotation != null    -> "annotated"
                cls.isInterface               -> "interface_"
                cls.isAbstract                -> "abstract_"
                cls.type == CodeNodeType.ENUM -> "enum_"
                else                          -> "class_"
            }
            sb.append("  $mid[\"${escapeLabel(buildClassDisplayName(cls))}\"]:::$style\n")
            cls.location?.let { nodeLinks[mid] = it }

            if (isExpanded && hasMembers) {
                // Expanded: render member nodes directly connected to the class node
                drillable.add(mid)
                expandedMermaidIds.add(mid)
                val members = graph.children(cls.id).filter { member ->
                    (member.type == CodeNodeType.METHOD || member.type == CodeNodeType.CONSTRUCTOR ||
                     (member.type == CodeNodeType.FIELD && config.showFields)) &&
                    (config.showPrivate || member.visibility != CodeVisibility.PRIVATE)
                }
                for (m in members) {
                    val mmid = sanitize(m.id)
                    mermaidToGraph[mmid] = m.id
                    val mstyle = if (m.flowAnnotation != null) "annotated" else
                                 if (m.type == CodeNodeType.FIELD) "field_" else "method_"
                    sb.append("    $mmid[\"${escapeLabel(buildMemberLabel(m))}\"]:::$mstyle\n")
                    sb.append("    $mid --- $mmid\n")
                    m.location?.let { nodeLinks[mmid] = it }
                }
            } else {
                if (hasMembers) drillable.add(mid)
            }
        }

        // Inheritance / implementation edges between visible nodes
        for (edge in graph.edges) {
            val fromVisible = edge.fromId in visibleClassIds || isExpandedMemberVisible(edge.fromId, visibleClassIds, config, graph)
            val toVisible   = edge.toId   in visibleClassIds || isExpandedMemberVisible(edge.toId, visibleClassIds, config, graph)
            if (!fromVisible || !toVisible) continue
            when (edge.type) {
                CodeEdgeType.EXTENDS     -> sb.append("  ${sanitize(edge.fromId)} -->|\"extends\"| ${sanitize(edge.toId)}\n")
                CodeEdgeType.IMPLEMENTS  -> sb.append("  ${sanitize(edge.fromId)} -.->|\"implements\"| ${sanitize(edge.toId)}\n")
                CodeEdgeType.OVERRIDES   -> sb.append("  ${sanitize(edge.fromId)} -->|\"overrides\"| ${sanitize(edge.toId)}\n")
                CodeEdgeType.CALLS       -> {
                    // Only show calls between expanded members
                    if (isExpandedMember(edge.fromId, config, graph) && isExpandedMember(edge.toId, config, graph)) {
                        sb.append("  ${sanitize(edge.fromId)} --> ${sanitize(edge.toId)}\n")
                    }
                }
                else -> Unit
            }
        }

        appendStyleDefs(sb)
        return CodeDiagramOutput(sb.toString(), nodeLinks, drillable, mermaidToGraph,
            expandedMermaidNodeIds = expandedMermaidIds)
    }

    /**
     * 收集类继承图中需要显示的类节点集合。
     *
     * 三种收集策略（按 config 优先级）：
     * 1. **焦点模式**（focusNodeId != null）：只显示焦点类及其直接继承关系涉及的类
     * 2. **主节点模式**（primaryNodeIds 非空）：显示直接分析的类 + 其完整继承链（通过 [collectInheritanceChain] 展开）
     * 3. **全量模式**（默认）：显示图中所有类/接口/枚举节点
     *
     * 结果截断：超过 [CodeRenderConfig.maxNodes] 时取前 N 个，避免图过大导致渲染超时。
     */
    private fun collectClassNodes(graph: CodeGraph, config: CodeRenderConfig): List<CodeGraphNode> {
        val classTypes = setOf(CodeNodeType.CLASS, CodeNodeType.INTERFACE, CodeNodeType.ENUM)
        return if (config.focusNodeId != null) {
            // Focus: show the focal class + direct relationships
            val focus = graph.node(config.focusNodeId) ?: return emptyList()
            val related = graph.edges
                .filter { (it.fromId == focus.id || it.toId == focus.id) &&
                          it.type in setOf(CodeEdgeType.EXTENDS, CodeEdgeType.IMPLEMENTS) }
                .flatMap { listOf(it.fromId, it.toId) }
                .distinct()
                .mapNotNull { graph.node(it) }
                .filter { it.type in classTypes }
            (listOf(focus) + related).distinctBy { it.id }
        } else if (graph.primaryNodeIds.isNotEmpty()) {
            // Show only primary (directly analyzed) nodes + their full inheritance chain.
            // Excludes stub classes added solely because they were called/instantiated.
            val visible = collectInheritanceChain(graph.primaryNodeIds, graph, classTypes)
            graph.nodes.values.filter { it.type in classTypes && it.id in visible }
        } else {
            graph.nodes.values.filter { it.type in classTypes }
        }
    }

    /**
     * 从 [primaryIds] 出发，沿 EXTENDS/IMPLEMENTS 边 BFS 展开完整继承链。
     *
     * 用于"主节点模式"：只展示真正分析过的类，以及它们的父类/父接口链，
     * 排除仅因调用或实例化而被收录的外部 stub 类（如 JDK 类、第三方库类）。
     *
     * @param primaryIds 直接分析的类节点 ID 集合（由 PsiCodeGraphBuilder 填入 primaryNodeIds）
     * @param graph 完整的代码图（含所有 stub 节点）
     * @param classTypes 合法的类类型集合（CLASS、INTERFACE、ENUM）
     * @return 主节点 + 其继承链上所有节点的 ID 集合
     */
    private fun collectInheritanceChain(
        primaryIds: Set<String>,
        graph: CodeGraph,
        classTypes: Set<CodeNodeType>
    ): Set<String> {
        val result = mutableSetOf<String>()
        result.addAll(primaryIds)
        val queue = ArrayDeque(primaryIds.toList())
        while (queue.isNotEmpty()) {
            val id = queue.removeFirst()
            graph.edges
                .filter { it.type in setOf(CodeEdgeType.EXTENDS, CodeEdgeType.IMPLEMENTS) && it.fromId == id }
                .forEach { edge ->
                    val target = graph.node(edge.toId)
                    if (target != null && target.type in classTypes && result.add(edge.toId)) {
                        queue.add(edge.toId)
                    }
                }
        }
        return result
    }

    // ── CALL GRAPH ────────────────────────────────────────────────────────────

    /**
     * 渲染方法调用图。
     *
     * 节点：方法/构造函数（按 showPrivate 过滤，截断到 maxNodes）
     * 边：CALLS 关系（只显示两端均在可见集合中的边）
     *
     * 焦点模式：指定 focusNodeId 后，通过 [collectCallSubgraph] 从焦点方法出发
     * 按 callDepth 层数广度优先展开，只显示焦点相关的调用子图。
     */
    private fun renderCallGraph(graph: CodeGraph, config: CodeRenderConfig): CodeDiagramOutput {
        val sb = StringBuilder("graph TD\n")
        val nodeLinks = mutableMapOf<String, SourceLocation>()
        val drillable = mutableSetOf<String>()
        val mermaidToGraph = mutableMapOf<String, String>()

        val methodNodes = when (val fid = config.focusNodeId) {
            null -> graph.nodes.values.filter {
                it.type == CodeNodeType.METHOD || it.type == CodeNodeType.CONSTRUCTOR
            }
            else -> collectCallSubgraph(graph, fid, config.callDepth)
        }.filter {
            config.showPrivate || it.visibility != CodeVisibility.PRIVATE
        }.take(config.maxNodes)

        val visibleIds = methodNodes.map { it.id }.toSet()

        for (method in methodNodes) {
            val mid = sanitize(method.id)
            mermaidToGraph[mid] = method.id
            val isFocus = method.id == config.focusNodeId
            val style = when {
                isFocus                    -> "focus_"
                method.flowAnnotation != null -> "annotated"
                else                       -> "method_"
            }
            val label = buildCallNodeLabel(method, graph, isFocus)
            sb.append("  $mid[\"$label\"]:::$style\n")
            method.location?.let { nodeLinks[mid] = it }
        }

        for (edge in graph.edges) {
            if (edge.type != CodeEdgeType.CALLS) continue
            if (edge.fromId !in visibleIds || edge.toId !in visibleIds) continue
            sb.append("  ${sanitize(edge.fromId)} --> ${sanitize(edge.toId)}\n")
        }

        appendStyleDefs(sb)
        return CodeDiagramOutput(sb.toString(), nodeLinks, drillable, mermaidToGraph)
    }

    /**
     * 从 [startId] 出发，BFS 收集调用子图中的方法节点（深度 ≤ [depth]）。
     *
     * 使用 linkedMapOf 保留插入顺序，使焦点节点始终排在最前面。
     * 防重访：同一节点只加入一次（result.containsKey(id) 检查）。
     *
     * @param startId 起始方法的节点 ID
     * @param depth 从起始节点向下展开的最大层数（depth=0 只显示起始节点本身）
     */
    private fun collectCallSubgraph(graph: CodeGraph, startId: String, depth: Int): List<CodeGraphNode> {
        val result  = linkedMapOf<String, CodeGraphNode>()
        val queued  = mutableSetOf(startId)  // 已入队节点 ID，防止同一节点被重复入队
        val queue   = ArrayDeque<Pair<String, Int>>()
        queue.add(startId to 0)
        while (queue.isNotEmpty()) {
            val (id, level) = queue.removeFirst()
            if (id in result || level > depth) continue
            graph.node(id)?.let { result[id] = it }
            if (level < depth) {
                graph.callsOf(id).forEach { callee ->
                    // 只将尚未入队的节点加入队列，避免在大规模调用图中产生指数级重复条目
                    if (queued.add(callee.id)) queue.add(callee.id to level + 1)
                }
            }
        }
        return result.values.toList()
    }

    // ── PACKAGE MAP ───────────────────────────────────────────────────────────

    /**
     * 渲染包结构和跨包依赖图。
     *
     * 节点：包（PACKAGE 类型），节点标签显示包简名和内部类数量。
     * 边：
     * - 子包层级（CONTAINS，实线）：父包 → 子包
     * - 跨包调用依赖（dashed，虚线）：当包 A 中的方法调用了包 B 中的方法
     *
     * 跨包依赖去重：同一对包之间只显示一条虚线（使用 interPkgDeps Set 去重）。
     * 所有包节点均标记为 drillable（可钻取），点击后以该包为焦点重新渲染。
     */
    private fun renderPackageMap(graph: CodeGraph, config: CodeRenderConfig): CodeDiagramOutput {
        val sb = StringBuilder("graph TD\n")
        val nodeLinks = mutableMapOf<String, SourceLocation>()
        val drillable = mutableSetOf<String>()
        val mermaidToGraph = mutableMapOf<String, String>()

        val pkgNodes = if (config.focusNodeId != null) {
            graph.children(config.focusNodeId).filter { it.type == CodeNodeType.PACKAGE } +
            listOfNotNull(graph.node(config.focusNodeId))
        } else {
            graph.nodes.values.filter { it.type == CodeNodeType.PACKAGE }
        }.take(config.maxNodes)

        val visiblePkgIds = pkgNodes.map { it.id }.toSet()

        for (pkg in pkgNodes) {
            val mid = sanitize(pkg.id)
            mermaidToGraph[mid] = pkg.id
            val classCount = graph.children(pkg.id).count {
                it.type in setOf(CodeNodeType.CLASS, CodeNodeType.INTERFACE, CodeNodeType.ENUM)
            }
            val label = "${escapeLabel(pkg.simpleName)}\\n($classCount 个类)"
            sb.append("  $mid[\"$label\"]:::pkg_\n")
            drillable.add(mid)  // packages always drillable
        }

        // Sub-package containment edges
        for (edge in graph.edges) {
            if (edge.type != CodeEdgeType.CONTAINS) continue
            val from = graph.node(edge.fromId) ?: continue
            val to   = graph.node(edge.toId)   ?: continue
            if (from.type == CodeNodeType.PACKAGE && to.type == CodeNodeType.PACKAGE &&
                from.id in visiblePkgIds && to.id in visiblePkgIds) {
                sb.append("  ${sanitize(edge.fromId)} --> ${sanitize(edge.toId)}\n")
            }
        }

        // Cross-package call dependencies (deduplicated)
        val classToPkg = buildClassToPkgMap(graph)
        val interPkgDeps = mutableSetOf<Pair<String, String>>()
        for (edge in graph.edges) {
            if (edge.type != CodeEdgeType.CALLS) continue
            val callerPkg = graph.parents(edge.fromId)
                .firstOrNull { it.type == CodeNodeType.CLASS }
                ?.let { classToPkg[it.id] } ?: continue
            val calleePkg = graph.parents(edge.toId)
                .firstOrNull { it.type == CodeNodeType.CLASS }
                ?.let { classToPkg[it.id] } ?: continue
            if (callerPkg != calleePkg && callerPkg in visiblePkgIds && calleePkg in visiblePkgIds) {
                interPkgDeps.add(callerPkg to calleePkg)
            }
        }
        for ((from, to) in interPkgDeps) {
            sb.append("  ${sanitize(from)} -.->|\"depends\"| ${sanitize(to)}\n")
        }

        appendStyleDefs(sb)
        return CodeDiagramOutput(sb.toString(), nodeLinks, drillable, mermaidToGraph)
    }

    /**
     * 构建类 ID → 所属包 ID 的映射，用于包图的跨包依赖计算。
     *
     * 通过扫描 CONTAINS 边（包→类），找到每个类的直接父包。
     * 注意：只处理一级包关系（直接父包），不处理包的传递祖先。
     */
    private fun buildClassToPkgMap(graph: CodeGraph): Map<String, String> =
        graph.edges
            .filter { it.type == CodeEdgeType.CONTAINS }
            .filter { graph.node(it.fromId)?.type == CodeNodeType.PACKAGE &&
                      graph.node(it.toId)?.type in setOf(CodeNodeType.CLASS, CodeNodeType.INTERFACE, CodeNodeType.ENUM) }
            .associate { it.toId to it.fromId }

    // ── Label builders ────────────────────────────────────────────────────────

    /**
     * 构建类节点的显示标签。
     *
     * 格式：`«stereotype» ClassName\n📝 summary`（summary 截断至 28 字符）
     * - interface/abstract/enum 前缀分别加 stereotype 标记
     * - 若有 @flow 注解，追加 summary 作为第二行（提示该类有业务描述）
     */
    private fun buildClassDisplayName(node: CodeGraphNode): String {
        val stereotype = when {
            node.isInterface -> "«interface» "
            node.isAbstract  -> "«abstract» "
            node.type == CodeNodeType.ENUM -> "«enum» "
            else -> ""
        }
        val annotation = node.flowAnnotation?.summary?.take(28)?.let { "\\n📝 $it" } ?: ""
        return "$stereotype${node.simpleName}$annotation"
    }

    /**
     * 构建成员节点（方法/字段）的显示标签。
     *
     * 格式：`[vis] memberName [📝 summary]`
     * - 可见性符号：+ public、# protected、~ package-private、- private
     * - 若有 @flow 注解，追加 summary 缩略（截断至 20 字符）
     */
    private fun buildMemberLabel(node: CodeGraphNode): String {
        val vis = when (node.visibility) {
            CodeVisibility.PUBLIC          -> "+ "
            CodeVisibility.PROTECTED       -> "# "
            CodeVisibility.PACKAGE_PRIVATE -> "~ "
            CodeVisibility.PRIVATE         -> "- "
        }
        val annotation = node.flowAnnotation?.summary?.take(20)?.let { " 📝$it" } ?: ""
        return "$vis${node.simpleName}$annotation"
    }

    /**
     * 构建调用图中方法节点的显示标签。
     *
     * 格式：`[▶] ClassName.methodName[\n📝 summary]`
     * - 焦点节点前缀 `▶`，便于用户快速识别当前查看的方法
     * - 尝试从父节点（CLASS/INTERFACE）取类名，以 `ClassName.method` 形式展示
     * - 若有 @flow 注解，追加 summary 缩略（截断至 22 字符）
     */
    private fun buildCallNodeLabel(node: CodeGraphNode, graph: CodeGraph, isFocus: Boolean): String {
        val prefix = if (isFocus) "▶ " else ""
        val clsName = graph.parents(node.id).firstOrNull {
            it.type in setOf(CodeNodeType.CLASS, CodeNodeType.INTERFACE)
        }?.simpleName
        val name = if (clsName != null) "$clsName.${node.simpleName}" else node.simpleName
        val annotation = node.flowAnnotation?.summary?.take(22)?.let { "\\n📝 $it" } ?: ""
        return "$prefix${escapeLabel(name)}$annotation"
    }

    // ── Style helpers ─────────────────────────────────────────────────────────

    /**
     * 判断 [nodeId] 对应的节点是否属于"已展开的类"的成员。
     *
     * 用于决定是否在类层级视图中渲染该节点的调用边：
     * 只有当该成员的父类已展开时，才会显示该成员与其他成员之间的 CALLS 边，
     * 避免在折叠状态下出现孤立的边。
     */
    private fun isExpandedMember(nodeId: String, config: CodeRenderConfig, graph: CodeGraph): Boolean {
        val parentId = graph.parents(nodeId).firstOrNull()?.id ?: return false
        return parentId in config.expandedNodeIds
    }

    /**
     * 判断 [nodeId] 是否作为已展开类的成员节点出现在当前视图中。
     *
     * 供边的可见性判断：当边的某一端点是展开成员时，该端点在图中是可见的
     * （即使它的 ID 不在 visibleClassIds 中，因为 visibleClassIds 只包含类节点 ID）。
     */
    private fun isExpandedMemberVisible(
        nodeId: String, visibleClassIds: Set<String>,
        config: CodeRenderConfig, graph: CodeGraph
    ): Boolean {
        val parentId = graph.parents(nodeId).firstOrNull()?.id ?: return false
        return parentId in visibleClassIds && parentId in config.expandedNodeIds
    }

    /**
     * 向 Mermaid 图表定义末尾追加全局 classDef 样式。
     *
     * 使用深色主题配色：
     * - class_：深蓝（普通类）、interface_：青绿虚线（接口）、abstract_：靛蓝虚线（抽象类）
     * - enum_：黄绿（枚举）、method_：绿色（方法）、field_：蓝灰（字段）
     * - annotated：金色高亮（有 @flow 注解）、focus_：红色（焦点节点）、pkg_：紫色（包）
     */
    private fun appendStyleDefs(sb: StringBuilder) {
        sb.append("  classDef class_     fill:#1e3a5f,stroke:#4a9eff,color:#e8eaf6\n")
        sb.append("  classDef interface_ fill:#1a3a3a,stroke:#4affd4,color:#e8f6f4,stroke-dasharray:4 2\n")
        sb.append("  classDef abstract_  fill:#1e2a4f,stroke:#7a8eff,color:#e8eaf6,stroke-dasharray:3 2\n")
        sb.append("  classDef enum_      fill:#2a2a1a,stroke:#d4ff4a,color:#f4f6e8\n")
        sb.append("  classDef method_    fill:#1a3a1a,stroke:#4eff4a,color:#e8f6e8\n")
        sb.append("  classDef field_     fill:#1a2a2a,stroke:#4ad4ff,color:#e8f4f6\n")
        sb.append("  classDef annotated  fill:#3a2a0a,stroke:#ffd64a,color:#f6f0e0\n")
        sb.append("  classDef focus_     fill:#3a0a0a,stroke:#ff4a4a,color:#f6e0e0\n")
        sb.append("  classDef pkg_       fill:#2a1a3a,stroke:#aa4aff,color:#f0e8f6\n")
    }

    /**
     * 将节点 ID 转为合法的 Mermaid 节点 ID（仅保留字母/数字，其余替换为 `_`）。
     *
     * 与 [sanitizeMermaidId] 的区别：此函数同时替换 `-`（连字符也不保留），
     * 保证代码图节点 ID（如 "pkg:com.example" → "pkg_com_example"）完全合法。
     * 设为 internal 以便 IDE 插件侧测试验证节点 ID 格式。
     */
    internal fun sanitize(id: String): String =
        id.replace(Regex("[^a-zA-Z0-9]"), "_")

    /**
     * 转义 Mermaid 节点标签中的危险字符。
     *
     * - 双引号 `"` → 单引号 `'`（Mermaid 用双引号包裹标签，内部不能再含双引号）
     * - `<` → `&lt;`、`>` → `&gt;`（防止泛型类型被浏览器解析为 HTML 标签）
     */
    private fun escapeLabel(text: String): String =
        text.replace("\"", "'").replace("<", "&lt;").replace(">", "&gt;")
}
