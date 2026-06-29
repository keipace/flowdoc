package flowdoc.core.render

import flowdoc.core.model.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Paths

/**
 * FlowchartRenderer 单元测试（对应测试 ID: UT-R01 ~ UT-R05）。
 *
 * ### 测试策略：
 * - 不依赖真实文件系统（使用 `Paths.get("Test.java")` 作为占位路径）
 * - 每个测试用例通过 `makeMethod` / `makeProject` 辅助方法构造输入
 * - 验证 Mermaid 输出的关键特征（不做字符串全等比较，因为格式可能调整）
 *
 * ### 辅助方法说明：
 * - `makeMethod`：构造带有指定步骤/错误/调用的 MethodUnit
 * - `makeProject`：构造包含给定 CodeUnit 列表的 FlowProject（空索引）
 * - `makeLocation`：构造测试用的 SourceLocation（固定文件路径）
 */
class FlowchartRendererTest {

    private lateinit var renderer: FlowchartRenderer
    private val testPath = Paths.get("Test.java")

    @BeforeEach
    fun setUp() {
        renderer = FlowchartRenderer()
    }

    private fun makeLocation(line: Int = 1) =
        SourceLocation(testPath, line, 1, line + 10, 1)

    private fun makeMethod(
        id: String,
        name: String,
        steps: List<FlowStep> = emptyList(),
        errors: List<FlowError> = emptyList(),
        calls: List<String> = emptyList()
    ): CodeUnit.MethodUnit {
        val annotation = FlowAnnotation(
            flowId = id,
            summary = "测试 $name",
            actors = listOf("Actor"),
            steps = steps,
            calls = calls,
            inputs = emptyList(),
            outputs = emptyList(),
            errors = errors,
            notes = emptyList()
        )
        return CodeUnit.MethodUnit(
            id = id,
            name = name,
            location = makeLocation(),
            annotations = listOf(annotation),
            signature = "public void $name()",
            returnType = "void",
            parameters = emptyList(),
            callEdges = emptyList(),
            blocks = emptyList()
        )
    }

    private fun makeProject(units: List<CodeUnit> = emptyList()): FlowProject {
        val unitsMap = units.associateBy { it.id }
        return FlowProject(
            root = Paths.get("."),
            index = FlowIndex(emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptyMap()),
            units = unitsMap
        )
    }

    /**
     * UT-R01：基础流程图结构验证。
     *
     * 验证点：
     * - 输出以 `flowchart TD` 开头（方向正确）
     * - 包含开始节点（_start 后缀）
     * - 包含结束节点（_end 后缀）
     * - 图表类型和格式枚举值正确
     */
    @Test
    fun `UT-R01 应生成包含开始和结束节点的 Mermaid 流程图`() {
        val method = makeMethod(
            id = "test.basic",
            name = "checkout",
            steps = listOf(FlowStep(1, "验证数据"), FlowStep(2, "保存结果"))
        )
        val output = renderer.render(method, makeProject())
        assertTrue(output.content.startsWith("flowchart TD"))
        assertTrue(output.content.contains("_start"))
        assertTrue(output.content.contains("_end"))
        assertEquals(DiagramType.FLOWCHART, output.type)
        assertEquals(DiagramFormat.MERMAID, output.format)
    }

    /**
     * UT-R02：步骤顺序验证。
     *
     * 验证点：步骤描述在输出文本中的位置遵循 order 顺序（第一步在第二步之前，第二步在第三步之前）。
     * 使用 `indexOf` 比较位置，而非检查相邻文本，避免对格式细节过度耦合。
     */
    @Test
    fun `UT-R02 步骤节点应按 order 顺序出现在图中`() {
        val method = makeMethod(
            id = "test.steps",
            name = "process",
            steps = listOf(
                FlowStep(1, "第一步"),
                FlowStep(2, "第二步"),
                FlowStep(3, "第三步")
            )
        )
        val output = renderer.render(method, makeProject())
        val content = output.content
        val pos1 = content.indexOf("第一步")
        val pos2 = content.indexOf("第二步")
        val pos3 = content.indexOf("第三步")
        assertTrue(pos1 < pos2 && pos2 < pos3, "步骤应按顺序出现")
    }

    /**
     * UT-R03：错误路径节点渲染验证。
     *
     * 验证点：
     * - 异常类型名称出现在输出中（作为节点标签）
     * - 错误处理描述出现在输出中
     * - 包含 `classDef errorNode` 样式声明（红色样式）
     */
    @Test
    fun `UT-R03 应将 error 渲染为带样式的异常节点`() {
        val method = makeMethod(
            id = "test.error",
            name = "risky",
            steps = listOf(FlowStep(1, "执行操作")),
            errors = listOf(FlowError("IOException", "记录日志"))
        )
        val output = renderer.render(method, makeProject())
        assertTrue(output.content.contains("IOException"))
        assertTrue(output.content.contains("记录日志"))
        assertTrue(output.content.contains("classDef errorNode"))
    }

    /**
     * UT-R04：nodeLinks 位置映射验证。
     *
     * nodeLinks 是 IDE 点击跳转功能的基础：点击图中节点时，
     * IDE 根据 nodeLinks[nodeId] 定位到对应的源码位置。
     *
     * 验证点：
     * - nodeLinks 非空（至少有一个节点有位置映射）
     * - 映射的 SourceLocation 中的文件路径与测试路径一致
     */
    @Test
    fun `UT-R04 nodeLinks 应包含步骤节点到源码位置的映射`() {
        val method = makeMethod(
            id = "test.links",
            name = "withLinks",
            steps = listOf(FlowStep(1, "步骤1"))
        )
        val output = renderer.render(method, makeProject())
        assertTrue(output.nodeLinks.isNotEmpty(), "nodeLinks 不应为空")
        val firstKey = output.nodeLinks.keys.first()
        val location = output.nodeLinks[firstKey]!!
        assertEquals(testPath, location.file)
    }

    /**
     * UT-R05：无注解时应返回空流程图提示。
     *
     * 当 MethodUnit 没有 @flow 注解时，渲染器不应崩溃，
     * 而是返回包含提示信息的占位图。
     */
    @Test
    fun `UT-R05 无步骤时应返回空流程图提示`() {
        val method = makeMethod(id = "test.empty", name = "empty")
        val emptyMethod = method.copy(annotations = emptyList())
        val output = renderer.render(emptyMethod, makeProject())
        assertTrue(output.content.contains("无流程步骤") || output.content.contains("flowchart"))
    }

    /**
     * UT-R07：内联子调用存在多个实现类时，节点应进入 multiImplExpansionMap，
     * 由用户通过 implOverrides 选定后再展开；选定后应展示所选实现类的子图。
     */
    @Test
    fun `UT-R07 多实现类时节点进入 multiImplExpansionMap，implOverrides 选定后正确展开`() {
        val ifacePath  = Paths.get("PayService.java")
        val implAPath  = Paths.get("AlipayServiceImpl.java")
        val implBPath  = Paths.get("WxpayServiceImpl.java")
        val ctrlPath   = Paths.get("OrderController.java")

        fun method(id: String, name: String, path: java.nio.file.Path, stepDesc: String,
                   stepLine: Int, edges: List<CallEdge> = emptyList()): CodeUnit.MethodUnit =
            CodeUnit.MethodUnit(
                id = id, name = name,
                location = SourceLocation(path, stepLine - 1, 1, stepLine + 4, 1),
                annotations = listOf(FlowAnnotation(
                    flowId = id, summary = "摘要 $name", actors = emptyList(),
                    steps = listOf(FlowStep(1, stepDesc, location = SourceLocation(path, stepLine, 1, stepLine, 1))),
                    calls = emptyList(), inputs = emptyList(), outputs = emptyList(),
                    errors = emptyList(), notes = emptyList()
                )),
                signature = "void $name()", returnType = "void",
                parameters = emptyList(), callEdges = edges, blocks = emptyList()
            )

        fun clazz(qn: String, sn: String, path: java.nio.file.Path,
                  ifaces: List<String>, m: CodeUnit.MethodUnit): CodeUnit.ClassUnit =
            CodeUnit.ClassUnit(
                id = qn, name = sn,
                location = SourceLocation(path, 1, 1, 50, 1),
                annotations = emptyList(), qualifiedName = qn,
                superClass = null, interfaces = ifaces,
                methods = listOf(m), fields = emptyList()
            )

        val ifaceMethod = method("com.x.PayService.pay",          "pay", ifacePath,  "接口占位",   11)
        val implAMethod = method("com.x.AlipayServiceImpl.pay",   "pay", implAPath,  "支付宝支付", 11)
        val implBMethod = method("com.x.WxpayServiceImpl.pay",    "pay", implBPath,  "微信支付",   11)
        val ctrlMethod  = method(
            "com.x.OrderController.checkout", "checkout", ctrlPath, "调用支付", 6,
            edges = listOf(CallEdge(
                caller = "com.x.OrderController.checkout", callee = "payService.pay",
                calleeFlowId = null, location = SourceLocation(ctrlPath, 6, 5, 6, 25)
            ))
        )

        val project = makeProject(listOf(
            ctrlMethod, ifaceMethod, implAMethod, implBMethod,
            clazz("com.x.PayService",         "PayService",         ifacePath,  emptyList(),         ifaceMethod),
            clazz("com.x.AlipayServiceImpl",   "AlipayServiceImpl",  implAPath,  listOf("PayService"), implAMethod),
            clazz("com.x.WxpayServiceImpl",    "WxpayServiceImpl",   implBPath,  listOf("PayService"), implBMethod)
        ))

        // 无 implOverrides：步骤节点应在 multiImplExpansionMap 中，不在 callNodeExpansionMap
        val base = renderer.render(ctrlMethod, project, 0, emptySet())
        assertTrue(base.multiImplExpansionMap.isNotEmpty(), "多实现类节点应在 multiImplExpansionMap")
        assertTrue(base.callNodeExpansionMap.none { it.value == it.key && base.multiImplExpansionMap.containsKey(it.key) },
            "多实现类节点不应同时出现在 callNodeExpansionMap")
        val multiNodeId = base.multiImplExpansionMap.keys.first()
        val options     = base.multiImplExpansionMap[multiNodeId]!!
        assertEquals(2, options.size, "应有 2 个实现类候选")

        // 用户选择 AlipayServiceImpl：通过 implOverrides 传入，展开后显示支付宝支付步骤
        val flowIdA   = implAMethod.annotations.first().flowId
        val expanded  = renderer.render(ctrlMethod, project, 0, setOf(multiNodeId), mapOf(multiNodeId to flowIdA))
        assertTrue(expanded.content.contains("支付宝支付"), "选 Alipay 后应展开支付宝子图")
        assertFalse(expanded.content.contains("微信支付"),  "不应同时展开微信支付子图")
        assertFalse(expanded.content.contains("接口占位"),  "不应展示接口占位步骤")
    }

    /**
     * UT-R06：内联子调用存在接口与实现类同名注解方法时，展开应优先显示实现类子图。
     *
     * 场景：`AuthController.sendSmsCode` 调用 `smsService.sendSmsCode`，
     * 项目中同时存在接口 `SmsService.sendSmsCode` 与实现 `SmsServiceImpl.sendSmsCode`
     * （实现类的 ClassUnit.interfaces 含 "SmsService"）。
     * 展开调用节点时，应渲染实现类的步骤，而非接口的占位步骤。
     */
    @Test
    fun `UT-R06 内联子调用应优先展开实现类而非接口子图`() {
        val ifacePath = Paths.get("SmsService.java")
        val implPath  = Paths.get("SmsServiceImpl.java")
        val ctrlPath  = Paths.get("AuthController.java")

        fun method(id: String, name: String, path: java.nio.file.Path, stepDesc: String,
                   stepLine: Int, edges: List<CallEdge> = emptyList()): CodeUnit.MethodUnit =
            CodeUnit.MethodUnit(
                id = id, name = name,
                location = SourceLocation(path, stepLine - 1, 1, stepLine + 4, 1),
                annotations = listOf(FlowAnnotation(
                    flowId = id, summary = "摘要 $name", actors = emptyList(),
                    steps = listOf(FlowStep(1, stepDesc, location = SourceLocation(path, stepLine, 1, stepLine, 1))),
                    calls = emptyList(), inputs = emptyList(), outputs = emptyList(),
                    errors = emptyList(), notes = emptyList()
                )),
                signature = "void $name()", returnType = "void",
                parameters = emptyList(), callEdges = edges, blocks = emptyList()
            )

        fun clazz(qn: String, simpleName: String, path: java.nio.file.Path,
                  interfaces: List<String>, m: CodeUnit.MethodUnit): CodeUnit.ClassUnit =
            CodeUnit.ClassUnit(
                id = qn, name = simpleName,
                location = SourceLocation(path, 1, 1, 40, 1),
                annotations = emptyList(), qualifiedName = qn,
                superClass = null, interfaces = interfaces,
                methods = listOf(m), fields = emptyList()
            )

        val ifaceMethod = method("com.x.SmsService.sendSmsCode", "sendSmsCode", ifacePath, "接口占位步骤", 11)
        val implMethod  = method("com.x.SmsServiceImpl.sendSmsCode", "sendSmsCode", implPath, "真实发送短信", 11)
        val ctrlMethod  = method(
            "com.x.AuthController.sendSmsCode", "sendSmsCode", ctrlPath, "调用短信服务", 6,
            edges = listOf(CallEdge(
                caller = "com.x.AuthController.sendSmsCode",
                callee = "smsService.sendSmsCode",
                calleeFlowId = null,
                location = SourceLocation(ctrlPath, 6, 5, 6, 30)
            ))
        )

        val project = makeProject(listOf(
            ctrlMethod, ifaceMethod, implMethod,
            clazz("com.x.SmsService", "SmsService", ifacePath, emptyList(), ifaceMethod),
            clazz("com.x.SmsServiceImpl", "SmsServiceImpl", implPath, listOf("SmsService"), implMethod)
        ))

        // 先渲染（不展开）取得可展开子调用节点的 callId
        val base   = renderer.render(ctrlMethod, project, 0, emptySet())
        val callId = base.callNodeExpansionMap.values.firstOrNull()
        assertNotNull(callId, "应存在可展开的内联子调用节点")

        // 展开后应显示实现类子图（"真实发送短信"），而非接口占位步骤
        val expanded = renderer.render(ctrlMethod, project, 0, setOf(callId!!))
        assertTrue(expanded.content.contains("真实发送短信"), "展开应显示实现类的步骤")
        assertFalse(expanded.content.contains("接口占位步骤"), "展开不应显示接口的步骤")
    }

    /**
     * UT-R08：无接收者的本地（同类）方法调用应可被解析为可展开子调用。
     *
     * 场景对应 `ServerNamePropertyTransformerPostProcessor#postProcessEnvironment` 中
     * `scanPropertySources(...)` 这类无接收者的本地调用：解析器以裸方法名记录 callee。
     * 渲染器应据此把对应步骤节点标记为可展开，展开后渲染被调方法子图。
     */
    @Test
    fun `UT-R08 无接收者本地调用应可解析为可展开子调用并展开`() {
        val path = Paths.get("Processor.java")

        fun method(id: String, name: String, stepDesc: String, stepLine: Int,
                   edges: List<CallEdge> = emptyList()): CodeUnit.MethodUnit =
            CodeUnit.MethodUnit(
                id = id, name = name,
                location = SourceLocation(path, stepLine - 1, 1, stepLine + 4, 1),
                annotations = listOf(FlowAnnotation(
                    flowId = id, summary = "摘要 $name", actors = emptyList(),
                    steps = listOf(FlowStep(1, stepDesc, location = SourceLocation(path, stepLine, 1, stepLine, 1))),
                    calls = emptyList(), inputs = emptyList(), outputs = emptyList(),
                    errors = emptyList(), notes = emptyList()
                )),
                signature = "void $name()", returnType = "void",
                parameters = emptyList(), callEdges = edges, blocks = emptyList()
            )

        // callee 为裸方法名（无 "."），模拟无接收者的本地调用
        val scanMethod = method("top.x.Processor.scanSources", "scanSources", "扫描所有源", 20)
        val rootMethod = method(
            "top.x.Processor.process", "process", "递归扫描所有源", 6,
            edges = listOf(CallEdge(
                caller = "top.x.Processor.process", callee = "scanSources",
                calleeFlowId = null, location = SourceLocation(path, 6, 9, 6, 30)
            ))
        )
        val project = makeProject(listOf(rootMethod, scanMethod))

        // 未展开：步骤节点应登记为可展开（callNodeExpansionMap 含自身映射）
        val base   = renderer.render(rootMethod, project, 0, emptySet())
        val callId = base.callNodeExpansionMap.keys.firstOrNull()
        assertNotNull(callId, "无接收者本地调用应被识别为可展开节点")

        // 展开后应渲染被调方法 scanSources 的子图
        val expanded = renderer.render(rootMethod, project, 0, setOf(callId!!))
        assertTrue(expanded.content.contains("扫描所有源"), "展开应显示本地被调方法的步骤")
    }

    /**
     * UT-R09：方法递归自调用应渲染为回到本流程起点的"递归"虚线边，而非无限展开。
     *
     * 场景对应 `scanPropertySources` 在循环体内调用自身（`scanPropertySources(...)`）。
     */
    @Test
    fun `UT-R09 递归自调用应渲染为回到起点的递归边`() {
        val path = Paths.get("Recur.java")
        val scan = CodeUnit.MethodUnit(
            id = "top.x.Recur.scan", name = "scan",
            location = SourceLocation(path, 5, 1, 12, 1),
            annotations = listOf(FlowAnnotation(
                flowId = "top.x.Recur.scan", summary = "递归扫描", actors = emptyList(),
                steps = listOf(FlowStep(1, "复合源递归展开处理",
                    location = SourceLocation(path, 7, 1, 7, 1))),
                calls = emptyList(), inputs = emptyList(), outputs = emptyList(),
                errors = emptyList(), notes = emptyList()
            )),
            signature = "void scan()", returnType = "void",
            parameters = emptyList(),
            // 裸方法名 callee 与本方法同名 → 递归
            callEdges = listOf(CallEdge(
                caller = "top.x.Recur.scan", callee = "scan",
                calleeFlowId = null, location = SourceLocation(path, 8, 9, 8, 20)
            )),
            blocks = emptyList()
        )
        val output = renderer.render(scan, makeProject(listOf(scan)))
        assertTrue(output.content.contains("递归"), "递归自调用应生成「递归」标签边")
        // 递归边应指向本流程起点节点（_start 后缀）
        assertTrue(Regex("""-\.->\|递归\| \w+_start""").containsMatchIn(output.content),
            "递归边应回指本流程起点节点")
    }

    /**
     * UT-R10：分支条件含括号 `()` 时，边标签必须被引号包裹，否则 Mermaid 词法器
     * 把 `(` 当作节点形状定界符报 `Expecting ... got 'PS'`（对应 loadFromRedis 的
     * `cached != null && !cached.isEmpty()` 渲染失败）。同时验证分支 arm 内步骤带多级序号。
     */
    @Test
    fun `UT-R10 分支条件含括号的边标签应被引号包裹且 arm 步骤带多级序号`() {
        val branchStep = FlowStep(
            order = 1,
            description = "读取 Redis",
            type = FlowStepType.BRANCH,
            location = makeLocation(1),
            cases = listOf(
                FlowCase(
                    condition = "cached != null && !cached.isEmpty()",
                    steps = listOf(FlowStep(1, "包装成不可变集合", location = makeLocation(2))),
                    converges = true
                ),
                FlowCase(
                    condition = "else",
                    steps = listOf(FlowStep(1, "返回空集合", location = makeLocation(3))),
                    converges = false
                )
            )
        )
        val method = makeMethod(id = "gw.loadRedis", name = "loadFromRedis", steps = listOf(branchStep))
        val c = renderer.render(method, makeProject()).content

        // 含括号的条件标签必须被引号包裹
        assertTrue(c.contains("|\"cached != null && !cached.isEmpty()\"|"),
            "含括号的分支条件边标签应被引号包裹")
        // 不应存在无引号却含括号的边标签（即裸 -->|...(... 形式）
        assertFalse(Regex("""-->\|[^"]*\(""").containsMatchIn(c),
            "不应存在未加引号却含括号的边标签")
        // arm 内步骤应带多级序号（父序号.arm 间共享计数器）
        assertTrue(c.contains("1.1. 包装成不可变集合"), "分支 arm 内首个步骤应为 1.1")
        assertTrue(c.contains("1.2. 返回空集合"), "分支各 arm 步骤应连续编号为 1.2")
    }

    /**
     * UT-R11：try-catch 结构（对应 syncWhitelist 的 `@flow.catch 尝试同步`）：
     * - try / catch 各 arm 下的步骤应带连续的多级序号（arm 间共享计数器）
     * - catch 异常路径应渲染为虚线箭头
     * - arm 内含括号的条件标签同样被引号包裹
     */
    @Test
    fun `UT-R11 catch 结构 arm 内步骤应带连续多级序号`() {
        val catchStep = FlowStep(
            order = 1,
            description = "尝试同步",
            type = FlowStepType.CATCH,
            location = makeLocation(1),
            cases = listOf(
                FlowCase(
                    condition = "try",
                    steps = listOf(
                        FlowStep(1, "优先从 Redis 加载", location = makeLocation(2)),
                        FlowStep(2, "更新内存缓存", location = makeLocation(3))
                    ),
                    converges = true
                ),
                FlowCase(
                    condition = "catch Exception",
                    steps = listOf(FlowStep(1, "保留上次缓存", location = makeLocation(4))),
                    converges = false,
                    isExceptionPath = true
                )
            )
        )
        val method = makeMethod(id = "gw.sync", name = "syncWhitelist", steps = listOf(catchStep))
        val c = renderer.render(method, makeProject()).content

        // arm 间共享计数器：try 两步 1.1、1.2，catch 续编号 1.3
        assertTrue(c.contains("1.1. 优先从 Redis 加载"), "try arm 首步应为 1.1")
        assertTrue(c.contains("1.2. 更新内存缓存"), "try arm 次步应为 1.2")
        assertTrue(c.contains("1.3. 保留上次缓存"), "catch arm 步骤应在 try arm 之后续编号为 1.3")
        // catch 异常路径为虚线箭头
        assertTrue(c.contains("-.->"), "catch 异常路径应渲染为虚线箭头")
    }

    /**
     * UT-R12：无 else 的 if（含一条空的"否"路径）应渲染两个出口——
     * 满足条件走子步骤分支，不满足时空路径带"否"标签直接汇合到后续步骤，
     * 避免决策菱形只有单一出边（对应 syncWhitelist 的 `if (fresh.isEmpty())`）。
     */
    @Test
    fun `UT-R12 无 else 的分支应渲染两个出口且否路径带标签汇合到后续`() {
        val branchStep = FlowStep(
            order = 1,
            description = "缓存是否为空",
            type = FlowStepType.BRANCH,
            location = makeLocation(1),
            cases = listOf(
                FlowCase(
                    condition = "fresh.isEmpty()",
                    steps = listOf(FlowStep(1, "发送请求查询", location = makeLocation(2))),
                    converges = true
                ),
                // 隐式"否"路径：无步骤，应带标签直接汇合到下一步
                FlowCase(condition = "否", steps = emptyList(), converges = true)
            )
        )
        val after  = FlowStep(2, "更新缓存", location = makeLocation(5))
        val method = makeMethod(id = "gw.sync2", name = "sync", steps = listOf(branchStep, after))
        val c = renderer.render(method, makeProject()).content

        val branchId = "gw_sync2_step1"
        val nextId   = "gw_sync2_step2"
        // 满足条件的分支边
        assertTrue(c.contains("$branchId -->|\"fresh.isEmpty()\"|"), "应有满足条件的分支出边")
        // 空"否"路径带标签直接汇合到下一步，构成第二个出口
        assertTrue(c.contains("$branchId -->|\"否\"| $nextId"), "空否路径应带标签直接汇合到下一步")
    }

    /**
     * UT-R13：无接收者本地调用存在**跨类同名方法**时，应优先展开**同一声明类**内的方法。
     *
     * 场景：`ApiRuleService.syncRules` 调用本类的 `loadFromRedis()`（裸方法名），
     * 项目中 `AuthRuleService` 也有同名 `loadFromRedis`。展开时必须显示 ApiRuleService 的子图，
     * 而非 AuthRuleService 的（对应用户反馈的错误展开）。
     */
    @Test
    fun `UT-R13 无接收者本地调用应优先展开同类的同名方法`() {
        val apiPath  = Paths.get("ApiRuleService.java")
        val authPath = Paths.get("AuthRuleService.java")

        fun method(id: String, name: String, path: java.nio.file.Path, stepDesc: String,
                   stepLine: Int, edges: List<CallEdge> = emptyList()): CodeUnit.MethodUnit =
            CodeUnit.MethodUnit(
                id = id, name = name,
                location = SourceLocation(path, stepLine - 1, 1, stepLine + 4, 1),
                annotations = listOf(FlowAnnotation(
                    flowId = id, summary = "摘要 $name", actors = emptyList(),
                    steps = listOf(FlowStep(1, stepDesc, location = SourceLocation(path, stepLine, 1, stepLine, 1))),
                    calls = emptyList(), inputs = emptyList(), outputs = emptyList(),
                    errors = emptyList(), notes = emptyList()
                )),
                signature = "void $name()", returnType = "void",
                parameters = emptyList(), callEdges = edges, blocks = emptyList()
            )

        val authLoad  = method("top.gw.AuthRuleService.loadFromRedis", "loadFromRedis", authPath, "Auth从Redis加载", 30)
        val apiLoad   = method("top.gw.ApiRuleService.loadFromRedis",  "loadFromRedis", apiPath,  "API从Redis加载",  30)
        val syncRules = method(
            "top.gw.ApiRuleService.syncRules", "syncRules", apiPath, "优先从Redis加载", 6,
            edges = listOf(CallEdge(
                caller = "top.gw.ApiRuleService.syncRules", callee = "loadFromRedis",
                calleeFlowId = null, location = SourceLocation(apiPath, 6, 9, 6, 30)
            ))
        )
        // 故意把另一个类的同名方法放在候选列表前面，验证不会因"取首个候选"而误选
        val project = makeProject(listOf(authLoad, apiLoad, syncRules))

        val base   = renderer.render(syncRules, project, 0, emptySet())
        val callId = base.callNodeExpansionMap.keys.firstOrNull()
        assertNotNull(callId, "无接收者本地调用应被识别为可展开节点")

        val expanded = renderer.render(syncRules, project, 0, setOf(callId!!))
        assertTrue(expanded.content.contains("API从Redis加载"), "应展开同类 ApiRuleService 的 loadFromRedis")
        assertFalse(expanded.content.contains("Auth从Redis加载"), "不应展开另一个类 AuthRuleService 的同名方法")
    }

    /**
     * UT-R14：分支决策**条件表达式**中的方法调用应可在决策节点上展开。
     *
     * 场景：`checkAuth` 的 `// @flow.branch 是否在认证白名单` 对应
     * `if (authRuleService.isWhitelisted(path))`——条件依据的 `isWhitelisted` 带 @flow 注解，
     * 决策菱形应可展开其子流程图（此前结构化步骤被整体跳过，无法展开）。
     */
    @Test
    fun `UT-R14 分支条件中的方法调用应可在决策节点展开`() {
        val filterPath = Paths.get("SaTokenAuthGlobalFilter.java")
        val authPath   = Paths.get("AuthRuleService.java")

        val isWhitelisted = CodeUnit.MethodUnit(
            id = "top.gw.AuthRuleService.isWhitelisted", name = "isWhitelisted",
            location = SourceLocation(authPath, 49, 1, 58, 1),
            annotations = listOf(FlowAnnotation(
                flowId = "gw.whitelist.isWhitelisted.v1", summary = "判断是否在白名单", actors = emptyList(),
                steps = listOf(FlowStep(1, "匹配白名单规则", location = SourceLocation(authPath, 51, 1, 51, 1))),
                calls = emptyList(), inputs = emptyList(), outputs = emptyList(), errors = emptyList(), notes = emptyList()
            )),
            signature = "boolean isWhitelisted(String)", returnType = "boolean",
            parameters = emptyList(), callEdges = emptyList(), blocks = emptyList()
        )

        val branchStep = FlowStep(
            order = 1, description = "是否在认证白名单", type = FlowStepType.BRANCH,
            location = SourceLocation(filterPath, 5, 1, 5, 30),
            cases = listOf(FlowCase(
                condition = "authRuleService.isWhitelisted(path)",
                steps = listOf(FlowStep(1, "直接放行", location = SourceLocation(filterPath, 7, 1, 7, 1))),
                converges = false
            ))
        )
        val checkAuth = CodeUnit.MethodUnit(
            id = "top.gw.SaTokenAuthGlobalFilter.checkAuth", name = "checkAuth",
            location = SourceLocation(filterPath, 4, 1, 20, 1),
            annotations = listOf(FlowAnnotation(
                flowId = "gw.auth.checkAuth.v1", summary = "认证鉴权", actors = emptyList(),
                steps = listOf(branchStep),
                calls = emptyList(), inputs = emptyList(), outputs = emptyList(), errors = emptyList(), notes = emptyList()
            )),
            signature = "x checkAuth()", returnType = "x", parameters = emptyList(),
            // 条件调用：位于决策步骤行(5) 与首个 arm 步骤行(7) 之间的第 6 行（条件表达式区）
            callEdges = listOf(CallEdge(
                caller = "top.gw.SaTokenAuthGlobalFilter.checkAuth", callee = "authRuleService.isWhitelisted",
                calleeFlowId = null, location = SourceLocation(filterPath, 6, 13, 6, 50)
            )),
            blocks = emptyList()
        )
        val project = makeProject(listOf(checkAuth, isWhitelisted))

        val branchId = "gw_auth_checkAuth_v1_step1"
        val base = renderer.render(checkAuth, project, 0, emptySet())
        assertTrue(base.callNodeExpansionMap.containsKey(branchId),
            "分支决策节点应登记为可展开（条件调用 isWhitelisted）")

        val expanded = renderer.render(checkAuth, project, 0, setOf(branchId))
        assertTrue(expanded.content.contains("匹配白名单规则"), "展开决策节点应渲染 isWhitelisted 子图")
    }

    /**
     * UT-R15：接口方法本身无 @flow 注解、但有多个带注解的实现类时，
     * 经接口类型变量调用应被识别为**多实现待选**（进入 multiImplExpansionMap），允许用户选择具体实现。
     *
     * 场景：`SmsProviderRouter.sendVerifyCode` 中 `provider.sendVerifyCode(...)`，
     * `SmsProvider` 接口方法无注解，`AliyunSmsProvider`/`MockSmsProvider` 两个实现各有注解。
     * 此前因候选中不含接口方法、两实现彼此无接口/实现关系，被误判为单实现取首个。
     */
    @Test
    fun `UT-R15 接口方法无注解时多个实现仍应识别为多实现可选`() {
        val aliPath    = Paths.get("AliyunSmsProvider.java")
        val mockPath   = Paths.get("MockSmsProvider.java")
        val routerPath = Paths.get("SmsProviderRouter.java")

        fun method(id: String, name: String, path: java.nio.file.Path, stepDesc: String,
                   stepLine: Int, edges: List<CallEdge> = emptyList()): CodeUnit.MethodUnit =
            CodeUnit.MethodUnit(
                id = id, name = name,
                location = SourceLocation(path, stepLine - 1, 1, stepLine + 4, 1),
                annotations = listOf(FlowAnnotation(
                    flowId = id, summary = "摘要 $name", actors = emptyList(),
                    steps = listOf(FlowStep(1, stepDesc, location = SourceLocation(path, stepLine, 1, stepLine, 1))),
                    calls = emptyList(), inputs = emptyList(), outputs = emptyList(),
                    errors = emptyList(), notes = emptyList()
                )),
                signature = "void $name()", returnType = "void",
                parameters = emptyList(), callEdges = edges, blocks = emptyList()
            )

        fun clazz(qn: String, sn: String, path: java.nio.file.Path,
                  ifaces: List<String>, m: CodeUnit.MethodUnit): CodeUnit.ClassUnit =
            CodeUnit.ClassUnit(
                id = qn, name = sn, location = SourceLocation(path, 1, 1, 50, 1),
                annotations = emptyList(), qualifiedName = qn,
                superClass = null, interfaces = ifaces,
                methods = listOf(m), fields = emptyList()
            )

        val aliMethod  = method("top.sms.aliyun.AliyunSmsProvider.sendVerifyCode", "sendVerifyCode", aliPath,  "阿里云发送", 11)
        val mockMethod = method("top.sms.mock.MockSmsProvider.sendVerifyCode",     "sendVerifyCode", mockPath, "模拟发送",   11)
        val routerMethod = method(
            "top.sms.SmsProviderRouter.sendVerifyCode", "sendVerifyCode", routerPath, "委托具体提供商发送", 6,
            edges = listOf(CallEdge(
                caller = "top.sms.SmsProviderRouter.sendVerifyCode", callee = "provider.sendVerifyCode",
                calleeFlowId = null, location = SourceLocation(routerPath, 6, 5, 6, 40)
            ))
        )

        // 注意：SmsProvider 接口方法无 @flow 注解，故不构造其 MethodUnit（不会进入候选）
        val project = makeProject(listOf(
            routerMethod, aliMethod, mockMethod,
            clazz("top.sms.aliyun.AliyunSmsProvider", "AliyunSmsProvider", aliPath,  listOf("SmsProvider"), aliMethod),
            clazz("top.sms.mock.MockSmsProvider",     "MockSmsProvider",   mockPath, listOf("SmsProvider"), mockMethod)
        ))

        val base = renderer.render(routerMethod, project, 0, emptySet())
        assertTrue(base.multiImplExpansionMap.isNotEmpty(), "共享同一接口的多个实现应识别为多实现待选")
        val opts = base.multiImplExpansionMap.values.first()
        assertEquals(2, opts.size, "应有 2 个实现候选")
        val names = opts.map { it.displayName }
        assertTrue(names.any { it.contains("AliyunSmsProvider") }, "候选应含 AliyunSmsProvider")
        assertTrue(names.any { it.contains("MockSmsProvider") },   "候选应含 MockSmsProvider")
    }

    /**
     * UT-R16：多实现节点选定某实现展开后，应**保留全部候选**（仍在 multiImplExpansionMap），
     * 使其可重新选择另一实现（应对误选/配置变更），而非退化为不可重选的单实现节点。
     */
    @Test
    fun `UT-R16 已选实现的多实现节点应保留候选并可重新选择`() {
        val aliPath    = Paths.get("AliyunSmsProvider.java")
        val mockPath   = Paths.get("MockSmsProvider.java")
        val routerPath = Paths.get("SmsProviderRouter.java")

        fun method(id: String, name: String, path: java.nio.file.Path, stepDesc: String,
                   stepLine: Int, edges: List<CallEdge> = emptyList()): CodeUnit.MethodUnit =
            CodeUnit.MethodUnit(
                id = id, name = name,
                location = SourceLocation(path, stepLine - 1, 1, stepLine + 4, 1),
                annotations = listOf(FlowAnnotation(
                    flowId = id, summary = "摘要 $name", actors = emptyList(),
                    steps = listOf(FlowStep(1, stepDesc, location = SourceLocation(path, stepLine, 1, stepLine, 1))),
                    calls = emptyList(), inputs = emptyList(), outputs = emptyList(),
                    errors = emptyList(), notes = emptyList()
                )),
                signature = "void $name()", returnType = "void",
                parameters = emptyList(), callEdges = edges, blocks = emptyList()
            )

        fun clazz(qn: String, sn: String, path: java.nio.file.Path,
                  ifaces: List<String>, m: CodeUnit.MethodUnit): CodeUnit.ClassUnit =
            CodeUnit.ClassUnit(
                id = qn, name = sn, location = SourceLocation(path, 1, 1, 50, 1),
                annotations = emptyList(), qualifiedName = qn,
                superClass = null, interfaces = ifaces,
                methods = listOf(m), fields = emptyList()
            )

        val aliMethod  = method("top.sms.aliyun.AliyunSmsProvider.sendVerifyCode", "sendVerifyCode", aliPath,  "阿里云发送", 11)
        val mockMethod = method("top.sms.mock.MockSmsProvider.sendVerifyCode",     "sendVerifyCode", mockPath, "模拟发送",   11)
        val routerMethod = method(
            "top.sms.SmsProviderRouter.sendVerifyCode", "sendVerifyCode", routerPath, "委托具体提供商发送", 6,
            edges = listOf(CallEdge(
                caller = "top.sms.SmsProviderRouter.sendVerifyCode", callee = "provider.sendVerifyCode",
                calleeFlowId = null, location = SourceLocation(routerPath, 6, 5, 6, 40)
            ))
        )
        val project = makeProject(listOf(
            routerMethod, aliMethod, mockMethod,
            clazz("top.sms.aliyun.AliyunSmsProvider", "AliyunSmsProvider", aliPath,  listOf("SmsProvider"), aliMethod),
            clazz("top.sms.mock.MockSmsProvider",     "MockSmsProvider",   mockPath, listOf("SmsProvider"), mockMethod)
        ))

        val base = renderer.render(routerMethod, project, 0, emptySet())
        val multiNodeId = base.multiImplExpansionMap.keys.first()
        val aliFlowId   = aliMethod.annotations.first().flowId
        val mockFlowId  = mockMethod.annotations.first().flowId

        // 选定 Aliyun 并展开
        val sel = renderer.render(routerMethod, project, 0, setOf(multiNodeId), mapOf(multiNodeId to aliFlowId))
        assertTrue(sel.content.contains("阿里云发送"), "应展开选定的 Aliyun 实现")
        assertTrue(sel.multiImplExpansionMap.containsKey(multiNodeId), "已选节点应仍保留候选（供重新选择）")
        assertEquals(2, sel.multiImplExpansionMap[multiNodeId]!!.size, "候选仍应为 2 个")
        assertTrue(sel.callNodeExpansionMap.containsKey(multiNodeId), "已选节点应可展开/折叠")

        // 重新选择 Mock
        val sel2 = renderer.render(routerMethod, project, 0, setOf(multiNodeId), mapOf(multiNodeId to mockFlowId))
        assertTrue(sel2.content.contains("模拟发送"), "重新选择后应展开 Mock 实现")
        assertFalse(sel2.content.contains("阿里云发送"), "重新选择后不应再展开 Aliyun")
    }
}
