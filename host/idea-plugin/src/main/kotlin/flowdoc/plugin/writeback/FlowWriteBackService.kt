package flowdoc.plugin.writeback

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFileManager
import flowdoc.core.model.EditOp
import flowdoc.plugin.util.FlowDocLogger

private val log = FlowDocLogger.getLogger("idea/FlowWriteBackService")

/**
 * 将 [EditOp] 列表应用到 IDEA Document，在 [WriteCommandAction] 中执行以支持 Undo。
 *
 * 执行顺序：按 startLine 倒序，避免先修改靠前行导致后续操作行号偏移。
 */
object FlowWriteBackService {

    fun applyEditOps(project: Project, editOps: List<EditOp>) {
        if (editOps.isEmpty()) return
        val sorted = editOps.sortedByDescending { it.startLine }
        val files  = editOps.map { it.file.fileName }.distinct()
        log.info("applyEditOps: applying ${editOps.size} op(s) to $files")

        WriteCommandAction.runWriteCommandAction(project, "FlowDoc: 写回注解", null, {
            for (op in sorted) {
                runCatching { applyOp(op) }.onFailure { e ->
                    log.error("applyEditOps: failed to apply ${op::class.simpleName} at ${op.file.fileName}:${op.startLine}", e)
                }
            }
        })
    }

    private fun applyOp(op: EditOp) {
        val vFile = VirtualFileManager.getInstance().findFileByNioPath(op.file)
            ?: run { log.warn("applyOp: VirtualFile not found for ${op.file}"); return }
        val document = FileDocumentManager.getInstance().getDocument(vFile)
            ?: run { log.warn("applyOp: Document not found for ${vFile.name}"); return }

        val lineCount = document.lineCount

        when (op) {
            is EditOp.InsertAt -> {
                // InsertAt.line 是 1-based，在该行之前插入
                val lineIdx = (op.line - 1).coerceIn(0, lineCount)
                val offset  = if (lineIdx < lineCount) document.getLineStartOffset(lineIdx) else document.textLength
                document.insertString(offset, op.text)
                log.debug("applyOp: InsertAt line=${op.line} in ${vFile.name}")
            }
            is EditOp.ReplaceRange -> {
                val startIdx  = (op.startLine - 1).coerceIn(0, lineCount - 1)
                val startOff  = document.getLineStartOffset(startIdx)
                // 结束偏移取 endLine 之后一行的起始位置（含 endLine 的换行符）
                val endOff = if (op.endLine < lineCount) {
                    document.getLineStartOffset(op.endLine)
                } else {
                    document.textLength
                }
                document.replaceString(startOff, endOff, op.newText)
                log.debug("applyOp: ReplaceRange lines ${op.startLine}..${op.endLine} in ${vFile.name}")
            }
            is EditOp.DeleteRange -> {
                val startIdx = (op.startLine - 1).coerceIn(0, lineCount - 1)
                val startOff = document.getLineStartOffset(startIdx)
                val endOff   = if (op.endLine < lineCount) {
                    document.getLineStartOffset(op.endLine)
                } else {
                    document.textLength
                }
                document.deleteString(startOff, endOff)
                log.debug("applyOp: DeleteRange lines ${op.startLine}..${op.endLine} in ${vFile.name}")
            }
        }
    }
}
