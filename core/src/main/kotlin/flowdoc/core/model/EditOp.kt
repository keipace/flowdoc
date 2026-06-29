package flowdoc.core.model

import java.nio.file.Path

/**
 * 对源文件的原子编辑操作，是 FlowDoc 写回机制的核心抽象。
 *
 * ### 设计动机（决策 D3）：
 * Core 层不直接写文件，而是生成 EditOp 指令列表，
 * 由宿主层（IDE 插件 / CLI / LSP）负责实际执行。
 * 好处：
 *   - 保证 undo 支持（IDEA 的 WriteCommandAction / VSCode 的 TextEdit）
 *   - 宿主可以用原生方式执行，避免格式化被破坏
 *   - Core 代码无需依赖文件 I/O，便于单元测试
 *
 * ### 多操作的执行顺序：
 * 执行 EditOp 列表时必须按行号 **倒序** 排列，否则先修改靠前行会导致
 * 后续操作的行号偏移，参见 [flowdoc.core.writeback.EditOpApplier]。
 */
sealed class EditOp {
    abstract val file: Path
    abstract val startLine: Int

    /**
     * 替换操作：将源文件 [startLine] 到 [endLine] 行范围内的内容替换为 [newText]。
     *
     * 最常见的操作，用于更新已有的 Javadoc 注释块。
     * 行号从 1 开始，[endLine] 为包含端（整行替换）。
     */
    data class ReplaceRange(
        override val file: Path,
        override val startLine: Int,
        val endLine: Int,
        /** 替换后的新文本（可以是多行） */
        val newText: String
    ) : EditOp()

    /**
     * 插入操作：在 [line] 行之前插入 [text]。
     *
     * 用于为无注解的方法添加全新的 Javadoc 注释块。
     */
    data class InsertAt(
        override val file: Path,
        /** 插入位置的行号（从 1 开始，在该行之前插入） */
        val line: Int,
        /** 要插入的文本 */
        val text: String
    ) : EditOp() {
        override val startLine: Int get() = line
    }

    /**
     * 删除操作：删除 [startLine] 到 [endLine] 行范围内的内容。
     *
     * 目前主要用于删除旧版注解的冗余行，较少单独使用。
     */
    data class DeleteRange(
        override val file: Path,
        override val startLine: Int,
        val endLine: Int
    ) : EditOp()
}
