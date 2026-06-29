package flowdoc.core.parser

import flowdoc.core.log.FlowDocLog
import flowdoc.core.model.FlowAnnotation
import flowdoc.core.model.FlowError
import flowdoc.core.model.FlowStep
import flowdoc.core.model.FlowStepType
import java.util.UUID

private val log = FlowDocLog.getLogger("core/AnnotationParser")

/**
 * 从 Javadoc/KDoc/单行注释中解析 @flow.* 标签，生成 [FlowAnnotation]。
 *
 * ### 解析流程（四步流水线）：
 *
 *   原始注释文本
 *   → ① preprocessComment()  去除注释符号（块注释分隔符、//前缀）
 *   → ② collectTagGroups()   识别 @flow.xxx 标签，合并跨行续行
 *   → ③ buildAnnotation()    将每个标签值解析为对应字段
 *   → FlowAnnotation 对象
 *
 * ### 支持的注释格式：
 * - Javadoc 块注释（斜杠-双星开头，双星-斜杠结尾）
 * - KDoc 块注释（同 Javadoc 格式）
 * - 单行注释：// @flow.xxx 或 /// @flow.xxx
 *
 * ### 容错机制：
 * - 无 @flow.* 标签时返回 null（不污染普通 Javadoc）
 * - 缺少 @flow.id 时自动生成 UUID，保证每个注解都有唯一标识
 * - 遇到格式错误的 step/error 直接跳过，不抛异常
 * - 未知的 @flow.xxx 标签直接忽略（向前兼容）
 */
object AnnotationParser {

    /**
     * 解析注释文本，返回 [FlowAnnotation]。
     *
     * @param rawText 原始注释文本，包含注释符号（如 斜杠-双星 ... 双星-斜杠）
     * @return 解析成功则返回 FlowAnnotation；若文本中无任何 @flow.* 标签则返回 null
     */
    fun parse(rawText: String, unitIdHint: String? = null): FlowAnnotation? {
        val lines = preprocessComment(rawText)
        return parse(lines, unitIdHint)
    }

    /**
     * 从已预处理的纯文本行解析 @flow.* 标签，生成 [FlowAnnotation]。
     *
     * 适用于宿主层（如 LanguageProvider.extractCommentText）已完成注释边界剥离的场景，
     * 避免重复调用 preprocessComment。
     *
     * @param lines 已去除注释符号的纯内容行列表
     * @return 解析成功则返回 FlowAnnotation；若无任何 @flow.* 标签则返回 null
     */
    fun parse(lines: List<String>, unitIdHint: String? = null): FlowAnnotation? {
        if (lines.none { line ->
                val t = line.trimStart()
                t.startsWith("@flow.") || t.matches(Regex("""^@flow\s+.+"""))
            }) {
            log.debug("parse(lines): no @flow tags found, skipping")
            return null
        }
        val tagGroups = collectTagGroups(lines)
        log.debug("parse(lines): found ${tagGroups.size} tag(s): ${tagGroups.map { it.first }.joinToString()}")
        return buildAnnotation(tagGroups, unitIdHint)
    }

    /**
     * 预处理：剥离注释边界符号，返回纯内容行。
     *
     * 处理逻辑：
     * - 块注释（斜杠-双星 开头，双星-斜杠 结尾）：去掉首尾边界符，去掉每行行首的 " * " 前缀
     * - 单行注释（// 或 ///）：去掉每行的 // 或 /// 前缀
     * - 其他格式（如 Python docstring）：原样按行返回
     *
     * 注意：该方法标记为 `internal` 以便在测试中直接验证预处理逻辑。
     */
    fun preprocessComment(raw: String): List<String> {
        val trimmed = raw.trim()
        return when {
            // Javadoc / KDoc 块注释
            trimmed.startsWith("/**") || trimmed.startsWith("/*") -> {
                trimmed
                    .removePrefix("/**").removePrefix("/*")  // 去掉开头
                    .removeSuffix("*/")                        // 去掉结尾
                    .lines()
                    .map { line ->
                        // 去掉每行行首可能有的 " * " 前缀
                        // 例如 "  * @flow.id xxx" → "@flow.id xxx"
                        line.trim().removePrefix("*").trimStart()
                    }
            }
            // 单行注释（KDoc /// 或普通 //）
            trimmed.startsWith("///") || trimmed.startsWith("//") -> {
                trimmed.lines().map { line ->
                    line.trim().removePrefix("///").removePrefix("//").trimStart()
                }
            }
            // 其他格式（如 Python docstring 中的裸文本），直接按行分割
            else -> trimmed.lines()
        }
    }

    /**
     * 将预处理后的文本行按 @flow.xxx 标签分组，并合并续行。
     *
     * ### 续行规则：
     * 紧跟在 @flow.* 标签值后、不以 @ 开头的非空行，视为该标签的续行并合并。
     * 以下情况会终止续行累积：
     * - 遇到空行
     * - 遇到任意 @ 开头的行（包括 @param、@return 等非 flow 标签）
     *
     * ### 裸 @flow 语法：
     * `@flow <text>`（无点号限定符）等价于 `@flow.summary <text>`，
     * 适合作为最简单的方法级流程描述：`@flow 用户下单主流程`。
     *
     * @return 每个元素为 (标签名, 合并后的值字符串)
     */
    private fun collectTagGroups(lines: List<String>): List<Pair<String, String>> {
        // 中间状态：(标签名, 值行列表)
        val groups = mutableListOf<Pair<String, MutableList<String>>>()
        // 是否处于可接受续行的状态：遇到空行或非 @flow.* 的 @ 标签时重置为 false
        var acceptContinuation = false

        for (line in lines) {
            val stripped = line.trimStart()

            // 优先匹配 @flow.xxx 限定标签
            val tagMatch = TAG_PATTERN.find(stripped)
            // 若无限定标签，尝试匹配裸 @flow <text>（不匹配 @flow.xxx）
            val bareMatch = if (tagMatch == null) BARE_FLOW_PATTERN.find(stripped) else null

            when {
                tagMatch != null -> {
                    // 新的 @flow.* 标签：开启新标签组，允许后续续行
                    val tag = tagMatch.groupValues[1]
                    val rest = stripped.substring(tagMatch.value.length).trim()
                    groups.add(Pair(tag, mutableListOf(rest)))
                    acceptContinuation = true
                }
                bareMatch != null -> {
                    // 裸 @flow <text>：等价于 @flow.summary
                    groups.add(Pair("flow.summary", mutableListOf(bareMatch.groupValues[1].trim())))
                    acceptContinuation = true
                }
                stripped.isEmpty() -> {
                    // 空行：终止续行累积，避免空行后的无关内容被误合并
                    acceptContinuation = false
                }
                stripped.startsWith("@") -> {
                    // 非 @flow.* 的其他注解标签（如 @param、@return）：跳过，不作为续行
                    acceptContinuation = false
                }
                acceptContinuation -> {
                    // 续行：紧跟在 @flow.* 标签后的非空、非 @ 开头的行
                    groups.last().second.add(stripped)
                }
            }
        }

        // flow.note 保留换行（多行 note 用 \n 连接）；其他字段用空格合并续行
        return groups.map { (tag, valueLines) ->
            val sep = if (tag == "flow.note") "\n" else " "
            Pair(tag, valueLines.joinToString(sep).trim())
        }
    }

    /** 匹配 @flow.xxx 限定标签的正则，捕获组 1 为标签名（如 "flow.id"） */
    private val TAG_PATTERN = Regex("""^@(flow\.\w+)""")

    /** 匹配裸 @flow <text> 形式（不含点号限定符），捕获组 1 为内容文本 */
    private val BARE_FLOW_PATTERN = Regex("""^@flow\s+(.+)$""")

    /** 匹配 @flow.step 值的正则，捕获组 1 为序号，捕获组 2 为描述（含可选类型/方向标记） */
    private val STEP_PATTERN = Regex("""^(\d+)\s+(.+)$""")

    /** 匹配 [from:xxx] 或 [to:xxx] 方向标记，捕获组 1 为方向（from/to），捕获组 2 为 actor 名称 */
    private val STEP_DIRECTION_PATTERN = Regex("""\[(from|to):([^\]]+)]""")

    /** 匹配 [branch]、[loop]、[catch] 步骤类型标记（大小写不敏感） */
    private val STEP_TYPE_PATTERN = Regex("""\[(branch|loop|catch)]""", RegexOption.IGNORE_CASE)

    /**
     * 将收集到的标签组列表转换为 [FlowAnnotation] 对象。
     *
     * 遍历每个 (标签名, 值) 对，按标签名分发到对应字段。
     * 未识别的标签直接跳过（向前兼容：新版本插件写的注解，旧版本忽略未知标签）。
     */
    private fun buildAnnotation(groups: List<Pair<String, String>>, unitIdHint: String? = null): FlowAnnotation {
        var flowId: String? = null
        var summary = ""
        var layer = ""
        var group = ""
        val actors = mutableListOf<String>()
        val tags   = mutableListOf<String>()
        val steps = mutableListOf<FlowStep>()
        val calls = mutableListOf<String>()
        val inputs = mutableListOf<String>()
        val outputs = mutableListOf<String>()
        val errors = mutableListOf<FlowError>()
        val notes = mutableListOf<String>()

        for ((tag, value) in groups) {
            when (tag) {
                "flow.id"      -> flowId = value.trim()
                "flow.summary" -> summary = value.trim()
                "flow.layer"   -> layer = value.trim()
                "flow.group"   -> group = value.trim()
                // @flow.actor 支持逗号分隔多个参与者，如 "User, Admin, System"
                "flow.actor"   -> actors.addAll(
                    value.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                )
                // @flow.tag 支持逗号分隔多个标签，如 "短信, 外部依赖, 限流"
                "flow.tag"     -> tags.addAll(
                    value.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                )
                // @flow.step 格式："N [type] description"，N 为步骤序号，[type] 为可选类型标记
                "flow.step"    -> parseStep(value)?.let { steps.add(it) }
                "flow.call"    -> if (value.isNotEmpty()) calls.add(value.trim())
                "flow.input"   -> if (value.isNotEmpty()) inputs.add(value.trim())
                "flow.output"  -> if (value.isNotEmpty()) outputs.add(value.trim())
                // @flow.error 格式："ExceptionType -> handling"
                "flow.error"   -> parseError(value)?.let { errors.add(it) }
                "flow.note"    -> if (value.isNotEmpty()) notes.add(value.trim())
                // 未知标签（如 @flow.xxx 是未来版本新增的）：直接忽略
            }
        }

        val resolvedId = if (flowId.isNullOrBlank()) {
            // 优先用 unitIdHint 生成确定性 UUID（同一代码单元每次解析得到相同 ID），
            // 保证用户编辑后索引键不漂移；hint 为空时退回随机 UUID。
            val uuid = if (!unitIdHint.isNullOrBlank()) {
                UUID.nameUUIDFromBytes(unitIdHint.toByteArray(Charsets.UTF_8)).toString()
            } else {
                UUID.randomUUID().toString()
            }
            log.debug("buildAnnotation: @flow.id missing, auto-generated UUID=$uuid (hint='${unitIdHint ?: ""}')")
            uuid
        } else flowId

        log.debug("buildAnnotation: flowId=$resolvedId, summary='${summary.take(60)}', " +
            "actors=${actors.size}, steps=${steps.size}, calls=${calls.size}, errors=${errors.size}, layer='$layer'")

        return FlowAnnotation(
            flowId  = resolvedId,
            summary = summary,
            actors  = actors,
            tags    = tags,
            steps   = steps.sortedBy { it.order },
            calls   = calls,
            inputs  = inputs,
            outputs = outputs,
            errors  = errors,
            notes   = notes,
            layer   = layer,
            group   = group
        )
    }

    /**
     * 解析 @flow.step 标签的值，格式为 "N [type] [from:X] [to:Y] description"。
     *
     * 示例：
     * - "1 校验用户参数" → FlowStep(order=1, description="校验用户参数", type=NORMAL)
     * - "2 [branch] 根据途分支" → FlowStep(order=2, description="根据途分支", type=BRANCH)
     * - "3 [loop] 遍历列表" → FlowStep(order=3, description="遍历列表", type=LOOP)
     * - "4 [catch] 捕获异常" → FlowStep(order=4, description="捕获异常", type=CATCH)
     * - "abc 描述" → null（序号不是数字，跳过）
     */
    private fun parseStep(value: String): FlowStep? {
        val match = STEP_PATTERN.find(value.trim()) ?: return null
        val order = match.groupValues[1].toIntOrNull() ?: return null
        val rawDesc = match.groupValues[2]

        // 提取步骤类型标记 [branch/loop/catch]
        var type = FlowStepType.NORMAL
        var cleaned = STEP_TYPE_PATTERN.replace(rawDesc) { result ->
            type = when (result.groupValues[1].lowercase()) {
                "branch" -> FlowStepType.BRANCH
                "loop"   -> FlowStepType.LOOP
                "catch"  -> FlowStepType.CATCH
                else     -> FlowStepType.NORMAL
            }
            ""
        }.trim()

        // 提取 [from:X] 和 [to:Y] 方向标记
        var from: String? = null
        var to: String? = null
        cleaned = STEP_DIRECTION_PATTERN.replace(cleaned) { result ->
            when (result.groupValues[1]) {
                "from" -> from = result.groupValues[2].trim()
                "to"   -> to = result.groupValues[2].trim()
            }
            ""
        }.trim()

        val desc = cleaned.ifEmpty { rawDesc.trim() }
        return FlowStep(order = order, description = desc, type = type, from = from, to = to)
    }

    /**
     * 解析 @flow.error 标签的值，格式为 "ExceptionType -> handling"。
     *
     * 示例：
     * - "InsufficientStockException -> 解锁库存并返回错误"
     *   → FlowError("InsufficientStockException", "解锁库存并返回错误")
     * - "缺少分隔符" → null（格式不符，跳过）
     *
     * 使用 limit=2 确保 handling 中如果也有 "->" 不会被再次分割。
     */
    private fun parseError(value: String): FlowError? {
        val parts = value.split("->", limit = 2)
        if (parts.size != 2) return null
        val exType = parts[0].trim()
        val handling = parts[1].trim()
        return if (exType.isNotEmpty() && handling.isNotEmpty()) {
            FlowError(exceptionType = exType, handling = handling)
        } else null
    }
}
