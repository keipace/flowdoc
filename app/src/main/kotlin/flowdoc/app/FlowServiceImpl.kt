package flowdoc.app

import flowdoc.core.drift.DriftEngine
import flowdoc.core.index.IndexEngine
import flowdoc.core.model.*
import flowdoc.core.render.CallGraphRenderer
import flowdoc.core.render.DiagramRenderer
import flowdoc.core.render.FlowchartRenderer
import flowdoc.core.render.SequenceRenderer
import flowdoc.core.rules.RuleEngine
import flowdoc.core.log.FlowDocLog
import flowdoc.lang.LanguageProvider
import flowdoc.lang.SourceFile
import flowdoc.llm.LlmProvider
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path

/**
 * [FlowService] 的标准实现，组合各核心引擎处理请求。
 *
 * ### 依赖注入：
 * 通过构造函数接收 [LanguageProvider] 列表和可选的 [LlmProvider]，
 * 由 [FlowServiceFactory] 负责组装（不在此类中创建依赖）。
 *
 * ### 协程处理：
 * LLM 相关操作（`detectDrift`、`draftAnnotation`）内部使用 `runBlocking` 将 suspend 函数
 * 桥接到同步调用，因为 [FlowService] 接口是同步的（宿主调用方不一定支持协程）。
 * 若宿主支持协程，可在 [FlowService] 接口升级为 suspend 方法后去掉 runBlocking。
 *
 * ### LLM 提供者的可选性：
 * `llmProvider` 为 null 时，`detectDrift` 和 `draftAnnotation` 会抛出 [IllegalStateException]，
 * 而其他不依赖 LLM 的功能（解析、渲染、规则检查等）仍然正常工作。
 *
 * @param languageProviders 支持的语言提供者列表（至少一个）
 * @param llmProvider 可选的 LLM 提供者（null 表示不启用 AI 功能）
 * @param renderers 图表渲染器列表；为空时使用内置的三个默认渲染器
 * @param editOpExecutor 可选的 EditOp 执行器；非 null 时 `updateAnnotation` 会自动写回文件
 */
class FlowServiceImpl(
    private val languageProviders: List<LanguageProvider>,
    private val llmProvider: LlmProvider? = null,
    renderers: List<DiagramRenderer> = emptyList(),
    private val editOpExecutor: EditOpExecutor? = null
) : FlowService {

    private val log = FlowDocLog.getLogger("app/FlowServiceImpl")

    private val renderers: List<DiagramRenderer> = renderers.ifEmpty {
        listOf(FlowchartRenderer(), SequenceRenderer(), CallGraphRenderer())
    }

    /**
     * 全量解析项目：扫描文件 → 解析 → 构建索引 → 返回 FlowProject。
     *
     * 解析错误（单个文件）记录日志但不中断整体流程。
     * ClassUnit 中嵌套的 MethodUnit 会同时注册到顶层 units Map 中，
     * 保证通过方法 ID 可以直接查找（而不用先找 ClassUnit 再找方法）。
     */
    override fun parseProject(root: Path, config: ProjectConfig): FlowProject {
        val start = System.currentTimeMillis()
        log.info("parseProject started: root=$root, providers=${languageProviders.map { it.languageId }}")

        val includePatterns = config.includePatterns.ifEmpty {
            languageProviders.flatMap { p ->
                p.supportedExtensions.flatMap { ext -> listOf("**/*.$ext", "*.$ext") }
            }
        }
        log.debug("parseProject: includePatterns=$includePatterns, excludePatterns=${config.excludePatterns}")

        val files = FileScanner.scan(root, includePatterns, config.excludePatterns)
        log.info("parseProject: scanner found ${files.size} file(s)")

        val allUnits     = mutableMapOf<String, CodeUnit>()
        val lastModified = mutableMapOf<Path, Long>()
        var parsedFiles  = 0
        var totalUnits   = 0
        var totalAnns    = 0

        for (file in files) {
            val provider = resolveProvider(file)
            if (provider == null) {
                log.debug("parseProject: no provider for $file, skipping")
                continue
            }
            try {
                val content    = Files.readString(file).replace("\r\n", "\n")
                val sourceFile = SourceFile(file, content, provider.languageId)
                val result     = provider.parse(sourceFile)

                if (result.errors.isNotEmpty()) {
                    result.errors.forEach { err ->
                        log.warn("parse error [${file.fileName}:${err.location.startLine}]: ${err.message}")
                    }
                }

                val fileAnns = result.units.sumOf { it.annotations.size }
                log.debug("parseProject: parsed ${file.fileName} → ${result.units.size} unit(s), $fileAnns annotation(s)")

                for (unit in result.units) {
                    allUnits[unit.id] = unit
                    if (unit is CodeUnit.ClassUnit) {
                        for (method in unit.methods) allUnits[method.id] = method
                    }
                }
                lastModified[file] = Files.getLastModifiedTime(file).toMillis()
                parsedFiles++
                totalUnits += result.units.size
                totalAnns  += fileAnns
            } catch (e: Exception) {
                log.error("parseProject: failed to parse $file", e)
            }
        }

        val index      = IndexEngine.buildIndex(allUnits.values.toList(), lastModified)
        val finalIndex = augmentCallGraphFromProviders(allUnits, index)

        val elapsed = System.currentTimeMillis() - start
        log.info("parseProject completed: $parsedFiles file(s), $totalUnits unit(s), $totalAnns annotation(s), " +
            "${finalIndex.byFlowId.size} flowId(s), ${elapsed}ms | root=$root")

        return FlowProject(root = root, index = finalIndex, units = allUnits)
    }

    /**
     * 增量更新：响应单个文件变更，重新解析该文件并更新索引。
     *
     * 返回新的 [FlowProject]（原对象不被修改，保证不可变性）。
     * units Map 的更新策略：先移除旧文件的所有 unit，再添加新解析的 unit。
     *
     * @param content 文件的最新内容（若非 null，优先使用此内容而非从磁盘读取）
     */
    override fun onFileChanged(event: IndexEvent, project: FlowProject, content: String?): FlowProject {
        val file      = event.file
        val eventType = event::class.simpleName ?: "Unknown"
        log.info("onFileChanged: $eventType file=${file.fileName}, inMemory=${content != null}")

        val newUnits = if (event is IndexEvent.FileDeleted) {
            log.debug("onFileChanged: file deleted, clearing units")
            emptyList()
        } else {
            val units = parseFile(file, content) ?: emptyList()
            log.debug("onFileChanged: re-parsed ${file.fileName} → ${units.size} unit(s)")
            units
        }

        val updatedUnitsMap = project.units.toMutableMap()
        val removed = project.units.values.filter { it.location.file == file }
        removed.forEach { updatedUnitsMap.remove(it.id) }
        log.debug("onFileChanged: removed ${removed.size} old unit(s), adding ${newUnits.size} new unit(s)")

        newUnits.forEach { unit ->
            updatedUnitsMap[unit.id] = unit
            if (unit is CodeUnit.ClassUnit) unit.methods.forEach { m -> updatedUnitsMap[m.id] = m }
        }

        val newIndex = IndexEngine.updateIndex(project.index, event, newUnits)
        log.info("onFileChanged: done, project now has ${newIndex.byFlowId.size} flowId(s)")
        return project.copy(index = newIndex, units = updatedUnitsMap)
    }

    /**
     * 生成流程图/时序图/调用图。
     *
     * 目前所有渲染器只支持 MethodUnit（方法级别），ClassUnit 和 BlockUnit 暂不支持。
     * CLASS_DIAGRAM 类型已留出扩展点但暂未实现。
     */
    override fun getDiagram(
        flowId: String,
        type: DiagramType,
        format: DiagramFormat,
        depth: Int,
        project: FlowProject,
        expandedCallIds: Set<String>,
        implOverrides: Map<String, String>
    ): DiagramOutput {
        log.info("getDiagram: flowId=$flowId, type=$type, format=$format, depth=$depth, implOverrides=${implOverrides.size}")

        val unit = findUnitByFlowId(flowId, project)
        if (unit == null) {
            log.warn("getDiagram: flowId '$flowId' not found in index (${project.index.byFlowId.size} total)")
            return DiagramOutput(type, format, "// flowId '$flowId' 未找到", emptyMap())
        }
        log.debug("getDiagram: unit found: id=${unit.id}, type=${unit::class.simpleName}, loc=${unit.location.file.fileName}:${unit.location.startLine}")

        val methodUnit = unit as? CodeUnit.MethodUnit
        if (methodUnit == null) {
            log.warn("getDiagram: unit ${unit.id} is ${unit::class.simpleName}, only MethodUnit is supported")
            return DiagramOutput(type, format, "// 仅支持方法级别渲染", emptyMap())
        }

        val renderer = renderers.firstOrNull { type in it.supportedTypes }
        if (renderer == null) {
            log.warn("getDiagram: no renderer found for type=$type (available: ${renderers.flatMap { it.supportedTypes }})")
            return DiagramOutput(type, format, "// 不支持的图类型: $type", emptyMap())
        }

        val start  = System.currentTimeMillis()
        val output = renderer.render(methodUnit, project, depth, expandedCallIds, implOverrides)
        log.info("getDiagram: rendered flowId=$flowId type=$type, content=${output.content.length} chars, " +
            "${output.nodeLinks.size} node link(s), callNodeExpansionMap=${output.callNodeExpansionMap.size}, " +
            "multiImplNodes=${output.multiImplExpansionMap.size}, ${System.currentTimeMillis() - start}ms")
        return output
    }

    /**
     * 部分更新注解：将 patch 合并到现有注解中，返回更新后注解和写回 EditOp。
     *
     * 合并规则：patch 中非 null 的字段覆盖原值，null 字段保持原值不变。
     * rawText 字段始终保留原始文本（写回时由 AnnotationSerializer 重新序列化）。
     */
    override fun updateAnnotation(
        flowId: String,
        patch: AnnotationPatch,
        project: FlowProject
    ): UpdateResult {
        log.info("updateAnnotation: flowId=$flowId, patch fields: " +
            "summary=${patch.summary != null}, actors=${patch.actors != null}, " +
            "steps=${patch.steps != null}, calls=${patch.calls != null}")

        val unit = findUnitByFlowId(flowId, project)
            ?: throw IllegalArgumentException("flowId '$flowId' 未找到").also {
                log.warn("updateAnnotation: flowId '$flowId' not found in project")
            }

        val existing = unit.annotations.firstOrNull { it.flowId == flowId }
            ?: throw IllegalArgumentException("代码单元中未找到 flowId '$flowId' 的注解").also {
                log.warn("updateAnnotation: annotation '$flowId' not found in unit ${unit.id}")
            }

        val updated = existing.copy(
            summary = patch.summary ?: existing.summary,
            layer   = patch.layer   ?: existing.layer,
            actors  = patch.actors  ?: existing.actors,
            steps   = patch.steps   ?: existing.steps,
            calls   = patch.calls   ?: existing.calls,
            inputs  = patch.inputs  ?: existing.inputs,
            outputs = patch.outputs ?: existing.outputs,
            errors  = patch.errors  ?: existing.errors,
            notes   = patch.notes   ?: existing.notes
        )

        val provider = resolveProvider(unit.location.file)
            ?: throw IllegalStateException("未找到文件 ${unit.location.file} 的语言提供者").also {
                log.error("updateAnnotation: no provider for ${unit.location.file}")
            }

        val editOps = provider.writeAnnotation(unit, updated)
        log.debug("updateAnnotation: generated ${editOps.size} EditOp(s) for unit=${unit.id}")

        editOpExecutor?.let {
            log.debug("updateAnnotation: executing ${editOps.size} op(s) via executor")
            it.execute(editOps)
        }
        log.info("updateAnnotation: completed flowId=$flowId, ${editOps.size} op(s)")
        return UpdateResult(updatedAnnotation = updated, editOps = editOps)
    }

    /**
     * 按源码位置查找注解（光标悬停触发）。
     *
     * 通过 FlowIndex.byFile 快速定位该文件的所有 flowId，
     * 再逐一检查行号范围是否包含目标行，找到第一个匹配的注解返回。
     */
    override fun searchByLocation(file: Path, line: Int, project: FlowProject): FlowAnnotation? {
        log.debug("searchByLocation: file=${file.fileName}, line=$line")
        val flowIds = project.index.byFile[file]
        if (flowIds == null) {
            log.debug("searchByLocation: file not in index (${project.index.byFile.size} indexed files)")
            return null
        }
        log.debug("searchByLocation: checking ${flowIds.size} flowId(s) in file: $flowIds")
        for (flowId in flowIds) {
            val location = project.index.byFlowId[flowId]?.firstOrNull() ?: continue
            log.debug("searchByLocation: flowId=$flowId range=${location.startLine}..${location.endLine}, query line=$line")
            if (line in location.startLine..location.endLine) {
                val unit = findUnitByFlowId(flowId, project) ?: continue
                val ann  = unit.annotations.firstOrNull { it.flowId == flowId }
                log.info("searchByLocation: hit! file=${file.fileName}:$line → flowId=$flowId")
                return ann
            }
        }
        log.debug("searchByLocation: no match at ${file.fileName}:$line")
        return null
    }

    /**
     * 按关键词搜索注解（全文模糊匹配，大小写不敏感）。
     *
     * 搜索范围：summary、steps 描述、flowId、actors、notes。
     * 不搜索 calls、inputs、outputs、errors（这些字段通常是代码名称，不适合关键词搜索）。
     */
    override fun searchByKeyword(keyword: String, project: FlowProject): List<FlowAnnotation> {
        log.info("searchByKeyword: keyword='$keyword', searching ${project.index.byFlowId.size} flowId(s)")
        val keywordLower = keyword.lowercase()
        val results = project.units.values
            .flatMap { it.annotations }
            .filter { ann ->
                ann.summary.lowercase().contains(keywordLower) ||
                        ann.steps.any { it.description.lowercase().contains(keywordLower) } ||
                        ann.flowId.lowercase().contains(keywordLower) ||
                        ann.actors.any { it.lowercase().contains(keywordLower) } ||
                        ann.notes.any { it.lowercase().contains(keywordLower) }
            }
        log.info("searchByKeyword: found ${results.size} match(es) for '$keyword'")
        return results
    }

    /**
     * 执行漂移检测：调用 LLM 分析最新代码，与现有注解比较，生成漂移报告。
     */
    override fun detectDrift(flowId: String, project: FlowProject): DriftReport {
        log.info("detectDrift: flowId=$flowId")
        val unit = findUnitByFlowId(flowId, project)
            ?: throw IllegalArgumentException("flowId '$flowId' 未找到").also {
                log.warn("detectDrift: flowId '$flowId' not found")
            }
        val existing = unit.annotations.firstOrNull { it.flowId == flowId }
            ?: throw IllegalArgumentException("未找到 flowId '$flowId' 的注解").also {
                log.warn("detectDrift: annotation not found for unit ${unit.id}")
            }
        if (llmProvider == null) {
            log.warn("detectDrift: no LLM provider configured")
            throw IllegalStateException("未配置 LLM 提供者，无法执行漂移检测")
        }
        log.info("detectDrift: calling LLM provider '${llmProvider.providerId}' for unit=${unit.id}")
        val source           = readUnitSource(unit)
        val assessmentResult = runBlocking { llmProvider.assessDrift(unit, source, existing) }
        val llmAssessment    = assessmentResult.getOrElse { e ->
            log.error("detectDrift: LLM assessment failed for flowId=$flowId", e)
            throw IllegalStateException("LLM 漂移评估失败: ${e.message}", e)
        }
        val report = DriftEngine.buildReport(flowId, unit, existing, llmAssessment)
        log.info("detectDrift: completed flowId=$flowId, driftScore=${"%.3f".format(report.driftScore)}, " +
            "${report.driftDetails.size} detail(s)")
        return report
    }

    /** 规则检查直接委托给 RuleEngine */
    override fun checkRules(project: FlowProject, config: RuleConfig): List<RuleViolation> =
        RuleEngine.checkAll(project, config)

    /**
     * 使用 LLM 起草注解：读取方法源码，调用 LLM 生成注解初稿。
     *
     * 适用于没有任何注解的方法，[unitId] 是 [CodeUnit.id]（始终存在）。
     * 生成的注解不会自动写回源文件，由调用方决定是否写回（需再调用 `updateAnnotation`）。
     */
    override fun draftAnnotation(unitId: String, project: FlowProject): FlowAnnotation {
        log.info("draftAnnotation: unitId=$unitId")
        val unit = project.units[unitId]
            ?: throw IllegalArgumentException("未找到 CodeUnit: $unitId").also {
                log.warn("draftAnnotation: unitId '$unitId' not found in project (${project.units.size} total units)")
            }
        if (llmProvider == null) {
            log.warn("draftAnnotation: no LLM provider configured")
            throw IllegalStateException("未配置 LLM 提供者，无法起草注解")
        }
        val source  = readUnitSource(unit)
        val context = unit.annotations.firstOrNull()?.flowId
            ?.let { buildAnnotationContext(it, project) }
            ?: emptyList()
        log.info("draftAnnotation: calling LLM '${llmProvider.providerId}', source=${source.length} chars, " +
            "context=${context.size} related annotation(s)")
        val draftResult = runBlocking { llmProvider.draftAnnotation(unit, source, context) }
        return draftResult.getOrElse { e ->
            log.error("draftAnnotation: LLM failed for unitId=$unitId", e)
            throw IllegalStateException("LLM 起草注解失败: ${e.message}", e)
        }.also { ann ->
            log.info("draftAnnotation: completed unitId=$unitId → flowId=${ann.flowId}, summary='${ann.summary.take(60)}'")
        }
    }

    /**
     * 为指定代码单元生成写入注解所需的 EditOp 列表。
     * 不要求 unitId 已在索引中存在，适用于 draft 写回（方法原本无注解）场景。
     */
    override fun writeAnnotation(unitId: String, annotation: FlowAnnotation, project: FlowProject): List<EditOp> {
        log.info("writeAnnotation: unitId=$unitId, flowId=${annotation.flowId}")
        val unit = project.units[unitId]
            ?: throw IllegalArgumentException("未找到 CodeUnit: $unitId").also {
                log.warn("writeAnnotation: unitId '$unitId' not found (${project.units.size} total units)")
            }
        val provider = resolveProvider(unit.location.file)
            ?: throw IllegalStateException("未找到文件 ${unit.location.file} 的语言提供者").also {
                log.error("writeAnnotation: no provider for ${unit.location.file}")
            }
        val editOps = provider.writeAnnotation(unit, annotation)
        log.info("writeAnnotation: generated ${editOps.size} EditOp(s) for unitId=$unitId")
        return editOps
    }

    // --- 私有辅助方法 ---

    /** 根据文件扩展名遍历 providers，返回第一个声称能处理该文件的提供者 */
    private fun resolveProvider(file: Path): LanguageProvider? {
        val ext = file.fileName.toString().substringAfterLast('.', "").lowercase()
        return languageProviders.firstOrNull { ext in it.supportedExtensions }
    }

    /** 通过 FlowIndex.byFlowIdToUnitId 以 O(1) 复杂度定位含有指定 flowId 的 CodeUnit */
    private fun findUnitByFlowId(flowId: String, project: FlowProject): CodeUnit? {
        val unitId = project.index.byFlowIdToUnitId[flowId] ?: return null
        return project.units[unitId]
    }

    /**
     * 从已解析的 CodeUnit 中提取真实方法调用边，补充到 FlowIndex.callGraph 中。
     *
     * @flow.call 标注的是开发者手动声明的流程调用关系；
     * MethodUnit.callEdges 记录的是代码中实际存在的方法调用关系（仅记录 callee 也有 @flow 注解的边）。
     * 两者合并，使 callGraph 既反映显式声明又反映实际代码结构。
     */
    private fun augmentCallGraphFromProviders(
        allUnits: Map<String, CodeUnit>,
        index: FlowIndex
    ): FlowIndex {
        val allEdges   = CodeUnit.flatten(allUnits.values.toList())
            .filterIsInstance<CodeUnit.MethodUnit>()
            .flatMap { it.callEdges }
        log.debug("augmentCallGraph: ${allEdges.size} raw call edge(s) scanned")

        val extraEdges = mutableMapOf<String, MutableList<String>>()
        for (edge in allEdges) {
            val calleeFlowId  = edge.calleeFlowId ?: continue
            val callerUnit    = allUnits[edge.caller] ?: continue
            val callerFlowId  = callerUnit.annotations.firstOrNull()?.flowId ?: continue
            val existingCallees = index.callGraph[callerFlowId] ?: emptyList()
            val alreadyAdded    = extraEdges[callerFlowId] ?: emptyList()
            if (calleeFlowId !in existingCallees && calleeFlowId !in alreadyAdded) {
                extraEdges.getOrPut(callerFlowId) { mutableListOf() }.add(calleeFlowId)
            }
        }

        if (extraEdges.isEmpty()) {
            log.debug("augmentCallGraph: no extra edges discovered")
            return index
        }
        log.info("augmentCallGraph: added ${extraEdges.values.sumOf { it.size }} extra edge(s) across ${extraEdges.size} caller(s)")

        val mergedCallGraph = index.callGraph.toMutableMap()
        extraEdges.forEach { (caller, callees) ->
            mergedCallGraph[caller] = (mergedCallGraph[caller] ?: emptyList()) + callees
        }
        return index.copy(callGraph = mergedCallGraph)
    }

    /**
     * 从调用图收集相邻单元（callers + callees，深度 1）的注解摘要，
     * 作为 LLM 起草注解时的上下文，帮助 LLM 理解业务语义。
     */
    private fun buildAnnotationContext(flowId: String, project: FlowProject): List<String> {
        val relatedFlowIds = mutableSetOf<String>()
        // callees：该 flowId 调用的其他流程
        project.index.callGraph[flowId]?.forEach { relatedFlowIds.add(it) }
        // callers：调用该 flowId 的其他流程（反向查找）
        project.index.callGraph.forEach { (caller, callees) ->
            if (flowId in callees) relatedFlowIds.add(caller)
        }

        return relatedFlowIds.mapNotNull { fid ->
            val unitId = project.index.byFlowIdToUnitId[fid] ?: return@mapNotNull null
            val unit = project.units[unitId] ?: return@mapNotNull null
            val ann = unit.annotations.firstOrNull { it.flowId == fid } ?: return@mapNotNull null
            buildString {
                appendLine("@flow.id ${ann.flowId}")
                appendLine("@flow.summary ${ann.summary}")
                if (ann.actors.isNotEmpty()) appendLine("@flow.actor ${ann.actors.joinToString(", ")}")
                ann.steps.take(3).forEach { appendLine("@flow.step ${it.order} ${it.description}") }
            }.trimEnd()
        }
    }

    /**
     * 解析文件，返回 CodeUnit 列表。
     *
     * @param content 若非 null，直接使用此内容解析（IDE 实时更新场景）；
     *                否则从磁盘读取（文件保存/全量构建场景）。
     */
    private fun parseFile(file: Path, content: String? = null): List<CodeUnit>? {
        val provider = resolveProvider(file)
        if (provider == null) {
            log.debug("parseFile: no provider for ${file.fileName}")
            return null
        }
        return try {
            val text       = (content ?: Files.readString(file)).replace("\r\n", "\n")
            val sourceFile = SourceFile(file, text, provider.languageId)
            val result     = provider.parse(sourceFile)
            log.debug("parseFile: ${file.fileName} → ${result.units.size} unit(s), ${result.errors.size} error(s)")
            result.units
        } catch (e: Exception) {
            log.error("parseFile: failed to parse ${file.fileName}", e)
            null
        }
    }

    /**
     * 读取代码单元对应的源码文本（仅读取声明行范围，而非整个文件）。
     *
     * 行号范围来自 `unit.location`（startLine ~ endLine，1-based）。
     * 读取失败时返回空字符串（LLM 仍可尝试基于名称生成注解）。
     */
    private fun readUnitSource(unit: CodeUnit): String {
        return try {
            val allLines = Files.readAllLines(unit.location.file)
            val startIdx = (unit.location.startLine - 1).coerceAtLeast(0)
            val endIdx   = unit.location.endLine.coerceAtMost(allLines.size)
            log.debug("readUnitSource: ${unit.location.file.fileName} lines $startIdx..$endIdx (1-based: ${unit.location.startLine}..${unit.location.endLine})")
            allLines.subList(startIdx, endIdx).joinToString("\n")
        } catch (e: Exception) {
            log.warn("readUnitSource: failed to read ${unit.location.file.fileName}", e)
            ""
        }
    }
}
