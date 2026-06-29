package flowdoc.app

import flowdoc.core.log.FlowDocLog
import java.nio.file.FileSystems
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.PathMatcher
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

private val log = FlowDocLog.getLogger("app/FileScanner")

/**
 * 文件扫描器：基于 glob 模式在项目目录中枚举源文件，支持包含/排除过滤。
 *
 * ### Glob 模式说明：
 * - `**` 匹配任意层级目录（包括零层）
 * - `*` 匹配单层目录或文件名中的任意字符
 * - `**∕*.java` 匹配所有子目录下的 .java 文件
 * - `*.java` 匹配根目录直接的 .java 文件（不含子目录）
 *
 * ### 注意（关于 Glob 的根目录匹配）：
 * 因此 includePatterns 中通常需要同时写两种模式：
 * ```kotlin
 * listOf("**∕*.java", "*.java")
 * ```
 * 只写 `**∕*.java` 在某些实现中可能遗漏根目录直接的文件。
 *
 * ### 匹配逻辑：
 * 包含（included）且不排除（!excluded）的文件才会被返回。
 * 路径统一转换为正斜杠（避免 Windows 反斜杠导致 Glob 匹配失败）。
 */
object FileScanner {

    /**
     * 扫描指定根目录，返回匹配 include 模式且不匹配 exclude 模式的文件路径列表。
     *
     * @param root 项目根目录（必须存在，否则直接返回空列表）
     * @param includePatterns glob 包含模式列表，相对于 root 匹配
     * @param excludePatterns glob 排除模式列表，相对于 root 匹配
     * @return 满足条件的文件绝对路径列表（不保证顺序）
     */
    fun scan(
        root: Path,
        includePatterns: List<String>,
        excludePatterns: List<String>
    ): List<Path> {
        val start = System.currentTimeMillis()
        log.info("scan: root=$root, include=${includePatterns.size} pattern(s), exclude=${excludePatterns.size} pattern(s)")
        log.debug("scan: includePatterns=$includePatterns")
        if (excludePatterns.isNotEmpty()) log.debug("scan: excludePatterns=$excludePatterns")

        val fs              = FileSystems.getDefault()
        val includeMatchers = includePatterns.map { fs.getPathMatcher("glob:$it") }
        val excludeMatchers = excludePatterns.map { fs.getPathMatcher("glob:$it") }

        val result = mutableListOf<Path>()
        if (!Files.exists(root)) {
            log.warn("scan: root does not exist: $root")
            return result
        }

        val skipDirs     = setOf(".git", "build", "target", "node_modules", ".gradle", "out", ".idea", "__pycache__")
        var skippedDirs  = 0
        var visitedFiles = 0

        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                return if (dir != root && dir.fileName?.toString() in skipDirs) {
                    log.debug("scan: skipping directory ${dir.fileName}")
                    skippedDirs++
                    FileVisitResult.SKIP_SUBTREE
                } else FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                visitedFiles++
                val relativeStr = root.relativize(file).toString().replace('\\', '/')
                val included    = includeMatchers.any { it.matches(fs.getPath(relativeStr)) }
                val excluded    = excludeMatchers.any { it.matches(fs.getPath(relativeStr)) }
                if (included && !excluded) result.add(file)
                return FileVisitResult.CONTINUE
            }
        })
        log.info("scan: completed in ${System.currentTimeMillis() - start}ms — " +
            "visited=$visitedFiles files, skipped $skippedDirs dir(s), matched=${result.size} file(s)")
        return result
    }
}
