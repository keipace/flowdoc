package flowdoc.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.path
import flowdoc.app.FlowServiceFactory
import flowdoc.app.ProjectConfig
import flowdoc.core.log.FlowDocLog
import flowdoc.core.model.DiagramFormat
import flowdoc.core.model.DiagramType
import flowdoc.core.model.RuleConfig
import flowdoc.core.model.ViolationSeverity
import flowdoc.llm.LlmConfig
import flowdoc.llm.openai.OpenAiLlmProvider
import java.nio.file.Path
import java.nio.file.Paths

private val log = FlowDocLog.getLogger("cli/Commands")

/**
 * `parse` 子命令：扫描项目、解析 @flow 注解并输出统计信息。
 *
 * 典型用法：
 * ```
 * flowdoc parse --root ./src/main/java
 * ```
 *
 * 输出格式：
 * ```
 * 正在解析项目: /path/to/project
 * ========== 解析完成 ==========
 * 扫描文件数: 42
 * 发现 @flow 注解数: 15
 *
 * 注解列表:
 *   [order.create.v1] OrderService.java:23
 * ```
 */
class ParseCommand : CliktCommand(name = "parse", help = "解析项目并统计 @flow 注解") {
    private val root: Path by option("--root", help = "项目根目录（默认为当前目录）")
        .path(mustExist = true, canBeFile = false)
        .default(Paths.get("."))

    override fun run() {
        log.info("ParseCommand: root=$root")
        val service   = FlowServiceFactory.createDefault()
        echo("正在解析项目: $root")
        val start     = System.currentTimeMillis()
        val project   = service.parseProject(root, ProjectConfig())
        val fileCount = project.index.byFile.size
        val flowCount = project.index.byFlowId.size
        log.info("ParseCommand: completed in ${System.currentTimeMillis() - start}ms — $fileCount file(s), $flowCount annotation(s)")
        echo("========== 解析完成 ==========")
        echo("扫描文件数: $fileCount")
        echo("发现 @flow 注解数: $flowCount")
        if (flowCount > 0) {
            echo("\n注解列表:")
            project.index.byFlowId.keys.sorted().forEach { flowId ->
                val loc = project.index.byFlowId[flowId]!!.first()
                echo("  [$flowId] ${loc.file.fileName}:${loc.startLine}")
            }
        }
    }
}

/**
 * `render` 子命令：渲染指定流程的 Mermaid 图表并输出到标准输出。
 *
 * 典型用法：
 * ```
 * flowdoc render order.create.v1 --type flowchart --depth 2
 * flowdoc render order.create.v1 --type sequence
 * flowdoc render order.create.v1 --type call_graph --depth 1
 * ```
 *
 * 输出格式（Mermaid 代码块，可直接复制到 Markdown 文档中）：
 * ````
 * ```mermaid
 * flowchart TD
 *     order_create_v1_start([开始: createOrder])
 *     ...
 * ```
 * ````
 */
class RenderCommand : CliktCommand(name = "render", help = "渲染指定 flow 的流程图") {
    private val flowId: String by argument(help = "要渲染的 flow ID（如 order.create.v1）")
    private val root: Path by option("--root", help = "项目根目录（默认为当前目录）")
        .path(mustExist = true, canBeFile = false)
        .default(Paths.get("."))
    private val type: String by option(
        "--type",
        help = "图表类型：flowchart（流程图）| sequence（时序图）| call_graph（调用图）"
    ).default("flowchart")
    private val depth: Int by option("--depth", help = "子调用展开深度（0 = 只显示当前方法）")
        .int()
        .default(1)

    override fun run() {
        log.info("RenderCommand: flowId=$flowId, root=$root, type=$type, depth=$depth")
        val service     = FlowServiceFactory.createDefault()
        val project     = service.parseProject(root)
        val diagramType = when (type.lowercase()) {
            "sequence"   -> DiagramType.SEQUENCE
            "call_graph" -> DiagramType.CALL_GRAPH
            else         -> DiagramType.FLOWCHART
        }
        val output = service.getDiagram(flowId, diagramType, DiagramFormat.MERMAID, depth, project)
        log.info("RenderCommand: rendered ${output.content.length} chars for flowId=$flowId")
        echo("```mermaid")
        echo(output.content)
        echo("```")
    }
}

/**
 * `check` 子命令：执行规约检查，输出所有违规，可配置 CI 退出码。
 *
 * 典型用法：
 * ```
 * flowdoc check --root ./src              # 只在 ERROR 时退出码为 1
 * flowdoc check --fail-on warning         # WARNING 及以上时退出码为 1
 * ```
 *
 * CI 集成场景：在 CI 流水线中执行此命令，利用退出码判断是否通过，
 * 防止有规约违规的代码合并到主分支。
 *
 * `--fail-on` 选项：
 * - `error`（默认）：只有 ERROR 级别违规时才返回退出码 1
 * - `warning`：WARNING 或 ERROR 级别违规时返回退出码 1
 */
class CheckCommand : CliktCommand(name = "check", help = "检查项目规约违规") {
    private val root: Path by option("--root", help = "项目根目录（默认为当前目录）")
        .path(mustExist = true, canBeFile = false)
        .default(Paths.get("."))
    private val failOn: String by option(
        "--fail-on",
        help = "在此严重程度或以上时退出码为 1（error|warning，默认 error）"
    ).default("error")
    private val maxSteps: Int? by option("--max-steps", help = "单个流程最大步骤数（覆盖默认值 10）")
        .int()
    private val maxSummaryLength: Int? by option("--max-summary-length", help = "summary 最大字符数（覆盖默认值 200）")
        .int()
    private val minCoveragePercent: Int? by option("--min-coverage", help = "注解覆盖率最低百分比（覆盖默认值 0）")
        .int()

    override fun run() {
        log.info("CheckCommand: root=$root, failOn=$failOn")
        val defaultConfig = RuleConfig.default()
        val ruleConfig    = defaultConfig.copy(
            maxSteps           = maxSteps           ?: defaultConfig.maxSteps,
            maxSummaryLength   = maxSummaryLength   ?: defaultConfig.maxSummaryLength,
            minCoveragePercent = minCoveragePercent ?: defaultConfig.minCoveragePercent
        )
        val service    = FlowServiceFactory.createDefault()
        val project    = service.parseProject(root)
        val violations = service.checkRules(project, ruleConfig)
        log.info("CheckCommand: ${violations.size} violation(s), failOn=$failOn")

        if (violations.isEmpty()) {
            echo("规约检查通过，无违规项")
            return
        }

        echo("发现 ${violations.size} 条违规:")
        violations.forEach { v ->
            val icon = if (v.severity == ViolationSeverity.ERROR) "[错误]" else "[警告]"
            echo("$icon [${v.rule}] ${v.location.file.fileName}:${v.location.startLine} - ${v.message}")
        }

        val hasError   = violations.any { it.severity == ViolationSeverity.ERROR }
        val hasWarning = violations.any { it.severity == ViolationSeverity.WARNING }
        val shouldFail = when (failOn.lowercase()) {
            "warning" -> hasError || hasWarning
            else      -> hasError
        }
        if (shouldFail) {
            log.warn("CheckCommand: exiting with code 1 (failOn=$failOn, errors=$hasError, warnings=$hasWarning)")
            throw ProgramResult(1)
        }
    }
}

/**
 * `search` 子命令：按关键词在所有 @flow 注解中搜索，输出匹配的注解摘要。
 *
 * 搜索范围：summary、steps 描述、flowId、actors、notes（大小写不敏感）。
 *
 * 典型用法：
 * ```
 * flowdoc search "下单" --root ./src
 * flowdoc search "OrderService"
 * ```
 *
 * 输出格式（每条注解用 `---` 分隔）：
 * ```
 * 找到 2 个匹配的注解:
 *
 * flow.id: order.create.v1
 * summary: 用户下单主流程
 * actors: 用户, OrderService
 * ---
 * ```
 */
class SearchCommand : CliktCommand(name = "search", help = "按关键字搜索 @flow 注解") {
    private val keyword: String by argument(help = "搜索关键字（支持中英文，大小写不敏感）")
    private val root: Path by option("--root", help = "项目根目录（默认为当前目录）")
        .path(mustExist = true, canBeFile = false)
        .default(Paths.get("."))

    override fun run() {
        log.info("SearchCommand: keyword='$keyword', root=$root")
        val service = FlowServiceFactory.createDefault()
        val project = service.parseProject(root)
        val results = service.searchByKeyword(keyword, project)
        log.info("SearchCommand: ${results.size} match(es) for '$keyword'")

        if (results.isEmpty()) {
            echo("未找到包含关键字 '$keyword' 的注解")
            return
        }

        echo("找到 ${results.size} 个匹配的注解:\n")
        results.forEach { ann ->
            echo("flow.id: ${ann.flowId}")
            echo("summary: ${ann.summary}")
            if (ann.actors.isNotEmpty()) echo("actors: ${ann.actors.joinToString(", ")}")
            echo("---")
        }
    }
}

/**
 * `drift` 子命令：检测指定 flow 的注解是否与当前代码实现存在漂移。
 *
 * 通过调用 LLM 重新分析源码，将 LLM 建议的注解与现有注解对比，
 * 输出各字段的漂移详情和综合漂移分数。
 *
 * 典型用法：
 * ```
 * flowdoc drift order.create.v1 --api-key sk-xxx
 * flowdoc drift order.create.v1 --api-key sk-xxx --model gpt-4o --root ./src
 * ```
 */
class DriftCommand : CliktCommand(name = "drift", help = "检测注解是否与代码实现存在漂移（需要 LLM）") {
    private val flowId: String by argument(help = "要检测的 flow ID")
    private val root: Path by option("--root", help = "项目根目录（默认为当前目录）")
        .path(mustExist = true, canBeFile = false)
        .default(Paths.get("."))
    private val apiKey: String by option("--api-key", help = "LLM API 密钥（OpenAI 或兼容 API）").required()
    private val model: String by option("--model", help = "使用的模型 ID（默认 gpt-4o-mini）")
        .default("gpt-4o-mini")
    private val baseUrl: String? by option("--base-url", help = "API 端点 URL（可选，用于代理或私有部署）")

    override fun run() {
        log.info("DriftCommand: flowId=$flowId, root=$root, model=$model, baseUrl=${baseUrl ?: "default"}")
        val llmConfig   = LlmConfig(apiKey = apiKey, baseUrl = baseUrl, modelId = model)
        val llmProvider = OpenAiLlmProvider(llmConfig)
        val service     = FlowServiceFactory.createDefault(llmProvider)

        echo("正在解析项目: $root")
        val project = service.parseProject(root)
        echo("正在检测 '$flowId' 的注解漂移（调用 LLM: $model）...")

        val report = service.detectDrift(flowId, project)
        log.info("DriftCommand: completed flowId=$flowId, driftScore=${"%.3f".format(report.driftScore)}, details=${report.driftDetails.size}")

        echo("\n========== 漂移检测结果 ==========")
        echo("flow.id: ${report.flowId}")
        echo("漂移分数: ${"%.2f".format(report.driftScore)} （0.0=无漂移，1.0=完全漂移）")

        if (report.driftDetails.isEmpty()) {
            echo("结论: 注解与代码无明显漂移 ✓")
        } else {
            echo("发现 ${report.driftDetails.size} 个字段存在漂移:\n")
            report.driftDetails.forEach { detail ->
                echo("字段: ${detail.field}  [${detail.severity}]")
                echo("  现有: ${detail.existing}")
                echo("  建议: ${detail.suggested}")
            }
        }
    }
}

/**
 * `draft` 子命令：为指定方法调用 LLM 自动起草 @flow 注解初稿。
 *
 * LLM 读取方法源码，推断其业务含义并生成 @flow.* 注解字段，
 * 输出结果供开发者审阅后手动写回源文件（不自动修改文件）。
 *
 * 典型用法：
 * ```
 * flowdoc draft order.create.v1 --api-key sk-xxx
 * flowdoc draft order.create.v1 --api-key sk-xxx --model gpt-4o
 * ```
 */
class DraftCommand : CliktCommand(name = "draft", help = "用 LLM 自动起草 @flow 注解初稿（需要 LLM）") {
    private val unitId: String by argument(help = "目标代码单元 ID（如 com.example.OrderService.createOrder，无注解方法也可用）")
    private val root: Path by option("--root", help = "项目根目录（默认为当前目录）")
        .path(mustExist = true, canBeFile = false)
        .default(Paths.get("."))
    private val apiKey: String by option("--api-key", help = "LLM API 密钥（OpenAI 或兼容 API）").required()
    private val model: String by option("--model", help = "使用的模型 ID（默认 gpt-4o-mini）")
        .default("gpt-4o-mini")
    private val baseUrl: String? by option("--base-url", help = "API 端点 URL（可选，用于代理或私有部署）")

    override fun run() {
        log.info("DraftCommand: unitId=$unitId, root=$root, model=$model")
        val llmConfig   = LlmConfig(apiKey = apiKey, baseUrl = baseUrl, modelId = model)
        val llmProvider = OpenAiLlmProvider(llmConfig)
        val service     = FlowServiceFactory.createDefault(llmProvider)

        echo("正在解析项目: $root")
        val project = service.parseProject(root)
        echo("正在为 '$unitId' 起草注解（调用 LLM: $model）...")

        val draft = service.draftAnnotation(unitId, project)
        log.info("DraftCommand: completed unitId=$unitId → flowId=${draft.flowId}")

        echo("\n========== 注解初稿 ==========")
        echo("@flow.id ${draft.flowId}")
        if (draft.summary.isNotBlank()) echo("@flow.summary ${draft.summary}")
        if (draft.actors.isNotEmpty()) echo("@flow.actor ${draft.actors.joinToString(", ")}")
        draft.steps.forEach { step -> echo("@flow.step ${step.order} ${step.description}") }
        draft.calls.forEach { call -> echo("@flow.call $call") }
        draft.inputs.forEach { input -> echo("@flow.input $input") }
        draft.outputs.forEach { output -> echo("@flow.output $output") }
        draft.errors.forEach { err -> echo("@flow.error ${err.exceptionType} -> ${err.handling}") }
        draft.notes.forEach { note -> echo("@flow.note $note") }
        echo("\n[提示] 以上为 LLM 生成的注解初稿，请人工审阅后写回源文件")
    }
}
