package flowdoc.plugin.util

import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 管理 Mermaid.js 脚本资源，优先从插件内置资源加载（/js/mermaid.min.js），
 * 以 file:// URL 供 JCEF 离线使用，避免网络依赖。
 * 若资源缺失或解压失败则退回 CDN（开发时回退路径）。
 */
object MermaidLoader {

    private const val CDN_URL = "https://cdn.jsdelivr.net/npm/mermaid@10/dist/mermaid.min.js"
    private const val RESOURCE_PATH = "/js/mermaid.min.js"

    /** file:// 或 CDN URL，插件启动时惰性解压一次，后续复用 */
    val scriptUrl: String by lazy { resolveUrl() }

    /** 可直接插入 HTML 的 `<script src="...">` 标签 */
    val scriptTag: String by lazy { "<script src=\"$scriptUrl\"></script>" }

    private fun resolveUrl(): String {
        return try {
            val stream = MermaidLoader::class.java.getResourceAsStream(RESOURCE_PATH)
                ?: return CDN_URL.also {
                    FlowDocLogger.getLogger("util/MermaidLoader").warn(
                        "Bundled mermaid.min.js not found, falling back to CDN"
                    )
                }
            val tmpFile = Files.createTempFile("flowdoc-mermaid-", ".min.js")
            tmpFile.toFile().deleteOnExit()
            stream.use { Files.copy(it, tmpFile, StandardCopyOption.REPLACE_EXISTING) }
            tmpFile.toUri().toString()
        } catch (e: Exception) {
            FlowDocLogger.getLogger("util/MermaidLoader").warn(
                "Failed to extract bundled mermaid.min.js (${e.message}), using CDN"
            )
            CDN_URL
        }
    }
}
