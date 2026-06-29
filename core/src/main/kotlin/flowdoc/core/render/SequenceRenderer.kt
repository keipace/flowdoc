package flowdoc.core.render

import flowdoc.core.model.*

/**
 * 时序图渲染器，将 @flow.actor 和 @flow.step 渲染为 Mermaid sequenceDiagram 格式。
 *
 * ### 时序图适合的场景：
 * 当一个流程涉及多个角色（actor）之间的交互时，时序图能直观展示
 * 消息的发送顺序和方向，比流程图更适合"谁调用谁"的场景。
 *
 * ### 渲染规则：
 * - @flow.actor 中的角色映射为泳道参与者（participant）
 * - 若无 @flow.actor，使用默认参与者 "Client" 和方法名
 * - 每个 @flow.step 映射为一次同步调用（`->>+` / `-->>-`）
 * - @flow.error 放入 alt 块表示异常处理路径
 *
 * ### 输出示例（Mermaid）：
 * ```
 * sequenceDiagram
 *     participant User as 用户
 *     participant OrderService as OrderService
 *     User->>+OrderService: 1. 提交订单
 *     OrderService-->>-User: 完成
 * ```
 */
class SequenceRenderer : DiagramRenderer {

    override val supportedTypes: Set<DiagramType> = setOf(DiagramType.SEQUENCE)

    /**
     * 渲染时序图。
     *
     * @param unit 要渲染的方法单元
     * @param project 当前项目（预留给未来的子调用展开）
     * @param depth 子调用展开层数（时序图当前忽略此参数）
     * @param expandedCallIds 手动展开集合（时序图当前忽略此参数）
     */
    @Suppress("UNUSED_PARAMETER")
    override fun render(
        unit: CodeUnit.MethodUnit,
        project: FlowProject,
        depth: Int,
        expandedCallIds: Set<String>,
        implOverrides: Map<String, String>
    ): DiagramOutput {
        // 无注解则返回空时序图提示
        val annotation = unit.annotations.firstOrNull()
            ?: return emptyDiagram()

        val nodeLinks = mutableMapOf<String, SourceLocation>()
        val sb = StringBuilder()
        sb.appendLine("sequenceDiagram")

        // 解析参与者列表（优先使用 @flow.actor，否则使用默认值）
        val actors = resolveActors(annotation, unit)

        // 声明所有参与者（Mermaid 要求先 participant 声明再使用）
        for (actor in actors) {
            // sanitizeMermaidId 将非法字符替换为下划线作为内部 ID，as 后面保留原始显示名
            sb.appendLine("    participant ${sanitizeMermaidId(actor)} as $actor")
        }

        val steps = annotation.steps.sortedBy { it.order }

        // 默认调用方/被调用方（当 step 未指定 from/to 时的 fallback）
        val defaultCaller = actors.firstOrNull() ?: "System"
        val defaultCallee = if (actors.size > 1) actors[1] else actors.firstOrNull() ?: "System"

        // 主流程步骤：每个步骤表示一次"调用并返回"的交互
        // 优先使用 step.from/step.to；未指定时 fallback 到 actors[0]/actors[1]
        for (step in steps) {
            val stepNodeId = "step_${step.order}"
            val caller = step.from ?: defaultCaller
            val callee = step.to ?: defaultCallee
            // `->>+` 表示同步激活调用（+激活 callee 生命线）
            sb.appendLine("    ${sanitizeMermaidId(caller)}->>+${sanitizeMermaidId(callee)}: ${step.order}. ${escapeSeqMessage(step.description)}")
            // `-->>-` 表示返回（-取消激活）
            sb.appendLine("    ${sanitizeMermaidId(callee)}-->>-${sanitizeMermaidId(caller)}: 完成")
            // 记录步骤节点到源码位置（供 IDE 点击跳转）
            nodeLinks[stepNodeId] = unit.location
        }

        // 错误路径：用 alt 块包裹，表示"非正常流程分支"
        if (annotation.errors.isNotEmpty()) {
            sb.appendLine("    alt 异常处理")
            for (error in annotation.errors) {
                val errorNodeId = "err_${sanitizeMermaidId(error.exceptionType)}"
                sb.appendLine("        ${sanitizeMermaidId(defaultCaller)}->>+${sanitizeMermaidId(defaultCallee)}: ${escapeSeqMessage(error.exceptionType)}")
                sb.appendLine("        ${sanitizeMermaidId(defaultCallee)}-->>-${sanitizeMermaidId(defaultCaller)}: ${escapeSeqMessage(error.handling)}")
                nodeLinks[errorNodeId] = unit.location
            }
            sb.appendLine("    end")
        }

        return DiagramOutput(
            type = DiagramType.SEQUENCE,
            format = DiagramFormat.MERMAID,
            content = sb.toString().trimEnd(),
            nodeLinks = nodeLinks
        )
    }

    /**
     * 解析参与者列表。
     *
     * 优先使用注解中显式声明的 @flow.actor 列表；
     * 若无 actor，使用 ["Client", 方法名] 作为默认参与者，
     * 保证时序图至少有两个端点。
     */
    private fun resolveActors(annotation: FlowAnnotation, unit: CodeUnit.MethodUnit): List<String> {
        return annotation.actors.ifEmpty { listOf("Client", unit.name) }
    }

    /**
     * 转义时序图消息文本中可能破坏 Mermaid 语法的字符。
     * sequenceDiagram 消息以 ": " 分隔，消息体内 ":" 需转义；
     * "<" ">" 避免被渲染引擎解析为 HTML 标签。
     */
    private fun escapeSeqMessage(text: String): String =
        text.replace(":", "&#58;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\n", " ").trim()

    /** 返回空时序图（方法无注解时的兜底） */
    private fun emptyDiagram() = DiagramOutput(
        type = DiagramType.SEQUENCE,
        format = DiagramFormat.MERMAID,
        content = "sequenceDiagram\n    participant A\n    Note over A: 无流程步骤",
        nodeLinks = emptyMap()
    )
}
