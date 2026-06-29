package flowdoc.core.parser

import flowdoc.core.model.EditOp
import flowdoc.core.model.FlowAnnotation
import flowdoc.core.model.FlowStepType
import flowdoc.core.model.SourceLocation
import java.nio.file.Path

/**
 * 将 [FlowAnnotation] 序列化回 Javadoc 注释文本，并生成对应的 [EditOp] 指令。
 *
 * ### 职责分工：
 * - [AnnotationParser]：注释文本 → FlowAnnotation（读方向）
 * - [AnnotationSerializer]：FlowAnnotation → 注释文本 + EditOp（写方向）
 *
 * ### 非破坏性写回原则：
 * 原注释中的非 @flow.* 内容（如 @param、@return、普通描述）会被保留，
 * 并放置在 @flow.* 标签之前输出，避免破坏已有的 Javadoc 文档。
 *
 * ### Tag 输出顺序（固定，保证每次写回结果一致）：
 * id → summary → layer → tag → actor → step → call → input → output → error → note
 */
object AnnotationSerializer {

    /**
     * 将 [FlowAnnotation] 序列化为 Javadoc 注释字符串（默认 Javadoc 格式）。
     *
     * 输出示例：
     *
     *     indent + [Javadoc 开头]
     *     indent +  * @flow.id order.create.v1
     *     indent +  * @flow.summary 用户下单主流程
     *     indent +  * @flow.actor 用户, OrderService
     *     indent +  * @flow.step 1 校验参数
     *     indent + [Javadoc 结尾]
     *
     * @param annotation 要序列化的注解对象
     * @param indent 行首缩进字符串（与源码中的方法缩进对齐）
     * @param preserveNonFlowContent 要保留的非 @flow.* 内容（放在 @flow.* 之前）
     */
    fun serialize(
        annotation: FlowAnnotation,
        indent: String = "",
        preserveNonFlowContent: String? = null
    ): String = javadocWrap(buildTagLines(annotation, preserveNonFlowContent), indent)

    /**
     * 生成 [EditOp.ReplaceRange] 指令，将源文件中旧的注释区域替换为新序列化文本。
     *
     * @param annotation 新注解内容
     * @param location 旧注释块在源文件中的位置（由 JavaParser 提供）
     * @param indent 行首缩进
     * @param preserveNonFlowContent 要保留的非 flow 内容
     * @param wrapComment 将标签行包装成完整注释块的函数；默认使用 Javadoc 格式。
     *   其他语言的 [flowdoc.lang.LanguageProvider] 传入 `this::wrapComment` 以使用语言特定格式。
     */
    fun toEditOp(
        annotation: FlowAnnotation,
        location: SourceLocation,
        indent: String = "",
        preserveNonFlowContent: String? = null,
        wrapComment: (List<String>, String) -> String = { lines, ind -> javadocWrap(lines, ind) }
    ): EditOp.ReplaceRange {
        val newText = wrapComment(buildTagLines(annotation, preserveNonFlowContent), indent)
        return EditOp.ReplaceRange(
            file = location.file,
            startLine = location.startLine,
            endLine = location.endLine,
            newText = newText
        )
    }

    /**
     * 生成 [EditOp.InsertAt] 指令，在方法声明行上方插入全新的注释块。
     *
     * @param annotation 要插入的注解
     * @param file 目标文件路径
     * @param line 插入位置（方法声明行的行号，注释会插入在该行之前）
     * @param indent 行首缩进
     * @param wrapComment 将标签行包装成完整注释块的函数；默认使用 Javadoc 格式。
     */
    fun toInsertOp(
        annotation: FlowAnnotation,
        file: Path,
        line: Int,
        indent: String = "",
        wrapComment: (List<String>, String) -> String = { lines, ind -> javadocWrap(lines, ind) }
    ): EditOp.InsertAt {
        val newText = wrapComment(buildTagLines(annotation), indent)
        return EditOp.InsertAt(file = file, line = line, text = newText)
    }

    /**
     * 将注解字段序列化为标签行列表（不含注释边界符）。
     *
     * 空字符串表示分隔空行（在 [javadocWrap] 中会渲染为 `indent *`）。
     * [flow.note] 中的换行符（`\n`）会被展开为多行（首行带标签，后续行为续行）。
     */
    private fun buildTagLines(
        annotation: FlowAnnotation,
        preserveNonFlowContent: String? = null
    ): List<String> {
        val lines = mutableListOf<String>()

        if (!preserveNonFlowContent.isNullOrBlank()) {
            preserveNonFlowContent.lines().forEach { lines.add(it) }
            lines.add("")  // 非 flow 内容与 flow 标签之间的分隔空行
        }

        lines.add("@flow.id ${annotation.flowId}")

        if (annotation.summary.isNotBlank()) {
            lines.add("@flow.summary ${annotation.summary}")
        }

        if (annotation.layer.isNotBlank()) {
            lines.add("@flow.layer ${annotation.layer}")
        }

        if (annotation.tags.isNotEmpty()) {
            lines.add("@flow.tag ${annotation.tags.joinToString(", ")}")
        }

        if (annotation.actors.isNotEmpty()) {
            lines.add("@flow.actor ${annotation.actors.joinToString(", ")}")
        }

        // 只序列化 Javadoc 步骤（location == null）；内联步骤定义在代码中，不回写 Javadoc
        annotation.steps.filter { it.location == null }.sortedBy { it.order }.forEach { step ->
            val typePart = when (step.type) {
                FlowStepType.BRANCH -> "[branch] "
                FlowStepType.LOOP   -> "[loop] "
                FlowStepType.CATCH  -> "[catch] "
                FlowStepType.NORMAL -> ""
            }
            val directionPart = buildString {
                if (step.from != null) append("[from:${step.from}] ")
                if (step.to != null) append("[to:${step.to}] ")
            }
            lines.add("@flow.step ${step.order} ${typePart}${directionPart}${step.description}")
        }

        annotation.calls.forEach   { lines.add("@flow.call $it") }
        annotation.inputs.forEach  { lines.add("@flow.input $it") }
        annotation.outputs.forEach { lines.add("@flow.output $it") }

        annotation.errors.forEach { error ->
            lines.add("@flow.error ${error.exceptionType} -> ${error.handling}")
        }

        annotation.notes.forEach { note ->
            // note 内部可能含 \n（D-08 多行 note 修复），展开为首行 + 续行
            val noteLines = note.split("\n")
            lines.add("@flow.note ${noteLines.first()}")
            noteLines.drop(1).forEach { lines.add(it) }
        }

        return lines
    }

    /** 将标签行包装为 Javadoc 格式注释块（`/** ... */`），末尾含换行以保证插入后与方法声明分行。 */
    private fun javadocWrap(tagLines: List<String>, indent: String): String {
        val sb = StringBuilder()
        sb.appendLine("$indent/**")
        tagLines.forEach { line ->
            if (line.isEmpty()) sb.appendLine("$indent *") else sb.appendLine("$indent * $line")
        }
        sb.appendLine("$indent */")
        return sb.toString()
    }

    /**
     * 从原始注释文本中提取非 @flow.* 的内容（如 @param、@return 等标准 Javadoc 标签）。
     *
     * 写回时调用此方法，确保已有的非 flow 注释不被丢失。
     * 如果原注释中完全没有非 flow 内容，返回 null（序列化时则不输出保留段）。
     */
    fun extractNonFlowContent(rawText: String): String? {
        // 复用 AnnotationParser 的预处理去掉注释边界符号
        // 注意：preprocessComment 未来若移至 LanguageProvider SPI（见 D-07），此处需同步调整
        val lines: List<String> = AnnotationParser.preprocessComment(rawText)
        val bareFlowRe = Regex("""^@flow\s+.*""")
        val nonFlowLines = lines.filter { line ->
            val trimmed = line.trimStart()
            trimmed.isNotEmpty() &&
                !trimmed.startsWith("@flow.") &&
                !trimmed.matches(bareFlowRe)
        }
        return if (nonFlowLines.isEmpty()) null else nonFlowLines.joinToString("\n")
    }
}
