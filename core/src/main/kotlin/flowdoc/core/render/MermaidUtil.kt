package flowdoc.core.render

/**
 * 将任意字符串转为合法的 Mermaid 节点 ID。
 *
 * Mermaid 节点 ID 只允许字母（a-z、A-Z）、数字（0-9）和下划线（_）。
 * 其他字符（如点号 `.`、连字符 `-`、括号等）均替换为 `_`。
 *
 * 使用场景：
 * - flowId（如 "order.create.v1" → "order_create_v1"）
 * - 类/方法全限定名（如 "com.example.OrderService" → "com_example_OrderService"）
 * - 异常类型名（如 "java.io.IOException" → "java_io_IOException"）
 *
 * 注意：不同 ID 经替换后可能产生碰撞（如 "a.b" 和 "a_b" 都映射为 "a_b"）。
 * FlowchartRenderer 通过 usedPrefixes 集合检测并消解碰撞（附加数字后缀）。
 */
internal fun sanitizeMermaidId(id: String): String =
    id.replace(Regex("[^a-zA-Z0-9_]"), "_")
