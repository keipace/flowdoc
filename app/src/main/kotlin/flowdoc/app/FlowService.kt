package flowdoc.app

import flowdoc.core.model.*

/**
 * 注解更新补丁：用于部分更新 [FlowAnnotation] 中的字段。
 *
 * Patch 模式：null 字段表示"不修改该字段，保留原值"；非 null 字段表示"用此值替换原值"。
 * 这样调用方可以只修改需要改动的字段，无需重新构造完整注解对象。
 *
 * 示例：只更新 summary，保留其他字段不变：
 * ```kotlin
 * val patch = AnnotationPatch(summary = "新的描述")
 * ```
 */
data class AnnotationPatch(
    val summary: String? = null,
    val layer: String? = null,
    val actors: List<String>? = null,
    val steps: List<FlowStep>? = null,
    val calls: List<String>? = null,
    val inputs: List<String>? = null,
    val outputs: List<String>? = null,
    val errors: List<FlowError>? = null,
    val notes: List<String>? = null
)

/**
 * 注解更新结果，包含更新后的注解内容和对应的 EditOp 列表。
 *
 * @property updatedAnnotation 合并 patch 后的最终注解对象
 * @property editOps 写回源文件所需的 EditOp 指令列表（由宿主执行）
 */
data class UpdateResult(
    val updatedAnnotation: FlowAnnotation,
    val editOps: List<EditOp>
)

/**
 * 项目配置，控制文件扫描范围。
 *
 * @property includePatterns glob 包含模式；为空时从已注册的 LanguageProvider 自动推导
 * @property excludePatterns glob 排除模式（默认排除测试目录和构建产物目录）
 */
data class ProjectConfig(
    val includePatterns: List<String> = emptyList(),
    val excludePatterns: List<String> = listOf("**/src/test/**", "**/build/**", "**/target/**", "**/.git/**", "**/node_modules/**")
)

/**
 * FlowService 门面接口：整合解析、渲染、规则检查、漂移检测等所有核心功能的统一入口。
 *
 * ### 架构位置：
 * FlowService 是 app 层的核心，位于各核心引擎（IndexEngine、RuleEngine、DriftEngine 等）
 * 与宿主层（CLI、IDE 插件）之间：
 * ```
 * Host（CLI/IDE） → FlowService → Core（各引擎） + Lang（各语言解析器）
 * ```
 *
 * ### 方法分类：
 * - **项目管理**：`parseProject`（全量解析）、`onFileChanged`（增量更新）
 * - **图表生成**：`getDiagram`（流程图/时序图/调用图）
 * - **注解编辑**：`updateAnnotation`（部分更新注解）、`draftAnnotation`（AI 起草）
 * - **搜索**：`searchByLocation`（按位置）、`searchByKeyword`（按关键词）
 * - **质量检查**：`detectDrift`（漂移检测）、`checkRules`（规则检查）
 *
 * ### 不可变设计：
 * `onFileChanged` 返回新的 [FlowProject] 而非修改传入的对象，保证并发安全。
 * 其他方法只读 project，不修改它。
 */
interface FlowService {

    /**
     * 全量解析项目，构建 [FlowProject]（含所有 CodeUnit 和 FlowIndex）。
     *
     * @param root 项目根目录
     * @param config 扫描和规则配置
     * @return 解析后的项目对象（可能包含解析错误但不会抛出）
     */
    fun parseProject(root: java.nio.file.Path, config: ProjectConfig = ProjectConfig()): FlowProject

    /**
     * 响应文件变更事件，增量更新 [FlowProject]（< 200ms 目标）。
     *
     * @param event 文件变更事件（FileAdded / FileModified / FileDeleted）
     * @param project 当前项目快照
     * @param content 文件的最新内容（若非 null，优先使用此内容而非从磁盘读取，
     *                用于 IDE 文档变更场景下的实时更新）
     * @return 更新后的新项目快照（原 project 不被修改）
     */
    fun onFileChanged(event: IndexEvent, project: FlowProject, content: String? = null): FlowProject

    /**
     * 获取指定流程的图表。
     *
     * @param flowId 目标流程 ID
     * @param type 图表类型（FLOWCHART / SEQUENCE / CALL_GRAPH）
     * @param format 输出格式（目前只支持 MERMAID）
     * @param depth 子调用自动展开层数（0 = 不自动展开；> 0 时展开该层数内的所有调用）
     * @param project 当前项目
     * @param expandedCallIds 用户手动展开的 flowId 集合（depth=0 时有效，实现按需展开单个调用节点）
     * @return 图表输出（含 Mermaid 文本、节点位置映射、折叠节点映射）
     */
    fun getDiagram(
        flowId: String,
        type: DiagramType,
        format: DiagramFormat,
        depth: Int = 0,
        project: FlowProject,
        expandedCallIds: Set<String> = emptySet(),
        /**
         * 用户针对特定步骤节点选择的实现类覆盖：步骤节点 ID → 选中实现类的 flowId。
         * 当某步骤节点有多个实现类候选时，宿主层通过此参数传入用户的选择，
         * 渲染器据此将该节点解析为单一实现类并正常展开。
         */
        implOverrides: Map<String, String> = emptyMap()
    ): DiagramOutput

    /**
     * 部分更新指定流程的注解，返回更新后注解和写回 EditOp。
     *
     * @param flowId 目标流程 ID
     * @param patch 要更新的字段（null 字段保持原值）
     * @param project 当前项目
     * @return 更新结果（新注解 + EditOp 列表）
     * @throws IllegalArgumentException 若 flowId 未找到
     */
    fun updateAnnotation(flowId: String, patch: AnnotationPatch, project: FlowProject): UpdateResult

    /**
     * 按源码位置查找对应的 FlowAnnotation（用于 IDE 光标位置触发）。
     *
     * @param file 文件路径
     * @param line 光标所在行号（1-based）
     * @param project 当前项目
     * @return 包含该行的注解，若该行不在任何注解范围内则返回 null
     */
    fun searchByLocation(file: java.nio.file.Path, line: Int, project: FlowProject): FlowAnnotation?

    /**
     * 按关键词搜索注解（在 summary、steps、flowId、actors、notes 中模糊匹配）。
     *
     * @param keyword 搜索关键词（大小写不敏感）
     * @param project 当前项目
     * @return 匹配的注解列表
     */
    fun searchByKeyword(keyword: String, project: FlowProject): List<FlowAnnotation>

    /**
     * 对指定流程执行漂移检测（需要 LLM 提供者）。
     *
     * 调用 LLM 分析最新代码，与现有注解比较，返回详细的漂移报告。
     *
     * @param flowId 目标流程 ID
     * @param project 当前项目
     * @return 漂移报告（含分数、各字段差异详情）
     * @throws IllegalStateException 若未配置 LLM 提供者
     * @throws IllegalArgumentException 若 flowId 未找到
     */
    fun detectDrift(flowId: String, project: FlowProject): DriftReport

    /**
     * 执行全量规则检查，返回所有违规。
     *
     * @param project 当前项目
     * @param config 规则配置
     * @return 违规列表（空列表表示全部通过）
     */
    fun checkRules(project: FlowProject, config: RuleConfig): List<RuleViolation>

    /**
     * 使用 LLM 为指定代码单元起草 @flow 注解（需要 LLM 提供者）。
     *
     * 适用于没有任何注解的方法，[unitId] 是 [CodeUnit.id]（全限定名，始终存在）。
     *
     * @param unitId 目标代码单元 ID（如 `com.example.OrderService.createOrder`）
     * @param project 当前项目
     * @return LLM 生成的注解初稿（建议人工审核后再写回）
     * @throws IllegalStateException 若未配置 LLM 提供者
     * @throws IllegalArgumentException 若 unitId 未找到
     */
    fun draftAnnotation(unitId: String, project: FlowProject): FlowAnnotation

    /**
     * 为代码单元生成写入注解所需的 [EditOp] 列表，供宿主执行写回。
     *
     * 与 [updateAnnotation] 的区别：此方法不要求 unitId 已在注解索引中存在，
     * 可用于为从未有过 @flow 注解的方法写入全新注解（draft 写回场景）。
     *
     * @param unitId 目标代码单元 ID（[CodeUnit.id]）
     * @param annotation 要写入的完整注解对象
     * @param project 当前项目
     * @return 写回所需的 EditOp 列表（宿主负责执行，可支持 Undo）
     */
    fun writeAnnotation(unitId: String, annotation: FlowAnnotation, project: FlowProject): List<EditOp>
}
