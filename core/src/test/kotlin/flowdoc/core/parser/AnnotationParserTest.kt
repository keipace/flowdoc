package flowdoc.core.parser

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * AnnotationParser 单元测试（对应测试 ID: UT-P01 ~ UT-P08）。
 *
 * ### 测试覆盖范围：
 * - 完整注解解析（所有字段）
 * - 缺少 flowId 时的 UUID 自动生成
 * - 无 @flow.* 标签时返回 null
 * - 步骤排序
 * - 多参与者解析
 * - 错误解析
 * - KDoc 格式兼容
 * - 多行 summary 合并
 * - 单行注释格式兼容
 * - preprocessComment 预处理
 */
class AnnotationParserTest {

    /**
     * UT-P01：完整注解解析——包含所有 @flow.* 字段的 Javadoc 注释应被完整解析。
     *
     * 验证点：所有字段（flowId、summary、actors、steps、calls、inputs、outputs、errors、notes）
     * 都被正确提取，且类型转换正确（如 errors 解析为 FlowError 对象）。
     */
    @Test
    fun `UT-P01 应能解析包含所有字段的完整 Javadoc 注释`() {
        val raw = """
            /**
             * @flow.id order.checkout
             * @flow.summary 用户结账流程
             * @flow.actor User, OrderService, PaymentService
             * @flow.step 1 用户提交订单
             * @flow.step 2 验证库存
             * @flow.step 3 发起支付
             * @flow.call payment.process
             * @flow.input 购物车数据
             * @flow.output 订单ID
             * @flow.error InsufficientStockException -> 提示用户库存不足
             * @flow.note 支持多种支付方式
             */
        """.trimIndent()

        val result = AnnotationParser.parse(raw)
        assertNotNull(result)
        assertEquals("order.checkout", result!!.flowId)
        assertEquals("用户结账流程", result.summary)
        assertEquals(listOf("User", "OrderService", "PaymentService"), result.actors)
        assertEquals(3, result.steps.size)
        assertEquals(1, result.steps[0].order)
        assertEquals("用户提交订单", result.steps[0].description)
        assertEquals(listOf("payment.process"), result.calls)
        assertEquals(listOf("购物车数据"), result.inputs)
        assertEquals(listOf("订单ID"), result.outputs)
        assertEquals(1, result.errors.size)
        assertEquals("InsufficientStockException", result.errors[0].exceptionType)
        assertEquals("提示用户库存不足", result.errors[0].handling)
        assertEquals(listOf("支持多种支付方式"), result.notes)
    }

    /**
     * UT-P02：缺少 flowId 时应自动生成 UUID。
     *
     * 背景：若开发者只写了 @flow.summary 但忘记写 @flow.id，
     * Parser 应自动分配 UUID 避免索引键为空，而不是返回 null 或抛出异常。
     * 验证 UUID 格式（8-4-4-4-12 小写十六进制）。
     */
    @Test
    fun `UT-P02 缺少 flowId 时应自动生成 UUID`() {
        val raw = """
            /**
             * @flow.summary 测试自动生成 flowId
             * @flow.step 1 执行操作
             */
        """.trimIndent()

        val result = AnnotationParser.parse(raw)
        assertNotNull(result)
        assertFalse(result!!.flowId.isBlank())
        assertTrue(result.flowId.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")))
    }

    /**
     * UT-P03：无任何 @flow.* 标签时应返回 null。
     *
     * 背景：大量 Java 方法有 Javadoc 注释但没有 @flow.* 标签，
     * Parser 应区分"普通 Javadoc"和"含 @flow 的 Javadoc"，后者才解析。
     */
    @Test
    fun `UT-P03 无任何 flow tag 时应返回 null`() {
        val raw = """
            /**
             * 这是普通的 Javadoc 注释
             * @param name 用户名
             * @return 结果
             */
        """.trimIndent()

        val result = AnnotationParser.parse(raw)
        assertNull(result)
    }

    /**
     * UT-P04：步骤应按 order 升序返回，与注释中的书写顺序无关。
     *
     * 背景：开发者可能不按顺序写步骤（如先写 @flow.step 3，再写 @flow.step 1），
     * Parser 应按 order 值排序后返回，不依赖文本顺序。
     */
    @Test
    fun `UT-P04 步骤应按 order 排序返回`() {
        val raw = """
            /**
             * @flow.id test.order
             * @flow.step 3 第三步
             * @flow.step 1 第一步
             * @flow.step 2 第二步
             */
        """.trimIndent()

        val result = AnnotationParser.parse(raw)
        assertNotNull(result)
        assertEquals(listOf(1, 2, 3), result!!.steps.map { it.order })
        assertEquals(listOf("第一步", "第二步", "第三步"), result.steps.map { it.description })
    }

    /**
     * UT-P05：@flow.actor 中用逗号分隔的多个参与者应被拆分为独立字符串。
     *
     * 支持格式：`@flow.actor Client,Server, Database`（逗号前后可有空格）。
     */
    @Test
    fun `UT-P05 actor 应正确解析逗号分隔的多个参与者`() {
        val raw = """
            /**
             * @flow.id test.actors
             * @flow.actor Client,Server, Database
             */
        """.trimIndent()

        val result = AnnotationParser.parse(raw)
        assertNotNull(result)
        assertEquals(listOf("Client", "Server", "Database"), result!!.actors)
    }

    /**
     * UT-P06：@flow.error 的 `->` 分隔符应正确拆分为 exceptionType 和 handling。
     *
     * 格式：`@flow.error <ExceptionType> -> <handling description>`
     * 多个 error 标签应各自独立解析为一个 FlowError 对象。
     */
    @Test
    fun `UT-P06 error 应正确解析异常类型和处理方式`() {
        val raw = """
            /**
             * @flow.id test.error
             * @flow.error IOException -> 记录日志并重试
             * @flow.error TimeoutException -> 返回超时错误
             */
        """.trimIndent()

        val result = AnnotationParser.parse(raw)
        assertNotNull(result)
        assertEquals(2, result!!.errors.size)
        assertEquals("IOException", result.errors[0].exceptionType)
        assertEquals("记录日志并重试", result.errors[0].handling)
        assertEquals("TimeoutException", result.errors[1].exceptionType)
    }

    /**
     * UT-P07：KDoc 格式的注释（Kotlin 使用）与 Javadoc 格式使用相同的语法，应能解析。
     *
     * KDoc 和 Javadoc 格式相同（都以斜杠-双星开头），本测试验证基本兼容性。
     */
    @Test
    fun `UT-P07 应能解析 KDoc 格式的注释`() {
        val raw = """
            /**
             * @flow.id kotlin.method
             * @flow.summary Kotlin 方法注解
             * @flow.step 1 初始化
             * @flow.step 2 执行
             */
        """.trimIndent()

        val result = AnnotationParser.parse(raw)
        assertNotNull(result)
        assertEquals("kotlin.method", result!!.flowId)
        assertEquals(2, result.steps.size)
    }

    /**
     * UT-P08：@flow.summary 后面跟着非 @flow 开头的续行时，应合并到 summary 中。
     *
     * 背景：开发者有时会把 summary 写成多行（续行不以 @flow 开头），
     * Parser 的续行合并逻辑应将这些行追加到当前字段值。
     */
    @Test
    fun `UT-P08 多行 summary 应合并为单行`() {
        val raw = """
            /**
             * @flow.id test.multiline
             * @flow.summary 这是第一行
             * 这是第二行续行内容
             * @flow.step 1 执行
             */
        """.trimIndent()

        val result = AnnotationParser.parse(raw)
        assertNotNull(result)
        assertTrue(result!!.summary.contains("这是第一行"))
        assertTrue(result.summary.contains("这是第二行续行内容"))
    }

    /** 额外：单行 `//` 注释格式（某些代码风格使用单行注释写 @flow 标签） */
    @Test
    fun `应能解析单行注释格式`() {
        val raw = """
            // @flow.id line.comment
            // @flow.summary 单行注释格式
        """.trimIndent()

        val result = AnnotationParser.parse(raw)
        assertNotNull(result)
        assertEquals("line.comment", result!!.flowId)
    }

    /** preprocessComment 辅助方法测试：应去除斜杠-双星、双星-斜杠、行首星号等 Javadoc 分隔符 */
    @Test
    fun `preprocessComment 应正确去除 Javadoc 分隔符`() {
        val raw = "/** * @flow.id test */"
        val lines = AnnotationParser.preprocessComment(raw)
        assertTrue(lines.any { it.contains("@flow.id") })
    }

    /**
     * D-08：@flow.note 的多行续行应以 \n 保留，而非空格合并。
     *
     * 背景：note 字段允许多行自由文本，其他字段（如 summary）只是简单的一句话，用空格合并即可。
     * 修复后，note 的续行保留换行符，序列化写回后格式不丢失。
     */
    @Test
    fun `D-08 flow-note 续行应用换行符而非空格合并`() {
        val raw = """
            /**
             * @flow.id test.note
             * @flow.note 第一行说明
             * 第二行续行内容
             * 第三行续行内容
             * @flow.step 1 执行
             */
        """.trimIndent()

        val result = AnnotationParser.parse(raw)
        assertNotNull(result)
        assertEquals(1, result!!.notes.size)
        // 续行应以 \n 保留，不是以空格连接
        assertTrue(result.notes[0].contains("\n"), "note 续行应包含换行符，实际: ${result.notes[0]}")
        assertTrue(result.notes[0].contains("第一行说明"))
        assertTrue(result.notes[0].contains("第二行续行内容"))
        assertTrue(result.notes[0].contains("第三行续行内容"))
    }
}
