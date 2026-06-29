package flowdoc.plugin.inspections

import com.intellij.codeInspection.AbstractBaseJavaLocalInspectionTool
import com.intellij.codeInspection.InspectionManager
import com.intellij.codeInspection.LocalQuickFix
import com.intellij.codeInspection.ProblemDescriptor
import com.intellij.codeInspection.ProblemHighlightType
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiModifier
import flowdoc.core.model.CodeUnitType
import flowdoc.core.model.FlowProject
import flowdoc.core.model.RuleConfig
import flowdoc.core.model.RuleViolation
import flowdoc.core.model.ViolationSeverity
import flowdoc.plugin.services.FlowProjectService
import flowdoc.plugin.settings.FlowDocSettings
import java.util.Collections
import java.util.WeakHashMap

/**
 * FlowDoc 规约检查 Inspection（Java）
 *
 * ### 两条检查路径：
 *
 * **无 @flow 注解的方法**：若配置要求该可见性的方法必须有注解
 * （由 [FlowDocSettings.requireSummaryForPublicOnly] 控制），则显示 RULE-01 警告。
 *
 * **有 @flow 注解的方法**：执行 RULE-01~RULE-06，以内联波浪线展示违规；
 * RULE-07 是项目级覆盖率检查，无具体方法关联，不在 Inspection 中展示
 * （请使用 CLI `flowdoc check` 命令检测）。
 *
 * ### 性能设计：
 * `checkAll` 结果以 [FlowProject] + [RuleConfig] 为复合缓存 key，
 * 存储在 [WeakHashMap] 中：
 * - FlowProjectService 产生新的 FlowProject 后，旧 key 自动被 GC 回收
 * - 用户在 Settings 中修改规则参数后，ruleConfig != cachedConfig，触发重算
 * - 多线程访问通过 [Collections.synchronizedMap] 保证安全
 */
class FlowAnnotationInspection : AbstractBaseJavaLocalInspectionTool() {

    override fun getDisplayName()      = "FlowDoc 规约检查"
    override fun getGroupDisplayName() = "FlowDoc"
    override fun isEnabledByDefault()  = true

    private data class CacheEntry(val ruleConfig: RuleConfig, val violations: List<RuleViolation>)

    // WeakHashMap：FlowProject 无强引用时自动 GC，无需手动清理
    private val violationsCache: MutableMap<FlowProject, CacheEntry> =
        Collections.synchronizedMap(WeakHashMap())

    override fun checkMethod(
        method: PsiMethod,
        manager: InspectionManager,
        isOnTheFly: Boolean
    ): Array<ProblemDescriptor> {
        val projectService = FlowProjectService.getInstance(manager.project)
        val flowProject = projectService.flowProject ?: return ProblemDescriptor.EMPTY_ARRAY

        val virtualFile = method.containingFile?.virtualFile ?: return ProblemDescriptor.EMPTY_ARRAY
        // VirtualFileWindow（注入 PSI，如 Markdown 代码块）不支持 toNioPath()，直接跳过
        val nioPath = try { virtualFile.toNioPath() }
            catch (_: UnsupportedOperationException) { return ProblemDescriptor.EMPTY_ARRAY }
        val document = FileDocumentManager.getInstance().getDocument(virtualFile)
            ?: return ProblemDescriptor.EMPTY_ARRAY
        // 使用方法名标识符的偏移量，而非 method.textRange.startOffset。
        // 原因：IntelliJ Java PSI 中 PsiDocComment 是 PsiMethod 的子节点，
        // method.textRange.startOffset 指向 Javadoc `/**` 起始行，
        // 而索引里 location.startLine 来自 JavaParser 的 methodDecl.begin（第一个注解/修饰符行），
        // 两者行号不一致导致 searchByLocation 返回 null，误触发 RULE-01。
        // 方法名标识符行一定在方法体范围内，与 Gutter 图标提供者的实现保持一致。
        val anchor     = method.nameIdentifier ?: return ProblemDescriptor.EMPTY_ARRAY
        val methodOff  = anchor.textRange.startOffset.coerceIn(0, (document.textLength - 1).coerceAtLeast(0))
        val methodLine = document.getLineNumber(methodOff) + 1

        val cfg        = FlowDocSettings.getInstance()
        val ruleConfig = buildRuleConfig(cfg)

        val annotation = projectService.service.searchByLocation(nioPath, methodLine, flowProject)

        // ── 路径 A：方法无 @flow 注解 ────────────────────────────────────────────
        if (annotation == null) {
            // 不需要注解的方法（如私有方法、不在 requiredSummaryFor 范围内）直接跳过
            if (!shouldRequireAnnotation(method, ruleConfig)) return ProblemDescriptor.EMPTY_ARRAY
            return arrayOf(
                manager.createProblemDescriptor(
                    anchor,
                    "[RULE-01] 方法 '${method.name}' 缺少 @flow 注解",
                    isOnTheFly,
                    LocalQuickFix.EMPTY_ARRAY,
                    ProblemHighlightType.WARNING
                )
            )
        }

        // ── 路径 B：方法有 @flow 注解，从缓存中取全量规则检查结果 ────────────────
        val allViolations = getCachedViolations(flowProject, ruleConfig, projectService.service)

        // 过滤出当前 flowId 的违规；RULE-07（flowId=null）是项目级规则，排除
        val violations = allViolations.filter { v ->
            v.flowId == annotation.flowId && v.rule != "RULE-07"
        }
        if (violations.isEmpty()) return ProblemDescriptor.EMPTY_ARRAY

        // 优先标注在方法注释上，其次标注在方法名上
        val violationAnchor = method.docComment ?: method.nameIdentifier ?: return ProblemDescriptor.EMPTY_ARRAY

        return violations.map { violation ->
            val highlightType = when (violation.severity) {
                ViolationSeverity.ERROR   -> ProblemHighlightType.GENERIC_ERROR
                ViolationSeverity.WARNING -> ProblemHighlightType.WARNING
            }
            manager.createProblemDescriptor(
                violationAnchor,
                "[${violation.rule}] ${violation.message}",
                isOnTheFly,
                LocalQuickFix.EMPTY_ARRAY,
                highlightType
            )
        }.toTypedArray()
    }

    /**
     * 从缓存中获取规则检查结果，缓存失效时重新计算：
     * - FlowProject 实例变化（文件保存后索引重建）→ WeakHashMap 旧条目 GC 后重算
     * - RuleConfig 值变化（用户修改 Settings 参数）→ entry.ruleConfig != ruleConfig 触发重算
     */
    private fun getCachedViolations(
        flowProject: FlowProject,
        ruleConfig: RuleConfig,
        service: flowdoc.app.FlowService
    ): List<RuleViolation> = synchronized(violationsCache) {
        val entry = violationsCache[flowProject]
        if (entry != null && entry.ruleConfig == ruleConfig) {
            return@synchronized entry.violations
        }
        val fresh = service.checkRules(flowProject, ruleConfig)
        violationsCache[flowProject] = CacheEntry(ruleConfig, fresh)
        fresh
    }

    /**
     * 根据 PSI 方法的可见性和规则配置，判断是否要求该方法必须有 @flow 注解。
     * 与 [flowdoc.core.rules.RuleEngine.shouldRequireSummary] 保持一致。
     */
    private fun shouldRequireAnnotation(method: PsiMethod, config: RuleConfig): Boolean {
        val modList = method.modifierList
        return when {
            CodeUnitType.ALL_METHOD in config.requiredSummaryFor -> true
            CodeUnitType.PUBLIC_METHOD in config.requiredSummaryFor &&
                    modList.hasModifierProperty(PsiModifier.PUBLIC) -> true
            CodeUnitType.PROTECTED_METHOD in config.requiredSummaryFor &&
                    modList.hasModifierProperty(PsiModifier.PROTECTED) -> true
            else -> false
        }
    }

    private fun buildRuleConfig(cfg: FlowDocSettings) = RuleConfig(
        requiredSummaryFor = if (cfg.requireSummaryForPublicOnly)
            setOf(CodeUnitType.PUBLIC_METHOD) else CodeUnitType.entries.toSet(),
        maxSteps           = cfg.maxSteps,
        maxSummaryLength   = cfg.maxSummaryLength,
        minCoveragePercent = cfg.minCoveragePercent
    )
}
