package flowdoc.core.writeback

import flowdoc.core.model.EditOp
import java.nio.file.Path

/**
 * EditOp 应用器：将一组 [EditOp] 指令应用到文件内容字符串，返回修改后的新内容。
 *
 * ### 设计动机（为什么不直接写文件？）
 * Core 模块遵循"指令生成 / 执行分离"原则（即 D3 决策）：
 * - Core 只生成 [EditOp] 指令（描述"要改什么"）
 * - 宿主（IDE 插件、CLI）负责实际 I/O（执行"怎么改"）
 * - 这样 Core 保持纯函数特性，便于测试和宿主按需决定写文件时机
 *
 * ### 倒序应用的必要性
 * 多个 EditOp 针对同一文件时，必须按行号从大到小（倒序）依次应用，
 * 否则前一个操作插入/删除行后，后续操作的行号偏移量会失效。
 *
 * 例：
 * - Op1：在第 10 行插入 3 行 → 之后第 12 行变成了第 15 行
 * - Op2：删除第 12 行 → 若先执行 Op1，Op2 的行号会错位
 * - 解决：先执行行号大的 Op2，再执行行号小的 Op1
 *
 * ### 使用场景
 * 通常由宿主代码调用：
 * ```kotlin
 * val newContent = EditOpApplier.apply(fileContent, editOps, filePath)
 * Files.writeString(filePath, newContent)
 * ```
 */
object EditOpApplier {

    /**
     * 将 EditOp 列表应用到给定文件内容，返回修改后的内容。
     *
     * 过滤逻辑：只应用 [file] 对应的 op，忽略其他文件的 op（支持批量混合传入）。
     * 排序逻辑：按起始行号倒序，保证行号偏移不会因早期修改而错位。
     *
     * @param content 文件原始内容（整个文件的字符串）
     * @param ops 待应用的 EditOp 列表（可混合不同文件、不同类型的 op）
     * @param file 当前处理的文件路径（用于过滤出属于该文件的 op）
     * @return 所有 op 应用后的新内容字符串
     */
    fun apply(content: String, ops: List<EditOp>, file: Path): String {
        // 检测原文件行尾格式，写回时保持一致，避免破坏 Windows \r\n 格式
        val lineEnding = if (content.contains("\r\n")) "\r\n" else "\n"
        val lines = content.lines().toMutableList()

        val fileOps = ops
            .filter { it.file == file }
            .sortedByDescending { it.startLine }

        for (op in fileOps) {
            applyOp(lines, op)
        }

        return lines.joinToString(lineEnding)
    }

    /**
     * 将单个 [EditOp] 应用到行列表。
     *
     * 三种操作的实现细节：
     *
     * **ReplaceRange**：
     * 1. 将 [startLine, endLine] 范围内的旧行全部移除
     * 2. 将 newText 按行分割后，按逆序插入到 startLine 位置
     *    （逆序插入是因为 `list.add(idx, item)` 会把后续元素后推）
     *
     * **InsertAt**：
     * 在 line 行之前插入文本（逆序插入同上）。
     *
     * **DeleteRange**：
     * 移除 [startLine, endLine] 范围内的所有行。
     *
     * 所有索引使用 coerceIn 做边界保护，防止越界崩溃。
     */
    private fun applyOp(lines: MutableList<String>, op: EditOp) {
        when (op) {
            is EditOp.ReplaceRange -> {
                // 空文件（lines 为空）无行可替换，直接追加新内容
                if (lines.isEmpty()) {
                    op.newText.lines().forEach { lines.add(it) }
                    return
                }
                // coerceIn 上界用 maxOf(0, ...) 防止 lines.size-1 为负（理论上已被 isEmpty 保护，防御冗余）
                val startIdx = (op.startLine - 1).coerceIn(0, lines.size - 1)
                val endIdx   = (op.endLine   - 1).coerceIn(0, lines.size - 1)
                val newLines = op.newText.lines()
                // 先移除旧内容（从 start 连续移除 endIdx-startIdx+1 行）
                repeat(endIdx - startIdx + 1) { lines.removeAt(startIdx) }
                // 再逆序插入新内容（保持新内容的行顺序）
                newLines.reversed().forEach { lines.add(startIdx, it) }
            }
            is EditOp.InsertAt -> {
                // coerceIn 上界为 lines.size（允许在末尾追加）
                val idx = (op.line - 1).coerceIn(0, lines.size)
                val insertLines = op.text.lines()
                insertLines.reversed().forEach { lines.add(idx, it) }
            }
            is EditOp.DeleteRange -> {
                // 空文件无行可删除，直接跳过
                if (lines.isEmpty()) return
                val startIdx = (op.startLine - 1).coerceIn(0, lines.size - 1)
                val endIdx   = (op.endLine   - 1).coerceIn(0, lines.size - 1)
                repeat(endIdx - startIdx + 1) { lines.removeAt(startIdx) }
            }
        }
    }

}
