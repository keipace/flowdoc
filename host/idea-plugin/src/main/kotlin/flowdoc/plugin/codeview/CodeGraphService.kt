package flowdoc.plugin.codeview

import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import flowdoc.core.model.FlowAnnotation
import flowdoc.core.model.FlowProject
import flowdoc.plugin.services.FlowIndexListener
import flowdoc.plugin.services.FlowIndexNotifier

/**
 * 项目级服务：为代码图构建提供 @flow 注解映射。
 *
 * - 从 FlowProject 索引中提取 qualifiedName → FlowAnnotation 映射
 * - 当索引重建时自动刷新映射（通过 FlowIndexNotifier 订阅）
 * - [PsiCodeGraphBuilder] 在构建节点时用此映射将 @flow 注解叠加到代码节点上
 */
@Service(Service.Level.PROJECT)
class CodeGraphService(private val project: Project) {

    @Volatile
    private var annotationMap: Map<String, FlowAnnotation> = emptyMap()

    init {
        project.messageBus.connect().subscribe(FlowIndexNotifier.TOPIC, FlowIndexListener { fp ->
            annotationMap = buildAnnotationMap(fp)
        })
    }

    /** 返回当前快照：qualifiedName（无前缀）→ FlowAnnotation */
    fun getAnnotationMap(): Map<String, FlowAnnotation> = annotationMap

    private fun buildAnnotationMap(fp: FlowProject): Map<String, FlowAnnotation> {
        val map = mutableMapOf<String, FlowAnnotation>()
        for (unit in fp.units.values) {
            unit.annotations.firstOrNull()?.let { ann -> map[unit.id] = ann }
        }
        return map
    }

    companion object {
        fun getInstance(project: Project): CodeGraphService =
            project.getService(CodeGraphService::class.java)
    }
}
