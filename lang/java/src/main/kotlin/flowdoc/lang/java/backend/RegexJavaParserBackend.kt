package flowdoc.lang.java.backend

import flowdoc.lang.ParseResult
import flowdoc.lang.SourceFile
import flowdoc.lang.java.JavaAnnotationExtractor

/**
 * @deprecated 已替换为 [AstJavaParserBackend]（基于 JavaParser AST，准确性更高）。
 * 保留此类仅为向后兼容，内部直接委托给 [AstJavaParserBackend]。
 */
@Deprecated("Use AstJavaParserBackend instead", ReplaceWith("AstJavaParserBackend(extractor)"))
class RegexJavaParserBackend(
    extractor: JavaAnnotationExtractor = JavaAnnotationExtractor()
) : JavaParserBackend {

    private val delegate = AstJavaParserBackend(extractor)

    override fun parse(file: SourceFile): ParseResult = delegate.parse(file)
}
