package flowdoc.plugin.services

import com.intellij.util.messages.Topic
import flowdoc.core.model.FlowProject

/** 索引重建完成事件监听器 */
fun interface FlowIndexListener {
    fun onIndexRebuilt(project: FlowProject)
}

/** 消息总线 Topic，用于广播 FlowProject 索引更新事件 */
object FlowIndexNotifier {
    @JvmField
    val TOPIC: Topic<FlowIndexListener> =
        Topic.create("FlowDoc Index", FlowIndexListener::class.java)
}
