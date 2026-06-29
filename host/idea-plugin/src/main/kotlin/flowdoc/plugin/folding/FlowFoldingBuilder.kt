package flowdoc.plugin.folding

import com.intellij.lang.ASTNode
import com.intellij.lang.folding.FoldingBuilderEx
import com.intellij.lang.folding.FoldingDescriptor
import com.intellij.openapi.editor.Document
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiMethod
import com.intellij.psi.util.PsiTreeUtil

/**
 * IDEA 代码折叠支持：将方法体内相邻两条 `// @flow <desc>` 之间的代码行折叠为一个区域。
 *
 * ### 效果示例
 * 展开状态：
 * ```java
 * // @flow 参数校验
 * validateParams();
 * checkAuth();
 * // @flow 业务处理
 * process();
 * ```
 * 折叠后：
 * ```java
 * // @flow 参数校验 { ... }
 * // @flow 业务处理 { ... }
 * ```
 *
 * ### 折叠边界
 * - 起点：`// @flow` 注释行末尾（含换行）
 * - 终点：下一条 `// @flow` 注释行的行首前一字符；
 *         最后一段则延伸至方法体右大括号行的行首前一字符
 *
 * 折叠区域为空（起点 >= 终点）时自动跳过，不创建无意义的折叠。
 */
class FlowFoldingBuilder : FoldingBuilderEx() {

    private val INLINE_FLOW_REGEX = Regex("""//\s*@flow\s+([^.].*)""")

    override fun buildFoldRegions(
        root: PsiElement,
        document: Document,
        quick: Boolean
    ): Array<FoldingDescriptor> {
        val descriptors = mutableListOf<FoldingDescriptor>()
        PsiTreeUtil.findChildrenOfType(root, PsiMethod::class.java).forEach { method ->
            buildForMethod(method, document, descriptors)
        }
        return descriptors.toTypedArray()
    }

    private fun buildForMethod(
        method: PsiMethod,
        document: Document,
        descriptors: MutableList<FoldingDescriptor>
    ) {
        val body = method.body ?: return
        val closingBrace = body.rBrace ?: return

        // 收集方法体内所有 // @flow <desc> 注释（不含 // @flow.xxx 限定形式）
        val flowComments = PsiTreeUtil.findChildrenOfType(body, PsiComment::class.java)
            .filter { isInlineFlowComment(it.text) }
        if (flowComments.isEmpty()) return

        for (i in flowComments.indices) {
            val comment = flowComments[i]
            val commentEndLine = document.getLineNumber(comment.textRange.endOffset)

            // 折叠区域从注释行末尾的下一行开始
            val foldStart = document.getLineEndOffset(commentEndLine)

            // 折叠区域结束于下一个 @flow 注释行的行首（不含）或右大括号行的行首（不含）
            val nextAnchor = if (i < flowComments.size - 1) {
                flowComments[i + 1].textRange.startOffset
            } else {
                closingBrace.textRange.startOffset
            }
            val anchorLine = document.getLineNumber(nextAnchor)
            if (anchorLine <= commentEndLine) continue  // 无可折叠内容

            val foldEnd = document.getLineStartOffset(anchorLine) - 1
            if (foldStart >= foldEnd) continue

            descriptors.add(FoldingDescriptor(comment.node, TextRange(foldStart, foldEnd)))
        }
    }

    /**
     * 折叠占位符文本：显示 `{ N lines }` 提示折叠了多少行。
     * 不在此处重复显示描述，因为 `// @flow <desc>` 行本身已始终可见。
     */
    override fun getPlaceholderText(node: ASTNode): String = " { ... }"

    override fun isCollapsedByDefault(node: ASTNode): Boolean = false

    private fun isInlineFlowComment(text: String): Boolean =
        INLINE_FLOW_REGEX.containsMatchIn(text)
}
