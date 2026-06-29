package flowdoc.plugin.toolwindow

import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.content.ContentFactory

/**
 * FlowDoc Tool Window 工厂。
 *
 * 在 plugin.xml `<toolWindow>` 扩展点中注册，IDEA 在用户首次展开 Tool Window 时回调 [createToolWindowContent]。
 * 创建三个标签页：
 * - **流程注解**（index 0）：[FlowDiagramPanel] — 渲染 @flow 注解生成的 Mermaid 流程图 / 时序图 / 调用图
 * - **流程总览**（index 1）：[FlowOverviewPanel] — 按 @flow.group 分组列出所有流程，点击跳转到流程注解 tab
 * - **代码结构**（index 2）：[CodeGraphPanel] — 渲染类继承 / 调用关系 / 包依赖图
 */
class FlowToolWindowFactory : ToolWindowFactory {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val cm = toolWindow.contentManager
        cm.addContent(
            ContentFactory.getInstance().createContent(FlowDiagramPanel(project),  "流程注解", false)
        )
        cm.addContent(
            ContentFactory.getInstance().createContent(FlowOverviewPanel(project), "流程总览", false)
        )
        cm.addContent(
            ContentFactory.getInstance().createContent(CodeGraphPanel(project),    "代码结构", false)
        )
    }
}
