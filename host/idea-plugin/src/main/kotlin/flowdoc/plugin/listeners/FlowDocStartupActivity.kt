package flowdoc.plugin.listeners

import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import flowdoc.plugin.services.FlowProjectService
import flowdoc.plugin.util.FlowDocLogger

private val log = FlowDocLogger.getLogger("idea/FlowDocStartupActivity")

/**
 * 项目启动活动：在 IDEA 打开项目后触发全量索引构建。
 *
 * 在 plugin.xml 的 `<extensions>` 中注册为 `postStartupActivity`，
 * IDEA 在项目完全初始化（文件系统和 PSI 就绪）后回调 [execute]。
 * 全量构建委托给 [FlowProjectService.rebuildIndex]，在后台线程异步执行，不阻塞 EDT。
 */
class FlowDocStartupActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        log.info("execute: project='${project.name}' started, triggering full index build")
        FlowProjectService.getInstance(project).rebuildIndex()
        log.debug("execute: rebuildIndex() dispatched to background thread")
    }
}
