package flowdoc.lang.java

import flowdoc.core.log.FlowDocLog
import flowdoc.core.model.FlowAnnotation
import flowdoc.core.parser.AnnotationParser

private val log = FlowDocLog.getLogger("lang-java/JavaAnnotationExtractor")

/**
 * Java Javadoc 注释提取器：从 Java 源文件中定位并提取 Javadoc 注释块，
 * 然后委托给 [AnnotationParser] 解析其中的 @flow.* 标签。
 *
 * ### 职责分工（与 JavaParser 的关系）：
 * - [JavaParser]：扫描文件行，识别类/方法声明，协调整体解析流程
 * - [JavaAnnotationExtractor]：专注于"注释块定位"和"注解解析"两件事
 *   （遵循单一职责原则，将注释处理逻辑从 JavaParser 中分离）
 *
 * ### 注释块定位算法（从声明行向上扫描）：
 *
 *   声明行（如 "public void createOrder(...) {"）
 *     ↑ 向上跳过 @Override、@Transactional 等 Java 注解行
 *   @Override              ← 跳过
 *   @Transactional         ← 跳过
 *    * @flow.step 1 校验参数  ← Javadoc 内容
 *    * @flow.id order.create ← Javadoc 内容
 *   斜杠-双星              ← 找到 Javadoc 开始行
 */
class JavaAnnotationExtractor(
    private val extractCommentFn: (String) -> List<String> = AnnotationParser::preprocessComment
) {

    /** 提取到的 Javadoc 块，行号均为 1-based（与 SourceLocation 约定一致）。 */
    data class JavadocBlock(val rawText: String, val startLine: Int, val endLine: Int)

    /**
     * 从文件行列表中提取紧邻声明行上方的 Javadoc 注释块。
     *
     * 定位策略：
     * 1. 从声明行（`declarationLine`）向上扫描
     * 2. 跳过以 `@` 开头的 Java 注解行（如 `@Override`），但不跳过 `@flow` 标签所在行
     * 3. 找到以双星-斜杠结尾的行作为 Javadoc 结束行
     * 4. 继续向上找到以斜杠-星开头的行作为 Javadoc 开始行
     *
     * @param lines 文件的所有行（0-based 索引）
     * @param declarationLine 声明行的索引（0-based），如方法声明所在行
     * @return [JavadocBlock]（行号为 1-based），若未找到则返回 null
     */
    fun extractJavadocBefore(
        lines: List<String>,
        declarationLine: Int
    ): JavadocBlock? {
        // 向上跳过普通 Java 注解行（如 @Override），保留 @flow 相关行
        var idx = declarationLine - 1
        while (idx >= 0 && lines[idx].trim().startsWith("@") &&
            !lines[idx].trim().startsWith("@flow")) {
            idx--
        }

        // 检查当前行是否是 Javadoc 的结束行（以 */ 结尾）
        if (idx < 0 || !lines[idx].trim().endsWith("*/")) {
            log.debug("extractJavadocBefore: no Javadoc end marker above declarationLine=$declarationLine")
            return null
        }

        val endLine = idx
        var startLine = idx
        while (startLine >= 0 && !lines[startLine].trim().startsWith("/*")) startLine--
        if (startLine < 0) {
            log.debug("extractJavadocBefore: no Javadoc start marker found above declarationLine=$declarationLine")
            return null
        }

        val commentLines = lines.subList(startLine, endLine + 1)
        val rawText      = commentLines.joinToString("\n")
        log.debug("extractJavadocBefore: found Javadoc lines ${startLine + 1}..${endLine + 1} (${commentLines.size} line(s))")
        return JavadocBlock(rawText, startLine + 1, endLine + 1)
    }

    /**
     * 将 Javadoc 注释文本解析为 [FlowAnnotation]。
     *
     * 先通过构造函数注入的 [extractCommentFn] 剥离注释边界，
     * 再委托给 [AnnotationParser.parse(lines)] 解析，若无 @flow.* 标签则返回 null。
     *
     * @param rawText Javadoc 原始文本（含 `/**` 和 `*/` 边界）
     * @return 解析出的 FlowAnnotation，若无 @flow 标签则返回 null
     */
    fun parseAnnotation(rawText: String, unitIdHint: String? = null): FlowAnnotation? {
        val lines  = extractCommentFn(rawText)
        val result = AnnotationParser.parse(lines, unitIdHint)
        if (result != null) {
            log.debug("parseAnnotation: flowId=${result.flowId}, summary='${result.summary.take(60)}', " +
                "steps=${result.steps.size}, actors=${result.actors.size}")
        } else {
            log.debug("parseAnnotation: no @flow.* tags in comment (${lines.size} line(s))")
        }
        return result
    }
}
