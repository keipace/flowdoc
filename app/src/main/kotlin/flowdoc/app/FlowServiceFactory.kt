package flowdoc.app

import flowdoc.core.log.FlowDocLog
import flowdoc.core.render.CallGraphRenderer
import flowdoc.core.render.DiagramRenderer
import flowdoc.core.render.FlowchartRenderer
import flowdoc.core.render.SequenceRenderer
import flowdoc.lang.LanguageProvider
import flowdoc.llm.LlmProvider
import java.util.ServiceLoader

private val log = FlowDocLog.getLogger("app/FlowServiceFactory")

/**
 * [FlowService] 工厂：负责组装 [FlowServiceImpl] 所需的依赖，提供两种组装方式。
 *
 * ### 使用方式一：链式注册（适合需要精细控制的场景）
 * ```kotlin
 * val service = FlowServiceFactory()
 *     .registerLanguageProvider(JavaLanguageProvider())
 *     .registerLanguageProvider(KotlinLanguageProvider())  // 未来支持 Kotlin
 *     .registerLlmProvider(OpenAiLlmProvider(config))
 *     .build()
 * ```
 *
 * ### 使用方式二：便捷工厂方法（适合快速启动）
 * ```kotlin
 * val service = FlowServiceFactory.createDefault(openAiProvider)
 * ```
 *
 * ### 设计说明：
 * 工厂不直接实例化 lang-java 模块的类，而是通过反射延迟加载（`Class.forName`），
 * 避免 app 模块在编译时直接依赖 lang-java（保持依赖层级灵活性）。
 * 实际部署时，只需将 lang-java.jar 放入 classpath 即可自动激活。
 */
class FlowServiceFactory {

    private val languageProviders = mutableListOf<LanguageProvider>()
    private var llmProvider: LlmProvider? = null
    private val renderers = mutableListOf<DiagramRenderer>()
    private var editOpExecutor: EditOpExecutor? = null

    /**
     * 注册语言提供者，支持链式调用。
     *
     * 可注册多个提供者（如同时支持 Java 和 Kotlin），
     * 运行时按文件扩展名自动选择对应提供者。
     */
    fun registerLanguageProvider(provider: LanguageProvider): FlowServiceFactory {
        languageProviders.add(provider)
        return this
    }

    /**
     * 注册 LLM 提供者，支持链式调用。
     *
     * LLM 提供者是可选的：
     * - 注册后：`draftAnnotation` 和 `detectDrift` 功能可用
     * - 不注册：以上两个方法调用时会抛出 [IllegalStateException]，其他功能不受影响
     */
    fun registerLlmProvider(provider: LlmProvider): FlowServiceFactory {
        llmProvider = provider
        return this
    }

    /**
     * 注册图表渲染器，支持链式调用。
     *
     * 允许宿主注册自定义渲染器（如 PlantUML 渲染器），或覆盖默认渲染器。
     * 若不注册任何渲染器，[build] 会自动使用内置的三个默认渲染器（Flowchart/Sequence/CallGraph）。
     */
    fun registerRenderer(renderer: DiagramRenderer): FlowServiceFactory {
        renderers.add(renderer)
        return this
    }

    /**
     * 注册 EditOp 执行器，支持链式调用。
     *
     * 注册后，[FlowService.updateAnnotation] 会在计算出 EditOp 列表后自动调用此执行器写回文件。
     * 若不注册，EditOp 仍会在 [UpdateResult.editOps] 中返回，由宿主自行执行（向后兼容）。
     */
    fun registerEditOpExecutor(executor: EditOpExecutor): FlowServiceFactory {
        editOpExecutor = executor
        return this
    }

    /**
     * 构建 [FlowService] 实例。
     *
     * @throws IllegalArgumentException 若未注册任何 LanguageProvider
     */
    fun build(): FlowService {
        require(languageProviders.isNotEmpty()) { "至少需要注册一个 LanguageProvider" }
        log.info("build: providers=${languageProviders.map { it.languageId }}, " +
            "llm=${llmProvider?.providerId ?: "none"}, renderers=${renderers.size}, " +
            "editOpExecutor=${editOpExecutor != null}")
        return FlowServiceImpl(
            languageProviders = languageProviders.toList(),
            llmProvider       = llmProvider,
            renderers         = renderers.toList(),
            editOpExecutor    = editOpExecutor
        )
    }

    companion object {

        /**
         * 便捷工厂方法：通过 [ServiceLoader] 自动发现所有 [LanguageProvider] 实现，创建 [FlowService]。
         *
         * 各语言模块在 `META-INF/services/flowdoc.lang.LanguageProvider` 中声明自己的实现类，
         * 放入 classpath 后即可被自动发现，无需修改此方法。
         *
         * @param llmProvider 可选的 LLM 提供者，传 null 则不启用 AI 功能
         * @return 配置好的 FlowService 实例
         * @throws IllegalArgumentException 若 classpath 中未发现任何 LanguageProvider 实现
         */
        fun createDefault(llmProvider: LlmProvider? = null): FlowService {
            log.info("createDefault: discovering LanguageProvider via ServiceLoader, llm=${llmProvider?.providerId ?: "none"}")

            val cl        = LanguageProvider::class.java.classLoader
            val providers = ServiceLoader.load(LanguageProvider::class.java, cl).toList()
                .ifEmpty { ServiceLoader.load(LanguageProvider::class.java).toList() }

            if (providers.isEmpty()) {
                log.error("createDefault: no LanguageProvider found via ServiceLoader " +
                    "(classloader=${cl::class.java.simpleName})")
            } else {
                log.info("createDefault: discovered ${providers.size} provider(s): " +
                    "${providers.map { "${it.languageId}(${it.supportedExtensions.joinToString()})" }}")
            }
            require(providers.isNotEmpty()) { "classpath 中未发现任何 LanguageProvider 实现，请确认语言模块已加入 classpath" }

            return FlowServiceFactory()
                .apply { providers.forEach { registerLanguageProvider(it) } }
                .registerRenderer(FlowchartRenderer())
                .registerRenderer(SequenceRenderer())
                .registerRenderer(CallGraphRenderer())
                .apply { if (llmProvider != null) registerLlmProvider(llmProvider) }
                .build()
        }
    }
}
