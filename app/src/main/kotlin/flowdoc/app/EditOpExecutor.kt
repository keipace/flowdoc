package flowdoc.app

import flowdoc.core.model.EditOp

/**
 * EditOp 执行器接口：将 [EditOp] 指令列表应用到实际文件或宿主 API。
 *
 * ### 为什么需要此接口？
 * [flowdoc.core.writeback.EditOpApplier] 只负责将 EditOp 应用到文本内容，不直接写文件。
 * 不同宿主写文件的方式不同：
 * - CLI：直接用 `Files.writeString()` 写文件（见 `flowdoc.cli.FileEditOpExecutor`）
 * - IDEA 插件：必须通过 PSI `WriteCommandAction` 写文件，才能支持 undo/redo
 * - LSP 服务：需要将 EditOp 转换为 `WorkspaceEdit` 消息发送给客户端
 *
 * 通过此接口，[FlowServiceImpl] 可在 `updateAnnotation` 后自动执行写回，
 * 无需了解宿主的具体 I/O 实现。
 *
 * ### 使用方式：
 * ```kotlin
 * FlowServiceFactory()
 *     .registerLanguageProvider(JavaLanguageProvider())
 *     .registerEditOpExecutor(FileEditOpExecutor())
 *     .build()
 * ```
 *
 * 若不注册 EditOpExecutor，`updateAnnotation` 仍返回 [UpdateResult.editOps]，
 * 由宿主自行决定何时执行（保持向后兼容）。
 */
interface EditOpExecutor {
    fun execute(ops: List<EditOp>)
}
