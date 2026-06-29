package flowdoc.plugin.util

import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 加载 svg-pan-zoom 库，优先从插件内置资源 /js/svg-pan-zoom.min.js 读取，
 * 缺失时自动回退 CDN（网络可用时可用，无需手动下载）。
 *
 * 如需离线使用：将 svg-pan-zoom.min.js（v3.x）放入
 * host/idea-plugin/src/main/resources/js/svg-pan-zoom.min.js 即可。
 */
object SvgPanZoomLoader {

    private const val CDN_URL      = "https://cdn.jsdelivr.net/npm/svg-pan-zoom@3/dist/svg-pan-zoom.min.js"
    private const val RESOURCE_PATH = "/js/svg-pan-zoom.min.js"

    val scriptTag: String by lazy { "<script src=\"${resolveUrl()}\"></script>" }

    private fun resolveUrl(): String {
        return try {
            val stream = SvgPanZoomLoader::class.java.getResourceAsStream(RESOURCE_PATH)
                ?: return CDN_URL.also {
                    FlowDocLogger.getLogger("util/SvgPanZoomLoader")
                        .info("svg-pan-zoom.min.js not bundled, using CDN")
                }
            val tmp = Files.createTempFile("flowdoc-svgpanzoom-", ".min.js")
            tmp.toFile().deleteOnExit()
            stream.use { Files.copy(it, tmp, StandardCopyOption.REPLACE_EXISTING) }
            tmp.toUri().toString()
        } catch (e: Exception) {
            FlowDocLogger.getLogger("util/SvgPanZoomLoader")
                .warn("Failed to extract svg-pan-zoom.min.js (${e.message}), using CDN")
            CDN_URL
        }
    }
}
