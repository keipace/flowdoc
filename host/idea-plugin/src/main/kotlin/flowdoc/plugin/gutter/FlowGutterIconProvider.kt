package flowdoc.plugin.gutter

import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.codeInsight.daemon.LineMarkerProvider
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.IconLoader
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiIdentifier
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiModifier
import com.intellij.psi.search.searches.OverridingMethodsSearch
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import flowdoc.plugin.services.FlowProjectService
import flowdoc.plugin.toolwindow.FlowToolWindowHelper
import flowdoc.plugin.util.FlowDocLogger
import java.awt.event.MouseEvent

private val log = FlowDocLogger.getLogger("idea/FlowGutterIconProvider")
private val FLOWDOC_ICON = IconLoader.getIcon("/icons/flowdoc.svg", FlowGutterIconProvider::class.java)

/**
 * Gutter 图标提供者（Java）
 *
 * 对含有 @flow 注解的方法，在其方法名旁显示 FlowDoc 图标。
 *
 * - **普通/具体方法**：点击后直接在 Tool Window 渲染该方法的流程图。
 * - **抽象/接口方法**：点击后先在后台线程搜索所有具体实现，
 *   - 无实现 → 弹小提示；
 *   - 单实现 → 直接显示实现方法的流程图（无注解则退用接口流程图）；
 *   - 多实现 → 弹选择器，用户选择后显示对应实现的流程图。
 */
class FlowGutterIconProvider : LineMarkerProvider {

    override fun getLineMarkerInfo(element: PsiElement): LineMarkerInfo<*>? {
        if (element !is PsiIdentifier) return null
        val method = element.parent as? PsiMethod ?: return null

        val projectService = FlowProjectService.getInstance(element.project)
        val flowProject    = projectService.flowProject
        if (flowProject == null) {
            log.debug("getLineMarkerInfo: index not ready, skip ${element.text} (project='${element.project.name}')")
            return null
        }

        val virtualFile = method.containingFile?.virtualFile ?: return null
        val nioPath = try { virtualFile.toNioPath() }
            catch (_: UnsupportedOperationException) { return null }
        val document   = FileDocumentManager.getInstance().getDocument(virtualFile) ?: return null
        val methodLine = document.getLineNumber(element.textRange.startOffset) + 1

        log.debug("getLineMarkerInfo: eval ${virtualFile.name}:$methodLine element='${element.text}'")

        val annotation = projectService.service.searchByLocation(nioPath, methodLine, flowProject)
        if (annotation == null) {
            log.debug("getLineMarkerInfo: no annotation at ${virtualFile.name}:$methodLine")
            return null
        }

        val flowId     = annotation.flowId
        val isAbstract = method.modifierList.hasModifierProperty(PsiModifier.ABSTRACT)
        log.info("getLineMarkerInfo: GUTTER ICON → ${virtualFile.name}:$methodLine flowId=$flowId abstract=$isAbstract")

        return LineMarkerInfo(
            element,
            element.textRange,
            FLOWDOC_ICON,
            { if (isAbstract) "FlowDoc: 查看 [$flowId] 的实现流程图" else "FlowDoc: 查看 [$flowId] 的流程图" },
            { e, _ ->
                if (isAbstract) {
                    log.info("getLineMarkerInfo: abstract method clicked, finding implementations for flowId=$flowId")
                    handleAbstractMethodClick(e, method, flowId)
                } else {
                    log.info("getLineMarkerInfo: gutter icon clicked, flowId=$flowId")
                    FlowToolWindowHelper.showDiagram(method.project, flowId)
                }
            },
            GutterIconRenderer.Alignment.LEFT,
            { "FlowDoc [$flowId]" }
        )
    }

    // ── 抽象/接口方法处理 ──────────────────────────────────────────────────────

    /**
     * 在后台线程搜索具体实现，回到 EDT 后根据结果数量决定后续行为。
     * 捕获 [method] 后立即检查 isValid，防止 PSI 失效导致异常。
     */
    private fun handleAbstractMethodClick(mouseEvent: MouseEvent?, method: PsiMethod, interfaceFlowId: String) {
        val project = method.project
        ApplicationManager.getApplication().executeOnPooledThread {
            val items = runCatching {
                ReadAction.compute<List<ImplItem>, Throwable> {
                    if (!method.isValid) return@compute emptyList()
                    OverridingMethodsSearch.search(method, method.resolveScope, true)
                        .findAll()
                        .filter { impl ->
                            !impl.modifierList.hasModifierProperty(PsiModifier.ABSTRACT) &&
                            impl.containingClass?.isInterface != true
                        }
                        .map { impl ->
                            val cls = impl.containingClass
                            ImplItem(
                                displayName   = "${cls?.name ?: "?"}#${impl.name}",
                                qualifiedName = "${cls?.qualifiedName ?: ""}.${impl.name}",
                                method        = impl
                            )
                        }
                }
            }.getOrElse { e ->
                log.warn("handleAbstractMethodClick: implementation search failed for flowId=$interfaceFlowId", e)
                emptyList()
            }

            log.info("handleAbstractMethodClick: found ${items.size} impl(s) for flowId=$interfaceFlowId")
            ApplicationManager.getApplication().invokeLater {
                when (items.size) {
                    0    -> showNoImplPopup(mouseEvent)
                    1    -> showImplDiagram(project, items[0], interfaceFlowId)
                    else -> showImplChooser(project, mouseEvent, items, interfaceFlowId)
                }
            }
        }
    }

    /** 无实现方法时显示轻量提示弹窗。 */
    private fun showNoImplPopup(mouseEvent: MouseEvent?) {
        val label = JBLabel("  该方法暂无具体实现  ").apply {
            border = JBUI.Borders.empty(4)
        }
        val popup = JBPopupFactory.getInstance()
            .createComponentPopupBuilder(label, null)
            .setTitle("FlowDoc 提示")
            .setMovable(true)
            .createPopup()
        if (mouseEvent != null) popup.show(RelativePoint(mouseEvent)) else popup.showInFocusCenter()
    }

    /**
     * 显示实现方法的流程图。
     * 若实现方法有自己的 @flow 注解则使用其 flowId，否则退用接口方法的 [fallbackFlowId]。
     */
    private fun showImplDiagram(project: Project, item: ImplItem, fallbackFlowId: String) {
        val flowProject = FlowProjectService.getInstance(project).flowProject
        val implFlowId  = flowProject?.units?.get(item.qualifiedName)
            ?.annotations?.firstOrNull()?.flowId
        if (implFlowId == null) {
            log.info("showImplDiagram: '${item.qualifiedName}' has no @flow annotation, using interface flowId=$fallbackFlowId")
        }
        FlowToolWindowHelper.showDiagram(project, implFlowId ?: fallbackFlowId)
    }

    /** 多个实现时弹出选择器，用户选择后显示对应实现的流程图。 */
    private fun showImplChooser(
        project: Project,
        mouseEvent: MouseEvent?,
        items: List<ImplItem>,
        fallbackFlowId: String
    ) {
        val popup = JBPopupFactory.getInstance()
            .createPopupChooserBuilder(items)
            .setTitle("选择实现方法（共 ${items.size} 个）")
            .setItemChosenCallback { item -> showImplDiagram(project, item, fallbackFlowId) }
            .createPopup()
        if (mouseEvent != null) popup.show(RelativePoint(mouseEvent)) else popup.showInFocusCenter()
    }
}

/** 实现方法条目，用于选择器展示与流程图导航。 */
private class ImplItem(
    val displayName: String,
    /** 格式：`com.example.pkg.ClassName.methodName`，与 FlowProject.units key 一致 */
    val qualifiedName: String,
    val method: PsiMethod
) {
    override fun toString() = displayName
}
