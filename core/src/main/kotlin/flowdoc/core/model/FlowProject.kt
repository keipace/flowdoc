package flowdoc.core.model

import java.nio.file.Path

/**
 * 项目级快照，持有对一个代码项目完整解析结果的引用。
 *
 * 该对象由 [flowdoc.app.FlowService.parseProject] 创建，
 * 之后的所有操作（渲染、规则检查、漂移检测）都以它为入参。
 *
 * 设计为不可变 data class，修改时通过 [copy] 创建新快照，
 * 保证并发访问安全。
 */
data class FlowProject(
    /** 项目根目录（扫描的起始路径） */
    val root: Path,
    /** 多维度索引，加速各种查询（按 flowId/文件/名称/actor 查找） */
    val index: FlowIndex,
    /**
     * CodeUnit.id → CodeUnit 的映射，用于全量遍历。
     * key 统一为 CodeUnit.id（即限定名，如 "com.example.OrderService.createOrder"）。
     * 按 flowId 查找时请使用 index.byFlowId，效率更高且语义更明确。
     */
    val units: Map<String, CodeUnit>
)

/**
 * 多维度索引，将 @flow 注解按不同维度组织，支持快速查询。
 *
 * 所有字段都是只读 Map，由 [flowdoc.core.index.IndexEngine] 构建和维护。
 * 增量更新时，IndexEngine 返回含新索引的 FlowProject 副本，而非原地修改。
 */
data class FlowIndex(
    /**
     * flowId → 该 flowId 在项目中所有出现位置的列表。
     * 正常情况下每个 flowId 只有一个位置；若有重复则列表 size > 1，
     * 由 RULE-05 负责检测并报告所有重复位置。
     */
    val byFlowId: Map<String, List<SourceLocation>>,

    /**
     * flowId → CodeUnit.id 的二级索引，用于 O(1) 快速定位代码单元。
     * flowId 重复时取第一个（重复本身是规则违规，用户应修复）。
     */
    val byFlowIdToUnitId: Map<String, String>,

    /**
     * 文件路径 → 该文件中所有 flowId 的列表。
     * 用于增量更新时快速找到"这个文件里有哪些 flowId 需要清理"。
     */
    val byFile: Map<Path, List<String>>,

    /**
     * 代码单元名称（类名/方法名）→ flowId 列表。
     * 支持按名称模糊查找，例如输入 "createOrder" 找到所有同名方法的注解。
     */
    val byName: Map<String, List<String>>,

    /**
     * flowId → 该流程调用的其他 flowId 列表（来自 @flow.call）。
     * 表示流程间的调用关系图，渲染器用于展开子流程（depth > 0 时）。
     */
    val callGraph: Map<String, List<String>>,

    /**
     * actor 名称 → 包含该 actor 的 flowId 列表（来自 @flow.actor）。
     * 支持"查找某个角色参与的所有流程"。
     */
    val actorIndex: Map<String, List<String>>,

    /**
     * 文件路径 → 上次修改时间戳（毫秒）。
     * 增量更新时，对比此时间戳决定哪些文件需要重新解析，
     * 避免对未变更文件做无谓的解析。
     */
    val lastModified: Map<Path, Long>
)

/**
 * 文件变更事件，驱动 [flowdoc.core.index.IndexEngine] 的增量更新。
 *
 * 宿主层（IDE 文件监听、LSP 文件通知）产生这些事件，
 * 传给 [flowdoc.app.FlowService.onFileChanged] 触发最小化索引更新。
 */
sealed class IndexEvent {
    /** 所有事件都携带目标文件路径，便于合并分支统一访问 */
    abstract val file: Path

    /** 新文件被创建 */
    data class FileAdded(override val file: Path) : IndexEvent()

    /** 文件内容被修改，需重新解析该文件的所有注解。 */
    data class FileModified(override val file: Path) : IndexEvent()

    /** 文件被删除，需从索引中清除该文件的所有条目 */
    data class FileDeleted(override val file: Path) : IndexEvent()
}
