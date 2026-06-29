package flowdoc.lang.java.backend

import flowdoc.lang.ParseResult
import flowdoc.lang.SourceFile
import flowdoc.lang.java.JavaAnnotationExtractor
import flowdoc.lang.java.JavaParser

/**
 * 基于 JavaParser AST（com.github.javaparser:javaparser-core）的 [JavaParserBackend] 实现。
 *
 * 委托给 [JavaParser] 处理，使用完整 AST 分析替代原正则方案，准确支持：
 * - 泛型参数（`Map<String, Integer>`）
 * - 多行方法签名
 * - 内部 lambda / 匿名类（不会干扰外层类/方法的边界识别）
 * - 正确的 Javadoc 定位（直接从 Comment AST 节点获取，无需向上逐行扫描）
 *
 * 适合 CLI 工具、Gradle 插件等无 IDE 依赖的宿主环境。
 * IDEA 插件可继续使用 `PsiJavaParserBackend`（基于 PSI API）以获得更丰富的语义信息。
 *
 * @param extractor Javadoc 提取器，默认使用 [JavaAnnotationExtractor] 默认实现
 */
class AstJavaParserBackend(
    extractor: JavaAnnotationExtractor = JavaAnnotationExtractor()
) : JavaParserBackend {

    private val parser = JavaParser(extractor)

    override fun parse(file: SourceFile): ParseResult = parser.parse(file)
}
