package flowdoc.llm

import flowdoc.core.model.CodeUnit
import flowdoc.core.model.FlowAnnotation

/**
 * Prompt 构建器：将代码单元和注解信息组装为 [LlmPrompt]，供各 LLM 提供者转换为对应 API 格式。
 *
 * 从 llm/openai 上移至此，供 OpenAI、Claude 等所有提供者复用，
 * 避免各实现重复维护相同的 Prompt 措辞。
 *
 * 所有请求使用 system + user 双消息结构：
 * - **systemPrompt**：角色设定 + 输出格式约束（固定，减少格式漂移）
 * - **userMessage**：具体任务（代码 + 上下文）
 */
object PromptBuilder {

    private val DRAFT_SYSTEM_PROMPT = """
        你是一名代码文档专家，擅长分析代码并生成符合 @flow.* 格式的流程注解。
        请严格按照以下格式输出，每行一个 tag，不要输出其他内容：
        @flow.id <唯一标识>
        @flow.summary <一句话描述>
        @flow.actor <参与者1>, <参与者2>
        @flow.step 1 <步骤1描述>
        @flow.step 2 <步骤2描述>
        @flow.call <被调用的flowId>
        @flow.input <输入描述>
        @flow.output <输出描述>
        @flow.error <异常类型> -> <处理方式>
        @flow.note <备注>
    """.trimIndent()

    private val DRIFT_SYSTEM_PROMPT = """
        你是一名代码文档专家，负责评估现有 @flow 注解与代码实现的一致性。
        请严格按照以下格式输出，不要输出其他内容：
        [置信度]: 0.0~1.0 之间的数字（1.0 表示完全确信现有注解准确，0.0 表示完全不一致）
        [推理]: 一句话说明现有注解与代码的差异原因
        [建议注解]:
        @flow.id <id>
        @flow.summary <summary>
        （其他 @flow.* tags，格式与起草注解相同）
    """.trimIndent()

    /**
     * 构建"起草注解"的 Prompt。
     *
     * @param unit 目标代码单元（提供类型名称等基本信息）
     * @param source 代码单元的源码文本（LLM 据此推断流程逻辑）
     * @param context 相关上下文注解（如调用者/被调用者的注解，帮助 LLM 理解业务语境）
     * @return 格式无关的 [LlmPrompt]，供各提供者转换为对应 API 格式
     */
    fun buildDraftPrompt(unit: CodeUnit, source: String, context: List<String>): LlmPrompt {
        val unitType = when (unit) {
            is CodeUnit.ClassUnit  -> "类"
            is CodeUnit.MethodUnit -> "方法"
            is CodeUnit.BlockUnit  -> "代码块"
        }
        val contextSection = if (context.isNotEmpty()) {
            "\n\n相关上下文注解：\n" + context.joinToString("\n\n")
        } else ""

        val userMessage = """
            请为以下 $unitType 生成 @flow.* 格式的流程注解：

            代码名称：${unit.name}
            代码内容：
            ```
            $source
            ```$contextSection

            请直接输出 @flow.* tags，不要有多余解释。
        """.trimIndent()

        return LlmPrompt(DRAFT_SYSTEM_PROMPT, userMessage)
    }

    /**
     * 构建"评估漂移"的 Prompt。
     *
     * @param unit 代码单元（提供名称等基本信息）
     * @param source 代码单元的最新源码文本
     * @param existing 当前源文件中的注解（LLM 会将其与代码对比）
     * @return 格式无关的 [LlmPrompt]，供各提供者转换为对应 API 格式
     */
    fun buildDriftPrompt(unit: CodeUnit, source: String, existing: FlowAnnotation): LlmPrompt {
        val existingText = formatAnnotation(existing)
        val userMessage = """
            请评估以下代码与其现有 @flow 注解之间的一致性，并给出更新建议。

            代码名称：${unit.name}
            代码内容：
            ```
            $source
            ```

            现有注解：
            $existingText

            请按以下格式输出：
            [置信度]: 0.0~1.0 之间的数字
            [推理]: 一句话说明差异原因
            [建议注解]:
            @flow.id <id>
            @flow.summary <summary>
            （其他 @flow.* tags）
        """.trimIndent()

        return LlmPrompt(DRIFT_SYSTEM_PROMPT, userMessage)
    }

    /**
     * 将 [FlowAnnotation] 格式化为裸 @flow.* 标签文本，用于 Drift Prompt 的"现有注解"段落。
     *
     * 输出与 [flowdoc.core.parser.AnnotationSerializer.buildTagLines] 格式一致，
     * 使 LLM 能以相同格式理解和输出注解，降低格式解析难度。
     */
    private fun formatAnnotation(ann: FlowAnnotation): String {
        val sb = StringBuilder()
        sb.appendLine("@flow.id ${ann.flowId}")
        sb.appendLine("@flow.summary ${ann.summary}")
        if (ann.tags.isNotEmpty()) sb.appendLine("@flow.tag ${ann.tags.joinToString(", ")}")
        ann.actors.forEach { sb.appendLine("@flow.actor $it") }
        ann.steps.sortedBy { it.order }.forEach { sb.appendLine("@flow.step ${it.order} ${it.description}") }
        ann.calls.forEach { sb.appendLine("@flow.call $it") }
        ann.inputs.forEach { sb.appendLine("@flow.input $it") }
        ann.outputs.forEach { sb.appendLine("@flow.output $it") }
        ann.errors.forEach { sb.appendLine("@flow.error ${it.exceptionType} -> ${it.handling}") }
        ann.notes.forEach { sb.appendLine("@flow.note $it") }
        return sb.toString().trimEnd()
    }
}
