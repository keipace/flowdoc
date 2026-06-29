package flowdoc.plugin.util

import com.intellij.openapi.diagnostic.Logger
import flowdoc.core.log.FlowDocLog

/**
 * IDEA 插件日志适配器：将日志同时写入两个目标：
 *   1. ~/.flowdoc/flowdoc.log（通过 FlowDocLog，带滚动策略，与 CLI 共用）
 *   2. IDEA 自身诊断日志（idea.log，可从 Help > Show Log 查看）
 *
 * 外部代码应统一调用此类，而非直接使用 FlowDocLog 或 IDEA Logger。
 * 插件各类可通过 `FlowDocLogger.getLogger("idea/ClassName")` 获取实例。
 */
object FlowDocLogger {

    private val ideaLog = Logger.getInstance(FlowDocLogger::class.java)

    fun getLogger(name: String): IdeaLog = IdeaLog(name)

    fun debug(message: String)                       { FlowDocLog.write("DEBUG", "idea/plugin", message) }
    fun info (message: String)                       { ideaLog.info("[FlowDoc] $message");  FlowDocLog.write("INFO",  "idea/plugin", message) }
    fun warn (message: String, t: Throwable? = null) { if (t != null) ideaLog.warn("[FlowDoc] $message", t) else ideaLog.warn("[FlowDoc] $message"); FlowDocLog.write("WARN",  "idea/plugin", message, t) }
    fun error(message: String, t: Throwable? = null) { if (t != null) ideaLog.error("[FlowDoc] $message", t) else ideaLog.error("[FlowDoc] $message"); FlowDocLog.write("ERROR", "idea/plugin", message, t) }
}

/**
 * 带名称的 IDEA 日志实例，同时写入 IDEA 日志和 ~/.flowdoc/flowdoc.log。
 */
class IdeaLog internal constructor(private val name: String) {

    private val ideaLog = Logger.getInstance("FlowDoc.$name")

    fun debug(msg: String) {
        FlowDocLog.write("DEBUG", name, msg)
    }

    fun info(msg: String) {
        ideaLog.info("[FlowDoc] $msg")
        FlowDocLog.write("INFO", name, msg)
    }

    fun warn(msg: String, t: Throwable? = null) {
        if (t != null) ideaLog.warn("[FlowDoc] $msg", t) else ideaLog.warn("[FlowDoc] $msg")
        FlowDocLog.write("WARN", name, msg, t)
    }

    fun error(msg: String, t: Throwable? = null) {
        if (t != null) ideaLog.error("[FlowDoc] $msg", t) else ideaLog.error("[FlowDoc] $msg")
        FlowDocLog.write("ERROR", name, msg, t)
    }
}
