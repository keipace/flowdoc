package flowdoc.core.model

import java.nio.file.Path

/**
 * 源码位置，精确到行列，贯穿整个系统用于定位代码元素。
 *
 * 行列号均从 1 开始（与主流 IDE 和 LSP 协议保持一致）。
 * 该对象在索引、渲染、EditOp 等模块中大量传递，用于：
 *   - IDE 跳转（点击图节点 → 定位到对应方法）
 *   - EditOp 精确写回（确定要替换/插入的文本范围）
 *   - 规则违规报告（告知用户哪一行违规）
 */
data class SourceLocation(
    /** 文件的绝对路径 */
    val file: Path,
    /** 起始行号（从 1 开始） */
    val startLine: Int,
    /** 起始列号（从 1 开始） */
    val startCol: Int,
    /** 结束行号（含，从 1 开始） */
    val endLine: Int,
    /** 结束列号（含，从 1 开始） */
    val endCol: Int
)
