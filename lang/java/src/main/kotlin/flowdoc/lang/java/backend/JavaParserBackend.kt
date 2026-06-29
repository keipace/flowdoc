package flowdoc.lang.java.backend

import flowdoc.lang.ParseResult
import flowdoc.lang.SourceFile

/**
 * Java 解析后端 SPI：将 Java 源文件解析为 [ParseResult]（含 CodeUnit 列表）。
 *
 * ### 设计动机（为什么单独抽象一层？）
 * 不同宿主有不同的最优解析策略：
 * - **CLI / 独立工具**：[AstJavaParserBackend]（JavaParser AST，准确无正则歧义）
 * - **IDEA 插件**：`PsiJavaParserBackend`（PSI API，语义正确，支持泛型/内部类/lambda）
 * - **Gradle 插件**：`JavaParserBackend`（JavaParser.org，准确且无 IDE 依赖）
 *
 * `JavaLanguageProvider` 通过构造函数接收此接口，宿主注入具体实现，
 * 避免在宿主无法使用的依赖上编译失败（如 IDEA 插件无法包含 JavaParser.org）。
 *
 * ### 当前实现：
 * 默认使用 [AstJavaParserBackend]，基于 JavaParser AST，准确支持泛型/多行签名/lambda。
 * [RegexJavaParserBackend] 已废弃，保留仅为向后兼容。
 */
interface JavaParserBackend {
    /**
     * 解析 Java 源文件，返回包含 CodeUnit 列表和解析错误的结果。
     *
     * @param file 源文件（含路径、内容、languageId）
     * @return 解析结果（CodeUnit 列表 + 错误列表）
     */
    fun parse(file: SourceFile): ParseResult
}
