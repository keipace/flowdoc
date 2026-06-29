package flowdoc.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.subcommands

/**
 * FlowDoc CLI 根命令，负责注册所有子命令并提供全局帮助信息。
 *
 * ### 子命令一览：
 * | 命令     | 功能                            | 典型用法                                    |
 * |----------|---------------------------------|---------------------------------------------|
 * | parse    | 解析项目，统计 @flow 注解       | `flowdoc parse --root ./src`                |
 * | render   | 渲染指定流程的 Mermaid 图       | `flowdoc render order.create.v1`            |
 * | check    | 执行规约检查（CI 集成用）       | `flowdoc check --fail-on warning`           |
 * | search   | 按关键词搜索注解                | `flowdoc search "下单"`                     |
 * | drift    | 检测注解漂移（需要 LLM）        | `flowdoc drift order.create.v1 --api-key …` |
 * | draft    | LLM 起草注解初稿（需要 LLM）   | `flowdoc draft order.create.v1 --api-key …` |
 *
 * ### 使用 Clikt 框架：
 * Clikt 是 Kotlin CLI 框架，通过委托属性声明参数和选项，比手动解析 args[] 更安全。
 * 根命令的 `run()` 不执行任何逻辑（子命令执行前会先调用父命令的 `run()`，
 * 保持为空确保只输入 `flowdoc` 时展示帮助）。
 */
class FlowDocCli : CliktCommand(
    name = "flowdoc",
    help = "FlowDoc - 代码流程文档工具"
) {
    override fun run() = Unit
}

/**
 * CLI 入口函数，组装命令树并委托给 Clikt 处理。
 *
 * Clikt 会自动处理：
 * - 命令路由（根据第一个 arg 选择子命令）
 * - 参数解析和校验
 * - `--help` 帮助文本生成
 * - 异常捕获和友好错误提示
 */
fun main(args: Array<String>) {
    FlowDocCli()
        .subcommands(
            ParseCommand(),
            RenderCommand(),
            CheckCommand(),
            SearchCommand(),
            DriftCommand(),
            DraftCommand()
        )
        .main(args)
}
