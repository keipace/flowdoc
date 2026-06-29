package flowdoc.plugin.listeners

import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.util.Alarm
import flowdoc.plugin.services.FlowProjectService
import flowdoc.plugin.util.FlowDocLogger
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

private val log = FlowDocLogger.getLogger("idea/FlowDocumentChangeListener")

private const val DEBOUNCE_MS = 800

private val SUPPORTED_EXTENSIONS = setOf("java", "kt")

/**
 * 项目启动时注册一个全局 [DocumentListener]，监听所有编辑器中文档的变更。
 *
 * 用户停止输入 [DEBOUNCE_MS]ms 后，自动用内存内容触发 [FlowProjectService.onDocumentChanged]，
 * 无需 Ctrl+S 即可实时更新索引与流程图。
 *
 * ### 为什么使用 EditorFactory.eventMulticaster 而非 FileEditorManagerListener？
 * 全局 multicaster 一次注册即覆盖所有当前已打开和此后新打开的文档，
 * 不依赖 fileOpened 回调时序、不需要给每个文件单独注册，对启动早期已打开的文件也能可靠工作。
 *
 * ### 防抖与并发
 * - 每个文件独立 [Alarm]（[ConcurrentHashMap] 按 path 复用），多个文件同时编辑互不影响
 * - Alarm 使用 SWING_THREAD：document.text 在 EDT 上读取无需 ReadAction
 * - 项目关闭时由 [Project] Disposable 自动注销监听器和所有 Alarm
 */
class FlowDocumentChangeListener : ProjectActivity {

    override suspend fun execute(project: Project) {
        val alarms = ConcurrentHashMap<Path, Alarm>()

        EditorFactory.getInstance().eventMulticaster.addDocumentListener(
            object : DocumentListener {
                override fun documentChanged(event: DocumentEvent) {
                    if (project.isDisposed) return

                    val file = FileDocumentManager.getInstance().getFile(event.document) ?: return
                    val ext  = file.extension?.lowercase() ?: return
                    if (ext !in SUPPORTED_EXTENSIONS) return

                    val path = try {
                        file.toNioPath()
                    } catch (_: UnsupportedOperationException) {
                        return
                    }
                    // 不再做 basePath 过滤：FlowProjectService.onDocumentChanged 内部已经判断
                    // path 是否在已索引的文件集合中；做额外 basePath 字符串比较反而易因
                    // Windows 盘符大小写/分隔符等差异导致误过滤。

                    log.info("documentChanged: ${file.name}, scheduling debounce (${DEBOUNCE_MS}ms)")

                    val alarm = alarms.computeIfAbsent(path) {
                        Alarm(Alarm.ThreadToUse.SWING_THREAD, project)
                    }
                    alarm.cancelAllRequests()
                    alarm.addRequest({
                        if (project.isDisposed) return@addRequest
                        val text = event.document.text  // EDT 上读取，无需 ReadAction
                        log.info("documentChanged (debounced fired): ${file.name}, ${text.length} chars → onDocumentChanged")
                        FlowProjectService.getInstance(project).onDocumentChanged(path, text)
                    }, DEBOUNCE_MS)
                }
            },
            project  // Disposable：项目关闭时自动 dispose 监听器
        )
        log.info("execute: global document listener registered for project='${project.name}'")
    }
}
