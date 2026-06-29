package flowdoc.lang.java

import flowdoc.core.log.FlowDocLog
import flowdoc.core.model.CodeUnit
import flowdoc.core.model.EditOp
import flowdoc.core.model.FlowAnnotation
import flowdoc.core.model.SourceLocation
import flowdoc.core.parser.AnnotationSerializer
import flowdoc.lang.LanguageProvider
import flowdoc.lang.ParseResult
import flowdoc.lang.SourceFile
import flowdoc.lang.java.backend.AstJavaParserBackend
import flowdoc.lang.java.backend.JavaParserBackend

private val log = FlowDocLog.getLogger("lang-java/JavaLanguageProvider")

/**
 * Java 语言提供者：实现 [LanguageProvider] SPI，支持 `.java` 文件的解析、注解提取和写回。
 *
 * ### 实现选择：AST 分析，基于 JavaParser 库
 * 使用 [AstJavaParserBackend]（基于 JavaParser AST）进行源文件解析，
 * 准确支持泛型、多行签名、lambda 等复杂语法（见 JavaParser 的实现说明）。
 *
 * ### 注解写回策略（writeAnnotation）：
 * - 已有注解：估算注释块在声明行上方的位置，生成 [EditOp.ReplaceRange] 替换
 * - 无注解：在声明行上方插入新的 Javadoc 块，生成 [EditOp.InsertAt]
 *
 * 注意：位置估算（`estimateCommentLocation`）是近似值，依赖注释行数推算。
 * 若注释位置估算偏差导致写回问题，未来可改为在 JavaParser 中精确记录注释位置。
 *
 * @param backendOverride 注入自定义解析后端（如 IDEA PSI 后端）；
 *   null 时使用 [AstJavaParserBackend] + [JavaAnnotationExtractor]（默认行为）。
 */
class JavaLanguageProvider(
    private val backendOverride: JavaParserBackend? = null
) : LanguageProvider {

    override val languageId: String = "java"
    override val supportedExtensions: Set<String> = setOf("java")

    // lazy 确保 this 完全初始化后再引用 this::extractCommentText（接口默认方法）
    private val backend: JavaParserBackend by lazy {
        backendOverride ?: AstJavaParserBackend(JavaAnnotationExtractor(this::extractCommentText))
    }

    override fun parse(file: SourceFile): ParseResult {
        log.debug("parse: ${file.path.fileName} (${file.content.length} chars)")
        val start  = System.currentTimeMillis()
        val result = backend.parse(file)
        val anns   = result.units.sumOf { it.annotations.size }
        log.info("parse: ${file.path.fileName} → ${result.units.size} unit(s), $anns annotation(s), " +
            "${result.errors.size} error(s), ${System.currentTimeMillis() - start}ms")
        if (result.errors.isNotEmpty()) {
            result.errors.forEach { err ->
                log.warn("parse error in ${file.path.fileName}:${err.location.startLine}: ${err.message}")
            }
        }
        return result
    }

    /**
     * 将注解写回 Java 源文件，生成对应的 [EditOp] 指令列表。
     *
     * 根据目标单元是否已有同 flowId 的注解，选择"替换"或"插入"策略：
     *
     * **替换场景（已有注解）：**
     * 1. 提取现有注解中的非 @flow 内容（如 @param、@return），保留不破坏
     * 2. 估算注释块在源文件中的位置（基于声明行行号和注释行数倒推）
     * 3. 生成 ReplaceRange 指令
     *
     * **插入场景（无注解）：**
     * 1. 检测声明行的缩进
     * 2. 在声明行行号处生成 InsertAt 指令（新注释插入在该行之前）
     */
    override fun writeAnnotation(unit: CodeUnit, annotation: FlowAnnotation): List<EditOp> {
        val existingAnnotation = unit.annotations.firstOrNull { it.flowId == annotation.flowId }

        return if (existingAnnotation != null) {
            log.info("writeAnnotation: REPLACE existing annotation flowId=${annotation.flowId} in unit=${unit.id}")
            val preservedContent = AnnotationSerializer.extractNonFlowContent(unit.originalComment ?: "")
            val commentLocation  = estimateCommentLocation(unit)
            val indent           = detectIndent(unit)
            log.debug("writeAnnotation: replace at lines ${commentLocation.startLine}..${commentLocation.endLine}, " +
                "indent=${indent.length} spaces, preserved=${preservedContent != null}")
            listOf(
                AnnotationSerializer.toEditOp(
                    annotation = annotation,
                    location = commentLocation,
                    indent = indent,
                    preserveNonFlowContent = preservedContent,
                    wrapComment = this::wrapComment
                )
            )
        } else {
            log.info("writeAnnotation: INSERT new annotation flowId=${annotation.flowId} in unit=${unit.id} at line ${unit.location.startLine}")
            val indent = detectIndent(unit)
            listOf(
                AnnotationSerializer.toInsertOp(
                    annotation = annotation,
                    file = unit.location.file,
                    line = unit.location.startLine,
                    indent = indent,
                    wrapComment = this::wrapComment
                )
            )
        }
    }

    /**
     * 估算现有注释块在源文件中的位置（近似值）。
     *
     * 算法：从声明行行号减去注释的行数，得到注释开始行的估计值。
     * 若注释行数无法确定，默认按 3 行估算（/** + 一行内容 + */）。
     *
     * 局限：若注释块实际位置与估算偏差超过 ±1 行，写回会出现位置错误。
     * 更精确的做法是在 JavaParser 中同时记录注释块的起止行号。
     */
    private fun estimateCommentLocation(unit: CodeUnit): SourceLocation {
        val rawLineCount = unit.originalComment?.lines()?.size?.takeIf { it > 0 } ?: 3
        val commentStartLine = (unit.location.startLine - rawLineCount).coerceAtLeast(1)
        return unit.location.copy(
            startLine = commentStartLine,
            startCol = 1,
            endLine = unit.location.startLine - 1,
            endCol = 1
        )
    }

    /**
     * 从代码单元的起始列号推断缩进字符串。
     *
     * 例：startCol = 5 → indent = "    "（4 个空格，列号从 1 开始）
     * 用于在写回时保持注释与声明的缩进对齐。
     */
    private fun detectIndent(unit: CodeUnit): String {
        val col = unit.location.startCol
        return if (col > 1) " ".repeat(col - 1) else ""
    }
}
