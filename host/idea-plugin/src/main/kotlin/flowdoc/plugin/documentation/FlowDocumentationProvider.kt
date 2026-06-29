package flowdoc.plugin.documentation

import com.intellij.lang.documentation.DocumentationProvider
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiIdentifier
import com.intellij.psi.PsiMethod
import flowdoc.core.model.FlowAnnotation
import flowdoc.plugin.services.FlowProjectService
import flowdoc.plugin.util.FlowDocLogger

private val log = FlowDocLogger.getLogger("idea/FlowDocumentationProvider")

/**
 * FlowDoc Hover 文档提供者（Java）
 *
 * 当光标悬停在 Java 方法上时，检查该方法是否有 @flow 注解，
 * 若有���在 IDEA 文档弹窗中渲染注解详情（summary、steps、actors、errors）。
 *
 * 注册为 order="first"，优先于默认 Javadoc 提供者执行；
 * 若该方法无 @flow 注解则返回 null，IDEA 回退到默认 Javadoc 文档。
 */
class FlowDocumentationProvider : DocumentationProvider {

    override fun generateDoc(element: PsiElement, originalElement: PsiElement?): String? {
        val method = when (element) {
            is PsiMethod     -> element
            is PsiIdentifier -> element.parent as? PsiMethod
            else             -> null
        }
        if (method == null) {
            log.debug("generateDoc: element is ${element::class.simpleName}, not a method — skip")
            return null
        }

        val project        = element.project
        val projectService = FlowProjectService.getInstance(project)
        val flowProject    = projectService.flowProject
        if (flowProject == null) {
            log.debug("generateDoc: index not ready for project='${project.name}'")
            return null
        }

        val virtualFile = method.containingFile?.virtualFile ?: return null
        val nioPath = try { virtualFile.toNioPath() }
            catch (_: UnsupportedOperationException) { return null }
        val document    = FileDocumentManager.getInstance().getDocument(virtualFile) ?: return null
        val nameId      = method.nameIdentifier ?: return null
        val nameOff     = nameId.textRange.startOffset.coerceIn(0, (document.textLength - 1).coerceAtLeast(0))
        val methodLine  = document.getLineNumber(nameOff) + 1

        log.debug("generateDoc: ${virtualFile.name}:$methodLine, method='${method.name}'")

        val annotation = projectService.service.searchByLocation(
            nioPath, methodLine, flowProject
        )
        if (annotation == null) {
            log.debug("generateDoc: no annotation at ${virtualFile.name}:$methodLine")
            return null
        }

        log.info("generateDoc: rendering hover doc for flowId=${annotation.flowId} at ${virtualFile.name}:$methodLine")
        return renderAnnotationHtml(annotation)
    }

    private fun renderAnnotationHtml(ann: FlowAnnotation): String = buildString {
        append("<html><body style='font-family:sans-serif;padding:4px'>")
        append("<table style='border-collapse:collapse;width:100%'>")

        row("Flow ID", "<code><b>${ann.flowId}</b></code>")

        if (ann.summary.isNotBlank()) {
            row("Summary", escapeHtml(ann.summary))
        }
        if (ann.actors.isNotEmpty()) {
            row("Actors", ann.actors.joinToString(", ") { escapeHtml(it) })
        }
        if (ann.steps.isNotEmpty()) {
            val stepsHtml = ann.steps.sortedBy { it.order }.joinToString("") { step ->
                "<li><b>${step.order}.</b> ${escapeHtml(step.description)}</li>"
            }
            row("Steps", "<ol style='margin:2px 0 2px 16px;padding:0'>$stepsHtml</ol>")
        }
        if (ann.errors.isNotEmpty()) {
            val errorsHtml = ann.errors.joinToString("") { err ->
                "<li><code>${escapeHtml(err.exceptionType)}</code> &rarr; ${escapeHtml(err.handling)}</li>"
            }
            row("Errors", "<ul style='margin:2px 0 2px 16px;padding:0'>$errorsHtml</ul>")
        }
        if (ann.notes.isNotEmpty()) {
            row("Notes", ann.notes.joinToString("<br>") { escapeHtml(it) })
        }

        append("</table></body></html>")
    }

    private fun StringBuilder.row(label: String, value: String) {
        append("<tr>")
        append("<td style='color:#888;white-space:nowrap;padding:2px 8px 2px 0;vertical-align:top'><b>$label</b></td>")
        append("<td style='padding:2px 0'>$value</td>")
        append("</tr>")
    }

    private fun escapeHtml(text: String) = text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
}
