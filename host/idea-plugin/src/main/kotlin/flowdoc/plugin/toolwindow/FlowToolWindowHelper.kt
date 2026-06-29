package flowdoc.plugin.toolwindow

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindowManager
import flowdoc.plugin.util.FlowDocLogger

private val log = FlowDocLogger.getLogger("idea/FlowToolWindowHelper")

/**
 * Tool Window 工具类：提供跨组件调用 FlowDoc Tool Window 的入口。
 *
 * 目前唯一的入口是 [showDiagram]，由 Gutter 图标点击（[flowdoc.plugin.gutter.FlowGutterIconProvider]）
 * 或其他 Action 调用，避免直接操作 ToolWindow 的样板代码散落多处。
 */
object FlowToolWindowHelper {

    /**
     * 在 EDT 上激活 FlowDoc Tool Window 并渲染指定 flowId 的图表。
     *
     * @param project 当前项目
     * @param flowId  要渲染的流程 ID（对应 `@flow.id`）
     */
    fun showDiagram(project: Project, flowId: String) {
        log.info("showDiagram: flowId=$flowId, project='${project.name}'")
        ApplicationManager.getApplication().invokeLater {
            val toolWindow = ToolWindowManager.getInstance(project).getToolWindow("FlowDoc")
            if (toolWindow == null) {
                log.warn("showDiagram: FlowDoc ToolWindow not found for project='${project.name}'")
                return@invokeLater
            }
            toolWindow.show()
            val cm      = toolWindow.contentManager
            val content = cm.getContent(0)   // index 0 = "流程注解" tab（固定）
            if (content == null) {
                log.warn("showDiagram: FlowDoc ToolWindow has no content")
                return@invokeLater
            }
            cm.setSelectedContent(content)   // 切换到"流程注解" tab
            val panel = content.component as? FlowDiagramPanel
            if (panel == null) {
                log.warn("showDiagram: content component is not FlowDiagramPanel (actual: ${content.component::class.simpleName})")
                return@invokeLater
            }
            log.debug("showDiagram: delegating to FlowDiagramPanel.showDiagram(flowId=$flowId)")
            panel.showDiagram(flowId)
        }
    }
}
