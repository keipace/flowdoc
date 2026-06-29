package flowdoc.core.log

import java.io.BufferedWriter
import java.io.FileWriter
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 全局滚动文件日志器，写入 ~/.flowdoc/flowdoc.log。
 *
 * 滚动策略（满足其一即触发）：
 *   - 单文件超过 [MAX_FILE_BYTES]（5 MB）
 *   - 当前日期与写入时日期不一致（跨日自动滚动）
 *
 * 保留策略：滚动后自动删除超过 [RETAIN_DAYS]（7 天）的归档文件。
 * 归档文件命名：flowdoc-YYYY-MM-DD-N.log（N 为当天内的序号，从 1 开始）。
 *
 * 线程安全：所有文件操作在 [lock] 保护下串行执行。
 * 容错：任何 I/O 异常均被静默吞掉，不会向上层传播影响业务逻辑。
 */
object FlowDocLog {

    private const val MAX_FILE_BYTES = 5L * 1024 * 1024
    private const val RETAIN_DAYS    = 7L

    private val lock             = ReentrantLock()
    private val timestampFmt     = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")
    private val dateFmt          = DateTimeFormatter.ofPattern("yyyy-MM-dd")

    @Volatile private var trackDate: LocalDate = LocalDate.now()

    private val logDir: Path by lazy {
        val dir = Path.of(System.getProperty("user.home"), ".flowdoc")
        runCatching { Files.createDirectories(dir) }
        dir
    }

    private val logFile: Path get() = logDir.resolve("flowdoc.log")

    /** 获取指定名称的 [Log] 实例（不缓存，轻量包装）。 */
    fun getLogger(name: String): Log = Log(name)

    /**
     * 写入一条日志记录。
     *
     * 调用链：[Log.debug/info/warn/error] → [write] → [maybeRoll] → 追加到日志文件。
     * 所有 I/O 在 [lock] 内串行执行，线程安全。I/O 异常被静默吞掉，不影响业务调用方。
     *
     * @param level  日志级别，如 "DEBUG"、"INFO"、"WARN"、"ERROR"（右侧补空格对齐为 5 位）
     * @param name   日志器名称，如 "core/RuleEngine"（用于区分来源）
     * @param msg    日志消息
     * @param t      关联异常（非 null 时在消息下方追加完整堆栈）
     */
    fun write(level: String, name: String, msg: String, t: Throwable? = null) {
        val ts    = LocalDateTime.now().format(timestampFmt)
        val entry = buildString {
            append("$ts [${level.padEnd(5)}] [$name] $msg\n")
            if (t != null) {
                // 追加完整堆栈，确保末尾有换行
                append(t.stackTraceToString())
                if (!endsWith('\n')) append('\n')
            }
        }
        lock.withLock {
            runCatching {
                maybeRoll()
                // 追加模式写入，避免覆盖已有日志
                BufferedWriter(FileWriter(logFile.toFile(), true)).use { it.write(entry) }
            }
        }
    }

    /**
     * 检查并触发日志滚动（在 [lock] 内调用）。
     *
     * 满足以下任一条件时滚动：
     * 1. 跨日（today != trackDate）：将旧文件归档为 `flowdoc-YYYY-MM-DD-N.log`
     * 2. 超大（文件超过 [MAX_FILE_BYTES]）：将当日文件归档，序号从 1 递增直到无冲突
     *
     * 滚动后：
     * - 将当前 flowdoc.log 重命名为带日期的归档文件
     * - 更新 [trackDate] 为今天
     * - 异步触发 [purgeOldFiles] 清理过期归档
     */
    private fun maybeRoll() {
        val file    = logFile.toFile()
        val today   = LocalDate.now()
        val byDate  = today != trackDate
        val bySize  = file.exists() && file.length() >= MAX_FILE_BYTES

        // 文件不存在（第一次写）或无需滚动时直接返回
        if (!file.exists() || (!byDate && !bySize)) return

        // 跨日滚动时归档日期为旧日期（trackDate），超大滚动时为今天
        val archiveDate = if (byDate) trackDate else today
        trackDate = today

        // 查找该日期下未被使用的序号（避免覆盖同一天内的多次归档文件）
        var seq = 1
        var dest: Path
        do {
            dest = logDir.resolve("flowdoc-${archiveDate.format(dateFmt)}-$seq.log")
            seq++
        } while (dest.toFile().exists())

        runCatching { Files.move(logFile, dest) }
        runCatching { purgeOldFiles() }
    }

    /**
     * 清理超过 [RETAIN_DAYS] 天的归档日志文件。
     *
     * 归档文件命名格式：`flowdoc-YYYY-MM-DD-N.log`（N 为序号）。
     * 解析文件名中的日期，若早于截止日期则删除。
     * 任何解析失败（如文件名格式不符）均被忽略，不影响其他文件的清理。
     */
    private fun purgeOldFiles() {
        val cutoff = LocalDate.now().minusDays(RETAIN_DAYS)
        Files.list(logDir).use { stream ->
            stream
                .filter { p ->
                    val n = p.fileName.toString()
                    // 匹配归档文件（排除当前活跃文件 flowdoc.log）
                    n.startsWith("flowdoc-") && n.endsWith(".log") && n != "flowdoc.log"
                }
                .forEach { path ->
                    val n = path.fileName.toString()
                    runCatching {
                        // 文件名格式：flowdoc-YYYY-MM-DD-N.log，前 18 位内含日期的 10 位
                        val dateStr = n.removePrefix("flowdoc-").take(10)
                        val fileDate = LocalDate.parse(dateStr, dateFmt)
                        if (fileDate.isBefore(cutoff)) Files.deleteIfExists(path)
                    }
                }
        }
    }
}

/**
 * 轻量级日志门面，由 [FlowDocLog.getLogger] 创建。
 *
 * 典型用法（对象）：
 * ```kotlin
 * private val log = FlowDocLog.getLogger("core/IndexEngine")
 * ```
 */
class Log(private val name: String) {
    fun debug(msg: String)                       = FlowDocLog.write("DEBUG", name, msg)
    fun info (msg: String)                       = FlowDocLog.write("INFO",  name, msg)
    fun warn (msg: String, t: Throwable? = null) = FlowDocLog.write("WARN",  name, msg, t)
    fun error(msg: String, t: Throwable? = null) = FlowDocLog.write("ERROR", name, msg, t)
}
