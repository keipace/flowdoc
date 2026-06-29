package flowdoc.plugin.viewer

import flowdoc.core.model.DiagramFormat
import flowdoc.core.model.RenderedDiagram
import flowdoc.plugin.util.MermaidHtmlTemplate

/**
 * 基于 Mermaid.js + svg-pan-zoom 的默认图表可视化实现。
 *
 * 支持格式：[DiagramFormat.MERMAID]（flowchart / sequenceDiagram / graph TD 等）。
 * 直接委托给 [MermaidHtmlTemplate]，提供：
 * - 暗色主题 Mermaid 渲染
 * - svg-pan-zoom 鼠标滚轮缩放 + 拖拽平移
 * - 右下角控件（+/−/⊡）及键盘快捷键（=/−/0）
 *
 * 若需接入 Cytoscape.js / D3.js 等其他渲染库，实现 [DiagramViewerProvider] 并注入 Panel 即可，
 * 无需修改本类或 Panel 代码。
 */
object MermaidViewerProvider : DiagramViewerProvider {

    override val viewerId: String = "mermaid-svgpanzoom"

    override val supportedFormats: Set<DiagramFormat> = setOf(DiagramFormat.MERMAID)

    override fun buildHtml(
        diagram: RenderedDiagram,
        onNodeReadyJs: String,
        extraJs: String
    ): String {
        require(diagram.format in supportedFormats) {
            "MermaidViewerProvider 不支持格式 ${diagram.format}，支持：$supportedFormats"
        }
        return MermaidHtmlTemplate.build(diagram.code, onNodeReadyJs, extraJs)
    }
}
