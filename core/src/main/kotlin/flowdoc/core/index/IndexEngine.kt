package flowdoc.core.index

import flowdoc.core.log.FlowDocLog
import flowdoc.core.model.*
import java.nio.file.Path

private val log = FlowDocLog.getLogger("core/IndexEngine")

/**
 * 索引引擎，负责从 [CodeUnit] 列表构建/增量更新 [FlowIndex]。
 *
 * ### 两种操作模式：
 *
 * **全量构建** [buildIndex]：项目首次解析时调用，遍历所有 CodeUnit 建立完整索引。
 * 时间复杂度 O(N)，N 为所有注解数。
 *
 * **增量更新** [updateIndex]：文件变更时调用，只处理变更文件，其余文件的索引保持不变。
 * 目标响应时间 < 200ms（NFR 要求）。
 *
 * ### 不可变设计：
 * 每次更新返回新的 [FlowIndex] 对象，不原地修改，保证并发安全。
 */
object IndexEngine {

    /**
     * 全量构建索引。
     *
     * 遍历所有 CodeUnit（包括 ClassUnit 内嵌套的 MethodUnit），
     * 将每个有 @flow 注解的单元登记到各维度索引中。
     *
     * @param units 扁平化的 CodeUnit 列表（包含 ClassUnit、MethodUnit、BlockUnit）
     * @param lastModified 文件路径 → 最后修改时间戳，用于后续增量更新的比较基准
     */
    fun buildIndex(units: List<CodeUnit>, lastModified: Map<Path, Long> = emptyMap()): FlowIndex {
        val start = System.currentTimeMillis()
        log.debug("buildIndex started: ${units.size} unit(s)")

        val byFlowId         = mutableMapOf<String, MutableList<SourceLocation>>()
        val byFlowIdToUnitId = mutableMapOf<String, String>()
        val byFile           = mutableMapOf<Path, MutableList<String>>()
        val byName           = mutableMapOf<String, MutableList<String>>()
        val callGraph        = mutableMapOf<String, MutableList<String>>()
        val actorIndex       = mutableMapOf<String, MutableList<String>>()

        indexUnit(units, byFlowId, byFlowIdToUnitId, byFile, byName, callGraph, actorIndex)

        val index = FlowIndex(
            byFlowId         = byFlowId.mapValues { it.value.toList() },
            byFlowIdToUnitId = byFlowIdToUnitId,
            byFile           = byFile.mapValues { it.value.toList() },
            byName           = byName.mapValues { it.value.toList() },
            callGraph        = callGraph.mapValues { it.value.toList() },
            actorIndex       = actorIndex.mapValues { it.value.toList() },
            lastModified     = lastModified
        )
        log.info("buildIndex completed: ${index.byFlowId.size} flowId(s), ${index.byFile.size} file(s), " +
            "${index.callGraph.size} call-edge group(s), ${System.currentTimeMillis() - start}ms")
        if (index.byFlowId.isNotEmpty()) {
            log.debug("flowIds indexed: ${index.byFlowId.keys.sorted().joinToString()}")
        }
        return index
    }

    /**
     * 增量更新索引：根据文件变更事件，只更新受影响的索引条目。
     *
     * 三种事件的处理策略：
     * - FileAdded：把新文件的 unit 追加进索引
     * - FileModified：先清除该文件的旧索引，再加入新解析结果
     * - FileDeleted：清除该文件的所有索引条目
     *
     * @param index 当前的索引快照
     * @param event 文件变更事件
     * @param newUnits 文件重新解析后得到的 CodeUnit 列表（FileDeleted 时为空列表）
     */
    fun updateIndex(
        index: FlowIndex,
        event: IndexEvent,
        newUnits: List<CodeUnit>
    ): FlowIndex {
        val start     = System.currentTimeMillis()
        val eventType = event::class.simpleName ?: "Unknown"
        log.info("updateIndex: $eventType file=${event.file.fileName}, newUnits=${newUnits.size}")

        val oldFlowIds = index.byFile[event.file] ?: emptyList()
        log.debug("updateIndex: removing ${oldFlowIds.size} old flowId(s): ${oldFlowIds.joinToString()}")

        val updated = when (event) {
            is IndexEvent.FileAdded, is IndexEvent.FileModified -> {
                val changedUnits = newUnits.filter { it.location.file == event.file }
                mergeIndex(index, changedUnits, event.file, isDelete = false)
            }
            is IndexEvent.FileDeleted -> {
                mergeIndex(index, emptyList(), event.file, isDelete = true)
            }
        }
        val newFlowIds = updated.byFile[event.file] ?: emptyList()
        log.info("updateIndex completed: ${updated.byFlowId.size} flowId(s) total, " +
            "${newFlowIds.size} in changed file, ${System.currentTimeMillis() - start}ms")
        return updated
    }

    /**
     * 对单个 [CodeUnit] 建立索引条目。
     *
     * [seenFidUnitId] 用于防止同一 (flowId, unitId) 组合被重复登记
     * （ClassUnit 与其 MethodUnit 经 flatten 展开后可能包含相同 unit）。
     * 不同 unit 持有相同 flowId 时，所有位置都追加进 byFlowId 列表，
     * 由 RULE-05 检测重复；byFlowIdToUnitId 仅保留首次出现的 unitId。
     */
    private fun indexUnit(
        unit: CodeUnit,
        seenFidUnitId:    MutableSet<Pair<String, String>>,
        byFlowId:         MutableMap<String, MutableList<SourceLocation>>,
        byFlowIdToUnitId: MutableMap<String, String>,
        byFile:           MutableMap<Path, MutableList<String>>,
        byName:           MutableMap<String, MutableList<String>>,
        callGraph:        MutableMap<String, MutableList<String>>,
        actorIndex:       MutableMap<String, MutableList<String>>
    ) {
        val file = unit.location.file

        for (ann in unit.annotations) {
            val fid = ann.flowId

            // 同一 (flowId, unitId) 组合只登记一次，防止嵌套展开导致重复
            if (!seenFidUnitId.add(fid to unit.id)) continue

            byFlowId.getOrPut(fid) { mutableListOf() }.add(unit.location)
            byFlowIdToUnitId.putIfAbsent(fid, unit.id)  // 首次出现的 unitId 优先
            byFile.getOrPut(file) { mutableListOf() }.add(fid)
            byName.getOrPut(unit.name) { mutableListOf() }.add(fid)

            for (actor in ann.actors) {
                actorIndex.getOrPut(actor) { mutableListOf() }.add(fid)
            }

            if (ann.calls.isNotEmpty()) {
                callGraph.getOrPut(fid) { mutableListOf() }.addAll(ann.calls)
            }
        }
    }

    /**
     * 合并索引：先移除指定文件的旧索引条目，再追加新 unit 的索引。
     *
     * ### 处理步骤：
     * 1. 从 byFlowId 中过滤掉属于 changedFile 的 SourceLocation
     * 2. 统计哪些 flowId 在所有文件中都没有剩余位置（goneFlowIds）
     * 3. 仅用 goneFlowIds 清理 byFlowIdToUnitId、byName、actorIndex、callGraph
     * 4. 从 byFile 中删除该文件的条目
     * 5. 如果不是删除事件，重新对 newUnits 建立索引并追加进来
     *
     * ### 关键修正：
     * 不能用 byFile[changedFile] 里的 flowId 直接从所有索引中删除，
     * 因为同一 flowId 可能同时出现在 interface 和实现类中（共用 @flow.id）。
     * 必须确认某个 flowId 在 byFlowId 中已没有任何剩余 SourceLocation，
     * 才算真正消失，才能从其他维度索引中清除。
     */
    private fun mergeIndex(
        index: FlowIndex,
        newUnits: List<CodeUnit>,
        changedFile: Path,
        isDelete: Boolean
    ): FlowIndex {
        // Step 1: 从 byFlowId 中过滤掉属于 changedFile 的位置；收集真正消失的 flowId
        val byFlowId = mutableMapOf<String, MutableList<SourceLocation>>()
        val goneFlowIds = mutableSetOf<String>()
        for ((fid, locs) in index.byFlowId) {
            val remaining = locs.filter { it.file != changedFile }.toMutableList()
            if (remaining.isEmpty()) goneFlowIds.add(fid) else byFlowId[fid] = remaining
        }

        // Step 2-4: 仅清理真正消失的 flowId
        val byFlowIdToUnitId = index.byFlowIdToUnitId.toMutableMap().apply {
            goneFlowIds.forEach { remove(it) }
        }

        val byFile = mutableMapOf<Path, MutableList<String>>()
        for ((path, ids) in index.byFile) {
            if (path == changedFile) continue
            byFile[path] = ids.toMutableList()
        }

        val byName = mutableMapOf<String, MutableList<String>>()
        for ((name, ids) in index.byName) {
            val filtered = ids.filter { it !in goneFlowIds }.toMutableList()
            if (filtered.isNotEmpty()) byName[name] = filtered
        }

        val callGraph: MutableMap<String, MutableList<String>> = index.callGraph
            .filterKeys { it !in goneFlowIds }
            .mapValues { it.value.toMutableList() }
            .toMutableMap()

        val actorIndex = mutableMapOf<String, MutableList<String>>()
        for ((actor, ids) in index.actorIndex) {
            val filtered = ids.filter { it !in goneFlowIds }.toMutableList()
            if (filtered.isNotEmpty()) actorIndex[actor] = filtered
        }

        val lastModified = index.lastModified.toMutableMap().apply {
            if (isDelete) remove(changedFile)
            else this[changedFile] = System.currentTimeMillis()
        }

        if (!isDelete) {
            indexUnit(
                units            = newUnits,
                byFlowId         = byFlowId,
                byFlowIdToUnitId = byFlowIdToUnitId,
                byFile           = byFile,
                byName           = byName,
                callGraph        = callGraph,
                actorIndex       = actorIndex
            )
        }

        return FlowIndex(
            byFlowId         = byFlowId.mapValues { it.value.toList() },
            byFlowIdToUnitId = byFlowIdToUnitId,
            byFile           = byFile.mapValues { it.value.toList() },
            byName           = byName.mapValues { it.value.toList() },
            callGraph        = callGraph.mapValues { it.value.toList() },
            actorIndex       = actorIndex.mapValues { it.value.toList() },
            lastModified     = lastModified
        )
    }

    /** 批量索引：展开嵌套结构后对每个 CodeUnit 调用单个索引方法 */
    private fun indexUnit(
        units:            List<CodeUnit>,
        byFlowId:         MutableMap<String, MutableList<SourceLocation>>,
        byFlowIdToUnitId: MutableMap<String, String>,
        byFile:           MutableMap<Path, MutableList<String>>,
        byName:           MutableMap<String, MutableList<String>>,
        callGraph:        MutableMap<String, MutableList<String>>,
        actorIndex:       MutableMap<String, MutableList<String>>
    ) {
        val seenFidUnitId = mutableSetOf<Pair<String, String>>()
        for (unit in CodeUnit.flatten(units)) {
            indexUnit(unit, seenFidUnitId, byFlowId, byFlowIdToUnitId, byFile, byName, callGraph, actorIndex)
        }
    }
}
