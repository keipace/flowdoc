package flowdoc.cli

import flowdoc.app.EditOpExecutor
import flowdoc.core.model.EditOp
import flowdoc.core.writeback.EditOpApplier
import java.nio.file.Files

/**
 * CLI 宿主的 [EditOpExecutor] 实现：直接将 EditOp 写回文件系统。
 *
 * 执行逻辑：
 * 1. 按文件分组，每个文件只读写一次（避免多个 op 导致重复 I/O）
 * 2. 读取文件当前内容
 * 3. 用 [EditOpApplier.apply] 将所有属于该文件的 op 一次性应用
 * 4. 将结果写回文件（保留原始换行符格式）
 *
 * IDEA 插件不应使用此实现，而应通过 `WriteCommandAction` 写文件以支持 undo/redo。
 */
class FileEditOpExecutor : EditOpExecutor {
    override fun execute(ops: List<EditOp>) {
        ops.groupBy { it.file }.forEach { (file, fileOps) ->
            val content = Files.readString(file)
            val newContent = EditOpApplier.apply(content, fileOps, file)
            Files.writeString(file, newContent)
        }
    }
}
