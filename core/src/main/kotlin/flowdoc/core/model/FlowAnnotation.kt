package flowdoc.core.model

/**
 * 流程步骤的语义类型，决定渲染器选择 Mermaid 节点形状和样式。
 *
 * - [NORMAL]：普通顺序步骤，渲染为矩形节点
 * - [BRANCH]：分支/决策节点（if/switch），渲染为菱形节点
 * - [LOOP]：循环体（for/while），渲染为平行四边形节点
 * - [CATCH]：异常捕获处理块（catch/finally），渲染为带 catchNode 样式的矩形
 *
 * 在注解中通过 `[branch]`、`[loop]`、`[catch]` 方括号标记指定：
 * `@flow.step 2 [branch] 根据用途选择分支`
 * 内联注释通过 `// @flow.branch <desc>` 等子命令指定。
 */
enum class FlowStepType { NORMAL, BRANCH, LOOP, CATCH }

/**
 * 结构路径的单条路径，由 AST 解析器从 if/switch/for/while/try-catch 代码块中提取。
 *
 * 每个 [FlowCase] 对应一条执行路径：
 * - BRANCH 步骤：switch 的 `case X:` 或 if 的 `if/else if/else`
 * - LOOP 步骤：for/while/do-while 的循环体
 * - CATCH 步骤：try-catch 的 try 块体、每个 catch 子句或 finally 块
 *
 * [steps] 为该路径内用 `// @flow` 内联注释标注的步骤；
 * [converges] 为 false 表示该路径以 return/throw 提前退出（不汇入后续步骤）；
 * [isExceptionPath] 为 true 表示这是异常路径（catch 子句），渲染时使用虚线箭头。
 */
data class FlowCase(
    /** 路径条件标签，来自 AST，如 "REGISTER"、"x > 0"、"else"、"default"、"catch IOException"、"循环体" */
    val condition: String,
    /** 本路径内的内联步骤列表 */
    val steps: List<FlowStep>,
    /** true = 路径末尾汇回主流程（break/fall-through）；false = 路径提前退出（return/throw） */
    val converges: Boolean = true,
    /** true = 这是异常路径（catch 子句），渲染为虚线箭头 -.->；false = 正常路径，实线 --> */
    val isExceptionPath: Boolean = false,
    /**
     * arm 在源文件中的结束行（1-based，inclusive）。由 [flowdoc.lang.java.InlineFlowScanner] 填充，
     * 供渲染器计算步骤的子调用搜索上界，防止 endLine=MAX_VALUE 时越界到 arm 之外的调用。
     */
    val endLine: Int? = null
)

/**
 * 流程步骤，对应注解中的 @flow.step N description。
 *
 * 步骤按 [order] 升序排列，描述（[description]）是面向人类阅读的自然语言。
 * 渲染器会将步骤列表转为流程图中的有序节点序列。
 *
 * 当 [type] 为 [FlowStepType.BRANCH] 且 [cases] 非空时，渲染器将展开为分叉图：
 * 菱形节点 → 各 case 路径（有标签的边）→ 汇合点（或提前退出节点）。
 */
data class FlowStep(
    /** 步骤序号，从 1 开始，渲染时作为节点标签前缀 */
    val order: Int,
    /** 步骤的自然语言描述，如 "校验请求参数" */
    val description: String,
    /** 步骤语义类型，决定渲染节点形状；默认为 NORMAL（矩形） */
    val type: FlowStepType = FlowStepType.NORMAL,
    /** 消息发送方 actor 名称（对应 [from:X] 语法，null 时渲染器 fallback 到 actors[0]） */
    val from: String? = null,
    /** 消息接收方 actor 名称（对应 [to:Y] 语法，null 时渲染器 fallback 到 actors[1]） */
    val to: String? = null,
    /**
     * 步骤对应的源码位置。
     * 内联步骤（方法体内 `// @flow <desc>`）有值，指向该注释行；
     * Javadoc 中 `@flow.step` 定义的步骤为 null。
     * 渲染器用此字段实现"点击步骤节点跳转到对应内联注释行"。
     */
    val location: SourceLocation? = null,
    /**
     * 路径列表，[type] 为 [FlowStepType.BRANCH]、[FlowStepType.LOOP] 或 [FlowStepType.CATCH] 时有值。
     * 由 AST 解析器（[flowdoc.lang.java.AstBranchAnalyzer]）填充，
     * Javadoc 步骤（location == null）中该字段始终为空。
     */
    val cases: List<FlowCase> = emptyList()
)

/**
 * 错误/异常处理条目，对应 @flow.error ExceptionType -> handling。
 *
 * 格式示例：@flow.error InsufficientStockException -> 解锁库存并返回错误
 * 渲染时会在流程图中生成从步骤节点出发的异常路径（虚线箭头）。
 */
data class FlowError(
    /** 异常类型名称，如 "InsufficientStockException" */
    val exceptionType: String,
    /** 对应的处理方式描述，如 "解锁库存并返回错误" */
    val handling: String
)

/**
 * 一个完整的 @flow.* 注解，是 FlowDoc 系统中信息的核心载体。
 *
 * 该对象由 [flowdoc.core.parser.AnnotationParser] 从源文件注释中解析而来，
 * 经由 [flowdoc.core.index.IndexEngine] 建立索引，
 * 由渲染器转换为 Mermaid 图表，
 * 最终可通过 [flowdoc.core.parser.AnnotationSerializer] 写回源文件。
 *
 * ### 格式示例（Javadoc 风格，开头为斜杠-双星，结尾为双星-斜杠）：
 *
 *   @flow.id order.create.v1
 *   @flow.summary 用户下单主流程
 *   @flow.actor 用户, OrderService, InventoryService
 *   @flow.step 1 校验参数
 *   @flow.step 2 锁定库存
 *   @flow.error InsufficientStockException -> 解锁并返回错误
 *
 * @property version 注解格式版本，默认为 1。未来格式升级时递增，
 *   [flowdoc.lang.LanguageProvider.migrateAnnotation] 负责版本间迁移。
 */
data class FlowAnnotation(
    /** 全局唯一标识，通常是语义化 ID（如 "order.create.v1"）或 UUID。
     *  由 AnnotationParser 解析 @flow.id，缺失时自动生成 UUID。 */
    val flowId: String,

    /** 一句话描述本流程的核心业务含义，对应 @flow.summary。
     *  规则引擎要求必须有 public 方法必须填写（RULE-01）。 */
    val summary: String,

    /** 参与本流程的角色列表，对应 @flow.actor（逗号分隔多个值）。
     *  时序图渲染时作为泳道参与者（participant）。 */
    val actors: List<String>,

    /** 流程步骤列表，对应多个 @flow.step N description。
     *  AnnotationParser 保证按 [FlowStep.order] 升序排列。 */
    val steps: List<FlowStep>,

    /** 本流程调用的其他 flow 的 flowId 列表，对应 @flow.call。
     *  索引引擎用此字段构建调用图（callGraph），渲染器用于展开子流程。 */
    val calls: List<String>,

    /** 本流程的输入参数描述列表，对应 @flow.input */
    val inputs: List<String>,

    /** 本流程的输出结果描述列表，对应 @flow.output */
    val outputs: List<String>,

    /** 异常处理列表，对应多个 @flow.error */
    val errors: List<FlowError>,

    /** 补充备注列表，对应多个 @flow.note */
    val notes: List<String>,

    /**
     * 该方法所属的架构层级名称，对应 @flow.layer（如 "Controller"、"Service"、"Repository"）。
     * 非空时，渲染器将本注解的所有节点包裹在以 layer 为标题的 Mermaid subgraph 中，
     * 便于在多层展开的流程图中区分调用链各层。
     */
    val layer: String = "",

    /**
     * 所属功能模块/分组名称，对应 @flow.group（如 "订单管理"、"用户认证"）。
     * 非空时，该流程会出现在 Tool Window「流程总览」tab 对应分组下，
     * 便于按业务功能快速定位和导航到流程图。
     */
    val group: String = "",

    /**
     * 标签列表，对应 @flow.tag（逗号分隔多个值，如 "短信, 外部依赖, 限流"）。
     * 标签是横切关注点的自由标注，与 group 的"父子树形关系"不同：
     * 同一流程可同时拥有多个标签，用于在「流程总览」中快速识别流程特征。
     * 非空时，流程条目在「按分组」视图中会以徽章形式展示各标签。
     */
    val tags: List<String> = emptyList(),

    /** 注解格式版本号，用于向后兼容迁移 */
    val version: Int = 1
)
