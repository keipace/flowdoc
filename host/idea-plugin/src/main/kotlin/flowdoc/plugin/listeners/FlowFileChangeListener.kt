package flowdoc.plugin.listeners

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileCopyEvent
import com.intellij.openapi.vfs.newvfs.events.VFileCreateEvent
import com.intellij.openapi.vfs.newvfs.events.VFileDeleteEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import flowdoc.core.model.IndexEvent
import flowdoc.plugin.services.FlowProjectService
import flowdoc.plugin.util.FlowDocLogger

private val log = FlowDocLogger.getLogger("idea/FlowFileChangeListener")

/**
 * 监听文件系统变更事件，驱动增量索引更新。
 *
 * 只处理 Java/Kotlin 源文件，忽��其他文件类型。
 * 在 plugin.xml 的 `<projectListeners>` 中注册，IDEA 自动绑定到当前项目。
 */
class FlowFileChangeListener(private val project: Project) : BulkFileListener {

    private val supportedExtensions = setOf("java", "kt")

    override fun after(events: List<VFileEvent>) {
        if (project.isDisposed) return
        try {
            val service = FlowProjectService.getInstance(project)

            // 将同一 VFS 批次内所有相关事件收集为列表，交由 onFilesChanged 串行处理。
            // 不能逐个分发给独立线程——并发更新会导致各线程读取同一 current 快照后相互覆盖，
            // 批量修改 N 个文件时只有最后一个文件的索引变更能保留。
            val indexEvents = events.mapNotNull { event ->
                val ext = event.file?.extension?.lowercase() ?: return@mapNotNull null
                if (ext !in supportedExtensions) return@mapNotNull null
                val file = event.file ?: return@mapNotNull null
                val path = try {
                    file.toNioPath()
                } catch (_: UnsupportedOperationException) {
                    log.debug("after: skipping non-local VFile ${file.name}")
                    return@mapNotNull null
                }
                val indexEvent: IndexEvent = when (event) {
                    is VFileCreateEvent        -> IndexEvent.FileAdded(path)
                    is VFileCopyEvent          -> IndexEvent.FileAdded(path)
                    is VFileContentChangeEvent -> IndexEvent.FileModified(path)
                    is VFileDeleteEvent        -> IndexEvent.FileDeleted(path)
                    else                       -> {
                        log.debug("after: ignoring unhandled event type ${event::class.simpleName} for ${file.name}")
                        return@mapNotNull null
                    }
                }
                log.info("after: ${indexEvent::class.simpleName} → ${file.name}")
                path to indexEvent
            }

            if (indexEvents.isEmpty()) return
            log.debug("after: ${indexEvents.size} relevant event(s) out of ${events.size} total, dispatching as batch")
            service.onFilesChanged(indexEvents)
        } catch (e: Exception) {
            log.warn("after: exception handling file change events (suppressed to avoid IDEA 'Failed to save settings')", e)
        }
    }
}
