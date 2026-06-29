package flowdoc.plugin.services

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import flowdoc.app.FlowService
import flowdoc.app.FlowServiceFactory
import flowdoc.app.ProjectConfig
import flowdoc.core.model.FlowProject
import flowdoc.core.model.IndexEvent
import flowdoc.llm.LlmConfig
import flowdoc.llm.LlmProvider
import flowdoc.llm.claude.ClaudeLlmProvider
import flowdoc.llm.openai.OpenAiLlmProvider
import flowdoc.plugin.settings.FlowDocSettings
import flowdoc.plugin.settings.LlmCredentialService
import flowdoc.plugin.settings.LlmProviderType
import flowdoc.plugin.util.FlowDocLogger
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference

private val log = FlowDocLogger.getLogger("idea/FlowProjectService")

/**
 * 项目级服务：持有 [FlowProject] 缓存，统一管理 [FlowService] 生命周期。
 *
 * - 全量重建：[rebuildIndex] 在后台线程执行，不阻塞 EDT
 * - 增量更新：[onFileChanged] 在后台线程执行，单次 <200ms
 * - 索引就绪后通过 [FlowIndexNotifier] 消息总线广播，订阅方按需刷新 UI
 * - [flowProject] 原子引用保证并发读取安全
 * - [rebuildService] 在 Settings 保存后调用，重新读取 LLM 配置
 */
@Service(Service.Level.PROJECT)
class FlowProjectService(private val ideaProject: Project) {

    @Volatile
    private var _service: FlowService? = null

    val service: FlowService
        get() = _service ?: synchronized(this) {
            _service ?: buildFlowService().also { _service = it }
        }

    private val projectRef = AtomicReference<FlowProject?>(null)

    /** 当前缓存的 FlowProject；索引尚未构建时为 null */
    val flowProject: FlowProject? get() = projectRef.get()

    /** Settings 保存后调用，重新构建 FlowService（含 LLM 提供者）并触发索引重建 */
    fun rebuildService() {
        log.info("rebuildService: rebuilding FlowService with updated LLM settings")
        synchronized(this) { _service = buildFlowService() }
        rebuildIndex()
    }

    fun rebuildIndex() {
        ApplicationManager.getApplication().executeOnPooledThread {
            val basePath = ideaProject.basePath ?: run {
                log.warn("rebuildIndex: project.basePath is null, skipping")
                return@executeOnPooledThread
            }
            log.info("rebuildIndex: starting full rebuild for project='${ideaProject.name}'")
            val start = System.currentTimeMillis()
            runCatching {
                val root       = Path.of(basePath)
                val newProject = service.parseProject(root, ProjectConfig())
                projectRef.set(newProject)
                log.info("rebuildIndex: completed in ${System.currentTimeMillis() - start}ms — " +
                    "${newProject.index.byFlowId.size} flowId(s), ${newProject.index.byFile.size} file(s)")
                notifyRebuilt(newProject)
            }.onFailure { e ->
                log.error("rebuildIndex: failed after ${System.currentTimeMillis() - start}ms", e)
            }
        }
    }

    /**
     * 若 [unitId] 不在当前索引中，同步重新解析 [filePath] 并更新索引后返回最新 FlowProject。
     * 已在后台线程中调用（来自 Task.Backgroundable），直接同步执行。
     */
    fun ensureUnitIndexed(unitId: String, filePath: Path): FlowProject? {
        val current = projectRef.get() ?: return null
        if (current.units.containsKey(unitId)) return current
        log.info("ensureUnitIndexed: '$unitId' not in index, re-parsing ${filePath.fileName}")
        return runCatching {
            val event   = IndexEvent.FileModified(filePath)
            val updated = service.onFileChanged(event, current)
            projectRef.set(updated)
            notifyRebuilt(updated)
            updated
        }.getOrElse { e ->
            log.warn("ensureUnitIndexed: failed to re-parse ${filePath.fileName}: ${e.message}")
            current
        }
    }

    /**
     * 单文件增量更新（向后兼容入口，内部委托给 [onFilesChanged]）。
     */
    fun onFileChanged(file: Path, event: IndexEvent) {
        onFilesChanged(listOf(file to event))
    }

    /**
     * 文档内容变更时的实时增量更新（由 IDE 文档监听器触发，不依赖磁盘保存）。
     *
     * 使用传入的 [content]（IDE 内存中的最新文档内容）解析文件，
     * 避免因文件未保存而读取到旧内容。
     * 若索引尚未构建则跳过（不会触发全量构建）。
     */
    fun onDocumentChanged(path: Path, content: String) {
        if (projectRef.get() == null) {
            log.info("onDocumentChanged: index not yet built, skipping ${path.fileName}")
            return
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            runCatching {
                val current = projectRef.get() ?: return@executeOnPooledThread
                val event   = IndexEvent.FileModified(path)
                val before  = current.index.byFlowId.size
                val updated = service.onFileChanged(event, current, content)
                projectRef.set(updated)
                log.info("onDocumentChanged: ${path.fileName} re-indexed " +
                    "(${before} → ${updated.index.byFlowId.size} flowId(s)), publishing notify")
                notifyRebuilt(updated)
            }.onFailure { e ->
                log.warn("onDocumentChanged: failed for ${path.fileName}", e)
            }
        }
    }

    /**
     * 批量增量更新：将同一 VFS 刷新批次内的所有文件变更**串行**应用到索引。
     *
     * ### 为什么必须串行
     * 若把每个事件分发给独立线程，所有线程都会读取同一 `current` 快照，
     * 再各自调用 `projectRef.set(updated)`，最后完成的线程覆盖其他线程的结果。
     * 批量修改 N 个文件时只有最后一个文件的注解能保留在索引中，
     * 这正是外部批量写入（如 Claude Code 批量注解）后 Gutter 图标不出现的根本原因。
     *
     * 通过在**单个后台线程内**循环处理，每步都使用上一步产出的最新快照，
     * 保证所有文件变更都被正确累积，最后只触发一次 UI 刷新。
     */
    fun onFilesChanged(events: List<Pair<Path, IndexEvent>>) {
        if (events.isEmpty()) return
        if (projectRef.get() == null) {
            log.debug("onFilesChanged: index not yet built, skipping ${events.size} event(s)")
            return
        }
        log.info("onFilesChanged: ${events.size} file(s) to update as a batch")
        ApplicationManager.getApplication().executeOnPooledThread {
            val start = System.currentTimeMillis()
            runCatching {
                var current = projectRef.get() ?: return@executeOnPooledThread
                for ((file, event) in events) {
                    log.debug("onFilesChanged: ${event::class.simpleName} → ${file.fileName}")
                    current = service.onFileChanged(event, current)
                }
                projectRef.set(current)
                log.info("onFilesChanged: ${events.size} file(s) updated in " +
                    "${System.currentTimeMillis() - start}ms, now ${current.index.byFlowId.size} flowId(s)")
                notifyRebuilt(current)
            }.onFailure { e ->
                log.warn("onFilesChanged: batch update failed", e)
            }
        }
    }

    // ── 内部构建 ──────────────────────────────────────────────────────────────

    private fun buildFlowService(): FlowService {
        val llmProvider = createLlmProvider()
        log.info("buildFlowService: llm=${llmProvider?.providerId ?: "none"}")
        return runCatching { FlowServiceFactory.createDefault(llmProvider) }.getOrElse { e ->
            log.error("buildFlowService failed", e)
            throw e
        }
    }

    private fun createLlmProvider(): LlmProvider? {
        val settings = FlowDocSettings.getInstance()
        val apiKey   = LlmCredentialService.getApiKey(settings.llmProviderType.providerId)
        if (apiKey.isNullOrBlank()) {
            log.info("createLlmProvider: no API key for ${settings.llmProviderType.providerId}, LLM disabled")
            return null
        }
        val providerType = settings.llmProviderType
        val config = LlmConfig(
            apiKey  = apiKey,
            baseUrl = settings.baseUrl.ifBlank { providerType.defaultBaseUrl },
            modelId = settings.modelId.ifBlank { providerType.defaultModelId }
        )
        return when (providerType) {
            LlmProviderType.OPENAI   -> OpenAiLlmProvider(config)
            LlmProviderType.CLAUDE   -> ClaudeLlmProvider(config)
            LlmProviderType.DEEPSEEK -> OpenAiLlmProvider(config)   // DeepSeek 兼容 OpenAI Chat Completions
            LlmProviderType.QWEN     -> OpenAiLlmProvider(config)   // 阿里云百炼 DashScope 兼容模式
        }
    }

    private fun notifyRebuilt(project: FlowProject) {
        log.info("notifyRebuilt: publishing FlowIndexNotifier.TOPIC, ${project.index.byFlowId.size} flowId(s)")
        ideaProject.messageBus
            .syncPublisher(FlowIndexNotifier.TOPIC)
            .onIndexRebuilt(project)
        log.info("notifyRebuilt: TOPIC published, scheduling DaemonCodeAnalyzer.restart()")
        ApplicationManager.getApplication().invokeLater {
            if (!ideaProject.isDisposed) {
                DaemonCodeAnalyzer.getInstance(ideaProject).restart()
            }
        }
    }

    companion object {
        fun getInstance(project: Project): FlowProjectService =
            project.getService(FlowProjectService::class.java)
    }
}
