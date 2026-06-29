package flowdoc.lang

import flowdoc.core.model.CodeUnit
import flowdoc.core.model.EditOp
import flowdoc.core.model.FlowAnnotation
import flowdoc.core.parser.AnnotationParser
import java.nio.file.Path

/**
 * 源文件封装，携带文件内容与语言标识。
 *
 * @property path 文件的绝对路径（用于 SourceLocation 和 EditOp 定位）
 * @property content 文件的完整文本内容（由调用方读取后传入）
 * @property languageId 语言标识符（如 "java"、"kotlin"），与 [LanguageProvider.languageId] 对应
 */
data class SourceFile(
    val path: Path,
    val content: String,
    val languageId: String
)

/**
 * 解析错误，不通过异常传递，而是作为返回值的一部分。
 *
 * 这种设计允许解析器在遇到单个语法错误时继续处理其余代码，
 * 而不是因为一个文件的错误就中断整个项目解析。
 *
 * @property message 人类可读的错误描述
 * @property location 错误发生的源码位置（用于 IDE 展示）
 */
data class ParseError(
    val message: String,
    val location: flowdoc.core.model.SourceLocation
)

/**
 * 解析结果，包含成功解析的 CodeUnit 列表和遇到的错误列表。
 *
 * 两者可以同时非空：例如解析了 10 个方法，其中 8 个成功，2 个报错。
 *
 * @property units 解析成功的代码单元列表
 * @property errors 解析过程中遇到的错误（不影响其他单元的解析）
 */
data class ParseResult(
    val units: List<CodeUnit>,
    val errors: List<ParseError>
)

/**
 * 语言提供者 SPI（Service Provider Interface），定义各语言解析实现必须满足的契约。
 *
 * ### 职责范围：
 * LanguageProvider 是 lang 层的核心抽象，负责：
 * 1. **解析**源文件 → CodeUnit 树（`parse`）：注解提取和调用边收集均在此阶段完成
 * 2. **写回**注解 → EditOp 列表（`writeAnnotation`）
 * 3. **迁移**旧版注解格式（`migrateAnnotation`）
 *
 * ### 扩展新语言：
 * 实现此接口并注册到 FlowServiceFactory 即可支持新语言（如 Kotlin、Python）：
 * ```kotlin
 * class KotlinLanguageProvider : LanguageProvider {
 *     override val languageId = "kotlin"
 *     override val supportedExtensions = setOf("kt", "kts")
 *     ...
 * }
 * ```
 *
 * ### 错误处理原则：
 * - `parse()` 遇到语法错误不应抛异常，而是记录到 [ParseResult.errors]
 * - 其他方法遇到不可处理的情况可以抛 IllegalArgumentException，但不应抛 IO 异常
 */
interface LanguageProvider {

    /** 语言标识，如 "java"、"kotlin"，全局唯一 */
    val languageId: String

    /** 支持的文件扩展名（不含点号），如 setOf("java")、setOf("kt", "kts") */
    val supportedExtensions: Set<String>

    /**
     * 判断此提供者是否能处理指定文件（默认按扩展名匹配）。
     *
     * 调用 [parse] 前应先调用此方法确认文件归属，避免用错误的解析器处理文件。
     * 若语言需要更复杂的文件识别逻辑（如 shebang 行检测），可重写此方法。
     */
    fun canParse(file: SourceFile): Boolean =
        file.path.fileName.toString().substringAfterLast('.', "").lowercase() in supportedExtensions

    /**
     * 解析源文件，返回 CodeUnit 列表和解析错误列表。
     *
     * 注解提取和调用边收集均在此阶段完成，结果分别存入
     * [flowdoc.core.model.CodeUnit.annotations] 和 [flowdoc.core.model.CodeUnit.MethodUnit.callEdges]。
     *
     * 遇到语法错误不应抛异常，而是记录到 [ParseResult.errors] 中，
     * 让解析过程继续处理文件的其余部分。
     *
     * @param file 封装了路径、内容和语言 ID 的源文件对象；调用前应先通过 [canParse] 确认
     * @return 解析结果（CodeUnit 列表 + 错误列表）
     */
    fun parse(file: SourceFile): ParseResult

    /**
     * 将注解写回源文件，返回 EditOp 指令列表（不直接执行 I/O）。
     *
     * 两种情况：
     * - 已有注解：生成 [flowdoc.core.model.EditOp.ReplaceRange] 替换旧注释块
     * - 无注解：生成 [flowdoc.core.model.EditOp.InsertAt] 在声明行前插入新注释
     *
     * 宿主（IDE 插件、CLI）负责实际执行返回的 EditOp 列表。
     *
     * @param unit 目标代码单元
     * @param annotation 要写回的注解内容
     * @return EditOp 列表，由宿主执行后文件内容随之改变
     */
    fun writeAnnotation(unit: CodeUnit, annotation: FlowAnnotation): List<EditOp>

    /**
     * 剥离注释边界符号，返回纯内容行列表（parse 方向）。
     *
     * 默认实现委托给 [AnnotationParser.preprocessComment]，处理 Javadoc/KDoc/单行注释格式。
     * 其他语言（如 Python `#`、Go `//`）的 Provider 可覆盖此方法，
     * 使 core 层 [AnnotationParser] 只处理纯文本，不感知语言格式细节。
     *
     * @param rawComment 包含注释边界的原始注释文本
     * @return 已剥离边界的纯文本行列表
     */
    fun extractCommentText(rawComment: String): List<String> =
        AnnotationParser.preprocessComment(rawComment)

    /**
     * 将标签行列表包装为完整的注释块文本（write 方向）。
     *
     * 默认实现生成 Javadoc 格式（`/** ... */`）。
     * 其他语言（如 Python `"""` 或 Go `//`）的 Provider 可覆盖此方法，
     * 使 [flowdoc.core.parser.AnnotationSerializer] 无需关心具体注释格式。
     *
     * @param tagLines `@flow.*` 标签行及保留内容行（空字符串表示分隔空行）
     * @param indent   行首缩进字符串（与源码声明行对齐）
     * @return 完整的注释块文本
     */
    fun wrapComment(tagLines: List<String>, indent: String = ""): String {
        val sb = StringBuilder()
        sb.appendLine("$indent/**")
        tagLines.forEach { line ->
            if (line.isEmpty()) sb.appendLine("$indent *") else sb.appendLine("$indent * $line")
        }
        sb.appendLine("$indent */")
        return sb.toString()
    }

    /**
     * 将注解文本从旧版本格式迁移到新版本格式（默认直接返回原文）。
     *
     * 当 FlowAnnotation 的格式规范升级时（version 字段变化），
     * 实现方可重写此方法来做格式转换，而不必修改所有历史注释。
     *
     * @param raw 原始注释文本
     * @param fromVersion 当前版本号
     * @param toVersion 目标版本号
     * @return 迁移后的注释文本
     */
    fun migrateAnnotation(raw: String, fromVersion: Int, toVersion: Int): String = raw
}
