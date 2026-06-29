package flowdoc.plugin.viewer

import flowdoc.core.model.DiagramFormat
import flowdoc.core.model.RenderedDiagram

/**
 * 图表可视化扩展点。
 *
 * 两个维度完全正交：
 * - **图形种类**（FLOWCHART / SEQUENCE / CALL_GRAPH …）由 core 层 [flowdoc.core.render.DiagramRenderer] 控制，
 *   输出 [flowdoc.core.model.DiagramOutput] / [flowdoc.core.model.CodeDiagramOutput]；
 * - **渲染组件**（Mermaid.js、Cytoscape.js、D3.js …）由本接口实现决定。
 *
 * 两者通过 [RenderedDiagram.format] 显式绑定：viewer 声明 [supportedFormats]，
 * 调用方在选择 viewer 时确保格式兼容，避免隐式约定。
 *
 * ## 替换渲染组件
 * ```kotlin
 * object CytoscapeViewerProvider : DiagramViewerProvider {
 *     override val viewerId = "cytoscape"
 *     override val supportedFormats = setOf(DiagramFormat.GRAPH_JSON)
 *     override fun buildHtml(diagram: RenderedDiagram, onNodeReadyJs: String, extraJs: String): String {
 *         // diagram.code 是 JSON 格式的节点/边数据
 *         ...
 *     }
 * }
 * // 在 Panel 构造时注入：
 * FlowDiagramPanel(project, viewerProvider = CytoscapeViewerProvider)
 * ```
 *
 * ## onNodeReadyJs / extraJs 作用域约定
 * - `diagramEl` — 容器 div（id="diagram"）
 * - `svgEl`     — SVG 根元素（可能为 null；非 SVG 方案可忽略）
 * - `window._fdDragMoved` — 拖拽期间为 true，节点 click 处理器应在此为 true 时直接 return
 */
interface DiagramViewerProvider {

    /** 唯一标识，用于日志和配置区分 */
    val viewerId: String

    /** 本 viewer 能够正确渲染的格式集合；调用方应确保传入的 [RenderedDiagram.format] 在此集合内 */
    val supportedFormats: Set<DiagramFormat>

    /**
     * 生成可直接加载到 JBCefBrowser 的完整 HTML 页面。
     *
     * @param diagram         格式无关的图表中间表示（含 format + code）
     * @param onNodeReadyJs   节点/SVG 就绪后立即执行的 JS；应在此注册节点点击事件；
     *                        拖拽判断：`if (window._fdDragMoved) return;`
     * @param extraJs         追加到页面末尾的额外 JS（如导出回调注册）
     * @throws IllegalArgumentException 若 [diagram.format] 不在 [supportedFormats] 中
     */
    fun buildHtml(
        diagram: RenderedDiagram,
        onNodeReadyJs: String,
        extraJs: String = ""
    ): String
}
