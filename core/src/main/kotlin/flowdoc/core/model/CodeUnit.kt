package flowdoc.core.model

/**
 * 字段信息，用于描述类的成员变量。
 * 当前主要用于展示类结构，Class Diagram 渲染时会用到。
 */
data class FieldInfo(
    val name: String,
    val type: String,
    /** 字段声明在源文件中的位置 */
    val location: SourceLocation
)

/**
 * 方法参数信息。
 * 简化表示，不携带注解和默认值等复杂信息。
 */
data class ParamInfo(
    val name: String,
    val type: String
)

/**
 * 调用边，描述两个代码单元之间的调用关系。
 *
 * 调用图（Call Graph）由一组 CallEdge 构成，是 CallGraphRenderer
 * 和漂移检测引擎的重要数据来源。
 *
 * 注意：[calleeFlowId] 仅在 callee 也有 @flow 注解时才不为 null，
 * 这是连通两个 FlowAnnotation 的桥梁。
 */
data class CallEdge(
    /** 调用方的 CodeUnit.id */
    val caller: String,
    /** 被调用方的限定名（如 "com.example.OrderService.lockInventory"） */
    val callee: String,
    /** 被调用方对应的 flowId（若 callee 有 @flow 注解则不为 null） */
    val calleeFlowId: String?,
    /** 调用语句在源文件中的位置 */
    val location: SourceLocation
)

/**
 * HTTP 端点信息，当方法带有 Spring MVC / WebFlux 路由注解时由解析器填充。
 *
 * @param method HTTP 请求方法，如 "GET"、"POST"、"PUT"、"DELETE"、"PATCH"
 * @param path   完整 URL 路径（类级 @RequestMapping 前缀 + 方法级路径），如 "/api/auth/sms-code"
 */
data class HttpEndpoint(val method: String, val path: String)

/**
 * 方法可见性级别，由语言解析器在 parse 阶段填充，供规则引擎枚举比较使用。
 * 相比字符串匹配（`sig.contains("public")`），枚举比较无误判风险。
 */
enum class Visibility {
    PUBLIC,
    PROTECTED,
    PACKAGE_PRIVATE,
    PRIVATE
}

/**
 * 代码单元 —— FlowDoc 解析结果的基本单位。
 *
 * 使用密封类（sealed class）将三种粒度统一为一个类型体系，
 * 便于渲染器、索引引擎等对任意粒度的单元统一处理。
 *
 * ### 继承关系：
 * ```
 * CodeUnit
 *   ├── ClassUnit   —— 类级别（包含方法和字段）
 *   ├── MethodUnit  —— 方法级别（最常用，包含步骤、调用边）
 *   └── BlockUnit   —— 代码块级别（方法内的逻辑块）
 * ```
 *
 * ### [id] 的唯一性保证：
 * - ClassUnit：使用全限定类名（如 "com.example.OrderService"）
 * - MethodUnit：使用 "全限定类名.方法名"（如 "com.example.OrderService.createOrder"）
 * - BlockUnit：使用 UUID（代码块无稳定的全限定名）
 */
sealed class CodeUnit {
    /** 全局唯一标识，作为 FlowProject.units 的 key */
    abstract val id: String
    /** 简短名称（类名、方法名等），用于展示和搜索 */
    abstract val name: String
    /** 在源文件中的位置，用于 IDE 跳转和 EditOp 写回 */
    abstract val location: SourceLocation
    /** 附加在此代码单元上的所有 @flow.* 注解（通常 0 或 1 个） */
    abstract val annotations: List<FlowAnnotation>
    /** 原始注释文本（含注释符号），序列化写回时保留非 @flow.* 内容（如 @param、@return）。null 表示无注释。 */
    abstract val originalComment: String?

    companion object {
        /**
         * 将 CodeUnit 列表（含嵌套结构）展开为扁平列表。
         *
         * 展开规则：
         * - ClassUnit  → 自身 + 递归展开其所有 MethodUnit
         * - MethodUnit → 自身 + 其所有 BlockUnit
         * - BlockUnit  → 仅自身
         *
         * 供 IndexEngine、RuleEngine 等需要遍历全部单元的模块统一调用，
         * 避免各自实现不一致的遍历逻辑。
         */
        fun flatten(units: List<CodeUnit>): List<CodeUnit> {
            val result = mutableListOf<CodeUnit>()
            for (unit in units) {
                result.add(unit)
                when (unit) {
                    is ClassUnit  -> result.addAll(flatten(unit.methods))
                    is MethodUnit -> result.addAll(unit.blocks)
                    is BlockUnit  -> Unit
                }
            }
            return result
        }
    }

    /**
     * 类级别代码单元。
     *
     * 包含类内的所有方法（[methods]）和字段（[fields]），
     * 但索引时会将方法单独展平到 FlowProject.units 中，
     * 以便按 flowId 直接查找到 MethodUnit。
     */
    data class ClassUnit(
        override val id: String,
        override val name: String,
        override val location: SourceLocation,
        override val annotations: List<FlowAnnotation>,
        /** 原始注释文本（含注释符号），供序列化时保留非 @flow.* 内容 */
        override val originalComment: String? = null,
        /** 全限定类名，如 "com.example.service.OrderService" */
        val qualifiedName: String,
        /** 父类名（无继承则为 null） */
        val superClass: String?,
        /** 实现的接口列表 */
        val interfaces: List<String>,
        /** 类中的所有方法（仅直接方法，不含继承） */
        val methods: List<MethodUnit>,
        /** 类中的所有字段 */
        val fields: List<FieldInfo>
    ) : CodeUnit()

    /**
     * 方法级别代码单元，是 FlowDoc 最主要的处理单元。
     *
     * 渲染器以 MethodUnit 作为输入生成流程图，
     * 漂移检测引擎对比 MethodUnit 的注解与 LLM 建议。
     */
    data class MethodUnit(
        override val id: String,
        override val name: String,
        override val location: SourceLocation,
        override val annotations: List<FlowAnnotation>,
        /** 原始注释文本（含注释符号），供序列化时保留非 @flow.* 内容 */
        override val originalComment: String? = null,
        /** 完整方法签名，如 "public void createOrder(CreateOrderRequest req)" */
        val signature: String,
        /** 方法可见性，由语言解析器解析，默认 PUBLIC（保持向后兼容） */
        val visibility: Visibility = Visibility.PUBLIC,
        /** 返回类型，如 "Order"、"void" */
        val returnType: String,
        /** 参数列表 */
        val parameters: List<ParamInfo>,
        /** 方法体内识别出的调用边（由语言解析器在 parse 阶段填充） */
        val callEdges: List<CallEdge>,
        /** 方法内的有 @flow 注解的代码块 */
        val blocks: List<BlockUnit>,
        /** HTTP 端点信息；方法带 Spring MVC/WebFlux 路由注解时由解析器填充，否则为 null */
        val httpEndpoint: HttpEndpoint? = null
    ) : CodeUnit()

    /**
     * 代码块级别代码单元，用于对方法内部的逻辑片段单独标注。
     *
     * 典型用法：在 if/for 等语句体内用 @flow.block 标注，
     * 适用于对较复杂方法内部的关键逻辑片段单独文档化。
     */
    data class BlockUnit(
        override val id: String,
        override val name: String,
        override val location: SourceLocation,
        override val annotations: List<FlowAnnotation>,
        /** 原始注释文本（含注释符号），供序列化时保留非 @flow.* 内容 */
        override val originalComment: String? = null
    ) : CodeUnit()
}
